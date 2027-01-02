/// reqwest's own message hides the cause, so walk the whole chain. The URL is left out.
fn error_chain(error: reqwest::Error) -> String {
    let error = error.without_url();
    let mut text = error.to_string();
    let mut cause = std::error::Error::source(&error);
    while let Some(inner) = cause {
        text.push_str(": ");
        text.push_str(&inner.to_string());
        if let Some(io) = inner.downcast_ref::<std::io::Error>() {
            text.push_str(&format!(" [kind={:?} os_err={}]", io.kind(), io.raw_os_error().unwrap_or(0)));
        }
        cause = inner.source();
    }
    text
}

/// Writes a last log line if the upload task ends without success or an error, such as a cancel.
struct EndLog {
    id: String,
    session: Arc<UploadSessionState>,
    attempt: u32,
    sent: Arc<AtomicU64>,
    started: Instant,
    reported: bool,
}

impl Drop for EndLog {
    fn drop(&mut self) {
        if self.reported {
            return;
        }
        let event = if self.session.user_cancelled.load(Ordering::SeqCst) {
            "rust_cancel"
        } else {
            "rust_end"
        };
        log::warn!(
            "PutAirUpload: {} id={} attempt={} sent={} elapsed_ms={}",
            event, self.id, self.attempt, self.sent.load(Ordering::Acquire),
            self.started.elapsed().as_millis()
        );
    }
}

impl UploadEngine {

    fn schedule_session_finalization(
        self: &Arc<Self>,
        rt: &tokio::runtime::Handle,
        session: Arc<UploadSessionState>,
        expected_gen: u64,
        grace_delay: Duration,
    ) {
        let engine = Arc::clone(self);
        let rt_clone = rt.clone();
        rt.spawn(async move {
            loop {
                tokio::time::sleep(grace_delay).await;
                if session.finalize_gen.load(Ordering::Acquire) != expected_gen {
                    return;
                }
                // A browser-sent upload is not finished until the page has its reply.
                if !engine.page_has_open_upload(&session.webview_id) {
                    break;
                }
            }
            if session.in_flight_chunks.load(Ordering::Acquire) > 0 {
                return;
            }
            if session.user_paused.load(Ordering::Acquire)
                || session.user_cancelled.load(Ordering::Acquire)
            {
                return;
            }
            let uploaded = session.total_uploaded_bytes();
            let expected = session.expected_total_bytes.load(Ordering::Acquire);
            let explicit_complete = session.explicit_session_complete.load(Ordering::Acquire);
            let total = session.unified_total_bytes(uploaded);
            let (_speed, avg_bps, _) = session.sample_ewma_speed_and_eta(uploaded, total);
            let chunks = session.chunk_count.load(Ordering::Acquire);
            let parked_bytes = session.bytes_uploaded_while_parked.load(Ordering::Acquire);
            let screen_off_bytes = session.bytes_uploaded_while_screen_off.load(Ordering::Acquire);
            let last_chunk_ts = session.last_chunk_timestamp_ms.load(Ordering::Acquire);

            // STRICT COMPLETION GUARD: NEVER transition partial uploads to COMPLETED.
            // When chunked uploads reach >= 99% (or explicit_complete) and 0 chunks remain in flight,
            // clamp uploaded_bytes = total_bytes so the card cleanly enters Completed at 100%.
            if is_byte_complete(uploaded, expected, explicit_complete) {
                let final_uploaded = total.max(uploaded);
                session
                    .completed_bytes
                    .fetch_max(final_uploaded, Ordering::AcqRel);
                let _ = engine.db.update_progress(
                    &session.upload_id,
                    final_uploaded,
                    total,
                    0,
                    avg_bps,
                    0,
                    parked_bytes,
                    screen_off_bytes,
                    last_chunk_ts,
                );
                let sha = session.last_sha256.lock().clone();
                let final_resp = session.last_response_body.lock().clone();
                let log_msg = if screen_off_bytes > 0 && parked_bytes > 0 {
                    format!(
                        "Unified upload completed ({} chunks, {} — {} while locked, {} while parked)",
                        chunks,
                        format_bytes_human(final_uploaded),
                        format_bytes_human(screen_off_bytes),
                        format_bytes_human(parked_bytes)
                    )
                } else if screen_off_bytes > 0 {
                    format!(
                        "Unified upload completed ({} chunks, {} — {} uploaded while screen off)",
                        chunks,
                        format_bytes_human(final_uploaded),
                        format_bytes_human(screen_off_bytes)
                    )
                } else if parked_bytes > 0 {
                    format!(
                        "Unified upload completed ({} chunks, {} — {} transferred while parked)",
                        chunks,
                        format_bytes_human(final_uploaded),
                        format_bytes_human(parked_bytes)
                    )
                } else {
                    format!(
                        "Unified upload completed ({} chunks, {} bytes)",
                        chunks, final_uploaded
                    )
                };

                if !final_resp.is_empty() {
                    let _ = engine
                        .db
                        .update_final_response(&session.upload_id, &final_resp);
                }
                let _ = engine.db.update_status_and_log(
                    &session.upload_id,
                    "COMPLETED",
                    "",
                    Some(&log_msg),
                    if sha.is_empty() { None } else { Some(&sha) },
                    Some(!sha.is_empty()),
                );

                engine.cleanup_session_maps(&session, true);
                engine.emit_status_event(&session.upload_id, "COMPLETED", &log_msg);
                engine.maybe_emit_webview_session_done(&session.webview_id);
            } else {
                let _ = engine.db.update_progress(
                    &session.upload_id,
                    uploaded,
                    total,
                    0,
                    avg_bps,
                    0,
                    parked_bytes,
                    screen_off_bytes,
                    last_chunk_ts,
                );
                // If JS is still actively heartbeating on the 180s parked timeout, extend cleanly
                let idle_secs = session.idle_timeout_secs.load(Ordering::Acquire).max(1);
                let has_fresh_hb = if !session.webview_id.is_empty()
                    && idle_secs >= SESSION_IDLE_TIMEOUT_SECS
                {
                    let now = HistoryDb::now_ms();
                    engine
                        .active_js_heartbeats
                        .lock()
                        .get(&session.webview_id)
                        .map(|&(cnt, ts)| cnt > 0 && now.saturating_sub(ts) <= JS_HEARTBEAT_FRESH_MS)
                        .unwrap_or(false)
                } else {
                    false
                };

                if has_fresh_hb {
                    let next_gen = session.finalize_gen.fetch_add(1, Ordering::AcqRel) + 1;
                    engine.schedule_session_finalization(
                        &rt_clone,
                        Arc::clone(&session),
                        next_gen,
                        Duration::from_secs(idle_secs),
                    );
                    return;
                }

                let reason = format!(
                    "Interrupted at {} / {} — page/chunk stream stopped before completion",
                    format_bytes_human(uploaded),
                    format_bytes_human(expected)
                );
                let _ = engine.db.update_status_and_log(
                    &session.upload_id,
                    "FAILED",
                    &reason,
                    Some(&reason),
                    None,
                    None,
                );

                engine.cleanup_session_maps(&session, false);
                engine.emit_status_event(&session.upload_id, "FAILED", &reason);
                engine.emit_error_event(&session.upload_id, &session.webview_id, "", &reason);
                engine.maybe_emit_webview_session_done(&session.webview_id);
            }
        });
    }

    fn build_http_client(
        &self,
        force_http1: bool,
        target_url: &str,
        fresh_client: bool,
    ) -> Result<Client, String> {
        let tor = self.tor_cfg.read().clone();
        let is_onion = Url::parse(target_url)
            .ok()
            .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase().ends_with(".onion")))
            .unwrap_or(false);
        let is_tor_route = tor.enabled || is_onion;
        // HTTP/2 would buffer up to 1 MB more behind a slow Tor circuit.
        let use_http1 = force_http1 || is_tor_route;
        let pool_key = (
            is_tor_route,
            use_http1,
            if is_tor_route { tor.socks_host.clone() } else { String::new() },
            if is_tor_route { tor.socks_port } else { 0 },
        );

        if !fresh_client {
            if let Some(existing) = self.client_pool.lock().get(&pool_key).cloned() {
                return Ok(existing);
            }
        }

        let mut builder = Client::builder()
            // No read_timeout or total timeout here: reqwest counts read_timeout from send() and
            // does not reset it while the body uploads. The watchdog handles stalls.
            .connect_timeout(Duration::from_secs(if is_tor_route { 45 } else { 15 }))
            // reqwest's default is 30s: Android then drops the connection whenever Tor accepts
            // no data for that long. The stall and reply watchdogs set the limits instead.
            .tcp_user_timeout(None)
            .tcp_nodelay(true)
            .pool_max_idle_per_host(if is_tor_route {
                MAX_CONCURRENT_CHUNKS_TOR
            } else {
                MAX_CONCURRENT_CHUNKS_DIRECT
            })
            .pool_idle_timeout(Some(Duration::from_secs(60)))
            .tcp_keepalive(Some(Duration::from_secs(20)))
            .http2_initial_stream_window_size(Some(HTTP2_STREAM_WINDOW_BYTES))
            .http2_initial_connection_window_size(Some(HTTP2_CONNECTION_WINDOW_BYTES))
            .http2_adaptive_window(true)
            .http2_keep_alive_interval(Some(Duration::from_secs(15)))
            .http2_keep_alive_while_idle(true);

        if use_http1 {
            builder = builder.http1_only();
        }

        builder = builder.redirect(reqwest::redirect::Policy::custom(|attempt| {
            let changed_host = attempt
                .previous()
                .last()
                .map_or(false, |prev| prev.host_str() != attempt.url().host_str());
            if attempt.previous().len() > 10 || (changed_host && is_local_network_url(attempt.url())) {
                attempt.stop()
            } else {
                attempt.follow()
            }
        }));

        if is_tor_route {
            // socks5h:// forces remote Tor exit/rendezvous DNS resolution (zero DNS leaks)
            let proxy_uri = format!("socks5h://{}:{}", tor.socks_host, tor.socks_port);
            let mut proxy = Proxy::all(&proxy_uri)
                .map_err(|e| format!("Invalid Tor SOCKS5h proxy {}: {}", proxy_uri, e))?;
            if fresh_client {
                // Tor keeps streams with different SOCKS logins on different circuits.
                proxy = proxy.basic_auth(&format!("putair-{}", Uuid::new_v4().simple()), "x");
            }
            builder = builder.proxy(proxy);
        }

        let built = builder
            .build()
            .map_err(|e| format!("Reqwest client build failed: {}", e))?;

        if !fresh_client {
            self.client_pool.lock().insert(pool_key, built.clone());
        }
        Ok(built)
    }

    /// A retry restarts the body unless the server reported an offset, so say so everywhere.
    #[allow(clippy::too_many_arguments)]
    fn announce_retry(
        &self,
        session: &UploadSessionState,
        upload_id: &str,
        failed_attempt: u32,
        max: u32,
        delay_ms: u64,
        reason: (&'static str, &'static str),
        resume_from: u64,
    ) {
        let (code, why) = reason;
        let next = failed_attempt + 1;
        *session.phase.lock() = NetPhase::Retrying {
            next,
            max,
            until: Instant::now() + Duration::from_millis(delay_ms),
            why,
        };
        log::warn!(
            "PutAirUpload: rust_retry id={} attempt={} reason={} backoff_ms={} restart_from_zero={}",
            upload_id, failed_attempt, code, delay_ms, resume_from == 0
        );
        let message = format!("{}. Attempt {} of {} starts in {}s.", why, next, max, (delay_ms + 999) / 1000);
        let _ = self.db.update_status_and_log(upload_id, "ACTIVE", &message, Some(&message), None, None);
    }

    #[allow(clippy::too_many_arguments)]
    async fn run_chunk_upload_loop(
        self: Arc<Self>,
        upload_id: String,
        chunk_key: String,
        mut req: StartUploadRequest,
        fd: i32,
        session: Arc<UploadSessionState>,
        control: Arc<ActiveTaskControl>,
        rt: tokio::runtime::Handle,
    ) {
        let mut attempt: u32 = 0;
        let mut force_http1 = false;
        let mut current_offset: u64 = 0;
        let mut chunk_succeeded = false;
        let mut chunk_failed_terminal = false;
        let mut unanswered_full_sends: u32 = 0;
        let mut end_log = EndLog {
            id: upload_id.clone(),
            session: Arc::clone(&session),
            attempt: 1,
            sent: Arc::new(AtomicU64::new(0)),
            started: Instant::now(),
            reported: false,
        };
        let chunk_in_flight_reported = Arc::new(AtomicU64::new(0));
        let is_onion_url = Url::parse(&req.target_url)
            .ok()
            .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase().ends_with(".onion")))
            .unwrap_or(false);

        loop {
            if session.user_cancelled.load(Ordering::SeqCst) {
                break;
            }

            // Handle user pause / CAPTCHA pause wait loop without discarding offset or holding a permit
            if control.paused.load(Ordering::SeqCst) || session.user_paused.load(Ordering::SeqCst) {
                control.resume_notify.notified().await;
                if let Some(fresh) = control.updated_cookies.lock().take() {
                    req.cookies = fresh;
                }
                if session.user_cancelled.load(Ordering::SeqCst) {
                    break;
                }
                if control.paused.load(Ordering::SeqCst)
                    || session.user_paused.load(Ordering::SeqCst)
                {
                    continue;
                }
            }

            // Acquire FIFO fair bounded socket concurrency permit (6 Direct / 3 Tor) BEFORE arming
            // `attempt_start` or the stall watchdog so queued chunks finish cleanly in arrival order
            // without starving each other or triggering false stall errors.
            let tor_route_now = self.tor_cfg.read().enabled || is_onion_url;
            let active_semaphore = if tor_route_now {
                Arc::clone(&self.tor_chunk_semaphore)
            } else {
                Arc::clone(&self.direct_chunk_semaphore)
            };
            let parent_cancel = control.cancel_token.lock().clone();
            let acquired_permit = tokio::select! {
                res = active_semaphore.acquire_owned() => res.ok(),
                _ = parent_cancel.cancelled() => None,
            };
            let Some(chunk_permit) = acquired_permit else {
                if session.user_cancelled.load(Ordering::SeqCst) {
                    break;
                }
                continue;
            };

            if session.user_cancelled.load(Ordering::SeqCst) {
                drop(chunk_permit);
                break;
            }
            if control.paused.load(Ordering::SeqCst) || session.user_paused.load(Ordering::SeqCst) {
                drop(chunk_permit);
                continue;
            }

            let attempt_no = attempt + 1;
            let max_attempts = if is_onion_url { MAX_ATTEMPTS_ONION } else { MAX_ATTEMPTS_CLEARNET };
            if is_onion_url && !self.tor_cfg.read().enabled {
                drop(chunk_permit);
                chunk_failed_terminal = true;
                end_log.reported = true;
                let msg = "The Tor switch is off. Turn it on (top right) to upload to .onion sites.";
                log::warn!("PutAirUpload: rust_err id={} attempt={} code=tor_disabled elapsed_ms=0 msg={}", upload_id, attempt_no, msg);
                let _ = self.db.update_status_and_log(&upload_id, "FAILED", msg, Some(msg), None, None);
                self.emit_error_event(&upload_id, &session.webview_id, &req.request_id, msg);
                break;
            }
            if tor_route_now {
                let tor = self.tor_cfg.read().clone();
                let addr = format!("{}:{}", tor.socks_host, tor.socks_port);
                let probe = tokio::time::timeout(Duration::from_secs(3), tokio::net::TcpStream::connect(&addr)).await;
                if !matches!(probe, Ok(Ok(_))) {
                    drop(chunk_permit);
                    chunk_failed_terminal = true;
                    end_log.reported = true;
                    let msg = "Orbot proxy not running. Start Orbot, then select the file again.";
                    log::warn!("PutAirUpload: rust_err id={} attempt={} code=orbot_down elapsed_ms=0 msg={}", upload_id, attempt_no, msg);
                    let _ = self.db.update_status_and_log(&upload_id, "FAILED", msg, Some(msg), None, None);
                    self.emit_error_event(&upload_id, &session.webview_id, &req.request_id, msg);
                    break;
                }
            }
            *session.phase.lock() = NetPhase::Sending { attempt: attempt_no, max: max_attempts };

            let attempt_cancel = CancellationToken::new();
            let attempt_cancel_for_parent = attempt_cancel.clone();
            let stall_threshold_secs = if tor_route_now {
                STALL_WATCHDOG_TOR_SECS
            } else {
                STALL_WATCHDOG_DIRECT_SECS
            };
            let header_timeout_secs = if tor_route_now {
                RESPONSE_HEADER_TIMEOUT_TOR_SECS
            } else {
                RESPONSE_HEADER_TIMEOUT_DIRECT_SECS
            };

            // Use pooled client on initial attempt; construct a fresh isolated client on retries
            // so reset/stalled HTTP/2 streams are immediately replaced by a clean TCP/HTTP1.1 socket.
            let client = match self.build_http_client(force_http1, &req.target_url, attempt > 0) {
                Ok(c) => c,
                Err(err) => {
                    drop(chunk_permit);
                    chunk_failed_terminal = true;
                    let _ = self.db.update_status_and_log(
                        &upload_id,
                        "FAILED",
                        &err,
                        Some(&err),
                        None,
                        None,
                    );
                    self.emit_error_event(&upload_id, &session.webview_id, &req.request_id, &err);
                    break;
                }
            };

            let sent_counter = Arc::new(AtomicU64::new(current_offset));
            end_log.attempt = attempt_no;
            end_log.sent = Arc::clone(&sent_counter);
            let last_activity_ms = Arc::new(AtomicU64::new(0));
            let body_writing_active = Arc::new(AtomicBool::new(true));
            let body_finished_ms = Arc::new(AtomicU64::new(0));
            let attempt_start = Instant::now();
            let hasher = Arc::new(Mutex::new(Sha256::new()));

            // Construct multipart framing or raw binary body
            let mut headers = HeaderMap::new();
            for (k, v) in &req.headers {
                if k.eq_ignore_ascii_case("content-length")
                    || k.eq_ignore_ascii_case("host")
                    || k.eq_ignore_ascii_case("expect")
                    || k.eq_ignore_ascii_case("transfer-encoding")
                    || k.eq_ignore_ascii_case("connection")
                    || k.eq_ignore_ascii_case("keep-alive")
                    || k.eq_ignore_ascii_case("proxy-connection")
                    || k.eq_ignore_ascii_case("te")
                    || k.eq_ignore_ascii_case("trailer")
                    || k.eq_ignore_ascii_case("upgrade")
                {
                    continue;
                }
                if let (Ok(hn), Ok(hv)) = (
                    HeaderName::from_bytes(k.as_bytes()),
                    HeaderValue::from_str(v),
                ) {
                    headers.insert(hn, hv);
                }
            }

            if !req.cookies.is_empty() {
                if let Ok(cv) = HeaderValue::from_str(&req.cookies) {
                    headers.insert(COOKIE, cv);
                }
            }

            // Uploads taken over from a page go out with the browser's own identity.
            if !req.webview_id.is_empty() && !headers.contains_key("user-agent") {
                if let Ok(agent) = std::env::var("PUTAIR_USER_AGENT") {
                    if let Ok(value) = HeaderValue::from_str(&agent) {
                        headers.insert(HeaderName::from_static("user-agent"), value);
                    }
                }
            }

            let file_len = req.file_size_bytes;
            let wire_name = if !req.wire_file_name.trim().is_empty() {
                req.wire_file_name.trim()
            } else if !req.file_name.trim().is_empty() {
                req.file_name.trim()
            } else {
                "blob"
            };

            let (prefix_bytes, suffix_bytes, content_len) =
                if req.body_kind.eq_ignore_ascii_case("multipart") && current_offset == 0 {
                    let boundary = format!("----PutAirBoundary{}", Uuid::new_v4().simple());
                    let mut prefix = Vec::with_capacity(512);
                    for part in &req.text_parts {
                        prefix.extend_from_slice(
                            format!(
                                "--{}\r\nContent-Disposition: form-data; name=\"{}\"\r\n\r\n{}\r\n",
                                boundary, quoted_header_value(&part.name), part.value
                            )
                            .as_bytes(),
                        );
                    }
                    prefix.extend_from_slice(
                        format!(
                            "--{}\r\nContent-Disposition: form-data; name=\"{}\"; filename=\"{}\"\r\nContent-Type: {}\r\n\r\n",
                            boundary,
                            quoted_header_value(&req.file_field_name),
                            quoted_header_value(wire_name),
                            req.mime_type
                        )
                        .as_bytes(),
                    );
                    let suffix = format!("\r\n--{}--\r\n", boundary).into_bytes();
                    let total_body_len = prefix.len() as u64 + file_len + suffix.len() as u64;
                    if let Ok(ct) = HeaderValue::from_str(&format!(
                        "multipart/form-data; boundary={}",
                        boundary
                    )) {
                        headers.insert(CONTENT_TYPE, ct);
                    }
                    (Some(Bytes::from(prefix)), Some(Bytes::from(suffix)), total_body_len)
                } else {
                    if !headers.contains_key(CONTENT_TYPE) {
                        if let Ok(ct) = HeaderValue::from_str(&req.mime_type) {
                            headers.insert(CONTENT_TYPE, ct);
                        }
                    }
                    if current_offset > 0 && file_len > current_offset {
                        let range_val = format!(
                            "bytes {}-{}/{}",
                            current_offset,
                            file_len.saturating_sub(1),
                            file_len
                        );
                        if let Ok(hv) = HeaderValue::from_str(&range_val) {
                            headers.insert(HeaderName::from_static("content-range"), hv);
                        }
                    }
                    (None, None, file_len.saturating_sub(current_offset))
                };

            if content_len > 0 {
                if let Ok(cl) = HeaderValue::from_str(&content_len.to_string()) {
                    headers.insert(CONTENT_LENGTH, cl);
                }
            }

            {
                let url = Url::parse(&req.target_url).ok();
                let fields: Vec<String> = req
                    .text_parts
                    .iter()
                    .map(|p| format!("{}:{}", one_line(&p.name, 40), p.value.len()))
                    .collect();
                let names: Vec<&str> = headers.keys().map(|k| k.as_str()).collect();
                log::info!(
                    "PutAirUpload: rust_req_meta id={} attempt={} path={} has_query={} file_field={} fields=[{}] headers=[{}] cookie_len={} body_overhead={}",
                    upload_id, attempt_no,
                    url.as_ref().map(|u| u.path()).unwrap_or(""),
                    url.as_ref().map_or(false, |u| u.query().is_some()),
                    one_line(&req.file_field_name, 40),
                    fields.join(","),
                    names.join(","),
                    req.cookies.len(),
                    content_len.saturating_sub(file_len.saturating_sub(current_offset))
                );
            }

            let tel_add_cb = self.telemetry_add_in_flight_cb;
            let upload_id_cstr = Arc::new(str_to_safe_cstr(&upload_id));
            let webview_id_cstr = Arc::new(str_to_safe_cstr(&session.webview_id));
            let request_id_cstr = Arc::new(str_to_safe_cstr(&req.request_id));
            let wvid_for_progress = session.webview_id.clone();
            let chunk_key_for_progress = chunk_key.clone();
            let sess_for_progress = Arc::clone(&session);
            let parked_for_progress = Arc::clone(&self.parked_webviews);
            let screen_off_for_progress = Arc::clone(&self.screen_is_off);
            let reported_for_progress = Arc::clone(&chunk_in_flight_reported);

            let stream = CountingBodyStream {
                fd,
                fd_read: self.fd_read,
                offset: req.slice_start.saturating_add(current_offset),
                end_offset: req.slice_start.saturating_add(file_len),
                prefix: prefix_bytes,
                suffix: suffix_bytes,
                sent_counter: Arc::clone(&sent_counter),
                last_activity_ms: Arc::clone(&last_activity_ms),
                body_writing_active: Arc::clone(&body_writing_active),
                body_finished_ms: Arc::clone(&body_finished_ms),
                start_instant: attempt_start,
                hasher: Arc::clone(&hasher),
                cancel_token: attempt_cancel.clone(),
                on_slice_sent: Arc::new(move |delta_bytes, sent_in_chunk| {
                    {
                        let mut inflight = sess_for_progress.in_flight_bytes.lock();
                        inflight.insert(chunk_key_for_progress.clone(), sent_in_chunk);
                    }
                    reported_for_progress.fetch_add(delta_bytes, Ordering::AcqRel);
                    let aggregate_sent = sess_for_progress.total_uploaded_bytes();
                    let unified_total = sess_for_progress.unified_total_bytes(aggregate_sent);
                    let now_ms = HistoryDb::now_ms();
                    let is_parked = !wvid_for_progress.is_empty()
                        && parked_for_progress.lock().contains(&wvid_for_progress);
                    let is_screen_off = screen_off_for_progress.load(Ordering::Acquire);
                    let (parked_bytes, screen_off_bytes) = sess_for_progress.record_progress_delta(
                        aggregate_sent,
                        is_parked,
                        is_screen_off,
                        now_ms,
                    );
                    // Stream every 64 KiB slice delta directly into lock-free C++20 TelemetryEngine
                    (tel_add_cb)(
                        upload_id_cstr.as_ptr(),
                        delta_bytes,
                        unified_total,
                        webview_id_cstr.as_ptr(),
                        request_id_cstr.as_ptr(),
                        sent_in_chunk,
                        file_len,
                        is_parked,
                        parked_bytes,
                        is_screen_off,
                        screen_off_bytes,
                        now_ms.max(0) as u64,
                    );
                }),
            };

            log::info!(
                "PutAirUpload: rust_attempt id={} attempt={}/{} host_kind={} proxy={} http={} content_len={}",
                upload_id, attempt_no, max_attempts,
                if is_onion_url { "onion" } else { "clearnet" },
                if tor_route_now { "socks5h" } else { "direct" },
                if force_http1 || tor_route_now { "1.1" } else { "auto" },
                content_len
            );

            let method = Method::from_bytes(req.method.as_bytes()).unwrap_or(Method::POST);
            let request_future = client
                .request(method, &req.target_url)
                .headers(headers)
                .body(Body::wrap_stream(stream))
                .send();

            // Per-chunk straggler watchdog started ONLY after acquiring the semaphore permit:
            // - Active-write progress timeout: 20s Direct / 45s Tor (resets on every 64 KB slice).
            // - Post-body response-header timeout: 25s Direct / 50s Tor after last byte is sent.
            // Firing `attempt_cancel` aborts `request_future` immediately via `tokio::select!`
            // so stalled HTTP/2 tail streams retry on a fresh TCP/HTTP1.1 socket in < 5s.
            let watchdog_activity = Arc::clone(&last_activity_ms);
            let watchdog_writing = Arc::clone(&body_writing_active);
            let watchdog_finished = Arc::clone(&body_finished_ms);
            let watchdog_cancel = attempt_cancel.clone();
            let stall_flag = Arc::new(AtomicBool::new(false));
            let stall_flag_task = Arc::clone(&stall_flag);
            let stall_reason = Arc::new(Mutex::new(String::new()));
            let stall_reason_task = Arc::clone(&stall_reason);
            let write_stall_ms = stall_threshold_secs.saturating_mul(1000);
            let header_timeout_ms = header_timeout_secs.saturating_mul(1000);
            let log_id = upload_id.clone();
            let log_sent = Arc::clone(&sent_counter);
            let log_session = Arc::clone(&session);
            let watchdog_handle = tokio::spawn(async move {
                let mut ticks: u64 = 0;
                let mut logged_bytes: u64 = 0;
                let mut ticker = tokio::time::interval(Duration::from_secs(1));
                loop {
                    ticker.tick().await;
                    if watchdog_cancel.is_cancelled() {
                        break;
                    }
                    let elapsed = attempt_start.elapsed().as_millis() as u64;
                    let finished_at = watchdog_finished.load(Ordering::Acquire);
                    if finished_at > 0 {
                        *log_session.phase.lock() = NetPhase::AwaitingReply;
                    }
                    ticks += 1;
                    if ticks % 5 == 0 {
                        let sent = log_sent.load(Ordering::Acquire).min(file_len);
                        log::info!(
                            "PutAirUpload: rust_progress id={} attempt={} sent={} total={} pct={} speed_bps={} idle_ms={}",
                            log_id, attempt_no, sent, file_len,
                            sent.saturating_mul(100) / file_len.max(1),
                            sent.saturating_sub(logged_bytes) / 5,
                            elapsed.saturating_sub(watchdog_activity.load(Ordering::Acquire))
                        );
                        logged_bytes = sent;
                    }
                    if finished_at > 0 {
                        if elapsed.saturating_sub(finished_at) >= header_timeout_ms {
                            *stall_reason_task.lock() = format!(
                                "{}s response-header timeout after last byte sent",
                                header_timeout_secs
                            );
                            stall_flag_task.store(true, Ordering::SeqCst);
                            watchdog_cancel.cancel();
                            break;
                        }
                    } else if watchdog_writing.load(Ordering::Acquire) {
                        let last = watchdog_activity.load(Ordering::Acquire);
                        if elapsed.saturating_sub(last) >= write_stall_ms {
                            *stall_reason_task.lock() = format!(
                                "{}s active-write stall watchdog triggered (0 B/s socket progress)",
                                stall_threshold_secs
                            );
                            stall_flag_task.store(true, Ordering::SeqCst);
                            watchdog_cancel.cancel();
                            break;
                        }
                    }
                }
            });

            enum AttemptOutcome {
                Response(Result<reqwest::Response, reqwest::Error>),
                WatchdogAborted,
                ParentCancelled,
            }

            let outcome = tokio::select! {
                biased;
                _ = parent_cancel.cancelled() => {
                    attempt_cancel_for_parent.cancel();
                    AttemptOutcome::ParentCancelled
                }
                _ = attempt_cancel.cancelled() => {
                    AttemptOutcome::WatchdogAborted
                }
                res = request_future => AttemptOutcome::Response(res),
            };

            attempt_cancel.cancel();
            watchdog_handle.abort();

            let req_result: Result<reqwest::Response, String> = match outcome {
                AttemptOutcome::ParentCancelled => {
                    drop(chunk_permit);
                    let to_rollback = chunk_in_flight_reported.swap(0, Ordering::AcqRel);
                    if to_rollback > 0 {
                        self.telemetry_rollback_in_flight(&upload_id, to_rollback);
                    }
                    if session.user_cancelled.load(Ordering::SeqCst) {
                        break;
                    }
                    session.in_flight_bytes.lock().insert(chunk_key.clone(), 0);
                    current_offset = 0;
                    continue;
                }
                AttemptOutcome::WatchdogAborted => {
                    let msg = stall_reason.lock().clone();
                    Err(if msg.is_empty() {
                        format!(
                            "{}s active-write stall watchdog triggered (aborted stale stream)",
                            stall_threshold_secs
                        )
                    } else {
                        msg
                    })
                }
                AttemptOutcome::Response(Ok(resp)) => Ok(resp),
                AttemptOutcome::Response(Err(e)) => {
                    let reason = stall_reason.lock().clone();
                    if stall_flag.load(Ordering::SeqCst) && !reason.is_empty() {
                        Err(reason)
                    } else {
                        Err(error_chain(e))
                    }
                }
            };

            match req_result {
                Ok(resp) => {
                    let status = resp.status().as_u16();
                    let resp_headers = resp.headers().clone();
                    let final_url = resp.url().to_string();
                    let body_read_timeout = Duration::from_secs(if tor_route_now { 45 } else { 20 });
                    let body_text = match tokio::time::timeout(body_read_timeout, resp.text()).await {
                        Ok(Ok(txt)) => txt,
                        _ => String::new(),
                    };
                    // Release socket permit as soon as HTTP response body has been read
                    drop(chunk_permit);
                    let header_text = |name: &str| {
                        resp_headers.get(name).and_then(|v| v.to_str().ok()).unwrap_or("").to_string()
                    };
                    let page_text = InspectorFixer::readable_text(&body_text);
                    log::info!(
                        "PutAirUpload: rust_http_resp id={} attempt={} status={} elapsed_ms={} ct={} srv={} text={}",
                        upload_id, attempt_no, status, attempt_start.elapsed().as_millis(),
                        header_text("content-type"), header_text("server"), one_line(&page_text, 300)
                    );

                    let server_acked_offset = InspectorFixer::parse_resumed_offset(&resp_headers);
                    if let Some(acked) = server_acked_offset {
                        current_offset = acked.min(file_len);
                    }

                    // 1. Success (2xx)
                    if (200..=299).contains(&status) {
                        chunk_succeeded = true;
                        end_log.reported = true;
                        log::info!(
                            "PutAirUpload: rust_done id={} attempt={} status={} sent={} elapsed_ms={}",
                            upload_id, attempt_no, status, sent_counter.load(Ordering::Acquire),
                            attempt_start.elapsed().as_millis()
                        );
                        let digest = hasher.lock().clone().finalize();
                        let sha_hex = hex::encode(digest);
                        *session.last_sha256.lock() = sha_hex.clone();

                        let clipped_resp: String = body_text.chars().take(4096).collect();
                        if !clipped_resp.is_empty() {
                            *session.last_response_body.lock() = clipped_resp.clone();
                        }

                        // Atomically move chunk bytes from in_flight_bytes into committed_bytes
                        let reported_in_flight = chunk_in_flight_reported.swap(0, Ordering::AcqRel);
                        {
                            let mut inflight = session.in_flight_bytes.lock();
                            inflight.remove(&chunk_key);
                        }
                        session
                            .completed_bytes
                            .fetch_add(file_len, Ordering::AcqRel);

                        let aggregate_uploaded = session.total_uploaded_bytes();
                        let expected_total = session.expected_total_bytes.load(Ordering::Acquire);
                        let explicit_complete =
                            session.explicit_session_complete.load(Ordering::Acquire);
                        let unified_total = session.unified_total_bytes(aggregate_uploaded);
                        self.telemetry_commit_chunk(
                            &upload_id,
                            reported_in_flight,
                            file_len,
                            unified_total,
                        );
                        let now_ms = HistoryDb::now_ms();
                        let is_parked = self.is_webview_parked(&session.webview_id);
                        let is_screen_off = self.is_screen_off();
                        let (parked_bytes, screen_off_bytes) = session.record_progress_delta(
                            aggregate_uploaded,
                            is_parked,
                            is_screen_off,
                            now_ms,
                        );
                        let (speed_bps, avg_bps, eta_sec) = session
                            .sample_ewma_speed_and_eta(aggregate_uploaded, unified_total);

                        let is_single_shot = req.is_single_shot
                            || session.is_single_shot.load(Ordering::Acquire);
                        let is_chunked = session.is_chunked.load(Ordering::Acquire)
                            && !is_single_shot;
                        let single_shot_complete = is_single_shot
                            || (!is_chunked
                                && is_byte_complete(
                                    aggregate_uploaded,
                                    expected_total,
                                    explicit_complete,
                                ));
                        let final_uploaded = if single_shot_complete {
                            let target_full = unified_total.max(aggregate_uploaded);
                            session.completed_bytes.fetch_max(target_full, Ordering::AcqRel);
                            target_full
                        } else {
                            aggregate_uploaded
                        };

                        let _ = self.db.update_progress(
                            &upload_id,
                            final_uploaded,
                            unified_total,
                            if single_shot_complete { 0 } else { speed_bps },
                            avg_bps,
                            if single_shot_complete { 0 } else { eta_sec },
                            parked_bytes,
                            screen_off_bytes,
                            now_ms,
                        );

                        if !clipped_resp.is_empty() {
                            let _ = self.db.update_final_response(&upload_id, &clipped_resp);
                        }

                        let single_shot_log = format!(
                            "HTTP {} accepted, local SHA-256 {}",
                            status,
                            &sha_hex[..sha_hex.len().min(16)]
                        );
                        if single_shot_complete {
                            session.finalize_gen.fetch_add(1, Ordering::AcqRel);
                            let _ = self.db.update_status_and_log(
                                &upload_id,
                                "COMPLETED",
                                "",
                                Some(&single_shot_log),
                                Some(&sha_hex),
                                Some(true),
                            );
                            self.cleanup_session_maps(&session, true);
                        }

                        let mut flat_headers = HashMap::new();
                        for (k, v) in resp_headers.iter() {
                            if let Ok(vs) = v.to_str() {
                                flat_headers.insert(k.as_str().to_string(), vs.to_string());
                            }
                        }
                        // A server may set several cookies; keep them all, one per line.
                        let cookies: Vec<&str> = resp_headers
                            .get_all("set-cookie")
                            .iter()
                            .filter_map(|v| v.to_str().ok())
                            .collect();
                        if !cookies.is_empty() {
                            flat_headers.insert("set-cookie".to_string(), cookies.join("\n"));
                        }
                        let redirected = Url::parse(&req.target_url)
                            .map_or(false, |u| u.as_str() != final_url);
                        if redirected {
                            flat_headers.insert("x-putair-redirected".to_string(), "1".to_string());
                        }
                        if let Some((_, page)) = req.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case("referer")) {
                            flat_headers.insert("x-putair-page".to_string(), page.clone());
                        }
                        // A whole web page is kept so it can be shown; other replies stay short.
                        let is_page = header_text("content-type").to_ascii_lowercase().starts_with("text/html");
                        let body_limit = if is_page { 256 * 1024 } else { 16384 };
                        log::info!(
                            "PutAirUpload: rust_result id={} redirected={} html={} cookies={} body_bytes={}",
                            upload_id, redirected, is_page, cookies.len(), body_text.len()
                        );

                        let ev = serde_json::json!({
                            "type": "complete",
                            "upload_id": upload_id,
                            "webview_id": session.webview_id,
                            "request_id": req.request_id,
                            "session_completed": single_shot_complete,
                            "uploaded_bytes": final_uploaded,
                            "total_bytes": unified_total,
                            "is_parked": is_parked,
                            "bytes_uploaded_while_parked": parked_bytes,
                            "is_screen_off": is_screen_off,
                            "bytes_uploaded_while_screen_off": screen_off_bytes,
                            "last_chunk_timestamp_ms": now_ms,
                            "status": status,
                            "headers": flat_headers,
                            "body": body_text.chars().take(body_limit).collect::<String>(),
                            "responseUrl": final_url,
                            "sha256": sha_hex
                        });
                        (self.emit_event)(&ev.to_string());
                        if single_shot_complete {
                            self.emit_status_event(&upload_id, "COMPLETED", &single_shot_log);
                            self.maybe_emit_webview_session_done(&session.webview_id);
                        }
                        break;
                    }

                    // 2. Mid-Upload CAPTCHA / Cloudflare Challenge Detection
                    if let Some(captcha) = InspectorFixer::detect_captcha(
                        status,
                        &resp_headers,
                        &body_text,
                        &req.target_url,
                    ) {
                        let to_rollback = chunk_in_flight_reported.swap(0, Ordering::AcqRel);
                        if to_rollback > 0 {
                            self.telemetry_rollback_in_flight(&upload_id, to_rollback);
                        }
                        session.in_flight_bytes.lock().insert(chunk_key.clone(), 0);
                        current_offset = server_acked_offset.unwrap_or(0).min(file_len);
                        control.paused.store(true, Ordering::SeqCst);
                        session.user_paused.store(true, Ordering::SeqCst);
                        let log_msg = format!(
                            "{} ({}) — paused at byte {} awaiting clearance cookies",
                            captcha.provider, captcha.reason, current_offset
                        );
                        let _ = self.db.update_status_and_log(
                            &upload_id,
                            "CAPTCHA_REQUIRED",
                            &captcha.reason,
                            Some(&log_msg),
                            None,
                            None,
                        );
                        let ev = serde_json::json!({
                            "type": "captcha_required",
                            "upload_id": upload_id,
                            "webview_id": session.webview_id,
                            "provider": captcha.provider,
                            "host_url": captcha.host_url,
                            "reason": captcha.reason,
                            "offset_bytes": current_offset
                        });
                        (self.emit_event)(&ev.to_string());
                        continue;
                    }

                    // 3. Transient or Terminal HTTP Error:
                    //    Retry silently inside Rust (up to 6 attempts, 500ms -> 8s jittered backoff,
                    //    fresh client + HTTP/1.1 fallback) without failing the JS Promise or logging
                    //    noisy false errors unless retries are exhausted.
                    let to_rollback = chunk_in_flight_reported.swap(0, Ordering::AcqRel);
                    if to_rollback > 0 {
                        self.telemetry_rollback_in_flight(&upload_id, to_rollback);
                    }
                    attempt += 1;
                    match InspectorFixer::classify_error(
                        attempt,
                        &page_text,
                        Some(status),
                        force_http1,
                        max_attempts,
                    ) {
                        RecoveryAction::RetryWithBackoff {
                            delay_ms,
                            force_http1: next_h1,
                            reason: _,
                        } => {
                            force_http1 = next_h1;
                            if server_acked_offset.is_none() {
                                current_offset = 0;
                                session.in_flight_bytes.lock().insert(chunk_key.clone(), 0);
                            }
                            self.announce_retry(&session, &upload_id, attempt_no, max_attempts, delay_ms, retry_reason("", Some(status)), current_offset);
                            tokio::select! {
                                _ = tokio::time::sleep(Duration::from_millis(delay_ms)) => {}
                                _ = parent_cancel.cancelled() => {}
                            }
                        }
                        RecoveryAction::FailTerminal(err)
                        | RecoveryAction::PauseForCaptcha(_, err) => {
                            log::warn!("PutAirUpload: rust_err id={} attempt={} code=http_{} elapsed_ms={} msg={}", upload_id, attempt_no, status, attempt_start.elapsed().as_millis(), one_line(&err, 360));
                            chunk_failed_terminal = true;
                            end_log.reported = true;
                            let _ = self.db.update_status_and_log(
                                &upload_id,
                                "FAILED",
                                &err,
                                Some(&err),
                                None,
                                None,
                            );
                            self.emit_error_event(
                                &upload_id,
                                &session.webview_id,
                                &req.request_id,
                                &err,
                            );
                            break;
                        }
                    }
                }
                Err(err_str) => {
                    // Immediately release socket concurrency permit before retrying on a fresh socket
                    drop(chunk_permit);

                    // Cleanly roll back ONLY this failed attempt's in_flight_bytes before retrying
                    let to_rollback = chunk_in_flight_reported.swap(0, Ordering::AcqRel);
                    if to_rollback > 0 {
                        self.telemetry_rollback_in_flight(&upload_id, to_rollback);
                    }
                    attempt += 1;

                    let sent = sent_counter.load(Ordering::Acquire);
                    log::warn!(
                        "PutAirUpload: rust_attempt_err id={} attempt={} sent={}/{} elapsed_ms={} msg={}",
                        upload_id, attempt_no, sent, file_len, attempt_start.elapsed().as_millis(),
                        one_line(&err_str, 400)
                    );
                    unanswered_full_sends = if sent >= file_len { unanswered_full_sends + 1 } else { 0 };
                    let action = if unanswered_full_sends >= 2 {
                        RecoveryAction::FailTerminal(format!(
                            "The whole file was sent twice with no reply. Check whether it arrived before uploading again. ({})",
                            err_str
                        ))
                    } else {
                        InspectorFixer::classify_error(attempt, &err_str, None, force_http1, max_attempts)
                    };
                    match action {
                        RecoveryAction::RetryWithBackoff {
                            delay_ms,
                            force_http1: next_h1,
                            reason: _,
                        } => {
                            force_http1 = next_h1;
                            // Re-stream this exact chunk silently from slice_start inside Rust with a
                            // fresh client/HTTP1.1 fallback without rejecting the JS Promise or logging
                            // noisy false errors during brief background network handoffs.
                            current_offset = 0;
                            session.in_flight_bytes.lock().insert(chunk_key.clone(), 0);
                            self.announce_retry(&session, &upload_id, attempt_no, max_attempts, delay_ms, retry_reason(&err_str, None), current_offset);
                            tokio::select! {
                                _ = tokio::time::sleep(Duration::from_millis(delay_ms)) => {}
                                _ = parent_cancel.cancelled() => {}
                            }
                        }
                        RecoveryAction::FailTerminal(err)
                        | RecoveryAction::PauseForCaptcha(_, err) => {
                            let tor = self.tor_cfg.read().clone();
                            let (_healthy, probe_msg) = InspectorFixer::probe_route_health(
                                tor.enabled,
                                &tor.socks_host,
                                tor.socks_port,
                            )
                            .await;
                            log::warn!("PutAirUpload: rust_err id={} attempt={} code={} elapsed_ms={} msg={}", upload_id, attempt_no, retry_reason(&err_str, None).0, attempt_start.elapsed().as_millis(), one_line(&err, 360));
                            chunk_failed_terminal = true;
                            end_log.reported = true;
                            let _ = self.db.update_status_and_log(
                                &upload_id,
                                "FAILED",
                                &err,
                                Some(&format!("{} | {}", probe_msg, err)),
                                None,
                                None,
                            );
                            self.emit_error_event(
                                &upload_id,
                                &session.webview_id,
                                &req.request_id,
                                &err,
                            );
                            break;
                        }
                    }
                }
            }
        }

        // Safety rollback for any uncommitted in-flight bytes if the loop exited via cancel/error
        let leftover_in_flight = chunk_in_flight_reported.swap(0, Ordering::AcqRel);
        if leftover_in_flight > 0 {
            self.telemetry_rollback_in_flight(&upload_id, leftover_in_flight);
        }

        // Release per-chunk resources & close native fd cleanly via C++20 FdStreamer
        session.in_flight_bytes.lock().remove(&chunk_key);
        session.active_controls.lock().remove(&chunk_key);
        let remaining_in_flight = session
            .in_flight_chunks
            .fetch_sub(1, Ordering::AcqRel)
            .saturating_sub(1);
        self.adblock.unregister_active_upload_host(&req.target_url);

        let owned_fd = control.fd.swap(-1, Ordering::SeqCst);
        if owned_fd >= 0 {
            (self.fd_close)(owned_fd);
        }

        // Handle session-level completion / failure / strict idle timeout when no chunks remain in flight
        if remaining_in_flight == 0 {
            let uploaded = session.total_uploaded_bytes();
            let expected = session.expected_total_bytes.load(Ordering::Acquire);
            let explicit_complete = session.explicit_session_complete.load(Ordering::Acquire);
            let byte_complete = is_byte_complete(uploaded, expected, explicit_complete);
            let single_shot_done = (req.is_single_shot
                || session.is_single_shot.load(Ordering::Acquire))
                && chunk_succeeded;

            if single_shot_done
                || (!session.is_chunked.load(Ordering::Acquire) && byte_complete)
                || chunk_failed_terminal
            {
                self.cleanup_session_maps(&session, !chunk_failed_terminal);
                self.maybe_emit_webview_session_done(&session.webview_id);
            } else if chunk_succeeded
                && !session.user_paused.load(Ordering::Acquire)
                && !session.user_cancelled.load(Ordering::Acquire)
            {
                let finalize_token = session.finalize_gen.fetch_add(1, Ordering::AcqRel) + 1;
                let idle_secs = session.idle_timeout_secs.load(Ordering::Acquire).max(1);
                let delay = if byte_complete {
                    Duration::from_secs(idle_secs.min(GRACE_WINDOW_COMPLETE_SECS))
                } else {
                    // Never mark partial uploads COMPLETED: wait full idle timeout, then FAILED
                    Duration::from_secs(idle_secs)
                };
                self.schedule_session_finalization(
                    &rt,
                    Arc::clone(&session),
                    finalize_token,
                    delay,
                );
            }
        }
    }

    fn emit_status_event(&self, upload_id: &str, status: &str, message: &str) {
        let ev = serde_json::json!({
            "type": "status",
            "upload_id": upload_id,
            "status": status,
            "message": message
        });
        (self.emit_event)(&ev.to_string());
    }

    fn emit_error_event(&self, upload_id: &str, webview_id: &str, request_id: &str, error: &str) {
        let ev = serde_json::json!({
            "type": "error",
            "upload_id": upload_id,
            "webview_id": webview_id,
            "request_id": request_id,
            "error": error
        });
        (self.emit_event)(&ev.to_string());
    }
}

/// Pure-Rust classifier filtering out analytics, telemetry, captcha, payment, Mega `/cs` RPC,
/// thumbnail/preview, and small JSON/text API requests so Kotlin holds zero URL regexes.
fn is_ignored_http_upload_request(
    method_upper: &str,
    url: &str,
    content_length: i64,
    content_type: &str,
    content_range: &str,
    upload_offset: i64,
) -> bool {
    let lower_url = url.trim().to_ascii_lowercase();
    if !lower_url.starts_with("http://") && !lower_url.starts_with("https://") {
        return true;
    }

    let host = normalize_host(&lower_url);
    if host.is_empty() {
        return true;
    }

    // 1. Known analytics, telemetry, search, captcha, ad, and payment hosts
    const IGNORED_HOSTS: &[&str] = &[
        "duckduckgo.com",
        "improving.duckduckgo.com",
        "cloudflareinsights.com",
        "cloudflareinsights",
        "recaptcha",
        "hcaptcha",
        "razorpay.com",
        "razorpay",
        "stripe.com",
        "google-analytics.com",
        "google-analytics",
        "googletagmanager.com",
        "googletagmanager",
        "doubleclick.net",
        "doubleclick",
        "googlesyndication",
        "sentry.io",
        "sentry.",
        "unleash",
        "datadoghq",
        "amplitude.com",
        "mixpanel.com",
        "segment.io",
        "hotjar.com",
        "clarity.ms",
        "plausible.io",
        "intercom.io",
        "crisp.chat",
        "posthog.com",
        "fullstory.com",
        "bugsnag.com",
    ];
    if IGNORED_HOSTS.iter().any(|h| host == *h || host.contains(h)) {
        return true;
    }

    let path_only = Url::parse(&lower_url)
        .map(|u| u.path().to_string())
        .unwrap_or_else(|_| {
            let after_scheme = lower_url.split("://").nth(1).unwrap_or("");
            let path = after_scheme.split('/').skip(1).collect::<Vec<_>>().join("/");
            format!("/{}", path.split('?').next().unwrap_or(""))
        });

    // 2. Search/perf beacons, Mega JSON RPC (g.api.mega.co.nz/cs, /sc, /wsc) & universal telemetry
    if path_only == "/cs"
        || path_only.starts_with("/cs/")
        || path_only == "/sc"
        || path_only.starts_with("/sc/")
        || path_only == "/wsc"
        || path_only.starts_with("/wsc/")
        || lower_url.contains("g.api.mega.co.nz/cs")
        || path_only.contains("/t/perf")
        || path_only.contains("/t/webvitals")
        || path_only.contains("/t/apss_")
        || path_only.contains("/t/atbsi_")
        || path_only.contains("/t/tqpae")
        || lower_url.contains("webvitals")
        || path_only.contains("/csp-report")
        || path_only.contains("/telemetry")
        || path_only.contains("/analytics")
        || path_only.contains("/metrics")
        || path_only.contains("/beacon")
        || path_only == "/log"
        || path_only.starts_with("/log/")
        || path_only.ends_with("/log")
        || path_only.contains("/logs/")
        || path_only.contains("/events")
        || path_only == "/ping"
        || path_only.starts_with("/ping/")
        || path_only.ends_with("/ping")
    {
        return true;
    }

    // 3. Explicit gRPC-Web / RPC / thumbnail / preview / poster / cover / avatar endpoints
    if is_ignored_external_rpc_url(&lower_url)
        || lower_url.contains("/thumb")
        || lower_url.contains("thumbnail")
        || lower_url.contains("/preview")
        || lower_url.contains("/poster")
        || lower_url.contains("/cover")
        || lower_url.contains("/avatar")
    {
        return true;
    }

    let ct = content_type.trim().to_ascii_lowercase();
    if ct.contains("grpc") || ct.contains("protobuf") {
        return true;
    }
    let has_tus_or_range = upload_offset >= 0
        || !content_range.trim().is_empty()
        || ct.contains("offset+octet-stream");
    let is_binary_or_multipart = ct.contains("octet-stream")
        || ct.contains("multipart/form-data")
        || ct.starts_with("binary/")
        || ct.starts_with("video/")
        || ct.starts_with("audio/");
    let is_mega_storage = host.ends_with("userstorage.mega.co.nz");

    // 4. Auth / metadata / presign / control-plane paths (never ignore explicit TUS/range/binary chunks)
    if !has_tus_or_range && !is_binary_or_multipart && !is_mega_storage {
        const CONTROL_PATHS: &[&str] = &[
            "/auth",
            "/oauth",
            "/login",
            "/logout",
            "/srp",
            "/graphql",
            "/presign",
            "/pre-sign",
            "/upload/init",
            "/upload/start",
            "/upload/create",
            "/upload/complete",
            "/upload/commit",
            "/upload/finish",
            "/upload/finalize",
            "/multipart/init",
            "/multipart/complete",
            "/metadata",
            "/manifest",
            "/heartbeat",
        ];
        if CONTROL_PATHS.iter().any(|p| path_only.contains(p)) {
            return true;
        }
    }

    // 5. JSON / form / text control-plane calls (never ignore Mega userstorage or TUS/range)
    if !is_mega_storage && !has_tus_or_range {
        let is_json_or_form = ct.contains("application/json")
            || ct.contains("+json")
            || ct.contains("application/x-www-form-urlencoded")
            || ct.contains("application/graphql")
            || ct.contains("text/html");
        let is_text_plain = ct.starts_with("text/");
        if is_json_or_form && (content_length < 32_768) {
            return true;
        }
        if is_text_plain && content_length >= 0 && content_length < 32_768 {
            return true;
        }
        if method_upper == "POST" && is_text_plain && content_length < 0 {
            return true;
        }
    }

    false
}

/// Identifies explicit binary/cloud storage upload endpoints (Mega userstorage, SpaceByte storage,
/// Proton storage, S3/R2/GCS/B2/Azure/Spaces/Wasabi, `/storage/blocks`, `/tus/`).
fn is_known_binary_storage_upload_url(url: &str) -> bool {
    let lower_url = url.trim().to_ascii_lowercase();
    let host = normalize_host(&lower_url);
    if host.is_empty() {
        return false;
    }
    let path_only = Url::parse(&lower_url)
        .map(|u| u.path().to_string())
        .unwrap_or_default();

    if host.ends_with("userstorage.mega.co.nz")
        || host == "storage.spacebyte.cloud"
        || host.ends_with(".spacebyte.cloud")
        || host.contains("storage.proton.me")
        || host.contains("r2.cloudflarestorage.com")
        || host.contains("r2.dev")
        || host.contains(".amazonaws.com")
        || host.contains("storage.googleapis.com")
        || host.contains("backblazeb2.com")
        || host.contains("blob.core.windows.net")
        || host.contains("digitaloceanspaces.com")
        || host.contains("wasabisys.com")
        || host.contains("b-cdn.net")
        || path_only.contains("/storage/blocks")
        || path_only.contains("/tus/")
        || path_only == "/tus"
        || lower_url.contains("x-amz-signature=")
        || lower_url.contains("x-goog-signature=")
        || lower_url.contains("uploadid=")
    {
        return true;
    }
    false
}

/// Extracts the byte start offset from Mega.nz's chunk upload path:
/// `https://<server>.userstorage.mega.co.nz/ul/<token>/<byte_offset>`
fn parse_mega_upload_offset(url: &str) -> Option<u64> {
    let parsed = Url::parse(url.trim()).ok()?;
    let host = parsed.host_str()?.to_ascii_lowercase();
    if !host.ends_with("userstorage.mega.co.nz") {
        return None;
    }
    let segments: Vec<&str> = parsed.path().split('/').filter(|s| !s.is_empty()).collect();
    let ul_pos = segments.iter().position(|&s| s.eq_ignore_ascii_case("ul"))?;
    let offset_seg = segments.get(ul_pos + 2)?;
    offset_seg.parse::<u64>().ok()
}

/// Gate 3: Requires strict positive upload evidence before creating or activating a card from
/// `observe_http_upload`. A `POST` with `content_length <= 0`, `upload_offset < 0`, and empty
/// `content_range` MUST NEVER create a card or trigger `webview_parked` unless it explicitly
/// targets a real binary storage upload URL.
fn is_candidate_http_upload_request(
    method_upper: &str,
    _url: &str,
    content_length: i64,
    content_type: &str,
    has_tus_or_range: bool,
    is_known_storage_url: bool,
) -> bool {
    if is_known_storage_url {
        return true;
    }
    if has_tus_or_range {
        return true;
    }
    if method_upper == "POST" && content_length <= 0 {
        return false;
    }
    if method_upper == "PUT" || method_upper == "PATCH" {
        return true;
    }
    if content_length >= 32_768 {
        return true;
    }

    let ct = content_type.trim().to_ascii_lowercase();
    if content_length > 0
        && (ct.contains("octet-stream")
            || ct.contains("multipart/form-data")
            || ct.starts_with("binary/")
            || ct.starts_with("video/")
            || ct.starts_with("audio/")
            || ct.starts_with("application/zip")
            || ct.starts_with("application/pdf")
            || ct.starts_with("application/x-matroska"))
    {
        return true;
    }

    false
}

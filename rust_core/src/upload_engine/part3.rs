impl UploadEngine {

    /// Ingests real-time incremental `delta_bytes` from observed native XHR/Fetch uploads
    /// (Mega.nz `*.userstorage.mega.co.nz` encrypted chunks, SpaceByte S3/R2 `PUT`s,
    /// `fetch`-via-XHR streams, presigned cloud portals):
    /// - Strictly deduplicates 1 File = 1 Card keyed by `(webview_id, picked_file_id)`.
    /// - Immediately persists & emits an `ACTIVE` snapshot on first creation so the card
    ///   appears instantaneously in the `Uploading` tab.
    /// - Supports both single-shot (`is_single_shot && is_done` -> immediately `COMPLETED` at 100%)
    ///   and multi-chunk (accumulates `delta_bytes` monotonically, completing at `>= 99%` + 2s idle
    ///   or explicit `is_done`).
    /// - Feeds every `delta_bytes` directly into C++20 lock-free `TelemetryEngine` (120ms UI ticks).
    #[allow(clippy::too_many_arguments)]
    pub fn report_external_upload_progress(
        self: &Arc<Self>,
        rt: &tokio::runtime::Handle,
        webview_id: &str,
        picked_file_id: &str,
        file_name: &str,
        target_url: &str,
        delta_bytes: u64,
        body_size: u64,
        expected_total_bytes: u64,
        is_single_shot: bool,
        is_done: bool,
        is_failed: bool,
    ) -> Result<String, String> {
        let now = HistoryDb::now_ms();
        let wvid = webview_id.trim().to_string();
        let clean_url = target_url.trim().to_string();

        // Strict RPC / analytics gate: never create cards, heartbeats, or DB rows for gRPC/RPC pings.
        if is_ignored_external_rpc_url(&clean_url) {
            return Err("Ignored RPC or analytics endpoint".to_string());
        }
        // The browser engine's own connections to Orbot need the same cap as ours.
        if !is_done && !is_failed {
            limit_loopback_send_queue();
        }

        let root_domain = extract_root_domain(&clean_url);
        let picked_fallback = self.resolve_picked_file_fallback(&wvid, now);

        let resolved_picked_file_id = if !picked_file_id.trim().is_empty() {
            picked_file_id.trim().to_string()
        } else if let Some((ref pid, _, _)) = picked_fallback {
            pid.clone()
        } else {
            String::new()
        };
        if !resolved_picked_file_id.is_empty()
            && self.is_picked_id_completed(&resolved_picked_file_id, now)
        {
            return Err("Upload already completed for picked_file_id".to_string());
        }
        let sess_key = if !resolved_picked_file_id.is_empty() {
            format!("ext::{}", resolved_picked_file_id)
        } else if !root_domain.is_empty() {
            format!("ext::{}", root_domain)
        } else {
            String::new()
        };

        let resolved_real_name = if !is_generic_blob_name(file_name) {
            file_name
        } else if let Some((_, ref pname, _)) = picked_fallback {
            if !is_generic_blob_name(pname) {
                pname.as_str()
            } else {
                file_name
            }
        } else {
            file_name
        };
        let display_name = sanitize_display_name(file_name, resolved_real_name, &clean_url);
        let picked_total = picked_fallback.as_ref().map(|(_, _, sz)| *sz).unwrap_or(0);
        let expected_total = expected_total_bytes
            .max(picked_total)
            .max(body_size)
            .max(delta_bytes);

        // Strict unpicked gate: reject unpicked small payloads (< 64 KB) or synthetic *_upload_*.bin (< 256 KB).
        let is_synthetic_bin =
            is_synthetic_bin_upload_name(&display_name) || is_synthetic_bin_upload_name(file_name);
        if resolved_picked_file_id.is_empty()
            && (expected_total < 65_536 || (is_synthetic_bin && expected_total < 262_144))
        {
            return Err("Ignored unpicked small or synthetic non-upload".to_string());
        }

        let file_identity_key = build_file_identity_key(&wvid, &display_name, expected_total);

        if !wvid.is_empty() && !is_done && !is_failed {
            let mut hb = self.active_js_heartbeats.lock();
            let prev_count = hb.get(&wvid).map(|&(c, _)| c).unwrap_or(0);
            hb.insert(wvid.clone(), (prev_count.max(1), now));
        }

        let tor_enabled = self.tor_cfg.read().enabled;
        let route_badge = Self::compute_route_badge(&clean_url, tor_enabled);
        let raw_is_generic = is_generic_blob_name(file_name);

        let existing_record = self.find_parent_record(
            &wvid,
            &resolved_picked_file_id,
            &sess_key,
            &root_domain,
            &display_name,
            expected_total,
            !is_single_shot,
            raw_is_generic,
            now,
        );

        let initial_status = if is_failed {
            "FAILED"
        } else if is_done {
            "COMPLETED"
        } else {
            "ACTIVE"
        };

        let mut is_newly_created = false;
        let (upload_id, session) = if let Some(mut existing) = existing_record {
            if is_synthetic_fallback_name(&existing.file_name)
                && !is_synthetic_fallback_name(&display_name)
            {
                existing.file_name = display_name.clone();
            }
            if existing.webview_id.is_empty() && !wvid.is_empty() {
                existing.webview_id = wvid.clone();
            }
            if existing.picked_file_id.is_empty() && !resolved_picked_file_id.is_empty() {
                existing.picked_file_id = resolved_picked_file_id.clone();
            }
            if existing.parent_session_id.is_empty() && !sess_key.is_empty() {
                existing.parent_session_id = sess_key.clone();
            }
            if existing.aggregation_key.is_empty() && !sess_key.is_empty() {
                existing.aggregation_key = sess_key.clone();
            }
            if existing.root_domain.is_empty() && !root_domain.is_empty() {
                existing.root_domain = root_domain.clone();
            }
            if !clean_url.is_empty() && existing.target_url.is_empty() {
                existing.target_url = clean_url.clone();
            }

            let next_chunks = if delta_bytes > 0 {
                existing.chunk_count.saturating_add(1)
            } else {
                existing.chunk_count.max(1)
            };
            existing.chunk_count = next_chunks;
            existing.chunk_index = next_chunks;
            existing.total_chunks = existing.total_chunks.max(next_chunks);
            existing.total_bytes = existing.total_bytes.max(expected_total);
            existing.status = initial_status.to_string();
            existing.updated_at_ms = now;
            let _ = self.db.upsert(&existing);

            let merged_identity_key = file_identity_key.clone().or_else(|| {
                build_file_identity_key(&existing.webview_id, &existing.file_name, existing.total_bytes)
            });

            let sess = {
                let mut map = self.sessions.lock();
                if let Some(active_sess) = map.get(&existing.id) {
                    active_sess.is_chunked.store(true, Ordering::Release);
                    if let Some(ref fid_key) = merged_identity_key {
                        *active_sess.file_identity_key.lock() = Some(fid_key.clone());
                    }
                    active_sess
                        .expected_total_bytes
                        .fetch_max(existing.total_bytes, Ordering::AcqRel);
                    active_sess.chunk_count.store(next_chunks, Ordering::Release);
                    active_sess.finalize_gen.fetch_add(1, Ordering::AcqRel);
                    active_sess.user_cancelled.store(false, Ordering::Release);
                    active_sess
                        .last_chunk_timestamp_ms
                        .store(now, Ordering::Release);
                    Arc::clone(active_sess)
                } else {
                    let created = Arc::new(UploadSessionState::new(
                        existing.id.clone(),
                        existing.webview_id.clone(),
                        existing.picked_file_id.clone(),
                        existing.parent_session_id.clone(),
                        existing.root_domain.clone(),
                        merged_identity_key.clone(),
                        true,
                        is_single_shot,
                        existing.total_bytes,
                        existing.uploaded_bytes,
                        next_chunks,
                        existing.bytes_uploaded_while_parked,
                        existing.bytes_uploaded_while_screen_off,
                        existing.last_chunk_timestamp_ms.max(now),
                        SESSION_IDLE_TIMEOUT_SECS,
                    ));
                    self.telemetry_commit_chunk(
                        &existing.id,
                        0,
                        existing.uploaded_bytes,
                        existing.total_bytes,
                    );
                    map.insert(existing.id.clone(), Arc::clone(&created));
                    created
                }
            };

            if !existing.picked_file_id.is_empty() {
                self.picked_file_to_upload_id.lock().insert(
                    (sess.webview_id.clone(), existing.picked_file_id.clone()),
                    existing.id.clone(),
                );
            }
            if let Some(fid_key) = merged_identity_key {
                self.file_identity_to_upload_id
                    .lock()
                    .insert(fid_key, existing.id.clone());
            }
            if !sess_key.is_empty() {
                self.session_key_to_upload_id
                    .lock()
                    .insert((sess.webview_id.clone(), sess_key.clone()), existing.id.clone());
            }
            if !root_domain.is_empty() {
                self.domain_to_upload_id
                    .lock()
                    .insert((sess.webview_id.clone(), root_domain.clone()), (existing.id.clone(), now));
            }

            (existing.id, sess)
        } else {
            is_newly_created = true;
            let id = Uuid::new_v4().to_string();
            let resolved_session_key = if !sess_key.is_empty() {
                sess_key.clone()
            } else if !root_domain.is_empty() {
                format!("ext::{}::{}", root_domain, id)
            } else {
                format!("ext::{}", id)
            };

            let rec = UploadHistoryRecord {
                id: id.clone(),
                request_id: resolved_session_key.clone(),
                webview_id: wvid.clone(),
                picked_file_id: resolved_picked_file_id.clone(),
                parent_session_id: resolved_session_key.clone(),
                aggregation_key: resolved_session_key.clone(),
                root_domain: root_domain.clone(),
                file_name: display_name,
                target_url: clean_url.clone(),
                http_method: if is_chunked_endpoint_url(&clean_url) {
                    "POST".to_string()
                } else {
                    "PUT".to_string()
                },
                mime_type: "application/octet-stream".to_string(),
                status: initial_status.to_string(),
                route_badge,
                total_bytes: expected_total,
                uploaded_bytes: 0,
                speed_bps: 0,
                avg_speed_bps: 0,
                eta_seconds: 0,
                chunk_index: 1,
                total_chunks: 1,
                chunk_count: 1,
                sha256_hex: String::new(),
                sha256_verified: false,
                last_error: String::new(),
                final_response: String::new(),
                autofix_log: vec![format!(
                    "Observed browser stream attached ({} total)",
                    format_bytes_human(expected_total)
                )],
                bytes_uploaded_while_parked: 0,
                bytes_uploaded_while_screen_off: 0,
                last_chunk_timestamp_ms: now,
                created_at_ms: now,
                updated_at_ms: now,
            };
            let _ = self.db.upsert(&rec);

            let sess = Arc::new(UploadSessionState::new(
                id.clone(),
                wvid.clone(),
                resolved_picked_file_id.clone(),
                resolved_session_key.clone(),
                root_domain.clone(),
                file_identity_key.clone(),
                true,
                is_single_shot,
                expected_total,
                0,
                1,
                0,
                0,
                now,
                SESSION_IDLE_TIMEOUT_SECS,
            ));
            self.telemetry_commit_chunk(&id, 0, 0, expected_total);
            self.sessions.lock().insert(id.clone(), Arc::clone(&sess));
            if !resolved_picked_file_id.is_empty() {
                self.picked_file_to_upload_id
                    .lock()
                    .insert((wvid.clone(), resolved_picked_file_id), id.clone());
            }
            if let Some(fid_key) = file_identity_key {
                self.file_identity_to_upload_id
                    .lock()
                    .insert(fid_key, id.clone());
            }
            if !resolved_session_key.is_empty() {
                self.session_key_to_upload_id
                    .lock()
                    .insert((wvid.clone(), resolved_session_key), id.clone());
            }
            if !root_domain.is_empty() {
                self.domain_to_upload_id
                    .lock()
                    .insert((wvid.clone(), root_domain.clone()), (id.clone(), now));
            }
            (id, sess)
        };
        self.sync_native_active_flags();

        // Accumulate incremental delta_bytes atomically across chunks / progress events
        let prev_completed = if delta_bytes > 0 {
            session.completed_bytes.fetch_add(delta_bytes, Ordering::AcqRel)
        } else {
            session.completed_bytes.load(Ordering::Acquire)
        };
        let accumulated = prev_completed.saturating_add(delta_bytes);
        let base_total = session
            .expected_total_bytes
            .fetch_max(expected_total, Ordering::AcqRel)
            .max(expected_total);
        let unified_total = if base_total > 0 {
            // Avoid inflating total_bytes on minor framing/encryption overhead unless significantly exceeded
            if accumulated > base_total && is_within_size_tolerance(accumulated, base_total) {
                base_total
            } else {
                base_total.max(accumulated)
            }
        } else {
            accumulated
        };

        let complete_now = !is_failed && is_done && (is_single_shot || is_byte_complete(accumulated, unified_total, true));
        let target_uploaded = if complete_now {
            let final_val = unified_total.max(accumulated);
            session.completed_bytes.fetch_max(final_val, Ordering::AcqRel);
            final_val
        } else if unified_total > 0 {
            accumulated.min(unified_total)
        } else {
            accumulated
        };

        let telemetry_delta = if complete_now {
            target_uploaded.saturating_sub(prev_completed)
        } else {
            delta_bytes
        };

        let is_parked = self.is_webview_parked(&session.webview_id);
        let is_screen_off = self.is_screen_off();
        let (parked_bytes, screen_off_bytes) =
            session.record_progress_delta(target_uploaded, is_parked, is_screen_off, now);

        if telemetry_delta > 0 || is_newly_created {
            let upload_id_cstr = str_to_safe_cstr(&upload_id);
            let webview_id_cstr = str_to_safe_cstr(&session.webview_id);
            let request_id_cstr = str_to_safe_cstr(&sess_key);
            (self.telemetry_add_in_flight_cb)(
                upload_id_cstr.as_ptr(),
                telemetry_delta,
                unified_total,
                webview_id_cstr.as_ptr(),
                request_id_cstr.as_ptr(),
                target_uploaded,
                unified_total,
                is_parked,
                parked_bytes,
                is_screen_off,
                screen_off_bytes,
                now.max(0) as u64,
            );
            self.telemetry_commit_chunk(&upload_id, telemetry_delta, telemetry_delta, unified_total);
        }

        let (speed_bps, avg_bps, eta_sec) =
            session.sample_ewma_speed_and_eta(target_uploaded, unified_total);

        let _ = self.db.update_progress(
            &upload_id,
            target_uploaded,
            unified_total,
            if complete_now || is_failed { 0 } else { speed_bps },
            avg_bps,
            if complete_now || is_failed { 0 } else { eta_sec },
            parked_bytes,
            screen_off_bytes,
            now,
        );

        if is_newly_created && !complete_now && !is_failed {
            self.emit_status_event(&upload_id, "ACTIVE", "Upload started");
        }

        if is_failed {
            session.finalize_gen.fetch_add(1, Ordering::AcqRel);
            let reason = format!(
                "Browser upload interrupted at {} / {}",
                format_bytes_human(target_uploaded),
                format_bytes_human(unified_total)
            );
            let _ = self.db.update_status_and_log(
                &upload_id,
                "FAILED",
                &reason,
                Some(&reason),
                None,
                None,
            );
            self.cleanup_session_maps(&session, false);
            self.emit_status_event(&upload_id, "FAILED", &reason);
            self.emit_error_event(&upload_id, &session.webview_id, &sess_key, &reason);
            self.maybe_emit_webview_session_done(&session.webview_id);
        } else if complete_now {
            session.explicit_session_complete.store(true, Ordering::Release);
            session.finalize_gen.fetch_add(1, Ordering::AcqRel);
            let chunks = session.chunk_count.load(Ordering::Acquire);
            let log_msg = if screen_off_bytes > 0 && parked_bytes > 0 {
                format!(
                    "Upload completed ({} chunks, {} — {} while locked, {} while parked)",
                    chunks,
                    format_bytes_human(target_uploaded),
                    format_bytes_human(screen_off_bytes),
                    format_bytes_human(parked_bytes)
                )
            } else if screen_off_bytes > 0 {
                format!(
                    "Upload completed ({} chunks, {} — {} uploaded while screen off)",
                    chunks,
                    format_bytes_human(target_uploaded),
                    format_bytes_human(screen_off_bytes)
                )
            } else if parked_bytes > 0 {
                format!(
                    "Upload completed ({} chunks, {} — {} transferred while parked)",
                    chunks,
                    format_bytes_human(target_uploaded),
                    format_bytes_human(parked_bytes)
                )
            } else {
                format!(
                    "Upload completed ({} chunks, {})",
                    chunks,
                    format_bytes_human(target_uploaded)
                )
            };
            let _ = self.db.update_status_and_log(
                &upload_id,
                "COMPLETED",
                "",
                Some(&log_msg),
                None,
                None,
            );
            self.cleanup_session_maps(&session, true);
            let ev = serde_json::json!({
                "type": "complete",
                "upload_id": upload_id,
                "webview_id": session.webview_id,
                "request_id": sess_key,
                "session_completed": true,
                "uploaded_bytes": target_uploaded,
                "total_bytes": unified_total,
                "is_parked": is_parked,
                "bytes_uploaded_while_parked": parked_bytes,
                "is_screen_off": is_screen_off,
                "bytes_uploaded_while_screen_off": screen_off_bytes,
                "last_chunk_timestamp_ms": now,
                "status": 200,
                "headers": {},
                "body": "",
                "sha256": ""
            });
            (self.emit_event)(&ev.to_string());
            self.emit_status_event(&upload_id, "COMPLETED", &log_msg);
            self.maybe_emit_webview_session_done(&session.webview_id);
        } else {
            let next_gen = session.finalize_gen.fetch_add(1, Ordering::AcqRel) + 1;
            let delay = if is_byte_complete(target_uploaded, unified_total, false) {
                Duration::from_secs(GRACE_WINDOW_COMPLETE_SECS)
            } else {
                Duration::from_secs(session.idle_timeout_secs.load(Ordering::Acquire).max(1))
            };
            self.schedule_session_finalization(rt, Arc::clone(&session), next_gen, delay);
        }

        Ok(upload_id)
    }

    /// Native HTTP upload classifier and session activator invoked off the UI thread from BOTH
    /// `WebViewClient.shouldInterceptRequest` AND `ServiceWorkerClient.shouldInterceptRequest`.
    ///
    /// Performs **ALL** URL/host/header classification, thumbnail/analytics filtering, TUS
    /// `Upload-Offset` / `Content-Range` parsing, omitted `Content-Length` handling (`-1` or `0`),
    /// and strict `(webview_id, picked_file_id)` 1-file deduplication inside Rust.
    #[allow(clippy::too_many_arguments)]
    pub fn observe_http_upload(
        self: &Arc<Self>,
        rt: &tokio::runtime::Handle,
        webview_id: &str,
        method: &str,
        url: &str,
        content_length: i64,
        content_type: &str,
        content_range: &str,
        upload_offset: i64,
    ) -> Result<Option<String>, String> {
        let now = HistoryDb::now_ms();
        let clean_url = url.trim().to_string();
        if clean_url.is_empty() {
            return Ok(None);
        }
        let http_method = method.trim().to_ascii_uppercase();
        if http_method != "POST" && http_method != "PUT" && http_method != "PATCH" {
            return Ok(None);
        }

        // Rule 2: Always reject analytics, telemetry, search beacons, Mega /cs RPC, thumbnails, & JSON/text APIs
        if is_ignored_http_upload_request(
            &http_method,
            &clean_url,
            content_length,
            content_type,
            content_range,
            upload_offset,
        ) {
            return Ok(None);
        }

        let has_tus_or_range = upload_offset >= 0
            || !content_range.trim().is_empty()
            || content_type
                .to_ascii_lowercase()
                .contains("offset+octet-stream");
        let is_known_storage_url = is_known_binary_storage_upload_url(&clean_url);

        // Rule 3: Require positive upload evidence (NEVER let bare POST with len<=0, offset<0,
        // empty range, and no binary/multipart content-type create a fake card or park a WebView,
        // unless it targets an explicit binary storage upload endpoint).
        if !is_candidate_http_upload_request(
            &http_method,
            &clean_url,
            content_length,
            content_type,
            has_tus_or_range,
            is_known_storage_url,
        ) {
            return Ok(None);
        }

        // Gate 1: Exact webview_id ownership — NEVER leak a picked file from another WebView!
        let Some((wvid, picked_id, picked_name, picked_size, origin_host)) =
            self.resolve_observe_owner(webview_id, is_known_storage_url, now)
        else {
            return Ok(None);
        };

        // Never resurrect or duplicate a card after its picked_file_id has reached a terminal state
        if !picked_id.is_empty() && self.is_picked_id_completed(&picked_id, now) {
            return Ok(None);
        }

        // Gate 4: No Cross-Origin Hijack — ignore if webview_id's current page host no longer
        // matches the origin_host where file_picked occurred (unless targeting a recognized
        // external storage host like storage.spacebyte.cloud, userstorage.mega.co.nz, R2, or S3).
        if !origin_host.is_empty() && !is_known_storage_url {
            let current_host = self
                .webview_current_hosts
                .lock()
                .get(&wvid)
                .cloned()
                .unwrap_or_default();
            if !current_host.is_empty()
                && extract_root_domain(&current_host) != extract_root_domain(&origin_host)
            {
                return Ok(None);
            }
        }

        let positive_cl = if content_length > 0 {
            content_length as u64
        } else {
            0u64
        };
        let (range_start, _range_end, range_total) =
            parse_content_range_header(content_range).unwrap_or((0, 0, 0));
        let tus_offset = if upload_offset >= 0 {
            upload_offset as u64
        } else {
            0u64
        };
        let mega_url_offset = parse_mega_upload_offset(&clean_url).unwrap_or(0);

        let offset_floor = range_start.max(tus_offset).max(mega_url_offset);
        let expected_total = picked_size
            .max(range_total)
            .max(positive_cl)
            .max(offset_floor);
        let root_domain = extract_root_domain(&clean_url);
        let sess_key = format!("ext::{}", picked_id);
        let display_name = sanitize_display_name(&picked_name, &picked_name, &clean_url);
        let file_identity_key = build_file_identity_key(&wvid, &display_name, expected_total);

        {
            let mut hb = self.active_js_heartbeats.lock();
            let prev_count = hb.get(&wvid).map(|&(c, _)| c).unwrap_or(0);
            hb.insert(wvid.clone(), (prev_count.max(1), now));
        }

        let tor_enabled = self.tor_cfg.read().enabled;
        let route_badge = Self::compute_route_badge(&clean_url, tor_enabled);
        let normalized_mime = if content_type.trim().is_empty() {
            "application/octet-stream".to_string()
        } else {
            content_type
                .split(';')
                .next()
                .unwrap_or("application/octet-stream")
                .trim()
                .to_string()
        };

        let existing_record = self.find_parent_record(
            &wvid,
            &picked_id,
            &sess_key,
            &root_domain,
            &display_name,
            expected_total,
            true,
            false,
            now,
        );

        let mut is_newly_created = false;
        let (upload_id, session) = if let Some(mut existing) = existing_record {
            existing.total_bytes = existing.total_bytes.max(expected_total);
            existing.updated_at_ms = now;
            if existing.target_url.is_empty() {
                existing.target_url = clean_url.clone();
            }
            if existing.status == "QUEUED" {
                existing.status = "ACTIVE".to_string();
            }
            let _ = self.db.upsert(&existing);

            let merged_identity_key = file_identity_key.clone().or_else(|| {
                build_file_identity_key(
                    &existing.webview_id,
                    &existing.file_name,
                    existing.total_bytes,
                )
            });

            let sess = {
                let mut map = self.sessions.lock();
                if let Some(active_sess) = map.get(&existing.id) {
                    active_sess.is_chunked.store(true, Ordering::Release);
                    active_sess
                        .expected_total_bytes
                        .fetch_max(existing.total_bytes, Ordering::AcqRel);
                    active_sess.finalize_gen.fetch_add(1, Ordering::AcqRel);
                    active_sess
                        .last_chunk_timestamp_ms
                        .store(now, Ordering::Release);
                    Arc::clone(active_sess)
                } else {
                    let created = Arc::new(UploadSessionState::new(
                        existing.id.clone(),
                        existing.webview_id.clone(),
                        existing.picked_file_id.clone(),
                        existing.parent_session_id.clone(),
                        existing.root_domain.clone(),
                        merged_identity_key.clone(),
                        true,
                        false,
                        existing.total_bytes,
                        existing.uploaded_bytes,
                        existing.chunk_count.max(1),
                        existing.bytes_uploaded_while_parked,
                        existing.bytes_uploaded_while_screen_off,
                        existing.last_chunk_timestamp_ms.max(now),
                        SESSION_IDLE_TIMEOUT_SECS,
                    ));
                    map.insert(existing.id.clone(), Arc::clone(&created));
                    created
                }
            };
            self.picked_file_to_upload_id
                .lock()
                .insert((sess.webview_id.clone(), picked_id.clone()), existing.id.clone());
            (existing.id, sess)
        } else {
            is_newly_created = true;
            let id = Uuid::new_v4().to_string();
            let rec = UploadHistoryRecord {
                id: id.clone(),
                request_id: sess_key.clone(),
                webview_id: wvid.clone(),
                picked_file_id: picked_id.clone(),
                parent_session_id: sess_key.clone(),
                aggregation_key: sess_key.clone(),
                root_domain: root_domain.clone(),
                file_name: display_name,
                target_url: clean_url.clone(),
                http_method: http_method.clone(),
                mime_type: normalized_mime,
                status: "ACTIVE".to_string(),
                route_badge,
                total_bytes: expected_total,
                uploaded_bytes: offset_floor.min(expected_total),
                speed_bps: 0,
                avg_speed_bps: 0,
                eta_seconds: 0,
                chunk_index: 1,
                total_chunks: 1,
                chunk_count: 1,
                sha256_hex: String::new(),
                sha256_verified: false,
                last_error: String::new(),
                final_response: String::new(),
                autofix_log: vec![format!(
                    "Native {} upload observed ({} total)",
                    http_method,
                    format_bytes_human(expected_total)
                )],
                bytes_uploaded_while_parked: 0,
                bytes_uploaded_while_screen_off: 0,
                last_chunk_timestamp_ms: now,
                created_at_ms: now,
                updated_at_ms: now,
            };
            let _ = self.db.upsert(&rec);

            let sess = Arc::new(UploadSessionState::new(
                id.clone(),
                wvid.clone(),
                picked_id.clone(),
                sess_key.clone(),
                root_domain.clone(),
                file_identity_key.clone(),
                true,
                false,
                expected_total,
                0,
                1,
                0,
                0,
                now,
                SESSION_IDLE_TIMEOUT_SECS,
            ));
            self.sessions.lock().insert(id.clone(), Arc::clone(&sess));
            self.picked_file_to_upload_id
                .lock()
                .insert((wvid.clone(), picked_id.clone()), id.clone());
            if let Some(fid_key) = file_identity_key {
                self.file_identity_to_upload_id
                    .lock()
                    .insert(fid_key, id.clone());
            }
            self.session_key_to_upload_id
                .lock()
                .insert((wvid.clone(), sess_key.clone()), id.clone());
            if !root_domain.is_empty() {
                self.domain_to_upload_id
                    .lock()
                    .insert((wvid.clone(), root_domain), (id.clone(), now));
            }
            (id, sess)
        };
        self.sync_native_active_flags();

        // Advance progress monotonically from TUS Upload-Offset / Content-Range without ever
        // double-counting live JS delta_bytes.
        let prev_completed = session.completed_bytes.load(Ordering::Acquire);
        let floor_uploaded = if offset_floor > prev_completed {
            session.completed_bytes.fetch_max(offset_floor, Ordering::AcqRel);
            offset_floor
        } else {
            prev_completed
        };
        let unified_total = session
            .expected_total_bytes
            .fetch_max(expected_total, Ordering::AcqRel)
            .max(expected_total)
            .max(floor_uploaded);
        let delta = floor_uploaded.saturating_sub(prev_completed);
        let is_parked = self.is_webview_parked(&session.webview_id);
        let is_screen_off = self.is_screen_off();
        let (parked_bytes, screen_off_bytes) =
            session.record_progress_delta(floor_uploaded, is_parked, is_screen_off, now);

        if is_newly_created || delta > 0 {
            let upload_id_cstr = str_to_safe_cstr(&upload_id);
            let webview_id_cstr = str_to_safe_cstr(&session.webview_id);
            let request_id_cstr = str_to_safe_cstr(&sess_key);
            (self.telemetry_add_in_flight_cb)(
                upload_id_cstr.as_ptr(),
                delta,
                unified_total,
                webview_id_cstr.as_ptr(),
                request_id_cstr.as_ptr(),
                floor_uploaded,
                unified_total,
                is_parked,
                parked_bytes,
                is_screen_off,
                screen_off_bytes,
                now.max(0) as u64,
            );
            self.telemetry_commit_chunk(&upload_id, delta, delta, unified_total);
            let (speed_bps, avg_bps, eta_sec) =
                session.sample_ewma_speed_and_eta(floor_uploaded, unified_total);
            let _ = self.db.update_progress(
                &upload_id,
                floor_uploaded,
                unified_total,
                speed_bps,
                avg_bps,
                eta_sec,
                parked_bytes,
                screen_off_bytes,
                now,
            );
        }

        if is_newly_created {
            self.emit_status_event(&upload_id, "ACTIVE", "Native upload observed");
        }

        let next_gen = session.finalize_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let idle_delay = Duration::from_secs(session.idle_timeout_secs.load(Ordering::Acquire).max(1));
        self.schedule_session_finalization(rt, Arc::clone(&session), next_gen, idle_delay);

        Ok(Some(upload_id))
    }

    /// Legacy wrapper delegating directly to `observe_http_upload`.
    pub fn on_native_upload_observed(
        self: &Arc<Self>,
        rt: &tokio::runtime::Handle,
        webview_id: &str,
        url: &str,
        method: &str,
        content_length: u64,
        content_range: &str,
    ) -> Result<String, String> {
        let cl_i64 = if content_length > 0 {
            content_length.min(i64::MAX as u64) as i64
        } else {
            -1
        };
        match self.observe_http_upload(
            rt,
            webview_id,
            method,
            url,
            cl_i64,
            "",
            content_range,
            -1,
        )? {
            Some(id) => Ok(id),
            None => Err("Ignored or no active picked file".to_string()),
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn find_parent_record(
        &self,
        webview_id: &str,
        picked_file_id: &str,
        parent_session_key: &str,
        root_domain: &str,
        display_name: &str,
        expected_total_bytes: u64,
        is_chunk_like: bool,
        raw_is_generic: bool,
        now_ms: i64,
    ) -> Option<UploadHistoryRecord> {
        // 0. HARD 1-File = 1-Card INVARIANT:
        //    Match strictly by (webview_id, picked_file_id) FIRST — NEVER create a second
        //    row in memory or SQLite for the same picked file across different hosts or methods.
        if !picked_file_id.trim().is_empty() {
            let pid = picked_file_id.trim();
            if let Some(existing_id) = self
                .picked_file_to_upload_id
                .lock()
                .get(&(webview_id.to_string(), pid.to_string()))
                .cloned()
            {
                if let Ok(Some(rec)) = self.db.get_by_id(&existing_id) {
                    if rec.status != "CANCELLED" {
                        return Some(rec);
                    }
                }
            }
            if let Ok(Some(rec)) = self.db.find_by_picked_file_id(webview_id, pid) {
                return Some(rec);
            }
        }

        // 0b. Host-agnostic fallback deduplication by (webview_id, real_file_name_lower, expected_total_bytes ± 1%)
        //     Prevents creating 2 cards when an API host + storage host (e.g. SpaceByte/S3/R2) both upload.
        if !is_synthetic_fallback_name(display_name) && expected_total_bytes > 0 {
            let lower_name = display_name.trim().to_ascii_lowercase();
            let matched_id = {
                let guard = self.file_identity_to_upload_id.lock();
                guard
                    .get(&(webview_id.to_string(), lower_name.clone(), expected_total_bytes))
                    .cloned()
                    .or_else(|| {
                        guard.iter().find_map(|((w, n, sz), uid)| {
                            if w == webview_id
                                && n == &lower_name
                                && is_within_size_tolerance(*sz, expected_total_bytes)
                            {
                                Some(uid.clone())
                            } else {
                                None
                            }
                        })
                    })
            };
            if let Some(existing_id) = matched_id {
                if let Ok(Some(rec)) = self.db.get_by_id(&existing_id) {
                    if matches!(
                        rec.status.as_str(),
                        "ACTIVE" | "QUEUED" | "PAUSED" | "CAPTCHA_REQUIRED"
                    ) {
                        return Some(rec);
                    }
                }
            }
            if let Ok(Some(rec)) = self.db.find_by_file_identity(
                webview_id,
                display_name,
                expected_total_bytes,
                BLOB_BURST_WINDOW_MS,
            ) {
                return Some(rec);
            }
        }

        // 1. Exact in-memory (webview_id, parent_session_id) lookup -> DB row
        if !parent_session_key.is_empty() {
            if let Some(existing_id) = self
                .session_key_to_upload_id
                .lock()
                .get(&(webview_id.to_string(), parent_session_key.to_string()))
                .cloned()
            {
                if let Ok(Some(rec)) = self.db.get_by_id(&existing_id) {
                    if rec.status != "CANCELLED" {
                        return Some(rec);
                    }
                }
            }
            if let Ok(Some(rec)) = self.db.find_by_parent_session(
                webview_id,
                parent_session_key,
                BLOB_BURST_WINDOW_MS,
            ) {
                return Some(rec);
            }
        }

        // 2. Fallback: active blob burst on the same (webview_id, root_domain) within 120s
        if (is_chunk_like || raw_is_generic) && !root_domain.is_empty() {
            let cached_domain_id = {
                let guard = self.domain_to_upload_id.lock();
                guard
                    .get(&(webview_id.to_string(), root_domain.to_string()))
                    .and_then(|(id, ts)| {
                        if now_ms.saturating_sub(*ts) <= BLOB_BURST_WINDOW_MS {
                            Some(id.clone())
                        } else {
                            None
                        }
                    })
            };
            if let Some(did) = cached_domain_id {
                if let Ok(Some(rec)) = self.db.get_by_id(&did) {
                    if matches!(
                        rec.status.as_str(),
                        "ACTIVE" | "QUEUED" | "PAUSED" | "CAPTCHA_REQUIRED"
                    ) {
                        return Some(rec);
                    }
                }
            }
            if let Ok(Some(rec)) =
                self.db
                    .find_recent_blob_burst(webview_id, root_domain, BLOB_BURST_WINDOW_MS)
            {
                return Some(rec);
            }
        }

        None
    }

    /// Invoked when the browser JS upload hook emits a session heartbeat so Rust tracks
    /// active JS chunker sessions per `webview_id`, extends the grace window while
    /// WebWorkers encrypt the next block, or closes cleanly at 0.
    pub fn notify_web_heartbeat(
        self: &Arc<Self>,
        rt: &tokio::runtime::Handle,
        webview_id: &str,
        session_id: &str,
        active_count: i32,
    ) -> bool {
        let wvid = webview_id.trim();
        let now = HistoryDb::now_ms();
        if !wvid.is_empty() {
            let mut hb = self.active_js_heartbeats.lock();
            if active_count > 0 {
                hb.insert(wvid.to_string(), (active_count, now));
            } else {
                hb.remove(wvid);
            }
        }
        self.sync_native_active_flags();

        let upload_id = if !session_id.is_empty() {
            self.session_key_to_upload_id
                .lock()
                .get(&(wvid.to_string(), session_id.to_string()))
                .cloned()
        } else {
            None
        };

        let Some(uid) = upload_id else {
            if active_count <= 0 && !wvid.is_empty() {
                self.maybe_emit_webview_session_done(wvid);
            }
            return false;
        };

        let session = self.sessions.lock().get(&uid).cloned();
        let Some(sess) = session else {
            if active_count <= 0 && !wvid.is_empty() {
                self.maybe_emit_webview_session_done(wvid);
            }
            return false;
        };

        if active_count > 0 {
            sess.finalize_gen.fetch_add(1, Ordering::AcqRel);
            if !sess.root_domain.is_empty() {
                self.domain_to_upload_id.lock().insert(
                    (sess.webview_id.clone(), sess.root_domain.clone()),
                    (uid, now),
                );
            }
            true
        } else if sess.in_flight_chunks.load(Ordering::Acquire) == 0 {
            let finalize_token = sess.finalize_gen.fetch_add(1, Ordering::AcqRel) + 1;
            let uploaded = sess.total_uploaded_bytes();
            let expected = sess.expected_total_bytes.load(Ordering::Acquire);
            let explicit = sess.explicit_session_complete.load(Ordering::Acquire);
            let idle_secs = sess.idle_timeout_secs.load(Ordering::Acquire).max(1);
            let delay = if is_byte_complete(uploaded, expected, explicit) {
                Duration::from_secs(2)
            } else {
                Duration::from_secs(idle_secs)
            };
            self.schedule_session_finalization(rt, sess, finalize_token, delay);
            true
        } else {
            true
        }
    }

    pub fn control_upload(&self, upload_id: &str, action: i32) -> bool {
        let clean_id = upload_id.trim();
        if clean_id.is_empty() {
            return false;
        }
        let maybe_session = self.sessions.lock().get(clean_id).cloned();

        match action {
            0 => {
                // PAUSE entire unified session (keeps card in-place inside Uploading tab)
                if let Some(session) = maybe_session {
                    session.user_paused.store(true, Ordering::SeqCst);
                    let controls: Vec<Arc<ActiveTaskControl>> =
                        session.active_controls.lock().values().cloned().collect();
                    for ctrl in &controls {
                        ctrl.paused.store(true, Ordering::SeqCst);
                        ctrl.cancel_token.lock().cancel();
                    }
                }
                let updated = self
                    .db
                    .update_status_and_log(
                        clean_id,
                        "PAUSED",
                        "",
                        Some("Paused by user — offset preserved"),
                        None,
                        None,
                    )
                    .ok()
                    .flatten()
                    .is_some();
                self.emit_status_event(clean_id, "PAUSED", "Paused by user");
                updated
            }
            1 => {
                // RESUME entire unified session (keeps card in-place inside Uploading tab)
                if maybe_session.is_none() {
                    let _ = self.db.update_status_and_log(
                        clean_id,
                        "FAILED",
                        "Upload was interrupted. Select the file again to restart.",
                        None,
                        None,
                        None,
                    );
                    self.emit_status_event(clean_id, "FAILED", "Upload was interrupted");
                    return false;
                }
                if let Some(session) = maybe_session {
                    session.user_paused.store(false, Ordering::SeqCst);
                    let controls: Vec<Arc<ActiveTaskControl>> =
                        session.active_controls.lock().values().cloned().collect();
                    for ctrl in &controls {
                        {
                            let mut token = ctrl.cancel_token.lock();
                            if token.is_cancelled() {
                                *token = CancellationToken::new();
                            }
                        }
                        ctrl.paused.store(false, Ordering::SeqCst);
                        ctrl.resume_notify.notify_one();
                    }
                }
                let updated = self
                    .db
                    .update_status_and_log(
                        clean_id,
                        "ACTIVE",
                        "",
                        Some("Resumed by user"),
                        None,
                        None,
                    )
                    .ok()
                    .flatten()
                    .is_some();
                self.emit_status_event(clean_id, "ACTIVE", "Resumed");
                updated
            }
            2 => {
                // CANCEL & REMOVE: guaranteed to stop any active Tokio tasks AND delete
                // active or orphaned/stuck rows from SQLite immediately.
                self.cancel_and_delete_upload(clean_id, "Cancelled by user")
            }
            _ => false,
        }
    }

    /// Aborts any in-flight tasks for `upload_id` (if active in memory), purges all
    /// session routing maps, deletes the record from SQLite (even if orphaned from a
    /// prior run), clears its C++20 telemetry slot, and notifies listeners immediately.
    pub fn cancel_and_delete_upload(&self, upload_id: &str, reason: &str) -> bool {
        let clean_id = upload_id.trim();
        if clean_id.is_empty() {
            return false;
        }

        let maybe_session = self.sessions.lock().get(clean_id).cloned();
        let mut resolved_webview_id = String::new();

        if let Some(session) = maybe_session {
            resolved_webview_id = session.webview_id.clone();
            session.user_paused.store(false, Ordering::SeqCst);
            session.user_cancelled.store(true, Ordering::SeqCst);
            session.finalize_gen.fetch_add(1, Ordering::AcqRel);
            let controls: Vec<Arc<ActiveTaskControl>> =
                session.active_controls.lock().values().cloned().collect();
            for ctrl in &controls {
                ctrl.paused.store(false, Ordering::SeqCst);
                ctrl.cancel_token.lock().cancel();
                ctrl.resume_notify.notify_one();
            }
            self.cleanup_session_maps(&session, false);
        }

        // Sweep any residual map references pointing to this upload_id
        self.sessions.lock().remove(clean_id);
        self.picked_file_to_upload_id
            .lock()
            .retain(|_, v| v.as_str() != clean_id);
        self.file_identity_to_upload_id
            .lock()
            .retain(|_, v| v.as_str() != clean_id);
        self.session_key_to_upload_id
            .lock()
            .retain(|_, v| v.as_str() != clean_id);
        self.domain_to_upload_id
            .lock()
            .retain(|_, (v, _)| v.as_str() != clean_id);

        if resolved_webview_id.is_empty() {
            if let Ok(Some(rec)) = self.db.get_by_id(clean_id) {
                resolved_webview_id = rec.webview_id;
            }
        }

        let _ = self.db.delete(clean_id);
        self.sync_native_active_flags();
        self.emit_status_event(clean_id, "DELETED", reason);
        if !resolved_webview_id.is_empty() {
            self.maybe_emit_webview_session_done(&resolved_webview_id);
        }
        true
    }

    pub fn delete_upload(&self, upload_id: &str) -> bool {
        self.cancel_and_delete_upload(upload_id, "Removed by user")
    }

    pub fn resume_after_captcha(&self, upload_id: &str, fresh_cookies: &str) -> bool {
        let maybe_session = self.sessions.lock().get(upload_id).cloned();
        let Some(session) = maybe_session else {
            return false;
        };
        session.user_paused.store(false, Ordering::SeqCst);
        let controls: Vec<Arc<ActiveTaskControl>> =
            session.active_controls.lock().values().cloned().collect();
        for ctrl in &controls {
            *ctrl.updated_cookies.lock() = Some(fresh_cookies.to_string());
            ctrl.paused.store(false, Ordering::SeqCst);
            ctrl.resume_notify.notify_one();
        }
        let _ = self.db.update_status_and_log(
            upload_id,
            "ACTIVE",
            "",
            Some("CAPTCHA clearance cookies refreshed — auto-resuming from confirmed offset"),
            None,
            None,
        );
        self.emit_status_event(upload_id, "ACTIVE", "CAPTCHA cleared — resuming");
        true
    }

    pub fn cancel_all(&self) {
        let sessions: Vec<Arc<UploadSessionState>> = self.sessions.lock().values().cloned().collect();
        for session in sessions {
            session.user_paused.store(false, Ordering::SeqCst);
            session.user_cancelled.store(true, Ordering::SeqCst);
            let controls: Vec<Arc<ActiveTaskControl>> =
                session.active_controls.lock().values().cloned().collect();
            for ctrl in controls {
                ctrl.paused.store(false, Ordering::SeqCst);
                ctrl.cancel_token.lock().cancel();
                ctrl.resume_notify.notify_one();
            }
        }
        self.sessions.lock().clear();
        self.picked_file_to_upload_id.lock().clear();
        self.file_identity_to_upload_id.lock().clear();
        self.session_key_to_upload_id.lock().clear();
        self.domain_to_upload_id.lock().clear();
        self.active_js_heartbeats.lock().clear();
        self.pending_picked_files.lock().clear();
        self.completed_picked_ids.lock().clear();
        self.webview_current_hosts.lock().clear();
        self.parked_webviews.lock().clear();
        self.sync_native_active_flags();
    }

    fn cleanup_session_maps(&self, session: &UploadSessionState, is_completed: bool) {
        if is_completed {
            if let Ok(Some(rec)) = self.db.get_by_id(&session.upload_id) {
                let clean = rec.file_name.trim();
                if !clean.is_empty() {
                    *self.last_completed_file_name.lock() = clean.to_string();
                }
            }
        }
        self.sessions.lock().remove(&session.upload_id);
        if !session.picked_file_id.is_empty() {
            let mut pid_map = self.picked_file_to_upload_id.lock();
            let composite = (session.webview_id.clone(), session.picked_file_id.clone());
            if pid_map.get(&composite).map(|s| s.as_str()) == Some(session.upload_id.as_str()) {
                pid_map.remove(&composite);
            }
            // Always record terminal picked_file_id (Completed, Failed, or Cancelled) in bounded
            // completed_picked_ids (last 100 IDs) so stale pings can never resurrect a dummy card.
            self.completed_picked_ids
                .lock()
                .insert(session.picked_file_id.clone());
        }
        // Immediately clear pending_picked_files for this webview_id so subsequent visits to
        // normal websites (e.g. DuckDuckGo) can NEVER inherit a finished upload's picked file.
        if !session.webview_id.is_empty() {
            let mut pending = self.pending_picked_files.lock();
            let should_remove = pending
                .get(&session.webview_id)
                .map(|entry| {
                    session.picked_file_id.is_empty()
                        || entry.picked_file_id == session.picked_file_id
                })
                .unwrap_or(false);
            if should_remove {
                pending.remove(&session.webview_id);
            }
        }
        self.picked_file_to_upload_id
            .lock()
            .retain(|_, v| v.as_str() != session.upload_id.as_str());
        if let Some(fid_key) = session.file_identity_key.lock().clone() {
            let mut fid_map = self.file_identity_to_upload_id.lock();
            if fid_map.get(&fid_key).map(|s| s.as_str()) == Some(session.upload_id.as_str()) {
                fid_map.remove(&fid_key);
            }
        }
        self.file_identity_to_upload_id
            .lock()
            .retain(|_, v| v.as_str() != session.upload_id.as_str());
        if !session.parent_session_id.is_empty() {
            let mut key_map = self.session_key_to_upload_id.lock();
            let composite = (session.webview_id.clone(), session.parent_session_id.clone());
            if key_map.get(&composite).map(|s| s.as_str()) == Some(session.upload_id.as_str()) {
                key_map.remove(&composite);
            }
        }
        if !session.root_domain.is_empty() {
            let mut dom_map = self.domain_to_upload_id.lock();
            let composite = (session.webview_id.clone(), session.root_domain.clone());
            if dom_map.get(&composite).map(|(id, _)| id.as_str())
                == Some(session.upload_id.as_str())
            {
                dom_map.remove(&composite);
            }
        }
        self.sync_native_active_flags();
    }

    /// Emits `WEBVIEW_SESSION_DONE(webview_id)` as soon as all upload sessions owned by
    /// `webview_id` have reached a terminal state (`COMPLETED`, `FAILED`, `CANCELLED`),
    /// allowing Kotlin to immediately destroy any parked background WebView and reclaim RAM.
    fn maybe_emit_webview_session_done(&self, webview_id: &str) {
        let wvid = webview_id.trim();
        if wvid.is_empty() {
            return;
        }
        let still_active = {
            let guard = self.sessions.lock();
            guard.values().any(|s| s.webview_id == wvid)
        };
        if !still_active {
            self.active_js_heartbeats.lock().remove(wvid);
            self.parked_webviews.lock().remove(wvid);
            self.sync_native_active_flags();
            let ev = serde_json::json!({
                "type": "WEBVIEW_SESSION_DONE",
                "webview_id": wvid
            });
            (self.emit_event)(&ev.to_string());
        }
    }
}

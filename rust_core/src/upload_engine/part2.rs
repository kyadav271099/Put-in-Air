impl UploadEngine {

    pub fn get_notification_summary_json_with_telemetry(
        &self,
        cpp_live_bytes: u64,
        cpp_total_bytes: u64,
        cpp_speed_bps: u64,
    ) -> String {
        let last_completed = self.last_completed_file_name.lock().clone();
        let active_sessions: Vec<Arc<UploadSessionState>> = {
            let guard = self.sessions.lock();
            guard.values().cloned().collect()
        };

        let active_count = active_sessions.len() as u32;
        if active_count == 0 {
            let payload = serde_json::json!({
                "activeCount": 0u32,
                "title": "put in air",
                "text": "Finishing background transfer…",
                "percent": 0i32,
                "indeterminate": true,
                "lastCompletedName": last_completed,
                "primaryUploadId": ""
            });
            return payload.to_string();
        }

        let mut rust_uploaded: u64 = 0;
        let mut rust_total: u64 = 0;
        let mut rust_speed_bps: u64 = 0;
        let mut primary_session: Option<Arc<UploadSessionState>> = None;
        let mut primary_last_ts: i64 = -1;

        for sess in &active_sessions {
            let committed = sess.completed_bytes.load(Ordering::Acquire);
            let in_flight: u64 = sess.in_flight_bytes.lock().values().copied().sum();
            let expected = sess.expected_total_bytes.load(Ordering::Acquire);
            let live = if expected > 0 {
                committed.saturating_add(in_flight).min(expected)
            } else {
                committed.saturating_add(in_flight)
            };
            rust_uploaded = rust_uploaded.saturating_add(live);
            rust_total = rust_total.saturating_add(expected.max(live));
            let ewma = sess.speed_state.lock().ewma_bps.max(0.0) as u64;
            rust_speed_bps = rust_speed_bps.saturating_add(ewma);

            let ts = sess.last_chunk_timestamp_ms.load(Ordering::Acquire);
            if primary_session.is_none() || ts >= primary_last_ts {
                primary_last_ts = ts;
                primary_session = Some(Arc::clone(sess));
            }
        }

        let primary_id = primary_session
            .as_ref()
            .map(|s| s.upload_id.clone())
            .unwrap_or_default();
        let primary_name = if !primary_id.is_empty() {
            self.db
                .get_by_id(&primary_id)
                .ok()
                .flatten()
                .map(|r| r.file_name)
                .filter(|n| !n.trim().is_empty())
                .unwrap_or_else(|| "File upload".to_string())
        } else {
            "File upload".to_string()
        };

        let merged_total = rust_total.max(cpp_total_bytes);
        let merged_uploaded = {
            let raw = rust_uploaded.max(cpp_live_bytes);
            if merged_total > 0 {
                raw.min(merged_total)
            } else {
                raw
            }
        };
        let merged_speed = if cpp_speed_bps > 0 {
            cpp_speed_bps
        } else {
            rust_speed_bps
        };

        let indeterminate = merged_total == 0;
        let percent: i32 = if merged_total > 0 {
            ((merged_uploaded.saturating_mul(100)) / merged_total).min(100) as i32
        } else {
            0
        };

        let remaining = merged_total.saturating_sub(merged_uploaded);
        let eta_sec = if merged_speed > 64 && remaining > 0 {
            (remaining + merged_speed - 1) / merged_speed
        } else {
            0
        };

        let short_name = truncate_display_name(&primary_name, 42);
        let phase = primary_session.as_ref().map(|s| s.phase.lock().clone());
        let mut state_text: Option<String> = None;
        let title = if active_count == 1 {
            match phase {
                Some(NetPhase::Retrying { next, max, until, why }) => {
                    let wait = until.saturating_duration_since(Instant::now()).as_secs();
                    state_text = Some(format!("{}, waiting {}s. Restarts from 0%", why, wait));
                    format!("Retrying {} ({}/{})", short_name, next, max)
                }
                Some(NetPhase::AwaitingReply) => {
                    state_text = Some("100% sent, waiting for the server".to_string());
                    format!("Finalizing {}", short_name)
                }
                Some(NetPhase::Sending { attempt, max }) if attempt > 1 => {
                    format!("Uploading {} (attempt {}/{})", short_name, attempt, max)
                }
                _ => format!("Uploading {}", short_name),
            }
        } else {
            format!("Uploading {} files — {}", active_count, short_name)
        };

        let mut parts: Vec<String> = Vec::with_capacity(5);
        if !indeterminate {
            parts.push(format!("{}%", percent));
            parts.push(format!(
                "{} / {}",
                format_bytes_human(merged_uploaded),
                format_bytes_human(merged_total)
            ));
        } else if merged_uploaded > 0 {
            parts.push(format!("{} uploaded", format_bytes_human(merged_uploaded)));
        } else {
            parts.push("Starting upload…".to_string());
        }
        let speed_str = format_speed_human(merged_speed);
        if !speed_str.is_empty() {
            parts.push(speed_str);
        }
        let eta_str = format_eta_human(eta_sec);
        if !eta_str.is_empty() {
            parts.push(format!("ETA {}", eta_str));
        }
        if self.is_screen_off() {
            parts.push("Screen-off active".to_string());
        }

        let text = parts.join(" • ");
        let payload = serde_json::json!({
            "activeCount": active_count,
            "title": title,
            "text": state_text.unwrap_or_else(|| text.to_string()),
            "percent": percent,
            "indeterminate": indeterminate,
            "lastCompletedName": last_completed,
            "primaryUploadId": primary_id
        });
        payload.to_string()
    }

    /// Resolves a fresh pending OS-picked file STRICTLY for the exact `webview_id`
    /// (NEVER falls back to another WebView or global slot).
    fn resolve_picked_file_fallback(
        &self,
        webview_id: &str,
        now_ms: i64,
    ) -> Option<(String, String, u64)> {
        let wvid = webview_id.trim();
        if wvid.is_empty() {
            return None;
        }
        let has_active = self
            .sessions
            .lock()
            .values()
            .any(|s| s.webview_id == wvid);
        let mut guard = self.pending_picked_files.lock();
        if let Some(entry) = guard.get(wvid) {
            if self.completed_picked_ids.lock().contains(&entry.picked_file_id) {
                guard.remove(wvid);
                drop(guard);
                self.sync_native_active_flags();
                return None;
            }
            if has_active || now_ms.saturating_sub(entry.created_at_ms) <= PICKED_FILE_TTL_MS {
                return Some((
                    entry.picked_file_id.clone(),
                    entry.file_name.clone(),
                    entry.total_bytes,
                ));
            }
            guard.remove(wvid);
            drop(guard);
            self.sync_native_active_flags();
        }
        None
    }

    /// Gate 1: Resolves pending picked file STRICTLY from `pending_picked_files.get(webview_id)`.
    /// - When `webview_id` is non-empty: NEVER falls back to another WebView or global slot.
    ///   Returns `None` if no fresh non-completed `PendingPickedFile` exists for `webview_id`.
    /// - When `webview_id` is empty (`ServiceWorkerClient`): ONLY resolves if `is_known_storage_url`
    ///   is true and there is an unambiguous single fresh non-completed pending picked file.
    /// Returns `(owner_webview_id, picked_file_id, file_name, total_bytes, origin_host)`.
    fn resolve_observe_owner(
        &self,
        webview_id: &str,
        is_known_storage_url: bool,
        now_ms: i64,
    ) -> Option<(String, String, String, u64, String)> {
        let wvid = webview_id.trim();

        if !wvid.is_empty() {
            let has_active_for_wvid = self
                .sessions
                .lock()
                .values()
                .any(|s| s.webview_id == wvid);

            let mut guard = self.pending_picked_files.lock();
            if let Some(entry) = guard.get(wvid) {
                if self.completed_picked_ids.lock().contains(&entry.picked_file_id) {
                    guard.remove(wvid);
                    drop(guard);
                    self.sync_native_active_flags();
                    return None;
                }
                let fresh = has_active_for_wvid
                    || now_ms.saturating_sub(entry.created_at_ms) <= PICKED_FILE_TTL_MS;
                if fresh {
                    return Some((
                        wvid.to_string(),
                        entry.picked_file_id.clone(),
                        entry.file_name.clone(),
                        entry.total_bytes,
                        entry.origin_host.clone(),
                    ));
                }
                guard.remove(wvid);
                drop(guard);
                self.sync_native_active_flags();
                return None;
            }
            return None;
        }

        // Empty webview_id (ServiceWorkerClient): ONLY bind to explicit binary storage endpoints
        if !is_known_storage_url {
            return None;
        }
        let completed = self.completed_picked_ids.lock();
        let mut guard = self.pending_picked_files.lock();
        guard.retain(|_, entry| {
            !completed.contains(&entry.picked_file_id)
                && now_ms.saturating_sub(entry.created_at_ms) <= PICKED_FILE_TTL_MS
        });
        if guard.len() == 1 {
            if let Some((owner_wvid, entry)) = guard.iter().next() {
                return Some((
                    owner_wvid.clone(),
                    entry.picked_file_id.clone(),
                    entry.file_name.clone(),
                    entry.total_bytes,
                    entry.origin_host.clone(),
                ));
            }
        }
        None
    }

    fn telemetry_commit_chunk(
        &self,
        session_id: &str,
        clear_in_flight_bytes: u64,
        committed_delta_bytes: u64,
        total_bytes: u64,
    ) {
        let sid = str_to_safe_cstr(session_id);
        (self.telemetry_commit_chunk_cb)(
            sid.as_ptr(),
            clear_in_flight_bytes,
            committed_delta_bytes,
            total_bytes,
        );
    }

    fn telemetry_rollback_in_flight(&self, session_id: &str, rollback_bytes: u64) {
        if rollback_bytes == 0 {
            return;
        }
        let sid = str_to_safe_cstr(session_id);
        (self.telemetry_rollback_cb)(sid.as_ptr(), rollback_bytes);
    }

    pub fn mark_webview_parked(&self, webview_id: &str, is_parked: bool) -> bool {
        let wvid = webview_id.trim();
        if wvid.is_empty() {
            return false;
        }
        let mut guard = self.parked_webviews.lock();
        if is_parked {
            guard.insert(wvid.to_string());
        } else {
            guard.remove(wvid);
        }
        true
    }

    pub fn is_webview_parked(&self, webview_id: &str) -> bool {
        let wvid = webview_id.trim();
        if wvid.is_empty() {
            return false;
        }
        self.parked_webviews.lock().contains(wvid)
    }

    pub fn set_screen_off(&self, is_off: bool) {
        self.screen_is_off.store(is_off, Ordering::Release);
    }

    pub fn is_screen_off(&self) -> bool {
        self.screen_is_off.load(Ordering::Acquire)
    }

    pub fn get_background_proof_json(&self) -> String {
        let mut parked_ids: Vec<String> = self.parked_webviews.lock().iter().cloned().collect();
        parked_ids.sort();
        let parked_set: HashSet<String> = parked_ids.iter().cloned().collect();
        let screen_off_now = self.is_screen_off();

        let live_sessions: Vec<Arc<UploadSessionState>> =
            self.sessions.lock().values().cloned().collect();

        let mut active_parked_session_count: usize = 0;
        let mut live_parked_bytes: u64 = 0;
        let mut live_screen_off_bytes: u64 = 0;
        let mut latest_chunk_ts: i64 = 0;
        let mut session_entries = Vec::with_capacity(live_sessions.len());

        for sess in &live_sessions {
            let is_parked = !sess.webview_id.is_empty() && parked_set.contains(&sess.webview_id);
            if is_parked {
                active_parked_session_count += 1;
            }
            let uploaded = sess.total_uploaded_bytes();
            let total = sess.unified_total_bytes(uploaded);
            let parked_bytes = sess.bytes_uploaded_while_parked.load(Ordering::Acquire);
            let screen_off_bytes = sess.bytes_uploaded_while_screen_off.load(Ordering::Acquire);
            let last_ts = sess.last_chunk_timestamp_ms.load(Ordering::Acquire);
            live_parked_bytes = live_parked_bytes.saturating_add(parked_bytes);
            live_screen_off_bytes = live_screen_off_bytes.saturating_add(screen_off_bytes);
            if last_ts > latest_chunk_ts {
                latest_chunk_ts = last_ts;
            }
            session_entries.push(serde_json::json!({
                "upload_id": sess.upload_id,
                "webview_id": sess.webview_id,
                "is_parked": is_parked,
                "uploaded_bytes": uploaded,
                "total_bytes": total,
                "bytes_uploaded_while_parked": parked_bytes,
                "bytes_uploaded_while_screen_off": screen_off_bytes,
                "last_chunk_timestamp_ms": last_ts,
                "chunk_count": sess.chunk_count.load(Ordering::Acquire)
            }));
        }

        let persisted_parked_bytes = self.db.sum_bytes_uploaded_while_parked();
        let total_parked_bytes = persisted_parked_bytes.max(live_parked_bytes);
        let persisted_screen_off_bytes = self.db.sum_bytes_uploaded_while_screen_off();
        let total_screen_off_bytes = persisted_screen_off_bytes.max(live_screen_off_bytes);

        serde_json::json!({
            "parked_webview_ids": parked_ids,
            "parked_webview_count": parked_set.len(),
            "active_session_count": live_sessions.len(),
            "active_parked_session_count": active_parked_session_count,
            "total_bytes_uploaded_while_parked": total_parked_bytes,
            "screen_is_off": screen_off_now,
            "total_bytes_uploaded_while_screen_off": total_screen_off_bytes,
            "last_chunk_timestamp_ms": latest_chunk_ts,
            "sessions": session_entries
        })
        .to_string()
    }

    fn compute_route_badge(target_url: &str, tor_enabled: bool) -> String {
        let is_onion = Url::parse(target_url)
            .ok()
            .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase().ends_with(".onion")))
            .unwrap_or(false);
        if is_onion {
            "Tor .onion".to_string()
        } else if tor_enabled {
            "Tor".to_string()
        } else {
            "Direct".to_string()
        }
    }

    /// Returns `true` ONLY when `webview_id` currently has an active JS-driven chunked
    /// upload session (requiring the WebView/WebWorkers to remain alive in the background pool).
    /// Full-file native `fd` uploads (`is_chunked == false`) run completely decoupled in Rust
    /// and do NOT hold a WebView hostage on navigation.
    pub fn has_active_js_session(&self, webview_id: &str) -> bool {
        let wvid = webview_id.trim();
        if wvid.is_empty() {
            return false;
        }
        let has_chunked_session = {
            let guard = self.sessions.lock();
            guard.values().any(|s| {
                s.webview_id == wvid
                    && s.is_chunked.load(Ordering::Acquire)
                    && !s.user_cancelled.load(Ordering::Acquire)
            })
        };
        if has_chunked_session {
            return true;
        }
        let now = HistoryDb::now_ms();
        let guard = self.active_js_heartbeats.lock();
        if let Some(&(count, ts)) = guard.get(wvid) {
            return count > 0 && now.saturating_sub(ts) <= JS_HEARTBEAT_FRESH_MS;
        }
        false
    }

    pub fn start_upload(
        self: &Arc<Self>,
        rt: &tokio::runtime::Handle,
        req: StartUploadRequest,
        fd: i32,
    ) -> Result<String, String> {
        let tor_snapshot = self.tor_cfg.read().clone();
        let route_badge = Self::compute_route_badge(&req.target_url, tor_snapshot.enabled);
        let now = HistoryDb::now_ms();

        let webview_id = req.webview_id.trim().to_string();
        let root_domain = if !req.root_domain.trim().is_empty() {
            req.root_domain.trim().to_ascii_lowercase()
        } else {
            extract_root_domain(&req.target_url)
        };

        let parent_session_key = if !req.parent_session_id.trim().is_empty() {
            req.parent_session_id.trim().to_string()
        } else if !req.aggregation_key.trim().is_empty() {
            req.aggregation_key.trim().to_string()
        } else {
            String::new()
        };

        let picked_fallback = self.resolve_picked_file_fallback(&webview_id, now);
        let resolved_picked_file_id = if !req.picked_file_id.trim().is_empty() {
            req.picked_file_id.trim().to_string()
        } else if let Some((ref pid, _, _)) = picked_fallback {
            pid.clone()
        } else {
            String::new()
        };
        let fallback_real_name = if !is_generic_blob_name(&req.real_file_name) {
            req.real_file_name.as_str()
        } else if !is_generic_blob_name(&req.file_name) {
            req.file_name.as_str()
        } else if let Some((_, ref pname, _)) = picked_fallback {
            if !is_generic_blob_name(pname) {
                pname.as_str()
            } else {
                req.real_file_name.as_str()
            }
        } else {
            req.real_file_name.as_str()
        };
        let display_name = sanitize_display_name(&req.file_name, fallback_real_name, &req.target_url);

        let picked_total = picked_fallback.as_ref().map(|(_, _, sz)| *sz).unwrap_or(0);
        let explicit_req_total = req.expected_total_bytes.max(req.parent_total_bytes);
        let expected_total = if explicit_req_total > 0 {
            explicit_req_total.max(req.file_size_bytes)
        } else if picked_total > 0
            && (req.file_size_bytes <= picked_total
                || is_within_size_tolerance(req.file_size_bytes, picked_total))
        {
            picked_total.max(req.file_size_bytes)
        } else {
            req.file_size_bytes
        };

        // Transparent Auxiliary / Thumbnail Bypass:
        // If this request is a small thumbnail/preview/cover/poster/avatar/metadata request
        // (< 512 KB) arriving alongside a > 2 MB real file upload, execute it transparently
        // over HTTP and replay its exact response to JS WITHOUT creating a DB card or touching
        // the real upload session's byte counters.
        if is_auxiliary_thumbnail_or_metadata(
            &req.target_url,
            &req.mime_type,
            &req.file_name,
            req.file_size_bytes,
            expected_total,
        ) {
            let engine = Arc::clone(self);
            rt.spawn(async move {
                engine.run_transparent_passthrough(req, fd).await;
            });
            return Ok("passthrough".to_string());
        }

        let raw_is_generic = is_generic_blob_name(&req.file_name);
        let single_shot_from_picked = !req.is_chunk
            && !is_chunked_endpoint_url(&req.target_url)
            && picked_total > 0
            && req.file_size_bytes >= (picked_total.saturating_mul(95) / 100);
        let is_single_shot = (req.is_single_shot || single_shot_from_picked)
            && !req.is_chunk
            && !is_chunked_endpoint_url(&req.target_url);
        let is_chunk_like = if is_single_shot {
            false
        } else {
            req.is_chunk
                || raw_is_generic
                || expected_total > req.file_size_bytes
                || is_chunked_endpoint_url(&req.target_url)
        };
        let file_identity_key = build_file_identity_key(&webview_id, &display_name, expected_total);

        // 1. Resolve existing parent upload:
        //    HARD 1-File = 1-Card invariant keyed FIRST by (webview_id, picked_file_id),
        //    then host-agnostic (webview_id, real_file_name, expected_total_bytes),
        //    then (webview_id, parent_session_id), then (webview_id, root_domain).
        let existing_record = self.find_parent_record(
            &webview_id,
            &resolved_picked_file_id,
            &parent_session_key,
            &root_domain,
            &display_name,
            expected_total,
            is_chunk_like,
            raw_is_generic,
            now,
        );

        if is_single_shot {
            if let Some(existing) = existing_record.as_ref() {
                let running = self.sessions.lock().get(&existing.id).map_or(false, |s| {
                    existing.target_url == req.target_url
                        && s.is_single_shot.load(Ordering::Acquire)
                        && !s.user_cancelled.load(Ordering::SeqCst)
                        && !s.active_controls.lock().is_empty()
                });
                if running {
                    log::warn!("PutAirUpload: rust_err id={} attempt=0 code=duplicate elapsed_ms=0 msg=already uploading", existing.id);
                    (self.fd_close)(fd);
                    return Err("This file is already uploading".to_string());
                }
            }
        }

        let (upload_id, session) = if let Some(mut existing) = existing_record {
            // Merge into the SINGLE existing parent record — NEVER create a duplicate row!
            if is_synthetic_fallback_name(&existing.file_name)
                && !is_synthetic_fallback_name(&display_name)
            {
                existing.file_name = display_name.clone();
            }
            if existing.webview_id.is_empty() && !webview_id.is_empty() {
                existing.webview_id = webview_id.clone();
            }
            if existing.picked_file_id.is_empty() && !resolved_picked_file_id.is_empty() {
                existing.picked_file_id = resolved_picked_file_id.clone();
            }
            if existing.parent_session_id.is_empty() && !parent_session_key.is_empty() {
                existing.parent_session_id = parent_session_key.clone();
            }
            if existing.aggregation_key.is_empty() && !parent_session_key.is_empty() {
                existing.aggregation_key = parent_session_key.clone();
            }
            if existing.root_domain.is_empty() && !root_domain.is_empty() {
                existing.root_domain = root_domain.clone();
            }

            let next_chunks = existing.chunk_count.saturating_add(1);
            existing.chunk_count = next_chunks;
            existing.chunk_index = next_chunks;
            existing.total_chunks = existing.total_chunks.max(next_chunks);
            existing.total_bytes = existing
                .total_bytes
                .max(expected_total)
                .max(existing.uploaded_bytes.saturating_add(req.file_size_bytes));
            existing.status = "ACTIVE".to_string();
            existing.request_id = req.request_id.clone();
            existing.updated_at_ms = now;
            let _ = self.db.upsert(&existing);

            let merged_identity_key = file_identity_key
                .clone()
                .or_else(|| build_file_identity_key(&existing.webview_id, &existing.file_name, existing.total_bytes));

            let sess = {
                let mut map = self.sessions.lock();
                if let Some(active_sess) = map.get(&existing.id) {
                    if is_single_shot {
                        active_sess.is_single_shot.store(true, Ordering::Release);
                        active_sess.is_chunked.store(false, Ordering::Release);
                    } else {
                        active_sess.is_chunked.store(true, Ordering::Release);
                    }
                    if let Some(ref fid_key) = merged_identity_key {
                        *active_sess.file_identity_key.lock() = Some(fid_key.clone());
                    }
                    if req.session_complete {
                        active_sess
                            .explicit_session_complete
                            .store(true, Ordering::Release);
                    }
                    if req.idle_timeout_secs > 0 {
                        active_sess
                            .idle_timeout_secs
                            .store(req.idle_timeout_secs, Ordering::Release);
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
                        !is_single_shot,
                        is_single_shot,
                        existing.total_bytes,
                        existing.uploaded_bytes,
                        next_chunks,
                        existing.bytes_uploaded_while_parked,
                        existing.bytes_uploaded_while_screen_off,
                        existing.last_chunk_timestamp_ms.max(now),
                        req.idle_timeout_secs,
                    ));
                    if req.session_complete {
                        created
                            .explicit_session_complete
                            .store(true, Ordering::Release);
                    }
                    // Seed C++20 TelemetryEngine with persisted committed bytes on rehydration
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
            if !parent_session_key.is_empty() {
                self.session_key_to_upload_id.lock().insert(
                    (sess.webview_id.clone(), parent_session_key.clone()),
                    existing.id.clone(),
                );
            }
            if !root_domain.is_empty() {
                self.domain_to_upload_id.lock().insert(
                    (sess.webview_id.clone(), root_domain.clone()),
                    (existing.id.clone(), now),
                );
            }

            (existing.id, sess)
        } else {
            let id = Uuid::new_v4().to_string();
            let resolved_session_key = if !parent_session_key.is_empty() {
                parent_session_key.clone()
            } else if is_chunk_like && !root_domain.is_empty() {
                format!("domain::{}::{}", root_domain, id)
            } else {
                String::new()
            };

            let rec = UploadHistoryRecord {
                id: id.clone(),
                request_id: req.request_id.clone(),
                webview_id: webview_id.clone(),
                picked_file_id: resolved_picked_file_id.clone(),
                parent_session_id: resolved_session_key.clone(),
                aggregation_key: resolved_session_key.clone(),
                root_domain: root_domain.clone(),
                file_name: display_name,
                target_url: req.target_url.clone(),
                http_method: req.method.to_ascii_uppercase(),
                mime_type: req.mime_type.clone(),
                status: "ACTIVE".to_string(),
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
                    "Unified upload session started ({} bytes{})",
                    expected_total,
                    if is_single_shot { ", single-shot" } else { "" }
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
                webview_id.clone(),
                resolved_picked_file_id.clone(),
                resolved_session_key.clone(),
                root_domain.clone(),
                file_identity_key.clone(),
                is_chunk_like,
                is_single_shot,
                expected_total,
                0,
                1,
                0,
                0,
                now,
                req.idle_timeout_secs,
            ));
            if req.session_complete {
                sess.explicit_session_complete.store(true, Ordering::Release);
            }
            // Initialize C++20 TelemetryEngine slot with expected total bytes
            self.telemetry_commit_chunk(&id, 0, 0, expected_total);
            self.sessions.lock().insert(id.clone(), Arc::clone(&sess));
            if !resolved_picked_file_id.is_empty() {
                self.picked_file_to_upload_id
                    .lock()
                    .insert((webview_id.clone(), resolved_picked_file_id), id.clone());
            }
            if let Some(fid_key) = file_identity_key {
                self.file_identity_to_upload_id
                    .lock()
                    .insert(fid_key, id.clone());
            }
            if !resolved_session_key.is_empty() {
                self.session_key_to_upload_id
                    .lock()
                    .insert((webview_id.clone(), resolved_session_key), id.clone());
            }
            if is_chunk_like && !root_domain.is_empty() {
                self.domain_to_upload_id
                    .lock()
                    .insert((webview_id, root_domain), (id.clone(), now));
            }
            (id, sess)
        };
        self.sync_native_active_flags();

        let chunk_key = if !req.request_id.is_empty() {
            req.request_id.clone()
        } else {
            Uuid::new_v4().to_string()
        };

        let control = Arc::new(ActiveTaskControl::new(fd));
        if session.user_paused.load(Ordering::Acquire) {
            control.paused.store(true, Ordering::SeqCst);
        }
        session.in_flight_chunks.fetch_add(1, Ordering::AcqRel);
        session.finalize_gen.fetch_add(1, Ordering::AcqRel);
        session
            .active_controls
            .lock()
            .insert(chunk_key.clone(), Arc::clone(&control));

        self.adblock.register_active_upload_host(&req.target_url);

        let engine = Arc::clone(self);
        let id_clone = upload_id.clone();
        let rt_clone = rt.clone();
        rt.spawn(async move {
            engine
                .run_chunk_upload_loop(id_clone, chunk_key, req, fd, session, control, rt_clone)
                .await;
        });

        Ok(upload_id)
    }

    /// Transparently executes an auxiliary thumbnail/preview/metadata HTTP request over
    /// Reqwest (preserving headers, cookies, multipart/raw body, and Tor routing), closes
    /// `fd` cleanly, and replays exact HTTP `status`, `headers`, and `body` back to JS
    /// WITHOUT creating an upload card or modifying any real upload session.
    async fn run_transparent_passthrough(self: Arc<Self>, req: StartUploadRequest, fd: i32) {
        let mut raw_body = Vec::with_capacity(req.file_size_bytes.min(1024 * 1024) as usize);
        if fd >= 0 && req.file_size_bytes > 0 {
            let mut offset = req.slice_start;
            let end_offset = req.slice_start.saturating_add(req.file_size_bytes);
            let mut buf = vec![0u8; 32 * 1024];
            while offset < end_offset {
                let to_read = (end_offset - offset).min(buf.len() as u64);
                let n = (self.fd_read)(fd, offset, buf.as_mut_ptr(), to_read);
                if n <= 0 {
                    break;
                }
                let got = n as usize;
                raw_body.extend_from_slice(&buf[..got]);
                offset = offset.saturating_add(got as u64);
            }
        }
        if fd >= 0 {
            (self.fd_close)(fd);
        }

        let client = match self.build_http_client(false, &req.target_url, false) {
            Ok(c) => c,
            Err(err) => {
                self.emit_error_event("", &req.webview_id, &req.request_id, &err);
                return;
            }
        };

        let mut headers = HeaderMap::new();
        for (k, v) in &req.headers {
            if k.eq_ignore_ascii_case("content-length") || k.eq_ignore_ascii_case("host") {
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

        let wire_name = if !req.wire_file_name.trim().is_empty() {
            req.wire_file_name.trim()
        } else if !req.file_name.trim().is_empty() {
            req.file_name.trim()
        } else {
            "blob"
        };

        let final_body = if req.body_kind.eq_ignore_ascii_case("multipart") {
            let boundary = format!("----PutAirBoundary{}", Uuid::new_v4().simple());
            let mut out = Vec::with_capacity(raw_body.len() + 512);
            for part in &req.text_parts {
                out.extend_from_slice(
                    format!(
                        "--{}\r\nContent-Disposition: form-data; name=\"{}\"\r\n\r\n{}\r\n",
                        boundary, quoted_header_value(&part.name), part.value
                    )
                    .as_bytes(),
                );
            }
            out.extend_from_slice(
                format!(
                    "--{}\r\nContent-Disposition: form-data; name=\"{}\"; filename=\"{}\"\r\nContent-Type: {}\r\n\r\n",
                    boundary,
                            quoted_header_value(&req.file_field_name),
                            quoted_header_value(wire_name),
                            req.mime_type
                )
                .as_bytes(),
            );
            out.extend_from_slice(&raw_body);
            out.extend_from_slice(format!("\r\n--{}--\r\n", boundary).as_bytes());
            if let Ok(ct) =
                HeaderValue::from_str(&format!("multipart/form-data; boundary={}", boundary))
            {
                headers.insert(CONTENT_TYPE, ct);
            }
            out
        } else {
            if !headers.contains_key(CONTENT_TYPE) {
                if let Ok(ct) = HeaderValue::from_str(&req.mime_type) {
                    headers.insert(CONTENT_TYPE, ct);
                }
            }
            raw_body
        };

        if !final_body.is_empty() {
            if let Ok(cl) = HeaderValue::from_str(&final_body.len().to_string()) {
                headers.insert(CONTENT_LENGTH, cl);
            }
        }

        let method = Method::from_bytes(req.method.as_bytes()).unwrap_or(Method::POST);
        match client
            .request(method, &req.target_url)
            .headers(headers)
            .timeout(Duration::from_secs(180))
            .body(final_body)
            .send()
            .await
        {
            Ok(resp) => {
                let status = resp.status().as_u16();
                let mut flat_headers = HashMap::new();
                for (k, v) in resp.headers().iter() {
                    if let Ok(vs) = v.to_str() {
                        flat_headers.insert(k.as_str().to_string(), vs.to_string());
                    }
                }
                let body_text = match tokio::time::timeout(Duration::from_secs(20), resp.text()).await {
                    Ok(Ok(txt)) => txt,
                    _ => String::new(),
                };
                let ev = serde_json::json!({
                    "type": "complete",
                    "upload_id": "",
                    "webview_id": req.webview_id,
                    "request_id": req.request_id,
                    "session_completed": false,
                    "status": status,
                    "headers": flat_headers,
                    "body": body_text.chars().take(16384).collect::<String>(),
                    "sha256": ""
                });
                (self.emit_event)(&ev.to_string());
            }
            Err(err) => {
                self.emit_error_event("", &req.webview_id, &req.request_id, &err.to_string());
            }
        }
    }
}

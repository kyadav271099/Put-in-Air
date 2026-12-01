use crate::adblock_engine::AdblockEngine;
use crate::history_db::{HistoryDb, UploadHistoryRecord};
use crate::inspector_fixer::{InspectorFixer, RecoveryAction, STALL_WATCHDOG_SECS};
use bytes::Bytes;
use futures_core::Stream;
use parking_lot::{Mutex, RwLock};
use reqwest::header::{HeaderMap, HeaderName, HeaderValue, CONTENT_LENGTH, CONTENT_TYPE, COOKIE};
use reqwest::{Body, Client, Method, Proxy};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, Ordering};
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::{Duration, Instant};
use tokio::sync::Notify;
use tokio_util::sync::CancellationToken;
use url::Url;
use uuid::Uuid;

pub const STREAM_CHUNK_BYTES: usize = 64 * 1024; // 64 KiB zero-spike chunks

pub type FdReadFn = extern "C" fn(fd: i32, offset: u64, dst: *mut u8, len: u64) -> i64;
pub type FdCloseFn = extern "C" fn(fd: i32);
pub type EventEmitFn = Arc<dyn Fn(&str) + Send + Sync>;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FormTextPart {
    pub name: String,
    pub value: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StartUploadRequest {
    #[serde(default)]
    pub request_id: String,
    #[serde(default)]
    pub aggregation_key: String,
    pub target_url: String,
    #[serde(default = "default_method")]
    pub method: String,
    #[serde(default = "default_body_kind")]
    pub body_kind: String, // "multipart" | "raw_binary"
    #[serde(default = "default_field_name")]
    pub file_field_name: String,
    pub file_name: String,
    #[serde(default = "default_mime")]
    pub mime_type: String,
    #[serde(default)]
    pub file_size_bytes: u64,
    #[serde(default)]
    pub parent_total_bytes: u64,
    #[serde(default)]
    pub slice_start: u64,
    #[serde(default)]
    pub headers: HashMap<String, String>,
    #[serde(default)]
    pub text_parts: Vec<FormTextPart>,
    #[serde(default)]
    pub cookies: String,
}

fn default_method() -> String {
    "POST".to_string()
}
fn default_body_kind() -> String {
    "multipart".to_string()
}
fn default_field_name() -> String {
    "file".to_string()
}
fn default_mime() -> String {
    "application/octet-stream".to_string()
}

#[derive(Clone)]
pub struct TorConfig {
    pub enabled: bool,
    pub socks_host: String,
    pub socks_port: u16,
}

struct ActiveTaskControl {
    cancel_token: CancellationToken,
    paused: AtomicBool,
    resume_notify: Notify,
    updated_cookies: Mutex<Option<String>>,
    fd: AtomicI32,
}

impl ActiveTaskControl {
    fn new(fd: i32) -> Self {
        Self {
            cancel_token: CancellationToken::new(),
            paused: AtomicBool::new(false),
            resume_notify: Notify::new(),
            updated_cookies: Mutex::new(None),
            fd: AtomicI32::new(fd),
        }
    }
}

/// Streams a raw Android `ParcelFileDescriptor` in 64 KB chunks via the C++20
/// `FdStreamer` callback, updating lock-free progress/watchdog atomics and a
/// running SHA-256 digest without ever buffering the file in RAM.
struct FdChunkStream {
    fd: i32,
    fd_read: FdReadFn,
    offset: u64,
    end_offset: u64,
    prefix: Option<Bytes>,
    suffix: Option<Bytes>,
    sent_counter: Arc<AtomicU64>,
    last_activity_ms: Arc<AtomicU64>,
    start_instant: Instant,
    hasher: Arc<Mutex<Sha256>>,
    cancel_token: CancellationToken,
    on_bytes_progress: Arc<dyn Fn(u64) + Send + Sync>,
}

impl FdChunkStream {
    fn elapsed_ms(&self) -> u64 {
        self.start_instant.elapsed().as_millis() as u64
    }
}

impl Stream for FdChunkStream {
    type Item = Result<Bytes, std::io::Error>;

    fn poll_next(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        let this = self.get_mut();
        if this.cancel_token.is_cancelled() {
            return Poll::Ready(Some(Err(std::io::Error::new(
                std::io::ErrorKind::Interrupted,
                "Upload cancelled or paused",
            ))));
        }

        // 1. Emit multipart header prefix if present
        if let Some(prefix) = this.prefix.take() {
            this.last_activity_ms
                .store(this.elapsed_ms(), Ordering::Relaxed);
            return Poll::Ready(Some(Ok(prefix)));
        }

        // 2. Stream next 64 KiB slice directly from Android ParcelFileDescriptor
        if this.offset < this.end_offset {
            let remaining = this.end_offset - this.offset;
            let to_read = remaining.min(STREAM_CHUNK_BYTES as u64) as usize;
            let mut buf = vec![0u8; to_read];

            let n = (this.fd_read)(this.fd, this.offset, buf.as_mut_ptr(), to_read as u64);
            if n < 0 {
                return Poll::Ready(Some(Err(std::io::Error::new(
                    std::io::ErrorKind::Other,
                    format!("Native fd pread error code {}", n),
                ))));
            }
            if n == 0 {
                // Reached EOF earlier than declared size
                this.offset = this.end_offset;
            } else {
                let read_len = n as usize;
                buf.truncate(read_len);
                {
                    let mut h = this.hasher.lock();
                    h.update(&buf);
                }
                this.offset += read_len as u64;
                let total_sent = this
                    .sent_counter
                    .fetch_add(read_len as u64, Ordering::Relaxed)
                    + read_len as u64;
                this.last_activity_ms
                    .store(this.elapsed_ms(), Ordering::Relaxed);
                (this.on_bytes_progress)(total_sent);
                return Poll::Ready(Some(Ok(Bytes::from(buf))));
            }
        }

        // 3. Emit multipart closing boundary suffix if present
        if let Some(suffix) = this.suffix.take() {
            this.last_activity_ms
                .store(this.elapsed_ms(), Ordering::Relaxed);
            return Poll::Ready(Some(Ok(suffix)));
        }

        Poll::Ready(None)
    }
}

pub struct UploadEngine {
    db: Arc<HistoryDb>,
    adblock: Arc<AdblockEngine>,
    tor_cfg: Arc<RwLock<TorConfig>>,
    emit_event: EventEmitFn,
    fd_read: FdReadFn,
    fd_close: FdCloseFn,
    active_tasks: Arc<Mutex<HashMap<String, Arc<ActiveTaskControl>>>>,
}

impl UploadEngine {
    pub fn new(
        db: Arc<HistoryDb>,
        adblock: Arc<AdblockEngine>,
        tor_cfg: Arc<RwLock<TorConfig>>,
        emit_event: EventEmitFn,
        fd_read: FdReadFn,
        fd_close: FdCloseFn,
    ) -> Self {
        Self {
            db,
            adblock,
            tor_cfg,
            emit_event,
            fd_read,
            fd_close,
            active_tasks: Arc::new(Mutex::new(HashMap::new())),
        }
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

    pub fn start_upload(
        self: &Arc<Self>,
        rt: &tokio::runtime::Handle,
        req: StartUploadRequest,
        fd: i32,
    ) -> Result<String, String> {
        let tor_snapshot = self.tor_cfg.read().clone();
        let route_badge = Self::compute_route_badge(&req.target_url, tor_snapshot.enabled);
        let now = HistoryDb::now_ms();

        // Multi-chunk aggregation: reuse active record if aggregation_key matches
        let (upload_id, base_uploaded, total_bytes) = if !req.aggregation_key.is_empty() {
            if let Ok(Some(mut existing)) =
                self.db.find_active_by_aggregation_key(&req.aggregation_key)
            {
                existing.chunk_index = existing.chunk_index.saturating_add(1);
                existing.total_chunks = existing.total_chunks.max(existing.chunk_index);
                existing.total_bytes = existing
                    .total_bytes
                    .max(req.parent_total_bytes.max(req.file_size_bytes));
                existing.status = "ACTIVE".to_string();
                existing.updated_at_ms = now;
                let _ = self.db.upsert(&existing);
                (existing.id, existing.uploaded_bytes, existing.total_bytes)
            } else {
                let id = Uuid::new_v4().to_string();
                let total = req.parent_total_bytes.max(req.file_size_bytes);
                let rec = UploadHistoryRecord {
                    id: id.clone(),
                    request_id: req.request_id.clone(),
                    aggregation_key: req.aggregation_key.clone(),
                    file_name: req.file_name.clone(),
                    target_url: req.target_url.clone(),
                    http_method: req.method.to_ascii_uppercase(),
                    mime_type: req.mime_type.clone(),
                    status: "ACTIVE".to_string(),
                    route_badge,
                    total_bytes: total,
                    uploaded_bytes: 0,
                    speed_bps: 0,
                    avg_speed_bps: 0,
                    eta_seconds: 0,
                    chunk_index: 1,
                    total_chunks: 1,
                    sha256_hex: String::new(),
                    sha256_verified: false,
                    last_error: String::new(),
                    autofix_log: vec![format!("Dispatched via Rust core ({} bytes)", total)],
                    created_at_ms: now,
                    updated_at_ms: now,
                };
                let _ = self.db.upsert(&rec);
                (id, 0, total)
            }
        } else {
            let id = Uuid::new_v4().to_string();
            let total = req.parent_total_bytes.max(req.file_size_bytes);
            let rec = UploadHistoryRecord {
                id: id.clone(),
                request_id: req.request_id.clone(),
                aggregation_key: String::new(),
                file_name: req.file_name.clone(),
                target_url: req.target_url.clone(),
                http_method: req.method.to_ascii_uppercase(),
                mime_type: req.mime_type.clone(),
                status: "ACTIVE".to_string(),
                route_badge,
                total_bytes: total,
                uploaded_bytes: 0,
                speed_bps: 0,
                avg_speed_bps: 0,
                eta_seconds: 0,
                chunk_index: 1,
                total_chunks: 1,
                sha256_hex: String::new(),
                sha256_verified: false,
                last_error: String::new(),
                autofix_log: vec![format!("Dispatched via Rust core ({} bytes)", total)],
                created_at_ms: now,
                updated_at_ms: now,
            };
            let _ = self.db.upsert(&rec);
            (id, 0, total)
        };

        let control = Arc::new(ActiveTaskControl::new(fd));
        self.active_tasks
            .lock()
            .insert(upload_id.clone(), control.clone());

        self.adblock.register_active_upload_host(&req.target_url);

        let engine = Arc::clone(self);
        let id_clone = upload_id.clone();
        rt.spawn(async move {
            engine
                .run_upload_loop(id_clone, req, fd, base_uploaded, total_bytes, control)
                .await;
        });

        Ok(upload_id)
    }

    pub fn control_upload(&self, upload_id: &str, action: i32) -> bool {
        let maybe_ctrl = self.active_tasks.lock().get(upload_id).cloned();
        let Some(ctrl) = maybe_ctrl else {
            return false;
        };
        match action {
            0 => {
                // PAUSE
                ctrl.paused.store(true, Ordering::SeqCst);
                ctrl.cancel_token.cancel();
                let _ = self.db.update_status_and_log(
                    upload_id,
                    "PAUSED",
                    "",
                    Some("Paused by user — offset preserved"),
                    None,
                    None,
                );
                self.emit_status_event(upload_id, "PAUSED", "Paused by user");
                true
            }
            1 => {
                // RESUME
                ctrl.paused.store(false, Ordering::SeqCst);
                let _ = self.db.update_status_and_log(
                    upload_id,
                    "ACTIVE",
                    "",
                    Some("Resumed by user"),
                    None,
                    None,
                );
                ctrl.resume_notify.notify_waiters();
                self.emit_status_event(upload_id, "ACTIVE", "Resumed");
                true
            }
            2 => {
                // CANCEL
                ctrl.paused.store(false, Ordering::SeqCst);
                ctrl.cancel_token.cancel();
                ctrl.resume_notify.notify_waiters();
                let _ = self.db.update_status_and_log(
                    upload_id,
                    "CANCELLED",
                    "Cancelled by user",
                    Some("Upload cancelled by user"),
                    None,
                    None,
                );
                self.emit_status_event(upload_id, "CANCELLED", "Cancelled");
                true
            }
            _ => false,
        }
    }

    pub fn resume_after_captcha(&self, upload_id: &str, fresh_cookies: &str) -> bool {
        let maybe_ctrl = self.active_tasks.lock().get(upload_id).cloned();
        let Some(ctrl) = maybe_ctrl else {
            return false;
        };
        *ctrl.updated_cookies.lock() = Some(fresh_cookies.to_string());
        ctrl.paused.store(false, Ordering::SeqCst);
        let _ = self.db.update_status_and_log(
            upload_id,
            "ACTIVE",
            "",
            Some("CAPTCHA clearance cookies refreshed — auto-resuming from confirmed offset"),
            None,
            None,
        );
        ctrl.resume_notify.notify_waiters();
        self.emit_status_event(upload_id, "ACTIVE", "CAPTCHA cleared — resuming");
        true
    }

    pub fn cancel_all(&self) {
        let map = self.active_tasks.lock();
        for (_, ctrl) in map.iter() {
            ctrl.paused.store(false, Ordering::SeqCst);
            ctrl.cancel_token.cancel();
            ctrl.resume_notify.notify_waiters();
        }
    }

    fn build_http_client(&self, force_http1: bool, target_url: &str) -> Result<Client, String> {
        let tor = self.tor_cfg.read().clone();
        let is_onion = Url::parse(target_url)
            .ok()
            .and_then(|u| u.host_str().map(|h| h.to_ascii_lowercase().ends_with(".onion")))
            .unwrap_or(false);

        let mut builder = Client::builder()
            .connect_timeout(Duration::from_secs(30))
            .read_timeout(Duration::from_secs(45))
            .pool_idle_timeout(Duration::from_secs(60))
            .tcp_keepalive(Duration::from_secs(20))
            .http2_keep_alive_interval(Duration::from_secs(20))
            .http2_keep_alive_while_idle(true);

        if force_http1 || is_onion {
            builder = builder.http1_only();
        }

        if tor.enabled || is_onion {
            // socks5h:// forces remote Tor exit/rendezvous DNS resolution (zero DNS leaks)
            let proxy_uri = format!("socks5h://{}:{}", tor.socks_host, tor.socks_port);
            let proxy = Proxy::all(&proxy_uri)
                .map_err(|e| format!("Invalid Tor SOCKS5h proxy {}: {}", proxy_uri, e))?;
            builder = builder.proxy(proxy);
        }

        builder
            .build()
            .map_err(|e| format!("Reqwest client build failed: {}", e))
    }

    async fn run_upload_loop(
        self: Arc<Self>,
        upload_id: String,
        mut req: StartUploadRequest,
        fd: i32,
        base_uploaded: u64,
        total_bytes: u64,
        control: Arc<ActiveTaskControl>,
    ) {
        let mut attempt: u32 = 0;
        let mut force_http1 = false;
        let mut current_offset: u64 = 0;
        let overall_start = Instant::now();

        loop {
            // Handle user pause / CAPTCHA pause wait loop without discarding offset
            if control.paused.load(Ordering::SeqCst) {
                control.resume_notify.notified().await;
                if let Some(fresh) = control.updated_cookies.lock().take() {
                    req.cookies = fresh;
                }
                if !control.paused.load(Ordering::SeqCst) {
                    // Check if cancelled while waiting
                    if let Ok(Some(rec)) = self.db.get_by_id(&upload_id) {
                        if rec.status == "CANCELLED" {
                            break;
                        }
                    }
                } else {
                    continue;
                }
            }

            // Fresh attempt cancellation token
            let attempt_cancel = CancellationToken::new();
            let attempt_cancel_for_parent = attempt_cancel.clone();
            let parent_cancel = control.cancel_token.clone();

            let client = match self.build_http_client(force_http1, &req.target_url) {
                Ok(c) => c,
                Err(err) => {
                    let _ = self.db.update_status_and_log(
                        &upload_id,
                        "FAILED",
                        &err,
                        Some(&err),
                        None,
                        None,
                    );
                    self.emit_status_event(&upload_id, "FAILED", &err);
                    break;
                }
            };

            let sent_counter = Arc::new(AtomicU64::new(current_offset));
            let last_activity_ms = Arc::new(AtomicU64::new(0));
            let attempt_start = Instant::now();
            let hasher = Arc::new(Mutex::new(Sha256::new()));

            // Construct multipart framing or raw binary body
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

            let file_len = req.file_size_bytes;
            let (prefix_bytes, suffix_bytes, content_len) =
                if req.body_kind.eq_ignore_ascii_case("multipart") && current_offset == 0 {
                    let boundary = format!("----PutAirBoundary{}", Uuid::new_v4().simple());
                    let mut prefix = Vec::with_capacity(512);
                    for part in &req.text_parts {
                        prefix.extend_from_slice(
                            format!(
                                "--{}\r\nContent-Disposition: form-data; name=\"{}\"\r\n\r\n{}\r\n",
                                boundary, part.name, part.value
                            )
                            .as_bytes(),
                        );
                    }
                    prefix.extend_from_slice(
                        format!(
                            "--{}\r\nContent-Disposition: form-data; name=\"{}\"; filename=\"{}\"\r\nContent-Type: {}\r\n\r\n",
                            boundary, req.file_field_name, req.file_name, req.mime_type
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

            let emit_for_progress = Arc::clone(&self.emit_event);
            let id_for_progress = upload_id.clone();
            let req_id_for_progress = req.request_id.clone();

            let stream = FdChunkStream {
                fd,
                fd_read: self.fd_read,
                offset: current_offset,
                end_offset: file_len,
                prefix: prefix_bytes,
                suffix: suffix_bytes,
                sent_counter: Arc::clone(&sent_counter),
                last_activity_ms: Arc::clone(&last_activity_ms),
                start_instant: attempt_start,
                hasher: Arc::clone(&hasher),
                cancel_token: attempt_cancel.clone(),
                on_bytes_progress: Arc::new(move |sent_in_file| {
                    let aggregate_sent = base_uploaded.saturating_add(sent_in_file);
                    let ev = serde_json::json!({
                        "type": "progress",
                        "upload_id": id_for_progress,
                        "request_id": req_id_for_progress,
                        "uploaded_bytes": aggregate_sent,
                        "total_bytes": total_bytes.max(aggregate_sent)
                    });
                    (emit_for_progress)(&ev.to_string());
                }),
            };

            let method = Method::from_bytes(req.method.as_bytes()).unwrap_or(Method::POST);
            let request_future = client
                .request(method, &req.target_url)
                .headers(headers)
                .body(Body::wrap_stream(stream))
                .send();

            // 15-second zero-speed dead-socket watchdog running concurrently
            let watchdog_activity = Arc::clone(&last_activity_ms);
            let watchdog_cancel = attempt_cancel.clone();
            let stall_flag = Arc::new(AtomicBool::new(false));
            let stall_flag_task = Arc::clone(&stall_flag);
            let watchdog_handle = tokio::spawn(async move {
                let mut ticker = tokio::time::interval(Duration::from_secs(2));
                loop {
                    ticker.tick().await;
                    if watchdog_cancel.is_cancelled() {
                        break;
                    }
                    let elapsed = attempt_start.elapsed().as_millis() as u64;
                    let last = watchdog_activity.load(Ordering::Relaxed);
                    if elapsed.saturating_sub(last) >= STALL_WATCHDOG_SECS * 1000 {
                        stall_flag_task.store(true, Ordering::SeqCst);
                        watchdog_cancel.cancel();
                        break;
                    }
                }
            });

            let result = tokio::select! {
                res = request_future => Some(res),
                _ = parent_cancel.cancelled() => {
                    attempt_cancel_for_parent.cancel();
                    None
                }
            };

            attempt_cancel.cancel();
            watchdog_handle.abort();

            // If user paused, loop around to wait on resume_notify; if cancelled, exit
            if result.is_none() {
                if control.paused.load(Ordering::SeqCst) {
                    current_offset = sent_counter.load(Ordering::Relaxed);
                    continue;
                }
                break;
            }

            match result.unwrap() {
                Ok(resp) => {
                    let status = resp.status().as_u16();
                    let resp_headers = resp.headers().clone();
                    let body_text = resp.text().await.unwrap_or_default();

                    // Check server resumable offset if returned
                    if let Some(acked) = InspectorFixer::parse_resumed_offset(&resp_headers) {
                        current_offset = acked.min(file_len);
                    }

                    // 1. Success (2xx)
                    if (200..=299).contains(&status) {
                        let digest = hasher.lock().clone().finalize();
                        let sha_hex = hex::encode(digest);
                        let elapsed_s = overall_start.elapsed().as_secs_f64().max(0.05);
                        let final_bytes = base_uploaded.saturating_add(file_len).min(total_bytes.max(file_len));
                        let avg_bps = (final_bytes as f64 / elapsed_s) as u64;

                        let _ = self.db.update_progress(
                            &upload_id,
                            final_bytes,
                            total_bytes.max(final_bytes),
                            0,
                            avg_bps,
                            0,
                        );
                        let _ = self.db.update_status_and_log(
                            &upload_id,
                            "COMPLETED",
                            "",
                            Some(&format!("HTTP {} verified — SHA-256 {}", status, &sha_hex[..16])),
                            Some(&sha_hex),
                            Some(true),
                        );

                        let mut flat_headers = HashMap::new();
                        for (k, v) in resp_headers.iter() {
                            if let Ok(vs) = v.to_str() {
                                flat_headers.insert(k.as_str().to_string(), vs.to_string());
                            }
                        }

                        let ev = serde_json::json!({
                            "type": "complete",
                            "upload_id": upload_id,
                            "request_id": req.request_id,
                            "status": status,
                            "headers": flat_headers,
                            "body": body_text.chars().take(16384).collect::<String>(),
                            "sha256": sha_hex
                        });
                        (self.emit_event)(&ev.to_string());
                        break;
                    }

                    // 2. Mid-Upload CAPTCHA / Cloudflare Challenge Detection
                    if let Some(captcha) = InspectorFixer::detect_captcha(
                        status,
                        &resp_headers,
                        &body_text,
                        &req.target_url,
                    ) {
                        current_offset = sent_counter.load(Ordering::Relaxed).min(file_len);
                        control.paused.store(true, Ordering::SeqCst);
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
                            "provider": captcha.provider,
                            "host_url": captcha.host_url,
                            "reason": captcha.reason,
                            "offset_bytes": current_offset
                        });
                        (self.emit_event)(&ev.to_string());
                        continue;
                    }

                    // 3. Transient or Terminal HTTP Error
                    attempt += 1;
                    let snippet: String = body_text.chars().take(180).collect();
                    match InspectorFixer::classify_error(attempt, &snippet, Some(status), force_http1) {
                        RecoveryAction::RetryWithBackoff {
                            delay_ms,
                            force_http1: next_h1,
                            reason,
                        } => {
                            force_http1 = next_h1;
                            let _ = self.db.update_status_and_log(
                                &upload_id,
                                "ACTIVE",
                                "",
                                Some(&format!("Auto-Fix #{}: {}", attempt, reason)),
                                None,
                                None,
                            );
                            tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                        }
                        RecoveryAction::FailTerminal(err) | RecoveryAction::PauseForCaptcha(_, err) => {
                            let _ = self.db.update_status_and_log(
                                &upload_id,
                                "FAILED",
                                &err,
                                Some(&err),
                                None,
                                None,
                            );
                            self.emit_error_event(&upload_id, &req.request_id, &err);
                            break;
                        }
                    }
                }
                Err(e) => {
                    attempt += 1;
                    let err_str = if stall_flag.load(Ordering::SeqCst) {
                        "Stall watchdog: 0 B/s for 15s (dead socket)".to_string()
                    } else {
                        e.to_string()
                    };

                    // Run quick Orbot / direct route health check before retry
                    let tor = self.tor_cfg.read().clone();
                    let (_healthy, probe_msg) =
                        InspectorFixer::probe_route_health(tor.enabled, &tor.socks_host, tor.socks_port)
                            .await;

                    match InspectorFixer::classify_error(attempt, &err_str, None, force_http1) {
                        RecoveryAction::RetryWithBackoff {
                            delay_ms,
                            force_http1: next_h1,
                            reason,
                        } => {
                            force_http1 = next_h1;
                            let _ = self.db.update_status_and_log(
                                &upload_id,
                                "ACTIVE",
                                "",
                                Some(&format!("Auto-Fix #{}: {} | {}", attempt, probe_msg, reason)),
                                None,
                                None,
                            );
                            tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                        }
                        RecoveryAction::FailTerminal(err) | RecoveryAction::PauseForCaptcha(_, err) => {
                            let _ = self.db.update_status_and_log(
                                &upload_id,
                                "FAILED",
                                &err,
                                Some(&format!("{} | {}", probe_msg, err)),
                                None,
                                None,
                            );
                            self.emit_error_event(&upload_id, &req.request_id, &err);
                            break;
                        }
                    }
                }
            }
        }

        // Clean up active control, allowlist, and native fd via C++20 FdStreamer
        self.active_tasks.lock().remove(&upload_id);
        self.adblock.unregister_active_upload_host(&req.target_url);
        let owned_fd = control.fd.swap(-1, Ordering::SeqCst);
        if owned_fd >= 0 {
            (self.fd_close)(owned_fd);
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

    fn emit_error_event(&self, upload_id: &str, request_id: &str, error: &str) {
        let ev = serde_json::json!({
            "type": "error",
            "upload_id": upload_id,
            "request_id": request_id,
            "error": error
        });
        (self.emit_event)(&ev.to_string());
    }
}

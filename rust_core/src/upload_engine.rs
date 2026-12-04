use crate::adblock_engine::AdblockEngine;
use crate::history_db::{extract_root_domain, normalize_host, HistoryDb, UploadHistoryRecord};
use crate::inspector_fixer::{
    InspectorFixer, RecoveryAction, RESPONSE_HEADER_TIMEOUT_DIRECT_SECS,
    RESPONSE_HEADER_TIMEOUT_TOR_SECS, STALL_WATCHDOG_DIRECT_SECS, STALL_WATCHDOG_TOR_SECS,
};
use bytes::Bytes;
use futures_core::Stream;
use parking_lot::{Mutex, RwLock};
use reqwest::header::{HeaderMap, HeaderName, HeaderValue, CONTENT_LENGTH, CONTENT_TYPE, COOKIE};
use reqwest::{Body, Client, Method, Proxy};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::os::raw::c_char;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::{Duration, Instant};
use tokio::sync::{Notify, Semaphore};
use tokio_util::sync::CancellationToken;
use url::Url;
use uuid::Uuid;

pub const STREAM_CHUNK_BYTES: usize = 64 * 1024; // 64 KiB live streaming slices for 120ms real-time telemetry
const MAX_CONCURRENT_CHUNKS_DIRECT: usize = 6; // Cap simultaneous HTTP chunk sockets on Direct uplink (FIFO fair)
const MAX_CONCURRENT_CHUNKS_TOR: usize = 3; // Cap simultaneous HTTP chunk streams on Tor SOCKS5h (FIFO fair)
const HTTP2_STREAM_WINDOW_BYTES: u32 = 4 * 1024 * 1024; // 4 MiB per-stream HTTP/2 window (fits a full 4 MB block)
const HTTP2_CONNECTION_WINDOW_BYTES: u32 = 16 * 1024 * 1024; // 16 MiB connection window for 4-6 concurrent streams
const BLOB_BURST_WINDOW_MS: i64 = 120_000; // 120s aggregation window for chunked bursts
const JS_HEARTBEAT_FRESH_MS: i64 = 35_000; // 35s freshness window for 10s active JS chunker heartbeats
const GRACE_WINDOW_COMPLETE_SECS: u64 = 4; // Grace wait after reaching expectedTotalBytes
const SESSION_IDLE_TIMEOUT_SECS: u64 = 180; // 180s (3 min) incomplete chunk stream idle timeout -> FAILED (NEVER Completed)
const MAX_COMPLETION_TOLERANCE_BYTES: u64 = 64 * 1024; // Max framing tolerance: min(1%, 64 KiB)

pub type FdReadFn = extern "C" fn(fd: i32, offset: u64, dst: *mut u8, len: u64) -> i64;
pub type FdCloseFn = extern "C" fn(fd: i32);
pub type EventEmitFn = Arc<dyn Fn(&str) + Send + Sync>;
pub type TelemetryAddInFlightFn = extern "C" fn(
    session_id: *const c_char,
    delta_bytes: u64,
    total_bytes: u64,
    webview_id: *const c_char,
    request_id: *const c_char,
    chunk_loaded: u64,
    chunk_total: u64,
    is_parked: bool,
    parked_bytes: u64,
    is_screen_off: bool,
    screen_off_bytes: u64,
    last_chunk_ts_ms: u64,
);
pub type TelemetryCommitChunkFn = extern "C" fn(
    session_id: *const c_char,
    clear_in_flight_bytes: u64,
    committed_delta_bytes: u64,
    total_bytes: u64,
);
pub type TelemetryRollbackFn = extern "C" fn(session_id: *const c_char, rollback_bytes: u64);

fn str_to_safe_cstr(s: &str) -> CString {
    match CString::new(s) {
        Ok(cs) => cs,
        Err(err) => {
            let clean: Vec<u8> = err.into_vec().into_iter().filter(|&b| b != 0).collect();
            CString::new(clean).unwrap_or_default()
        }
    }
}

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
    pub webview_id: String,
    #[serde(default)]
    pub parent_session_id: String,
    #[serde(default)]
    pub aggregation_key: String,
    #[serde(default)]
    pub root_domain: String,
    pub target_url: String,
    #[serde(default = "default_method")]
    pub method: String,
    #[serde(default = "default_body_kind")]
    pub body_kind: String, // "multipart" | "raw_binary"
    #[serde(default = "default_field_name")]
    pub file_field_name: String,
    #[serde(default)]
    pub file_name: String,
    #[serde(default)]
    pub real_file_name: String,
    #[serde(default)]
    pub wire_file_name: String,
    #[serde(default = "default_mime")]
    pub mime_type: String,
    #[serde(default)]
    pub file_size_bytes: u64,
    #[serde(default)]
    pub parent_total_bytes: u64,
    #[serde(default)]
    pub expected_total_bytes: u64,
    #[serde(default)]
    pub slice_start: u64,
    #[serde(default)]
    pub is_chunk: bool,
    #[serde(default)]
    pub session_complete: bool,
    #[serde(default)]
    pub idle_timeout_secs: u64,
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

fn is_generic_blob_name(name: &str) -> bool {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return true;
    }
    let lower = trimmed.to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "blob"
            | "blob.bin"
            | "upload"
            | "upload.bin"
            | "binary_chunk"
            | "binary_chunk.bin"
            | "chunk"
            | "chunk.bin"
            | "file"
            | "file.bin"
            | "data"
            | "data.bin"
            | "part"
            | "part.bin"
            | "block"
            | "block.bin"
    )
}

fn is_synthetic_fallback_name(name: &str) -> bool {
    let lower = name.trim().to_ascii_lowercase();
    is_generic_blob_name(&lower) || lower.contains("_upload_")
}

/// Never exposes raw `"blob"` as a card title; prefers `real_file_name`, then non-generic
/// `file_name`, and falls back to `<host>_upload_<timestamp>.bin`.
fn sanitize_display_name(file_name: &str, real_file_name: &str, target_url: &str) -> String {
    if !is_generic_blob_name(real_file_name) {
        return real_file_name.trim().to_string();
    }
    if !is_generic_blob_name(file_name) {
        return file_name.trim().to_string();
    }
    let host = normalize_host(target_url);
    let prefix = if host.is_empty() {
        "site".to_string()
    } else {
        host
    };
    let ts_sec = HistoryDb::now_ms() / 1000;
    format!("{}_upload_{}.bin", prefix, ts_sec)
}

/// Strict completion guard:
/// NEVER allows `COMPLETED` if `expected_total_bytes > 0` and `uploaded_bytes` falls short
/// by more than `min(1% of expected_total_bytes, 64 KiB)` unless the site explicitly sent
/// `session_complete = true` on its final commit request.
fn is_byte_complete(
    uploaded_bytes: u64,
    expected_total_bytes: u64,
    explicit_session_complete: bool,
) -> bool {
    if explicit_session_complete {
        return true;
    }
    if expected_total_bytes == 0 {
        return uploaded_bytes > 0;
    }
    let tolerance = (expected_total_bytes / 100).min(MAX_COMPLETION_TOLERANCE_BYTES);
    uploaded_bytes.saturating_add(tolerance) >= expected_total_bytes
}

fn is_chunked_endpoint_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    lower.contains("/storage/blocks")
        || lower.contains("/blocks")
        || lower.contains("/chunks")
        || lower.contains("/parts")
        || lower.contains("uploadid=")
}

fn format_bytes_human(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = 1024.0 * 1024.0;
    const GB: f64 = 1024.0 * 1024.0 * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} GB", b / GB)
    } else if b >= MB {
        format!("{:.2} MB", b / MB)
    } else if b >= KB {
        format!("{:.1} KB", b / KB)
    } else {
        format!("{} B", bytes)
    }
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

/// Aggregates all concurrent and sequential chunks belonging to a single user file
/// isolated by `(webview_id, parent_session_id)` into ONE unified card, ONE byte counter,
/// ONE smoothed EWMA speed stream, and ONE SQLite WAL row.
struct UploadSessionState {
    upload_id: String,
    webview_id: String,
    parent_session_id: String,
    root_domain: String,
    is_chunked: AtomicBool,
    explicit_session_complete: AtomicBool,
    idle_timeout_secs: AtomicU64,
    expected_total_bytes: AtomicU64,
    completed_bytes: AtomicU64,
    bytes_uploaded_while_parked: AtomicU64,
    bytes_uploaded_while_screen_off: AtomicU64,
    last_chunk_timestamp_ms: AtomicI64,
    last_accounted_uploaded: AtomicU64,
    in_flight_chunks: AtomicUsize,
    chunk_count: AtomicU32,
    finalize_gen: AtomicU64,
    user_paused: AtomicBool,
    user_cancelled: AtomicBool,
    started_at: Instant,
    in_flight_bytes: Mutex<HashMap<String, u64>>,
    active_controls: Mutex<HashMap<String, Arc<ActiveTaskControl>>>,
    speed_state: Mutex<EwmaSpeedTracker>,
    last_sha256: Mutex<String>,
    last_response_body: Mutex<String>,
}

struct EwmaSpeedTracker {
    last_sample_at: Instant,
    last_bytes: u64,
    ewma_bps: f64,
}

impl UploadSessionState {
    #[allow(clippy::too_many_arguments)]
    fn new(
        upload_id: String,
        webview_id: String,
        parent_session_id: String,
        root_domain: String,
        is_chunked: bool,
        expected_total_bytes: u64,
        initial_completed_bytes: u64,
        initial_chunk_count: u32,
        initial_parked_bytes: u64,
        initial_screen_off_bytes: u64,
        initial_last_chunk_ms: i64,
        idle_timeout_secs: u64,
    ) -> Self {
        let now = Instant::now();
        let resolved_idle = if idle_timeout_secs > 0 {
            idle_timeout_secs
        } else {
            SESSION_IDLE_TIMEOUT_SECS
        };
        Self {
            upload_id,
            webview_id,
            parent_session_id,
            root_domain,
            is_chunked: AtomicBool::new(is_chunked),
            explicit_session_complete: AtomicBool::new(false),
            idle_timeout_secs: AtomicU64::new(resolved_idle),
            expected_total_bytes: AtomicU64::new(expected_total_bytes),
            completed_bytes: AtomicU64::new(initial_completed_bytes),
            bytes_uploaded_while_parked: AtomicU64::new(initial_parked_bytes),
            bytes_uploaded_while_screen_off: AtomicU64::new(initial_screen_off_bytes),
            last_chunk_timestamp_ms: AtomicI64::new(initial_last_chunk_ms),
            last_accounted_uploaded: AtomicU64::new(initial_completed_bytes),
            in_flight_chunks: AtomicUsize::new(0),
            chunk_count: AtomicU32::new(initial_chunk_count.max(1)),
            finalize_gen: AtomicU64::new(1),
            user_paused: AtomicBool::new(false),
            user_cancelled: AtomicBool::new(false),
            started_at: now,
            in_flight_bytes: Mutex::new(HashMap::new()),
            active_controls: Mutex::new(HashMap::new()),
            speed_state: Mutex::new(EwmaSpeedTracker {
                last_sample_at: now,
                last_bytes: initial_completed_bytes,
                ewma_bps: 0.0,
            }),
            last_sha256: Mutex::new(String::new()),
            last_response_body: Mutex::new(String::new()),
        }
    }

    fn total_uploaded_bytes(&self) -> u64 {
        let base = self.completed_bytes.load(Ordering::Acquire);
        let in_flight: u64 = self.in_flight_bytes.lock().values().copied().sum();
        base.saturating_add(in_flight)
    }

    fn unified_total_bytes(&self, uploaded: u64) -> u64 {
        self.expected_total_bytes.load(Ordering::Acquire).max(uploaded)
    }

    /// Atomically advances the high-water uploaded byte counter and credits any new
    /// bytes transferred while `is_parked == true` to `bytes_uploaded_while_parked`
    /// and while `is_screen_off == true` to `bytes_uploaded_while_screen_off`.
    fn record_progress_delta(
        &self,
        aggregate_uploaded: u64,
        is_parked: bool,
        is_screen_off: bool,
        now_ms: i64,
    ) -> (u64, u64) {
        self.last_chunk_timestamp_ms.store(now_ms, Ordering::Release);
        let mut prev = self.last_accounted_uploaded.load(Ordering::Acquire);
        while aggregate_uploaded > prev {
            match self.last_accounted_uploaded.compare_exchange_weak(
                prev,
                aggregate_uploaded,
                Ordering::AcqRel,
                Ordering::Acquire,
            ) {
                Ok(_) => {
                    let delta = aggregate_uploaded - prev;
                    let parked_total = if is_parked {
                        self.bytes_uploaded_while_parked
                            .fetch_add(delta, Ordering::AcqRel)
                            .saturating_add(delta)
                    } else {
                        self.bytes_uploaded_while_parked.load(Ordering::Acquire)
                    };
                    let screen_off_total = if is_screen_off {
                        self.bytes_uploaded_while_screen_off
                            .fetch_add(delta, Ordering::AcqRel)
                            .saturating_add(delta)
                    } else {
                        self.bytes_uploaded_while_screen_off.load(Ordering::Acquire)
                    };
                    return (parked_total, screen_off_total);
                }
                Err(actual) => prev = actual,
            }
        }
        (
            self.bytes_uploaded_while_parked.load(Ordering::Acquire),
            self.bytes_uploaded_while_screen_off.load(Ordering::Acquire),
        )
    }

    /// Computes smoothed EWMA speed (alpha = 0.25) and ETA across the unified session.
    fn sample_ewma_speed_and_eta(&self, uploaded: u64, total: u64) -> (u64, u64, u64) {
        let mut st = self.speed_state.lock();
        let now = Instant::now();
        let dt_sec = now.duration_since(st.last_sample_at).as_secs_f64();
        if dt_sec >= 0.12 {
            let delta = uploaded.saturating_sub(st.last_bytes);
            let instant_bps = delta as f64 / dt_sec.max(0.05);
            st.ewma_bps = if st.ewma_bps <= 0.0 {
                instant_bps
            } else {
                0.25 * instant_bps + 0.75 * st.ewma_bps
            };
            st.last_sample_at = now;
            st.last_bytes = uploaded;
        }
        let smoothed = st.ewma_bps.max(0.0) as u64;
        let elapsed_total = self.started_at.elapsed().as_secs_f64().max(0.1);
        let avg_bps = (uploaded as f64 / elapsed_total) as u64;
        let remaining = total.saturating_sub(uploaded);
        let eta = if smoothed > 64 {
            (remaining + smoothed - 1) / smoothed
        } else {
            0
        };
        (smoothed, avg_bps, eta)
    }
}

/// Custom `futures_core::Stream` wrapping every outgoing `reqwest::Body` (both single-file
/// `fd` streams and individual 4 MB `Blob`/chunk uploads). Reads and yields 64 KiB slices
/// directly from C++20 `FdStreamer`, reporting live `delta_bytes` straight into C++20
/// `TelemetryEngine` on every slice yielded to the TCP/TLS socket while computing SHA-256.
struct CountingBodyStream {
    fd: i32,
    fd_read: FdReadFn,
    offset: u64,
    end_offset: u64,
    prefix: Option<Bytes>,
    suffix: Option<Bytes>,
    sent_counter: Arc<AtomicU64>,
    last_activity_ms: Arc<AtomicU64>,
    body_writing_active: Arc<AtomicBool>,
    body_finished_ms: Arc<AtomicU64>,
    start_instant: Instant,
    hasher: Arc<Mutex<Sha256>>,
    cancel_token: CancellationToken,
    on_slice_sent: Arc<dyn Fn(u64, u64) + Send + Sync>, // (delta_bytes, total_sent_in_chunk)
}

impl CountingBodyStream {
    fn elapsed_ms(&self) -> u64 {
        self.start_instant.elapsed().as_millis() as u64
    }
}

impl Stream for CountingBodyStream {
    type Item = Result<Bytes, std::io::Error>;

    fn poll_next(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        let this = self.get_mut();
        if this.cancel_token.is_cancelled() {
            this.body_writing_active.store(false, Ordering::Release);
            return Poll::Ready(Some(Err(std::io::Error::new(
                std::io::ErrorKind::Interrupted,
                "Upload cancelled or paused",
            ))));
        }

        // 1. Emit multipart header prefix if present
        if let Some(prefix) = this.prefix.take() {
            this.last_activity_ms
                .store(this.elapsed_ms(), Ordering::Release);
            this.body_writing_active.store(true, Ordering::Release);
            return Poll::Ready(Some(Ok(prefix)));
        }

        // 2. Stream next 64 KiB slice directly from Android ParcelFileDescriptor
        if this.offset < this.end_offset {
            let remaining = this.end_offset - this.offset;
            let to_read = remaining.min(STREAM_CHUNK_BYTES as u64) as usize;
            let mut buf = vec![0u8; to_read];

            let n = (this.fd_read)(this.fd, this.offset, buf.as_mut_ptr(), to_read as u64);
            if n < 0 {
                this.body_writing_active.store(false, Ordering::Release);
                return Poll::Ready(Some(Err(std::io::Error::new(
                    std::io::ErrorKind::Other,
                    format!("Native fd pread error code {}", n),
                ))));
            }
            if n == 0 {
                this.offset = this.end_offset;
            } else {
                let read_len = n as usize;
                let delta = read_len as u64;
                buf.truncate(read_len);
                {
                    let mut h = this.hasher.lock();
                    h.update(&buf);
                }
                this.offset += delta;
                let total_sent = this
                    .sent_counter
                    .fetch_add(delta, Ordering::Relaxed)
                    + delta;
                this.last_activity_ms
                    .store(this.elapsed_ms(), Ordering::Release);
                this.body_writing_active.store(true, Ordering::Release);
                (this.on_slice_sent)(delta, total_sent);
                return Poll::Ready(Some(Ok(Bytes::from(buf))));
            }
        }

        // 3. Emit multipart closing boundary suffix if present
        if let Some(suffix) = this.suffix.take() {
            this.last_activity_ms
                .store(this.elapsed_ms(), Ordering::Release);
            this.body_writing_active.store(true, Ordering::Release);
            return Poll::Ready(Some(Ok(suffix)));
        }

        // 4. Request body fully written to socket; stamp body_finished_ms so the straggler
        //    watchdog transitions to its 25s (Direct) / 50s (Tor) response-header deadline.
        this.body_writing_active.store(false, Ordering::Release);
        let done_ms = this.elapsed_ms().max(1);
        let _ = this.body_finished_ms.compare_exchange(
            0,
            done_ms,
            Ordering::AcqRel,
            Ordering::Acquire,
        );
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
    telemetry_add_in_flight_cb: TelemetryAddInFlightFn,
    telemetry_commit_chunk_cb: TelemetryCommitChunkFn,
    telemetry_rollback_cb: TelemetryRollbackFn,
    sessions: Arc<Mutex<HashMap<String, Arc<UploadSessionState>>>>,
    /// Isolated by `(webview_id, parent_session_id)` -> `upload_id`
    session_key_to_upload_id: Arc<Mutex<HashMap<(String, String), String>>>,
    /// Isolated by `(webview_id, root_domain)` -> `(upload_id, last_updated_ms)`
    domain_to_upload_id: Arc<Mutex<HashMap<(String, String), (String, i64)>>>,
    /// Active JS chunker heartbeats per `webview_id` -> `(active_count, last_heartbeat_ms)`
    active_js_heartbeats: Arc<Mutex<HashMap<String, (i32, i64)>>>,
    /// Currently parked background WebView IDs (authoritative proof of website switching)
    parked_webviews: Arc<Mutex<HashSet<String>>>,
    /// True while Android display is off/locked (authoritative proof of screen-off transfer)
    screen_is_off: Arc<AtomicBool>,
    /// Bounded FIFO fair concurrency semaphore capping simultaneous Direct chunk HTTP sockets to 6
    direct_chunk_semaphore: Arc<Semaphore>,
    /// Bounded FIFO fair concurrency semaphore capping simultaneous Tor chunk HTTP streams to 3
    tor_chunk_semaphore: Arc<Semaphore>,
    /// Pooled Reqwest clients keyed by (is_tor, http1_only, socks_host, socks_port)
    client_pool: Mutex<HashMap<(bool, bool, String, u16), Client>>,
}

impl UploadEngine {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        db: Arc<HistoryDb>,
        adblock: Arc<AdblockEngine>,
        tor_cfg: Arc<RwLock<TorConfig>>,
        emit_event: EventEmitFn,
        fd_read: FdReadFn,
        fd_close: FdCloseFn,
        telemetry_add_in_flight_cb: TelemetryAddInFlightFn,
        telemetry_commit_chunk_cb: TelemetryCommitChunkFn,
        telemetry_rollback_cb: TelemetryRollbackFn,
    ) -> Self {
        Self {
            db,
            adblock,
            tor_cfg,
            emit_event,
            fd_read,
            fd_close,
            telemetry_add_in_flight_cb,
            telemetry_commit_chunk_cb,
            telemetry_rollback_cb,
            sessions: Arc::new(Mutex::new(HashMap::new())),
            session_key_to_upload_id: Arc::new(Mutex::new(HashMap::new())),
            domain_to_upload_id: Arc::new(Mutex::new(HashMap::new())),
            active_js_heartbeats: Arc::new(Mutex::new(HashMap::new())),
            parked_webviews: Arc::new(Mutex::new(HashSet::new())),
            screen_is_off: Arc::new(AtomicBool::new(false)),
            direct_chunk_semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_CHUNKS_DIRECT)),
            tor_chunk_semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_CHUNKS_TOR)),
            client_pool: Mutex::new(HashMap::new()),
        }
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

        let display_name = sanitize_display_name(&req.file_name, &req.real_file_name, &req.target_url);
        let expected_total = req
            .expected_total_bytes
            .max(req.parent_total_bytes)
            .max(req.file_size_bytes);
        let raw_is_generic = is_generic_blob_name(&req.file_name);
        let is_chunk_like = req.is_chunk
            || raw_is_generic
            || expected_total > req.file_size_bytes
            || is_chunked_endpoint_url(&req.target_url);

        // 1. Resolve existing parent upload isolated by (webview_id, parent_session_id)
        let existing_record = self.find_parent_record(
            &webview_id,
            &parent_session_key,
            &root_domain,
            is_chunk_like,
            raw_is_generic,
            now,
        );

        let (upload_id, session) = if let Some(mut existing) = existing_record {
            // Merge into the SINGLE existing parent record — NEVER create a duplicate "blob" row!
            if is_synthetic_fallback_name(&existing.file_name)
                && !is_synthetic_fallback_name(&display_name)
            {
                existing.file_name = display_name.clone();
            }
            if existing.webview_id.is_empty() && !webview_id.is_empty() {
                existing.webview_id = webview_id.clone();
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

            let sess = {
                let mut map = self.sessions.lock();
                if let Some(active_sess) = map.get(&existing.id) {
                    active_sess.is_chunked.store(true, Ordering::Release);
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
                        existing.parent_session_id.clone(),
                        existing.root_domain.clone(),
                        true,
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
                    "Unified upload session started ({} bytes)",
                    expected_total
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
                resolved_session_key.clone(),
                root_domain.clone(),
                is_chunk_like,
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

    fn find_parent_record(
        &self,
        webview_id: &str,
        parent_session_key: &str,
        root_domain: &str,
        is_chunk_like: bool,
        raw_is_generic: bool,
        now_ms: i64,
    ) -> Option<UploadHistoryRecord> {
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
                        ctrl.cancel_token.cancel();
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
                if let Some(session) = maybe_session {
                    session.user_paused.store(false, Ordering::SeqCst);
                    let controls: Vec<Arc<ActiveTaskControl>> =
                        session.active_controls.lock().values().cloned().collect();
                    for ctrl in &controls {
                        ctrl.paused.store(false, Ordering::SeqCst);
                        ctrl.resume_notify.notify_waiters();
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
                ctrl.cancel_token.cancel();
                ctrl.resume_notify.notify_waiters();
            }
            self.cleanup_session_maps(&session);
        }

        // Sweep any residual map references pointing to this upload_id
        self.sessions.lock().remove(clean_id);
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
            ctrl.resume_notify.notify_waiters();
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
                ctrl.cancel_token.cancel();
                ctrl.resume_notify.notify_waiters();
            }
        }
        self.sessions.lock().clear();
        self.session_key_to_upload_id.lock().clear();
        self.domain_to_upload_id.lock().clear();
        self.active_js_heartbeats.lock().clear();
        self.parked_webviews.lock().clear();
    }

    fn cleanup_session_maps(&self, session: &UploadSessionState) {
        self.sessions.lock().remove(&session.upload_id);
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
            let ev = serde_json::json!({
                "type": "WEBVIEW_SESSION_DONE",
                "webview_id": wvid
            });
            (self.emit_event)(&ev.to_string());
        }
    }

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
            tokio::time::sleep(grace_delay).await;
            if session.finalize_gen.load(Ordering::Acquire) != expected_gen {
                return;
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

            // STRICT COMPLETION GUARD: NEVER transition partial uploads to COMPLETED
            if is_byte_complete(uploaded, expected, explicit_complete) {
                let sha = session.last_sha256.lock().clone();
                let final_resp = session.last_response_body.lock().clone();
                let log_msg = if screen_off_bytes > 0 && parked_bytes > 0 {
                    format!(
                        "Unified upload completed ({} chunks, {} — {} while locked, {} while parked)",
                        chunks,
                        format_bytes_human(uploaded),
                        format_bytes_human(screen_off_bytes),
                        format_bytes_human(parked_bytes)
                    )
                } else if screen_off_bytes > 0 {
                    format!(
                        "Unified upload completed ({} chunks, {} — {} uploaded while screen off)",
                        chunks,
                        format_bytes_human(uploaded),
                        format_bytes_human(screen_off_bytes)
                    )
                } else if parked_bytes > 0 {
                    format!(
                        "Unified upload completed ({} chunks, {} — {} transferred while parked)",
                        chunks,
                        format_bytes_human(uploaded),
                        format_bytes_human(parked_bytes)
                    )
                } else {
                    format!(
                        "Unified upload completed ({} chunks, {} bytes)",
                        chunks, uploaded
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

                engine.cleanup_session_maps(&session);
                engine.emit_status_event(&session.upload_id, "COMPLETED", &log_msg);
                engine.maybe_emit_webview_session_done(&session.webview_id);
            } else {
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

                engine.cleanup_session_maps(&session);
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
        let use_http1 = force_http1 || is_onion;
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
            .connect_timeout(Duration::from_secs(if is_tor_route { 35 } else { 15 }))
            .read_timeout(Duration::from_secs(if is_tor_route { 60 } else { 30 }))
            .pool_max_idle_per_host(if is_tor_route {
                MAX_CONCURRENT_CHUNKS_TOR
            } else {
                MAX_CONCURRENT_CHUNKS_DIRECT
            })
            .pool_idle_timeout(Some(Duration::from_secs(60)))
            .tcp_keepalive(Some(Duration::from_secs(15)))
            .http2_initial_stream_window_size(Some(HTTP2_STREAM_WINDOW_BYTES))
            .http2_initial_connection_window_size(Some(HTTP2_CONNECTION_WINDOW_BYTES))
            .http2_adaptive_window(true)
            .http2_keep_alive_interval(Some(Duration::from_secs(15)))
            .http2_keep_alive_while_idle(true);

        if use_http1 {
            builder = builder.http1_only();
        }

        if is_tor_route {
            // socks5h:// forces remote Tor exit/rendezvous DNS resolution (zero DNS leaks)
            let proxy_uri = format!("socks5h://{}:{}", tor.socks_host, tor.socks_port);
            let proxy = Proxy::all(&proxy_uri)
                .map_err(|e| format!("Invalid Tor SOCKS5h proxy {}: {}", proxy_uri, e))?;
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
            let parent_cancel = control.cancel_token.clone();
            let acquired_permit = tokio::select! {
                res = active_semaphore.acquire_owned() => res.ok(),
                _ = parent_cancel.cancelled() => None,
            };
            let Some(chunk_permit) = acquired_permit else {
                if control.paused.load(Ordering::SeqCst)
                    || session.user_paused.load(Ordering::SeqCst)
                {
                    continue;
                }
                break;
            };

            if session.user_cancelled.load(Ordering::SeqCst) {
                drop(chunk_permit);
                break;
            }
            if control.paused.load(Ordering::SeqCst) || session.user_paused.load(Ordering::SeqCst) {
                drop(chunk_permit);
                continue;
            }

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
            let last_activity_ms = Arc::new(AtomicU64::new(0));
            let body_writing_active = Arc::new(AtomicBool::new(true));
            let body_finished_ms = Arc::new(AtomicU64::new(0));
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
                                boundary, part.name, part.value
                            )
                            .as_bytes(),
                        );
                    }
                    prefix.extend_from_slice(
                        format!(
                            "--{}\r\nContent-Disposition: form-data; name=\"{}\"; filename=\"{}\"\r\nContent-Type: {}\r\n\r\n",
                            boundary, req.file_field_name, wire_name, req.mime_type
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
            let watchdog_handle = tokio::spawn(async move {
                let mut ticker = tokio::time::interval(Duration::from_secs(1));
                loop {
                    ticker.tick().await;
                    if watchdog_cancel.is_cancelled() {
                        break;
                    }
                    let elapsed = attempt_start.elapsed().as_millis() as u64;
                    let finished_at = watchdog_finished.load(Ordering::Acquire);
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
                    if control.paused.load(Ordering::SeqCst)
                        || session.user_paused.load(Ordering::SeqCst)
                    {
                        session.in_flight_bytes.lock().insert(chunk_key.clone(), 0);
                        current_offset = 0;
                        continue;
                    }
                    break;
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
                        Err(e.to_string())
                    }
                }
            };

            match req_result {
                Ok(resp) => {
                    let status = resp.status().as_u16();
                    let resp_headers = resp.headers().clone();
                    let body_read_timeout = Duration::from_secs(if tor_route_now { 45 } else { 20 });
                    let body_text = match tokio::time::timeout(body_read_timeout, resp.text()).await {
                        Ok(Ok(txt)) => txt,
                        _ => String::new(),
                    };
                    // Release socket permit as soon as HTTP response body has been read
                    drop(chunk_permit);

                    let server_acked_offset = InspectorFixer::parse_resumed_offset(&resp_headers);
                    if let Some(acked) = server_acked_offset {
                        current_offset = acked.min(file_len);
                    }

                    // 1. Success (2xx)
                    if (200..=299).contains(&status) {
                        chunk_succeeded = true;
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

                        let is_chunked = session.is_chunked.load(Ordering::Acquire);
                        let single_shot_complete = !is_chunked
                            && is_byte_complete(
                                aggregate_uploaded,
                                expected_total,
                                explicit_complete,
                            );

                        let _ = self.db.update_progress(
                            &upload_id,
                            aggregate_uploaded,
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

                        if single_shot_complete {
                            let _ = self.db.update_status_and_log(
                                &upload_id,
                                "COMPLETED",
                                "",
                                Some(&format!(
                                    "HTTP {} verified — SHA-256 {}",
                                    status,
                                    &sha_hex[..sha_hex.len().min(16)]
                                )),
                                Some(&sha_hex),
                                Some(true),
                            );
                        }

                        let mut flat_headers = HashMap::new();
                        for (k, v) in resp_headers.iter() {
                            if let Ok(vs) = v.to_str() {
                                flat_headers.insert(k.as_str().to_string(), vs.to_string());
                            }
                        }

                        let ev = serde_json::json!({
                            "type": "complete",
                            "upload_id": upload_id,
                            "webview_id": session.webview_id,
                            "request_id": req.request_id,
                            "session_completed": single_shot_complete,
                            "uploaded_bytes": aggregate_uploaded,
                            "total_bytes": unified_total,
                            "is_parked": is_parked,
                            "bytes_uploaded_while_parked": parked_bytes,
                            "is_screen_off": is_screen_off,
                            "bytes_uploaded_while_screen_off": screen_off_bytes,
                            "last_chunk_timestamp_ms": now_ms,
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
                    let snippet: String = body_text.chars().take(180).collect();
                    match InspectorFixer::classify_error(
                        attempt,
                        &snippet,
                        Some(status),
                        force_http1,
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
                            tokio::select! {
                                _ = tokio::time::sleep(Duration::from_millis(delay_ms)) => {}
                                _ = parent_cancel.cancelled() => {}
                            }
                        }
                        RecoveryAction::FailTerminal(err)
                        | RecoveryAction::PauseForCaptcha(_, err) => {
                            chunk_failed_terminal = true;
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

                    match InspectorFixer::classify_error(attempt, &err_str, None, force_http1) {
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
                            chunk_failed_terminal = true;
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

            if (!session.is_chunked.load(Ordering::Acquire) && byte_complete)
                || chunk_failed_terminal
            {
                self.cleanup_session_maps(&session);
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

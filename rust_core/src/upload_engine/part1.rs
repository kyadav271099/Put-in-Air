use crate::adblock_engine::AdblockEngine;
use crate::history_db::{extract_root_domain, normalize_host, HistoryDb, UploadHistoryRecord};
use crate::inspector_fixer::{MAX_ATTEMPTS_CLEARNET, MAX_ATTEMPTS_ONION, 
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
use std::collections::{HashMap, HashSet, VecDeque};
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

// hyper can queue up to 16 slices before it writes, so the slice size bounds that queue (256 KiB).
pub const STREAM_CHUNK_BYTES: usize = 16 * 1024;
const MAX_CONCURRENT_CHUNKS_DIRECT: usize = 6; // Cap simultaneous HTTP chunk sockets on Direct uplink (FIFO fair)
const MAX_CONCURRENT_CHUNKS_TOR: usize = 3; // Cap simultaneous HTTP chunk streams on Tor SOCKS5h (FIFO fair)
const HTTP2_STREAM_WINDOW_BYTES: u32 = 4 * 1024 * 1024; // 4 MiB per-stream HTTP/2 window (fits a full 4 MB block)
const HTTP2_CONNECTION_WINDOW_BYTES: u32 = 16 * 1024 * 1024; // 16 MiB connection window for 4-6 concurrent streams
const BLOB_BURST_WINDOW_MS: i64 = 120_000; // 120s aggregation window for chunked bursts
const JS_HEARTBEAT_FRESH_MS: i64 = 35_000; // 35s freshness window for 10s active JS chunker heartbeats
const GRACE_WINDOW_COMPLETE_SECS: u64 = 2; // Grace wait after reaching expectedTotalBytes
const SESSION_IDLE_TIMEOUT_SECS: u64 = 180; // 180s (3 min) incomplete chunk stream idle timeout -> FAILED (NEVER Completed)
const MIN_COMPLETION_TOLERANCE_BYTES: u64 = 1024; // Floor for 1% framing tolerance
const PICKED_FILE_TTL_MS: i64 = 180_000; // 3-minute expiry for unstarted OS-picked file metadata
const MAX_COMPLETED_PICKED_IDS: usize = 100; // Bounded FIFO set of terminal picked_file_ids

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
pub type TelemetrySetActiveFlagsFn =
    extern "C" fn(active_session_count: u32, has_pending_picked_file: bool);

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
    pub picked_file_id: String,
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
    pub is_single_shot: bool,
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

fn is_synthetic_bin_upload_name(name: &str) -> bool {
    let lower = name.trim().to_ascii_lowercase();
    lower.contains("_upload_") && lower.ends_with(".bin")
}

fn is_ignored_external_rpc_url(url: &str) -> bool {
    let lower = url.trim().to_ascii_lowercase();
    if lower.is_empty() {
        return false;
    }
    const IGNORED_RPC_SUBSTRINGS: &[&str] = &[
        "/web-grpc/",
        "/grpc",
        "grpc-web",
        "prefetch",
        "fetchconstants",
        "streamassignments",
        "ux_analytics",
        "uxanalytics",
        "marketing_tracker",
        "marketingtracker",
        "fingerprintjs",
        "stormcrow",
        "idletimeout",
        "duckduckgo.com",
        "braintreegateway",
        "paypal.com/xoplatform",
    ];
    IGNORED_RPC_SUBSTRINGS.iter().any(|s| lower.contains(s))
}

/// Never exposes raw `"blob"` as a card title; prefers `real_file_name`, then non-generic
/// `file_name`, and falls back to `<host>_upload_<timestamp>.bin`.
/// Removes only control characters and path separators; the rest of the name is kept as is.
fn clean_name(name: &str) -> String {
    let clean: String = name
        .chars()
        .filter(|c| !c.is_control())
        .map(|c| if c == '/' || c == '\\' { '_' } else { c })
        .collect();
    match clean.trim() {
        "" => "file".to_string(),
        kept => kept.to_string(),
    }
}

/// Escapes a value placed inside a quoted multipart header, as browsers do.
fn quoted_header_value(value: &str) -> String {
    value.replace('\r', "%0D").replace('\n', "%0A").replace('"', "%22")
}

fn sanitize_display_name(file_name: &str, real_file_name: &str, target_url: &str) -> String {
    if !is_generic_blob_name(real_file_name) {
        return clean_name(real_file_name);
    }
    if !is_generic_blob_name(file_name) {
        return clean_name(file_name);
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
/// by more than `max(1% of expected_total_bytes, 1 KiB)` unless the site explicitly sent
/// `session_complete = true` or `is_single_shot = true`.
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
    let tolerance = (expected_total_bytes / 100).max(MIN_COMPLETION_TOLERANCE_BYTES);
    uploaded_bytes.saturating_add(tolerance) >= expected_total_bytes
}

fn build_file_identity_key(
    webview_id: &str,
    display_name: &str,
    expected_total_bytes: u64,
) -> Option<(String, String, u64)> {
    if expected_total_bytes == 0 || is_synthetic_fallback_name(display_name) {
        return None;
    }
    Some((
        webview_id.trim().to_string(),
        display_name.trim().to_ascii_lowercase(),
        expected_total_bytes,
    ))
}

fn is_within_size_tolerance(a: u64, b: u64) -> bool {
    if a == 0 || b == 0 {
        return false;
    }
    let max_val = a.max(b);
    let diff = a.abs_diff(b);
    let tolerance = (max_val / 100).max(MIN_COMPLETION_TOLERANCE_BYTES);
    diff <= tolerance
}

fn parse_content_range_header(raw: &str) -> Option<(u64, u64, u64)> {
    let clean = raw.trim();
    if clean.is_empty() {
        return None;
    }
    let after_bytes = clean
        .strip_prefix("bytes ")
        .or_else(|| clean.strip_prefix("BYTES "))
        .or_else(|| clean.split_once(' ').map(|(_, rest)| rest))?
        .trim();
    let (range_part, total_part) = after_bytes.split_once('/')?;
    let (start_s, end_s) = range_part.split_once('-')?;
    let start = start_s.trim().parse::<u64>().ok()?;
    let end = end_s.trim().parse::<u64>().ok()?;
    let total = if total_part.trim() == "*" {
        0
    } else {
        total_part.trim().parse::<u64>().unwrap_or(0)
    };
    Some((start, end, total))
}

fn is_chunked_endpoint_url(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    lower.contains("userstorage.mega.co.nz")
        || lower.contains("/ul/")
        || lower.contains("/storage/blocks")
        || lower.contains("/blocks")
        || lower.contains("/chunks")
        || lower.contains("/parts")
        || lower.contains("uploadid=")
}

/// Detects secondary/auxiliary thumbnail, preview, cover, poster, avatar, or tiny JSON/text RPC
/// requests fired alongside a large real file upload (e.g. SpaceByte generating a preview image)
/// so Rust executes them transparently over HTTP without creating a second DB card or corrupting
/// `uploaded_bytes`.
/// CRITICAL: NEVER drops binary chunks (`application/octet-stream` / empty MIME) just because
/// `body_bytes < 512 KB` — Mega.nz ramps chunks starting at 128 KB, 256 KB, 384 KB.
fn is_local_network_url(url: &Url) -> bool {
    match url.host() {
        Some(url::Host::Ipv4(ip)) => {
            ip.is_private() || ip.is_loopback() || ip.is_link_local() || ip.is_unspecified()
        }
        Some(url::Host::Ipv6(ip)) => {
            let first = ip.segments()[0];
            ip.is_loopback() || ip.is_unspecified() || (first & 0xfe00) == 0xfc00 || (first & 0xffc0) == 0xfe80
                || ip.to_ipv4_mapped().is_some()
        }
        Some(url::Host::Domain(d)) => d == "localhost" || d.ends_with(".local") || d.ends_with(".localhost"),
        None => true,
    }
}

fn is_auxiliary_thumbnail_or_metadata(
    target_url: &str,
    mime_type: &str,
    file_name: &str,
    body_bytes: u64,
    expected_total_bytes: u64,
) -> bool {
    const TWO_MB: u64 = 2 * 1024 * 1024;
    const HALF_MB: u64 = 512 * 1024;
    const SIXTY_FOUR_KB: u64 = 64 * 1024;

    if is_chunked_endpoint_url(target_url) {
        return false;
    }

    let url_lower = target_url.to_ascii_lowercase();
    let mime_lower = mime_type.trim().to_ascii_lowercase();
    let name_lower = file_name.trim().to_ascii_lowercase();

    // Never treat Mega's RPC endpoints as upload cards
    if url_lower.contains("/cs?")
        || url_lower.ends_with("/cs")
        || url_lower.contains("/sc?")
        || url_lower.ends_with("/sc")
        || url_lower.contains("/wsc")
    {
        return true;
    }

    let url_looks_aux = url_lower.contains("thumb")
        || url_lower.contains("thumbnail")
        || url_lower.contains("preview")
        || url_lower.contains("poster")
        || url_lower.contains("cover")
        || url_lower.contains("avatar")
        || url_lower.contains("/meta")
        || url_lower.contains("metadata");

    let name_looks_aux = name_lower.contains("thumb")
        || name_lower.contains("thumbnail")
        || name_lower.contains("preview")
        || name_lower.contains("poster")
        || name_lower.contains("cover")
        || name_lower.contains("avatar");

    if (url_looks_aux || name_looks_aux) && body_bytes < HALF_MB {
        return true;
    }

    // Small image/* preview/thumbnail generated for a > 2 MB upload
    if expected_total_bytes > TWO_MB && body_bytes < HALF_MB && mime_lower.starts_with("image/") {
        return true;
    }

    // Small JSON/text/form-urlencoded API RPC (< 64 KB)
    let mime_looks_rpc = mime_lower.starts_with("application/json")
        || mime_lower.contains("+json")
        || mime_lower.starts_with("text/")
        || mime_lower.starts_with("application/x-www-form-urlencoded");

    mime_looks_rpc && body_bytes < SIXTY_FOUR_KB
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

fn format_speed_human(bps: u64) -> String {
    if bps == 0 {
        return String::new();
    }
    format!("{}/s", format_bytes_human(bps))
}

fn format_eta_human(secs: u64) -> String {
    if secs == 0 {
        return String::new();
    }
    let hours = secs / 3600;
    let mins = (secs % 3600) / 60;
    let rem_secs = secs % 60;
    if hours > 0 {
        format!("{}h {}m", hours, mins)
    } else if mins > 0 {
        format!("{}m {}s", mins, rem_secs)
    } else {
        format!("{}s", rem_secs)
    }
}

fn retry_reason(error: &str, status: Option<u16>) -> (&'static str, &'static str) {
    let e = error.to_ascii_lowercase();
    match status {
        Some(_) => ("http_error", "Server error"),
        None if e.contains("header timeout") => ("timeout", "No reply from server"),
        None if e.contains("stall") => ("stall", "Connection stalled"),
        None if e.contains("socks") || e.contains("proxy") => ("socks5", "Tor connection failed"),
        None if e.contains("timed out") => ("timeout", "Connection timed out"),
        None => ("eof", "Connection lost"),
    }
}

fn one_line(text: &str, max: usize) -> String {
    text.chars().take(max).map(|c| if c.is_control() { ' ' } else { c }).collect()
}

fn truncate_display_name(name: &str, max_chars: usize) -> String {
    let clean = name.trim();
    let count = clean.chars().count();
    if count <= max_chars || max_chars < 6 {
        return clean.to_string();
    }
    let head: String = clean.chars().take(max_chars.saturating_sub(1)).collect();
    format!("{}…", head)
}

#[derive(Clone)]
pub struct TorConfig {
    pub enabled: bool,
    pub socks_host: String,
    pub socks_port: u16,
}

struct ActiveTaskControl {
    cancel_token: Mutex<CancellationToken>,
    paused: AtomicBool,
    resume_notify: Notify,
    updated_cookies: Mutex<Option<String>>,
    fd: AtomicI32,
}

impl ActiveTaskControl {
    fn new(fd: i32) -> Self {
        Self {
            cancel_token: Mutex::new(CancellationToken::new()),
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
/// What the network side is doing right now.
#[derive(Clone)]
enum NetPhase {
    Sending { attempt: u32, max: u32 },
    AwaitingReply,
    Retrying { next: u32, max: u32, until: Instant, why: &'static str },
}

struct UploadSessionState {
    phase: Mutex<NetPhase>,
    upload_id: String,
    webview_id: String,
    picked_file_id: String,
    parent_session_id: String,
    root_domain: String,
    file_identity_key: Mutex<Option<(String, String, u64)>>,
    is_chunked: AtomicBool,
    is_single_shot: AtomicBool,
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
        picked_file_id: String,
        parent_session_id: String,
        root_domain: String,
        file_identity_key: Option<(String, String, u64)>,
        is_chunked: bool,
        is_single_shot: bool,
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
            phase: Mutex::new(NetPhase::Sending { attempt: 1, max: 1 }),
            upload_id,
            webview_id,
            picked_file_id,
            parent_session_id,
            root_domain,
            file_identity_key: Mutex::new(file_identity_key),
            is_chunked: AtomicBool::new(is_chunked),
            is_single_shot: AtomicBool::new(is_single_shot),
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
/// `fd` streams and individual 4 MB `Blob`/chunk uploads). Reads and yields 16 KiB slices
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

impl CountingBodyStream {
    /// Switches the watchdog from the stall limit to the longer wait-for-reply limit.
    fn mark_body_sent(&self) {
        self.body_writing_active.store(false, Ordering::Release);
        let done_ms = self.elapsed_ms().max(1);
        let _ = self
            .body_finished_ms
            .compare_exchange(0, done_ms, Ordering::AcqRel, Ordering::Acquire);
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

        // Before the first byte: the connection is up and nothing is queued on it yet.
        if this.last_activity_ms.load(Ordering::Acquire) == 0 {
            limit_loopback_send_queue();
        }

        // 1. Emit multipart header prefix if present
        if let Some(prefix) = this.prefix.take() {
            this.last_activity_ms
                .store(this.elapsed_ms(), Ordering::Release);
            this.body_writing_active.store(true, Ordering::Release);
            return Poll::Ready(Some(Ok(prefix)));
        }

        // 2. Stream next 16 KiB slice directly from Android ParcelFileDescriptor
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
                return Poll::Ready(Some(Err(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    "The file ended early. Select it again.",
                ))));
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
                let body_len = total_sent + this.end_offset.saturating_sub(this.offset);
                let (shown_delta, shown_sent) = hold_back_until_reply(delta, total_sent, body_len);
                (this.on_slice_sent)(shown_delta, shown_sent);
                if this.offset >= this.end_offset && this.suffix.is_none() {
                    this.mark_body_sent();
                }
                return Poll::Ready(Some(Ok(Bytes::from(buf))));
            }
        }

        // 3. Emit multipart closing boundary suffix if present
        if let Some(suffix) = this.suffix.take() {
            this.last_activity_ms
                .store(this.elapsed_ms(), Ordering::Release);
            this.mark_body_sent();
            return Poll::Ready(Some(Ok(suffix)));
        }

        this.mark_body_sent();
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
    telemetry_set_active_flags_cb: TelemetrySetActiveFlagsFn,
    sessions: Arc<Mutex<HashMap<String, Arc<UploadSessionState>>>>,
    /// Hard 1-File = 1-Card deduplication by `(webview_id, picked_file_id)` -> `upload_id`
    picked_file_to_upload_id: Arc<Mutex<HashMap<(String, String), String>>>,
    /// Host-agnostic deduplication by `(webview_id, real_file_name_lower, expected_total_bytes)` -> `upload_id`
    file_identity_to_upload_id: Arc<Mutex<HashMap<(String, String, u64), String>>>,
    /// Isolated by `(webview_id, parent_session_id)` -> `upload_id`
    session_key_to_upload_id: Arc<Mutex<HashMap<(String, String), String>>>,
    /// Isolated by `(webview_id, root_domain)` -> `(upload_id, last_updated_ms)`
    domain_to_upload_id: Arc<Mutex<HashMap<(String, String), (String, i64)>>>,
    /// Active JS chunker heartbeats per `webview_id` -> `(active_count, last_heartbeat_ms)`
    active_js_heartbeats: Arc<Mutex<HashMap<String, (i32, i64)>>>,
    /// Strict per-`webview_id` pending OS-picked file metadata (NEVER shared globally across WebViews)
    pending_picked_files: Arc<Mutex<HashMap<String, PendingPickedFile>>>,
    /// Bounded FIFO set (last 100 IDs) of finished/failed/cancelled `picked_file_id`s so trailing
    /// HTTP pings or later browsing can NEVER resurrect or duplicate a card
    completed_picked_ids: Arc<Mutex<BoundedIdSet>>,
    /// Latest normalized page host per `webview_id` for Gate 4 cross-origin hijack protection
    webview_current_hosts: Arc<Mutex<HashMap<String, String>>>,
    /// Currently parked background WebView IDs (authoritative proof of website switching)
    parked_webviews: Arc<Mutex<HashSet<String>>>,
    /// True while Android display is off/locked (authoritative proof of screen-off transfer)
    screen_is_off: Arc<AtomicBool>,
    /// Most recently completed upload file name for foreground service completion notification
    last_completed_file_name: Arc<Mutex<String>>,
    /// Bounded FIFO fair concurrency semaphore capping simultaneous Direct chunk HTTP sockets to 6
    direct_chunk_semaphore: Arc<Semaphore>,
    /// Bounded FIFO fair concurrency semaphore capping simultaneous Tor chunk HTTP streams to 3
    tor_chunk_semaphore: Arc<Semaphore>,
    /// Pooled Reqwest clients keyed by (is_tor, http1_only, socks_host, socks_port)
    client_pool: Mutex<HashMap<(bool, bool, String, u16), Client>>,
}

#[derive(Debug, Default)]
struct BoundedIdSet {
    set: HashSet<String>,
    order: VecDeque<String>,
}

impl BoundedIdSet {
    fn insert(&mut self, id: String) {
        if id.is_empty() || !self.set.insert(id.clone()) {
            return;
        }
        self.order.push_back(id);
        while self.order.len() > MAX_COMPLETED_PICKED_IDS {
            if let Some(oldest) = self.order.pop_front() {
                self.set.remove(&oldest);
            }
        }
    }

    fn contains(&self, id: &str) -> bool {
        !id.is_empty() && self.set.contains(id)
    }

    fn remove(&mut self, id: &str) {
        if self.set.remove(id) {
            self.order.retain(|v| v != id);
        }
    }

    fn clear(&mut self) {
        self.set.clear();
        self.order.clear();
    }
}

#[derive(Debug, Clone)]
struct PendingPickedFile {
    picked_file_id: String,
    file_name: String,
    total_bytes: u64,
    origin_host: String,
    created_at_ms: i64,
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
        telemetry_set_active_flags_cb: TelemetrySetActiveFlagsFn,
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
            telemetry_set_active_flags_cb,
            sessions: Arc::new(Mutex::new(HashMap::new())),
            picked_file_to_upload_id: Arc::new(Mutex::new(HashMap::new())),
            file_identity_to_upload_id: Arc::new(Mutex::new(HashMap::new())),
            session_key_to_upload_id: Arc::new(Mutex::new(HashMap::new())),
            domain_to_upload_id: Arc::new(Mutex::new(HashMap::new())),
            active_js_heartbeats: Arc::new(Mutex::new(HashMap::new())),
            pending_picked_files: Arc::new(Mutex::new(HashMap::new())),
            completed_picked_ids: Arc::new(Mutex::new(BoundedIdSet::default())),
            webview_current_hosts: Arc::new(Mutex::new(HashMap::new())),
            parked_webviews: Arc::new(Mutex::new(HashSet::new())),
            screen_is_off: Arc::new(AtomicBool::new(false)),
            last_completed_file_name: Arc::new(Mutex::new(String::new())),
            direct_chunk_semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_CHUNKS_DIRECT)),
            tor_chunk_semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_CHUNKS_TOR)),
            client_pool: Mutex::new(HashMap::new()),
        }
    }

    /// Updates the current normalized host for `webview_id` so Gate 4 can reject cross-origin
    /// requests after navigating away from the `origin_host` where `file_picked` occurred.
    pub fn set_webview_host(&self, webview_id: &str, raw_host_or_url: &str) -> bool {
        let wvid = webview_id.trim();
        if wvid.is_empty() {
            return false;
        }
        let host = normalize_host(raw_host_or_url);
        if host.is_empty() {
            return false;
        }
        self.webview_current_hosts
            .lock()
            .insert(wvid.to_string(), host);
        true
    }

    /// Registers the latest OS-layer picked file metadata (`onShowFileChooser` / `ContentResolver`)
    /// strictly keyed by `webview_id` (NEVER globally or shared across WebViews).
    pub fn register_picked_file(
        &self,
        webview_id: &str,
        picked_file_id: &str,
        file_name: &str,
        total_bytes: u64,
    ) -> bool {
        let wvid = webview_id.trim().to_string();
        if wvid.is_empty() {
            return false;
        }
        let clean_name = file_name.trim().to_string();
        let clean_pid = if picked_file_id.trim().is_empty() {
            Uuid::new_v4().to_string()
        } else {
            picked_file_id.trim().to_string()
        };
        if clean_name.is_empty() && total_bytes == 0 {
            return false;
        }
        let now = HistoryDb::now_ms();
        let origin_host = self
            .webview_current_hosts
            .lock()
            .get(&wvid)
            .cloned()
            .unwrap_or_default();
        {
            let active_wvids: HashSet<String> = self
                .sessions
                .lock()
                .values()
                .map(|s| s.webview_id.clone())
                .collect();
            let mut guard = self.pending_picked_files.lock();
            guard.retain(|k, entry| {
                active_wvids.contains(k)
                    || now.saturating_sub(entry.created_at_ms) <= PICKED_FILE_TTL_MS
            });
            guard.insert(
                wvid,
                PendingPickedFile {
                    picked_file_id: clean_pid.clone(),
                    file_name: clean_name,
                    total_bytes,
                    origin_host,
                    created_at_ms: now,
                },
            );
        }
        self.completed_picked_ids.lock().remove(&clean_pid);
        self.sync_native_active_flags();
        true
    }

    /// Clears pending picked-file metadata for `webview_id` (e.g., when navigating to a new host)
    /// and immediately refreshes the C++20 lock-free `g_has_pending_picked_file` atomic flag.
    pub fn clear_picked_file(&self, webview_id: &str) -> bool {
        let wvid = webview_id.trim();
        if wvid.is_empty() {
            return false;
        }
        let removed = self.pending_picked_files.lock().remove(wvid).is_some();
        let has_active_for_wvid = self
            .sessions
            .lock()
            .values()
            .any(|s| s.webview_id == wvid);
        if !has_active_for_wvid {
            self.active_js_heartbeats.lock().remove(wvid);
        }
        self.sync_native_active_flags();
        removed
    }

    /// Authoritative strict per-`webview_id` check used by `WebViewClient.shouldInterceptRequest`.
    /// Returns `true` ONLY when `webview_id` has a non-expired, non-completed `PendingPickedFile`
    /// (NEVER falls back to any other WebView or global slot).
    pub fn has_pending_picked_file_for_webview(&self, webview_id: &str) -> bool {
        let wvid = webview_id.trim();
        if wvid.is_empty() {
            return false;
        }
        let now = HistoryDb::now_ms();
        let has_active = self
            .sessions
            .lock()
            .values()
            .any(|s| s.webview_id == wvid);
        let mut guard = self.pending_picked_files.lock();
        let Some(entry) = guard.get(wvid) else {
            return false;
        };
        if self.completed_picked_ids.lock().contains(&entry.picked_file_id) {
            guard.remove(wvid);
            drop(guard);
            self.sync_native_active_flags();
            return false;
        }
        if !has_active && now.saturating_sub(entry.created_at_ms) > PICKED_FILE_TTL_MS {
            guard.remove(wvid);
            drop(guard);
            self.sync_native_active_flags();
            return false;
        }
        true
    }

    fn is_picked_id_completed(&self, picked_file_id: &str, _now_ms: i64) -> bool {
        let pid = picked_file_id.trim();
        if pid.is_empty() {
            return false;
        }
        self.completed_picked_ids.lock().contains(pid)
    }

    /// Pushes live active-session count and pending picked-file status into C++20
    /// lock-free `std::atomic` flags so `MainActivity.onStop()` / `shouldInterceptRequest`
    /// never acquire Rust mutexes or block the UI thread.
    fn sync_native_active_flags(&self) {
        let now = HistoryDb::now_ms();
        let active_wvids: HashSet<String>;
        let sess_count: u32;
        {
            let sessions = self.sessions.lock();
            sess_count = sessions.len() as u32;
            active_wvids = sessions.values().map(|s| s.webview_id.clone()).collect();
        }
        let hb_active = {
            let mut hb = self.active_js_heartbeats.lock();
            hb.retain(|_, &mut (cnt, ts)| {
                cnt > 0 && now.saturating_sub(ts) <= JS_HEARTBEAT_FRESH_MS
            });
            hb.len() as u32
        };
        let active_count = sess_count.max(hb_active);
        let has_pending_picked = {
            let completed = self.completed_picked_ids.lock();
            let mut pf = self.pending_picked_files.lock();
            pf.retain(|k, entry| {
                !completed.contains(&entry.picked_file_id)
                    && (active_wvids.contains(k)
                        || now.saturating_sub(entry.created_at_ms) <= PICKED_FILE_TTL_MS)
            });
            !pf.is_empty()
        };
        (self.telemetry_set_active_flags_cb)(active_count, has_pending_picked);
    }

    /// Returns the live number of active upload sessions tracked in Rust.
    pub fn get_active_upload_count(&self) -> u32 {
        self.sessions.lock().len() as u32
    }

    /// Formats the Android foreground notification progress summary entirely in Rust,
    /// blending authoritative Rust session state with C++20 `TelemetryEngine` live EWMA
    /// speed and in-flight byte telemetry.
    pub fn get_notification_summary_json(&self) -> String {
        self.get_notification_summary_json_with_telemetry(0, 0, 0)
    }
}

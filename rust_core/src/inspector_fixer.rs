use rand::Rng;
use reqwest::header::HeaderMap;
use serde::{Deserialize, Serialize};
use std::time::Duration;
use tokio::net::TcpStream;
use url::Url;

pub const STALL_WATCHDOG_DIRECT_SECS: u64 = 30;
pub const STALL_WATCHDOG_TOR_SECS: u64 = 300;
pub const STALL_WATCHDOG_SECS: u64 = STALL_WATCHDOG_DIRECT_SECS;
pub const RESPONSE_HEADER_TIMEOUT_DIRECT_SECS: u64 = 45;
pub const RESPONSE_HEADER_TIMEOUT_TOR_SECS: u64 = 300;
pub const MAX_ATTEMPTS_ONION: u32 = 3;
pub const MAX_ATTEMPTS_CLEARNET: u32 = 3;

const RETRY_BASE_DELAY_MS: u64 = 3_000;
const RETRY_CAP_DELAY_MS: u64 = 30_000;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CaptchaDetection {
    pub provider: String,
    pub status_code: u16,
    pub host_url: String,
    pub reason: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RecoveryAction {
    RetryWithBackoff {
        delay_ms: u64,
        force_http1: bool,
        reason: String,
    },
    PauseForCaptcha(String, String), // (provider, reason)
    FailTerminal(String),
}

pub struct InspectorFixer;

impl InspectorFixer {
    /// Inspects HTTP status code, response headers, and body snippet for
    /// Cloudflare Turnstile, reCAPTCHA, hCaptcha, or WAF bot challenges.
    pub fn detect_captcha(
        status_code: u16,
        headers: &HeaderMap,
        body_snippet: &str,
        target_url: &str,
    ) -> Option<CaptchaDetection> {
        if status_code != 403 && status_code != 429 && status_code != 503 {
            return None;
        }

        let cf_mitigated = headers
            .get("cf-mitigated")
            .and_then(|v| v.to_str().ok())
            .unwrap_or("")
            .to_ascii_lowercase();
        let cf_ray = headers.contains_key("cf-ray");
        let server = headers
            .get("server")
            .and_then(|v| v.to_str().ok())
            .unwrap_or("")
            .to_ascii_lowercase();
        let lower_body = body_snippet.to_ascii_lowercase();

        let (provider, reason) = if cf_mitigated.contains("challenge")
            || lower_body.contains("just a moment...")
            || lower_body.contains("cf-turnstile")
            || lower_body.contains("challenges.cloudflare.com")
            || (cf_ray && lower_body.contains("checking your browser"))
            || (server.contains("cloudflare") && status_code == 403 && lower_body.contains("challenge"))
        {
            (
                "Cloudflare Turnstile / WAF".to_string(),
                format!("HTTP {} Cloudflare challenge detected", status_code),
            )
        } else if lower_body.contains("hcaptcha") || lower_body.contains("js.hcaptcha.com") {
            (
                "hCaptcha".to_string(),
                format!("HTTP {} hCaptcha verification required", status_code),
            )
        } else if lower_body.contains("g-recaptcha")
            || lower_body.contains("www.google.com/recaptcha")
            || lower_body.contains("recaptcha")
        {
            (
                "reCAPTCHA".to_string(),
                format!("HTTP {} reCAPTCHA challenge detected", status_code),
            )
        } else if status_code == 429 && lower_body.contains("captcha") {
            (
                "Rate-Limit CAPTCHA".to_string(),
                "HTTP 429 anti-bot verification required".to_string(),
            )
        } else {
            return None;
        };

        let host_url = Url::parse(target_url)
            .ok()
            .and_then(|u| u.origin().ascii_serialization().into())
            .filter(|s: &String| s != "null")
            .unwrap_or_else(|| target_url.to_string());

        Some(CaptchaDetection {
            provider,
            status_code,
            host_url,
            reason,
        })
    }

    /// Turns an HTML error page into the text a person would see, at most 300 characters.
    pub fn readable_text(body: &str) -> String {
        let mut rest = body;
        let mut text = String::new();
        while let Some(open) = rest.find('<') {
            text.push_str(&rest[..open]);
            text.push(' ');
            let tail = &rest[open..];
            let lower: String = tail.chars().take(10).collect::<String>().to_ascii_lowercase();
            let hidden = ["script", "style", "noscript"]
                .iter()
                .find(|name| lower[1..].starts_with(*name));
            let end = match hidden {
                Some(name) => {
                    let closing = format!("</{}", name);
                    tail.to_ascii_lowercase()
                        .find(&closing)
                        .and_then(|at| tail[at..].find('>').map(|gt| at + gt))
                }
                None => tail.find('>'),
            };
            rest = match end {
                Some(end) => &tail[end + 1..],
                None => "",
            };
        }
        text.push_str(rest);
        let text = text
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&");
        let words = text.split_whitespace().collect::<Vec<_>>().join(" ");
        words.chars().take(300).collect()
    }

    /// Detects HTTP/2 stream reset / framing / protocol errors (common on
    /// mobile network handoffs, `.onion` hidden services, and strict reverse proxies)
    /// so retries downgrade cleanly to HTTP/1.1 on a fresh client.
    pub fn should_fallback_http1(error_message: &str) -> bool {
        let lower = error_message.to_ascii_lowercase();
        lower.contains("stream reset")
            || lower.contains("stream_reset")
            || lower.contains("http2")
            || lower.contains("h2 protocol")
            || lower.contains("protocol error")
            || lower.contains("goaway")
            || lower.contains("refused_stream")
            || lower.contains("internal_error")
            || lower.contains("connection closed before message completed")
            || lower.contains("broken pipe")
            || lower.contains("connection reset")
    }

    /// Computes exponential backoff with jitter (`500ms -> 8s`) for 1-based retry `attempt`.
    pub fn backoff_with_jitter_ms(attempt: u32, base_ms: u64, cap_ms: u64) -> u64 {
        let shift = attempt.saturating_sub(1).min(8);
        let exp = 1u64.checked_shl(shift).unwrap_or(256);
        let target = base_ms.saturating_mul(exp).min(cap_ms);
        let jitter_span = (target / 4).max(1);
        let mut rng = rand::thread_rng();
        let jitter = rng.gen_range(0..=jitter_span);
        target
            .saturating_sub(jitter_span / 2)
            .saturating_add(jitter)
            .clamp(base_ms, cap_ms)
    }

    /// Classifies an upload failure or stall and selects the exact Auto-Fix action.
    /// Performs up to `MAX_AUTO_RETRIES` (6) silent in-Rust chunk retries with jittered
    /// backoff (`500ms -> 8s`) + fresh client / HTTP/1.1 fallback before surfacing any error.
    pub fn classify_error(
        attempt: u32,
        error_msg: &str,
        http_status: Option<u16>,
        already_http1: bool,
        max_attempts: u32,
    ) -> RecoveryAction {
        if let Some(code @ (400 | 401 | 403 | 404 | 405 | 413 | 415 | 422)) = http_status {
            return RecoveryAction::FailTerminal(format!(
                "Server rejected the upload (HTTP {}): {}",
                code, error_msg
            ));
        }

        if attempt >= max_attempts {
            return RecoveryAction::FailTerminal(format!(
                "Failed after {} attempts: {}",
                attempt, error_msg
            ));
        }

        if let Some(code) = http_status {
            if code == 408 || code == 429 || (500..=599).contains(&code) {
                let delay = Self::backoff_with_jitter_ms(
                    attempt,
                    RETRY_BASE_DELAY_MS,
                    RETRY_CAP_DELAY_MS,
                );
                let next_http1 = already_http1 || code == 502 || code == 503 || code == 504 || attempt >= 2;
                let proto_note = if next_http1 && !already_http1 {
                    " + HTTP/1.1 fallback"
                } else {
                    ""
                };
                return RecoveryAction::RetryWithBackoff {
                    delay_ms: delay,
                    force_http1: next_http1,
                    reason: format!(
                        "Transient HTTP {}{} -> silent retry in {}ms",
                        code, proto_note, delay
                    ),
                };
            }
        }

        let lower_err = error_msg.to_ascii_lowercase();
        let is_stall = lower_err.contains("stall") || lower_err.contains("header timeout");
        let h2_error = Self::should_fallback_http1(error_msg);
        let need_http1 = already_http1 || h2_error || is_stall || attempt >= 2;
        let delay = Self::backoff_with_jitter_ms(attempt, RETRY_BASE_DELAY_MS, RETRY_CAP_DELAY_MS);
        let reason = if h2_error && !already_http1 {
            format!(
                "Socket/HTTP2 reset -> fresh HTTP/1.1 client in {}ms",
                delay
            )
        } else if is_stall {
            let proto = if need_http1 && !already_http1 {
                "fresh TCP/HTTP1.1 socket"
            } else {
                "fresh socket"
            };
            format!("{} -> {} in {}ms", error_msg, proto, delay)
        } else {
            format!(
                "Transient network handoff ({}) -> silent retry in {}ms",
                error_msg, delay
            )
        };

        RecoveryAction::RetryWithBackoff {
            delay_ms: delay,
            force_http1: need_http1,
            reason,
        }
    }

    /// Probes Orbot SOCKS5 loopback or direct TCP connectivity for terminal diagnostics.
    pub async fn probe_route_health(tor_enabled: bool, socks_host: &str, socks_port: u16) -> (bool, String) {
        if tor_enabled {
            let addr = format!("{}:{}", socks_host, socks_port);
            match tokio::time::timeout(Duration::from_secs(4), TcpStream::connect(&addr)).await {
                Ok(Ok(_)) => (true, format!("Orbot SOCKS5 reachable at {}", addr)),
                Ok(Err(e)) => (false, format!("Orbot SOCKS5 unreachable ({}): {}", addr, e)),
                Err(_) => (false, format!("Orbot SOCKS5 timed out ({})", addr)),
            }
        } else {
            match tokio::time::timeout(Duration::from_secs(4), TcpStream::connect("1.1.1.1:443")).await {
                Ok(Ok(_)) => (true, "Direct network uplink healthy".to_string()),
                Ok(Err(e)) => (false, format!("Direct uplink probe failed: {}", e)),
                Err(_) => (false, "Direct uplink probe timed out".to_string()),
            }
        }
    }

    /// Parses server-acknowledged byte offset from TUS (`Upload-Offset`) or
    /// standard HTTP `Range: bytes=0-N` response headers for resumable recovery.
    pub fn parse_resumed_offset(headers: &HeaderMap) -> Option<u64> {
        if let Some(tus_offset) = headers
            .get("upload-offset")
            .and_then(|v| v.to_str().ok())
            .and_then(|s| s.trim().parse::<u64>().ok())
        {
            return Some(tus_offset);
        }

        if let Some(range) = headers.get("range").and_then(|v| v.to_str().ok()) {
            // e.g. "bytes=0-1048575"
            if let Some(dash_idx) = range.find('-') {
                let end_part = range[dash_idx + 1..].trim();
                if let Ok(end_byte) = end_part.parse::<u64>() {
                    return Some(end_byte.saturating_add(1));
                }
            }
        }
        None
    }
}

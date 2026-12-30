use rand::Rng;
use reqwest::header::HeaderMap;
use serde::{Deserialize, Serialize};
use std::time::Duration;
use tokio::net::TcpStream;
use url::Url;

pub const STALL_WATCHDOG_DIRECT_SECS: u64 = 30;
pub const STALL_WATCHDOG_TOR_SECS: u64 = 900;
pub const STALL_WATCHDOG_SECS: u64 = STALL_WATCHDOG_DIRECT_SECS;
pub const RESPONSE_HEADER_TIMEOUT_DIRECT_SECS: u64 = 45;
pub const RESPONSE_HEADER_TIMEOUT_TOR_SECS: u64 = 900;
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

    /// The words a person would see on an error page. Menus, headers and footers are left
    /// out, and anything the page marks as an error comes first.
    pub fn readable_text(body: &str) -> String {
        let mut page = body.to_string();
        for tag in ["head", "header", "nav", "footer", "script", "style", "noscript", "svg"] {
            page = Self::without_blocks(&page, tag);
        }
        let errors = Self::marked_errors(&page);
        let mut text = Self::plain_text(&page);
        if text.is_empty() {
            text = Self::plain_text(body);
        }
        if !errors.is_empty() {
            text = format!("{} | {}", errors, text);
        }
        text.chars().take(1500).collect()
    }

    /// Position of the next `<tag` or `</tag` at or after `from` (not a longer tag name).
    fn find_tag(lower: &str, prefix: &str, from: usize) -> Option<usize> {
        let mut pos = from;
        while let Some(found) = lower.get(pos..)?.find(prefix) {
            let start = pos + found;
            let next = lower[start + prefix.len()..].chars().next();
            if next.map_or(true, |c| c == '>' || c == '/' || c.is_whitespace()) {
                return Some(start);
            }
            pos = start + prefix.len();
        }
        None
    }

    fn without_blocks(html: &str, tag: &str) -> String {
        // ASCII lowercasing keeps every byte position, so indexes work on both strings.
        let lower = html.to_ascii_lowercase();
        let (open, close) = (format!("<{}", tag), format!("</{}", tag));
        let mut out = String::new();
        let mut pos = 0;
        while let Some(start) = Self::find_tag(&lower, &open, pos) {
            out.push_str(&html[pos..start]);
            out.push(' ');
            pos = Self::find_tag(&lower, &close, start)
                .and_then(|end| lower[end..].find('>').map(|gt| end + gt + 1))
                .unwrap_or(html.len());
        }
        out.push_str(&html[pos..]);
        out
    }

    fn marked_errors(page: &str) -> String {
        const WORDS: [&str; 6] = ["alert", "error", "danger", "flash", "invalid", "warning"];
        let lower = page.to_ascii_lowercase();
        let mut found: Vec<String> = Vec::new();
        let mut pos = 0;
        while let Some(start) = lower[pos..].find('<').map(|at| pos + at) {
            let Some(length) = lower[start..].find('>') else { break };
            let opening = &lower[start + 1..start + length];
            pos = start + length + 1;
            let name = opening
                .split(|c: char| c.is_whitespace() || c == '/')
                .next()
                .unwrap_or("");
            if !matches!(name, "div" | "p" | "span" | "ul" | "ol" | "li" | "section" | "small" | "strong")
                || !WORDS.iter().any(|w| opening[name.len()..].contains(w))
            {
                continue;
            }
            // Find the matching closing tag, allowing for the same tag nested inside.
            let (open, close) = (format!("<{}", name), format!("</{}", name));
            let (mut depth, mut cursor, mut end) = (1, pos, page.len());
            while depth > 0 {
                let Some(closing) = Self::find_tag(&lower, &close, cursor) else {
                    end = page.len();
                    break;
                };
                match Self::find_tag(&lower, &open, cursor) {
                    Some(nested) if nested < closing => {
                        depth += 1;
                        cursor = nested + open.len();
                    }
                    _ => {
                        depth -= 1;
                        end = closing;
                        cursor = closing + close.len();
                    }
                }
            }
            let message = Self::plain_text(&page[pos..end]);
            if !message.is_empty() && !found.contains(&message) {
                found.push(message);
            }
            pos = end;
        }
        found.join("; ")
    }

    fn plain_text(html: &str) -> String {
        let mut rest = html;
        let mut text = String::new();
        while let Some(open) = rest.find('<') {
            text.push_str(&rest[..open]);
            text.push(' ');
            rest = match rest[open..].find('>') {
                Some(end) => &rest[open + end + 1..],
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
        text.split_whitespace().collect::<Vec<_>>().join(" ")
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
            // The whole page text, so the server's reason is in the log even if it sits low down.
            log::warn!("PutAirUpload: server_said status={} {}", code, error_msg);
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

#[cfg(test)]
mod tests {
    use super::InspectorFixer;

    #[test]
    fn error_page_shows_the_marked_message_not_the_menu() {
        let page = "<!doctype html><html><head><title>Upload</title></head><body>\
            <header><a>[3cp]</a></header><nav><ul><li>Browse</li><li>My Channel</li></ul></nav>\
            <main><h1>Upload a video</h1><form>\
            <div class=\"flash flash-error\"><div>Title may only use letters.</div></div>\
            <p>Title * 3 to 120 characters.</p><path d=\"x\"/></form></main><footer>Sign out</footer></body></html>";
        let text = InspectorFixer::readable_text(page);
        assert!(text.starts_with("Title may only use letters. | Upload a video"), "{text}");
        assert!(!text.contains("My Channel") && !text.contains("Sign out"), "{text}");
    }

    #[test]
    fn page_without_marked_errors_and_plain_replies_still_read() {
        assert_eq!(InspectorFixer::readable_text("<html><body><h1>No</h1><p>Too big &amp; slow</p></body></html>"), "No Too big & slow");
        assert_eq!(InspectorFixer::readable_text("bad request"), "bad request");
        assert_eq!(InspectorFixer::readable_text("<head><title>Oops</title>"), "Oops");
    }
}

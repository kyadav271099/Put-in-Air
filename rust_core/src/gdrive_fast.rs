//! Direct Rust HTTP/2 Google Drive REST API v3 Fast-Path ("VLC-Speed" ~150-400ms).
//!
//! Bypasses rclone's cold `drive.Fs` initialization, Go dircache, and multi-second pacer
//! sleeps for directory listings and quota reads by issuing single pooled HTTP/2 GETs
//! over `reqwest` + `rustls`, while seamlessly handling OAuth2 token refresh and
//! persisting updated tokens back to `librclone.so`, `rclone.conf`, and SQLite WAL.

use crate::file_manager_db::FileManagerDb;
use crate::history_db::HistoryDb;
use crate::rclone_bridge::{self, FileEntry, QuotaInfo};
use once_cell::sync::{Lazy, OnceCell};
use parking_lot::RwLock;
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::{BTreeMap, HashMap};
use std::time::{Duration, Instant};
use url::{form_urlencoded, Url};

const DRIVE_FILES_API_URL: &str = "https://www.googleapis.com/drive/v3/files";
const DRIVE_ABOUT_API_URL: &str = "https://www.googleapis.com/drive/v3/about";
const GOOGLE_OAUTH_TOKEN_URL: &str = "https://oauth2.googleapis.com/token";
const DRIVE_FOLDER_MIME: &str = "application/vnd.google-apps.folder";
const DRIVE_SHORTCUT_MIME: &str = "application/vnd.google-apps.shortcut";
const TOKEN_REFRESH_LEAD_MS: i64 = 60_000;
const MAX_PAGINATION_PAGES: usize = 20;

static DIRECT_HTTP_CLIENT: OnceCell<reqwest::Client> = OnceCell::new();
static PROXIED_HTTP_CLIENT: Lazy<RwLock<Option<(String, reqwest::Client)>>> =
    Lazy::new(|| RwLock::new(None));
static DRIVE_CREDS_CACHE: Lazy<RwLock<HashMap<String, DriveAccountCreds>>> =
    Lazy::new(|| RwLock::new(HashMap::new()));

#[derive(Debug, Clone)]
pub struct DriveAccountCreds {
    pub access_token: String,
    pub refresh_token: String,
    pub token_type: String,
    pub expiry_ms: i64,
    pub client_id: String,
    pub client_secret: String,
    pub root_folder_id: String,
    pub team_drive: String,
}

#[derive(Debug, Clone)]
pub struct DriveListResult {
    pub entries: Vec<FileEntry>,
    pub folder_id: String,
    pub elapsed_ms: u64,
    pub retries: u32,
    pub token_refreshed: bool,
}

#[derive(Debug, Clone)]
pub struct DriveAboutResult {
    pub quota: QuotaInfo,
    pub token_refreshed: bool,
}

#[derive(Debug, Deserialize)]
struct DriveTokenJson {
    #[serde(default)]
    access_token: String,
    #[serde(default)]
    refresh_token: String,
    #[serde(default)]
    token_type: String,
    #[serde(default)]
    expiry: String,
}

#[derive(Debug, Deserialize)]
struct DriveFilesResponse {
    #[serde(rename = "nextPageToken", default)]
    next_page_token: Option<String>,
    #[serde(default)]
    files: Vec<DriveFileItem>,
}

#[derive(Debug, Deserialize)]
struct DriveShortcutDetails {
    #[serde(rename = "targetId", default)]
    target_id: String,
    #[serde(rename = "targetMimeType", default)]
    target_mime_type: String,
}

#[derive(Debug, Deserialize)]
struct DriveFileItem {
    #[serde(default)]
    id: String,
    #[serde(default)]
    name: String,
    #[serde(rename = "mimeType", default)]
    mime_type: String,
    #[serde(default)]
    size: Option<String>,
    #[serde(rename = "modifiedTime", default)]
    modified_time: String,
    #[serde(rename = "shortcutDetails", default)]
    shortcut_details: Option<DriveShortcutDetails>,
}

#[derive(Debug, Deserialize)]
struct DriveAboutResponse {
    #[serde(rename = "storageQuota", default)]
    storage_quota: Option<DriveStorageQuota>,
}

#[derive(Debug, Deserialize)]
struct DriveStorageQuota {
    #[serde(default)]
    limit: Option<String>,
    #[serde(default)]
    usage: Option<String>,
    #[serde(rename = "usageInDriveTrash", default)]
    usage_in_drive_trash: Option<String>,
}

#[derive(Debug, Deserialize)]
struct GoogleTokenRefreshResponse {
    #[serde(default)]
    access_token: String,
    #[serde(default)]
    expires_in: i64,
    #[serde(default)]
    token_type: String,
    #[serde(default)]
    refresh_token: Option<String>,
}

fn build_http_client(proxy_url: Option<&str>) -> Result<reqwest::Client, String> {
    let mut builder = reqwest::Client::builder()
        .pool_max_idle_per_host(8)
        .tcp_keepalive(Duration::from_secs(30))
        .connect_timeout(Duration::from_secs(6))
        .timeout(Duration::from_secs(12))
        .use_rustls_tls();

    if let Some(proxy_str) = proxy_url.map(str::trim).filter(|s| !s.is_empty()) {
        let proxy = reqwest::Proxy::all(proxy_str)
            .map_err(|e| format!("Invalid proxy URL '{}': {}", proxy_str, e))?;
        builder = builder.proxy(proxy);
    }

    builder
        .build()
        .map_err(|e| format!("Failed initializing HTTP/2 Drive client: {}", e))
}

fn get_http_client(proxy_url: Option<&str>) -> Result<reqwest::Client, String> {
    let clean_proxy = proxy_url.map(str::trim).filter(|s| !s.is_empty());
    match clean_proxy {
        None => {
            if let Some(client) = DIRECT_HTTP_CLIENT.get() {
                return Ok(client.clone());
            }
            let built = build_http_client(None)?;
            let _ = DIRECT_HTTP_CLIENT.set(built.clone());
            Ok(DIRECT_HTTP_CLIENT.get().cloned().unwrap_or(built))
        }
        Some(proxy_str) => {
            if let Some((ref cached_proxy, ref client)) = *PROXIED_HTTP_CLIENT.read() {
                if cached_proxy == proxy_str {
                    return Ok(client.clone());
                }
            }
            let built = build_http_client(Some(proxy_str))?;
            *PROXIED_HTTP_CLIENT.write() = Some((proxy_str.to_string(), built.clone()));
            Ok(built)
        }
    }
}

/// Hydrates in-memory Google Drive credentials from rclone config sections (or SQLite WAL)
/// so the very first directory listing avoids an extra `config/dump` roundtrip.
pub fn sync_creds_from_sections(sections: &BTreeMap<String, BTreeMap<String, String>>) {
    let mut cache = DRIVE_CREDS_CACHE.write();
    for (account_name, kv) in sections {
        let rtype = kv
            .get("type")
            .map(|s| s.trim())
            .unwrap_or("");
        if !rtype.eq_ignore_ascii_case("drive") {
            continue;
        }
        if let Some(creds) = parse_drive_creds_from_kv(kv) {
            cache.insert(account_name.trim().to_string(), creds);
        }
    }
}

pub fn invalidate_account(account_name: &str) {
    let key = account_name.trim();
    if !key.is_empty() {
        DRIVE_CREDS_CACHE.write().remove(key);
    }
}

fn parse_drive_creds_from_kv(kv: &BTreeMap<String, String>) -> Option<DriveAccountCreds> {
    let token_raw = kv.get("token")?.trim();
    if token_raw.is_empty() {
        return None;
    }
    let tok: DriveTokenJson = serde_json::from_str(token_raw).ok()?;
    if tok.access_token.trim().is_empty() && tok.refresh_token.trim().is_empty() {
        return None;
    }
    let expiry_ms = if tok.expiry.trim().is_empty() {
        0
    } else {
        rclone_bridge::parse_rfc3339_to_ms(tok.expiry.trim())
    };
    let root_folder_id = kv
        .get("root_folder_id")
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "root".to_string());
    let team_drive = kv
        .get("team_drive")
        .map(|s| s.trim().to_string())
        .unwrap_or_default();

    Some(DriveAccountCreds {
        access_token: tok.access_token.trim().to_string(),
        refresh_token: tok.refresh_token.trim().to_string(),
        token_type: if tok.token_type.trim().is_empty() {
            "Bearer".to_string()
        } else {
            tok.token_type.trim().to_string()
        },
        expiry_ms,
        client_id: kv
            .get("client_id")
            .map(|s| s.trim().to_string())
            .unwrap_or_default(),
        client_secret: kv
            .get("client_secret")
            .map(|s| s.trim().to_string())
            .unwrap_or_default(),
        root_folder_id,
        team_drive,
    })
}

async fn load_or_hydrate_creds(
    account_name: &str,
    db: Option<&FileManagerDb>,
) -> Result<DriveAccountCreds, String> {
    let key = account_name.trim();
    if key.is_empty() {
        return Err("Google Drive account name is empty".to_string());
    }
    if let Some(hit) = DRIVE_CREDS_CACHE.read().get(key).cloned() {
        return Ok(hit);
    }

    if let Ok(sections) = rclone_bridge::dump_config_sections().await {
        sync_creds_from_sections(&sections);
        if let Some(hit) = DRIVE_CREDS_CACHE.read().get(key).cloned() {
            return Ok(hit);
        }
    }

    if let Some(vault_db) = db {
        for rec in vault_db.list_accounts() {
            if rec.account_name.eq_ignore_ascii_case(key)
                && rec.provider_type.eq_ignore_ascii_case("drive")
            {
                if let Ok(kv) = serde_json::from_str::<BTreeMap<String, String>>(&rec.params_json) {
                    if let Some(creds) = parse_drive_creds_from_kv(&kv) {
                        DRIVE_CREDS_CACHE.write().insert(key.to_string(), creds.clone());
                        return Ok(creds);
                    }
                }
            }
        }
    }

    Err(format!(
        "Google Drive token unavailable for '{}'. Reconnect this account.",
        key
    ))
}

fn format_unix_ms_rfc3339(ms: i64) -> String {
    let total_secs = ms.div_euclid(1000);
    let days = total_secs.div_euclid(86_400);
    let secs_of_day = total_secs.rem_euclid(86_400);

    let hour = secs_of_day / 3600;
    let minute = (secs_of_day % 3600) / 60;
    let second = secs_of_day % 60;

    // Howard Hinnant's civil_from_days algorithm (exact UTC proleptic Gregorian)
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = y + if m <= 2 { 1 } else { 0 };

    format!(
        "{:04}-{:02}-{:02}T{:02}:{:02}:{:02}Z",
        year, m, d, hour, minute, second
    )
}

async fn refresh_access_token(
    client: &reqwest::Client,
    account_name: &str,
    current: &DriveAccountCreds,
) -> Result<DriveAccountCreds, String> {
    // Path A: Custom client_id & client_secret — direct ~150ms HTTP/2 OAuth2 token refresh
    if !current.client_id.is_empty()
        && !current.client_secret.is_empty()
        && !current.refresh_token.is_empty()
    {
        let body = form_urlencoded::Serializer::new(String::new())
            .append_pair("client_id", &current.client_id)
            .append_pair("client_secret", &current.client_secret)
            .append_pair("refresh_token", &current.refresh_token)
            .append_pair("grant_type", "refresh_token")
            .finish();

        let resp = client
            .post(GOOGLE_OAUTH_TOKEN_URL)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .body(body)
            .send()
            .await
            .map_err(classify_reqwest_err)?;

        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        if !status.is_success() {
            return Err(format!(
                "Google OAuth token refresh failed (HTTP {}): {}",
                status.as_u16(),
                extract_google_error_summary(&text)
            ));
        }

        let refreshed: GoogleTokenRefreshResponse = serde_json::from_str(&text)
            .map_err(|e| format!("Invalid Google token refresh JSON: {}", e))?;
        if refreshed.access_token.trim().is_empty() {
            return Err("Google OAuth token refresh returned empty access_token".to_string());
        }

        let now_ms = HistoryDb::now_ms();
        let ttl_secs = if refreshed.expires_in > 0 {
            refreshed.expires_in
        } else {
            3500
        };
        let new_expiry_ms = now_ms.saturating_add(ttl_secs.saturating_mul(1000));
        let new_refresh = refreshed
            .refresh_token
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| current.refresh_token.clone());
        let new_token_type = if refreshed.token_type.trim().is_empty() {
            "Bearer".to_string()
        } else {
            refreshed.token_type.trim().to_string()
        };

        let updated = DriveAccountCreds {
            access_token: refreshed.access_token.trim().to_string(),
            refresh_token: new_refresh.clone(),
            token_type: new_token_type.clone(),
            expiry_ms: new_expiry_ms,
            client_id: current.client_id.clone(),
            client_secret: current.client_secret.clone(),
            root_folder_id: current.root_folder_id.clone(),
            team_drive: current.team_drive.clone(),
        };

        DRIVE_CREDS_CACHE
            .write()
            .insert(account_name.trim().to_string(), updated.clone());

        let token_json_str = json!({
            "access_token": updated.access_token,
            "token_type": updated.token_type,
            "refresh_token": updated.refresh_token,
            "expiry": format_unix_ms_rfc3339(new_expiry_ms),
        })
        .to_string();

        // Keep librclone.so live config in sync for uploads/downloads/mutations
        let _ = rclone_bridge::update_remote(
            account_name,
            &json!({ "token": token_json_str }).to_string(),
        )
        .await;

        log::info!(
            "PutAirRclone: gdrive_fast_token_refreshed account={} mode=direct",
            account_name
        );
        return Ok(updated);
    }

    // Path B: Shared rclone client ID — trigger one lightweight rclone token refresh via
    // `operations/about`, then pull the fresh access_token straight from `config/dump`.
    if rclone_bridge::is_rclone_available() {
        let fs_spec = format!("{}:", account_name.trim().trim_end_matches(':'));
        let _ = rclone_bridge::rpc("operations/about", json!({ "fs": fs_spec })).await;
        if let Ok(sections) = rclone_bridge::dump_config_sections().await {
            sync_creds_from_sections(&sections);
            if let Some(fresh) = DRIVE_CREDS_CACHE.read().get(account_name.trim()).cloned() {
                if !fresh.access_token.is_empty() {
                    log::info!(
                        "PutAirRclone: gdrive_fast_token_refreshed account={} mode=rclone",
                        account_name
                    );
                    return Ok(fresh);
                }
            }
        }
    }

    Err("HTTP 401 Unauthorized: Google Drive token expired. Reconnect this account.".to_string())
}

fn escape_drive_query_literal(raw: &str) -> String {
    raw.replace('\\', "\\\\").replace('\'', "\\'")
}

fn classify_reqwest_err(err: reqwest::Error) -> String {
    if err.is_timeout() {
        "Google Drive request timed out".to_string()
    } else if err.is_connect() {
        format!("Google Drive network connection error: {}", err)
    } else {
        format!("Google Drive HTTP error: {}", err)
    }
}

fn extract_google_error_summary(body: &str) -> String {
    if let Ok(val) = serde_json::from_str::<Value>(body) {
        if let Some(err_obj) = val.get("error") {
            let msg = err_obj
                .get("message")
                .and_then(|v| v.as_str())
                .unwrap_or("");
            let reason = err_obj
                .get("errors")
                .and_then(|v| v.as_array())
                .and_then(|arr| arr.first())
                .and_then(|e| e.get("reason"))
                .and_then(|v| v.as_str())
                .unwrap_or("");
            if !reason.is_empty() && !msg.is_empty() {
                return format!("{} ({})", msg, reason);
            }
            if !msg.is_empty() {
                return msg.to_string();
            }
            if let Some(s) = err_obj.as_str() {
                return s.to_string();
            }
        }
    }
    body.lines()
        .map(str::trim)
        .find(|l| !l.is_empty())
        .unwrap_or("unknown error")
        .chars()
        .take(180)
        .collect()
}

fn is_retryable_drive_http_error(status: u16, body: &str) -> bool {
    if status == 429 || status == 500 || status == 502 || status == 503 || status == 504 {
        return true;
    }
    if status == 403 {
        let low = body.to_ascii_lowercase();
        return low.contains("ratelimitexceeded")
            || low.contains("rate_limit_exceeded")
            || low.contains("userratelimitexceeded")
            || low.contains("quotaexceeded")
            || low.contains("backenderror");
    }
    false
}

/// Resolves a `/`-separated folder display path into its exact Google Drive folder ID
/// and segment stack `Vec<(segment_name, folder_id)>` using the warm HTTP/2 pool.
pub async fn resolve_path_to_folder_id(
    account_name: &str,
    display_path: &str,
    proxy_url: Option<&str>,
    db: Option<&FileManagerDb>,
) -> Result<(String, Vec<(String, String)>), String> {
    let clean_path = display_path.trim().trim_matches('/');
    let mut creds = load_or_hydrate_creds(account_name, db).await?;
    let root_id = if creds.root_folder_id.is_empty() {
        "root".to_string()
    } else {
        creds.root_folder_id.clone()
    };

    if clean_path.is_empty() {
        return Ok((root_id, Vec::new()));
    }

    let client = get_http_client(proxy_url)?;
    let now_ms = HistoryDb::now_ms();
    if creds.access_token.is_empty()
        || (creds.expiry_ms > 0 && now_ms.saturating_add(TOKEN_REFRESH_LEAD_MS) >= creds.expiry_ms)
    {
        creds = refresh_access_token(&client, account_name, &creds).await?;
    }

    let mut parent_id = root_id;
    let mut stack = Vec::new();
    let mut refreshed_on_401 = false;

    for segment in clean_path.split('/').filter(|s| !s.is_empty()) {
        let q = format!(
            "'{}' in parents and name = '{}' and mimeType = '{}' and trashed = false",
            escape_drive_query_literal(&parent_id),
            escape_drive_query_literal(segment),
            DRIVE_FOLDER_MIME
        );
        let mut params = vec![
            ("q", q.as_str()),
            ("fields", "files(id,name)"),
            ("pageSize", "1"),
            ("supportsAllDrives", "true"),
            ("includeItemsFromAllDrives", "true"),
        ];
        if !creds.team_drive.is_empty() {
            params.push(("corpora", "drive"));
            params.push(("driveId", creds.team_drive.as_str()));
        }
        let url = Url::parse_with_params(DRIVE_FILES_API_URL, &params)
            .map_err(|e| format!("Failed building Drive folder resolve URL: {}", e))?;

        let mut resolved_id: Option<String> = None;
        for _ in 0..2 {
            let resp = client
                .get(url.clone())
                .bearer_auth(&creds.access_token)
                .send()
                .await
                .map_err(classify_reqwest_err)?;
            let status = resp.status().as_u16();
            let text = resp.text().await.unwrap_or_default();

            if status == 401 && !refreshed_on_401 {
                refreshed_on_401 = true;
                creds = refresh_access_token(&client, account_name, &creds).await?;
                continue;
            }
            if !(200..300).contains(&status) {
                return Err(format!(
                    "HTTP {}: {}",
                    status,
                    extract_google_error_summary(&text)
                ));
            }
            let parsed: DriveFilesResponse = serde_json::from_str(&text)
                .map_err(|e| format!("Invalid Google Drive folder lookup JSON: {}", e))?;
            if let Some(first) = parsed.files.into_iter().next() {
                if !first.id.is_empty() {
                    resolved_id = Some(first.id);
                }
            }
            break;
        }

        let Some(next_id) = resolved_id else {
            return Err(format!(
                "HTTP 404 directory not found: '{}'",
                display_path
            ));
        };
        stack.push((segment.to_string(), next_id.clone()));
        parent_id = next_id;
    }

    Ok((parent_id, stack))
}

/// Fetches a Google Drive directory in 1 single pooled HTTP/2 GET (~150-400 ms).
pub async fn list_folder_fast(
    account_name: &str,
    folder_id_opt: Option<&str>,
    parent_display_path: &str,
    proxy_url: Option<&str>,
    db: Option<&FileManagerDb>,
) -> Result<DriveListResult, String> {
    let started = Instant::now();
    let client = get_http_client(proxy_url)?;
    let mut creds = load_or_hydrate_creds(account_name, db).await?;
    let mut token_refreshed = false;

    let now_ms = HistoryDb::now_ms();
    if creds.access_token.is_empty()
        || (creds.expiry_ms > 0 && now_ms.saturating_add(TOKEN_REFRESH_LEAD_MS) >= creds.expiry_ms)
    {
        creds = refresh_access_token(&client, account_name, &creds).await?;
        token_refreshed = true;
    }

    let effective_folder_id = folder_id_opt
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
        .unwrap_or_else(|| {
            if creds.root_folder_id.is_empty() {
                "root".to_string()
            } else {
                creds.root_folder_id.clone()
            }
        });

    let clean_parent = parent_display_path.trim().trim_matches('/');
    let q = format!(
        "'{}' in parents and trashed = false",
        escape_drive_query_literal(&effective_folder_id)
    );

    let mut all_entries: Vec<FileEntry> = Vec::new();
    let mut next_page_token: Option<String> = None;
    let mut total_retries: u32 = 0;
    let mut refreshed_on_401 = false;
    let fast_backoffs_ms = [180u64, 450u64];

    for _page in 0..MAX_PAGINATION_PAGES {
        let mut params: Vec<(&str, String)> = vec![
            ("q", q.clone()),
            (
                "fields",
                "nextPageToken,files(id,name,mimeType,size,modifiedTime,shortcutDetails)"
                    .to_string(),
            ),
            ("pageSize", "1000".to_string()),
            ("orderBy", "folder,name_natural".to_string()),
            ("supportsAllDrives", "true".to_string()),
            ("includeItemsFromAllDrives", "true".to_string()),
        ];
        if !creds.team_drive.is_empty() {
            params.push(("corpora", "drive".to_string()));
            params.push(("driveId", creds.team_drive.clone()));
        }
        if let Some(ref tok) = next_page_token {
            params.push(("pageToken", tok.clone()));
        }

        let url = Url::parse_with_params(
            DRIVE_FILES_API_URL,
            params.iter().map(|(k, v)| (*k, v.as_str())),
        )
        .map_err(|e| format!("Failed building Drive list URL: {}", e))?;

        let mut page_attempt: usize = 0;
        let parsed_page: DriveFilesResponse = loop {
            let resp = client
                .get(url.clone())
                .bearer_auth(&creds.access_token)
                .send()
                .await
                .map_err(classify_reqwest_err)?;

            let status = resp.status().as_u16();
            let text = resp.text().await.unwrap_or_default();

            if status == 401 && !refreshed_on_401 {
                refreshed_on_401 = true;
                creds = refresh_access_token(&client, account_name, &creds).await?;
                token_refreshed = true;
                continue;
            }

            if (200..300).contains(&status) {
                break serde_json::from_str::<DriveFilesResponse>(&text)
                    .map_err(|e| format!("Invalid Google Drive files JSON: {}", e))?;
            }

            if page_attempt < fast_backoffs_ms.len()
                && is_retryable_drive_http_error(status, &text)
            {
                let jitter = (HistoryDb::now_ms().unsigned_abs() % 75) + 15;
                let delay_ms = fast_backoffs_ms[page_attempt].saturating_add(jitter);
                page_attempt += 1;
                total_retries = total_retries.saturating_add(1);
                log::info!(
                    "PutAirRclone: gdrive_fast_retry account={} folder_id={} status={} attempt={} delay_ms={}",
                    account_name,
                    effective_folder_id,
                    status,
                    page_attempt,
                    delay_ms
                );
                tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                continue;
            }

            return Err(format!(
                "HTTP {}: {}",
                status,
                extract_google_error_summary(&text)
            ));
        };

        for item in parsed_page.files {
            if item.name.is_empty() {
                continue;
            }
            let (effective_id, effective_mime) = if item.mime_type == DRIVE_SHORTCUT_MIME {
                if let Some(ref sc) = item.shortcut_details {
                    let tid = if !sc.target_id.is_empty() {
                        sc.target_id.clone()
                    } else {
                        item.id.clone()
                    };
                    let tmime = if !sc.target_mime_type.is_empty() {
                        sc.target_mime_type.clone()
                    } else {
                        item.mime_type.clone()
                    };
                    (tid, tmime)
                } else {
                    (item.id.clone(), item.mime_type.clone())
                }
            } else {
                (item.id.clone(), item.mime_type.clone())
            };

            let is_dir = effective_mime == DRIVE_FOLDER_MIME;
            let size = if is_dir {
                0
            } else {
                item.size
                    .as_deref()
                    .and_then(|s| s.parse::<u64>().ok())
                    .unwrap_or(0)
            };
            let mod_time_ms = if item.modified_time.is_empty() {
                0
            } else {
                rclone_bridge::parse_rfc3339_to_ms(&item.modified_time)
            };
            let mime = if is_dir {
                "inode/directory".to_string()
            } else if !effective_mime.is_empty() {
                effective_mime
            } else {
                rclone_bridge::infer_mime_from_extension(&item.name, false).to_string()
            };
            let entry_path = if clean_parent.is_empty() {
                item.name.clone()
            } else {
                format!("{}/{}", clean_parent, item.name)
            };

            all_entries.push(FileEntry {
                name: item.name,
                path: entry_path,
                size,
                mod_time_ms,
                is_dir,
                mime,
                readable: true,
                writable: true,
                id: effective_id.clone(),
                remote_id: effective_id,
                unique_key: String::new(),
            });
        }

        match parsed_page.next_page_token.filter(|s| !s.is_empty()) {
            Some(tok) => next_page_token = Some(tok),
            None => break,
        }
    }

    let elapsed_ms = started.elapsed().as_millis() as u64;
    log::info!(
        "PutAirRclone: gdrive_fast_list_ok account={} folder_id={} items={} elapsed_ms={}",
        account_name,
        effective_folder_id,
        all_entries.len(),
        elapsed_ms
    );

    Ok(DriveListResult {
        entries: all_entries,
        folder_id: effective_folder_id,
        elapsed_ms,
        retries: total_retries,
        token_refreshed,
    })
}

/// Fetches Google Drive storage quota in 1 single pooled HTTP/2 GET (~120 ms).
pub async fn about_fast(
    account_name: &str,
    proxy_url: Option<&str>,
    db: Option<&FileManagerDb>,
) -> Result<DriveAboutResult, String> {
    let client = get_http_client(proxy_url)?;
    let mut creds = load_or_hydrate_creds(account_name, db).await?;
    let mut token_refreshed = false;

    let now_ms = HistoryDb::now_ms();
    if creds.access_token.is_empty()
        || (creds.expiry_ms > 0 && now_ms.saturating_add(TOKEN_REFRESH_LEAD_MS) >= creds.expiry_ms)
    {
        creds = refresh_access_token(&client, account_name, &creds).await?;
        token_refreshed = true;
    }

    let url = Url::parse_with_params(
        DRIVE_ABOUT_API_URL,
        &[("fields", "storageQuota(usage,limit,usageInDriveTrash)")],
    )
    .map_err(|e| format!("Failed building Drive about URL: {}", e))?;

    let mut refreshed_on_401 = false;
    loop {
        let resp = client
            .get(url.clone())
            .bearer_auth(&creds.access_token)
            .send()
            .await
            .map_err(classify_reqwest_err)?;

        let status = resp.status().as_u16();
        let text = resp.text().await.unwrap_or_default();

        if status == 401 && !refreshed_on_401 {
            refreshed_on_401 = true;
            creds = refresh_access_token(&client, account_name, &creds).await?;
            token_refreshed = true;
            continue;
        }

        if !(200..300).contains(&status) {
            return Err(format!(
                "HTTP {}: {}",
                status,
                extract_google_error_summary(&text)
            ));
        }

        let parsed: DriveAboutResponse = serde_json::from_str(&text)
            .map_err(|e| format!("Invalid Google Drive about JSON: {}", e))?;
        let sq = parsed.storage_quota.unwrap_or(DriveStorageQuota {
            limit: None,
            usage: None,
            usage_in_drive_trash: None,
        });
        let total = sq
            .limit
            .as_deref()
            .and_then(|s| s.parse::<u64>().ok())
            .unwrap_or(0);
        let used = sq
            .usage
            .as_deref()
            .and_then(|s| s.parse::<u64>().ok())
            .unwrap_or(0);
        let trashed = sq
            .usage_in_drive_trash
            .as_deref()
            .and_then(|s| s.parse::<u64>().ok())
            .unwrap_or(0);
        let free = total.saturating_sub(used);

        return Ok(DriveAboutResult {
            quota: QuotaInfo {
                total_bytes: total,
                used_bytes: used,
                free_bytes: free,
                trashed_bytes: trashed,
                available: total > 0 || used > 0 || free > 0,
            },
            token_refreshed,
        });
    }
}

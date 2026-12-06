use crate::history_db::{normalize_host, HistoryDb};
use adblock::lists::{FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::resources::Resource;
use adblock::Engine;
use parking_lot::RwLock;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, SystemTime};
use url::Url;

/// Brave / EasyList / uBlock upstream filter list endpoints.
const UPSTREAM_LISTS: &[(&str, &str)] = &[
    ("easylist.txt", "https://easylist.to/easylist/easylist.txt"),
    ("easyprivacy.txt", "https://easylist.to/easylist/easyprivacy.txt"),
    (
        "ublock_filters.txt",
        "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt",
    ),
    (
        "brave_unbreak.txt",
        "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-unbreak.txt",
    ),
    (
        "peter_lowe.txt",
        "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=0&mimetype=plaintext",
    ),
    (
        "fanboy_annoyances.txt",
        "https://secure.fanboy.co.nz/fanboy-annoyance.txt",
    ),
];

const OAUTH_ALLOWLIST_HOSTS: &[&str] = &[
    "127.0.0.1",
    "localhost",
    "::1",
    "accounts.google.com",
    "oauth2.googleapis.com",
    "login.microsoftonline.com",
    "login.live.com",
    "msauth.net",
    "msftauth.net",
    "www.dropbox.com",
    "dropbox.com",
    "account.box.com",
    "app.box.com",
    "my.pcloud.com",
    "e.pcloud.com",
    "oauth.yandex.com",
    "oauth.yandex.ru",
    "id.yandex.ru",
    "auth.rclone.org",
    "accounts.zoho.com",
    "oauth.mail.ru",
    "connect.mail.ru",
];

fn is_oauth_allowlisted_host(raw_host: &str) -> bool {
    let host = raw_host
        .trim()
        .to_ascii_lowercase()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .to_string();
    if host.is_empty() {
        return false;
    }
    for allowed in OAUTH_ALLOWLIST_HOSTS {
        if host == *allowed || host.ends_with(&format!(".{}", allowed)) {
            return true;
        }
    }
    false
}

const CAPTCHA_ALLOWLIST_HOSTS: &[&str] = &[
    "challenges.cloudflare.com",
    "turnstile.cloudflare.com",
    "js.hcaptcha.com",
    "hcaptcha.com",
    "newassets.hcaptcha.com",
    "www.google.com",
    "www.gstatic.com",
    "www.recaptcha.net",
    "recaptcha.net",
    "api.arkoselabs.com",
    "client-api.arkoselabs.com",
];

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AdblockCheckResult {
    pub matched: bool,
    pub important: bool,
    pub exception: Option<String>,
    pub redirect: Option<String>,
    pub allowlisted_reason: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CosmeticResult {
    pub hide_selectors: Vec<String>,
    pub injected_script: String,
    pub generichide: bool,
}

pub struct AdblockEngine {
    engine: RwLock<Engine>,
    adblock_dir: PathBuf,
    db: Arc<HistoryDb>,
    site_overrides: RwLock<HashMap<String, bool>>,
    active_upload_hosts: RwLock<HashSet<String>>,
    loaded_rule_count: RwLock<usize>,
}

impl AdblockEngine {
    pub fn load_from_dir<P: AsRef<Path>>(adblock_dir: P, db: Arc<HistoryDb>) -> Self {
        let dir = adblock_dir.as_ref().to_path_buf();
        let _ = fs::create_dir_all(&dir);
        let (engine, count) = Self::compile_engine(&dir);
        let persisted = db.get_all_site_adblock().unwrap_or_default();
        Self {
            engine: RwLock::new(engine),
            adblock_dir: dir,
            db,
            site_overrides: RwLock::new(persisted),
            active_upload_hosts: RwLock::new(HashSet::new()),
            loaded_rule_count: RwLock::new(count),
        }
    }

    fn compile_engine(dir: &Path) -> (Engine, usize) {
        let mut filter_set = FilterSet::new(false);
        let mut total_lines = 0usize;

        let list_files = [
            "easylist.txt",
            "easyprivacy.txt",
            "ublock_filters.txt",
            "brave_unbreak.txt",
            "peter_lowe.txt",
            "fanboy_annoyances.txt",
        ];

        for name in &list_files {
            let path = dir.join(name);
            if let Ok(contents) = fs::read_to_string(&path) {
                let rule_count = contents
                    .lines()
                    .map(str::trim)
                    .filter(|l| !l.is_empty() && !l.starts_with('!'))
                    .count();
                total_lines += rule_count;
                filter_set.add_filter_list(contents, ParseOptions::default());
            }
        }

        let mut engine = Engine::new_with_filter_set(filter_set);

        let resources_path = dir.join("resources.json");
        if let Ok(res_json) = fs::read_to_string(&resources_path) {
            if let Ok(resources) = serde_json::from_str::<Vec<Resource>>(&res_json) {
                engine.use_resources(resources);
            }
        }

        (engine, total_lines)
    }

    pub fn set_site_enabled(&self, raw_host: &str, enabled: bool) -> Result<(), String> {
        let host = normalize_host(raw_host);
        if host.is_empty() {
            return Ok(());
        }
        self.db
            .set_site_adblock(&host, enabled)
            .map_err(|e| format!("SQLite set_site_adblock failed: {}", e))?;
        self.site_overrides.write().insert(host, enabled);
        Ok(())
    }

    pub fn is_site_enabled(&self, raw_host_or_url: &str) -> bool {
        let host = normalize_host(raw_host_or_url);
        if host.is_empty() {
            return true;
        }
        if let Some(&val) = self.site_overrides.read().get(&host) {
            return val;
        }
        self.db.is_site_adblock_enabled(&host).unwrap_or(true)
    }

    pub fn all_site_overrides(&self) -> HashMap<String, bool> {
        self.site_overrides.read().clone()
    }

    pub fn register_active_upload_host(&self, url_str: &str) {
        if let Ok(parsed) = Url::parse(url_str) {
            if let Some(host) = parsed.host_str() {
                self.active_upload_hosts
                    .write()
                    .insert(host.to_ascii_lowercase());
            }
        }
    }

    pub fn unregister_active_upload_host(&self, url_str: &str) {
        if let Ok(parsed) = Url::parse(url_str) {
            if let Some(host) = parsed.host_str() {
                self.active_upload_hosts
                    .write()
                    .remove(&host.to_ascii_lowercase());
            }
        }
    }

    fn check_safety_allowlist(
        &self,
        url_str: &str,
        source_url_str: &str,
        request_type: &str,
    ) -> Option<&'static str> {
        let parsed = Url::parse(url_str).ok()?;
        let host = parsed.host_str()?.to_ascii_lowercase();

        // 0. Always allow local OAuth2 loopback callbacks (127.0.0.1, localhost, ::1) and
        //    cloud OAuth2 identity provider domains (both target and active OAuth page subresources)
        //    so zero-copy-paste cloud login never fails or gets blocked.
        if is_oauth_allowlisted_host(&host) {
            return Some("oauth_identity_allowlist");
        }
        if !source_url_str.is_empty() {
            if let Ok(src_parsed) = Url::parse(source_url_str) {
                if let Some(src_host) = src_parsed.host_str() {
                    if is_oauth_allowlisted_host(src_host) {
                        return Some("oauth_page_subresource_allowlist");
                    }
                }
            }
        }

        // 1. Always allow CAPTCHA / anti-bot challenge domains so logins & uploads never deadlock
        for allowed in CAPTCHA_ALLOWLIST_HOSTS {
            if host == *allowed || host.ends_with(&format!(".{}", allowed)) {
                return Some("captcha_challenge_allowlist");
            }
        }

        // 2. Always allow hosts currently hosting an active background upload
        {
            let active = self.active_upload_hosts.read();
            if active.contains(&host) {
                return Some("active_upload_endpoint");
            }
        }

        // 3. Always allow S3/R2/GCS presigned upload URLs
        let query = parsed.query().unwrap_or("");
        if query.contains("X-Amz-Signature=")
            || query.contains("X-Goog-Signature=")
            || query.contains("Signature=")
        {
            return Some("presigned_upload_url");
        }

        // 3b. First-party Mega sibling/storage domains & SpaceByte storage subdomains:
        //     Never allow third-party filter lists to block Mega WebWorkers, API, or encrypted
        //     userstorage chunk uploads even when Referrer-Policy omits source_url.
        let path_lower = parsed.path().to_ascii_lowercase();
        let is_explicit_ad_path = path_lower.contains("/ads/")
            || path_lower.contains("/adserver")
            || path_lower.contains("/doubleclick")
            || path_lower.contains("/pagead");
        if !is_explicit_ad_path
            && (host == "mega.nz"
                || host.ends_with(".mega.nz")
                || host == "mega.co.nz"
                || host.ends_with(".mega.co.nz")
                || host == "mega.io"
                || host.ends_with(".mega.io")
                || host == "spacebyte.in"
                || host.ends_with(".spacebyte.in")
                || host == "spacebyte.cloud"
                || host.ends_with(".spacebyte.cloud"))
        {
            return Some("first_party_cloud_storage_allowlist");
        }

        // 4. First-party / same-site & WebWorker / WASM / auth safety:
        //    Never block same-site scripts, WASM crypto modules, WebWorkers, or SSO endpoints
        //    (e.g., account.proton.me <-> drive.proton.me, *.protonmail.com, mega.nz, drive.google.com)
        //    while continuing to block third-party ad networks and cross-site trackers.
        if !source_url_str.is_empty() {
            if let Ok(source_parsed) = Url::parse(source_url_str) {
                if let Some(source_host_raw) = source_parsed.host_str() {
                    let source_host = source_host_raw.to_ascii_lowercase();
                    if is_same_site_or_trusted_suite(&host, &source_host) {
                        let path_lower = parsed.path().to_ascii_lowercase();
                        let rt_lower = request_type.to_ascii_lowercase();
                        let is_core_app_resource = matches!(
                            rt_lower.as_str(),
                            "script"
                                | "wasm"
                                | "worker"
                                | "serviceworker"
                                | "sharedworker"
                                | "stylesheet"
                                | "font"
                                | "document"
                                | "sub_frame"
                                | "xmlhttprequest"
                                | "fetch"
                        ) || path_lower.ends_with(".wasm")
                            || path_lower.ends_with(".js")
                            || path_lower.ends_with(".mjs")
                            || path_lower.ends_with(".css")
                            || path_lower.contains("worker")
                            || path_lower.contains("/auth")
                            || path_lower.contains("/oauth")
                            || path_lower.contains("/api/");

                        // Only allow first-party resources that aren't explicit ad/telemetry beacons
                        let is_first_party_ad_beacon = path_lower.contains("/ads/")
                            || path_lower.contains("/adserver")
                            || path_lower.contains("/doubleclick")
                            || path_lower.contains("/pagead");

                        if is_core_app_resource && !is_first_party_ad_beacon {
                            return Some("first_party_app_resource");
                        }
                    }
                }
            }
        }

        None
    }

    pub fn check_network_url(
        &self,
        url: &str,
        source_url: &str,
        request_type: &str,
    ) -> AdblockCheckResult {
        // Strictly enforce persistent per-site OFF toggle before evaluating any filter rules
        if (!source_url.is_empty() && !self.is_site_enabled(source_url))
            || !self.is_site_enabled(url)
        {
            return AdblockCheckResult {
                matched: false,
                important: false,
                exception: Some("site_adblock_disabled_by_user".to_string()),
                redirect: None,
                allowlisted_reason: Some("site_adblock_disabled_by_user".to_string()),
            };
        }

        if let Some(reason) = self.check_safety_allowlist(url, source_url, request_type) {
            return AdblockCheckResult {
                matched: false,
                important: false,
                exception: Some(reason.to_string()),
                redirect: None,
                allowlisted_reason: Some(reason.to_string()),
            };
        }

        let req = match Request::new(url, source_url, request_type, "GET") {
            Ok(r) => r,
            Err(_) => {
                return AdblockCheckResult {
                    matched: false,
                    important: false,
                    exception: None,
                    redirect: None,
                    allowlisted_reason: None,
                }
            }
        };

        let guard = self.engine.read();
        let res = guard.check_network_request(&req);
        AdblockCheckResult {
            matched: res.filter.is_some() && (res.exception.is_none() || res.important),
            important: res.important,
            exception: res.exception.map(|e| format!("{:?}", e)),
            redirect: res.redirect,
            allowlisted_reason: None,
        }
    }

    pub fn get_cosmetic_resources(&self, url: &str) -> CosmeticResult {
        if !self.is_site_enabled(url) {
            return CosmeticResult {
                hide_selectors: Vec::new(),
                injected_script: String::new(),
                generichide: false,
            };
        }
        if let Ok(parsed) = Url::parse(url) {
            if let Some(host) = parsed.host_str() {
                if is_oauth_allowlisted_host(host) {
                    return CosmeticResult {
                        hide_selectors: Vec::new(),
                        injected_script: String::new(),
                        generichide: false,
                    };
                }
            }
        }
        let guard = self.engine.read();
        let cosmetic = guard.url_cosmetic_resources(url);
        CosmeticResult {
            hide_selectors: cosmetic.hide_selectors.into_iter().collect(),
            injected_script: cosmetic.injected_script,
            generichide: cosmetic.generichide,
        }
    }

    pub fn loaded_rules(&self) -> usize {
        *self.loaded_rule_count.read()
    }

    /// Tor-aware background fetcher for Speed Dial favicons (`<link rel="apple-touch-icon">`,
    /// `<link rel="icon">`, or `/favicon.ico`) saved directly to `dest_path`.
    pub async fn fetch_favicon_to_file(
        page_url: &str,
        dest_path: &str,
        tor_enabled: bool,
        socks_host: &str,
        socks_port: u16,
    ) -> Result<String, String> {
        let base_url = Url::parse(page_url).map_err(|e| format!("Invalid URL: {}", e))?;
        let is_onion = base_url
            .host_str()
            .map(|h| h.to_ascii_lowercase().ends_with(".onion"))
            .unwrap_or(false);

        let mut builder = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(12))
            .timeout(Duration::from_secs(20))
            .user_agent("Mozilla/5.0 (Linux; Android 17) AppleWebKit/537.36 Chrome/135.0 Mobile Safari/537.36");

        if tor_enabled || is_onion {
            let proxy_url = format!("socks5h://{}:{}", socks_host, socks_port);
            let proxy = reqwest::Proxy::all(&proxy_url)
                .map_err(|e| format!("Invalid Tor proxy: {}", e))?;
            builder = builder.proxy(proxy);
        }

        let client = builder
            .build()
            .map_err(|e| format!("Favicon client init failed: {}", e))?;

        let mut candidates: Vec<Url> = Vec::new();
        if let Ok(resp) = client.get(base_url.clone()).send().await {
            if resp.status().is_success() {
                if let Ok(html) = resp.text().await {
                    let head_slice = if html.len() > 65_536 {
                        let mut cut = 65_536;
                        while cut > 0 && !html.is_char_boundary(cut) {
                            cut -= 1;
                        }
                        &html[..cut]
                    } else {
                        &html
                    };
                    for href in extract_icon_hrefs(head_slice) {
                        if let Ok(resolved) = base_url.join(&href) {
                            candidates.push(resolved);
                        }
                    }
                }
            }
        }
        if let Ok(root_ico) = base_url.join("/favicon.ico") {
            candidates.push(root_ico);
        }

        for icon_url in candidates {
            if let Ok(resp) = client.get(icon_url).send().await {
                if resp.status().is_success() {
                    if let Ok(bytes) = resp.bytes().await {
                        if bytes.len() >= 32 && bytes.len() <= 2 * 1024 * 1024 {
                            let target = Path::new(dest_path);
                            if let Some(parent) = target.parent() {
                                let _ = fs::create_dir_all(parent);
                            }
                            let tmp = format!("{}.tmp", dest_path);
                            if fs::write(&tmp, &bytes).is_ok() && fs::rename(&tmp, target).is_ok() {
                                return Ok(dest_path.to_string());
                            }
                        }
                    }
                }
            }
        }

        Err("No valid favicon found".to_string())
    }

    /// Tor-aware background updater for Brave / EasyList / uBlock filter lists.
    pub async fn update_lists_if_stale(
        &self,
        force: bool,
        tor_enabled: bool,
        socks_host: &str,
        socks_port: u16,
    ) -> Result<usize, String> {
        let stamp_path = self.adblock_dir.join(".last_update");
        if !force {
            if let Ok(meta) = fs::metadata(&stamp_path) {
                if let Ok(modified) = meta.modified() {
                    if SystemTime::now()
                        .duration_since(modified)
                        .unwrap_or(Duration::MAX)
                        < Duration::from_secs(24 * 3600)
                    {
                        return Ok(0);
                    }
                }
            }
        }

        let mut builder = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(20))
            .timeout(Duration::from_secs(45));

        if tor_enabled {
            let proxy_url = format!("socks5h://{}:{}", socks_host, socks_port);
            let proxy = reqwest::Proxy::all(&proxy_url)
                .map_err(|e| format!("Invalid Tor proxy {}: {}", proxy_url, e))?;
            builder = builder.proxy(proxy);
        }

        let client = builder
            .build()
            .map_err(|e| format!("HTTP client init failed: {}", e))?;

        let mut updated = 0usize;
        for (filename, remote_url) in UPSTREAM_LISTS {
            if let Ok(resp) = client.get(*remote_url).send().await {
                if resp.status().is_success() {
                    if let Ok(text) = resp.text().await {
                        if text.len() > 256 {
                            let target = self.adblock_dir.join(filename);
                            let tmp = self.adblock_dir.join(format!("{}.tmp", filename));
                            if fs::write(&tmp, text.as_bytes()).is_ok()
                                && fs::rename(&tmp, &target).is_ok()
                            {
                                updated += 1;
                            }
                        }
                    }
                }
            }
        }

        if updated > 0 {
            let _ = fs::write(&stamp_path, b"ok");
            let (new_engine, new_count) = Self::compile_engine(&self.adblock_dir);
            *self.engine.write() = new_engine;
            *self.loaded_rule_count.write() = new_count;
        }

        Ok(updated)
    }
}

fn extract_icon_hrefs(html: &str) -> Vec<String> {
    let mut apple_icons = Vec::new();
    let mut regular_icons = Vec::new();
    let lower = html.to_ascii_lowercase();
    let mut cursor = 0usize;
    while let Some(rel_pos) = lower[cursor..].find("<link") {
        let tag_start = cursor + rel_pos;
        let Some(tag_end_rel) = lower[tag_start..].find('>') else {
            break;
        };
        let tag_end = tag_start + tag_end_rel + 1;
        let tag_raw = &html[tag_start..tag_end];
        let tag_low = &lower[tag_start..tag_end];
        cursor = tag_end;

        let is_apple = tag_low.contains("apple-touch-icon");
        let is_icon = is_apple || tag_low.contains("rel=\"icon\"") || tag_low.contains("rel='icon'") || tag_low.contains("shortcut icon");
        if !is_icon {
            continue;
        }
        if let Some(href) = extract_attr_value(tag_raw, tag_low, "href") {
            if !href.is_empty() && !href.starts_with("data:") {
                if is_apple {
                    apple_icons.push(href);
                } else {
                    regular_icons.push(href);
                }
            }
        }
    }
    apple_icons.extend(regular_icons);
    apple_icons
}

fn extract_attr_value(tag_raw: &str, tag_low: &str, attr: &str) -> Option<String> {
    let needle = format!("{}=", attr);
    let idx = tag_low.find(&needle)?;
    let rest = tag_raw[idx + needle.len()..].trim_start();
    if let Some(stripped) = rest.strip_prefix('"') {
        let end = stripped.find('"')?;
        Some(stripped[..end].trim().to_string())
    } else if let Some(stripped) = rest.strip_prefix('\'') {
        let end = stripped.find('\'')?;
        Some(stripped[..end].trim().to_string())
    } else {
        let end = rest
            .find(|c: char| c.is_whitespace() || c == '>')
            .unwrap_or(rest.len());
        Some(rest[..end].trim().to_string())
    }
}

fn registrable_domain(host: &str) -> String {
    let trimmed = host.trim().trim_end_matches('.').to_ascii_lowercase();
    let labels: Vec<&str> = trimmed.split('.').filter(|s| !s.is_empty()).collect();
    if labels.len() <= 2 {
        return trimmed;
    }
    let last_two = format!("{}.{}", labels[labels.len() - 2], labels[labels.len() - 1]);
    const MULTI_PART_TLDS: &[&str] = &[
        "co.uk", "org.uk", "ac.uk", "gov.uk", "co.nz", "co.jp", "co.in", "com.au", "com.br",
        "com.cn", "com.mx", "com.sg", "com.tw",
    ];
    if MULTI_PART_TLDS.contains(&last_two.as_str()) && labels.len() >= 3 {
        format!(
            "{}.{}.{}",
            labels[labels.len() - 3],
            labels[labels.len() - 2],
            labels[labels.len() - 1]
        )
    } else {
        last_two
    }
}

fn is_same_site_or_trusted_suite(host: &str, source_host: &str) -> bool {
    if host == source_host {
        return true;
    }
    let d1 = registrable_domain(host);
    let d2 = registrable_domain(source_host);
    if !d1.is_empty() && d1 == d2 {
        return true;
    }

    const TRUSTED_SUITES: &[&[&str]] = &[
        &["proton.me", "protonmail.com", "proton.ch", "protonstatus.com"],
        &["mega.nz", "mega.co.nz", "mega.io"],
        &["google.com", "gstatic.com", "googleusercontent.com", "googleapis.com"],
    ];

    for suite in TRUSTED_SUITES {
        if suite.contains(&d1.as_str()) && suite.contains(&d2.as_str()) {
            return true;
        }
    }
    false
}


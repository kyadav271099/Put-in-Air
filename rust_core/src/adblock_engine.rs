use adblock::lists::{FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::resources::ResourceStorage;
use adblock::Engine;
use parking_lot::RwLock;
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};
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
    active_upload_hosts: RwLock<HashSet<String>>,
    loaded_rule_count: RwLock<usize>,
}

impl AdblockEngine {
    pub fn load_from_dir<P: AsRef<Path>>(adblock_dir: P) -> Self {
        let dir = adblock_dir.as_ref().to_path_buf();
        let _ = fs::create_dir_all(&dir);
        let (engine, count) = Self::compile_engine(&dir);
        Self {
            engine: RwLock::new(engine),
            adblock_dir: dir,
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
                let lines: Vec<String> = contents
                    .lines()
                    .map(|l| l.trim().to_string())
                    .filter(|l| !l.is_empty() && !l.starts_with('!'))
                    .collect();
                total_lines += lines.len();
                filter_set.add_filters(&lines, ParseOptions::default());
            }
        }

        let mut engine = Engine::from_filter_set(filter_set, true);

        let resources_path = dir.join("resources.json");
        if let Ok(res_json) = fs::read_to_string(&resources_path) {
            if let Ok(storage) = ResourceStorage::from_json(&res_json) {
                engine.use_resources(storage);
            }
        }

        (engine, total_lines)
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

    fn check_safety_allowlist(&self, url_str: &str) -> Option<&'static str> {
        let parsed = Url::parse(url_str).ok()?;
        let host = parsed.host_str()?.to_ascii_lowercase();

        // 1. Always allow CAPTCHA / anti-bot challenge domains so uploads never deadlock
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

        None
    }

    pub fn check_network_url(
        &self,
        url: &str,
        source_url: &str,
        request_type: &str,
    ) -> AdblockCheckResult {
        if let Some(reason) = self.check_safety_allowlist(url) {
            return AdblockCheckResult {
                matched: false,
                important: false,
                exception: Some(reason.to_string()),
                redirect: None,
                allowlisted_reason: Some(reason.to_string()),
            };
        }

        let req = match Request::new(url, source_url, request_type) {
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
            matched: res.matched,
            important: res.important,
            exception: res.exception,
            redirect: res.redirect,
            allowlisted_reason: None,
        }
    }

    pub fn get_cosmetic_resources(&self, url: &str) -> CosmeticResult {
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

use crate::file_manager_db::{
    sanitize_sort_field, sanitize_view_layout, FileManagerDb, FmAccountRecord, FmPrefs,
    FmTransferRecord, FmWindowRecord,
};
use crate::gdrive_fast;
use crate::history_db::HistoryDb;
use crate::rclone_bridge::{
    self, EntryProperties, FileEntry, QuotaInfo, RemoteAccount, DEFAULT_LOCAL_ROOT,
    LOCAL_ACCOUNT_NAME, LOCAL_PROVIDER_ID,
};
use crate::rclone_providers;
use crate::upload_engine::{
    EventEmitFn, TelemetrySetActiveFlagsFn, TorConfig, UploadEngine,
};
use once_cell::sync::OnceCell;
use parking_lot::RwLock;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::cmp::Ordering;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering as AtomicOrdering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::runtime::Handle;
use tokio::sync::Notify;
use uuid::Uuid;

static FM_SINGLETON: OnceCell<Arc<FileManagerEngine>> = OnceCell::new();
static FM_STATE_VERSION: AtomicU64 = AtomicU64::new(1);

const DIR_CACHE_RAM_CAP: usize = 128;
const DIR_CACHE_FRESH_TTL_MS: i64 = 15_000;
const QUOTA_CACHE_TTL_MS: i64 = 5 * 60 * 1000;
const QUOTA_RATE_LIMIT_COOLDOWN_MS: i64 = 60_000;
const GDRIVE_FAST_LIST_TIMEOUT_SECS: u64 = 12;
const CLOUD_LIST_TIMEOUT_SECS: u64 = 20;
const QUOTA_TIMEOUT_SECS: u64 = 12;
const IN_FLIGHT_STALE_FORCE_BYPASS_SECS: u64 = 3;
const DUPLICATE_LOAD_SUPPRESS_MS: u128 = 1000;
const STALE_CACHE_HIT_DEBOUNCE_MS: u128 = 150;

fn is_google_drive_provider(provider_type: &str) -> bool {
    let (base, _) = rclone_providers::resolve_provider_shortcut(provider_type);
    base == "drive"
}

#[inline]
pub fn current_state_version() -> u64 {
    FM_STATE_VERSION.load(AtomicOrdering::Acquire)
}

#[inline]
pub fn bump_state_version() -> u64 {
    FM_STATE_VERSION
        .fetch_add(1, AtomicOrdering::AcqRel)
        .saturating_add(1)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum CacheApplyResult {
    Miss,
    Stale,
    Fresh,
}

type InFlightListOutcome = (Result<Vec<FileEntry>, String>, u32);
type InFlightListRx = tokio::sync::watch::Receiver<Option<InFlightListOutcome>>;

#[derive(Clone)]
struct InFlightListEntry {
    id: u64,
    started_at: Instant,
    rx: InFlightListRx,
}

struct InFlightListCleanup {
    map: Arc<RwLock<HashMap<(String, String), InFlightListEntry>>>,
    key: (String, String),
    id: u64,
}

impl Drop for InFlightListCleanup {
    fn drop(&mut self) {
        let mut guard = self.map.write();
        if guard.get(&self.key).map(|e| e.id == self.id).unwrap_or(false) {
            guard.remove(&self.key);
        }
    }
}

struct AboutInFlightGuard {
    set: Arc<RwLock<HashSet<String>>>,
    account: String,
}

impl Drop for AboutInFlightGuard {
    fn drop(&mut self) {
        self.set.write().remove(&self.account);
    }
}

struct ClassifiedFmError {
    code: String,
    message: String,
    can_configure_client_id: bool,
    is_rate_limit: bool,
}

fn is_rate_limit_error_text(raw: &str) -> bool {
    let lower = raw.to_ascii_lowercase();
    lower.contains("rate_limit_exceeded")
        || lower.contains("ratelimitexceeded")
        || lower.contains("rate limit")
        || lower.contains("too many requests")
        || lower.contains("error 429")
        || lower.contains("http 429")
        || lower.contains("quota exceeded")
        || lower.contains("quota_exceeded")
        || lower.contains("queries per minute")
        || (lower.contains("error 403") && lower.contains("project_number:"))
}

fn classify_fm_error(provider_type: &str, raw: &str) -> ClassifiedFmError {
    let (base_provider, _) = rclone_providers::resolve_provider_shortcut(provider_type);
    let display_provider = rclone_providers::display_name_for_provider(provider_type);
    let lower = raw.to_ascii_lowercase();

    if is_rate_limit_error_text(raw) {
        let is_drive = base_provider == "drive";
        let message = if is_drive {
            "Google Drive shared quota is busy — tap Retry or add your own Client ID.".to_string()
        } else {
            format!(
                "{} is temporarily rate-limiting requests. Pull down to retry shortly.",
                display_provider
            )
        };
        return ClassifiedFmError {
            code: "rate_limit".to_string(),
            message,
            can_configure_client_id: is_drive,
            is_rate_limit: true,
        };
    }

    if lower.contains("no host in request url")
        || lower.contains("http: no host")
        || lower.contains("missing host")
    {
        return ClassifiedFmError {
            code: "invalid_credentials".to_string(),
            message: format!(
                "{} is missing a valid server host. Tap Reconnect / Fix to update it.",
                display_provider
            ),
            can_configure_client_id: false,
            is_rate_limit: false,
        };
    }

    if lower.contains("invalid_grant")
        || lower.contains("token expired")
        || lower.contains("unauthenticated")
        || lower.contains("unauthorized")
        || lower.contains("username not found")
        || lower.contains("error 401")
        || lower.contains("http 401")
        || lower.contains("couldn't fetch token")
        || lower.contains("authentication failed")
        || lower.contains("bad credentials")
        || lower.contains("invalid api")
        || lower.contains("invalid token")
        || lower.contains("login failed")
        || lower.contains("incorrect password")
        || lower.contains("access denied")
    {
        if rclone_providers::provider_is_oauth_by_id(&base_provider) {
            return ClassifiedFmError {
                code: "auth_expired".to_string(),
                message: format!(
                    "{} sign-in expired or was revoked. Reconnect this account to continue.",
                    display_provider
                ),
                can_configure_client_id: false,
                is_rate_limit: false,
            };
        }
        return ClassifiedFmError {
            code: "invalid_credentials".to_string(),
            message: format!(
                "{} credentials or API token were rejected. Reconnect or update your credentials.",
                display_provider
            ),
            can_configure_client_id: false,
            is_rate_limit: false,
        };
    }

    if lower.contains("timed out")
        || lower.contains("timeout")
        || lower.contains("deadline exceeded")
    {
        return ClassifiedFmError {
            code: "timeout".to_string(),
            message: "Request timed out — tap Retry.".to_string(),
            can_configure_client_id: false,
            is_rate_limit: false,
        };
    }

    if lower.contains("no such host")
        || lower.contains("connection refused")
        || lower.contains("network is unreachable")
        || lower.contains("dial tcp")
        || lower.contains("unexpected eof")
        || lower.contains("network connection error")
        || lower.contains("failed to lookup address")
        || lower.contains("dns error")
    {
        return ClassifiedFmError {
            code: "offline".to_string(),
            message: format!(
                "Could not reach {}. Check your network connection and retry.",
                display_provider
            ),
            can_configure_client_id: false,
            is_rate_limit: false,
        };
    }

    if lower.contains("directory not found")
        || lower.contains("object not found")
        || lower.contains("error 404")
        || lower.contains("http 404")
    {
        return ClassifiedFmError {
            code: "not_found".to_string(),
            message: "This folder no longer exists or was moved.".to_string(),
            can_configure_client_id: false,
            is_rate_limit: false,
        };
    }

    let first_line = raw
        .lines()
        .map(str::trim)
        .find(|line| !line.is_empty())
        .unwrap_or("");
    let cleaned = first_line
        .trim_start_matches("error in ListJSON:")
        .trim()
        .trim_start_matches("couldn't list directory:")
        .trim();
    let without_dump = match cleaned.find('{').or_else(|| cleaned.find("Details:")) {
        Some(idx) if idx > 12 => cleaned[..idx].trim().trim_end_matches([',', ':', ';']),
        _ => cleaned,
    };
    let message = if without_dump.is_empty() {
        format!("Could not load {}. Pull down to retry.", display_provider)
    } else if without_dump.chars().count() > 145 {
        let truncated: String = without_dump.chars().take(142).collect();
        format!("{}...", truncated.trim_end())
    } else {
        without_dump.to_string()
    };

    ClassifiedFmError {
        code: "generic".to_string(),
        message,
        can_configure_client_id: false,
        is_rate_limit: false,
    }
}

#[derive(Debug, Clone)]
struct CachedDirectory {
    entries: Vec<FileEntry>,
    updated_at_ms: i64,
}

#[derive(Debug, Clone)]
struct CachedQuota {
    quota: QuotaInfo,
    updated_at_ms: i64,
}

struct LoadingGuard {
    state: Arc<RwLock<FmInternalState>>,
    window_id: String,
    expected_gen: u64,
    committed: bool,
}

impl Drop for LoadingGuard {
    fn drop(&mut self) {
        if self.committed {
            return;
        }
        let mut mutated = false;
        {
            let mut st = self.state.write();
            if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == self.window_id) {
                if win.load_gen == self.expected_gen {
                    win.is_loading = false;
                    win.is_revalidating = false;
                    win.load_seq = win.load_seq.saturating_add(1);
                    mutated = true;
                }
            }
        }
        if mutated {
            bump_state_version();
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileWindowState {
    pub window_id: String,
    pub provider_type: String,
    pub account_name: String,
    pub current_path: String,
    pub back_stack: Vec<String>,
    pub forward_stack: Vec<String>,
    #[serde(skip)]
    pub dir_id_stack: Vec<(String, String)>,
    #[serde(skip)]
    pub back_id_stacks: Vec<Vec<(String, String)>>,
    #[serde(skip)]
    pub forward_id_stacks: Vec<Vec<(String, String)>>,
    #[serde(skip)]
    pub raw_entries: Vec<FileEntry>,
    pub entries: Vec<FileEntry>,
    pub quota: QuotaInfo,
    pub search_query: String,
    pub is_loading: bool,
    pub is_revalidating: bool,
    pub load_seq: u64,
    #[serde(skip)]
    pub load_gen: u64,
    pub needs_account_setup: bool,
    pub error_message: String,
    pub error_code: String,
    pub error_can_configure_client_id: bool,
}

impl FileWindowState {
    #[inline]
    fn clear_error(&mut self) {
        self.error_message.clear();
        self.error_code.clear();
        self.error_can_configure_client_id = false;
    }

    #[inline]
    fn active_folder_id(&self) -> Option<&str> {
        self.dir_id_stack
            .last()
            .map(|(_, id)| id.as_str())
            .filter(|id| !id.is_empty())
    }

    fn effective_cache_path(&self) -> String {
        if is_google_drive_provider(&self.provider_type) {
            if let Some(fid) = self.active_folder_id() {
                return format!("id:{}", fid);
            }
        }
        self.current_path.clone()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TransferItemSpec {
    pub path: String,
    pub name: String,
    pub is_dir: bool,
    #[serde(default)]
    pub size: u64,
}

struct FmInternalState {
    prefs: FmPrefs,
    accounts: Vec<RemoteAccount>,
    windows: Vec<FileWindowState>,
    active_window_id: String,
    transfers: Vec<FmTransferRecord>,
    last_account_per_provider: HashMap<String, String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OAuthLoginSession {
    pub status: String, // "idle" | "starting" | "waiting_for_browser" | "exchanging_token" | "needs_step" | "completed" | "error" | "cancelled"
    pub window_id: String,
    pub account_name: String,
    pub provider_type: String,
    pub rclone_type: String,
    pub sub_provider: String,
    pub auth_url: String,
    pub auth_url_seq: u64,
    pub error: String,
    pub next_state: String,
    pub next_option: Option<Value>,
    #[serde(skip)]
    pub created_in_current_oauth: Option<String>,
}

impl Default for OAuthLoginSession {
    fn default() -> Self {
        Self {
            status: "idle".to_string(),
            window_id: String::new(),
            account_name: String::new(),
            provider_type: String::new(),
            rclone_type: String::new(),
            sub_provider: String::new(),
            auth_url: String::new(),
            auth_url_seq: 0,
            error: String::new(),
            next_state: String::new(),
            next_option: None,
            created_in_current_oauth: None,
        }
    }
}

impl OAuthLoginSession {
    pub fn to_status_value(&self) -> Value {
        json!({
            "ok": self.status != "error",
            "status": self.status,
            "accountName": self.account_name,
            "providerType": self.provider_type,
            "authUrl": self.auth_url,
            "authUrlSeq": self.auth_url_seq,
            "error": self.error,
            "nextState": self.next_state,
            "nextOption": self.next_option.clone().unwrap_or(Value::Null)
        })
    }
}

pub struct FileManagerEngine {
    db: Arc<FileManagerDb>,
    runtime: Handle,
    uploader: Arc<UploadEngine>,
    tor_cfg: Arc<RwLock<TorConfig>>,
    emit_event: EventEmitFn,
    telemetry_set_active_flags_cb: TelemetrySetActiveFlagsFn,
    config_path: RwLock<String>,
    cache_dir: RwLock<String>,
    state: Arc<RwLock<FmInternalState>>,
    watcher_running: Arc<AtomicBool>,
    rclone_initialized: AtomicBool,
    is_initialized: AtomicBool,
    active_count_atomic: AtomicU32,
    last_completed_name: RwLock<String>,
    last_persisted_conf: RwLock<String>,
    oauth_session: Arc<RwLock<OAuthLoginSession>>,
    oauth_generation: Arc<AtomicU64>,
    oauth_url_seq_counter: Arc<AtomicU64>,
    dir_cache: Arc<RwLock<HashMap<(String, String), CachedDirectory>>>,
    quota_cache: Arc<RwLock<HashMap<String, CachedQuota>>>,
    in_flight_lists: Arc<RwLock<HashMap<(String, String), InFlightListEntry>>>,
    in_flight_id_seq: AtomicU64,
    about_in_flight: Arc<RwLock<HashSet<String>>>,
    recent_window_loads: Arc<RwLock<HashMap<String, (String, String, Instant)>>>,
    recent_cache_hits: Arc<RwLock<HashMap<String, (String, String, Instant)>>>,
    rate_limit_until_ms: Arc<RwLock<HashMap<String, i64>>>,
    config_write_lock: Arc<tokio::sync::Mutex<()>>,
}

impl FileManagerEngine {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        db_path: &str,
        runtime: Handle,
        uploader: Arc<UploadEngine>,
        tor_cfg: Arc<RwLock<TorConfig>>,
        emit_event: EventEmitFn,
        telemetry_set_active_flags_cb: TelemetrySetActiveFlagsFn,
    ) -> Result<Arc<Self>, String> {
        let db = Arc::new(
            FileManagerDb::open(db_path)
                .map_err(|e| format!("FileManagerDb SQLite WAL init failed: {}", e))?,
        );

        let base_dir = Path::new(db_path)
            .parent()
            .map(|p| p.to_path_buf())
            .unwrap_or_else(|| Path::new(".").to_path_buf());
        let config_path = base_dir
            .join("rclone.conf")
            .to_string_lossy()
            .into_owned();
        let cache_dir = base_dir
            .join("rclone_cache")
            .to_string_lossy()
            .into_owned();

        let prefs = db.load_prefs();
        let saved_windows = db.load_windows();
        let saved_transfers = db.list_transfers(100);

        let mut last_account_per_provider = HashMap::new();
        last_account_per_provider.insert(
            LOCAL_PROVIDER_ID.to_string(),
            LOCAL_ACCOUNT_NAME.to_string(),
        );
        if !prefs.last_provider_type.is_empty() && !prefs.last_account_name.is_empty() {
            last_account_per_provider.insert(
                prefs.last_provider_type.clone(),
                prefs.last_account_name.clone(),
            );
        }

        let mut windows: Vec<FileWindowState> = saved_windows
            .into_iter()
            .map(|w| {
                let ptype = if w.provider_type.trim().is_empty() {
                    LOCAL_PROVIDER_ID.to_string()
                } else {
                    w.provider_type
                };
                let acct = if ptype == LOCAL_PROVIDER_ID {
                    LOCAL_ACCOUNT_NAME.to_string()
                } else {
                    w.account_name
                };
                let path = if ptype == LOCAL_PROVIDER_ID && w.current_path.trim().is_empty() {
                    DEFAULT_LOCAL_ROOT.to_string()
                } else {
                    w.current_path
                };
                FileWindowState {
                    window_id: w.window_id,
                    provider_type: ptype,
                    account_name: acct,
                    current_path: path,
                    back_stack: Vec::new(),
                    forward_stack: Vec::new(),
                    dir_id_stack: Vec::new(),
                    back_id_stacks: Vec::new(),
                    forward_id_stacks: Vec::new(),
                    raw_entries: Vec::new(),
                    entries: Vec::new(),
                    quota: QuotaInfo::default(),
                    search_query: String::new(),
                    is_loading: false,
                    is_revalidating: false,
                    load_seq: 0,
                    load_gen: 0,
                    needs_account_setup: false,
                    error_message: String::new(),
                    error_code: String::new(),
                    error_can_configure_client_id: false,
                }
            })
            .collect();

        if windows.is_empty() {
            let default_window = Self::make_default_window(&prefs);
            windows.push(default_window);
        }

        let active_window_id = windows
            .first()
            .map(|w| w.window_id.clone())
            .unwrap_or_else(|| format!("fmw_{}", Uuid::new_v4()));

        let saved_vault_accounts = db.list_accounts();
        let initial_sections = account_records_to_sections(&saved_vault_accounts);
        gdrive_fast::sync_creds_from_sections(&initial_sections);
        let initial_accounts = sections_to_remote_accounts(&initial_sections);

        let engine = Arc::new(Self {
            db,
            runtime,
            uploader,
            tor_cfg,
            emit_event,
            telemetry_set_active_flags_cb,
            config_path: RwLock::new(config_path),
            cache_dir: RwLock::new(cache_dir),
            state: Arc::new(RwLock::new(FmInternalState {
                prefs,
                accounts: initial_accounts,
                windows,
                active_window_id,
                transfers: saved_transfers,
                last_account_per_provider,
            })),
            watcher_running: Arc::new(AtomicBool::new(false)),
            rclone_initialized: AtomicBool::new(false),
            is_initialized: AtomicBool::new(false),
            active_count_atomic: AtomicU32::new(0),
            last_completed_name: RwLock::new(String::new()),
            last_persisted_conf: RwLock::new(String::new()),
            oauth_session: Arc::new(RwLock::new(OAuthLoginSession::default())),
            oauth_generation: Arc::new(AtomicU64::new(0)),
            oauth_url_seq_counter: Arc::new(AtomicU64::new(0)),
            dir_cache: Arc::new(RwLock::new(HashMap::new())),
            quota_cache: Arc::new(RwLock::new(HashMap::new())),
            in_flight_lists: Arc::new(RwLock::new(HashMap::new())),
            in_flight_id_seq: AtomicU64::new(1),
            about_in_flight: Arc::new(RwLock::new(HashSet::new())),
            recent_window_loads: Arc::new(RwLock::new(HashMap::new())),
            recent_cache_hits: Arc::new(RwLock::new(HashMap::new())),
            rate_limit_until_ms: Arc::new(RwLock::new(HashMap::new())),
            config_write_lock: Arc::new(tokio::sync::Mutex::new(())),
        });

        let _ = FM_SINGLETON.set(Arc::clone(&engine));
        // Hydrate active startup window immediately from SQLite WAL directory cache if available
        {
            let mut st = engine.state.write();
            let prefs_clone = st.prefs.clone();
            let active_id = st.active_window_id.clone();
            if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == active_id) {
                if !win.needs_account_setup && !win.account_name.trim().is_empty() {
                    engine.apply_cached_dir_to_window_locked(win, &prefs_clone);
                }
            }
        }
        bump_state_version();
        engine.persist_windows_locked_safe();

        // librclone.so initialization is performed strictly once via `init_with_dirs`
        // (`PutInAirApp.warmUpNativeAsync` -> `NativeBridge.fmInit`) on Dispatchers.IO so
        // cold start never double-initializes rclone or stalls the main thread.
        Ok(engine)
    }

    pub fn global() -> Option<Arc<Self>> {
        FM_SINGLETON.get().cloned()
    }

    fn make_default_window(prefs: &FmPrefs) -> FileWindowState {
        let is_local = prefs.last_provider_type.trim().is_empty()
            || prefs.last_provider_type == LOCAL_PROVIDER_ID;
        FileWindowState {
            window_id: format!("fmw_{}", Uuid::new_v4()),
            provider_type: if is_local {
                LOCAL_PROVIDER_ID.to_string()
            } else {
                prefs.last_provider_type.clone()
            },
            account_name: if is_local {
                LOCAL_ACCOUNT_NAME.to_string()
            } else {
                prefs.last_account_name.clone()
            },
            current_path: if is_local {
                DEFAULT_LOCAL_ROOT.to_string()
            } else {
                String::new()
            },
            back_stack: Vec::new(),
            forward_stack: Vec::new(),
            dir_id_stack: Vec::new(),
            back_id_stacks: Vec::new(),
            forward_id_stacks: Vec::new(),
            raw_entries: Vec::new(),
            entries: Vec::new(),
            quota: QuotaInfo::default(),
            search_query: String::new(),
            is_loading: false,
            is_revalidating: false,
            load_seq: 0,
            load_gen: 0,
            needs_account_setup: false,
            error_message: String::new(),
            error_code: String::new(),
            error_can_configure_client_id: false,
        }
    }

    /// Initializes `librclone.so` strictly once per process using the resolved app config/cache dirs
    /// and proxy URL. Runs `dlopen`/`RcloneInitialize` + initial catalog sync on Tokio's blocking
    /// pool so the caller thread never stalls and duplicate `fmInit` calls are zero-cost no-ops.
    pub fn init_with_dirs(
        self: &Arc<Self>,
        config_dir: &str,
        cache_dir: &str,
        proxy_url: &str,
    ) -> bool {
        let cfg_trimmed = config_dir.trim();
        let cache_trimmed = cache_dir.trim();
        let proxy_trimmed = proxy_url.trim();

        let resolved_conf = if cfg_trimmed.is_empty() {
            self.config_path.read().clone()
        } else if cfg_trimmed.ends_with(".conf") {
            cfg_trimmed.to_string()
        } else {
            Path::new(cfg_trimmed)
                .join("rclone.conf")
                .to_string_lossy()
                .into_owned()
        };

        let resolved_cache = if cache_trimmed.is_empty() {
            self.cache_dir.read().clone()
        } else {
            cache_trimmed.to_string()
        };

        let effective_proxy = if !proxy_trimmed.is_empty() {
            Some(proxy_trimmed.to_string())
        } else {
            self.current_tor_proxy_url()
        };

        if self
            .rclone_initialized
            .compare_exchange(false, true, AtomicOrdering::AcqRel, AtomicOrdering::Acquire)
            .is_err()
        {
            // Already initialized once; only update proxy asynchronously if explicitly provided
            if !proxy_trimmed.is_empty() {
                self.apply_proxy_url(proxy_trimmed);
            }
            return true;
        }

        *self.config_path.write() = resolved_conf.clone();
        *self.cache_dir.write() = resolved_cache.clone();

        let eng = Arc::clone(self);
        self.runtime.spawn(async move {
            let cfg_c = resolved_conf;
            let cache_c = resolved_cache;
            let proxy_c = effective_proxy;

            // Step 1: Reconcile and restore `<filesDir>/rclone/rclone.conf` from SQLite WAL
            // vault (`fm_accounts` + `fm_rclone_conf_backup`) BEFORE `librclone.so` initializes.
            let db_for_restore = Arc::clone(&eng.db);
            let cfg_for_restore = cfg_c.clone();
            let restored_ini = tokio::task::spawn_blocking(move || {
                restore_rclone_conf_before_init(&db_for_restore, &cfg_for_restore)
            })
            .await
            .unwrap_or_default();
            if !restored_ini.is_empty() {
                *eng.last_persisted_conf.write() = restored_ini;
            }

            // Step 2: Load `librclone.so`, set HOME/XDG_CONFIG_HOME/RCLONE_CONFIG, and bind
            // `config/setpath` to the exact persistent `rclone.conf` file.
            let cfg_for_init = cfg_c.clone();
            let _ = tokio::task::spawn_blocking(move || {
                rclone_bridge::init_rclone(&cfg_for_init, &cache_c, proxy_c.as_deref())
            })
            .await;

            // Step 3: Load live schemas & merge rclone `config/dump` with SQLite WAL accounts.
            eng.refresh_catalog_async().await;

            let cloud_names: Vec<String> = {
                let st = eng.state.read();
                st.accounts
                    .iter()
                    .filter(|a| a.provider_type != LOCAL_PROVIDER_ID)
                    .map(|a| format!("{}:{}", a.provider_type, a.name))
                    .collect()
            };
            log::info!(
                "PutAirRclone: restored_accounts={} names=[{}]",
                cloud_names.len(),
                cloud_names.join(", ")
            );

            eng.is_initialized.store(true, AtomicOrdering::Release);
            eng.emit_fm_state_event("fm_initialized");

            let active_id = eng.state.read().active_window_id.clone();
            eng.refresh_window_async(&active_id).await;
        });

        true
    }

    /// Forwards live Tor/Orbot SOCKS5 proxy changes to rclone synchronously/asynchronously.
    pub fn apply_proxy_url(self: &Arc<Self>, proxy_url: &str) -> bool {
        let trimmed = proxy_url.trim().to_string();
        let eng = Arc::clone(self);
        self.runtime.spawn(async move {
            let opt = if trimmed.is_empty() {
                None
            } else {
                Some(trimmed.as_str())
            };
            let _ = rclone_bridge::set_proxy_url(opt).await;
            eng.emit_fm_state_event("proxy_updated");
        });
        true
    }

    fn current_tor_proxy_url(&self) -> Option<String> {
        let cfg = self.tor_cfg.read();
        if cfg.enabled && !cfg.socks_host.trim().is_empty() && cfg.socks_port > 0 {
            Some(format!("socks5h://{}:{}", cfg.socks_host.trim(), cfg.socks_port))
        } else {
            None
        }
    }

    pub fn sync_proxy_from_tor(self: &Arc<Self>) {
        if !self.rclone_initialized.load(AtomicOrdering::Acquire) {
            return;
        }
        let eng = Arc::clone(self);
        self.runtime.spawn(async move {
            let proxy = eng.current_tor_proxy_url();
            let _ = rclone_bridge::set_proxy_url(proxy.as_deref()).await;
        });
    }

    /// Persists the live rclone configuration to `<filesDir>/rclone/rclone.conf` via atomic
    /// temp-file + `fsync` + `rename` + parent dir `fsync` AND mirrors every account into the
    /// durable SQLite WAL `fm_accounts` vault + `fm_rclone_conf_backup`.
    /// Serialized under `config_write_lock` so concurrent token refreshes and account edits
    /// can never race on `rclone.conf.tmp`.
    async fn persist_rclone_config_and_vault_async(&self, force_write: bool) {
        let _write_guard = self.config_write_lock.lock().await;
        let live_sections = match rclone_bridge::dump_config_sections().await {
            Ok(s) => s,
            Err(_) => return,
        };
        let vault_records = self.db.list_accounts();
        let mut merged = account_records_to_sections(&vault_records);
        for (name, kv) in live_sections {
            merged.insert(name, kv);
        }
        if merged.is_empty() {
            return;
        }
        gdrive_fast::sync_creds_from_sections(&merged);
        let serialized = rclone_bridge::serialize_rclone_ini(&merged);
        if !force_write && *self.last_persisted_conf.read() == serialized {
            return;
        }

        let cfg_path = {
            let p = rclone_bridge::get_config_path();
            if p.is_empty() {
                self.config_path.read().clone()
            } else {
                p
            }
        };
        if !cfg_path.is_empty() {
            let path_c = cfg_path.clone();
            let ini_c = serialized.clone();
            let write_res = tokio::task::spawn_blocking(move || {
                rclone_bridge::atomic_write_rclone_conf(&path_c, &ini_c)
            })
            .await;
            if let Ok(Err(e)) = write_res {
                log::warn!("PutAirRclone: atomic rclone.conf write failed: {}", e);
            }
        }

        let records = sections_to_account_records(&merged);
        let _ = self.db.upsert_accounts(&records);
        let _ = self.db.save_rclone_conf_backup(&serialized);
        *self.last_persisted_conf.write() = serialized;
        log::info!(
            "PutAirRclone: persisted_accounts={} path={}",
            records.len(),
            cfg_path
        );
    }

    pub async fn refresh_catalog_async(self: &Arc<Self>) {
        let (_schema_count, dump_res) = tokio::join!(
            rclone_bridge::refresh_live_provider_schemas(),
            rclone_bridge::dump_config_sections()
        );

        let vault_records = self.db.list_accounts();
        let mut merged_sections = account_records_to_sections(&vault_records);
        let mut needs_rclone_resync = false;

        if let Ok(live_sections) = dump_res {
            let vault_had_extra = merged_sections
                .keys()
                .any(|k| !live_sections.contains_key(k));
            for (name, kv) in &live_sections {
                merged_sections.insert(name.clone(), kv.clone());
            }
            if !live_sections.is_empty() {
                let live_records = sections_to_account_records(&live_sections);
                let _ = self.db.upsert_accounts(&live_records);
            }
            if vault_had_extra && rclone_bridge::is_rclone_available() {
                needs_rclone_resync = true;
            }
        }
        gdrive_fast::sync_creds_from_sections(&merged_sections);

        // If the SQLite vault contained accounts not yet visible in librclone's live config,
        // atomically rewrite `rclone.conf` and re-bind `config/setpath` so rclone loads them.
        if needs_rclone_resync && !merged_sections.is_empty() {
            let serialized = rclone_bridge::serialize_rclone_ini(&merged_sections);
            let cfg_path = {
                let p = rclone_bridge::get_config_path();
                if p.is_empty() {
                    self.config_path.read().clone()
                } else {
                    p
                }
            };
            if !cfg_path.is_empty() {
                let path_c = cfg_path.clone();
                let ini_c = serialized.clone();
                let _ = tokio::task::spawn_blocking(move || {
                    rclone_bridge::atomic_write_rclone_conf(&path_c, &ini_c)
                })
                .await;
                let _ = rclone_bridge::set_config_path(&cfg_path).await;
                let _ = rclone_bridge::dump_config_sections().await;
            }
            let _ = self.db.save_rclone_conf_backup(&serialized);
            *self.last_persisted_conf.write() = serialized;
        } else if !merged_sections.is_empty() {
            let serialized = rclone_bridge::serialize_rclone_ini(&merged_sections);
            if *self.last_persisted_conf.read() != serialized {
                let _ = self.db.save_rclone_conf_backup(&serialized);
                *self.last_persisted_conf.write() = serialized;
            }
        }

        let final_accounts = sections_to_remote_accounts(&merged_sections);

        {
            let mut st = self.state.write();
            st.accounts = final_accounts;
            let available_accts = st.accounts.clone();
            for win in &mut st.windows {
                if win.provider_type == LOCAL_PROVIDER_ID {
                    win.account_name = LOCAL_ACCOUNT_NAME.to_string();
                    win.needs_account_setup = false;
                    continue;
                }
                let acct_exists = available_accts.iter().any(|a| {
                    Self::account_matches_provider(a, &win.provider_type)
                        && a.name == win.account_name
                });
                if acct_exists {
                    win.needs_account_setup = false;
                } else if let Some(first) = available_accts
                    .iter()
                    .find(|a| Self::account_matches_provider(a, &win.provider_type))
                {
                    win.account_name = first.name.clone();
                    win.current_path.clear();
                    win.needs_account_setup = false;
                } else {
                    win.account_name.clear();
                    win.needs_account_setup = true;
                }
            }
        }

        self.emit_fm_state_event("catalog_updated");
    }

    // -------------------------------------------------------------------------
    // Multi-Window Management
    // -------------------------------------------------------------------------

    pub fn create_window(
        self: &Arc<Self>,
        provider_type: Option<&str>,
        account_name: Option<&str>,
        initial_path: Option<&str>,
    ) -> String {
        let new_id = format!("fmw_{}", Uuid::new_v4());
        let should_refresh = {
            let mut st = self.state.write();
            let active_clone = st
                .windows
                .iter()
                .find(|w| w.window_id == st.active_window_id)
                .cloned();

            let resolved_provider = provider_type
                .map(|s| s.trim())
                .filter(|s| !s.is_empty())
                .map(|s| s.to_string())
                .or_else(|| active_clone.as_ref().map(|w| w.provider_type.clone()))
                .unwrap_or_else(|| LOCAL_PROVIDER_ID.to_string());

            let (resolved_account, needs_setup) = if resolved_provider == LOCAL_PROVIDER_ID {
                (LOCAL_ACCOUNT_NAME.to_string(), false)
            } else if let Some(acct) = account_name.map(|s| s.trim()).filter(|s| !s.is_empty()) {
                (acct.to_string(), false)
            } else if let Some(ref act) = active_clone {
                if act.provider_type == resolved_provider && !act.account_name.is_empty() {
                    (act.account_name.clone(), false)
                } else {
                    Self::pick_account_for_provider_locked(&st, &resolved_provider)
                }
            } else {
                Self::pick_account_for_provider_locked(&st, &resolved_provider)
            };

            let resolved_path = initial_path
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| {
                    if resolved_provider == LOCAL_PROVIDER_ID {
                        active_clone
                            .as_ref()
                            .filter(|w| w.provider_type == LOCAL_PROVIDER_ID)
                            .map(|w| w.current_path.clone())
                            .filter(|p| !p.is_empty())
                            .unwrap_or_else(|| DEFAULT_LOCAL_ROOT.to_string())
                    } else {
                        String::new()
                    }
                });

            let prefs_snap = st.prefs.clone();
            let mut new_win = FileWindowState {
                window_id: new_id.clone(),
                provider_type: resolved_provider,
                account_name: resolved_account,
                current_path: resolved_path,
                back_stack: Vec::new(),
                forward_stack: Vec::new(),
                dir_id_stack: Vec::new(),
                back_id_stacks: Vec::new(),
                forward_id_stacks: Vec::new(),
                raw_entries: Vec::new(),
                entries: Vec::new(),
                quota: QuotaInfo::default(),
                search_query: String::new(),
                is_loading: !needs_setup,
                is_revalidating: false,
                load_seq: 0,
                load_gen: 0,
                needs_account_setup: needs_setup,
                error_message: String::new(),
                error_code: String::new(),
                error_can_configure_client_id: false,
            };
            let cache_res = if !needs_setup {
                self.apply_cached_dir_to_window_locked(&mut new_win, &prefs_snap)
            } else {
                CacheApplyResult::Fresh
            };
            st.windows.push(new_win);
            st.active_window_id = new_id.clone();
            cache_res != CacheApplyResult::Fresh
        };

        self.persist_windows_locked_safe();
        self.emit_fm_state_event("window_created");

        if should_refresh {
            let eng = Arc::clone(self);
            let wid = new_id.clone();
            self.runtime.spawn(async move {
                eng.refresh_window_async(&wid).await;
            });
        }

        new_id
    }

    pub fn switch_window(self: &Arc<Self>, window_id: &str) -> bool {
        let wid = window_id.trim().to_string();
        let should_refresh = {
            let mut st = self.state.write();
            let prefs_snap = st.prefs.clone();
            let Some((needs_refresh, provider_type, account_name)) = st
                .windows
                .iter_mut()
                .find(|w| w.window_id == wid)
                .map(|w| {
                    let cache_res = if w.entries.is_empty() && !w.needs_account_setup {
                        self.apply_cached_dir_to_window_locked(w, &prefs_snap)
                    } else if !w.needs_account_setup && !w.is_revalidating {
                        CacheApplyResult::Fresh
                    } else {
                        CacheApplyResult::Stale
                    };
                    (
                        !w.needs_account_setup && cache_res != CacheApplyResult::Fresh,
                        w.provider_type.clone(),
                        w.account_name.clone(),
                    )
                })
            else {
                return false;
            };
            st.active_window_id = wid.clone();
            st.prefs.last_provider_type = provider_type;
            st.prefs.last_account_name = account_name;
            let _ = self.db.save_prefs(&st.prefs);
            needs_refresh
        };

        self.emit_fm_state_event("window_switched");

        if should_refresh {
            let eng = Arc::clone(self);
            self.runtime.spawn(async move {
                eng.refresh_window_async(&wid).await;
            });
        }
        true
    }

    pub fn close_window(self: &Arc<Self>, window_id: &str) -> bool {
        let wid = window_id.trim();
        {
            let mut st = self.state.write();
            if st.windows.len() <= 1 {
                // Always keep at least 1 window open
                return false;
            }
            let Some(idx) = st.windows.iter().position(|w| w.window_id == wid) else {
                return false;
            };
            st.windows.remove(idx);
            if st.active_window_id == wid {
                let next_idx = idx.min(st.windows.len().saturating_sub(1));
                if let Some(next_id) = st.windows.get(next_idx).map(|w| w.window_id.clone()) {
                    st.active_window_id = next_id;
                }
            }
        }

        self.persist_windows_locked_safe();
        self.emit_fm_state_event("window_closed");
        true
    }

    // -------------------------------------------------------------------------
    // Two-Sided Top-Bar Switching Logic (Right: Provider, Left: Account)
    // -------------------------------------------------------------------------

    fn account_matches_provider(acct: &RemoteAccount, provider_id: &str) -> bool {
        let (rclone_type, sub_provider) = rclone_providers::resolve_provider_shortcut(provider_id);
        if !acct.provider_type.eq_ignore_ascii_case(&rclone_type) {
            return false;
        }
        if sub_provider.is_empty() {
            true
        } else if acct.sub_provider.is_empty() {
            // Legacy remotes without explicit provider/vendor key still match generic S3/WebDAV
            false
        } else {
            acct.sub_provider.eq_ignore_ascii_case(&sub_provider)
        }
    }

    fn compute_provider_account_counts_locked(st: &FmInternalState) -> HashMap<String, usize> {
        let mut counts: HashMap<String, usize> = HashMap::new();
        for acct in &st.accounts {
            let base = rclone_providers::normalize_rclone_type(&acct.provider_type);
            *counts.entry(base.clone()).or_insert(0) += 1;
            if !acct.sub_provider.is_empty() {
                let sub_key = format!("{}:{}", base, acct.sub_provider);
                *counts.entry(sub_key).or_insert(0) += 1;
            }
        }
        counts
    }

    fn pick_account_for_provider_locked(
        st: &FmInternalState,
        provider_type: &str,
    ) -> (String, bool) {
        let (base_type, _sub) = rclone_providers::resolve_provider_shortcut(provider_type);
        if base_type == LOCAL_PROVIDER_ID {
            return (LOCAL_ACCOUNT_NAME.to_string(), false);
        }
        let matching: Vec<&RemoteAccount> = st
            .accounts
            .iter()
            .filter(|a| Self::account_matches_provider(a, provider_type))
            .collect();
        if matching.is_empty() {
            return (String::new(), true);
        }
        if let Some(last) = st
            .last_account_per_provider
            .get(provider_type)
            .or_else(|| st.last_account_per_provider.get(&base_type))
        {
            if matching.iter().any(|a| a.name == *last) {
                return (last.clone(), false);
            }
        }
        match matching.first() {
            Some(first) => (first.name.clone(), false),
            None => (String::new(), true),
        }
    }

    /// Right-Side Provider Switcher: switches `window_id` to ANY provider from the full rclone
    /// catalog (including S3/WebDAV sub-provider shortcuts such as `"s3:Cloudflare"` or
    /// `"webdav:nextcloud"`), auto-selecting the last-used or first matching account, or
    /// setting `needsAccountSetup: true` when 0 accounts exist for that provider.
    pub fn select_provider(
        self: &Arc<Self>,
        window_id: &str,
        provider_type: &str,
    ) -> Value {
        let raw_ptype = provider_type.trim();
        let (rclone_type, sub_provider) = rclone_providers::resolve_provider_shortcut(raw_ptype);
        let ptype = if sub_provider.is_empty() {
            rclone_type.clone()
        } else {
            format!("{}:{}", rclone_type, sub_provider)
        };
        let target_wid = self.resolve_window_id(window_id);

        let (selected_account, needs_setup, accounts_for_provider, should_refresh) = {
            let mut st = self.state.write();
            let (acct, needs) = Self::pick_account_for_provider_locked(&st, &ptype);
            let accts: Vec<RemoteAccount> = st
                .accounts
                .iter()
                .filter(|a| Self::account_matches_provider(a, &ptype))
                .cloned()
                .collect();

            let prefs_snap = st.prefs.clone();
            let mut cache_res = CacheApplyResult::Miss;
            if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == target_wid) {
                win.provider_type = ptype.clone();
                win.account_name = acct.clone();
                win.current_path = if rclone_type == LOCAL_PROVIDER_ID {
                    DEFAULT_LOCAL_ROOT.to_string()
                } else {
                    String::new()
                };
                win.back_stack.clear();
                win.forward_stack.clear();
                win.dir_id_stack.clear();
                win.back_id_stacks.clear();
                win.forward_id_stacks.clear();
                win.search_query.clear();
                win.raw_entries.clear();
                win.entries.clear();
                win.quota = QuotaInfo::default();
                win.needs_account_setup = needs;
                win.is_loading = !needs;
                win.is_revalidating = false;
                win.clear_error();
                if !needs {
                    cache_res = self.apply_cached_dir_to_window_locked(win, &prefs_snap);
                }
            }

            st.prefs.last_provider_type = ptype.clone();
            if !acct.is_empty() {
                st.prefs.last_account_name = acct.clone();
                st.last_account_per_provider.insert(ptype.clone(), acct.clone());
                st.last_account_per_provider.insert(rclone_type.clone(), acct.clone());
            }
            let _ = self.db.save_prefs(&st.prefs);
            (acct, needs, accts, !needs && cache_res != CacheApplyResult::Fresh)
        };

        self.persist_windows_locked_safe();
        self.emit_fm_state_event("provider_selected");

        if should_refresh {
            let eng = Arc::clone(self);
            let wid = target_wid.clone();
            self.runtime.spawn(async move {
                eng.refresh_window_async(&wid).await;
            });
        }

        json!({
            "windowId": target_wid,
            "providerType": ptype,
            "rcloneType": rclone_type,
            "subProvider": sub_provider,
            "displayName": rclone_providers::display_name_for_provider(&ptype),
            "selectedAccount": selected_account,
            "needsAccountSetup": needs_setup,
            "accountsForProvider": accounts_for_provider
        })
    }

    /// Left-Side Account Switcher: switches `window_id` to a specific configured account
    /// (supporting unlimited accounts per provider) and loads its root immediately.
    pub fn select_account(
        self: &Arc<Self>,
        window_id: &str,
        account_name: &str,
    ) -> Result<Value, String> {
        let acct_name = account_name.trim().to_string();
        if acct_name.is_empty() {
            return Err("Account name cannot be empty".to_string());
        }
        let target_wid = self.resolve_window_id(window_id);

        let (resolved_provider, should_refresh, deduped_noop) = {
            let mut st = self.state.write();
            let Some(found) = st.accounts.iter().find(|a| a.name == acct_name).cloned() else {
                return Err(format!("Account '{}' is not configured", acct_name));
            };

            // Suppress duplicate non-forced `select_account` calls within 1000ms for the
            // exact same `(window, account, root)` — eliminates post-OAuth double fetches.
            if let Some(win) = st.windows.iter().find(|w| w.window_id == target_wid) {
                let same_target = win.account_name == found.name
                    && win.provider_type == found.provider_type
                    && win.current_path == found.root_path
                    && win.dir_id_stack.is_empty();
                if same_target {
                    let recent_match = self
                        .recent_window_loads
                        .read()
                        .get(&target_wid)
                        .map(|(a, p, ts)| {
                            a == &found.name
                                && p == &found.root_path
                                && ts.elapsed().as_millis() < DUPLICATE_LOAD_SUPPRESS_MS
                        })
                        .unwrap_or(false);
                    if recent_match || win.is_loading {
                        return Ok(json!({
                            "windowId": target_wid,
                            "providerType": found.provider_type,
                            "accountName": acct_name
                        }));
                    }
                }
            }

            let prefs_snap = st.prefs.clone();
            let mut cache_res = CacheApplyResult::Miss;
            if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == target_wid) {
                win.provider_type = found.provider_type.clone();
                win.account_name = found.name.clone();
                win.current_path = found.root_path.clone();
                win.back_stack.clear();
                win.forward_stack.clear();
                win.dir_id_stack.clear();
                win.back_id_stacks.clear();
                win.forward_id_stacks.clear();
                win.search_query.clear();
                win.raw_entries.clear();
                win.entries.clear();
                win.quota = QuotaInfo::default();
                win.needs_account_setup = false;
                win.is_loading = true;
                win.is_revalidating = false;
                win.clear_error();
                cache_res = self.apply_cached_dir_to_window_locked(win, &prefs_snap);
            }

            st.last_account_per_provider
                .insert(found.provider_type.clone(), found.name.clone());
            st.prefs.last_provider_type = found.provider_type.clone();
            st.prefs.last_account_name = found.name.clone();
            let _ = self.db.save_prefs(&st.prefs);
            let need_refresh = cache_res != CacheApplyResult::Fresh;
            if need_refresh {
                self.recent_window_loads.write().insert(
                    target_wid.clone(),
                    (found.name.clone(), found.root_path.clone(), Instant::now()),
                );
            }
            (found.provider_type, need_refresh, false)
        };

        if !deduped_noop {
            self.persist_windows_locked_safe();
            self.emit_fm_state_event("account_selected");

            if should_refresh {
                let eng = Arc::clone(self);
                let wid = target_wid.clone();
                self.runtime.spawn(async move {
                    eng.refresh_window_async(&wid).await;
                });
            }
        }

        Ok(json!({
            "windowId": target_wid,
            "providerType": resolved_provider,
            "accountName": acct_name
        }))
    }

    pub fn get_accounts_for_provider(&self, provider_type: &str) -> Vec<RemoteAccount> {
        let ptype = provider_type.trim();
        self.state
            .read()
            .accounts
            .iter()
            .filter(|a| Self::account_matches_provider(a, ptype))
            .cloned()
            .collect()
    }

    /// Native query & filter over 100% of rclone providers + S3/WebDAV sub-providers
    /// for the Top-Bar Right-Side List View.
    pub fn query_providers_catalog_json(&self, search_query: &str, category: &str) -> String {
        let counts = {
            let st = self.state.read();
            Self::compute_provider_account_counts_locked(&st)
        };
        rclone_providers::query_providers_json(
            search_query,
            category,
            &counts,
            rclone_bridge::is_rclone_available(),
        )
    }

    /// Returns the exact setup option schema filtered by `sub_provider` (e.g. Cloudflare R2),
    /// enriched with any saved custom OAuth `savedClientId` / `savedClientSecret` from SQLite WAL.
    pub fn get_provider_schema_json(&self, provider_id: &str, sub_provider: &str) -> String {
        let raw = rclone_providers::get_provider_schema_json(
            provider_id,
            sub_provider,
            rclone_bridge::is_rclone_available(),
        );
        let (rclone_type, _) = rclone_providers::resolve_provider_shortcut(provider_id.trim());
        let saved = if rclone_type.is_empty() {
            None
        } else {
            self.db.load_provider_oauth_client(&rclone_type)
        };
        let Ok(mut val) = serde_json::from_str::<Value>(&raw) else {
            return raw;
        };
        if let Some(obj) = val.as_object_mut() {
            if let Some(client) = saved {
                obj.insert("savedClientId".to_string(), json!(client.client_id));
                obj.insert("savedClientSecret".to_string(), json!(client.client_secret));
            } else {
                obj.insert("savedClientId".to_string(), json!(""));
                obj.insert("savedClientSecret".to_string(), json!(""));
            }
        }
        val.to_string()
    }

    // -------------------------------------------------------------------------
    // Account CRUD, Interactive Config State-Machine & rclone.conf Import/Export
    // -------------------------------------------------------------------------

    pub async fn create_account(
        self: &Arc<Self>,
        name: &str,
        provider_type: &str,
        params_json: &str,
        window_id: Option<&str>,
    ) -> Result<Value, String> {
        let trimmed_name = name.trim();
        let (rclone_type, _) = rclone_providers::resolve_provider_shortcut(provider_type.trim());
        let validated_params = rclone_providers::validate_and_normalize_remote_params(
            provider_type.trim(),
            params_json,
            false,
        )?;
        let merged_params =
            self.merge_and_persist_oauth_client_params(&rclone_type, &validated_params);
        rclone_bridge::create_remote(trimmed_name, provider_type, &merged_params).await?;

        // Verify non-OAuth remote connectivity (10s timeout) BEFORE persisting to rclone.conf/vault
        let probed_entries = match rclone_bridge::probe_remote_connection(
            trimmed_name,
            Some(&rclone_type),
        )
        .await
        {
            Ok(entries) => entries,
            Err(probe_err) => {
                let _ = rclone_bridge::delete_remote(trimmed_name).await;
                log::warn!(
                    "PutAirRclone: verify_failed_pruned account={} provider={} err={}",
                    trimmed_name,
                    rclone_type,
                    probe_err
                );
                let classified = classify_fm_error(&rclone_type, &probe_err);
                return Err(classified.message);
            }
        };

        self.persist_rclone_config_and_vault_async(true).await;
        self.refresh_catalog_async().await;
        if let Some(entries) = probed_entries {
            self.store_dir_cache(&rclone_type, trimmed_name, "", &entries);
        }
        log::info!(
            "PutAirRclone: verified_and_saved account={} provider={}",
            trimmed_name,
            rclone_type
        );
        let wid = window_id
            .filter(|s| !s.trim().is_empty())
            .map(|s| s.to_string())
            .unwrap_or_else(|| self.state.read().active_window_id.clone());
        self.select_account(&wid, trimmed_name)
    }

    /// Runs one step of rclone's `config/create` non-interactive state machine.
    /// Validates required parameters on the initial step, runs a fast 10-second verification
    /// probe before persisting to `rclone.conf` + SQLite WAL vault when `done == true`,
    /// deletes broken unverified remotes immediately, and seeds the directory cache on success.
    pub async fn config_step(
        self: &Arc<Self>,
        account_name: &str,
        provider_type: &str,
        params_json: &str,
        state: &str,
        result: &str,
    ) -> Value {
        let trimmed_name = account_name.trim();
        let (rclone_type, sub_provider) =
            rclone_providers::resolve_provider_shortcut(provider_type.trim());
        let merged_params = if state.trim().is_empty() {
            match rclone_providers::validate_and_normalize_remote_params(
                provider_type.trim(),
                params_json,
                false,
            ) {
                Ok(validated) => {
                    self.merge_and_persist_oauth_client_params(&rclone_type, &validated)
                }
                Err(val_err) => {
                    return json!({
                        "ok": false,
                        "done": false,
                        "state": "",
                        "error": val_err,
                        "option": Value::Null,
                        "accountName": trimmed_name,
                        "providerType": provider_type.trim(),
                        "rcloneType": rclone_type,
                        "subProvider": sub_provider
                    });
                }
            }
        } else {
            params_json.to_string()
        };

        let step_val = rclone_bridge::config_step(
            trimmed_name,
            provider_type,
            &merged_params,
            state,
            result,
        )
        .await;

        let is_done = step_val.get("done").and_then(|v| v.as_bool()).unwrap_or(false);
        let is_ok = step_val.get("ok").and_then(|v| v.as_bool()).unwrap_or(false);
        if is_ok && is_done {
            // Verify live connectivity before committing to disk or SQLite WAL
            let probed_entries = match rclone_bridge::probe_remote_connection(
                trimmed_name,
                Some(&rclone_type),
            )
            .await
            {
                Ok(entries) => entries,
                Err(probe_err) => {
                    let _ = rclone_bridge::delete_remote(trimmed_name).await;
                    log::warn!(
                        "PutAirRclone: verify_failed_pruned account={} provider={} err={}",
                        trimmed_name,
                        rclone_type,
                        probe_err
                    );
                    let classified = classify_fm_error(&rclone_type, &probe_err);
                    return json!({
                        "ok": false,
                        "done": false,
                        "state": "",
                        "error": classified.message,
                        "option": Value::Null,
                        "accountName": trimmed_name,
                        "providerType": provider_type.trim(),
                        "rcloneType": rclone_type,
                        "subProvider": sub_provider
                    });
                }
            };

            self.persist_rclone_config_and_vault_async(true).await;
            self.refresh_catalog_async().await;
            if let Some(entries) = probed_entries {
                self.store_dir_cache(&rclone_type, trimmed_name, "", &entries);
            }
            log::info!(
                "PutAirRclone: verified_and_saved account={} provider={}",
                trimmed_name,
                rclone_type
            );
            let active_wid = self.state.read().active_window_id.clone();
            let _ = self.select_account(&active_wid, trimmed_name);
        }
        step_val
    }

    fn merge_and_persist_oauth_client_params(
        &self,
        rclone_type: &str,
        params_json: &str,
    ) -> String {
        let mut map = serde_json::from_str::<serde_json::Map<String, Value>>(params_json)
            .unwrap_or_default();
        let incoming_id = map
            .get("client_id")
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        let incoming_secret = map
            .get("client_secret")
            .and_then(|v| v.as_str())
            .map(|s| s.trim().to_string())
            .unwrap_or_default();

        if !incoming_id.is_empty() {
            let _ = self
                .db
                .save_provider_oauth_client(rclone_type, &incoming_id, &incoming_secret);
            map.insert("client_id".to_string(), json!(incoming_id));
            if !incoming_secret.is_empty() {
                map.insert("client_secret".to_string(), json!(incoming_secret));
            }
        } else if let Some(saved) = self.db.load_provider_oauth_client(rclone_type) {
            if !saved.client_id.trim().is_empty() {
                map.insert("client_id".to_string(), json!(saved.client_id.trim()));
                if !saved.client_secret.trim().is_empty() && incoming_secret.is_empty() {
                    map.insert(
                        "client_secret".to_string(),
                        json!(saved.client_secret.trim()),
                    );
                }
            }
        }

        Value::Object(map).to_string()
    }

    // -------------------------------------------------------------------------
    // Automatic Zero-Copy-Paste OAuth2 Cloud Login State Machine (rclone v1.75+)
    // -------------------------------------------------------------------------

    /// Starts an asynchronous, zero-copy-paste OAuth2 cloud login flow via rclone's local
    /// loopback server (`http://127.0.0.1:53682`). Returns immediately with the initial
    /// `OAuthLoginSession` JSON snapshot while a background Tokio task runs `config/create` +
    /// concurrent `config/oauthstatus` polling and emits `fm_state_changed` events.
    pub fn start_oauth_login(
        self: &Arc<Self>,
        window_id: &str,
        account_name: &str,
        provider_type: &str,
        params_json: &str,
    ) -> Value {
        let clean_account = sanitize_oauth_account_name(account_name);
        if clean_account.is_empty() {
            return json!({
                "ok": false,
                "status": "error",
                "accountName": "",
                "providerType": provider_type.trim(),
                "authUrl": "",
                "authUrlSeq": 0,
                "error": "Please enter a valid cloud account name",
                "nextState": "",
                "nextOption": Value::Null
            });
        }

        let (rclone_type, sub_provider) =
            rclone_providers::resolve_provider_shortcut(provider_type.trim());
        if rclone_type.is_empty() || rclone_type == LOCAL_PROVIDER_ID {
            return json!({
                "ok": false,
                "status": "error",
                "accountName": clean_account,
                "providerType": provider_type.trim(),
                "authUrl": "",
                "authUrlSeq": 0,
                "error": "OAuth login requires a cloud storage provider",
                "nextState": "",
                "nextOption": Value::Null
            });
        }

        if !rclone_bridge::is_rclone_available() {
            return json!({
                "ok": false,
                "status": "error",
                "accountName": clean_account,
                "providerType": provider_type.trim(),
                "authUrl": "",
                "authUrlSeq": 0,
                "error": "Cloud engine is still initializing — please try again in a moment",
                "nextState": "",
                "nextOption": Value::Null
            });
        }

        // Guard against accidentally overwriting an already-persisted cloud account
        let mut existing_lower: std::collections::HashSet<String> = self
            .db
            .list_accounts()
            .into_iter()
            .map(|a| a.account_name.to_ascii_lowercase())
            .collect();
        {
            let st = self.state.read();
            for acct in &st.accounts {
                if acct.provider_type != LOCAL_PROVIDER_ID {
                    existing_lower.insert(acct.name.to_ascii_lowercase());
                }
            }
        }
        if existing_lower.contains(&clean_account.to_ascii_lowercase()) {
            let suggested = suggest_next_account_name(&clean_account, &existing_lower);
            return json!({
                "ok": false,
                "status": "error",
                "accountName": clean_account,
                "providerType": provider_type.trim(),
                "authUrl": "",
                "authUrlSeq": 0,
                "error": format!(
                    "Account '{}' already exists. Pick a new name like '{}'.",
                    clean_account, suggested
                ),
                "nextState": "",
                "nextOption": Value::Null
            });
        }

        let effective_provider = if sub_provider.is_empty() {
            rclone_type.clone()
        } else {
            format!("{}:{}", rclone_type, sub_provider)
        };
        let validated_params = match rclone_providers::validate_and_normalize_remote_params(
            &effective_provider,
            params_json,
            true,
        ) {
            Ok(v) => v,
            Err(err_msg) => {
                return json!({
                    "ok": false,
                    "status": "error",
                    "accountName": clean_account,
                    "providerType": effective_provider,
                    "authUrl": "",
                    "authUrlSeq": 0,
                    "error": err_msg,
                    "nextState": "",
                    "nextOption": Value::Null
                });
            }
        };
        let target_wid = self.resolve_window_id(window_id);
        let params_owned =
            self.merge_and_persist_oauth_client_params(&rclone_type, &validated_params);

        let my_gen = self
            .oauth_generation
            .fetch_add(1, AtomicOrdering::AcqRel)
            .wrapping_add(1);

        let current_seq = self.oauth_url_seq_counter.load(AtomicOrdering::Acquire);
        let initial_snapshot = {
            let mut sess = self.oauth_session.write();
            *sess = OAuthLoginSession {
                status: "starting".to_string(),
                window_id: target_wid.clone(),
                account_name: clean_account.clone(),
                provider_type: effective_provider.clone(),
                rclone_type: rclone_type.clone(),
                sub_provider: sub_provider.clone(),
                auth_url: String::new(),
                auth_url_seq: current_seq,
                error: String::new(),
                next_state: String::new(),
                next_option: None,
                created_in_current_oauth: Some(clean_account.clone()),
            };
            sess.to_status_value()
        };
        self.emit_fm_state_event("oauth_starting");

        let eng = Arc::clone(self);
        self.runtime.spawn(async move {
            // 1. Always stop any stale local OAuth loopback server before starting a fresh flow
            let _ = rclone_bridge::oauth_stop().await;
            if eng.oauth_generation.load(AtomicOrdering::Acquire) != my_gen {
                return;
            }

            // 2. Launch concurrent 150ms `config/oauthstatus` poller with immediate Notify
            //    cancellation so non-OAuth pre-steps publish `needs_step` in < 100 ms.
            let rpc_done = Arc::new(AtomicBool::new(false));
            let rpc_notify = Arc::new(Notify::new());
            let saw_browser_url = Arc::new(AtomicBool::new(false));
            eng.spawn_oauth_url_poller(
                my_gen,
                Arc::clone(&rpc_done),
                Arc::clone(&rpc_notify),
                Arc::clone(&saw_browser_url),
                clean_account.clone(),
                effective_provider.clone(),
                String::new(),
            );

            // 3. Kick off non-interactive `config/create`
            let create_res = rclone_bridge::config_create_oauth(
                &clean_account,
                &effective_provider,
                &params_owned,
            )
            .await;

            if eng.oauth_generation.load(AtomicOrdering::Acquire) != my_gen {
                rpc_done.store(true, AtomicOrdering::Release);
                rpc_notify.notify_waiters();
                return;
            }

            match create_res {
                Ok((resolved_rclone_type, _sub, first_step)) => {
                    eng.run_oauth_step_loop(
                        my_gen,
                        rpc_done,
                        rpc_notify,
                        saw_browser_url,
                        target_wid,
                        clean_account,
                        effective_provider,
                        resolved_rclone_type,
                        first_step,
                    )
                    .await;
                }
                Err(err_msg) => {
                    rpc_done.store(true, AtomicOrdering::Release);
                    rpc_notify.notify_waiters();
                    if eng.oauth_generation.load(AtomicOrdering::Acquire) == my_gen {
                        let stub = {
                            let mut sess = eng.oauth_session.write();
                            sess.status = "error".to_string();
                            sess.error = err_msg;
                            sess.next_state.clear();
                            sess.next_option = None;
                            sess.created_in_current_oauth.take()
                        };
                        eng.cleanup_incomplete_oauth_stub(stub).await;
                        eng.emit_fm_state_event("oauth_error");
                    }
                }
            }
        });

        initial_snapshot
    }

    /// Patches an existing remote's `client_id`/`client_secret` via rclone `config/update`,
    /// persists the credentials to SQLite WAL (`fm_provider_oauth_clients`) for all future
    /// accounts of that provider, and drives the non-interactive OAuth re-authorization loop
    /// without ever deleting the existing account if the user cancels.
    pub fn update_remote_oauth_client(
        self: &Arc<Self>,
        window_id: &str,
        account_name: &str,
        provider_type: &str,
        client_id: &str,
        client_secret: &str,
    ) -> Value {
        let clean_account = account_name.trim().to_string();
        let clean_cid = client_id.trim().to_string();
        let clean_csec = client_secret.trim().to_string();
        if clean_account.is_empty() || clean_cid.is_empty() {
            return json!({
                "ok": false,
                "status": "error",
                "accountName": clean_account,
                "providerType": provider_type.trim(),
                "authUrl": "",
                "authUrlSeq": 0,
                "error": "Account name and Client ID are required",
                "nextState": "",
                "nextOption": Value::Null
            });
        }

        let (rclone_type, sub_provider) = rclone_providers::resolve_provider_shortcut(provider_type);
        let effective_provider = if sub_provider.is_empty() {
            rclone_type.clone()
        } else {
            format!("{}:{}", rclone_type, sub_provider)
        };
        let target_wid = self.resolve_window_id(window_id);

        let _ = self
            .db
            .save_provider_oauth_client(&rclone_type, &clean_cid, &clean_csec);
        self.rate_limit_until_ms.write().remove(&clean_account);
        self.invalidate_account_caches(&clean_account);
        gdrive_fast::invalidate_account(&clean_account);

        {
            let mut st = self.state.write();
            if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == target_wid) {
                win.clear_error();
            }
        }

        let params_owned = json!({
            "client_id": clean_cid,
            "client_secret": clean_csec,
        })
        .to_string();

        let my_gen = self
            .oauth_generation
            .fetch_add(1, AtomicOrdering::AcqRel)
            .wrapping_add(1);
        let current_seq = self.oauth_url_seq_counter.load(AtomicOrdering::Acquire);

        let initial_snapshot = {
            let mut sess = self.oauth_session.write();
            *sess = OAuthLoginSession {
                status: "starting".to_string(),
                window_id: target_wid.clone(),
                account_name: clean_account.clone(),
                provider_type: effective_provider.clone(),
                rclone_type: rclone_type.clone(),
                sub_provider: sub_provider.clone(),
                auth_url: String::new(),
                auth_url_seq: current_seq,
                error: String::new(),
                next_state: String::new(),
                next_option: None,
                created_in_current_oauth: None,
            };
            sess.to_status_value()
        };
        self.emit_fm_state_event("oauth_starting");

        let eng = Arc::clone(self);
        self.runtime.spawn(async move {
            let _ = rclone_bridge::oauth_stop().await;
            if eng.oauth_generation.load(AtomicOrdering::Acquire) != my_gen {
                return;
            }

            let rpc_done = Arc::new(AtomicBool::new(false));
            let rpc_notify = Arc::new(Notify::new());
            let saw_browser_url = Arc::new(AtomicBool::new(false));
            eng.spawn_oauth_url_poller(
                my_gen,
                Arc::clone(&rpc_done),
                Arc::clone(&rpc_notify),
                Arc::clone(&saw_browser_url),
                clean_account.clone(),
                effective_provider.clone(),
                String::new(),
            );

            let update_res = rclone_bridge::config_update_oauth_params(
                &clean_account,
                &effective_provider,
                &params_owned,
            )
            .await;

            if eng.oauth_generation.load(AtomicOrdering::Acquire) != my_gen {
                rpc_done.store(true, AtomicOrdering::Release);
                rpc_notify.notify_waiters();
                return;
            }

            match update_res {
                Ok((resolved_rclone_type, _sub, first_step)) => {
                    eng.run_oauth_step_loop(
                        my_gen,
                        rpc_done,
                        rpc_notify,
                        saw_browser_url,
                        target_wid,
                        clean_account,
                        effective_provider,
                        resolved_rclone_type,
                        first_step,
                    )
                    .await;
                }
                Err(err_msg) => {
                    rpc_done.store(true, AtomicOrdering::Release);
                    rpc_notify.notify_waiters();
                    if eng.oauth_generation.load(AtomicOrdering::Acquire) == my_gen {
                        {
                            let mut sess = eng.oauth_session.write();
                            sess.status = "error".to_string();
                            sess.error = err_msg;
                            sess.next_state.clear();
                            sess.next_option = None;
                            sess.created_in_current_oauth = None;
                        }
                        eng.emit_fm_state_event("oauth_error");
                    }
                }
            }
        });

        initial_snapshot
    }

    /// Fast lock-read snapshot of the current OAuth2 login session for UI/event polling.
    pub fn get_oauth_status_json(&self) -> String {
        self.oauth_session.read().to_status_value().to_string()
    }

    /// Non-blocking continuation of an OAuth2 login session paused in `"needs_step"`.
    /// Immediately transitions state, spawns `config/update` + concurrent `config/oauthstatus`
    /// polling on Tokio, and returns the live snapshot so JNI/UI never deadlocks when the
    /// continued step opens rclone's local loopback browser server (`127.0.0.1:53682`).
    pub fn continue_oauth_step(self: &Arc<Self>, result: &str) -> Value {
        let (
            my_gen,
            window_id,
            account_name,
            provider_type,
            rclone_type,
            current_state,
            prev_auth_url,
            immediate_snapshot,
        ) = {
            let mut sess = self.oauth_session.write();
            if sess.status != "needs_step" || sess.next_state.trim().is_empty() {
                return json!({
                    "ok": false,
                    "status": sess.status,
                    "accountName": sess.account_name,
                    "providerType": sess.provider_type,
                    "authUrl": sess.auth_url,
                    "authUrlSeq": sess.auth_url_seq,
                    "error": "No pending OAuth step to continue",
                    "nextState": sess.next_state,
                    "nextOption": sess.next_option.clone().unwrap_or(Value::Null)
                });
            }
            let st = sess.next_state.clone();
            let prev_url = sess.auth_url.clone();
            sess.status = if prev_url.is_empty() {
                "starting".to_string()
            } else {
                "exchanging_token".to_string()
            };
            sess.error.clear();
            sess.next_state.clear();
            sess.next_option = None;
            let snap = sess.to_status_value();
            (
                self.oauth_generation.load(AtomicOrdering::Acquire),
                sess.window_id.clone(),
                sess.account_name.clone(),
                sess.provider_type.clone(),
                sess.rclone_type.clone(),
                st,
                prev_url,
                snap,
            )
        };

        self.emit_fm_state_event("oauth_continuing");

        let eng = Arc::clone(self);
        let result_owned = result.to_string();
        self.runtime.spawn(async move {
            if eng.oauth_generation.load(AtomicOrdering::Acquire) != my_gen {
                return;
            }

            let rpc_done = Arc::new(AtomicBool::new(false));
            let rpc_notify = Arc::new(Notify::new());
            let saw_browser_url = Arc::new(AtomicBool::new(false));
            eng.spawn_oauth_url_poller(
                my_gen,
                Arc::clone(&rpc_done),
                Arc::clone(&rpc_notify),
                Arc::clone(&saw_browser_url),
                account_name.clone(),
                provider_type.clone(),
                prev_auth_url,
            );

            match rclone_bridge::config_update_oauth(&account_name, &current_state, &result_owned)
                .await
            {
                Ok(step) => {
                    if eng.oauth_generation.load(AtomicOrdering::Acquire) == my_gen {
                        eng.run_oauth_step_loop(
                            my_gen,
                            rpc_done,
                            rpc_notify,
                            saw_browser_url,
                            window_id,
                            account_name,
                            provider_type,
                            rclone_type,
                            step,
                        )
                        .await;
                    } else {
                        rpc_done.store(true, AtomicOrdering::Release);
                        rpc_notify.notify_waiters();
                    }
                }
                Err(err_msg) => {
                    rpc_done.store(true, AtomicOrdering::Release);
                    rpc_notify.notify_waiters();
                    if eng.oauth_generation.load(AtomicOrdering::Acquire) == my_gen {
                        let stub = {
                            let mut sess = eng.oauth_session.write();
                            sess.status = "error".to_string();
                            sess.error = err_msg;
                            sess.next_state.clear();
                            sess.next_option = None;
                            sess.created_in_current_oauth.take()
                        };
                        eng.cleanup_incomplete_oauth_stub(stub).await;
                        eng.emit_fm_state_event("oauth_error");
                    }
                }
            }
        });

        immediate_snapshot
    }

    /// Cancels any active OAuth2 login session cleanly: bumps the session generation, stops
    /// rclone's local OAuth loopback server via `config/oauthstop`, and deletes any half-created
    /// remote stub that has no saved token and did not already exist in the persistent account vault.
    pub fn cancel_oauth_login(self: &Arc<Self>) -> bool {
        self.oauth_generation.fetch_add(1, AtomicOrdering::AcqRel);

        let (pending_stub, cancelled_account) = {
            let mut sess = self.oauth_session.write();
            let active = matches!(
                sess.status.as_str(),
                "starting" | "waiting_for_browser" | "exchanging_token" | "needs_step"
            );
            let acct = sess.account_name.clone();
            let stub = sess.created_in_current_oauth.take().or_else(|| {
                if active && !sess.account_name.is_empty() {
                    Some(sess.account_name.clone())
                } else {
                    None
                }
            });
            sess.status = "cancelled".to_string();
            sess.auth_url.clear();
            sess.error.clear();
            sess.next_state.clear();
            sess.next_option = None;
            (stub, acct)
        };

        log::info!("PutAirRclone: oauth_cancel account={}", cancelled_account);
        self.emit_fm_state_event("oauth_cancelled");

        let eng = Arc::clone(self);
        self.runtime.spawn(async move {
            eng.cleanup_incomplete_oauth_stub(pending_stub).await;
        });

        true
    }

    /// Stops any active loopback listener and deletes a half-created untokened remote stub
    /// from rclone's live config without ever modifying previously persisted vault accounts.
    async fn cleanup_incomplete_oauth_stub(self: &Arc<Self>, candidate: Option<String>) {
        let _ = rclone_bridge::oauth_stop().await;
        let Some(pending_account) = candidate.map(|s| s.trim().to_string()).filter(|s| !s.is_empty())
        else {
            return;
        };

        let already_in_vault = self
            .db
            .list_accounts()
            .iter()
            .any(|a| a.account_name.eq_ignore_ascii_case(&pending_account));
        if already_in_vault {
            return;
        }

        if let Ok(sections) = rclone_bridge::dump_config_sections().await {
            if let Some(kv) = sections.get(&pending_account) {
                let has_token = kv
                    .get("token")
                    .map(|tok| !tok.trim().is_empty())
                    .unwrap_or(false);
                if !has_token {
                    let _ = rclone_bridge::delete_remote(&pending_account).await;
                    log::info!(
                        "PutAirRclone: pruned_incomplete_oauth_stub account={}",
                        pending_account
                    );
                }
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn spawn_oauth_url_poller(
        self: &Arc<Self>,
        my_gen: u64,
        rpc_done: Arc<AtomicBool>,
        rpc_notify: Arc<Notify>,
        saw_browser_url: Arc<AtomicBool>,
        account_name: String,
        provider_type: String,
        initial_seen_url: String,
    ) {
        let eng = Arc::clone(self);
        self.runtime.spawn(async move {
            let mut last_published_url = initial_seen_url;
            let mut timed_out = true;
            // Poll up to 3 minutes (1200 * 150ms) until the rclone config loop completes or cancels
            for _ in 0..1200 {
                if rpc_done.load(AtomicOrdering::Acquire)
                    || eng.oauth_generation.load(AtomicOrdering::Acquire) != my_gen
                {
                    timed_out = false;
                    break;
                }
                if let Ok(st) = rclone_bridge::oauth_status().await {
                    if st.status == "running"
                        && !st.auth_url.is_empty()
                        && st.auth_url != last_published_url
                    {
                        if rpc_done.load(AtomicOrdering::Acquire)
                            || eng.oauth_generation.load(AtomicOrdering::Acquire) != my_gen
                        {
                            timed_out = false;
                            break;
                        }
                        let next_seq = eng
                            .oauth_url_seq_counter
                            .fetch_add(1, AtomicOrdering::AcqRel)
                            .wrapping_add(1);
                        let updated = {
                            let mut sess = eng.oauth_session.write();
                            if matches!(
                                sess.status.as_str(),
                                "starting" | "waiting_for_browser" | "exchanging_token"
                            ) {
                                sess.auth_url = st.auth_url.clone();
                                sess.auth_url_seq = next_seq;
                                sess.status = "waiting_for_browser".to_string();
                                sess.error.clear();
                                true
                            } else {
                                false
                            }
                        };
                        if updated {
                            last_published_url = st.auth_url.clone();
                            saw_browser_url.store(true, AtomicOrdering::Release);
                            log::info!(
                                "PutAirRclone: oauth_url_ready seq={} account={} provider={} url={}",
                                next_seq,
                                account_name,
                                provider_type,
                                st.auth_url
                            );
                            eng.emit_fm_state_event("oauth_url_ready");
                        }
                    }
                }
                if rpc_done.load(AtomicOrdering::Acquire)
                    || eng.oauth_generation.load(AtomicOrdering::Acquire) != my_gen
                {
                    timed_out = false;
                    break;
                }
                tokio::select! {
                    _ = rpc_notify.notified() => {
                        timed_out = false;
                        break;
                    }
                    _ = tokio::time::sleep(Duration::from_millis(150)) => {}
                }
            }

            if timed_out
                && !rpc_done.load(AtomicOrdering::Acquire)
                && eng.oauth_generation.load(AtomicOrdering::Acquire) == my_gen
            {
                eng.oauth_generation.fetch_add(1, AtomicOrdering::AcqRel);
                let stub = {
                    let mut sess = eng.oauth_session.write();
                    sess.status = "error".to_string();
                    sess.error = "OAuth sign-in timed out. Please try again.".to_string();
                    sess.auth_url.clear();
                    sess.next_state.clear();
                    sess.next_option = None;
                    sess.created_in_current_oauth.take()
                };
                log::warn!(
                    "PutAirRclone: oauth_err account={} provider={} err=timeout",
                    account_name,
                    provider_type
                );
                eng.cleanup_incomplete_oauth_stub(stub).await;
                eng.emit_fm_state_event("oauth_error");
            }
        });
    }

    #[allow(clippy::too_many_arguments)]
    async fn run_oauth_step_loop(
        self: &Arc<Self>,
        my_gen: u64,
        rpc_done: Arc<AtomicBool>,
        rpc_notify: Arc<Notify>,
        saw_browser_url: Arc<AtomicBool>,
        window_id: String,
        account_name: String,
        provider_type: String,
        rclone_type: String,
        mut step: rclone_bridge::ConfigStepResult,
    ) {
        for _ in 0..12 {
            if self.oauth_generation.load(AtomicOrdering::Acquire) != my_gen {
                rpc_done.store(true, AtomicOrdering::Release);
                rpc_notify.notify_waiters();
                return;
            }

            // If the browser already hit 127.0.0.1:53682 and unblocked the RPC, surface
            // `"exchanging_token"` while post-OAuth steps finish.
            if saw_browser_url.load(AtomicOrdering::Acquire) {
                let transitioned = {
                    let mut sess = self.oauth_session.write();
                    if sess.status == "waiting_for_browser" {
                        sess.status = "exchanging_token".to_string();
                        true
                    } else {
                        false
                    }
                };
                if transitioned {
                    self.emit_fm_state_event("oauth_exchanging_token");
                }
            }

            if !step.error.is_empty() {
                rpc_done.store(true, AtomicOrdering::Release);
                rpc_notify.notify_waiters();
                if self.oauth_generation.load(AtomicOrdering::Acquire) == my_gen {
                    let fatal_stub = {
                        let mut sess = self.oauth_session.write();
                        if step.next_state.is_empty() {
                            sess.status = "error".to_string();
                            sess.error = step.error.clone();
                            sess.next_state.clear();
                            sess.next_option = None;
                            sess.created_in_current_oauth.take()
                        } else {
                            sess.status = "needs_step".to_string();
                            sess.error = step.error.clone();
                            sess.next_state = step.next_state.clone();
                            sess.next_option = if step.option.is_null() {
                                None
                            } else {
                                Some(step.option.clone())
                            };
                            None
                        }
                    };
                    log::warn!(
                        "PutAirRclone: oauth_err account={} provider={} err={}",
                        account_name,
                        provider_type,
                        step.error
                    );
                    if fatal_stub.is_some() {
                        self.cleanup_incomplete_oauth_stub(fatal_stub).await;
                    }
                }
                self.emit_fm_state_event("oauth_error");
                return;
            }

            if step.next_state.is_empty() {
                rpc_done.store(true, AtomicOrdering::Release);
                rpc_notify.notify_waiters();
                if self.oauth_generation.load(AtomicOrdering::Acquire) != my_gen {
                    return;
                }

                // False-OAuth Guard: if `config/create` exited cleanly WITHOUT opening any browser
                // OAuth URL, verify that a non-empty OAuth `token` actually exists in `config/dump`.
                // Otherwise reject & delete the empty stub immediately (prevents Drime-style bugs).
                if !saw_browser_url.load(AtomicOrdering::Acquire) {
                    let has_token = rclone_bridge::remote_has_token(&account_name).await;
                    if !has_token {
                        log::warn!(
                            "PutAirRclone: false_oauth_blocked account={} provider={}",
                            account_name,
                            provider_type
                        );
                        let display_name =
                            rclone_providers::display_name_for_provider(&provider_type);
                        let stub = {
                            let mut sess = self.oauth_session.write();
                            sess.status = "error".to_string();
                            sess.error = format!(
                                "{} uses credentials/API keys instead of browser OAuth. Fill the required fields and tap Connect.",
                                display_name
                            );
                            sess.auth_url.clear();
                            sess.next_state.clear();
                            sess.next_option = None;
                            sess.created_in_current_oauth.take()
                        };
                        self.cleanup_incomplete_oauth_stub(stub).await;
                        self.emit_fm_state_event("oauth_error");
                        return;
                    }
                }

                // OAuth flow & post-OAuth configuration finished cleanly!
                self.persist_rclone_config_and_vault_async(true).await;
                self.refresh_catalog_async().await;
                self.invalidate_account_caches(&account_name);

                // Select newly connected account (which sets is_loading=true, bumps FM_STATE_VERSION,
                // and immediately spawns operations/list since caches were invalidated above)
                if self.select_account(&window_id, &account_name).is_err() {
                    self.select_provider(&window_id, &provider_type);
                } else {
                    let target_wid = self.resolve_window_id(&window_id);
                    bump_state_version();
                    log::info!(
                        "PutAirRclone: post_oauth_list_spawned window={} account={} provider={}",
                        target_wid,
                        account_name,
                        provider_type
                    );
                }

                if self.oauth_generation.load(AtomicOrdering::Acquire) == my_gen {
                    {
                        let mut sess = self.oauth_session.write();
                        sess.status = "completed".to_string();
                        sess.error.clear();
                        sess.next_state.clear();
                        sess.next_option = None;
                        sess.created_in_current_oauth = None;
                    }
                    log::info!(
                        "PutAirRclone: oauth_completed account={} provider={}",
                        account_name,
                        provider_type
                    );
                    self.emit_fm_state_event("oauth_completed");
                }
                return;
            }

            // Decide whether this state-machine prompt can be safely auto-answered in Rust
            if let Some(auto_answer) = resolve_auto_oauth_step(&step, &rclone_type) {
                match rclone_bridge::config_update_oauth(&account_name, &step.next_state, &auto_answer)
                    .await
                {
                    Ok(next) => {
                        step = next;
                        continue;
                    }
                    Err(err_msg) => {
                        rpc_done.store(true, AtomicOrdering::Release);
                        rpc_notify.notify_waiters();
                        if self.oauth_generation.load(AtomicOrdering::Acquire) == my_gen {
                            log::warn!(
                                "PutAirRclone: oauth_err account={} provider={} err={}",
                                account_name,
                                provider_type,
                                err_msg
                            );
                            let stub = {
                                let mut sess = self.oauth_session.write();
                                sess.status = "error".to_string();
                                sess.error = err_msg;
                                sess.next_state.clear();
                                sess.next_option = None;
                                sess.created_in_current_oauth.take()
                            };
                            self.cleanup_incomplete_oauth_stub(stub).await;
                            self.emit_fm_state_event("oauth_error");
                        }
                        return;
                    }
                }
            }

            // Genuine multi-choice or user-input step (e.g., Zoho region, multiple OneDrive drives)
            rpc_done.store(true, AtomicOrdering::Release);
            rpc_notify.notify_waiters();
            if self.oauth_generation.load(AtomicOrdering::Acquire) == my_gen {
                {
                    let mut sess = self.oauth_session.write();
                    sess.status = "needs_step".to_string();
                    sess.error.clear();
                    sess.next_state = step.next_state;
                    sess.next_option = if step.option.is_null() {
                        None
                    } else {
                        Some(step.option)
                    };
                }
                self.emit_fm_state_event("oauth_needs_step");
            }
            return;
        }

        // Guard against unbounded auto-step loops
        rpc_done.store(true, AtomicOrdering::Release);
        rpc_notify.notify_waiters();
        if self.oauth_generation.load(AtomicOrdering::Acquire) == my_gen {
            log::warn!(
                "PutAirRclone: oauth_err account={} provider={} err=max_auto_steps_exceeded",
                account_name,
                provider_type
            );
            let stub = {
                let mut sess = self.oauth_session.write();
                sess.status = "error".to_string();
                sess.error = "OAuth configuration exceeded maximum automatic steps".to_string();
                sess.next_state.clear();
                sess.next_option = None;
                sess.created_in_current_oauth.take()
            };
            self.cleanup_incomplete_oauth_stub(stub).await;
            self.emit_fm_state_event("oauth_error");
        }
    }

    pub async fn update_account(
        self: &Arc<Self>,
        name: &str,
        params_json: &str,
    ) -> Result<Value, String> {
        let res = rclone_bridge::update_remote(name, params_json).await?;
        self.persist_rclone_config_and_vault_async(true).await;
        self.refresh_catalog_async().await;
        Ok(res)
    }

    /// Explicit user logout/delete. This is the ONLY code path permitted to remove a cloud
    /// account from `rclone.conf` and the SQLite WAL `fm_accounts` vault.
    pub async fn delete_account(self: &Arc<Self>, name: &str) -> Result<Value, String> {
        let trimmed_name = name.trim();
        let res = {
            let _write_guard = self.config_write_lock.lock().await;
            let res = rclone_bridge::delete_remote(trimmed_name).await?;
            let _ = self.db.delete_account(trimmed_name);

            let mut remaining = account_records_to_sections(&self.db.list_accounts());
            if let Ok(live) = rclone_bridge::dump_config_sections().await {
                for (k, v) in live {
                    if k != trimmed_name {
                        remaining.insert(k, v);
                    }
                }
            }
            remaining.remove(trimmed_name);

            let serialized = rclone_bridge::serialize_rclone_ini(&remaining);
            let cfg_path = {
                let p = rclone_bridge::get_config_path();
                if p.is_empty() {
                    self.config_path.read().clone()
                } else {
                    p
                }
            };
            if !cfg_path.is_empty() {
                let path_c = cfg_path.clone();
                let ini_c = serialized.clone();
                let _ = tokio::task::spawn_blocking(move || {
                    rclone_bridge::atomic_write_rclone_conf(&path_c, &ini_c)
                })
                .await;
                let _ = rclone_bridge::set_config_path(&cfg_path).await;
            }
            let _ = self.db.save_rclone_conf_backup(&serialized);
            *self.last_persisted_conf.write() = serialized;
            res
        };

        self.invalidate_account_caches(trimmed_name);
        gdrive_fast::invalidate_account(trimmed_name);
        log::info!("PutAirRclone: deleted_account={}", trimmed_name);
        self.refresh_catalog_async().await;
        self.persist_windows_locked_safe();
        Ok(res)
    }

    pub async fn import_rclone_conf(
        self: &Arc<Self>,
        raw_conf_text: &str,
    ) -> Result<Vec<String>, String> {
        let parsed_incoming = rclone_bridge::parse_rclone_ini(raw_conf_text)?;
        let imported = rclone_bridge::import_rclone_conf(raw_conf_text).await?;
        let incoming_records = sections_to_account_records(&parsed_incoming);
        let _ = self.db.upsert_accounts(&incoming_records);
        self.persist_rclone_config_and_vault_async(true).await;
        self.refresh_catalog_async().await;
        Ok(imported)
    }

    pub async fn export_rclone_conf(&self) -> Result<String, String> {
        let exported = rclone_bridge::export_rclone_conf().await?;
        if !exported.trim().is_empty() {
            return Ok(exported);
        }
        if let Some(backup) = self.db.load_rclone_conf_backup() {
            return Ok(backup);
        }
        let sections = account_records_to_sections(&self.db.list_accounts());
        Ok(rclone_bridge::serialize_rclone_ini(&sections))
    }

    // -------------------------------------------------------------------------
    // Navigation, Directory Listing, Search, Sort & Preferences
    // -------------------------------------------------------------------------

    fn resolve_window_id(&self, window_id: &str) -> String {
        let trimmed = window_id.trim();
        let st = self.state.read();
        if !trimmed.is_empty() && st.windows.iter().any(|w| w.window_id == trimmed) {
            return trimmed.to_string();
        }
        st.active_window_id.clone()
    }

    fn normalize_cache_key(
        provider_type: &str,
        account_name: &str,
        dir_path: &str,
    ) -> (String, String) {
        let acct = if provider_type == LOCAL_PROVIDER_ID {
            LOCAL_ACCOUNT_NAME.to_string()
        } else {
            account_name.trim().to_string()
        };
        let path = if provider_type == LOCAL_PROVIDER_ID {
            let trimmed = dir_path.trim().trim_end_matches('/');
            if trimmed.is_empty() {
                "/".to_string()
            } else {
                trimmed.to_string()
            }
        } else {
            dir_path.trim().trim_matches('/').to_string()
        };
        (acct, path)
    }

    fn get_cached_dir_with_meta(
        &self,
        provider_type: &str,
        account_name: &str,
        dir_path: &str,
    ) -> Option<(Vec<FileEntry>, bool, i64)> {
        let key = Self::normalize_cache_key(provider_type, account_name, dir_path);
        if key.0.is_empty() {
            return None;
        }
        let now = HistoryDb::now_ms();
        if let Some(hit) = self.dir_cache.read().get(&key) {
            let age_ms = now.saturating_sub(hit.updated_at_ms).max(0);
            return Some((hit.entries.clone(), true, age_ms));
        }
        if let Some((entries_json, updated_at_ms)) = self.db.load_dir_cache(&key.0, &key.1) {
            if let Ok(entries) = serde_json::from_str::<Vec<FileEntry>>(&entries_json) {
                let mut cache = self.dir_cache.write();
                if cache.len() >= DIR_CACHE_RAM_CAP && !cache.contains_key(&key) {
                    if let Some(oldest_key) = cache
                        .iter()
                        .min_by_key(|(_, v)| v.updated_at_ms)
                        .map(|(k, _)| k.clone())
                    {
                        cache.remove(&oldest_key);
                    }
                }
                cache.insert(
                    key,
                    CachedDirectory {
                        entries: entries.clone(),
                        updated_at_ms,
                    },
                );
                let age_ms = now.saturating_sub(updated_at_ms).max(0);
                return Some((entries, false, age_ms));
            }
        }
        None
    }

    fn store_dir_cache(
        &self,
        provider_type: &str,
        account_name: &str,
        dir_path: &str,
        entries: &[FileEntry],
    ) {
        let key = Self::normalize_cache_key(provider_type, account_name, dir_path);
        if key.0.is_empty() {
            return;
        }
        let now = HistoryDb::now_ms();
        {
            let mut cache = self.dir_cache.write();
            if cache.len() >= DIR_CACHE_RAM_CAP && !cache.contains_key(&key) {
                if let Some(oldest_key) = cache
                    .iter()
                    .min_by_key(|(_, v)| v.updated_at_ms)
                    .map(|(k, _)| k.clone())
                {
                    cache.remove(&oldest_key);
                }
            }
            cache.insert(
                key.clone(),
                CachedDirectory {
                    entries: entries.to_vec(),
                    updated_at_ms: now,
                },
            );
        }
        if let Ok(serialized) = serde_json::to_string(entries) {
            let db = Arc::clone(&self.db);
            self.runtime.spawn_blocking(move || {
                let _ = db.save_dir_cache(&key.0, &key.1, &serialized);
            });
        }
    }

    fn invalidate_dir_cache(&self, provider_type: &str, account_name: &str, dir_path: &str) {
        let key = Self::normalize_cache_key(provider_type, account_name, dir_path);
        if key.0.is_empty() {
            return;
        }
        self.dir_cache.write().remove(&key);
        let _ = self.db.invalidate_dir_cache(&key.0, &key.1);
    }

    fn invalidate_account_caches(&self, account_name: &str) {
        let acct = account_name.trim();
        if acct.is_empty() {
            return;
        }
        self.dir_cache.write().retain(|(k_acct, _), _| k_acct != acct);
        self.quota_cache.write().remove(acct);
        self.rate_limit_until_ms.write().remove(acct);
        let _ = self.db.invalidate_account_dir_cache(acct);
    }

    fn apply_cached_dir_to_window_locked(
        &self,
        win: &mut FileWindowState,
        prefs: &FmPrefs,
    ) -> CacheApplyResult {
        let remote_target = if win.provider_type == LOCAL_PROVIDER_ID {
            LOCAL_ACCOUNT_NAME
        } else {
            win.account_name.as_str()
        };
        if !win.quota.available {
            if let Some(cq) = self.quota_cache.read().get(remote_target) {
                win.quota = cq.quota.clone();
            }
        }
        let cache_path = win.effective_cache_path();
        if let Some((cached, from_ram, age_ms)) =
            self.get_cached_dir_with_meta(&win.provider_type, &win.account_name, &cache_path)
        {
            let item_count = cached.len();
            win.entries = apply_sort_and_filter(&cached, prefs, &win.search_query);
            win.raw_entries = cached;
            win.clear_error();
            let is_fresh = from_ram && age_ms < DIR_CACHE_FRESH_TTL_MS;
            win.is_loading = false;
            win.is_revalidating = !is_fresh;
            self.recent_cache_hits.write().insert(
                win.window_id.clone(),
                (win.account_name.clone(), cache_path, Instant::now()),
            );
            if win.provider_type != LOCAL_PROVIDER_ID {
                log::info!(
                    "PutAirRclone: list_cache_hit window={} account={} path={} items={} age_ms={} fresh={}",
                    win.window_id,
                    win.account_name,
                    win.current_path,
                    item_count,
                    age_ms,
                    is_fresh
                );
            }
            if is_fresh {
                CacheApplyResult::Fresh
            } else {
                CacheApplyResult::Stale
            }
        } else {
            win.is_loading = true;
            win.is_revalidating = false;
            CacheApplyResult::Miss
        }
    }

    fn is_target_still_viewed(
        &self,
        provider_type: &str,
        account_name: &str,
        current_path: &str,
    ) -> bool {
        self.state.read().windows.iter().any(|w| {
            w.provider_type == provider_type
                && w.account_name == account_name
                && w.current_path == current_path
        })
    }

    #[allow(clippy::too_many_arguments)]
    async fn execute_list_with_backoff(
        self: &Arc<Self>,
        window_id: &str,
        provider_type: &str,
        account_name: &str,
        remote_target: &str,
        current_path: &str,
        folder_id_hint: Option<&str>,
        search_query: &str,
    ) -> InFlightListOutcome {
        // VLC-speed direct Rust HTTP/2 Google Drive REST API v3 fast-path (~150-400 ms)
        if is_google_drive_provider(provider_type) && search_query.trim().is_empty() {
            let proxy_str = rclone_bridge::get_proxy_url();
            let proxy_opt = if proxy_str.trim().is_empty() {
                self.current_tor_proxy_url()
            } else {
                Some(proxy_str)
            };

            let clean_path = current_path.trim().trim_matches('/');
            let mut effective_folder_id = folder_id_hint
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(|s| s.to_string());

            if effective_folder_id.is_none() && !clean_path.is_empty() {
                match gdrive_fast::resolve_path_to_folder_id(
                    account_name,
                    clean_path,
                    proxy_opt.as_deref(),
                    Some(&self.db),
                )
                .await
                {
                    Ok((resolved_id, resolved_stack)) => {
                        effective_folder_id = Some(resolved_id);
                        let mut st = self.state.write();
                        if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == window_id)
                        {
                            if win.account_name == account_name && win.current_path == current_path
                            {
                                win.dir_id_stack = resolved_stack;
                            }
                        }
                    }
                    Err(err) => return (Err(err), 0),
                }
            }

            return match gdrive_fast::list_folder_fast(
                account_name,
                effective_folder_id.as_deref(),
                clean_path,
                proxy_opt.as_deref(),
                Some(&self.db),
            )
            .await
            {
                Ok(fast_res) => {
                    if fast_res.token_refreshed {
                        let eng = Arc::clone(self);
                        self.runtime.spawn(async move {
                            eng.persist_rclone_config_and_vault_async(false).await;
                        });
                    }
                    (Ok(fast_res.entries), fast_res.retries)
                }
                Err(err) => (Err(err), 0),
            };
        }

        let backoff_bases_ms = [600u64, 1400u64];
        let mut attempt: usize = 0;

        loop {
            let res = if search_query.trim().is_empty() {
                rclone_bridge::list_dir_for_provider(
                    remote_target,
                    Some(provider_type),
                    current_path,
                )
                .await
            } else {
                rclone_bridge::search_remote_for_provider(
                    remote_target,
                    Some(provider_type),
                    current_path,
                    search_query,
                )
                .await
            };

            match res {
                Ok(entries) => return (Ok(entries), attempt as u32),
                Err(err) => {
                    if provider_type != LOCAL_PROVIDER_ID
                        && attempt < backoff_bases_ms.len()
                        && is_rate_limit_error_text(&err)
                        && self.is_target_still_viewed(provider_type, account_name, current_path)
                    {
                        let jitter = (HistoryDb::now_ms().unsigned_abs() % 220) + 40;
                        let delay_ms = backoff_bases_ms[attempt].saturating_add(jitter);
                        log::info!(
                            "PutAirRclone: rate_limit_retry attempt={} delay_ms={} remote={} path={}",
                            attempt + 1,
                            delay_ms,
                            remote_target,
                            current_path
                        );
                        tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                        if !self.is_target_still_viewed(provider_type, account_name, current_path) {
                            return (Err(err), attempt as u32);
                        }
                        attempt += 1;
                        continue;
                    }
                    return (Err(err), attempt as u32);
                }
            }
        }
    }

    fn spawn_quota_refresh_if_needed(
        self: &Arc<Self>,
        window_id: &str,
        provider_type: &str,
        remote_target: &str,
        current_path: &str,
        force_refresh: bool,
    ) {
        let now = HistoryDb::now_ms();
        if provider_type != LOCAL_PROVIDER_ID {
            if let Some(&cooldown_until) = self.rate_limit_until_ms.read().get(remote_target) {
                if now < cooldown_until {
                    log::info!(
                        "PutAirRclone: about_skip account={} reason=rate_limit_cooldown",
                        remote_target
                    );
                    return;
                }
            }
        }

        let cached_opt = self.quota_cache.read().get(remote_target).cloned();
        if let Some(cq) = cached_opt {
            let is_fresh = now.saturating_sub(cq.updated_at_ms) < QUOTA_CACHE_TTL_MS;
            if is_fresh && !force_refresh {
                let mut updated = false;
                {
                    let mut st = self.state.write();
                    if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == window_id) {
                        if !win.quota.available && cq.quota.available {
                            win.quota = cq.quota;
                            updated = true;
                        }
                    }
                }
                if updated {
                    self.emit_fm_state_event("quota_cached");
                }
                if provider_type != LOCAL_PROVIDER_ID {
                    log::info!(
                        "PutAirRclone: about_skip account={} reason=cache_hit",
                        remote_target
                    );
                }
                return;
            }
        }

        // Strict single-flight deduplication per account: never fire 2x-4x concurrent `about` calls
        {
            let mut in_flight = self.about_in_flight.write();
            if !in_flight.insert(remote_target.to_string()) {
                if provider_type != LOCAL_PROVIDER_ID {
                    log::info!(
                        "PutAirRclone: about_skip account={} reason=in_flight",
                        remote_target
                    );
                }
                return;
            }
        }

        let eng = Arc::clone(self);
        let wid = window_id.to_string();
        let ptype = provider_type.to_string();
        let target = remote_target.to_string();
        let path_owned = current_path.to_string();
        let about_guard = AboutInFlightGuard {
            set: Arc::clone(&self.about_in_flight),
            account: target.clone(),
        };

        self.runtime.spawn(async move {
            let _guard = about_guard;
            let quota_res: Result<Result<(QuotaInfo, bool), String>, _> =
                if is_google_drive_provider(&ptype) {
                    let proxy_str = rclone_bridge::get_proxy_url();
                    let proxy_opt = if proxy_str.trim().is_empty() {
                        eng.current_tor_proxy_url()
                    } else {
                        Some(proxy_str)
                    };
                    tokio::time::timeout(
                        Duration::from_secs(QUOTA_TIMEOUT_SECS),
                        async {
                            let res =
                                gdrive_fast::about_fast(&target, proxy_opt.as_deref(), Some(&eng.db))
                                    .await?;
                            Ok((res.quota, res.token_refreshed))
                        },
                    )
                    .await
                } else {
                    let local_opt = if ptype == LOCAL_PROVIDER_ID {
                        Some(path_owned.as_str())
                    } else {
                        None
                    };
                    tokio::time::timeout(
                        Duration::from_secs(QUOTA_TIMEOUT_SECS),
                        async {
                            let q = rclone_bridge::about_quota(&target, local_opt).await?;
                            Ok((q, false))
                        },
                    )
                    .await
                };

            match quota_res {
                Ok(Ok((q, token_refreshed))) => {
                    if ptype != LOCAL_PROVIDER_ID {
                        log::info!(
                            "PutAirRclone: about_ok account={} used={} total={}",
                            target,
                            q.used_bytes,
                            q.total_bytes
                        );
                    }
                    eng.quota_cache.write().insert(
                        target.clone(),
                        CachedQuota {
                            quota: q.clone(),
                            updated_at_ms: HistoryDb::now_ms(),
                        },
                    );
                    let mut changed = false;
                    {
                        let mut st = eng.state.write();
                        if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == wid) {
                            let win_remote = if win.provider_type == LOCAL_PROVIDER_ID {
                                LOCAL_ACCOUNT_NAME
                            } else {
                                win.account_name.as_str()
                            };
                            if win_remote == target {
                                win.quota = q;
                                changed = true;
                            }
                        }
                    }
                    if changed {
                        eng.emit_fm_state_event("quota_updated");
                    }
                    if token_refreshed {
                        let eng_p = Arc::clone(&eng);
                        eng.runtime.spawn(async move {
                            eng_p.persist_rclone_config_and_vault_async(false).await;
                        });
                    }
                }
                Ok(Err(err_msg)) => {
                    if ptype != LOCAL_PROVIDER_ID {
                        let classified = classify_fm_error(&ptype, &err_msg);
                        log::warn!(
                            "PutAirRclone: about_err account={} code={} msg={}",
                            target,
                            classified.code,
                            classified.message
                        );
                        if classified.is_rate_limit {
                            eng.rate_limit_until_ms.write().insert(
                                target,
                                HistoryDb::now_ms() + QUOTA_RATE_LIMIT_COOLDOWN_MS,
                            );
                        }
                    }
                }
                Err(_) => {
                    if ptype != LOCAL_PROVIDER_ID {
                        log::warn!("PutAirRclone: about_err account={} code=timeout", target);
                    }
                }
            }
        });
    }

    pub fn navigate_to(self: &Arc<Self>, window_id: &str, path: &str) {
        let wid = self.resolve_window_id(window_id);
        let (raw_path, explicit_remote_id) = match path.split_once('\u{1F}') {
            Some((p, rid)) => (p.trim().to_string(), rid.trim().to_string()),
            None => (path.trim().to_string(), String::new()),
        };
        let next_path = raw_path;

        let should_refresh = {
            let mut st = self.state.write();
            let prefs_snap = st.prefs.clone();
            let mut cache_res = CacheApplyResult::Miss;
            if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == wid) {
                let prev_folder_id = win.active_folder_id().map(|s| s.to_string());
                let resolved_child_id = if !explicit_remote_id.is_empty() {
                    Some(explicit_remote_id.clone())
                } else {
                    win.raw_entries
                        .iter()
                        .find(|e| e.is_dir && e.path == next_path && !e.remote_id.is_empty())
                        .map(|e| e.remote_id.clone())
                };

                let target_differs = win.current_path != next_path
                    || (!explicit_remote_id.is_empty()
                        && prev_folder_id.as_deref() != Some(explicit_remote_id.as_str()));

                if target_differs {
                    win.back_stack.push(win.current_path.clone());
                    win.back_id_stacks.push(win.dir_id_stack.clone());
                    if win.back_stack.len() > 64 {
                        win.back_stack.remove(0);
                    }
                    if win.back_id_stacks.len() > 64 {
                        win.back_id_stacks.remove(0);
                    }
                    win.forward_stack.clear();
                    win.forward_id_stacks.clear();

                    let clean_next = next_path.trim().trim_matches('/');
                    let clean_prev = win.current_path.trim().trim_matches('/');

                    if clean_next.is_empty() {
                        win.dir_id_stack.clear();
                    } else if let Some(cid) = resolved_child_id {
                        let is_direct_child = if clean_prev.is_empty() {
                            !clean_next.contains('/')
                        } else {
                            clean_next
                                .strip_prefix(clean_prev)
                                .and_then(|rest| rest.strip_prefix('/'))
                                .map(|seg| !seg.is_empty() && !seg.contains('/'))
                                .unwrap_or(false)
                        };
                        let seg_name = clean_next
                            .rsplit('/')
                            .next()
                            .unwrap_or(clean_next)
                            .to_string();
                        if is_direct_child {
                            win.dir_id_stack.push((seg_name, cid));
                        } else {
                            win.dir_id_stack.clear();
                            win.dir_id_stack.push((seg_name, cid));
                        }
                    } else {
                        // Check if user tapped a breadcrumb ancestor matching `dir_id_stack`
                        let next_segs: Vec<&str> =
                            clean_next.split('/').filter(|s| !s.is_empty()).collect();
                        let matches_stack_prefix = next_segs.len() <= win.dir_id_stack.len()
                            && next_segs
                                .iter()
                                .zip(win.dir_id_stack.iter())
                                .all(|(seg, (stack_seg, _))| *seg == stack_seg.as_str());
                        if matches_stack_prefix {
                            win.dir_id_stack.truncate(next_segs.len());
                        } else {
                            win.dir_id_stack.clear();
                        }
                    }

                    win.current_path = next_path;
                }
                win.search_query.clear();
                win.clear_error();
                cache_res = self.apply_cached_dir_to_window_locked(win, &prefs_snap);
                if cache_res == CacheApplyResult::Miss {
                    win.raw_entries.clear();
                    win.entries.clear();
                }
            }
            cache_res != CacheApplyResult::Fresh
        };
        self.persist_windows_locked_safe();
        self.emit_fm_state_event("navigated");

        if should_refresh {
            let eng = Arc::clone(self);
            self.runtime.spawn(async move {
                eng.refresh_window_with_options_async(&wid, false).await;
            });
        }
    }

    pub fn navigate_up(self: &Arc<Self>, window_id: &str) -> bool {
        let wid = self.resolve_window_id(window_id);
        let parent_opt = {
            let st = self.state.read();
            let Some(win) = st.windows.iter().find(|w| w.window_id == wid) else {
                return false;
            };
            compute_parent_path(&win.provider_type, &win.current_path)
        };
        match parent_opt {
            Some(parent) => {
                self.navigate_to(&wid, &parent);
                true
            }
            None => false,
        }
    }

    pub fn navigate_back(self: &Arc<Self>, window_id: &str) -> bool {
        let wid = self.resolve_window_id(window_id);
        let (moved, should_refresh) = {
            let mut st = self.state.write();
            let prefs_snap = st.prefs.clone();
            let Some(win) = st.windows.iter_mut().find(|w| w.window_id == wid) else {
                return false;
            };
            let Some(prev) = win.back_stack.pop() else {
                return false;
            };
            let prev_ids = win.back_id_stacks.pop().unwrap_or_default();
            win.forward_stack.push(win.current_path.clone());
            win.forward_id_stacks.push(win.dir_id_stack.clone());
            win.current_path = prev;
            win.dir_id_stack = prev_ids;
            win.search_query.clear();
            win.clear_error();
            let cache_res = self.apply_cached_dir_to_window_locked(win, &prefs_snap);
            if cache_res == CacheApplyResult::Miss {
                win.raw_entries.clear();
                win.entries.clear();
            }
            (true, cache_res != CacheApplyResult::Fresh)
        };
        if moved {
            self.persist_windows_locked_safe();
            self.emit_fm_state_event("navigated_back");
            if should_refresh {
                let eng = Arc::clone(self);
                self.runtime.spawn(async move {
                    eng.refresh_window_with_options_async(&wid, false).await;
                });
            }
        }
        moved
    }

    pub fn navigate_forward(self: &Arc<Self>, window_id: &str) -> bool {
        let wid = self.resolve_window_id(window_id);
        let (moved, should_refresh) = {
            let mut st = self.state.write();
            let prefs_snap = st.prefs.clone();
            let Some(win) = st.windows.iter_mut().find(|w| w.window_id == wid) else {
                return false;
            };
            let Some(next) = win.forward_stack.pop() else {
                return false;
            };
            let next_ids = win.forward_id_stacks.pop().unwrap_or_default();
            win.back_stack.push(win.current_path.clone());
            win.back_id_stacks.push(win.dir_id_stack.clone());
            win.current_path = next;
            win.dir_id_stack = next_ids;
            win.search_query.clear();
            win.clear_error();
            let cache_res = self.apply_cached_dir_to_window_locked(win, &prefs_snap);
            if cache_res == CacheApplyResult::Miss {
                win.raw_entries.clear();
                win.entries.clear();
            }
            (true, cache_res != CacheApplyResult::Fresh)
        };
        if moved {
            self.persist_windows_locked_safe();
            self.emit_fm_state_event("navigated_forward");
            if should_refresh {
                let eng = Arc::clone(self);
                self.runtime.spawn(async move {
                    eng.refresh_window_with_options_async(&wid, false).await;
                });
            }
        }
        moved
    }

    pub fn refresh_window(self: &Arc<Self>, window_id: &str) {
        let wid = self.resolve_window_id(window_id);
        {
            let mut st = self.state.write();
            if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == wid) {
                if !win.needs_account_setup {
                    // Preserve currently visible entries (never flash blank on manual refresh)
                    win.is_loading = true;
                    win.is_revalidating = false;
                    win.clear_error();
                }
            }
        }
        self.emit_fm_state_event("refresh_requested");
        let eng = Arc::clone(self);
        self.runtime.spawn(async move {
            eng.refresh_window_with_options_async(&wid, true).await;
        });
    }

    pub async fn refresh_window_async(self: &Arc<Self>, window_id: &str) {
        self.refresh_window_with_options_async(window_id, false)
            .await;
    }

    pub async fn refresh_window_with_options_async(
        self: &Arc<Self>,
        window_id: &str,
        force_bypass_cache: bool,
    ) {
        let (
            provider_type,
            account_name,
            current_path,
            cache_path,
            folder_id_hint,
            search_query,
            expected_gen,
        ) = {
            let mut st = self.state.write();
            let prefs_snap = st.prefs.clone();
            let Some(win) = st.windows.iter_mut().find(|w| w.window_id == window_id) else {
                return;
            };
            if win.needs_account_setup {
                win.is_loading = false;
                win.is_revalidating = false;
                win.load_seq = win.load_seq.saturating_add(1);
                bump_state_version();
                return;
            }
            let eff_cache_path = win.effective_cache_path();

            // 150ms per-window stale-cache debounce guard when `force_bypass_cache == false`:
            // avoids double cache-hit hydration & duplicate logging when `select_account` /
            // `navigate_to` already hydrated the window milliseconds earlier.
            let recent_same_cache_hit = !force_bypass_cache
                && win.search_query.trim().is_empty()
                && self
                    .recent_cache_hits
                    .read()
                    .get(window_id)
                    .map(|(a, p, ts)| {
                        a == &win.account_name
                            && p == &eff_cache_path
                            && ts.elapsed().as_millis() < STALE_CACHE_HIT_DEBOUNCE_MS
                    })
                    .unwrap_or(false);

            if recent_same_cache_hit {
                let cache_key = Self::normalize_cache_key(
                    &win.provider_type,
                    &win.account_name,
                    &eff_cache_path,
                );
                if self.in_flight_lists.read().contains_key(&cache_key) {
                    return;
                }
            }

            win.load_gen = win.load_gen.saturating_add(1);
            let gen = win.load_gen;
            win.clear_error();

            if force_bypass_cache {
                // Keep existing visible entries while explicitly refreshing
                win.is_loading = true;
                win.is_revalidating = false;
            } else if win.search_query.trim().is_empty() {
                if recent_same_cache_hit && !win.raw_entries.is_empty() {
                    win.is_loading = false;
                    win.is_revalidating = true;
                } else {
                    let cache_res = self.apply_cached_dir_to_window_locked(win, &prefs_snap);
                    if cache_res == CacheApplyResult::Fresh {
                        win.load_seq = win.load_seq.saturating_add(1);
                        bump_state_version();
                        return;
                    }
                }
            } else {
                win.is_loading = true;
                win.is_revalidating = false;
            }

            let folder_hint = win.active_folder_id().map(|s| s.to_string());
            (
                win.provider_type.clone(),
                win.account_name.clone(),
                win.current_path.clone(),
                eff_cache_path,
                folder_hint,
                win.search_query.clone(),
                gen,
            )
        };

        let mut guard = LoadingGuard {
            state: Arc::clone(&self.state),
            window_id: window_id.to_string(),
            expected_gen,
            committed: false,
        };

        self.emit_fm_state_event("loading");

        let remote_target = if provider_type == LOCAL_PROVIDER_ID {
            LOCAL_ACCOUNT_NAME.to_string()
        } else {
            account_name.clone()
        };

        let is_drive_fast =
            is_google_drive_provider(&provider_type) && search_query.trim().is_empty();
        let timeout_secs = if is_drive_fast {
            GDRIVE_FAST_LIST_TIMEOUT_SECS
        } else {
            CLOUD_LIST_TIMEOUT_SECS
        };

        let started = Instant::now();

        // Coalesce concurrent listings for the same (account, cache_path) onto a single leader,
        // while NEVER letting an explicit pull-to-refresh coalesce onto a stalled leader (>3s old).
        let (list_res, retries) = if search_query.trim().is_empty() {
            enum CoalesceSlot {
                Leader(
                    tokio::sync::watch::Sender<Option<InFlightListOutcome>>,
                    InFlightListCleanup,
                ),
                Follower(InFlightListRx),
            }

            let cache_key = Self::normalize_cache_key(&provider_type, &account_name, &cache_path);
            let slot = {
                let mut inflight = self.in_flight_lists.write();
                let reusable_rx = inflight.get(&cache_key).and_then(|entry| {
                    let is_stalled_for_force = force_bypass_cache
                        && entry.started_at.elapsed()
                            >= Duration::from_secs(IN_FLIGHT_STALE_FORCE_BYPASS_SECS);
                    if is_stalled_for_force {
                        None
                    } else {
                        Some(entry.rx.clone())
                    }
                });

                if let Some(rx) = reusable_rx {
                    CoalesceSlot::Follower(rx)
                } else {
                    let entry_id = self
                        .in_flight_id_seq
                        .fetch_add(1, AtomicOrdering::AcqRel)
                        .wrapping_add(1);
                    let (tx, rx) = tokio::sync::watch::channel(None);
                    inflight.insert(
                        cache_key.clone(),
                        InFlightListEntry {
                            id: entry_id,
                            started_at: Instant::now(),
                            rx,
                        },
                    );
                    CoalesceSlot::Leader(
                        tx,
                        InFlightListCleanup {
                            map: Arc::clone(&self.in_flight_lists),
                            key: cache_key,
                            id: entry_id,
                        },
                    )
                }
            };

            match slot {
                CoalesceSlot::Leader(tx, _cleanup) => {
                    let outcome = match tokio::time::timeout(
                        Duration::from_secs(timeout_secs),
                        self.execute_list_with_backoff(
                            window_id,
                            &provider_type,
                            &account_name,
                            &remote_target,
                            &current_path,
                            folder_id_hint.as_deref(),
                            &search_query,
                        ),
                    )
                    .await
                    {
                        Ok(r) => r,
                        Err(_) => (
                            Err(format!(
                                "Directory load timed out after {}s. Tap Retry.",
                                timeout_secs
                            )),
                            0,
                        ),
                    };
                    let _ = tx.send(Some(outcome.clone()));
                    outcome
                }
                CoalesceSlot::Follower(mut rx) => {
                    match tokio::time::timeout(
                        Duration::from_secs(timeout_secs),
                        rx.wait_for(|opt| opt.is_some()),
                    )
                    .await
                    {
                        Ok(Ok(val)) => val.clone().unwrap_or_else(|| {
                            (Err("Coalesced directory load failed.".to_string()), 0)
                        }),
                        Ok(Err(_)) => {
                            (Err("Coalesced directory load cancelled.".to_string()), 0)
                        }
                        Err(_) => (
                            Err(format!(
                                "Directory load timed out after {}s. Tap Retry.",
                                timeout_secs
                            )),
                            0,
                        ),
                    }
                }
            }
        } else {
            match tokio::time::timeout(
                Duration::from_secs(timeout_secs),
                self.execute_list_with_backoff(
                    window_id,
                    &provider_type,
                    &account_name,
                    &remote_target,
                    &current_path,
                    folder_id_hint.as_deref(),
                    &search_query,
                ),
            )
            .await
            {
                Ok(res) => res,
                Err(_) => (
                    Err(format!(
                        "Directory load timed out after {}s. Tap Retry.",
                        timeout_secs
                    )),
                    0,
                ),
            }
        };

        let elapsed_ms = started.elapsed().as_millis() as u64;
        self.finish_refresh_window(
            window_id,
            expected_gen,
            &provider_type,
            &account_name,
            &remote_target,
            &current_path,
            &cache_path,
            &search_query,
            list_res,
            retries,
            elapsed_ms,
            &mut guard,
        )
        .await;
    }

    #[allow(clippy::too_many_arguments)]
    async fn finish_refresh_window(
        self: &Arc<Self>,
        window_id: &str,
        expected_gen: u64,
        provider_type: &str,
        account_name: &str,
        remote_target: &str,
        current_path: &str,
        cache_path: &str,
        search_query: &str,
        list_res: Result<Vec<FileEntry>, String>,
        retries: u32,
        elapsed_ms: u64,
        guard: &mut LoadingGuard,
    ) {
        let list_succeeded = list_res.is_ok();
        let cloud_rpc_succeeded = provider_type != LOCAL_PROVIDER_ID && list_succeeded;
        if let Ok(ref raw) = list_res {
            if search_query.trim().is_empty() {
                // Re-read effective cache path in case path-to-folder-id resolved `dir_id_stack`
                let latest_cache_path = self
                    .state
                    .read()
                    .windows
                    .iter()
                    .find(|w| w.window_id == window_id && w.current_path == current_path)
                    .map(|w| w.effective_cache_path())
                    .unwrap_or_else(|| cache_path.to_string());
                self.store_dir_cache(provider_type, account_name, &latest_cache_path, raw);
            }
        }

        let mut hit_rate_limit = false;
        {
            let mut st = self.state.write();
            let prefs = st.prefs.clone();
            if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == window_id) {
                if win.load_gen == expected_gen
                    && win.provider_type == provider_type
                    && win.account_name == account_name
                    && win.current_path == current_path
                {
                    win.is_loading = false;
                    win.is_revalidating = false;
                    win.load_seq = win.load_seq.saturating_add(1);
                    match list_res {
                        Ok(raw) => {
                            let item_count = raw.len();
                            win.entries =
                                apply_sort_and_filter(&raw, &prefs, &win.search_query);
                            win.raw_entries = raw;
                            win.clear_error();
                            if provider_type != LOCAL_PROVIDER_ID {
                                log::info!(
                                    "PutAirRclone: list_ok window={} account={} path={} items={} elapsed_ms={} retries={}",
                                    window_id,
                                    account_name,
                                    current_path,
                                    item_count,
                                    elapsed_ms,
                                    retries
                                );
                            }
                        }
                        Err(e) => {
                            let classified = classify_fm_error(provider_type, &e);
                            hit_rate_limit = classified.is_rate_limit;
                            if provider_type != LOCAL_PROVIDER_ID {
                                log::warn!(
                                    "PutAirRclone: list_err window={} account={} path={} code={} elapsed_ms={} retries={} msg={}",
                                    window_id,
                                    account_name,
                                    current_path,
                                    classified.code,
                                    elapsed_ms,
                                    retries,
                                    classified.message
                                );
                            }
                            win.error_code = classified.code;
                            win.error_message = classified.message;
                            win.error_can_configure_client_id =
                                classified.can_configure_client_id;
                        }
                    }
                } else if provider_type != LOCAL_PROVIDER_ID {
                    match &list_res {
                        Ok(raw) => {
                            log::info!(
                                "PutAirRclone: list_ok window={} account={} path={} items={} elapsed_ms={} retries={} superseded=true",
                                window_id,
                                account_name,
                                current_path,
                                raw.len(),
                                elapsed_ms,
                                retries
                            );
                        }
                        Err(e) => {
                            let classified = classify_fm_error(provider_type, e);
                            hit_rate_limit = classified.is_rate_limit;
                            log::warn!(
                                "PutAirRclone: list_err window={} account={} path={} code={} elapsed_ms={} retries={} superseded=true msg={}",
                                window_id,
                                account_name,
                                current_path,
                                classified.code,
                                elapsed_ms,
                                retries,
                                classified.message
                            );
                        }
                    }
                }
            }
        }

        if hit_rate_limit && provider_type != LOCAL_PROVIDER_ID {
            self.rate_limit_until_ms.write().insert(
                remote_target.to_string(),
                HistoryDb::now_ms() + QUOTA_RATE_LIMIT_COOLDOWN_MS,
            );
        }

        guard.committed = true;
        self.emit_fm_state_event("entries_loaded");

        // Strictly skip quota refresh whenever `list` failed or hit rate-limit cooldown
        if list_succeeded && !hit_rate_limit {
            self.spawn_quota_refresh_if_needed(
                window_id,
                provider_type,
                remote_target,
                current_path,
                false,
            );
        }

        // Persist refreshed OAuth2 access/refresh tokens asynchronously whenever rclone's
        // live config changed after a successful cloud RPC (non-Drive fast-path handles its own).
        if cloud_rpc_succeeded && !is_google_drive_provider(provider_type) {
            let eng = Arc::clone(self);
            self.runtime.spawn(async move {
                eng.persist_rclone_config_and_vault_async(false).await;
            });
        }
    }

    pub fn set_search_query(
        self: &Arc<Self>,
        window_id: &str,
        query: &str,
        deep_remote_search: bool,
    ) {
        let wid = self.resolve_window_id(window_id);
        let q = query.trim().to_string();
        {
            let mut st = self.state.write();
            let prefs = st.prefs.clone();
            if let Some(win) = st.windows.iter_mut().find(|w| w.window_id == wid) {
                win.search_query = q.clone();
                if !deep_remote_search {
                    win.entries = apply_sort_and_filter(&win.raw_entries, &prefs, &q);
                } else {
                    win.is_loading = true;
                }
            }
        }
        self.emit_fm_state_event("search_updated");

        if deep_remote_search || q.is_empty() {
            let eng = Arc::clone(self);
            self.runtime.spawn(async move {
                eng.refresh_window_async(&wid).await;
            });
        }
    }

    pub fn update_view_prefs(
        self: &Arc<Self>,
        view_layout: Option<&str>,
        sort_field: Option<&str>,
        sort_asc: Option<bool>,
        folders_first: Option<bool>,
        show_hidden: Option<bool>,
    ) -> FmPrefs {
        let updated = {
            let mut st = self.state.write();
            if let Some(vl) = view_layout {
                st.prefs.view_layout = sanitize_view_layout(vl).to_string();
            }
            if let Some(sf) = sort_field {
                st.prefs.sort_field = sanitize_sort_field(sf).to_string();
            }
            if let Some(asc) = sort_asc {
                st.prefs.sort_asc = asc;
            }
            if let Some(ff) = folders_first {
                st.prefs.folders_first = ff;
            }
            if let Some(sh) = show_hidden {
                st.prefs.show_hidden = sh;
            }
            st.prefs.updated_at_ms = HistoryDb::now_ms();
            let prefs_snap = st.prefs.clone();
            let _ = self.db.save_prefs(&prefs_snap);

            for win in &mut st.windows {
                win.entries =
                    apply_sort_and_filter(&win.raw_entries, &prefs_snap, &win.search_query);
            }
            prefs_snap
        };

        self.emit_fm_state_event("prefs_updated");
        updated
    }

    // -------------------------------------------------------------------------
    // File Operations (mkdir, rename, delete, share link, properties, trash)
    // -------------------------------------------------------------------------

    pub async fn mkdir_in_window(
        self: &Arc<Self>,
        window_id: &str,
        folder_name: &str,
    ) -> Result<(), String> {
        let wid = self.resolve_window_id(window_id);
        let clean_name = folder_name.trim().trim_matches('/');
        if clean_name.is_empty() {
            return Err("Folder name cannot be empty".to_string());
        }
        let (provider_type, remote, cur_dir, cache_dir_key, target_path) = {
            let st = self.state.read();
            let Some(win) = st.windows.iter().find(|w| w.window_id == wid) else {
                return Err("Window not found".to_string());
            };
            let rem = if win.provider_type == LOCAL_PROVIDER_ID {
                LOCAL_ACCOUNT_NAME.to_string()
            } else {
                win.account_name.clone()
            };
            let path = join_child_path(&win.provider_type, &win.current_path, clean_name);
            (
                win.provider_type.clone(),
                rem,
                win.current_path.clone(),
                win.effective_cache_path(),
                path,
            )
        };

        rclone_bridge::mkdir(&remote, &target_path).await?;
        self.invalidate_dir_cache(&provider_type, &remote, &cur_dir);
        if cache_dir_key != cur_dir {
            self.invalidate_dir_cache(&provider_type, &remote, &cache_dir_key);
        }
        self.refresh_window_with_options_async(&wid, true).await;
        Ok(())
    }

    pub async fn rename_in_window(
        self: &Arc<Self>,
        window_id: &str,
        old_path: &str,
        new_name: &str,
        is_dir: bool,
    ) -> Result<(), String> {
        let wid = self.resolve_window_id(window_id);
        let clean_new = new_name.trim().trim_matches('/');
        if clean_new.is_empty() {
            return Err("New name cannot be empty".to_string());
        }
        let (provider_type, remote, parent_dir, cache_dir_key, new_path) = {
            let st = self.state.read();
            let Some(win) = st.windows.iter().find(|w| w.window_id == wid) else {
                return Err("Window not found".to_string());
            };
            let rem = if win.provider_type == LOCAL_PROVIDER_ID {
                LOCAL_ACCOUNT_NAME.to_string()
            } else {
                win.account_name.clone()
            };
            let parent = compute_parent_path(&win.provider_type, old_path)
                .unwrap_or_else(|| win.current_path.clone());
            let target = join_child_path(&win.provider_type, &parent, clean_new);
            (
                win.provider_type.clone(),
                rem,
                parent,
                win.effective_cache_path(),
                target,
            )
        };

        rclone_bridge::rename_entry(&remote, old_path, &new_path, is_dir).await?;
        self.invalidate_dir_cache(&provider_type, &remote, &parent_dir);
        if cache_dir_key != parent_dir {
            self.invalidate_dir_cache(&provider_type, &remote, &cache_dir_key);
        }
        if is_dir {
            self.invalidate_dir_cache(&provider_type, &remote, old_path);
        }
        self.refresh_window_with_options_async(&wid, true).await;
        Ok(())
    }

    pub async fn delete_in_window(
        self: &Arc<Self>,
        window_id: &str,
        entries: Vec<(String, bool)>,
    ) -> Result<usize, String> {
        let wid = self.resolve_window_id(window_id);
        if entries.is_empty() {
            return Ok(0);
        }
        let (provider_type, remote, cur_dir, cache_dir_key) = {
            let st = self.state.read();
            let Some(win) = st.windows.iter().find(|w| w.window_id == wid) else {
                return Err("Window not found".to_string());
            };
            let rem = if win.provider_type == LOCAL_PROVIDER_ID {
                LOCAL_ACCOUNT_NAME.to_string()
            } else {
                win.account_name.clone()
            };
            (
                win.provider_type.clone(),
                rem,
                win.current_path.clone(),
                win.effective_cache_path(),
            )
        };

        let count = rclone_bridge::delete_entries(&remote, &entries).await?;
        self.invalidate_dir_cache(&provider_type, &remote, &cur_dir);
        if cache_dir_key != cur_dir {
            self.invalidate_dir_cache(&provider_type, &remote, &cache_dir_key);
        }
        for (p, is_dir) in &entries {
            if *is_dir {
                self.invalidate_dir_cache(&provider_type, &remote, p);
            }
        }
        self.refresh_window_with_options_async(&wid, true).await;
        Ok(count)
    }

    pub async fn public_link_in_window(
        self: &Arc<Self>,
        window_id: &str,
        path: &str,
    ) -> Result<String, String> {
        let wid = self.resolve_window_id(window_id);
        let remote = {
            let st = self.state.read();
            let Some(win) = st.windows.iter().find(|w| w.window_id == wid) else {
                return Err("Window not found".to_string());
            };
            if win.provider_type == LOCAL_PROVIDER_ID {
                LOCAL_ACCOUNT_NAME.to_string()
            } else {
                win.account_name.clone()
            }
        };
        rclone_bridge::public_link(&remote, path).await
    }

    pub async fn empty_trash_in_window(self: &Arc<Self>, window_id: &str) -> Result<(), String> {
        let wid = self.resolve_window_id(window_id);
        let (provider_type, remote, cur_dir) = {
            let st = self.state.read();
            let Some(win) = st.windows.iter().find(|w| w.window_id == wid) else {
                return Err("Window not found".to_string());
            };
            let rem = if win.provider_type == LOCAL_PROVIDER_ID {
                LOCAL_ACCOUNT_NAME.to_string()
            } else {
                win.account_name.clone()
            };
            (win.provider_type.clone(), rem, win.current_path.clone())
        };
        rclone_bridge::empty_trash(&remote).await?;
        self.invalidate_dir_cache(&provider_type, &remote, &cur_dir);
        self.quota_cache.write().remove(&remote);
        self.refresh_window_with_options_async(&wid, true).await;
        Ok(())
    }

    pub async fn fetch_properties_in_window(
        self: &Arc<Self>,
        window_id: &str,
        path: &str,
        is_dir: bool,
    ) -> Result<EntryProperties, String> {
        let wid = self.resolve_window_id(window_id);
        let remote = {
            let st = self.state.read();
            let Some(win) = st.windows.iter().find(|w| w.window_id == wid) else {
                return Err("Window not found".to_string());
            };
            if win.provider_type == LOCAL_PROVIDER_ID {
                LOCAL_ACCOUNT_NAME.to_string()
            } else {
                win.account_name.clone()
            }
        };
        rclone_bridge::fetch_entry_properties(&remote, path, is_dir).await
    }

    // -------------------------------------------------------------------------
    // Async Transfers (Upload, Download, Copy/Move Within or Across Windows/Clouds)
    // -------------------------------------------------------------------------

    #[allow(clippy::too_many_arguments)]
    pub async fn start_transfer(
        self: &Arc<Self>,
        src_provider_type: &str,
        src_account: &str,
        src_path: &str,
        dst_provider_type: &str,
        dst_account: &str,
        dst_path: &str,
        display_name: &str,
        is_dir: bool,
        is_move: bool,
        total_bytes_hint: u64,
    ) -> Result<FmTransferRecord, String> {
        let src_is_local = src_provider_type == LOCAL_PROVIDER_ID;
        let dst_is_local = dst_provider_type == LOCAL_PROVIDER_ID;
        let operation = if src_is_local && !dst_is_local {
            "upload"
        } else if !src_is_local && dst_is_local {
            "download"
        } else if is_move {
            "move"
        } else {
            "copy"
        };

        let transfer_id = format!("fmt_{}", Uuid::new_v4());
        let stats_group = format!("fm/{}", transfer_id);
        let src_remote = if src_is_local {
            LOCAL_ACCOUNT_NAME
        } else {
            src_account
        };
        let dst_remote = if dst_is_local {
            LOCAL_ACCOUNT_NAME
        } else {
            dst_account
        };

        let (job_id, group_name) = rclone_bridge::copy_or_move(
            src_remote,
            src_path,
            dst_remote,
            dst_path,
            is_dir,
            is_move,
            Some(&stats_group),
        )
        .await?;

        let now = HistoryDb::now_ms();
        let rec = FmTransferRecord {
            id: transfer_id,
            job_id,
            stats_group: group_name,
            operation: operation.to_string(),
            src_provider_type: src_provider_type.to_string(),
            src_account: src_account.to_string(),
            src_path: src_path.to_string(),
            dst_provider_type: dst_provider_type.to_string(),
            dst_account: dst_account.to_string(),
            dst_path: dst_path.to_string(),
            display_name: if display_name.trim().is_empty() {
                src_path.rsplit('/').next().unwrap_or(src_path).to_string()
            } else {
                display_name.trim().to_string()
            },
            is_dir,
            status: "ACTIVE".to_string(),
            bytes_transferred: 0,
            total_bytes: total_bytes_hint,
            speed_bps: 0,
            eta_seconds: 0,
            error_message: String::new(),
            created_at_ms: now,
            updated_at_ms: now,
        };

        let _ = self.db.upsert_transfer(&rec);
        {
            let mut st = self.state.write();
            st.transfers.insert(0, rec.clone());
            if st.transfers.len() > 200 {
                st.transfers.truncate(200);
            }
        }

        self.sync_active_transfer_telemetry();
        self.emit_fm_state_event("transfer_started");
        self.ensure_transfer_watcher();

        Ok(rec)
    }

    /// Uploads local files/folders into the target window's active cloud directory.
    pub async fn upload_local_paths_to_window(
        self: &Arc<Self>,
        dst_window_id: &str,
        local_items: Vec<TransferItemSpec>,
    ) -> Result<Vec<FmTransferRecord>, String> {
        let wid = self.resolve_window_id(dst_window_id);
        let (dst_provider, dst_account, dst_dir) = {
            let st = self.state.read();
            let Some(win) = st.windows.iter().find(|w| w.window_id == wid) else {
                return Err("Destination window not found".to_string());
            };
            if win.needs_account_setup {
                return Err("Please configure an account for this cloud provider first".to_string());
            }
            (
                win.provider_type.clone(),
                win.account_name.clone(),
                win.current_path.clone(),
            )
        };

        let mut started = Vec::new();
        for item in local_items {
            let name = if item.name.trim().is_empty() {
                item.path
                    .rsplit('/')
                    .next()
                    .unwrap_or(&item.path)
                    .to_string()
            } else {
                item.name.clone()
            };
            let dst_path = join_child_path(&dst_provider, &dst_dir, &name);
            let rec = self
                .start_transfer(
                    LOCAL_PROVIDER_ID,
                    LOCAL_ACCOUNT_NAME,
                    &item.path,
                    &dst_provider,
                    &dst_account,
                    &dst_path,
                    &name,
                    item.is_dir,
                    false,
                    item.size,
                )
                .await?;
            started.push(rec);
        }
        Ok(started)
    }

    /// Downloads cloud files/folders from the source window to a local directory.
    pub async fn download_from_window_to_local(
        self: &Arc<Self>,
        src_window_id: &str,
        items: Vec<TransferItemSpec>,
        local_dst_dir: &str,
    ) -> Result<Vec<FmTransferRecord>, String> {
        let wid = self.resolve_window_id(src_window_id);
        let (src_provider, src_account) = {
            let st = self.state.read();
            let Some(win) = st.windows.iter().find(|w| w.window_id == wid) else {
                return Err("Source window not found".to_string());
            };
            (win.provider_type.clone(), win.account_name.clone())
        };
        let target_dir = if local_dst_dir.trim().is_empty() {
            format!("{}/Download", DEFAULT_LOCAL_ROOT)
        } else {
            local_dst_dir.trim().to_string()
        };
        let _ = rclone_bridge::local_mkdir(&target_dir).await;

        let mut started = Vec::new();
        for item in items {
            let name = if item.name.trim().is_empty() {
                item.path
                    .rsplit('/')
                    .next()
                    .unwrap_or(&item.path)
                    .to_string()
            } else {
                item.name.clone()
            };
            let dst_path = join_child_path(LOCAL_PROVIDER_ID, &target_dir, &name);
            let rec = self
                .start_transfer(
                    &src_provider,
                    &src_account,
                    &item.path,
                    LOCAL_PROVIDER_ID,
                    LOCAL_ACCOUNT_NAME,
                    &dst_path,
                    &name,
                    item.is_dir,
                    false,
                    item.size,
                )
                .await?;
            started.push(rec);
        }
        Ok(started)
    }

    /// Copies or moves items from one open window (or account/provider) into another open window's
    /// active directory — works for Local<->Cloud, Same-Provider Multi-Account, and Cross-Cloud.
    pub async fn transfer_between_windows(
        self: &Arc<Self>,
        src_window_id: &str,
        dst_window_id: &str,
        items: Vec<TransferItemSpec>,
        is_move: bool,
    ) -> Result<Vec<FmTransferRecord>, String> {
        let src_wid = self.resolve_window_id(src_window_id);
        let dst_wid = self.resolve_window_id(dst_window_id);

        let (src_provider, src_account, dst_provider, dst_account, dst_dir) = {
            let st = self.state.read();
            let Some(sw) = st.windows.iter().find(|w| w.window_id == src_wid) else {
                return Err("Source window not found".to_string());
            };
            let Some(dw) = st.windows.iter().find(|w| w.window_id == dst_wid) else {
                return Err("Destination window not found".to_string());
            };
            if sw.needs_account_setup || dw.needs_account_setup {
                return Err("Both source and destination accounts must be configured".to_string());
            }
            (
                sw.provider_type.clone(),
                sw.account_name.clone(),
                dw.provider_type.clone(),
                dw.account_name.clone(),
                dw.current_path.clone(),
            )
        };

        let mut started = Vec::new();
        for item in items {
            let name = if item.name.trim().is_empty() {
                item.path
                    .rsplit('/')
                    .next()
                    .unwrap_or(&item.path)
                    .to_string()
            } else {
                item.name.clone()
            };
            let dst_path = join_child_path(&dst_provider, &dst_dir, &name);
            let rec = self
                .start_transfer(
                    &src_provider,
                    &src_account,
                    &item.path,
                    &dst_provider,
                    &dst_account,
                    &dst_path,
                    &name,
                    item.is_dir,
                    is_move,
                    item.size,
                )
                .await?;
            started.push(rec);
        }
        Ok(started)
    }

    /// Coarse-grained FFI transfer launcher supporting `"upload"`, `"download"`, `"copy"`, and `"move"`.
    /// Accepts `src_paths_json` as either a JSON array of path strings or a JSON array of
    /// `{path, name, isDir, size}` objects, and returns `{ok, jobId, transferIds, error}` JSON.
    pub async fn start_transfer_from_ffi(
        self: &Arc<Self>,
        mode: &str,
        src_remote: &str,
        src_paths_json: &str,
        dst_remote: &str,
        dst_dir_path: &str,
    ) -> Value {
        let mode_lower = mode.trim().to_ascii_lowercase();
        let is_move = mode_lower == "move";
        if !matches!(mode_lower.as_str(), "upload" | "download" | "copy" | "move") {
            return json!({
                "ok": false,
                "jobId": "",
                "error": format!("Unsupported transfer mode: {}", mode)
            });
        }

        let raw_val: Value = match serde_json::from_str(src_paths_json) {
            Ok(v) => v,
            Err(e) => {
                return json!({
                    "ok": false,
                    "jobId": "",
                    "error": format!("Invalid srcPathsJson: {}", e)
                });
            }
        };

        let Some(arr) = raw_val.as_array() else {
            return json!({
                "ok": false,
                "jobId": "",
                "error": "srcPathsJson must be a JSON array"
            });
        };

        if arr.is_empty() {
            return json!({
                "ok": false,
                "jobId": "",
                "error": "No source paths selected"
            });
        }

        let (src_provider, src_account) = self.resolve_provider_and_account(src_remote);
        let (dst_provider, dst_account) = self.resolve_provider_and_account(dst_remote);

        let target_dst_dir = if dst_provider == LOCAL_PROVIDER_ID {
            let d = dst_dir_path.trim();
            if d.is_empty() {
                format!("{}/Download", DEFAULT_LOCAL_ROOT)
            } else {
                d.to_string()
            }
        } else {
            dst_dir_path.trim().to_string()
        };

        if dst_provider == LOCAL_PROVIDER_ID {
            let _ = rclone_bridge::local_mkdir(&target_dst_dir).await;
        }

        let mut transfer_ids = Vec::with_capacity(arr.len());
        let mut first_job_id = String::new();

        for item in arr {
            let (src_path, explicit_name, is_dir, size_hint) = if let Some(s) = item.as_str() {
                let p = s.trim().to_string();
                let guess_dir = if src_provider == LOCAL_PROVIDER_ID {
                    std::fs::metadata(&p).map(|m| m.is_dir()).unwrap_or(false)
                } else {
                    false
                };
                let guess_size = if src_provider == LOCAL_PROVIDER_ID && !guess_dir {
                    std::fs::metadata(&p).map(|m| m.len()).unwrap_or(0)
                } else {
                    0
                };
                (p, String::new(), guess_dir, guess_size)
            } else if let Some(obj) = item.as_object() {
                let p = obj
                    .get("path")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let n = obj
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let d = obj
                    .get("isDir")
                    .or_else(|| obj.get("is_dir"))
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false);
                let sz = obj
                    .get("size")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(0);
                (p, n, d, sz)
            } else {
                continue;
            };

            if src_path.is_empty() {
                continue;
            }
            let file_name = if !explicit_name.is_empty() {
                explicit_name
            } else {
                src_path
                    .trim_end_matches('/')
                    .rsplit('/')
                    .next()
                    .unwrap_or(&src_path)
                    .to_string()
            };
            let dst_path = join_child_path(&dst_provider, &target_dst_dir, &file_name);

            match self
                .start_transfer(
                    &src_provider,
                    &src_account,
                    &src_path,
                    &dst_provider,
                    &dst_account,
                    &dst_path,
                    &file_name,
                    is_dir,
                    is_move,
                    size_hint,
                )
                .await
            {
                Ok(rec) => {
                    if first_job_id.is_empty() {
                        first_job_id = rec.id.clone();
                    }
                    transfer_ids.push(rec.id);
                }
                Err(e) => {
                    return json!({
                        "ok": false,
                        "jobId": first_job_id,
                        "transferIds": transfer_ids,
                        "error": e
                    });
                }
            }
        }

        if transfer_ids.is_empty() {
            json!({
                "ok": false,
                "jobId": "",
                "error": "No valid transfer entries found"
            })
        } else {
            json!({
                "ok": true,
                "jobId": first_job_id,
                "transferIds": transfer_ids,
                "error": ""
            })
        }
    }

    fn resolve_provider_and_account(&self, remote_or_account: &str) -> (String, String) {
        let trimmed = remote_or_account.trim().trim_end_matches(':');
        if rclone_bridge::is_local_remote(trimmed) {
            return (LOCAL_PROVIDER_ID.to_string(), LOCAL_ACCOUNT_NAME.to_string());
        }
        let st = self.state.read();
        if let Some(acct) = st.accounts.iter().find(|a| a.name == trimmed) {
            return (acct.provider_type.clone(), acct.name.clone());
        }
        // Fallback if account exists in rclone.conf before catalog finishes refreshing
        (trimmed.to_string(), trimmed.to_string())
    }

    pub async fn cancel_transfer(self: &Arc<Self>, transfer_id_or_job: &str) -> bool {
        let needle = transfer_id_or_job.trim();
        if needle.is_empty() {
            return false;
        }
        let parsed_job_num = needle.parse::<u64>().ok();
        let job_id_opt = {
            let mut st = self.state.write();
            let mut jid = None;
            if let Some(tr) = st.transfers.iter_mut().find(|t| {
                t.id == needle || (parsed_job_num.is_some() && Some(t.job_id) == parsed_job_num)
            }) {
                jid = Some(tr.job_id);
                tr.status = "CANCELLED".to_string();
                tr.speed_bps = 0;
                tr.eta_seconds = 0;
                tr.updated_at_ms = HistoryDb::now_ms();
                let _ = self.db.upsert_transfer(tr);
            }
            jid
        };

        if let Some(jid) = job_id_opt {
            let _ = rclone_bridge::stop_job(jid).await;
            self.sync_active_transfer_telemetry();
            self.emit_fm_state_event("transfer_cancelled");
            true
        } else {
            false
        }
    }

    pub fn clear_finished_transfers(&self) {
        let _ = self.db.clear_finished_transfers();
        {
            let mut st = self.state.write();
            st.transfers.retain(|t| t.status == "ACTIVE");
        }
        self.sync_active_transfer_telemetry();
        self.emit_fm_state_event("transfers_cleared");
    }

    /// Lock-free O(1) active File Manager transfer count.
    pub fn active_transfer_count(&self) -> u32 {
        self.active_count_atomic.load(AtomicOrdering::Acquire)
    }

    /// Combines active File Manager rclone transfers with active WebView/UploadEngine uploads
    /// so C++20 `telemetry_engine.cpp` and `UploadForegroundService` stay alive with live notifications.
    fn sync_active_transfer_telemetry(&self) {
        let fm_active = self
            .state
            .read()
            .transfers
            .iter()
            .filter(|t| t.status == "ACTIVE")
            .count() as u32;
        self.active_count_atomic
            .store(fm_active, AtomicOrdering::Release);
        let browser_active = self.uploader.get_active_upload_count();
        let combined = browser_active.saturating_add(fm_active);
        (self.telemetry_set_active_flags_cb)(combined, false);
    }

    /// Background Tokio watcher polling active rclone async jobs every 250 ms.
    fn ensure_transfer_watcher(self: &Arc<Self>) {
        if self
            .watcher_running
            .compare_exchange(false, true, AtomicOrdering::AcqRel, AtomicOrdering::Acquire)
            .is_err()
        {
            return;
        }

        let eng = Arc::clone(self);
        self.runtime.spawn(async move {
            loop {
                let active_jobs: Vec<(String, u64, String)> = {
                    let st = eng.state.read();
                    st.transfers
                        .iter()
                        .filter(|t| t.status == "ACTIVE")
                        .map(|t| (t.id.clone(), t.job_id, t.stats_group.clone()))
                        .collect()
                };

                if active_jobs.is_empty() {
                    eng.sync_active_transfer_telemetry();
                    eng.watcher_running.store(false, AtomicOrdering::Release);
                    break;
                }

                let mut any_completed = false;
                let mut affected_accounts: Vec<(String, String, String)> = Vec::new();

                for (tid, job_id, stats_group) in active_jobs {
                    let poll_res =
                        rclone_bridge::poll_job_stats(job_id, Some(&stats_group)).await;
                    let now = HistoryDb::now_ms();
                    let mut st = eng.state.write();
                    if let Some(tr) = st.transfers.iter_mut().find(|t| t.id == tid) {
                        if tr.status != "ACTIVE" {
                            continue;
                        }
                        match poll_res {
                            Ok(stats) => {
                                if stats.total_bytes > 0 {
                                    tr.total_bytes = tr.total_bytes.max(stats.total_bytes);
                                }
                                tr.bytes_transferred = if tr.total_bytes > 0 {
                                    stats.bytes.min(tr.total_bytes)
                                } else {
                                    stats.bytes
                                };
                                tr.speed_bps = stats.speed_bps;
                                tr.eta_seconds = stats.eta_seconds;
                                tr.updated_at_ms = now;

                                if stats.finished {
                                    any_completed = true;
                                    tr.speed_bps = 0;
                                    tr.eta_seconds = 0;
                                    if stats.success && stats.error.is_empty() {
                                        tr.status = "COMPLETED".to_string();
                                        if tr.total_bytes > 0 {
                                            tr.bytes_transferred = tr.total_bytes;
                                        }
                                        *eng.last_completed_name.write() = tr.display_name.clone();
                                        let dst_parent = compute_parent_path(
                                            &tr.dst_provider_type,
                                            &tr.dst_path,
                                        )
                                        .unwrap_or_default();
                                        affected_accounts.push((
                                            tr.dst_provider_type.clone(),
                                            tr.dst_account.clone(),
                                            dst_parent,
                                        ));
                                        if tr.operation == "move" {
                                            let src_parent = compute_parent_path(
                                                &tr.src_provider_type,
                                                &tr.src_path,
                                            )
                                            .unwrap_or_default();
                                            affected_accounts.push((
                                                tr.src_provider_type.clone(),
                                                tr.src_account.clone(),
                                                src_parent,
                                            ));
                                        }
                                    } else {
                                        tr.status = "FAILED".to_string();
                                        tr.error_message = if stats.error.is_empty() {
                                            "Transfer failed".to_string()
                                        } else {
                                            stats.error
                                        };
                                    }
                                }
                                let _ = eng.db.upsert_transfer(tr);
                            }
                            Err(err_msg) => {
                                tr.updated_at_ms = now;
                                tr.error_message = err_msg;
                                tr.status = "FAILED".to_string();
                                tr.speed_bps = 0;
                                tr.eta_seconds = 0;
                                any_completed = true;
                                let _ = eng.db.upsert_transfer(tr);
                            }
                        }
                    }
                }

                eng.sync_active_transfer_telemetry();
                eng.emit_fm_state_event("transfer_progress");

                if any_completed && !affected_accounts.is_empty() {
                    for (pt, ac, parent_dir) in &affected_accounts {
                        eng.invalidate_dir_cache(pt, ac, parent_dir);
                        let remote_key = if pt == LOCAL_PROVIDER_ID {
                            LOCAL_ACCOUNT_NAME
                        } else {
                            ac.as_str()
                        };
                        eng.quota_cache.write().remove(remote_key);
                    }
                    let window_ids_to_refresh: Vec<String> = {
                        let st = eng.state.read();
                        st.windows
                            .iter()
                            .filter(|w| {
                                affected_accounts.iter().any(|(pt, ac, _)| {
                                    w.provider_type == *pt && w.account_name == *ac
                                })
                            })
                            .map(|w| w.window_id.clone())
                            .collect()
                    };
                    for wid in window_ids_to_refresh {
                        eng.refresh_window_with_options_async(&wid, true).await;
                    }
                }

                tokio::time::sleep(Duration::from_millis(250)).await;
            }
        });
    }

    /// Merges active File Manager cloud uploads/downloads/copies/moves into the
    /// foreground notification summary JSON produced by `UploadEngine` so
    /// `UploadForegroundService` displays live progress for both browser and FM transfers.
    pub fn merge_into_notification_summary_json(&self, uploader_summary_json: &str) -> String {
        let fm_last_completed = self.last_completed_name.read().clone();
        let active_fm: Vec<FmTransferRecord> = {
            let st = self.state.read();
            st.transfers
                .iter()
                .filter(|t| t.status == "ACTIVE")
                .cloned()
                .collect()
        };

        let mut base: Value = serde_json::from_str(uploader_summary_json).unwrap_or_else(|_| {
            json!({
                "activeCount": 0u32,
                "title": "put in air",
                "text": "Finishing background transfer…",
                "percent": 0i32,
                "indeterminate": true,
                "lastCompletedName": "",
                "primaryUploadId": ""
            })
        });

        let uploader_active = base
            .get("activeCount")
            .and_then(|v| v.as_u64())
            .unwrap_or(0) as u32;

        if active_fm.is_empty() {
            if uploader_active == 0 && !fm_last_completed.is_empty() {
                let existing_last = base
                    .get("lastCompletedName")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                if existing_last.is_empty() {
                    if let Some(obj) = base.as_object_mut() {
                        obj.insert(
                            "lastCompletedName".to_string(),
                            Value::String(fm_last_completed),
                        );
                    }
                }
            }
            return base.to_string();
        }

        let fm_count = active_fm.len() as u32;
        let combined_count = uploader_active.saturating_add(fm_count);

        let mut fm_bytes: u64 = 0;
        let mut fm_total: u64 = 0;
        let mut fm_speed: u64 = 0;
        for tr in &active_fm {
            fm_bytes = fm_bytes.saturating_add(tr.bytes_transferred);
            fm_total = fm_total.saturating_add(tr.total_bytes.max(tr.bytes_transferred));
            fm_speed = fm_speed.saturating_add(tr.speed_bps);
        }

        if uploader_active > 0 {
            if let Some(obj) = base.as_object_mut() {
                obj.insert("activeCount".to_string(), json!(combined_count));
                let cur_title = obj
                    .get("title")
                    .and_then(|v| v.as_str())
                    .unwrap_or("put in air")
                    .to_string();
                obj.insert(
                    "title".to_string(),
                    Value::String(format!("{} (+{} cloud)", cur_title, fm_count)),
                );
            }
            return base.to_string();
        }

        let primary = active_fm.first();
        let primary_name = primary
            .map(|t| t.display_name.as_str())
            .unwrap_or("Cloud transfer");
        let primary_id = primary.map(|t| t.id.clone()).unwrap_or_default();
        let verb = match primary.map(|t| t.operation.as_str()).unwrap_or("copy") {
            "upload" => "Uploading",
            "download" => "Downloading",
            "move" => "Moving",
            _ => "Transferring",
        };
        let short_name: String = if primary_name.chars().count() > 40 {
            format!("{}…", primary_name.chars().take(39).collect::<String>())
        } else {
            primary_name.to_string()
        };
        let title = if fm_count == 1 {
            format!("{} {}", verb, short_name)
        } else {
            format!("{} {} items — {}", verb, fm_count, short_name)
        };

        let indeterminate = fm_total == 0;
        let percent = if fm_total > 0 {
            ((fm_bytes.saturating_mul(100)) / fm_total).min(100) as i32
        } else {
            0
        };
        let remaining = fm_total.saturating_sub(fm_bytes);
        let eta_sec = if fm_speed > 64 && remaining > 0 {
            (remaining + fm_speed - 1) / fm_speed
        } else {
            0
        };

        let mut parts = Vec::with_capacity(4);
        if !indeterminate {
            parts.push(format!("{}%", percent));
            parts.push(format!(
                "{} / {}",
                format_fm_bytes(fm_bytes),
                format_fm_bytes(fm_total)
            ));
        } else if fm_bytes > 0 {
            parts.push(format!("{} transferred", format_fm_bytes(fm_bytes)));
        } else {
            parts.push("Starting cloud transfer…".to_string());
        }
        if fm_speed > 0 {
            parts.push(format!("{}/s", format_fm_bytes(fm_speed)));
        }
        if eta_sec > 0 {
            parts.push(format!("ETA {}", format_fm_eta(eta_sec)));
        }

        json!({
            "activeCount": combined_count,
            "title": title,
            "text": parts.join(" • "),
            "percent": percent,
            "indeterminate": indeterminate,
            "lastCompletedName": fm_last_completed,
            "primaryUploadId": primary_id
        })
        .to_string()
    }

    // -------------------------------------------------------------------------
    // State Snapshot & Persistence Helpers
    // -------------------------------------------------------------------------

    pub fn get_state_json(&self) -> String {
        let st = self.state.read();
        let active_window = st
            .windows
            .iter()
            .find(|w| w.window_id == st.active_window_id)
            .or_else(|| st.windows.first());

        let active_provider = active_window
            .map(|w| w.provider_type.as_str())
            .unwrap_or(LOCAL_PROVIDER_ID);

        let (active_rclone_type, active_sub_provider) =
            rclone_providers::resolve_provider_shortcut(active_provider);
        let active_provider_display_name =
            rclone_providers::display_name_for_provider(active_provider);
        let provider_account_counts = Self::compute_provider_account_counts_locked(&st);

        let mut seen_all_accts = std::collections::HashSet::with_capacity(st.accounts.len());
        let dedup_all_accounts: Vec<&RemoteAccount> = st
            .accounts
            .iter()
            .filter(|a| seen_all_accts.insert(format!("{}:{}", a.provider_type, a.name)))
            .collect();

        let mut seen_provider_accts = std::collections::HashSet::new();
        let accounts_for_active_provider: Vec<&RemoteAccount> = dedup_all_accounts
            .iter()
            .copied()
            .filter(|a| {
                Self::account_matches_provider(a, active_provider)
                    && seen_provider_accts.insert(a.name.as_str())
            })
            .collect();

        let mut active_entries: Vec<FileEntry> = active_window
            .map(|w| w.entries.clone())
            .unwrap_or_default();
        if active_entries.iter().any(|e| e.unique_key.is_empty()) {
            assign_unique_keys(&mut active_entries);
        }

        let active_quota: QuotaInfo = active_window
            .map(|w| w.quota.clone())
            .unwrap_or_default();

        let mut seen_windows = std::collections::HashSet::with_capacity(st.windows.len());
        let dedup_windows: Vec<&FileWindowState> = st
            .windows
            .iter()
            .filter(|w| seen_windows.insert(w.window_id.as_str()))
            .collect();

        let mut seen_transfers = std::collections::HashSet::with_capacity(st.transfers.len());
        let dedup_transfers: Vec<&FmTransferRecord> = st
            .transfers
            .iter()
            .filter(|t| seen_transfers.insert(t.id.as_str()))
            .collect();

        let active_transfer_list: Vec<&FmTransferRecord> = dedup_transfers
            .iter()
            .copied()
            .filter(|t| t.status == "ACTIVE")
            .collect();

        let active_transfer_count = active_transfer_list.len() as u32;

        json!({
            "stateVersion": current_state_version(),
            "initialized": self.is_initialized.load(AtomicOrdering::Acquire),
            "rcloneAvailable": rclone_bridge::is_rclone_available(),
            "providerCount": rclone_providers::cached_provider_count(),
            "activeProviderId": active_provider,
            "activeProviderDisplayName": active_provider_display_name,
            "activeRcloneType": active_rclone_type,
            "activeSubProvider": active_sub_provider,
            "providerAccountCounts": provider_account_counts,
            "prefs": st.prefs,
            "providers": [],
            "allAccounts": dedup_all_accounts,
            "accounts": dedup_all_accounts,
            "activeWindowId": st.active_window_id,
            "accountsForActiveProvider": accounts_for_active_provider,
            "activeProviderAccounts": accounts_for_active_provider,
            "entries": active_entries,
            "quota": active_quota,
            "windows": dedup_windows,
            "activeTransfers": active_transfer_list,
            "transfers": dedup_transfers,
            "activeTransferCount": active_transfer_count
        })
        .to_string()
    }

    fn persist_windows_locked_safe(&self) {
        let records: Vec<FmWindowRecord> = {
            let st = self.state.read();
            let now = HistoryDb::now_ms();
            st.windows
                .iter()
                .enumerate()
                .map(|(idx, w)| FmWindowRecord {
                    window_id: w.window_id.clone(),
                    tab_order: idx as i32,
                    provider_type: w.provider_type.clone(),
                    account_name: w.account_name.clone(),
                    current_path: w.current_path.clone(),
                    updated_at_ms: now,
                })
                .collect()
        };
        let _ = self.db.save_windows(&records);
    }

    fn emit_fm_state_event(&self, reason: &str) {
        let state_version = bump_state_version();
        let active_transfers = self.active_transfer_count();
        let active_wid = self.state.read().active_window_id.clone();
        let payload = json!({
            "type": "fm_state_changed",
            "reason": reason,
            "stateVersion": state_version,
            "activeWindowId": active_wid,
            "activeTransferCount": active_transfers
        })
        .to_string();
        (self.emit_event)(&payload);
    }
}

// -----------------------------------------------------------------------------
// Native High-Speed Sorting, Natural Comparison & Path Utilities
// -----------------------------------------------------------------------------

fn compute_parent_path(provider_type: &str, current_path: &str) -> Option<String> {
    if provider_type == LOCAL_PROVIDER_ID {
        let trimmed = current_path.trim().trim_end_matches('/');
        if trimmed.is_empty() || trimmed == "/" {
            return None;
        }
        match trimmed.rfind('/') {
            Some(0) => Some("/".to_string()),
            Some(idx) => Some(trimmed[..idx].to_string()),
            None => None,
        }
    } else {
        let clean = current_path.trim().trim_matches('/');
        if clean.is_empty() {
            return None;
        }
        match clean.rfind('/') {
            Some(idx) => Some(clean[..idx].to_string()),
            None => Some(String::new()),
        }
    }
}

fn join_child_path(provider_type: &str, parent_path: &str, child_name: &str) -> String {
    let clean_child = child_name.trim().trim_matches('/');
    if provider_type == LOCAL_PROVIDER_ID {
        let p = parent_path.trim().trim_end_matches('/');
        if p.is_empty() || p == "/" {
            format!("/{}", clean_child)
        } else {
            format!("{}/{}", p, clean_child)
        }
    } else {
        let p = parent_path.trim().trim_matches('/');
        if p.is_empty() {
            clean_child.to_string()
        } else {
            format!("{}/{}", p, clean_child)
        }
    }
}

fn extract_extension_lower(name: &str) -> String {
    match name.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() => ext.to_ascii_lowercase(),
        _ => String::new(),
    }
}

/// Case-insensitive natural alphanumeric comparator ("file2.mkv" < "file10.mkv").
fn natural_cmp(a: &str, b: &str) -> Ordering {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let mut ia = 0usize;
    let mut ib = 0usize;

    while ia < ab.len() && ib < bb.len() {
        let ca = ab[ia];
        let cb = bb[ib];
        if ca.is_ascii_digit() && cb.is_ascii_digit() {
            let start_a = ia;
            while ia < ab.len() && ab[ia].is_ascii_digit() {
                ia += 1;
            }
            let start_b = ib;
            while ib < bb.len() && bb[ib].is_ascii_digit() {
                ib += 1;
            }
            let num_a = &ab[start_a..ia];
            let num_b = &bb[start_b..ib];
            let trim_a = trim_leading_zeros(num_a);
            let trim_b = trim_leading_zeros(num_b);
            match trim_a.len().cmp(&trim_b.len()) {
                Ordering::Equal => match trim_a.cmp(trim_b) {
                    Ordering::Equal => {
                        if num_a.len() != num_b.len() {
                            return num_a.len().cmp(&num_b.len());
                        }
                    }
                    other => return other,
                },
                other => return other,
            }
        } else {
            let la = ca.to_ascii_lowercase();
            let lb = cb.to_ascii_lowercase();
            if la != lb {
                return la.cmp(&lb);
            }
            ia += 1;
            ib += 1;
        }
    }

    ab.len().cmp(&bb.len()).then_with(|| a.cmp(b))
}

fn trim_leading_zeros(digits: &[u8]) -> &[u8] {
    let first_non_zero = digits
        .iter()
        .position(|&b| b != b'0')
        .unwrap_or(digits.len());
    &digits[first_non_zero..]
}

pub fn apply_sort_and_filter(
    raw: &[FileEntry],
    prefs: &FmPrefs,
    search_query: &str,
) -> Vec<FileEntry> {
    let q_lower = search_query.trim().to_ascii_lowercase();

    let mut filtered: Vec<FileEntry> = raw
        .iter()
        .filter(|entry| {
            if !prefs.show_hidden && entry.name.starts_with('.') {
                return false;
            }
            if !q_lower.is_empty() {
                let name_lower = entry.name.to_ascii_lowercase();
                let ext_lower = extract_extension_lower(&entry.name);
                let ext_match = if let Some(dot_ext) = q_lower.strip_prefix('.') {
                    ext_lower == dot_ext
                } else {
                    ext_lower == q_lower
                };
                if !name_lower.contains(&q_lower)
                    && !ext_match
                    && !entry.path.to_ascii_lowercase().contains(&q_lower)
                {
                    return false;
                }
            }
            true
        })
        .cloned()
        .collect();

    let sort_field = sanitize_sort_field(&prefs.sort_field);
    let asc = prefs.sort_asc;
    let folders_first = prefs.folders_first;

    filtered.sort_by(|a, b| {
        if folders_first && a.is_dir != b.is_dir {
            return if a.is_dir {
                Ordering::Less
            } else {
                Ordering::Greater
            };
        }

        let base_ord = match sort_field {
            "size" => a.size.cmp(&b.size).then_with(|| natural_cmp(&a.name, &b.name)),
            "date" => a
                .mod_time_ms
                .cmp(&b.mod_time_ms)
                .then_with(|| natural_cmp(&a.name, &b.name)),
            "type" => {
                let ea = extract_extension_lower(&a.name);
                let eb = extract_extension_lower(&b.name);
                ea.cmp(&eb)
                    .then_with(|| a.mime.cmp(&b.mime))
                    .then_with(|| natural_cmp(&a.name, &b.name))
            }
            _ => natural_cmp(&a.name, &b.name),
        }
        .then_with(|| a.path.cmp(&b.path))
        .then_with(|| a.remote_id.cmp(&b.remote_id))
        .then_with(|| a.id.cmp(&b.id));

        if asc {
            base_ord
        } else {
            base_ord.reverse()
        }
    });

    assign_unique_keys(&mut filtered);
    filtered
}

/// Assigns a guaranteed-unique `unique_key` to every `FileEntry` in a directory listing.
/// Prevents duplicate-key crashes on cloud providers (e.g. Google Drive) where multiple
/// files or folders can share the exact same name/path within a directory.
fn assign_unique_keys(entries: &mut [FileEntry]) {
    let mut seen: HashMap<String, usize> = HashMap::with_capacity(entries.len());
    for entry in entries.iter_mut() {
        let rid = if !entry.remote_id.is_empty() {
            entry.remote_id.as_str()
        } else {
            entry.id.as_str()
        };
        let base = if !rid.is_empty() {
            format!("{}::{}", entry.path, rid)
        } else {
            format!("{}::{}::{}", entry.path, entry.is_dir, entry.size)
        };
        let count = seen.entry(base.clone()).or_insert(0);
        *count += 1;
        if *count == 1 {
            entry.unique_key = base;
        } else {
            entry.unique_key = format!("{}#{}", base, *count);
        }
    }
}

fn format_fm_bytes(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = 1024.0 * 1024.0;
    const GB: f64 = 1024.0 * 1024.0 * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} GB", b / GB)
    } else if b >= MB {
        format!("{:.1} MB", b / MB)
    } else if b >= KB {
        format!("{:.1} KB", b / KB)
    } else {
        format!("{} B", bytes)
    }
}

fn format_fm_eta(seconds: u64) -> String {
    if seconds == 0 {
        return String::new();
    }
    let hrs = seconds / 3600;
    let mins = (seconds % 3600) / 60;
    let secs = seconds % 60;
    if hrs > 0 {
        format!("{}h {:02}m", hrs, mins)
    } else if mins > 0 {
        format!("{}m {:02}s", mins, secs)
    } else {
        format!("{}s", secs)
    }
}

// -----------------------------------------------------------------------------
// Durable Account Vault & Pre-Init rclone.conf Reconciliation Helpers
// -----------------------------------------------------------------------------

fn sections_to_account_records(
    sections: &BTreeMap<String, BTreeMap<String, String>>,
) -> Vec<FmAccountRecord> {
    let now = HistoryDb::now_ms();
    let mut out = Vec::with_capacity(sections.len());
    for (name, kv) in sections {
        let clean_name = name.trim();
        let raw_type = kv.get("type").map(|s| s.trim()).unwrap_or("");
        if clean_name.is_empty() || raw_type.is_empty() || rclone_bridge::is_local_remote(clean_name) {
            continue;
        }
        let provider_type = rclone_providers::normalize_rclone_type(raw_type);
        let params_json = serde_json::to_string(kv).unwrap_or_else(|_| "{}".to_string());
        out.push(FmAccountRecord {
            account_name: clean_name.to_string(),
            provider_type,
            params_json,
            updated_at_ms: now,
        });
    }
    out
}

fn account_records_to_sections(
    records: &[FmAccountRecord],
) -> BTreeMap<String, BTreeMap<String, String>> {
    let mut sections: BTreeMap<String, BTreeMap<String, String>> = BTreeMap::new();
    for rec in records {
        let clean_name = rec.account_name.trim();
        let clean_type = rec.provider_type.trim();
        if clean_name.is_empty() || clean_type.is_empty() {
            continue;
        }
        let mut kv: BTreeMap<String, String> =
            serde_json::from_str(&rec.params_json).unwrap_or_default();
        let has_type = kv.get("type").map(|s| !s.trim().is_empty()).unwrap_or(false);
        if !has_type {
            kv.insert("type".to_string(), clean_type.to_string());
        }
        sections.insert(clean_name.to_string(), kv);
    }
    sections
}

fn sections_to_remote_accounts(
    sections: &BTreeMap<String, BTreeMap<String, String>>,
) -> Vec<RemoteAccount> {
    let mut accounts = vec![RemoteAccount {
        name: LOCAL_ACCOUNT_NAME.to_string(),
        provider_type: LOCAL_PROVIDER_ID.to_string(),
        root_path: DEFAULT_LOCAL_ROOT.to_string(),
        sub_provider: String::new(),
    }];

    let mut cloud_accounts = Vec::with_capacity(sections.len());
    for (remote_name, kv) in sections {
        let clean_name = remote_name.trim();
        let raw_type = kv.get("type").map(|s| s.trim()).unwrap_or("");
        if clean_name.is_empty() || raw_type.is_empty() || rclone_bridge::is_local_remote(clean_name) {
            continue;
        }
        let ptype = rclone_providers::normalize_rclone_type(raw_type);
        let sub_provider = kv
            .get("provider")
            .or_else(|| kv.get("vendor"))
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        cloud_accounts.push(RemoteAccount {
            name: clean_name.to_string(),
            provider_type: ptype,
            root_path: String::new(),
            sub_provider,
        });
    }
    cloud_accounts.sort_by(|a, b| {
        a.provider_type
            .cmp(&b.provider_type)
            .then_with(|| a.name.to_ascii_lowercase().cmp(&b.name.to_ascii_lowercase()))
    });
    accounts.extend(cloud_accounts);
    accounts
}

/// Runs synchronously on a blocking worker BEFORE `rclone_bridge::init_rclone`:
/// ensures `<filesDir>/rclone/rclone.conf` exists and contains every account saved in the
/// SQLite WAL vault (`fm_accounts` / `fm_rclone_conf_backup`), restoring atomically if missing
/// or truncated.
fn restore_rclone_conf_before_init(db: &FileManagerDb, conf_path: &str) -> String {
    let disk_raw = std::fs::read_to_string(conf_path).unwrap_or_default();
    let disk_sections = rclone_bridge::parse_rclone_ini(&disk_raw).unwrap_or_default();

    let backup_raw = db.load_rclone_conf_backup().unwrap_or_default();
    let backup_sections = rclone_bridge::parse_rclone_ini(&backup_raw).unwrap_or_default();

    let vault_records = db.list_accounts();
    let vault_sections = account_records_to_sections(&vault_records);

    let mut merged = disk_sections.clone();
    for (name, kv) in backup_sections {
        merged.entry(name).or_insert(kv);
    }
    for (name, kv) in vault_sections {
        merged.entry(name).or_insert(kv);
    }

    if merged.is_empty() {
        return String::new();
    }

    let serialized = rclone_bridge::serialize_rclone_ini(&merged);
    let disk_missing_or_incomplete = disk_raw.trim().is_empty() || merged.len() > disk_sections.len();

    if disk_missing_or_incomplete {
        if let Err(e) = rclone_bridge::atomic_write_rclone_conf(conf_path, &serialized) {
            log::warn!("PutAirRclone: failed restoring rclone.conf before init: {}", e);
        } else {
            log::info!(
                "PutAirRclone: restored rclone.conf before init path={} remotes={}",
                conf_path,
                merged.len()
            );
        }
    }

    if !disk_sections.is_empty() {
        let records = sections_to_account_records(&merged);
        let _ = db.upsert_accounts(&records);
        let _ = db.save_rclone_conf_backup(&serialized);
    }

    serialized
}

fn sanitize_oauth_account_name(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let mut out = String::with_capacity(trimmed.len().min(64));
    for c in trimmed.chars() {
        if out.len() >= 64 {
            break;
        }
        if c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.' | '@' | '+') {
            out.push(c);
        } else if c.is_whitespace() || matches!(c, '/' | '\\' | ':') {
            if !out.ends_with('_') {
                out.push('_');
            }
        }
    }
    let cleaned = out
        .trim_start_matches(|c| c == '-' || c == '_')
        .trim_end_matches('_');
    if cleaned.is_empty() || rclone_bridge::is_local_remote(cleaned) {
        String::new()
    } else {
        cleaned.to_string()
    }
}

fn suggest_next_account_name(
    requested: &str,
    existing_lower: &std::collections::HashSet<String>,
) -> String {
    let base = match requested.rsplit_once('_') {
        Some((stem, suffix))
            if !stem.is_empty()
                && !suffix.is_empty()
                && suffix.chars().all(|c| c.is_ascii_digit()) =>
        {
            stem
        }
        _ => requested,
    };
    for idx in 2u32..1000u32 {
        let candidate = format!("{}_{}", base, idx);
        if !existing_lower.contains(&candidate.to_ascii_lowercase()) {
            return candidate;
        }
    }
    format!("{}_new", base)
}

/// Resolves safe, unambiguous rclone OAuth2 and post-OAuth prompts automatically in Rust.
/// Returns `None` for genuine multi-choice steps (e.g., multiple OneDrive drives or SharePoint
/// sites) so the UI can prompt the user via `continue_oauth_step`.
fn resolve_auto_oauth_step(
    step: &rclone_bridge::ConfigStepResult,
    rclone_type: &str,
) -> Option<String> {
    let state_low = step.next_state.to_ascii_lowercase();
    let opt_low = step.raw_option_name.to_ascii_lowercase();

    // Google Drive 2026 shared client_id retirement warning: auto-continue (`true`) when no
    // custom client_id was supplied so Google Drive flows straight to browser OAuth.
    if state_low.contains("client_id_warning") || opt_low == "client_id_warning" {
        return Some("true".to_string());
    }
    // Local loopback browser OAuth prompt: always select local automatic flow (`true`)
    if state_low.starts_with("*oauth-islocal") || opt_low == "config_is_local" {
        return Some("true".to_string());
    }
    // OAuth refresh/confirm prompts
    if state_low.starts_with("*oauth-confirm") || opt_low == "config_refresh_token" {
        return Some("true".to_string());
    }
    // Advanced config prompt
    if opt_low == "config_is_advanced" {
        return Some("false".to_string());
    }
    // Google Drive Shared Drive (Team Drive) prompt: default to standard My Drive (`false`)
    if opt_low == "config_change_team_drive"
        || opt_low == "team_drive"
        || opt_low == "config_team_drive"
        || opt_low == "config_is_team_drive"
    {
        return Some("false".to_string());
    }
    // Box enterprise JWT config file prompt: skip (`""`) so standard OAuth proceeds cleanly
    if rclone_type.eq_ignore_ascii_case("box") && opt_low == "box_config_file" {
        return Some(String::new());
    }
    // OneDrive account type: default to standard personal/business OneDrive (`onedrive`)
    if rclone_type.eq_ignore_ascii_case("onedrive") && opt_low == "config_type" {
        return Some("onedrive".to_string());
    }
    // Final drive/config confirmation prompts
    if matches!(
        opt_low.as_str(),
        "config_drive_ok"
            | "config_ok"
            | "config_confirm"
            | "config_keep"
            | "config_drive_ok_confirm"
            | "config_ok_token"
    ) {
        return Some("true".to_string());
    }
    // Unambiguous single-choice option (e.g., 1 OneDrive drive discovered)
    if step.raw_examples.len() == 1 {
        return Some(step.raw_examples[0].0.clone());
    }

    None
}



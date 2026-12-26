use once_cell::sync::Lazy;
use parking_lot::{Mutex, RwLock};
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::ffi::{CStr, CString};
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::os::raw::c_char;
use std::path::Path;
use std::ptr;
use std::sync::atomic::{AtomicBool, Ordering as AtomicOrdering};

pub const LOCAL_PROVIDER_ID: &str = "local";
pub const LOCAL_ACCOUNT_NAME: &str = "device";
pub const DEFAULT_LOCAL_ROOT: &str = "/storage/emulated/0";

// Exact C ABI signatures exported by app/src/main/cpp/rclone_loader.cpp & local_fs_posix.cpp
type FnRcloneInit =
    unsafe extern "C" fn(config_path: *const c_char, cache_dir: *const c_char, proxy_url: *const c_char) -> bool;
type FnRcloneRpc =
    unsafe extern "C" fn(method: *const c_char, input_json: *const c_char, out_json: *mut *mut c_char) -> i32;
type FnRcloneFreeString = unsafe extern "C" fn(ptr: *mut c_char);
type FnRcloneIsAvailable = unsafe extern "C" fn() -> bool;
type FnRcloneShutdown = unsafe extern "C" fn();

type FnLocalListDirJson =
    unsafe extern "C" fn(dir_path: *const c_char, show_hidden: bool) -> *mut c_char;
type FnLocalMkdir = unsafe extern "C" fn(path: *const c_char) -> i32;
type FnLocalRename = unsafe extern "C" fn(old_path: *const c_char, new_path: *const c_char) -> i32;
type FnLocalDeleteRecursive = unsafe extern "C" fn(path: *const c_char) -> i32;
type FnLocalStatQuotaJson = unsafe extern "C" fn(path: *const c_char) -> *mut c_char;
type FnLocalFreeString = unsafe extern "C" fn(ptr: *mut c_char);

#[derive(Clone, Copy)]
struct CppNativeApi {
    rclone_init: FnRcloneInit,
    rclone_rpc: FnRcloneRpc,
    rclone_free_string: FnRcloneFreeString,
    rclone_is_available: FnRcloneIsAvailable,
    rclone_shutdown: FnRcloneShutdown,
    local_list_dir_json: FnLocalListDirJson,
    local_mkdir: FnLocalMkdir,
    local_rename: FnLocalRename,
    local_delete_recursive: FnLocalDeleteRecursive,
    local_stat_quota_json: FnLocalStatQuotaJson,
    local_free_string: FnLocalFreeString,
}

static CPP_API_CACHE: Lazy<Mutex<Option<CppNativeApi>>> = Lazy::new(|| Mutex::new(None));
static RCLONE_CONFIG_PATH: Lazy<RwLock<String>> = Lazy::new(|| RwLock::new(String::new()));
static RCLONE_CACHE_DIR: Lazy<RwLock<String>> = Lazy::new(|| RwLock::new(String::new()));
static RCLONE_PROXY_URL: Lazy<RwLock<String>> = Lazy::new(|| RwLock::new(String::new()));
static RCLONE_INIT_LOCK: Lazy<Mutex<()>> = Lazy::new(|| Mutex::new(()));
static RCLONE_INITIALIZED_ONCE: AtomicBool = AtomicBool::new(false);
/// Proxy that rclone's shared HTTP connection was set up with. It cannot change until restart.
static RCLONE_ACTIVE_PROXY: Lazy<RwLock<Option<String>>> = Lazy::new(|| RwLock::new(None));

/// True when Tor is wanted but rclone's connection was not set up to use it.
fn tor_needs_restart() -> bool {
    let wanted = RCLONE_PROXY_URL.read().clone();
    !wanted.is_empty() && RCLONE_ACTIVE_PROXY.read().as_deref() != Some(wanted.as_str())
}

fn works_offline(method: &str) -> bool {
    matches!(
        method,
        "options/set" | "options/get" | "config/dump" | "config/get" | "config/listremotes"
            | "config/providers" | "config/setpath" | "config/delete" | "job/list" | "job/stop"
            | "job/status" | "core/stats" | "core/stats-delete" | "core/version"
    )
}

fn make_cstring(s: &str) -> CString {
    match CString::new(s) {
        Ok(cs) => cs,
        Err(err) => {
            let clean: Vec<u8> = err.into_vec().into_iter().filter(|&b| b != 0).collect();
            CString::new(clean).unwrap_or_default()
        }
    }
}

unsafe fn dlsym_ptr(handle: *mut libc::c_void, name: &str) -> Option<*mut libc::c_void> {
    let cname = make_cstring(name);
    let sym = libc::dlsym(handle, cname.as_ptr());
    if sym.is_null() {
        None
    } else {
        Some(sym)
    }
}

/// Resolves exported C++20 `libputair_cpp.so` symbols dynamically at runtime so
/// `libputair_rust.so` links cleanly without a circular dependency on `libputair_cpp.so`.
fn resolve_cpp_api() -> Option<CppNativeApi> {
    let mut guard = CPP_API_CACHE.lock();
    if let Some(api) = *guard {
        return Some(api);
    }

    unsafe {
        let lib_name = make_cstring("libputair_cpp.so");
        let mut handle = libc::dlopen(lib_name.as_ptr(), libc::RTLD_NOW | libc::RTLD_NOLOAD);
        if handle.is_null() {
            handle = libc::dlopen(lib_name.as_ptr(), libc::RTLD_NOW | libc::RTLD_LOCAL);
        }
        if handle.is_null() {
            handle = libc::RTLD_DEFAULT;
        }

        let rclone_init: FnRcloneInit =
            std::mem::transmute(dlsym_ptr(handle, "putair_rclone_init")?);
        let rclone_rpc: FnRcloneRpc =
            std::mem::transmute(dlsym_ptr(handle, "putair_rclone_rpc")?);
        let rclone_free_string: FnRcloneFreeString =
            std::mem::transmute(dlsym_ptr(handle, "putair_rclone_free_string")?);
        let rclone_is_available: FnRcloneIsAvailable =
            std::mem::transmute(dlsym_ptr(handle, "putair_rclone_is_available")?);
        let rclone_shutdown: FnRcloneShutdown =
            std::mem::transmute(dlsym_ptr(handle, "putair_rclone_shutdown")?);

        let local_list_dir_json: FnLocalListDirJson =
            std::mem::transmute(dlsym_ptr(handle, "putair_local_list_dir_json")?);
        let local_mkdir: FnLocalMkdir =
            std::mem::transmute(dlsym_ptr(handle, "putair_local_mkdir")?);
        let local_rename: FnLocalRename =
            std::mem::transmute(dlsym_ptr(handle, "putair_local_rename")?);
        let local_delete_recursive: FnLocalDeleteRecursive =
            std::mem::transmute(dlsym_ptr(handle, "putair_local_delete_recursive")?);
        let local_stat_quota_json: FnLocalStatQuotaJson =
            std::mem::transmute(dlsym_ptr(handle, "putair_local_stat_quota_json")?);
        let local_free_string: FnLocalFreeString =
            std::mem::transmute(dlsym_ptr(handle, "putair_local_free_string")?);

        let api = CppNativeApi {
            rclone_init,
            rclone_rpc,
            rclone_free_string,
            rclone_is_available,
            rclone_shutdown,
            local_list_dir_json,
            local_mkdir,
            local_rename,
            local_delete_recursive,
            local_stat_quota_json,
            local_free_string,
        };
        *guard = Some(api);
        Some(api)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderField {
    pub name: String,
    pub label: String,
    pub help: String,
    pub required: bool,
    pub is_password: bool,
    pub default_value: String,
    pub advanced: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderInfo {
    pub id: String,
    pub name: String,
    pub description: String,
    pub auth_type: String, // "local" | "oauth" | "s3" | "webdav" | "credentials"
    pub fields: Vec<ProviderField>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RemoteAccount {
    pub name: String,
    pub provider_type: String,
    pub root_path: String,
    #[serde(default)]
    pub sub_provider: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileEntry {
    pub name: String,
    pub path: String,
    pub size: u64,
    pub mod_time_ms: i64,
    pub is_dir: bool,
    pub mime: String,
    pub readable: bool,
    pub writable: bool,
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub remote_id: String,
    #[serde(default)]
    pub unique_key: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct QuotaInfo {
    pub total_bytes: u64,
    pub used_bytes: u64,
    pub free_bytes: u64,
    pub trashed_bytes: u64,
    pub available: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct JobPollStats {
    pub job_id: u64,
    pub finished: bool,
    pub success: bool,
    pub error: String,
    pub bytes: u64,
    pub total_bytes: u64,
    pub speed_bps: u64,
    pub eta_seconds: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EntryProperties {
    pub name: String,
    pub path: String,
    pub size: u64,
    pub mod_time_ms: i64,
    pub is_dir: bool,
    pub mime: String,
    pub hashes: BTreeMap<String, String>,
}

pub fn is_local_remote(remote: &str) -> bool {
    let trimmed = remote.trim();
    trimmed.is_empty()
        || trimmed.eq_ignore_ascii_case(LOCAL_PROVIDER_ID)
        || trimmed.eq_ignore_ascii_case(LOCAL_ACCOUNT_NAME)
}

fn format_rclone_fs(remote: &str) -> String {
    let trimmed = remote.trim().trim_end_matches(':');
    if trimmed.is_empty() || is_local_remote(trimmed) {
        "/".to_string()
    } else {
        format!("{}:", trimmed)
    }
}

fn clean_remote_path(path: &str) -> String {
    path.trim().trim_matches('/').to_string()
}

fn format_fs_with_path(remote: &str, path: &str) -> String {
    if is_local_remote(remote) {
        let p = path.trim();
        if p.is_empty() {
            DEFAULT_LOCAL_ROOT.to_string()
        } else if p.starts_with('/') {
            p.to_string()
        } else {
            format!("/{}", p)
        }
    } else {
        let clean = clean_remote_path(path);
        if clean.is_empty() {
            format_rclone_fs(remote)
        } else {
            format!("{}{}", format_rclone_fs(remote), clean)
        }
    }
}

fn split_fs_and_remote_for_file(remote: &str, path: &str) -> (String, String) {
    if is_local_remote(remote) {
        let trimmed = path.trim();
        let rel = trimmed.trim_start_matches('/').to_string();
        ("/".to_string(), rel)
    } else {
        (format_rclone_fs(remote), clean_remote_path(path))
    }
}

pub fn init_rclone(config_path: &str, cache_dir: &str, proxy_url: Option<&str>) -> bool {
    let _init_guard = RCLONE_INIT_LOCK.lock();

    let cfg_trimmed = config_path.trim();
    let cache_trimmed = cache_dir.trim();
    let proxy_str = proxy_url.unwrap_or("").trim().to_string();

    if RCLONE_INITIALIZED_ONCE.load(AtomicOrdering::Acquire) {
        let same_cfg = *RCLONE_CONFIG_PATH.read() == cfg_trimmed;
        let same_cache = *RCLONE_CACHE_DIR.read() == cache_trimmed;
        let same_proxy = *RCLONE_PROXY_URL.read() == proxy_str;
        if same_cfg && same_cache && same_proxy {
            return is_rclone_available();
        }
    }

    if !cfg_trimmed.is_empty() {
        *RCLONE_CONFIG_PATH.write() = cfg_trimmed.to_string();
        if let Some(parent) = Path::new(cfg_trimmed).parent() {
            let _ = fs::create_dir_all(parent);
        }
    }
    if !cache_trimmed.is_empty() {
        *RCLONE_CACHE_DIR.write() = cache_trimmed.to_string();
        let _ = fs::create_dir_all(cache_trimmed);
    }
    *RCLONE_PROXY_URL.write() = proxy_str.clone();

    let Some(api) = resolve_cpp_api() else {
        return false;
    };

    let c_cfg = make_cstring(cfg_trimmed);
    let c_cache = make_cstring(cache_trimmed);
    let c_proxy = make_cstring(&proxy_str);
    let ok = unsafe { (api.rclone_init)(c_cfg.as_ptr(), c_cache.as_ptr(), c_proxy.as_ptr()) };
    if ok {
        RCLONE_INITIALIZED_ONCE.store(true, AtomicOrdering::Release);
        if RCLONE_ACTIVE_PROXY.read().is_none() {
            match rpc_sync("options/set", &json!({ "main": { "HTTPProxy": proxy_str } })) {
                Ok(_) => *RCLONE_ACTIVE_PROXY.write() = Some(proxy_str.clone()),
                Err(e) => log::warn!("PutAirRclone: could not set proxy: {}", e),
            }
        }
        apply_fast_rclone_options();
    }
    ok
}

fn apply_fast_rclone_options() {
    match rpc_sync(
        "options/set",
        &json!({
            "main": {
                "ConnectTimeout": 10_000_000_000i64,
                "Timeout": 30_000_000_000i64,
                "LowLevelRetries": 10,
                "Retries": 3,
                "RetriesSleep": 500_000_000i64,
                "Checkers": 6,
                "Transfers": 4,
                "BufferSize": 16_777_216i64,
                "UseMmap": true
            }
        }),
    ) {
        Ok(_) => log::info!("PutAirRclone: applied rate-limit-resilient global rclone options"),
        Err(e) => log::warn!("PutAirRclone: options/set tuning skipped: {}", e),
    }
}

pub fn get_config_path() -> String {
    RCLONE_CONFIG_PATH.read().clone()
}

pub fn get_proxy_url() -> String {
    RCLONE_PROXY_URL.read().clone()
}

pub fn is_rclone_available() -> bool {
    match resolve_cpp_api() {
        Some(api) => unsafe { (api.rclone_is_available)() },
        None => false,
    }
}

pub fn shutdown_rclone() {
    let _init_guard = RCLONE_INIT_LOCK.lock();
    RCLONE_INITIALIZED_ONCE.store(false, AtomicOrdering::Release);
    if let Some(api) = resolve_cpp_api() {
        unsafe { (api.rclone_shutdown)() };
    }
}

pub fn rpc_sync(method: &str, input: &Value) -> Result<Value, String> {
    if !works_offline(method) && tor_needs_restart() {
        return Err("Tor was switched on. Close and reopen the app to use cloud files over Tor.".to_string());
    }
    let Some(api) = resolve_cpp_api() else {
        return Err("librclone.so bridge unavailable".to_string());
    };
    let c_method = make_cstring(method);
    let input_str = input.to_string();
    let c_input = make_cstring(&input_str);
    let mut out_ptr: *mut c_char = ptr::null_mut();

    let status = unsafe { (api.rclone_rpc)(c_method.as_ptr(), c_input.as_ptr(), &mut out_ptr) };
    let raw_out = if !out_ptr.is_null() {
        let s = unsafe { CStr::from_ptr(out_ptr).to_string_lossy().into_owned() };
        unsafe { (api.rclone_free_string)(out_ptr) };
        s
    } else {
        "{}".to_string()
    };

    let parsed: Value = serde_json::from_str(&raw_out)
        .unwrap_or_else(|_| json!({ "raw": raw_out, "status": status }));

    if (200..300).contains(&status) {
        Ok(parsed)
    } else {
        let err_msg = parsed
            .get("error")
            .and_then(|v| v.as_str())
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .unwrap_or_else(|| format!("rclone RPC {} failed (status {})", method, status));
        Err(err_msg)
    }
}

pub async fn rpc(method: &str, input: Value) -> Result<Value, String> {
    let method_owned = method.to_string();
    tokio::task::spawn_blocking(move || rpc_sync(&method_owned, &input))
        .await
        .map_err(|e| format!("rclone RPC task join error: {}", e))?
}

// -----------------------------------------------------------------------------
// Local POSIX Filesystem wrappers (via C++20 local_fs_posix.cpp)
// -----------------------------------------------------------------------------

pub async fn local_list_dir(dir_path: &str, show_hidden: bool) -> Result<Vec<FileEntry>, String> {
    let path_owned = if dir_path.trim().is_empty() {
        DEFAULT_LOCAL_ROOT.to_string()
    } else {
        dir_path.trim().to_string()
    };

    tokio::task::spawn_blocking(move || {
        let Some(api) = resolve_cpp_api() else {
            return Err("local_fs_posix bridge unavailable".to_string());
        };
        let c_path = make_cstring(&path_owned);
        let raw_ptr = unsafe { (api.local_list_dir_json)(c_path.as_ptr(), show_hidden) };
        if raw_ptr.is_null() {
            return Ok(Vec::new());
        }
        let raw_json = unsafe { CStr::from_ptr(raw_ptr).to_string_lossy().into_owned() };
        unsafe { (api.local_free_string)(raw_ptr) };

        let entries: Vec<FileEntry> = serde_json::from_str(&raw_json).unwrap_or_default();
        Ok(entries)
    })
    .await
    .map_err(|e| format!("local_list_dir join error: {}", e))?
}

pub async fn local_mkdir(path: &str) -> Result<(), String> {
    let path_owned = path.trim().to_string();
    tokio::task::spawn_blocking(move || {
        let Some(api) = resolve_cpp_api() else {
            return Err("local_fs_posix bridge unavailable".to_string());
        };
        let c_path = make_cstring(&path_owned);
        let rc = unsafe { (api.local_mkdir)(c_path.as_ptr()) };
        if rc == 0 {
            Ok(())
        } else {
            Err(format!("local mkdir failed (errno {})", -rc))
        }
    })
    .await
    .map_err(|e| format!("local_mkdir join error: {}", e))?
}

pub async fn local_rename(old_path: &str, new_path: &str) -> Result<(), String> {
    let old_owned = old_path.trim().to_string();
    let new_owned = new_path.trim().to_string();
    tokio::task::spawn_blocking(move || {
        let Some(api) = resolve_cpp_api() else {
            return Err("local_fs_posix bridge unavailable".to_string());
        };
        let c_old = make_cstring(&old_owned);
        let c_new = make_cstring(&new_owned);
        let rc = unsafe { (api.local_rename)(c_old.as_ptr(), c_new.as_ptr()) };
        if rc == 0 {
            Ok(())
        } else {
            Err(format!("local rename failed (errno {})", -rc))
        }
    })
    .await
    .map_err(|e| format!("local_rename join error: {}", e))?
}

pub async fn local_delete_recursive(path: &str) -> Result<(), String> {
    let path_owned = path.trim().to_string();
    tokio::task::spawn_blocking(move || {
        let Some(api) = resolve_cpp_api() else {
            return Err("local_fs_posix bridge unavailable".to_string());
        };
        let c_path = make_cstring(&path_owned);
        let rc = unsafe { (api.local_delete_recursive)(c_path.as_ptr()) };
        if rc == 0 {
            Ok(())
        } else {
            Err(format!("local delete failed (errno {})", -rc))
        }
    })
    .await
    .map_err(|e| format!("local_delete_recursive join error: {}", e))?
}

pub async fn local_stat_quota(path: &str) -> Result<QuotaInfo, String> {
    let path_owned = if path.trim().is_empty() {
        DEFAULT_LOCAL_ROOT.to_string()
    } else {
        path.trim().to_string()
    };
    tokio::task::spawn_blocking(move || {
        let Some(api) = resolve_cpp_api() else {
            return Ok(QuotaInfo::default());
        };
        let c_path = make_cstring(&path_owned);
        let raw_ptr = unsafe { (api.local_stat_quota_json)(c_path.as_ptr()) };
        if raw_ptr.is_null() {
            return Ok(QuotaInfo::default());
        }
        let raw_json = unsafe { CStr::from_ptr(raw_ptr).to_string_lossy().into_owned() };
        unsafe { (api.local_free_string)(raw_ptr) };

        let v: Value = serde_json::from_str(&raw_json).unwrap_or(Value::Null);
        let ok = v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false);
        if !ok {
            return Ok(QuotaInfo::default());
        }
        Ok(QuotaInfo {
            total_bytes: v.get("totalBytes").and_then(|x| x.as_u64()).unwrap_or(0),
            used_bytes: v.get("usedBytes").and_then(|x| x.as_u64()).unwrap_or(0),
            free_bytes: v
                .get("availableBytes")
                .or_else(|| v.get("freeBytes"))
                .and_then(|x| x.as_u64())
                .unwrap_or(0),
            trashed_bytes: 0,
            available: true,
        })
    })
    .await
    .map_err(|e| format!("local_stat_quota join error: {}", e))?
}

// -----------------------------------------------------------------------------
// Typed rclone RPC Operations
// -----------------------------------------------------------------------------

/// Populates Rust's lazy `LIVE_PROVIDER_CACHE` + compact `STATIC_SUMMARY_CACHE`
/// without allocating the unused legacy `Vec<ProviderInfo>` with all option schemas.
pub async fn refresh_live_provider_schemas() -> usize {
    if !is_rclone_available() {
        return 0;
    }
    match rpc("config/providers", json!({})).await {
        Ok(resp) => crate::rclone_providers::ingest_live_providers_rpc_response(&resp),
        Err(_) => 0,
    }
}

#[allow(dead_code)]
pub async fn list_providers() -> Result<Vec<ProviderInfo>, String> {
    let _ = refresh_live_provider_schemas().await;
    Ok(crate::rclone_providers::build_provider_info_list())
}

pub async fn list_remotes_with_types() -> Result<Vec<RemoteAccount>, String> {
    let mut accounts = vec![RemoteAccount {
        name: LOCAL_ACCOUNT_NAME.to_string(),
        provider_type: LOCAL_PROVIDER_ID.to_string(),
        root_path: DEFAULT_LOCAL_ROOT.to_string(),
        sub_provider: String::new(),
    }];

    if !is_rclone_available() {
        return Ok(accounts);
    }

    let resp = match rpc("config/dump", json!({})).await {
        Ok(v) => v,
        Err(_) => return Ok(accounts),
    };

    if let Some(obj) = resp.as_object() {
        let mut cloud_accounts = Vec::new();
        for (remote_name, cfg_val) in obj {
            let raw_type = cfg_val
                .get("type")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim();
            if remote_name.trim().is_empty() || raw_type.is_empty() {
                continue;
            }
            let ptype = crate::rclone_providers::normalize_rclone_type(raw_type);
            let sub_provider = cfg_val
                .get("provider")
                .or_else(|| cfg_val.get("vendor"))
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            cloud_accounts.push(RemoteAccount {
                name: remote_name.trim().to_string(),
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
    }

    Ok(accounts)
}

fn prepare_remote_params(
    provider_type: &str,
    params_json: &str,
) -> Result<(String, String, Value), String> {
    let (rclone_type, sub_provider) =
        crate::rclone_providers::resolve_provider_shortcut(provider_type);
    if rclone_type.is_empty() || rclone_type.eq_ignore_ascii_case(LOCAL_PROVIDER_ID) {
        return Err("Cannot create reserved local provider remote".to_string());
    }
    let mut params_val: Value = if params_json.trim().is_empty() {
        json!({})
    } else {
        serde_json::from_str(params_json)
            .map_err(|e| format!("Invalid remote parameters JSON: {}", e))?
    };

    if !sub_provider.is_empty() {
        if let Some(map) = params_val.as_object_mut() {
            let sub_key = if rclone_type == "webdav" {
                "vendor"
            } else {
                "provider"
            };
            let missing_or_empty = map
                .get(sub_key)
                .and_then(|v| v.as_str())
                .map(|s| s.trim().is_empty())
                .unwrap_or(true);
            if missing_or_empty {
                map.insert(sub_key.to_string(), Value::String(sub_provider.clone()));
            }
        }
    }

    // Google Drive defaults to 100 items per page and aggressive pacing; configure
    // list_chunk=1000 (API max) + pacer_min_sleep=100ms + pacer_burst=200 so each folder
    // uses 1 single API call and paces smoothly under shared client_id quota.
    if rclone_type == "drive" {
        if let Some(map) = params_val.as_object_mut() {
            for (k, default_v) in [
                ("list_chunk", "1000"),
                ("pacer_min_sleep", "100ms"),
                ("pacer_burst", "200"),
            ] {
                let missing = map
                    .get(k)
                    .and_then(|v| v.as_str())
                    .map(|s| s.trim().is_empty())
                    .unwrap_or(true);
                if missing {
                    map.insert(k.to_string(), Value::String(default_v.to_string()));
                }
            }
        }
    }

    Ok((rclone_type, sub_provider, params_val))
}

pub async fn obscure_password(plain: &str) -> Result<String, String> {
    if plain.is_empty() {
        return Ok(String::new());
    }
    let resp = rpc("config/obscure", json!({ "clear": plain })).await?;
    Ok(resp
        .get("obscured")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string())
}

pub async fn create_remote(
    name: &str,
    provider_type: &str,
    params_json: &str,
) -> Result<Value, String> {
    let trimmed_name = name.trim();
    if trimmed_name.is_empty() || is_local_remote(trimmed_name) {
        return Err("Valid remote name is required".to_string());
    }
    let (rclone_type, _sub, params_val) = prepare_remote_params(provider_type, params_json)?;

    rpc(
        "config/create",
        json!({
            "name": trimmed_name,
            "type": rclone_type,
            "parameters": params_val,
            "opt": {
                "obscure": true,
                "nonInteractive": true
            }
        }),
    )
    .await
}

pub async fn update_remote(name: &str, params_json: &str) -> Result<Value, String> {
    let trimmed_name = name.trim();
    if trimmed_name.is_empty() || is_local_remote(trimmed_name) {
        return Err("Valid cloud remote name is required".to_string());
    }
    let params_val: Value = if params_json.trim().is_empty() {
        json!({})
    } else {
        serde_json::from_str(params_json)
            .map_err(|e| format!("Invalid update parameters JSON: {}", e))?
    };

    rpc(
        "config/update",
        json!({
            "name": trimmed_name,
            "parameters": params_val,
            "opt": {
                "obscure": true,
                "nonInteractive": true
            }
        }),
    )
    .await
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct OAuthServerStatus {
    pub status: String,
    pub auth_url: String,
}

#[derive(Debug, Clone, Default)]
pub struct ConfigStepResult {
    pub next_state: String,
    pub error: String,
    pub option: Value,
    pub raw_option_name: String,
    pub raw_default: String,
    pub raw_examples: Vec<(String, String)>,
}

fn normalize_rclone_option(raw_opt: &Value) -> (Value, String, String, Vec<(String, String)>) {
    if let Some(obj) = raw_opt.as_object() {
        let opt_name = obj
            .get("Name")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        let default_str = obj
            .get("DefaultStr")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        let mut raw_examples = Vec::new();
        let examples: Vec<Value> = obj
            .get("Examples")
            .and_then(|v| v.as_array())
            .map(|arr| {
                arr.iter()
                    .map(|ex| {
                        let val = ex
                            .get("Value")
                            .and_then(|v| v.as_str())
                            .unwrap_or("")
                            .to_string();
                        let help = ex
                            .get("Help")
                            .and_then(|v| v.as_str())
                            .unwrap_or("")
                            .to_string();
                        raw_examples.push((val.clone(), help.clone()));
                        json!({
                            "value": val,
                            "help": help
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();
        let normalized = json!({
            "name": opt_name,
            "help": obj.get("Help").and_then(|v| v.as_str()).unwrap_or(""),
            "defaultValue": default_str,
            "isRequired": obj.get("Required").and_then(|v| v.as_bool()).unwrap_or(false),
            "isPassword": obj.get("IsPassword").and_then(|v| v.as_bool()).unwrap_or(false),
            "exclusive": obj.get("Exclusive").and_then(|v| v.as_bool()).unwrap_or(false),
            "examples": examples
        });
        (normalized, opt_name, default_str, raw_examples)
    } else {
        (Value::Null, String::new(), String::new(), Vec::new())
    }
}

fn parse_config_step_response(resp: &Value) -> ConfigStepResult {
    let next_state = resp
        .get("State")
        .or_else(|| resp.get("state"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    let error = resp
        .get("Error")
        .or_else(|| resp.get("error"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    let raw_opt = resp
        .get("Option")
        .or_else(|| resp.get("option"))
        .cloned()
        .unwrap_or(Value::Null);
    let (option, raw_option_name, raw_default, raw_examples) = normalize_rclone_option(&raw_opt);
    ConfigStepResult {
        next_state,
        error,
        option,
        raw_option_name,
        raw_default,
        raw_examples,
    }
}

/// Stops any active or stale rclone local OAuth2 loopback server cleanly (`config/oauthstop`).
pub async fn oauth_stop() -> Result<(), String> {
    if !is_rclone_available() {
        return Ok(());
    }
    match rpc("config/oauthstop", json!({})).await {
        Ok(_) => Ok(()),
        Err(e) => {
            let low = e.to_ascii_lowercase();
            if low.contains("not running") || low.contains("stopped") || low.contains("no oauth") {
                Ok(())
            } else {
                Err(e)
            }
        }
    }
}

/// Queries rclone's local OAuth2 loopback listener status and live auth URL (`config/oauthstatus`).
pub async fn oauth_status() -> Result<OAuthServerStatus, String> {
    if !is_rclone_available() {
        return Ok(OAuthServerStatus::default());
    }
    let resp = rpc("config/oauthstatus", json!({})).await?;
    let status = resp
        .get("status")
        .or_else(|| resp.get("Status"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    let auth_url = resp
        .get("authUrl")
        .or_else(|| resp.get("auth_url"))
        .or_else(|| resp.get("AuthUrl"))
        .or_else(|| resp.get("url"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    Ok(OAuthServerStatus { status, auth_url })
}

/// Starts a non-interactive `config/create` call for OAuth2 remote setup.
pub async fn config_create_oauth(
    account_name: &str,
    provider_type: &str,
    params_json: &str,
) -> Result<(String, String, ConfigStepResult), String> {
    let trimmed_name = account_name.trim();
    if trimmed_name.is_empty() || is_local_remote(trimmed_name) {
        return Err("Valid cloud account name is required".to_string());
    }
    let (rclone_type, sub_provider, params_val) = prepare_remote_params(provider_type, params_json)?;
    let resp = rpc(
        "config/create",
        json!({
            "name": trimmed_name,
            "type": rclone_type,
            "parameters": params_val,
            "opt": {
                "obscure": true,
                "nonInteractive": true
            }
        }),
    )
    .await?;
    Ok((rclone_type, sub_provider, parse_config_step_response(&resp)))
}

/// Advances an in-progress non-interactive OAuth2/config state machine step via `config/update`.
pub async fn config_update_oauth(
    account_name: &str,
    state: &str,
    result: &str,
) -> Result<ConfigStepResult, String> {
    let trimmed_name = account_name.trim();
    if trimmed_name.is_empty() || is_local_remote(trimmed_name) {
        return Err("Valid cloud account name is required".to_string());
    }
    let resp = rpc(
        "config/update",
        json!({
            "name": trimmed_name,
            "parameters": {},
            "opt": {
                "obscure": true,
                "nonInteractive": true,
                "continue": true,
                "state": state.trim(),
                "result": result
            }
        }),
    )
    .await?;
    Ok(parse_config_step_response(&resp))
}

/// Starts a non-interactive `config/update` with updated OAuth parameters (e.g. custom
/// `client_id` / `client_secret` + cleared token) so rclone updates the existing remote
/// in place and enters the loopback OAuth re-authorization state machine when required.
pub async fn config_update_oauth_params(
    account_name: &str,
    provider_type: &str,
    params_json: &str,
) -> Result<(String, String, ConfigStepResult), String> {
    let trimmed_name = account_name.trim();
    if trimmed_name.is_empty() || is_local_remote(trimmed_name) {
        return Err("Valid cloud account name is required".to_string());
    }
    let (rclone_type, sub_provider, mut params_val) =
        prepare_remote_params(provider_type, params_json)?;
    if let Some(map) = params_val.as_object_mut() {
        map.insert("config_is_local".to_string(), Value::String("true".to_string()));
        // Clear old token bound to previous client_id so Google/OAuth mints a clean token
        map.insert("token".to_string(), Value::String(String::new()));
    }
    let resp = rpc(
        "config/update",
        json!({
            "name": trimmed_name,
            "parameters": params_val,
            "opt": {
                "obscure": true,
                "nonInteractive": true
            }
        }),
    )
    .await?;
    Ok((rclone_type, sub_provider, parse_config_step_response(&resp)))
}

/// Checks whether a remote in rclone's live config currently holds a non-empty OAuth `token`.
pub async fn remote_has_token(name: &str) -> bool {
    let trimmed = name.trim();
    if trimmed.is_empty() || !is_rclone_available() {
        return false;
    }
    let Ok(sections) = dump_config_sections().await else {
        return false;
    };
    sections
        .get(trimmed)
        .and_then(|kv| kv.get("token"))
        .map(|tok| !tok.trim().is_empty())
        .unwrap_or(false)
}

/// Executes one step of rclone's interactive/non-interactive `config/create` (or `config/update`)
/// state machine (`nonInteractive: true`, `obscure: true`, optional `state` + `result`).
/// Supports OAuth2, OneDrive drive-ID selection, Proton Drive 2FA, S3 sub-providers, WebDAV,
/// credentials, and virtual/crypt backends.
pub async fn config_step(
    account_name: &str,
    provider_type: &str,
    params_json: &str,
    state: &str,
    result: &str,
) -> Value {
    let trimmed_name = account_name.trim();
    if trimmed_name.is_empty() || is_local_remote(trimmed_name) {
        return json!({
            "ok": false,
            "done": false,
            "state": "",
            "error": "Valid cloud account name is required",
            "option": Value::Null,
            "accountName": trimmed_name,
            "providerType": provider_type.trim()
        });
    }

    let (rclone_type, sub_provider, params_val) = match prepare_remote_params(provider_type, params_json) {
        Ok(v) => v,
        Err(e) => {
            return json!({
                "ok": false,
                "done": false,
                "state": "",
                "error": e,
                "option": Value::Null,
                "accountName": trimmed_name,
                "providerType": provider_type.trim()
            });
        }
    };

    let mut opt_map = Map::new();
    opt_map.insert("obscure".to_string(), Value::Bool(true));
    opt_map.insert("nonInteractive".to_string(), Value::Bool(true));

    let trimmed_state = state.trim();
    if !trimmed_state.is_empty() {
        opt_map.insert("continue".to_string(), Value::Bool(true));
        opt_map.insert("state".to_string(), Value::String(trimmed_state.to_string()));
        opt_map.insert("result".to_string(), Value::String(result.to_string()));
    }

    let rpc_payload = json!({
        "name": trimmed_name,
        "type": rclone_type,
        "parameters": params_val,
        "opt": Value::Object(opt_map)
    });

    match rpc("config/create", rpc_payload).await {
        Ok(resp) => {
            let parsed = parse_config_step_response(&resp);
            let done = parsed.next_state.is_empty() && parsed.error.is_empty();
            json!({
                "ok": parsed.error.is_empty(),
                "done": done,
                "state": parsed.next_state,
                "error": parsed.error,
                "option": parsed.option,
                "accountName": trimmed_name,
                "providerType": provider_type.trim(),
                "rcloneType": rclone_type,
                "subProvider": sub_provider
            })
        }
        Err(e) => json!({
            "ok": false,
            "done": false,
            "state": trimmed_state,
            "error": e,
            "option": Value::Null,
            "accountName": trimmed_name,
            "providerType": provider_type.trim(),
            "rcloneType": rclone_type,
            "subProvider": sub_provider
        }),
    }
}

pub async fn delete_remote(name: &str) -> Result<Value, String> {
    let trimmed_name = name.trim();
    if trimmed_name.is_empty() || is_local_remote(trimmed_name) {
        return Err("Cannot delete local storage account".to_string());
    }
    if !is_rclone_available() {
        return Ok(json!({ "deleted": trimmed_name }));
    }
    match rpc("config/delete", json!({ "name": trimmed_name })).await {
        Ok(v) => Ok(v),
        Err(e) => {
            let low = e.to_ascii_lowercase();
            if low.contains("didn't find section") || low.contains("not found") {
                Ok(json!({ "deleted": trimmed_name }))
            } else {
                Err(e)
            }
        }
    }
}

fn json_val_to_ini_string(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Bool(b) => {
            if *b {
                "true".to_string()
            } else {
                "false".to_string()
            }
        }
        Value::Number(n) => n.to_string(),
        Value::Null => String::new(),
        other => other.to_string(),
    }
}

/// Atomically writes `rclone.conf` via temp file + `fsync` + `rename` + parent dir `fsync`
/// with `0600` permissions on POSIX so credentials survive app closes, swipes, and reboots.
pub fn atomic_write_rclone_conf(path: &str, content: &str) -> Result<(), String> {
    let trimmed = path.trim();
    if trimmed.is_empty() {
        return Err("rclone config path is empty".to_string());
    }
    let target = Path::new(trimmed);
    if let Some(parent) = target.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed creating rclone config directory: {}", e))?;
    }
    let tmp_path = format!("{}.tmp", trimmed);
    {
        let mut opts = OpenOptions::new();
        opts.write(true).create(true).truncate(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        let mut file = opts
            .open(&tmp_path)
            .map_err(|e| format!("Failed creating temporary rclone.conf: {}", e))?;
        file.write_all(content.as_bytes())
            .map_err(|e| format!("Failed writing temporary rclone.conf: {}", e))?;
        file.sync_all()
            .map_err(|e| format!("Failed fsyncing temporary rclone.conf: {}", e))?;
    }
    fs::rename(&tmp_path, target)
        .map_err(|e| format!("Failed committing rclone.conf atomically: {}", e))?;
    if let Some(parent) = target.parent() {
        if let Ok(dir) = fs::File::open(parent) {
            let _ = dir.sync_all();
        }
    }
    Ok(())
}

pub async fn set_config_path(path: &str) -> Result<(), String> {
    let trimmed = path.trim();
    if trimmed.is_empty() || !is_rclone_available() {
        return Ok(());
    }
    let _ = rpc("config/setpath", json!({ "path": trimmed })).await?;
    Ok(())
}

/// Dumps every remote section currently loaded in `librclone.so` via `config/dump`.
pub async fn dump_config_sections() -> Result<BTreeMap<String, BTreeMap<String, String>>, String> {
    if !is_rclone_available() {
        return Err("librclone.so not available".to_string());
    }
    let resp = rpc("config/dump", json!({})).await?;
    let mut sections: BTreeMap<String, BTreeMap<String, String>> = BTreeMap::new();
    if let Some(obj) = resp.as_object() {
        for (remote_name, cfg_val) in obj {
            let clean_name = remote_name.trim();
            if clean_name.is_empty() {
                continue;
            }
            let Some(kv_obj) = cfg_val.as_object() else {
                continue;
            };
            let mut kv_map: BTreeMap<String, String> = BTreeMap::new();
            for (k, v) in kv_obj {
                let ck = k.trim();
                if ck.is_empty() {
                    continue;
                }
                let val_str = json_val_to_ini_string(v);
                if !val_str.is_empty() {
                    kv_map.insert(ck.to_string(), val_str);
                }
            }
            if kv_map
                .get("type")
                .map(|t| !t.trim().is_empty())
                .unwrap_or(false)
            {
                sections.insert(clean_name.to_string(), kv_map);
            }
        }
    }
    Ok(sections)
}

/// Pulls the live rclone configuration via `config/dump`, serializes it to standard INI,
/// and atomically writes + `fsync`s it to `<filesDir>/rclone/rclone.conf`.
pub async fn sync_live_config_to_disk(
) -> Result<(BTreeMap<String, BTreeMap<String, String>>, String), String> {
    let sections = dump_config_sections().await?;
    let serialized = serialize_rclone_ini(&sections);
    let cfg_path = RCLONE_CONFIG_PATH.read().clone();
    if !cfg_path.is_empty() {
        let path_c = cfg_path.clone();
        let ini_c = serialized.clone();
        tokio::task::spawn_blocking(move || atomic_write_rclone_conf(&path_c, &ini_c))
            .await
            .map_err(|e| format!("sync_live_config_to_disk join error: {}", e))??;
    }
    Ok((sections, serialized))
}

fn is_valid_section_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 128
        && !name.starts_with('-')
        && name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.' | ' ' | '@' | '+'))
}

pub fn parse_rclone_ini(raw: &str) -> Result<BTreeMap<String, BTreeMap<String, String>>, String> {
    let mut sections: BTreeMap<String, BTreeMap<String, String>> = BTreeMap::new();
    let mut current_section: Option<String> = None;

    for raw_line in raw.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with(';') {
            continue;
        }
        if line.starts_with('[') && line.ends_with(']') {
            let name = line[1..line.len() - 1].trim();
            if !is_valid_section_name(name) {
                return Err(format!("Invalid rclone.conf section name: [{}]", name));
            }
            sections.entry(name.to_string()).or_default();
            current_section = Some(name.to_string());
            continue;
        }
        if let Some(eq_idx) = line.find('=') {
            let key = line[..eq_idx].trim();
            let val = line[eq_idx + 1..].trim();
            if key.is_empty() {
                continue;
            }
            if let Some(ref sec_name) = current_section {
                if let Some(sec_map) = sections.get_mut(sec_name) {
                    sec_map.insert(key.to_string(), val.to_string());
                }
            }
        }
    }

    Ok(sections)
}

pub fn serialize_rclone_ini(sections: &BTreeMap<String, BTreeMap<String, String>>) -> String {
    let mut out = String::new();
    for (idx, (sec_name, kv)) in sections.iter().enumerate() {
        if idx > 0 {
            out.push('\n');
        }
        out.push('[');
        out.push_str(sec_name);
        out.push_str("]\n");
        if let Some(t) = kv.get("type") {
            out.push_str("type = ");
            out.push_str(t);
            out.push('\n');
        }
        for (k, v) in kv {
            if k == "type" {
                continue;
            }
            out.push_str(k);
            out.push_str(" = ");
            out.push_str(v);
            out.push('\n');
        }
    }
    out
}

pub async fn import_rclone_conf(raw_conf_text: &str) -> Result<Vec<String>, String> {
    let incoming = parse_rclone_ini(raw_conf_text)?;
    if incoming.is_empty() {
        return Err("No valid [remote] sections found in rclone.conf".to_string());
    }

    let mut imported_names = Vec::new();
    for (name, kv) in &incoming {
        let has_type = kv
            .get("type")
            .map(|t| !t.trim().is_empty())
            .unwrap_or(false);
        if !has_type {
            return Err(format!("Remote [{}] is missing required 'type = ...' field", name));
        }
        imported_names.push(name.clone());
    }

    let cfg_path = RCLONE_CONFIG_PATH.read().clone();
    if cfg_path.is_empty() {
        return Err("rclone config path not initialized".to_string());
    }

    let cfg_path_clone = cfg_path.clone();
    tokio::task::spawn_blocking(move || -> Result<(), String> {
        let existing_raw = fs::read_to_string(&cfg_path_clone).unwrap_or_default();
        let mut merged = parse_rclone_ini(&existing_raw).unwrap_or_default();
        for (name, kv) in incoming {
            merged.insert(name, kv);
        }
        let serialized = serialize_rclone_ini(&merged);
        atomic_write_rclone_conf(&cfg_path_clone, &serialized)
    })
    .await
    .map_err(|e| format!("import_rclone_conf join error: {}", e))??;

    // Reload rclone config path so librclone picks up the merged sections immediately
    if is_rclone_available() {
        let _ = rpc("config/setpath", json!({ "path": cfg_path })).await;
        let _ = rpc("config/dump", json!({})).await;
    }

    Ok(imported_names)
}

pub async fn export_rclone_conf() -> Result<String, String> {
    let cfg_path = RCLONE_CONFIG_PATH.read().clone();
    let disk_text = if cfg_path.is_empty() {
        String::new()
    } else {
        tokio::task::spawn_blocking(move || match fs::read_to_string(&cfg_path) {
            Ok(text) => Ok(text),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(String::new()),
            Err(e) => Err(format!("Failed reading rclone.conf: {}", e)),
        })
        .await
        .map_err(|e| format!("export_rclone_conf join error: {}", e))??
    };
    if !disk_text.trim().is_empty() {
        return Ok(disk_text);
    }
    if is_rclone_available() {
        if let Ok(sections) = dump_config_sections().await {
            if !sections.is_empty() {
                return Ok(serialize_rclone_ini(&sections));
            }
        }
    }
    Ok(disk_text)
}

pub async fn set_proxy_url(proxy_url: Option<&str>) -> Result<(), String> {
    let proxy_owned = proxy_url.unwrap_or("").trim().to_string();
    *RCLONE_PROXY_URL.write() = proxy_owned.clone();
    let cfg = RCLONE_CONFIG_PATH.read().clone();
    let cache = RCLONE_CACHE_DIR.read().clone();

    // Update process proxy environment variables (HTTP_PROXY/HTTPS_PROXY/ALL_PROXY)
    let cfg_c = cfg.clone();
    let cache_c = cache.clone();
    let proxy_c = proxy_owned.clone();
    let _ = tokio::task::spawn_blocking(move || {
        init_rclone(
            &cfg_c,
            &cache_c,
            if proxy_c.is_empty() {
                None
            } else {
                Some(proxy_c.as_str())
            },
        )
    })
    .await;

    // Transfers already running were not started over Tor, so stop them.
    if tor_needs_restart() {
        if let Ok(list) = rpc("job/list", json!({})).await {
            let ids = list.get("runningIds").or_else(|| list.get("jobids"));
            for id in ids.and_then(|v| v.as_array()).into_iter().flatten().filter_map(|v| v.as_u64()) {
                let _ = stop_job(id).await;
            }
        }
    }

    Ok(())
}

/// Converts a Gregorian calendar date (year, month 1..=12, day 1..=31) to days since 1970-01-01
/// using Howard Hinnant's civil-calendar algorithm. Zero external crates, zero panics.
fn days_from_civil(year: i64, month: u32, day: u32) -> i64 {
    let y = if month <= 2 { year - 1 } else { year };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = (y - era * 400) as u64;
    let m = month as u64;
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + (day as u64) - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + (doe as i64) - 719468
}

/// Parses RFC3339 timestamps returned by rclone (`2025-11-12T08:34:56.123456Z` or `+05:30`)
/// into Unix epoch milliseconds without panicking.
pub fn parse_rfc3339_to_ms(raw: &str) -> i64 {
    let s = raw.trim();
    let bytes = s.as_bytes();
    if bytes.len() < 19 {
        return 0;
    }
    let parse_u32 = |slice: &str| -> Option<u32> { slice.parse::<u32>().ok() };
    let year = match s.get(0..4).and_then(|v| v.parse::<i64>().ok()) {
        Some(v) => v,
        None => return 0,
    };
    let month = match s.get(5..7).and_then(parse_u32) {
        Some(v) if (1..=12).contains(&v) => v,
        _ => return 0,
    };
    let day = match s.get(8..10).and_then(parse_u32) {
        Some(v) if (1..=31).contains(&v) => v,
        _ => return 0,
    };
    let hour = match s.get(11..13).and_then(parse_u32) {
        Some(v) if v <= 23 => v,
        _ => return 0,
    };
    let min = match s.get(14..16).and_then(parse_u32) {
        Some(v) if v <= 59 => v,
        _ => return 0,
    };
    let sec = match s.get(17..19).and_then(parse_u32) {
        Some(v) if v <= 60 => v,
        _ => return 0,
    };

    let mut idx = 19;
    let mut millis: i64 = 0;
    if bytes.get(idx) == Some(&b'.') {
        idx += 1;
        let start = idx;
        while idx < bytes.len() && bytes[idx].is_ascii_digit() {
            idx += 1;
        }
        let frac = &s[start..idx];
        let mut mul = 100i64;
        for ch in frac.bytes().take(3) {
            millis += ((ch - b'0') as i64) * mul;
            mul /= 10;
        }
    }

    let mut tz_offset_secs: i64 = 0;
    if let Some(&sign_byte) = bytes.get(idx) {
        if sign_byte == b'+' || sign_byte == b'-' {
            let sign = if sign_byte == b'+' { 1i64 } else { -1i64 };
            let rest = &s[idx + 1..];
            let tz_h = rest.get(0..2).and_then(parse_u32).unwrap_or(0) as i64;
            let tz_m = if rest.as_bytes().get(2) == Some(&b':') {
                rest.get(3..5).and_then(parse_u32).unwrap_or(0) as i64
            } else {
                rest.get(2..4).and_then(parse_u32).unwrap_or(0) as i64
            };
            tz_offset_secs = sign * (tz_h * 3600 + tz_m * 60);
        }
    }

    let days = days_from_civil(year, month, day);
    let secs = days
        .saturating_mul(86_400)
        .saturating_add((hour as i64) * 3600)
        .saturating_add((min as i64) * 60)
        .saturating_add(sec as i64)
        .saturating_sub(tz_offset_secs);
    secs.saturating_mul(1000).saturating_add(millis)
}

/// O(1) zero-allocation extension-to-MIME inference in Rust so `operations/list` can pass
/// `"noMimeType": true` and avoid per-file server-side MIME detection overhead.
pub fn infer_mime_from_extension(name: &str, is_dir: bool) -> &'static str {
    if is_dir {
        return "inode/directory";
    }
    let Some(dot_idx) = name.rfind('.') else {
        return "application/octet-stream";
    };
    let ext = &name[dot_idx + 1..];
    if ext.is_empty() || ext.len() > 12 {
        return "application/octet-stream";
    }
    let mut buf = [0u8; 12];
    let bytes = ext.as_bytes();
    for (i, &b) in bytes.iter().enumerate() {
        buf[i] = b.to_ascii_lowercase();
    }
    match &buf[..bytes.len()] {
        b"jpg" | b"jpeg" => "image/jpeg",
        b"png" => "image/png",
        b"webp" => "image/webp",
        b"gif" => "image/gif",
        b"heic" | b"heif" => "image/heic",
        b"svg" => "image/svg+xml",
        b"avif" => "image/avif",
        b"bmp" => "image/bmp",
        b"ico" => "image/x-icon",
        b"mp4" | b"m4v" => "video/mp4",
        b"mkv" => "video/x-matroska",
        b"mov" => "video/quicktime",
        b"webm" => "video/webm",
        b"avi" => "video/x-msvideo",
        b"ts" => "video/mp2t",
        b"mp3" => "audio/mpeg",
        b"flac" => "audio/flac",
        b"wav" => "audio/wav",
        b"ogg" => "audio/ogg",
        b"m4a" => "audio/mp4",
        b"opus" => "audio/opus",
        b"aac" => "audio/aac",
        b"pdf" => "application/pdf",
        b"zip" => "application/zip",
        b"tar" => "application/x-tar",
        b"gz" | b"tgz" => "application/gzip",
        b"7z" => "application/x-7z-compressed",
        b"rar" => "application/vnd.rar",
        b"xz" => "application/x-xz",
        b"zst" => "application/zstd",
        b"apk" => "application/vnd.android.package-archive",
        b"json" => "application/json",
        b"xml" => "application/xml",
        b"html" | b"htm" => "text/html",
        b"css" => "text/css",
        b"js" | b"mjs" => "text/javascript",
        b"txt" | b"log" | b"conf" | b"ini" | b"md" | b"csv" | b"yaml" | b"yml" | b"toml"
        | b"kt" | b"rs" | b"cpp" | b"hpp" | b"c" | b"h" | b"py" | b"sh" | b"java" => "text/plain",
        b"doc" => "application/msword",
        b"docx" => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        b"xls" => "application/vnd.ms-excel",
        b"xlsx" => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        b"ppt" => "application/vnd.ms-powerpoint",
        b"pptx" => "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        _ => "application/octet-stream",
    }
}

fn format_rclone_list_fs(remote: &str, provider_type: Option<&str>) -> String {
    let trimmed = remote.trim().trim_end_matches(':');
    let is_drive = provider_type
        .map(|p| {
            let (base, _) = crate::rclone_providers::resolve_provider_shortcut(p);
            base == "drive"
        })
        .unwrap_or(false);
    if is_drive && !trimmed.is_empty() && !trimmed.contains(',') && !trimmed.contains(':') {
        format!(
            "{},list_chunk=1000,pacer_min_sleep=100ms,pacer_burst=200:",
            trimmed
        )
    } else {
        format_rclone_fs(remote)
    }
}

fn parse_rclone_list_items(resp: &Value) -> Vec<FileEntry> {
    let Some(arr) = resp.get("list").and_then(|v| v.as_array()) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(arr.len());
    for item in arr {
        let name = item
            .get("Name")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        if name.is_empty() {
            continue;
        }
        let path = item
            .get("Path")
            .and_then(|v| v.as_str())
            .unwrap_or(&name)
            .to_string();
        let is_dir = item.get("IsDir").and_then(|v| v.as_bool()).unwrap_or(false);
        let raw_size = item.get("Size").and_then(|v| v.as_i64()).unwrap_or(0);
        let size = if is_dir || raw_size < 0 {
            0
        } else {
            raw_size as u64
        };
        let mod_time_str = item.get("ModTime").and_then(|v| v.as_str()).unwrap_or("");
        let mod_time_ms = parse_rfc3339_to_ms(mod_time_str);
        let mime = item
            .get("MimeType")
            .and_then(|v| v.as_str())
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .unwrap_or_else(|| infer_mime_from_extension(&name, is_dir).to_string());
        let remote_id = item
            .get("ID")
            .or_else(|| item.get("id"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();

        out.push(FileEntry {
            name,
            path,
            size,
            mod_time_ms,
            is_dir,
            mime,
            readable: true,
            writable: true,
            id: remote_id.clone(),
            remote_id,
            unique_key: String::new(),
        });
    }
    out
}

pub async fn list_dir(remote: &str, path: &str) -> Result<Vec<FileEntry>, String> {
    list_dir_for_provider(remote, None, path).await
}

pub async fn list_dir_for_provider(
    remote: &str,
    provider_type: Option<&str>,
    path: &str,
) -> Result<Vec<FileEntry>, String> {
    if is_local_remote(remote) {
        return local_list_dir(path, true).await;
    }

    let resp = rpc(
        "operations/list",
        json!({
            "fs": format_rclone_list_fs(remote, provider_type),
            "remote": clean_remote_path(path),
            "opt": {
                "recurse": false,
                "noMimeType": true,
                "noModTime": false,
                "showEncrypted": false,
                "showOrigIDs": false
            }
        }),
    )
    .await?;

    Ok(parse_rclone_list_items(&resp))
}

/// Lightweight 10-second verification probe run before persisting a newly created non-OAuth
/// cloud remote. Tries `operations/list` (`recurse: false`, `noMimeType: true`, `noModTime: true`)
/// so a successful probe also seeds the directory cache with zero extra round-trips, falling back
/// to `operations/fsinfo` only when a backend does not support root listing.
pub async fn probe_remote_connection(
    remote: &str,
    provider_type: Option<&str>,
) -> Result<Option<Vec<FileEntry>>, String> {
    if is_local_remote(remote) {
        return Ok(None);
    }
    if !is_rclone_available() {
        return Err("Cloud engine is not ready — please try again.".to_string());
    }

    let list_fut = rpc(
        "operations/list",
        json!({
            "fs": format_rclone_list_fs(remote, provider_type),
            "remote": "",
            "opt": {
                "recurse": false,
                "noMimeType": true,
                "noModTime": true,
                "showEncrypted": false,
                "showOrigIDs": false
            }
        }),
    );

    match tokio::time::timeout(std::time::Duration::from_secs(10), list_fut).await {
        Ok(Ok(resp)) => Ok(Some(parse_rclone_list_items(&resp))),
        Ok(Err(list_err)) => {
            let low = list_err.to_ascii_lowercase();
            let is_auth_or_config_err = low.contains("unauthenticated")
                || low.contains("unauthorized")
                || low.contains("username not found")
                || low.contains("no host")
                || low.contains("error 401")
                || low.contains("http 401")
                || low.contains("error 403")
                || low.contains("http 403")
                || low.contains("invalid_grant")
                || low.contains("invalid api")
                || low.contains("bad credentials")
                || low.contains("login failed")
                || low.contains("authentication failed")
                || low.contains("access denied")
                || low.contains("forbidden")
                || low.contains("incorrect password")
                || low.contains("invalid token")
                || low.contains("missing required");

            if is_auth_or_config_err {
                return Err(list_err);
            }

            // Only fall back to `operations/fsinfo` when root listing itself isn't supported
            if low.contains("unsupported")
                || low.contains("not implemented")
                || low.contains("directory not found")
                || low.contains("bucket")
            {
                let fsinfo_fut = rpc("operations/fsinfo", json!({ "fs": format_rclone_fs(remote) }));
                match tokio::time::timeout(std::time::Duration::from_secs(6), fsinfo_fut).await {
                    Ok(Ok(_)) => Ok(None),
                    Ok(Err(fs_err)) => Err(fs_err),
                    Err(_) => Err("Connection verification timed out — check host and credentials.".to_string()),
                }
            } else {
                Err(list_err)
            }
        }
        Err(_) => Err("Connection verification timed out after 10s — check host, credentials, or network.".to_string()),
    }
}

fn entry_matches_query(entry: &FileEntry, q_lower: &str) -> bool {
    if q_lower.is_empty() {
        return true;
    }
    let name_lower = entry.name.to_ascii_lowercase();
    if name_lower.contains(q_lower) {
        return true;
    }
    if q_lower.starts_with('.') {
        return name_lower.ends_with(q_lower);
    }
    if let Some(ext) = entry.name.rsplit('.').next() {
        if ext.len() != entry.name.len() && ext.to_ascii_lowercase() == q_lower {
            return true;
        }
    }
    entry.path.to_ascii_lowercase().contains(q_lower)
}

pub async fn search_remote(
    remote: &str,
    path: &str,
    query: &str,
) -> Result<Vec<FileEntry>, String> {
    search_remote_for_provider(remote, None, path, query).await
}

pub async fn search_remote_for_provider(
    remote: &str,
    provider_type: Option<&str>,
    path: &str,
    query: &str,
) -> Result<Vec<FileEntry>, String> {
    let q_lower = query.trim().to_ascii_lowercase();
    if q_lower.is_empty() {
        return list_dir_for_provider(remote, provider_type, path).await;
    }

    if is_local_remote(remote) {
        let root = if path.trim().is_empty() {
            DEFAULT_LOCAL_ROOT.to_string()
        } else {
            path.trim().to_string()
        };
        let mut results = Vec::new();
        let mut queue: Vec<(String, usize)> = vec![(root, 0)];
        let max_depth = 3usize;
        let max_results = 500usize;

        while let Some((dir, depth)) = queue.pop() {
            if results.len() >= max_results {
                break;
            }
            let Ok(items) = local_list_dir(&dir, true).await else {
                continue;
            };
            for item in items {
                if item.is_dir && depth < max_depth {
                    queue.push((item.path.clone(), depth + 1));
                }
                if entry_matches_query(&item, &q_lower) {
                    results.push(item);
                    if results.len() >= max_results {
                        break;
                    }
                }
            }
        }
        return Ok(results);
    }

    let resp = rpc(
        "operations/list",
        json!({
            "fs": format_rclone_list_fs(remote, provider_type),
            "remote": clean_remote_path(path),
            "opt": {
                "recurse": true,
                "noMimeType": true,
                "noModTime": false,
                "showEncrypted": false,
                "showOrigIDs": false
            }
        }),
    )
    .await?;

    let items = parse_rclone_list_items(&resp);
    let filtered = items
        .into_iter()
        .filter(|e| entry_matches_query(e, &q_lower))
        .collect();
    Ok(filtered)
}

pub async fn about_quota(remote: &str, local_path: Option<&str>) -> Result<QuotaInfo, String> {
    if is_local_remote(remote) {
        return local_stat_quota(local_path.unwrap_or(DEFAULT_LOCAL_ROOT)).await;
    }

    let resp = match rpc(
        "operations/about",
        json!({
            "fs": format_rclone_fs(remote)
        }),
    )
    .await
    {
        Ok(v) => v,
        Err(_) => return Ok(QuotaInfo::default()),
    };

    let total = resp.get("total").and_then(|v| v.as_u64()).unwrap_or(0);
    let used = resp.get("used").and_then(|v| v.as_u64()).unwrap_or(0);
    let free = resp
        .get("free")
        .and_then(|v| v.as_u64())
        .unwrap_or_else(|| total.saturating_sub(used));
    let trashed = resp.get("trashed").and_then(|v| v.as_u64()).unwrap_or(0);

    Ok(QuotaInfo {
        total_bytes: total,
        used_bytes: used,
        free_bytes: free,
        trashed_bytes: trashed,
        available: total > 0 || used > 0 || free > 0,
    })
}

pub async fn mkdir(remote: &str, path: &str) -> Result<(), String> {
    if is_local_remote(remote) {
        return local_mkdir(path).await;
    }
    rpc(
        "operations/mkdir",
        json!({
            "fs": format_rclone_fs(remote),
            "remote": clean_remote_path(path)
        }),
    )
    .await?;
    Ok(())
}

pub async fn rename_entry(
    remote: &str,
    old_path: &str,
    new_path: &str,
    is_dir: bool,
) -> Result<(), String> {
    if old_path == new_path {
        return Ok(());
    }
    const TAKEN: &str = "A file or folder with that name already exists.";
    let case_only = old_path.to_lowercase() == new_path.to_lowercase();
    if is_local_remote(remote) {
        // Android shared storage ignores letter case, so a case-only change finds itself.
        if !case_only && fs::symlink_metadata(new_path.trim()).is_ok() {
            return Err(TAKEN.to_string());
        }
        return local_rename(old_path, new_path).await;
    }
    let found = rpc(
        "operations/stat",
        json!({ "fs": format_rclone_fs(remote), "remote": clean_remote_path(new_path) }),
    )
    .await?;
    if let Some(item) = found.get("item").filter(|v| !v.is_null()) {
        let old_name = old_path.trim_end_matches('/').rsplit('/').next();
        let is_itself = case_only && item.get("Name").and_then(|v| v.as_str()) == old_name;
        if !is_itself {
            return Err(TAKEN.to_string());
        }
    }

    if is_dir {
        rpc(
            "sync/move",
            json!({
                "srcFs": format_fs_with_path(remote, old_path),
                "dstFs": format_fs_with_path(remote, new_path),
                "deleteEmptySrcDirs": true
            }),
        )
        .await?;
    } else {
        rpc(
            "operations/movefile",
            json!({
                "srcFs": format_rclone_fs(remote),
                "srcRemote": clean_remote_path(old_path),
                "dstFs": format_rclone_fs(remote),
                "dstRemote": clean_remote_path(new_path)
            }),
        )
        .await?;
    }
    Ok(())
}

/// Deletes one or more paths (`(path, is_dir)`). Uses `operations/purge` for folders
/// and `operations/deletefile` for files on cloud remotes, and POSIX recursive delete locally.
pub async fn delete_entries(remote: &str, entries: &[(String, bool)]) -> Result<usize, String> {
    let mut deleted = 0usize;
    for (path, is_dir) in entries {
        if is_local_remote(remote) {
            local_delete_recursive(path).await?;
        } else if *is_dir {
            rpc(
                "operations/purge",
                json!({
                    "fs": format_rclone_fs(remote),
                    "remote": clean_remote_path(path)
                }),
            )
            .await?;
        } else {
            rpc(
                "operations/deletefile",
                json!({
                    "fs": format_rclone_fs(remote),
                    "remote": clean_remote_path(path)
                }),
            )
            .await?;
        }
        deleted += 1;
    }
    Ok(deleted)
}

/// Starts an asynchronous rclone transfer job (`_async: true`) supporting:
/// - Local -> Cloud (Upload)
/// - Cloud -> Local (Download)
/// - Same-Provider Multi-Account transfer
/// - Cross-Cloud-Provider transfer
///
/// Returns `(job_id, stats_group)`.
pub async fn copy_or_move(
    src_remote: &str,
    src_path: &str,
    dst_remote: &str,
    dst_path: &str,
    is_dir: bool,
    is_move: bool,
    stats_group: Option<&str>,
) -> Result<(u64, String), String> {
    let group_name = stats_group
        .filter(|g| !g.trim().is_empty())
        .map(|g| g.trim().to_string())
        .unwrap_or_else(|| format!("fm/{}", uuid::Uuid::new_v4()));

    let (method, mut payload) = if is_dir {
        let m = if is_move { "sync/move" } else { "sync/copy" };
        let mut map = Map::new();
        map.insert("srcFs".to_string(), Value::String(format_fs_with_path(src_remote, src_path)));
        map.insert("dstFs".to_string(), Value::String(format_fs_with_path(dst_remote, dst_path)));
        map.insert("createEmptySrcDirs".to_string(), Value::Bool(true));
        if is_move {
            map.insert("deleteEmptySrcDirs".to_string(), Value::Bool(true));
        }
        (m, map)
    } else {
        let m = if is_move {
            "operations/movefile"
        } else {
            "operations/copyfile"
        };
        let (src_fs, src_rem) = split_fs_and_remote_for_file(src_remote, src_path);
        let (dst_fs, dst_rem) = split_fs_and_remote_for_file(dst_remote, dst_path);
        let mut map = Map::new();
        map.insert("srcFs".to_string(), Value::String(src_fs));
        map.insert("srcRemote".to_string(), Value::String(src_rem));
        map.insert("dstFs".to_string(), Value::String(dst_fs));
        map.insert("dstRemote".to_string(), Value::String(dst_rem));
        (m, map)
    };

    payload.insert("_async".to_string(), Value::Bool(true));
    payload.insert("_group".to_string(), Value::String(group_name.clone()));

    let resp = rpc(method, Value::Object(payload)).await?;
    let job_id = resp
        .get("jobid")
        .and_then(|v| v.as_u64())
        .ok_or_else(|| format!("rclone {} did not return jobid", method))?;

    Ok((job_id, group_name))
}

pub async fn stop_job(job_id: u64) -> Result<(), String> {
    if job_id == 0 {
        return Ok(());
    }
    let _ = rpc("job/stop", json!({ "jobid": job_id })).await;
    Ok(())
}

pub async fn public_link(remote: &str, path: &str) -> Result<String, String> {
    if is_local_remote(remote) {
        return Err("Public links are only supported for cloud storage remotes".to_string());
    }
    let resp = rpc(
        "operations/publiclink",
        json!({
            "fs": format_rclone_fs(remote),
            "remote": clean_remote_path(path)
        }),
    )
    .await?;
    let url = resp
        .get("url")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    if url.is_empty() {
        Err("Provider did not return a public share URL".to_string())
    } else {
        Ok(url)
    }
}

pub async fn empty_trash(remote: &str) -> Result<(), String> {
    if is_local_remote(remote) {
        return Err("Empty trash is only supported for cloud storage remotes".to_string());
    }
    rpc(
        "operations/cleanup",
        json!({
            "fs": format_rclone_fs(remote)
        }),
    )
    .await?;
    Ok(())
}

pub async fn fetch_entry_properties(
    remote: &str,
    path: &str,
    is_dir: bool,
) -> Result<EntryProperties, String> {
    if is_local_remote(remote) {
        let path_owned = path.trim().to_string();
        return tokio::task::spawn_blocking(move || {
            let meta = fs::metadata(&path_owned)
                .map_err(|e| format!("Failed reading local metadata: {}", e))?;
            let name = Path::new(&path_owned)
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_else(|| path_owned.clone());
            let mod_time_ms = meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as i64)
                .unwrap_or(0);
            let mut hashes = BTreeMap::new();
            if meta.is_file() && meta.len() <= 512 * 1024 * 1024 {
                if let Ok(mut f) = fs::File::open(&path_owned) {
                    let mut hasher = Sha256::new();
                    let mut buf = [0u8; 64 * 1024];
                    let mut ok = true;
                    loop {
                        match f.read(&mut buf) {
                            Ok(0) => break,
                            Ok(n) => hasher.update(&buf[..n]),
                            Err(_) => {
                                ok = false;
                                break;
                            }
                        }
                    }
                    if ok {
                        hashes.insert("sha256".to_string(), hex::encode(hasher.finalize()));
                    }
                }
            }
            Ok(EntryProperties {
                name,
                path: path_owned,
                size: if meta.is_dir() { 0 } else { meta.len() },
                mod_time_ms,
                is_dir: meta.is_dir(),
                mime: if meta.is_dir() {
                    "inode/directory".to_string()
                } else {
                    "application/octet-stream".to_string()
                },
                hashes,
            })
        })
        .await
        .map_err(|e| format!("fetch_entry_properties join error: {}", e))?;
    }

    let clean = clean_remote_path(path);
    let resp = rpc(
        "operations/stat",
        json!({
            "fs": format_rclone_fs(remote),
            "remote": clean,
            "opt": {
                "showHash": true,
                "noModTime": false
            }
        }),
    )
    .await?;

    let item = resp.get("item").unwrap_or(&resp);
    let name = item
        .get("Name")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
        .unwrap_or_else(|| {
            clean
                .rsplit('/')
                .next()
                .unwrap_or(&clean)
                .to_string()
        });
    let raw_size = item.get("Size").and_then(|v| v.as_i64()).unwrap_or(0);
    let mod_time_ms = item
        .get("ModTime")
        .and_then(|v| v.as_str())
        .map(parse_rfc3339_to_ms)
        .unwrap_or(0);
    let item_is_dir = item.get("IsDir").and_then(|v| v.as_bool()).unwrap_or(is_dir);
    let mime = item
        .get("MimeType")
        .and_then(|v| v.as_str())
        .unwrap_or(if item_is_dir {
            "inode/directory"
        } else {
            "application/octet-stream"
        })
        .to_string();
    let mut hashes = BTreeMap::new();
    if let Some(hobj) = item.get("Hashes").and_then(|v| v.as_object()) {
        for (k, v) in hobj {
            if let Some(s) = v.as_str() {
                if !s.is_empty() {
                    hashes.insert(k.clone(), s.to_string());
                }
            }
        }
    }

    Ok(EntryProperties {
        name,
        path: clean,
        size: if item_is_dir || raw_size < 0 {
            0
        } else {
            raw_size as u64
        },
        mod_time_ms,
        is_dir: item_is_dir,
        mime,
        hashes,
    })
}

pub async fn poll_job_stats(
    job_id: u64,
    stats_group: Option<&str>,
) -> Result<JobPollStats, String> {
    let status_val = rpc("job/status", json!({ "jobid": job_id })).await?;
    let finished = status_val
        .get("finished")
        .and_then(|v| v.as_bool())
        .unwrap_or(false);
    let success = status_val
        .get("success")
        .and_then(|v| v.as_bool())
        .unwrap_or(false);
    let error = status_val
        .get("error")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();

    let stats_req = match stats_group.filter(|g| !g.trim().is_empty()) {
        Some(g) => json!({ "group": g.trim() }),
        None => json!({ "group": format!("job/{}", job_id) }),
    };
    let stats_val = match rpc("core/stats", stats_req).await {
        Ok(v) => v,
        Err(_) => rpc("core/stats", json!({})).await.unwrap_or(Value::Null),
    };

    let bytes = stats_val
        .get("bytes")
        .and_then(|v| v.as_u64())
        .unwrap_or(0);
    let total_bytes = stats_val
        .get("totalBytes")
        .and_then(|v| v.as_u64())
        .unwrap_or(0);
    let speed_bps = stats_val
        .get("speed")
        .and_then(|v| v.as_f64())
        .map(|f| if f.is_finite() && f > 0.0 { f as u64 } else { 0 })
        .unwrap_or(0);
    let eta_seconds = stats_val
        .get("eta")
        .and_then(|v| v.as_f64())
        .map(|f| if f.is_finite() && f > 0.0 { f.ceil() as u64 } else { 0 })
        .unwrap_or(0);

    Ok(JobPollStats {
        job_id,
        finished,
        success,
        error,
        bytes,
        total_bytes,
        speed_bps,
        eta_seconds,
    })
}

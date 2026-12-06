use crate::adblock_engine::AdblockEngine;
use crate::upload_engine::{
    FdCloseFn, FdReadFn, StartUploadRequest, TelemetryAddInFlightFn, TelemetryCommitChunkFn,
    TelemetryRollbackFn, TelemetrySetActiveFlagsFn,
};
use crate::PutAirCore;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::panic::catch_unwind;
use std::ptr;
use std::sync::Arc;

pub type PutAirEventCallback = extern "C" fn(event_json: *const c_char);

unsafe fn cstr_to_string(ptr_in: *const c_char) -> String {
    if ptr_in.is_null() {
        return String::new();
    }
    CStr::from_ptr(ptr_in).to_string_lossy().into_owned()
}

/// Converts a Rust `String` into a NUL-terminated C string allocated on the Rust heap.
/// Zero `unwrap()`/`expect()`: strips interior NUL bytes safely and returns null only on OOM.
fn string_to_cstr(s: String) -> *mut c_char {
    match CString::new(s) {
        Ok(cs) => cs.into_raw(),
        Err(err) => {
            let sanitized: Vec<u8> = err
                .into_vec()
                .into_iter()
                .filter(|&b| b != 0)
                .collect();
            CString::new(sanitized)
                .map(CString::into_raw)
                .unwrap_or(ptr::null_mut())
        }
    }
}

extern "C" fn fallback_fd_read(fd: i32, offset: u64, dst: *mut u8, len: u64) -> i64 {
    if fd < 0 || dst.is_null() || len == 0 {
        return -1;
    }
    let clamped_len = len.min(usize::MAX as u64) as usize;
    #[cfg(target_os = "android")]
    unsafe {
        let clamped_off = offset.min(i64::MAX as u64) as libc::off64_t;
        libc::pread64(fd, dst as *mut libc::c_void, clamped_len, clamped_off) as i64
    }
    #[cfg(not(target_os = "android"))]
    unsafe {
        let clamped_off = offset.min(libc::off_t::MAX as u64) as libc::off_t;
        libc::pread(fd, dst as *mut libc::c_void, clamped_len, clamped_off) as i64
    }
}

extern "C" fn fallback_fd_close(fd: i32) {
    if fd >= 0 {
        unsafe {
            libc::close(fd);
        }
    }
}

extern "C" fn fallback_telemetry_add_in_flight(
    _session_id: *const c_char,
    _delta_bytes: u64,
    _total_bytes: u64,
    _webview_id: *const c_char,
    _request_id: *const c_char,
    _chunk_loaded: u64,
    _chunk_total: u64,
    _is_parked: bool,
    _parked_bytes: u64,
    _is_screen_off: bool,
    _screen_off_bytes: u64,
    _last_chunk_ts_ms: u64,
) {
}

extern "C" fn fallback_telemetry_commit_chunk(
    _session_id: *const c_char,
    _clear_in_flight_bytes: u64,
    _committed_delta_bytes: u64,
    _total_bytes: u64,
) {
}

extern "C" fn fallback_telemetry_rollback_in_flight(
    _session_id: *const c_char,
    _rollback_bytes: u64,
) {
}

extern "C" fn fallback_telemetry_set_active_flags(
    _active_session_count: u32,
    _has_pending_picked_file: bool,
) {
}

#[no_mangle]
pub extern "C" fn putair_rust_version() -> *mut c_char {
    catch_unwind(|| {
        let ver = format!(
            "putair_rust v{} (tokio+reqwest+rustls+adblock 0.13.6+sqlite WAL, arch={})",
            env!("CARGO_PKG_VERSION"),
            std::env::consts::ARCH
        );
        string_to_cstr(ver)
    })
    .unwrap_or_else(|_| string_to_cstr("putair_rust (panic recovered)".to_string()))
}

#[no_mangle]
pub unsafe extern "C" fn putair_init(
    db_path: *const c_char,
    adblock_dir: *const c_char,
    event_cb: Option<PutAirEventCallback>,
    fd_read_cb: Option<FdReadFn>,
    fd_close_cb: Option<FdCloseFn>,
    telemetry_add_cb: Option<TelemetryAddInFlightFn>,
    telemetry_commit_cb: Option<TelemetryCommitChunkFn>,
    telemetry_rollback_cb: Option<TelemetryRollbackFn>,
    telemetry_set_active_flags_cb: Option<TelemetrySetActiveFlagsFn>,
) -> i32 {
    catch_unwind(|| {
        let db = cstr_to_string(db_path);
        let adblock = cstr_to_string(adblock_dir);

        let emit: crate::upload_engine::EventEmitFn = match event_cb {
            Some(cb) => Arc::new(move |json: &str| {
                if let Ok(cs) = CString::new(json) {
                    cb(cs.as_ptr());
                }
            }),
            None => Arc::new(|_| {}),
        };

        let read_fn = fd_read_cb.unwrap_or(fallback_fd_read);
        let close_fn = fd_close_cb.unwrap_or(fallback_fd_close);
        let tel_add = telemetry_add_cb.unwrap_or(fallback_telemetry_add_in_flight);
        let tel_commit = telemetry_commit_cb.unwrap_or(fallback_telemetry_commit_chunk);
        let tel_rollback = telemetry_rollback_cb.unwrap_or(fallback_telemetry_rollback_in_flight);
        let tel_flags = telemetry_set_active_flags_cb.unwrap_or(fallback_telemetry_set_active_flags);

        match PutAirCore::init(
            &db,
            &adblock,
            emit,
            read_fn,
            close_fn,
            tel_add,
            tel_commit,
            tel_rollback,
            tel_flags,
        ) {
            Ok(_) => 0,
            Err(_) => -1,
        }
    })
    .unwrap_or(-2)
}

#[no_mangle]
pub unsafe extern "C" fn putair_start_upload(
    request_json: *const c_char,
    fd: i32,
) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(r#"{"error":"Core not initialized"}"#.to_string());
        };
        let raw = cstr_to_string(request_json);
        let req: StartUploadRequest = match serde_json::from_str(&raw) {
            Ok(r) => r,
            Err(e) => {
                return string_to_cstr(
                    serde_json::json!({ "error": format!("Invalid upload JSON: {}", e) })
                        .to_string(),
                )
            }
        };

        match core.uploader.start_upload(core.runtime.handle(), req, fd) {
            Ok(upload_id) => {
                string_to_cstr(serde_json::json!({ "upload_id": upload_id }).to_string())
            }
            Err(err) => string_to_cstr(serde_json::json!({ "error": err }).to_string()),
        }
    })
    .unwrap_or_else(|_| string_to_cstr(r#"{"error":"panic"}"#.to_string()))
}

#[no_mangle]
pub unsafe extern "C" fn putair_notify_session_heartbeat(
    webview_id: *const c_char,
    session_id: *const c_char,
    active_count: i32,
) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let wvid = cstr_to_string(webview_id);
        let sid = cstr_to_string(session_id);
        if core
            .uploader
            .notify_web_heartbeat(core.runtime.handle(), &wvid, &sid, active_count)
        {
            0
        } else {
            1
        }
    })
    .unwrap_or(-2)
}

#[no_mangle]
pub unsafe extern "C" fn putair_has_active_js_session(webview_id: *const c_char) -> bool {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return false;
        };
        let wvid = cstr_to_string(webview_id);
        core.uploader.has_active_js_session(&wvid)
    })
    .unwrap_or(false)
}

#[no_mangle]
pub unsafe extern "C" fn putair_mark_webview_parked(
    webview_id: *const c_char,
    is_parked: bool,
) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let wvid = cstr_to_string(webview_id);
        if core.uploader.mark_webview_parked(&wvid, is_parked) {
            0
        } else {
            -2
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn putair_set_screen_off(is_screen_off: bool) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        core.uploader.set_screen_off(is_screen_off);
        0
    })
    .unwrap_or(-2)
}

#[no_mangle]
pub unsafe extern "C" fn putair_get_background_proof_json() -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(
                r#"{"parked_webview_ids":[],"parked_webview_count":0,"active_session_count":0,"active_parked_session_count":0,"total_bytes_uploaded_while_parked":0,"screen_is_off":false,"total_bytes_uploaded_while_screen_off":0,"last_chunk_timestamp_ms":0,"sessions":[]}"#
                    .to_string(),
            );
        };
        string_to_cstr(core.uploader.get_background_proof_json())
    })
    .unwrap_or_else(|_| {
        string_to_cstr(
            r#"{"parked_webview_ids":[],"parked_webview_count":0,"active_session_count":0,"active_parked_session_count":0,"total_bytes_uploaded_while_parked":0,"screen_is_off":false,"total_bytes_uploaded_while_screen_off":0,"last_chunk_timestamp_ms":0,"sessions":[]}"#
                .to_string(),
        )
    })
}

#[no_mangle]
pub unsafe extern "C" fn putair_get_active_upload_count() -> u32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return 0;
        };
        core.uploader.get_active_upload_count()
    })
    .unwrap_or(0)
}

#[no_mangle]
pub unsafe extern "C" fn putair_get_notification_summary_json() -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(
                r#"{"activeCount":0,"title":"put in air","text":"Finishing background transfer…","percent":0,"indeterminate":true,"lastCompletedName":"","primaryUploadId":""}"#
                    .to_string(),
            );
        };
        string_to_cstr(core.uploader.get_notification_summary_json())
    })
    .unwrap_or_else(|_| {
        string_to_cstr(
            r#"{"activeCount":0,"title":"put in air","text":"Finishing background transfer…","percent":0,"indeterminate":true,"lastCompletedName":"","primaryUploadId":""}"#
                .to_string(),
        )
    })
}

#[no_mangle]
pub unsafe extern "C" fn putair_get_notification_summary_json_with_telemetry(
    cpp_live_bytes: u64,
    cpp_total_bytes: u64,
    cpp_speed_bps: u64,
) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(
                r#"{"activeCount":0,"title":"put in air","text":"Finishing background transfer…","percent":0,"indeterminate":true,"lastCompletedName":"","primaryUploadId":""}"#
                    .to_string(),
            );
        };
        string_to_cstr(core.uploader.get_notification_summary_json_with_telemetry(
            cpp_live_bytes,
            cpp_total_bytes,
            cpp_speed_bps,
        ))
    })
    .unwrap_or_else(|_| {
        string_to_cstr(
            r#"{"activeCount":0,"title":"put in air","text":"Finishing background transfer…","percent":0,"indeterminate":true,"lastCompletedName":"","primaryUploadId":""}"#
                .to_string(),
        )
    })
}

#[no_mangle]
pub unsafe extern "C" fn putair_control_upload(upload_id: *const c_char, action: i32) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let id = cstr_to_string(upload_id);
        if core.uploader.control_upload(&id, action) {
            0
        } else {
            -2
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn putair_resume_after_captcha(
    upload_id: *const c_char,
    fresh_cookies: *const c_char,
) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let id = cstr_to_string(upload_id);
        let cookies = cstr_to_string(fresh_cookies);
        if core.uploader.resume_after_captcha(&id, &cookies) {
            0
        } else {
            -2
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn putair_set_tor_mode(
    enabled: i32,
    socks_host: *const c_char,
    socks_port: u16,
) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let host = cstr_to_string(socks_host);
        let mut cfg = core.tor_cfg.write();
        cfg.enabled = enabled != 0;
        if !host.is_empty() {
            cfg.socks_host = host;
        }
        if socks_port > 0 {
            cfg.socks_port = socks_port;
        }
        0
    })
    .unwrap_or(-2)
}

#[no_mangle]
pub unsafe extern "C" fn putair_adblock_check(
    url: *const c_char,
    source_url: *const c_char,
    request_type: *const c_char,
) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(r#"{"matched":false,"important":false}"#.to_string());
        };
        let u = cstr_to_string(url);
        let s = cstr_to_string(source_url);
        let rt = cstr_to_string(request_type);
        let res = core.adblock.check_network_url(&u, &s, &rt);
        string_to_cstr(serde_json::to_string(&res).unwrap_or_else(|_| r#"{"matched":false}"#.into()))
    })
    .unwrap_or_else(|_| string_to_cstr(r#"{"matched":false}"#.to_string()))
}

#[no_mangle]
pub unsafe extern "C" fn putair_adblock_cosmetic(url: *const c_char) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(
                r#"{"hide_selectors":[],"injected_script":"","generichide":false}"#.to_string(),
            );
        };
        let u = cstr_to_string(url);
        let res = core.adblock.get_cosmetic_resources(&u);
        string_to_cstr(serde_json::to_string(&res).unwrap_or_else(|_| {
            r#"{"hide_selectors":[],"injected_script":"","generichide":false}"#.into()
        }))
    })
    .unwrap_or_else(|_| {
        string_to_cstr(
            r#"{"hide_selectors":[],"injected_script":"","generichide":false}"#.to_string(),
        )
    })
}

#[no_mangle]
pub unsafe extern "C" fn putair_update_adblock_lists(force: i32) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let tor = core.tor_cfg.read().clone();
        let adblock = Arc::clone(&core.adblock);
        core.runtime.spawn(async move {
            let _ = adblock
                .update_lists_if_stale(force != 0, tor.enabled, &tor.socks_host, tor.socks_port)
                .await;
        });
        0
    })
    .unwrap_or(-2)
}

#[no_mangle]
pub unsafe extern "C" fn putair_set_site_adblock(host: *const c_char, enabled: i32) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let h = cstr_to_string(host);
        match core.adblock.set_site_enabled(&h, enabled != 0) {
            Ok(_) => 0,
            Err(_) => -2,
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn putair_is_site_adblock_enabled(host: *const c_char) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return 1;
        };
        let h = cstr_to_string(host);
        if core.adblock.is_site_enabled(&h) {
            1
        } else {
            0
        }
    })
    .unwrap_or(1)
}

#[no_mangle]
pub unsafe extern "C" fn putair_get_all_site_adblock_json() -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr("{}".to_string());
        };
        let map = core.adblock.all_site_overrides();
        string_to_cstr(serde_json::to_string(&map).unwrap_or_else(|_| "{}".into()))
    })
    .unwrap_or_else(|_| string_to_cstr("{}".to_string()))
}

#[no_mangle]
pub unsafe extern "C" fn putair_favorites_json() -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr("[]".to_string());
        };
        let list = core.db.get_favorites().unwrap_or_default();
        string_to_cstr(serde_json::to_string(&list).unwrap_or_else(|_| "[]".into()))
    })
    .unwrap_or_else(|_| string_to_cstr("[]".to_string()))
}

#[no_mangle]
pub unsafe extern "C" fn putair_upsert_favorite(
    id: *const c_char,
    title: *const c_char,
    url: *const c_char,
    icon_path: *const c_char,
    position: i32,
) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(r#"{"error":"Core not initialized"}"#.to_string());
        };
        let id_s = cstr_to_string(id);
        let title_s = cstr_to_string(title);
        let url_s = cstr_to_string(url);
        let icon_s = cstr_to_string(icon_path);
        match core
            .db
            .upsert_favorite(&id_s, &title_s, &url_s, &icon_s, position)
        {
            Ok(rec) => string_to_cstr(serde_json::to_string(&rec).unwrap_or_else(|_| "{}".into())),
            Err(e) => string_to_cstr(
                serde_json::json!({ "error": format!("SQLite error: {}", e) }).to_string(),
            ),
        }
    })
    .unwrap_or_else(|_| string_to_cstr(r#"{"error":"panic"}"#.to_string()))
}

#[no_mangle]
pub unsafe extern "C" fn putair_delete_favorite(id: *const c_char) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let id_s = cstr_to_string(id);
        match core.db.delete_favorite(&id_s) {
            Ok(_) => 0,
            Err(_) => -2,
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn putair_fetch_favicon_async(
    favorite_id: *const c_char,
    page_url: *const c_char,
    dest_path: *const c_char,
) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let fid = cstr_to_string(favorite_id);
        let url = cstr_to_string(page_url);
        let dst = cstr_to_string(dest_path);
        let tor = core.tor_cfg.read().clone();
        let db = Arc::clone(&core.db);
        let emit = Arc::clone(&core.emit_event);

        core.runtime.spawn(async move {
            if let Ok(saved_path) = AdblockEngine::fetch_favicon_to_file(
                &url,
                &dst,
                tor.enabled,
                &tor.socks_host,
                tor.socks_port,
            )
            .await
            {
                let _ = db.update_favorite_icon(&fid, &saved_path);
                let payload = serde_json::json!({
                    "type": "favicon_ready",
                    "favorite_id": fid,
                    "icon_path": saved_path
                })
                .to_string();
                (emit)(&payload);
            }
        });
        0
    })
    .unwrap_or(-2)
}

#[no_mangle]
pub unsafe extern "C" fn putair_get_history_json(section_filter: *const c_char) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr("[]".to_string());
        };
        let section = cstr_to_string(section_filter);
        let list = core.db.query_section(&section).unwrap_or_default();
        string_to_cstr(serde_json::to_string(&list).unwrap_or_else(|_| "[]".into()))
    })
    .unwrap_or_else(|_| string_to_cstr("[]".to_string()))
}

#[no_mangle]
pub unsafe extern "C" fn putair_delete_history(upload_id: *const c_char) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let id = cstr_to_string(upload_id);
        if core.uploader.delete_upload(&id) {
            0
        } else {
            -2
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn putair_report_external_upload_progress(
    webview_id: *const c_char,
    picked_file_id: *const c_char,
    file_name: *const c_char,
    target_url: *const c_char,
    delta_bytes: u64,
    body_size: u64,
    expected_total_bytes: u64,
    is_single_shot: bool,
    is_done: bool,
    is_failed: bool,
) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(r#"{"error":"PutAirCore not initialized"}"#.to_string());
        };
        let wvid = cstr_to_string(webview_id);
        let pid = cstr_to_string(picked_file_id);
        let fname = cstr_to_string(file_name);
        let url = cstr_to_string(target_url);
        let rt_handle = core.runtime.handle().clone();
        match core.uploader.report_external_upload_progress(
            &rt_handle,
            &wvid,
            &pid,
            &fname,
            &url,
            delta_bytes,
            body_size,
            expected_total_bytes,
            is_single_shot,
            is_done,
            is_failed,
        ) {
            Ok(upload_id) => {
                string_to_cstr(serde_json::json!({ "upload_id": upload_id }).to_string())
            }
            Err(err) => string_to_cstr(serde_json::json!({ "error": err }).to_string()),
        }
    })
    .unwrap_or_else(|_| {
        string_to_cstr(r#"{"error":"panic in putair_report_external_upload_progress"}"#.to_string())
    })
}

#[no_mangle]
pub unsafe extern "C" fn putair_observe_http_upload(
    webview_id: *const c_char,
    method: *const c_char,
    url: *const c_char,
    content_length: i64,
    content_type: *const c_char,
    content_range: *const c_char,
    upload_offset: i64,
) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(r#"{"error":"PutAirCore not initialized"}"#.to_string());
        };
        let wvid = cstr_to_string(webview_id);
        let m = cstr_to_string(method);
        let u = cstr_to_string(url);
        let ct = cstr_to_string(content_type);
        let cr = cstr_to_string(content_range);
        let rt_handle = core.runtime.handle().clone();
        match core.uploader.observe_http_upload(
            &rt_handle,
            &wvid,
            &m,
            &u,
            content_length,
            &ct,
            &cr,
            upload_offset,
        ) {
            Ok(Some(upload_id)) => {
                string_to_cstr(serde_json::json!({ "upload_id": upload_id }).to_string())
            }
            Ok(None) => string_to_cstr(r#"{"ignored":true}"#.to_string()),
            Err(err) => string_to_cstr(serde_json::json!({ "error": err }).to_string()),
        }
    })
    .unwrap_or_else(|_| {
        string_to_cstr(r#"{"error":"panic in putair_observe_http_upload"}"#.to_string())
    })
}

#[no_mangle]
pub unsafe extern "C" fn putair_on_native_upload_observed(
    webview_id: *const c_char,
    url: *const c_char,
    method: *const c_char,
    content_length: u64,
    content_range: *const c_char,
) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(r#"{"error":"PutAirCore not initialized"}"#.to_string());
        };
        let wvid = cstr_to_string(webview_id);
        let u = cstr_to_string(url);
        let m = cstr_to_string(method);
        let cr = cstr_to_string(content_range);
        let rt_handle = core.runtime.handle().clone();
        match core.uploader.on_native_upload_observed(
            &rt_handle,
            &wvid,
            &u,
            &m,
            content_length,
            &cr,
        ) {
            Ok(upload_id) => {
                string_to_cstr(serde_json::json!({ "upload_id": upload_id }).to_string())
            }
            Err(err) => string_to_cstr(serde_json::json!({ "error": err }).to_string()),
        }
    })
    .unwrap_or_else(|_| {
        string_to_cstr(r#"{"error":"panic in putair_on_native_upload_observed"}"#.to_string())
    })
}

#[no_mangle]
pub unsafe extern "C" fn putair_register_picked_file(
    webview_id: *const c_char,
    picked_file_id: *const c_char,
    file_name: *const c_char,
    total_bytes: u64,
) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let wvid = cstr_to_string(webview_id);
        let pid = cstr_to_string(picked_file_id);
        let fname = cstr_to_string(file_name);
        if core
            .uploader
            .register_picked_file(&wvid, &pid, &fname, total_bytes)
        {
            0
        } else {
            -2
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn putair_clear_picked_file(webview_id: *const c_char) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let wvid = cstr_to_string(webview_id);
        if core.uploader.clear_picked_file(&wvid) {
            0
        } else {
            1
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn putair_has_pending_picked_file_for_webview(
    webview_id: *const c_char,
) -> bool {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return false;
        };
        let wvid = cstr_to_string(webview_id);
        core.uploader.has_pending_picked_file_for_webview(&wvid)
    })
    .unwrap_or(false)
}

#[no_mangle]
pub unsafe extern "C" fn putair_set_webview_host(
    webview_id: *const c_char,
    host: *const c_char,
) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let wvid = cstr_to_string(webview_id);
        let h = cstr_to_string(host);
        if core.uploader.set_webview_host(&wvid, &h) {
            0
        } else {
            -2
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn putair_free_string(ptr_in: *mut c_char) {
    let _ = catch_unwind(|| {
        if !ptr_in.is_null() {
            let _ = CString::from_raw(ptr_in);
        }
    });
}

#[no_mangle]
pub unsafe extern "C" fn putair_shutdown() {
    let _ = catch_unwind(|| {
        if let Some(core) = PutAirCore::get() {
            core.uploader.cancel_all();
        }
    });
}

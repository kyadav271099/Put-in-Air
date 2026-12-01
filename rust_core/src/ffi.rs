use crate::upload_engine::{FdCloseFn, FdReadFn, StartUploadRequest};
use crate::PutAirCore;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::panic::catch_unwind;
use std::sync::Arc;

pub type PutAirEventCallback = extern "C" fn(event_json: *const c_char);

unsafe fn cstr_to_string(ptr: *const c_char) -> String {
    if ptr.is_null() {
        return String::new();
    }
    CStr::from_ptr(ptr).to_string_lossy().into_owned()
}

fn string_to_cstr(s: String) -> *mut c_char {
    CString::new(s)
        .unwrap_or_else(|_| CString::new("{}").unwrap())
        .into_raw()
}

#[no_mangle]
pub unsafe extern "C" fn rust_putair_init(
    db_path: *const c_char,
    adblock_dir: *const c_char,
    event_cb: Option<PutAirEventCallback>,
    fd_read_cb: Option<FdReadFn>,
    fd_close_cb: Option<FdCloseFn>,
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

        extern "C" fn fallback_fd_read(fd: i32, offset: u64, dst: *mut u8, len: u64) -> i64 {
            unsafe { libc::pread(fd, dst as *mut libc::c_void, len as usize, offset as libc::off_t) as i64 }
        }
        extern "C" fn fallback_fd_close(fd: i32) {
            if fd >= 0 {
                unsafe {
                    libc::close(fd);
                }
            }
        }

        let read_fn = fd_read_cb.unwrap_or(fallback_fd_read);
        let close_fn = fd_close_cb.unwrap_or(fallback_fd_close);

        match PutAirCore::init(&db, &adblock, emit, read_fn, close_fn) {
            Ok(_) => 0,
            Err(_) => -1,
        }
    })
    .unwrap_or(-2)
}

#[no_mangle]
pub unsafe extern "C" fn rust_putair_start_upload(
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
pub unsafe extern "C" fn rust_putair_control_upload(upload_id: *const c_char, action: i32) -> i32 {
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
pub unsafe extern "C" fn rust_putair_resume_after_captcha(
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
pub unsafe extern "C" fn rust_putair_set_tor_mode(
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
pub unsafe extern "C" fn rust_putair_adblock_check(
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
pub unsafe extern "C" fn rust_putair_adblock_cosmetic(url: *const c_char) -> *mut c_char {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return string_to_cstr(r#"{"hide_selectors":[],"injected_script":"","generichide":false}"#.to_string());
        };
        let u = cstr_to_string(url);
        let res = core.adblock.get_cosmetic_resources(&u);
        string_to_cstr(
            serde_json::to_string(&res)
                .unwrap_or_else(|_| r#"{"hide_selectors":[],"injected_script":"","generichide":false}"#.into()),
        )
    })
    .unwrap_or_else(|_| string_to_cstr(r#"{"hide_selectors":[],"injected_script":"","generichide":false}"#.to_string()))
}

#[no_mangle]
pub unsafe extern "C" fn rust_putair_update_adblock_lists(force: i32) -> i32 {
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
pub unsafe extern "C" fn rust_putair_get_history_json(section_filter: *const c_char) -> *mut c_char {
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
pub unsafe extern "C" fn rust_putair_delete_history(upload_id: *const c_char) -> i32 {
    catch_unwind(|| {
        let Some(core) = PutAirCore::get() else {
            return -1;
        };
        let id = cstr_to_string(upload_id);
        match core.db.delete(&id) {
            Ok(_) => 0,
            Err(_) => -2,
        }
    })
    .unwrap_or(-3)
}

#[no_mangle]
pub unsafe extern "C" fn rust_putair_free_string(ptr: *mut c_char) {
    if !ptr.is_null() {
        let _ = CString::from_raw(ptr);
    }
}

#[no_mangle]
pub unsafe extern "C" fn rust_putair_shutdown() {
    let _ = catch_unwind(|| {
        if let Some(core) = PutAirCore::get() {
            core.uploader.cancel_all();
        }
    });
}

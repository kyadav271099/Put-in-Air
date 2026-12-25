import re
def sub(path, old, new, count=1):
    s=open(path).read(); n=s.count(old)
    assert n==count, (path, old[:80], n)
    open(path,'w').write(s.replace(old,new))
U='rust_core/src/upload_engine.rs'; H='rust_core/src/history_db.rs'; R='rust_core/src/rclone_bridge.rs'; F='rust_core/src/file_manager_engine.rs'

# Pause/Resume: a cancelled token cannot be reused, so hold it behind a lock and re-arm it.
sub(U,"struct ActiveTaskControl {\n    cancel_token: CancellationToken,","struct ActiveTaskControl {\n    cancel_token: Mutex<CancellationToken>,")
sub(U,"            cancel_token: CancellationToken::new(),\n            paused:","            cancel_token: Mutex::new(CancellationToken::new()),\n            paused:")
sub(U,"ctrl.cancel_token.cancel();","ctrl.cancel_token.lock().cancel();",3)
sub(U,"let parent_cancel = control.cancel_token.clone();","let parent_cancel = control.cancel_token.lock().clone();")
s=open(U).read()
s=s.replace("resume_notify.notify_waiters();","resume_notify.notify_one();")
s,n=re.subn(r"(session\.user_paused\.store\(false, Ordering::SeqCst\);\n(?:[^\n]*\n){2,3}?\s*for ctrl in &controls \{\n)(\s*)(ctrl\.paused\.store\(false, Ordering::SeqCst\);\n\s*ctrl\.resume_notify\.notify_one\(\);)",
  lambda m: m.group(1)+m.group(2)+"{\n"+m.group(2)+"    let mut token = ctrl.cancel_token.lock();\n"+m.group(2)+"    if token.is_cancelled() {\n"+m.group(2)+"        *token = CancellationToken::new();\n"+m.group(2)+"    }\n"+m.group(2)+"}\n"+m.group(2)+m.group(3), s)
print('rearm sites',n)
s,n1=re.subn(r"let Some\(chunk_permit\) = acquired_permit else \{\n\s*if control\.paused\.load\(Ordering::SeqCst\)\n\s*\|\| session\.user_paused\.load\(Ordering::SeqCst\)\n\s*\{\n\s*continue;\n\s*\}\n\s*break;\n\s*\};",
"let Some(chunk_permit) = acquired_permit else {\n                if session.user_cancelled.load(Ordering::SeqCst) {\n                    break;\n                }\n                continue;\n            };",s)
s,n2=re.subn(r"if control\.paused\.load\(Ordering::SeqCst\)\n\s*\|\| session\.user_paused\.load\(Ordering::SeqCst\)\n\s*\{\n\s*session\.in_flight_bytes\.lock\(\)\.insert\(chunk_key\.clone\(\), 0\);\n\s*current_offset = 0;\n\s*continue;\n\s*\}\n\s*break;",
"if session.user_cancelled.load(Ordering::SeqCst) {\n                        break;\n                    }\n                    session.in_flight_bytes.lock().insert(chunk_key.clone(), 0);\n                    current_offset = 0;\n                    continue;",s)
assert n1==1 and n2==1,(n1,n2)
# Resume with nothing to resume must not pretend to be active
s,n3=re.subn(r"(// RESUME entire unified session[^\n]*\n)",r'''\1                if maybe_session.is_none() {
                    let _ = self.db.update_status_and_log(
                        clean_id,
                        "FAILED",
                        "Upload was interrupted. Select the file again to restart.",
                        None,
                        None,
                        None,
                    );
                    self.emit_status_event(clean_id, "FAILED", "Upload was interrupted");
                    return false;
                }
''',s); assert n3==1
# Do not follow redirects from a public server into the local network
old="        if use_http1 {\n            builder = builder.http1_only();\n        }\n"
assert s.count(old)==1
s=s.replace(old, old+'''
        builder = builder.redirect(reqwest::redirect::Policy::custom(|attempt| {
            let changed_host = attempt
                .previous()
                .last()
                .map_or(false, |prev| prev.host_str() != attempt.url().host_str());
            if attempt.previous().len() > 10 || (changed_host && is_local_network_url(attempt.url())) {
                attempt.stop()
            } else {
                attempt.follow()
            }
        }));
''')
old="fn is_auxiliary_thumbnail_or_metadata("
s=s.replace(old,'''fn is_local_network_url(url: &Url) -> bool {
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

'''+old,1)
# Honest wording: the hash is computed on the phone, never compared with the server copy
s=s.replace('"HTTP {} verified — SHA-256 {}"','"HTTP {} accepted, local SHA-256 {}"')
open(U,'w').write(s)

# Uploads left over from a previous app run cannot continue
sub(H,"        let _ = db.purge_synthetic_test_records();\n","        let _ = db.purge_synthetic_test_records();\n        let _ = db.fail_interrupted_uploads();\n")
sub(H,"    pub fn now_ms() -> i64 {",'''    /// The file handle of an unfinished upload is lost when the app process ends.
    pub fn fail_interrupted_uploads(&self) -> rusqlite::Result<usize> {
        let conn = self.conn.lock();
        conn.execute(
            "UPDATE upload_history
             SET status = 'FAILED', speed_bps = 0, eta_seconds = 0, updated_at_ms = ?1,
                 last_error = 'Interrupted when the app closed. Select the file again to restart.'
             WHERE status IN ('ACTIVE', 'QUEUED', 'PAUSED', 'CAPTCHA_REQUIRED', 'Uploading')",
            params![Self::now_ms()],
        )
    }

    pub fn now_ms() -> i64 {''')

# Tor for rclone: the field is HTTPProxy and only counts before the first request
sub(R,"static RCLONE_INITIALIZED_ONCE: AtomicBool = AtomicBool::new(false);\n",'''static RCLONE_INITIALIZED_ONCE: AtomicBool = AtomicBool::new(false);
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
''')
sub(R,"        RCLONE_INITIALIZED_ONCE.store(true, AtomicOrdering::Release);\n        apply_fast_rclone_options();\n",'''        RCLONE_INITIALIZED_ONCE.store(true, AtomicOrdering::Release);
        if RCLONE_ACTIVE_PROXY.read().is_none() {
            match rpc_sync("options/set", &json!({ "main": { "HTTPProxy": proxy_str } })) {
                Ok(_) => *RCLONE_ACTIVE_PROXY.write() = Some(proxy_str.clone()),
                Err(e) => log::warn!("PutAirRclone: could not set proxy: {}", e),
            }
        }
        apply_fast_rclone_options();
''')
sub(R,"pub fn rpc_sync(method: &str, input: &Value) -> Result<Value, String> {\n",'''pub fn rpc_sync(method: &str, input: &Value) -> Result<Value, String> {
    if !works_offline(method) && tor_needs_restart() {
        return Err("Tor was switched on. Close and reopen the app to use cloud files over Tor.".to_string());
    }
''')
s=open(R).read()
a=s.index("    // Also notify rclone RC options subsystem cleanly")
b=s.index("    Ok(())\n}\n",a)
s=s[:a]+'''    // Transfers already running were not started over Tor, so stop them.
    if tor_needs_restart() {
        if let Ok(list) = rpc("job/list", json!({})).await {
            let ids = list.get("runningIds").or_else(|| list.get("jobids"));
            for id in ids.and_then(|v| v.as_array()).into_iter().flatten().filter_map(|v| v.as_u64()) {
                let _ = stop_job(id).await;
            }
        }
    }

'''+s[b:]
open(R,'w').write(s)

# Rename must not replace an existing file
sub(R,"    if is_local_remote(remote) {\n        return local_rename(old_path, new_path).await;\n    }\n",'''    if old_path == new_path {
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
''')
# Never let a Tor toggle start rclone before it has its config paths
sub(F,"    pub fn sync_proxy_from_tor(self: &Arc<Self>) {\n",'''    pub fn sync_proxy_from_tor(self: &Arc<Self>) {
        if !self.rclone_initialized.load(AtomicOrdering::Acquire) {
            return;
        }
''')

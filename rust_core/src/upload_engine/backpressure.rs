// Keeps the upload progress close to what Orbot has really taken from the app.

/// Unsent bytes the kernel may queue on a proxy connection. Without a cap it queues several MB.
#[cfg(any(target_os = "linux", target_os = "android"))]
const PROXY_NOTSENT_LOWAT_BYTES: libc::c_int = 128 * 1024;

/// Caps the kernel send queue of this process's loopback TCP connections, which is how it reaches
/// Orbot. reqwest has no option for this and does not expose its sockets, so find them here.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn limit_loopback_send_queue() {
    use std::mem::ManuallyDrop;
    use std::net::TcpStream;
    use std::os::fd::{FromRawFd, RawFd};

    let Ok(entries) = std::fs::read_dir("/proc/self/fd") else {
        log::warn!("PutAirUpload: cannot list sockets; progress may run ahead of Tor");
        return;
    };
    for fd in entries.flatten().filter_map(|e| e.file_name().to_str()?.parse::<RawFd>().ok()) {
        // Borrowed only: ManuallyDrop stops this from closing a descriptor it does not own.
        let socket = ManuallyDrop::new(unsafe { TcpStream::from_raw_fd(fd) });
        if !socket.peer_addr().is_ok_and(|peer| peer.ip().is_loopback()) {
            continue;
        }
        let rc = unsafe {
            libc::setsockopt(
                fd,
                libc::IPPROTO_TCP,
                libc::TCP_NOTSENT_LOWAT,
                (&PROXY_NOTSENT_LOWAT_BYTES as *const libc::c_int).cast(),
                std::mem::size_of::<libc::c_int>() as libc::socklen_t,
            )
        };
        if rc != 0 {
            let error = std::io::Error::last_os_error();
            log::warn!("PutAirUpload: TCP_NOTSENT_LOWAT failed: {}", error);
        }
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn limit_loopback_send_queue() {}

impl UploadEngine {
    /// True while the page's own requests are still open, going by its recent heartbeats.
    fn page_has_open_upload(&self, webview_id: &str) -> bool {
        let now = HistoryDb::now_ms();
        self.active_js_heartbeats.lock().get(webview_id).is_some_and(|&(count, at)| {
            count > 0 && now.saturating_sub(at) <= JS_HEARTBEAT_FRESH_MS
        })
    }
}

/// Bytes counted as sent can still be queued in Orbot or Tor, so only the server's reply
/// may take a request past 99%. Returns the (delta, total) to show.
fn hold_back_until_reply(delta: u64, sent: u64, len: u64) -> (u64, u64) {
    let cap = len - len.div_ceil(100);
    let shown = sent.min(cap);
    (shown - sent.saturating_sub(delta).min(cap), shown)
}

// Drives the real CountingBodyStream through a slow SOCKS5 proxy (a stand-in for Orbot).
#[cfg(all(test, any(target_os = "linux", target_os = "android")))]
mod backpressure_tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    extern "C" fn zeros(_fd: i32, _offset: u64, buf: *mut u8, len: u64) -> i64 {
        unsafe { std::ptr::write_bytes(buf, 0, len as usize) };
        len as i64
    }

    #[test]
    fn progress_stops_at_99_percent_until_the_reply() {
        assert_eq!(hold_back_until_reply(10, 50, 100), (10, 50));
        assert_eq!(hold_back_until_reply(10, 100, 100), (9, 99));
        assert_eq!(hold_back_until_reply(1, 100, 100), (0, 99));
        assert_eq!(hold_back_until_reply(1, 1, 1), (0, 0));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn upload_lead_stays_small_behind_a_slow_proxy() {
        let total: u64 = 12 * 1024 * 1024;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let sent = Arc::new(AtomicU64::new(0));
        let seen_by_proxy = Arc::clone(&sent);

        let proxy = tokio::spawn(async move {
            let (mut s, _) = listener.accept().await.unwrap();
            let mut b = [0u8; 512];
            s.read_exact(&mut b[..2]).await.unwrap(); // SOCKS greeting
            let methods = b[1] as usize;
            s.read_exact(&mut b[..methods]).await.unwrap();
            s.write_all(&[5, 0]).await.unwrap();
            s.read_exact(&mut b[..5]).await.unwrap(); // CONNECT to a domain name
            let rest = b[4] as usize + 2;
            s.read_exact(&mut b[..rest]).await.unwrap();
            s.write_all(&[5, 0, 0, 1, 0, 0, 0, 0, 0, 0]).await.unwrap();

            // Read about 2 MiB/s so the sender is always faster than the proxy.
            let mut chunk = vec![0u8; 32 * 1024];
            let (mut received, mut lead) = (0u64, 0u64);
            while received < total {
                let n = s.read(&mut chunk).await.unwrap();
                if n == 0 {
                    break;
                }
                received += n as u64;
                lead = lead.max(seen_by_proxy.load(Ordering::Relaxed).saturating_sub(received));
                tokio::time::sleep(Duration::from_millis(15)).await;
            }
            let reply = b"HTTP/1.1 200 OK\r\ncontent-length: 0\r\nconnection: close\r\n\r\n";
            let _ = s.write_all(reply).await;
            lead
        });

        let shown = Arc::new(AtomicU64::new(0));
        let shown_by_app = Arc::clone(&shown);
        let stream = CountingBodyStream {
            fd: 0,
            fd_read: zeros,
            offset: 0,
            end_offset: total,
            prefix: None,
            suffix: None,
            sent_counter: Arc::clone(&sent),
            last_activity_ms: Arc::new(AtomicU64::new(0)),
            body_writing_active: Arc::new(AtomicBool::new(true)),
            body_finished_ms: Arc::new(AtomicU64::new(0)),
            start_instant: Instant::now(),
            hasher: Arc::new(Mutex::new(Sha256::new())),
            cancel_token: CancellationToken::new(),
            on_slice_sent: Arc::new(move |delta, _| {
                shown_by_app.fetch_add(delta, Ordering::Relaxed);
            }),
        };
        let client = Client::builder()
            .http1_only()
            .tcp_nodelay(true)
            .tcp_user_timeout(None)
            .proxy(Proxy::all(format!("socks5h://{}", addr)).unwrap())
            .build()
            .unwrap();
        let response = client
            .post("http://example.onion/upload")
            .header(CONTENT_LENGTH, total)
            .body(Body::wrap_stream(stream))
            .send()
            .await
            .unwrap();
        assert!(response.status().is_success());

        let lead = proxy.await.unwrap();
        println!("max lead over the proxy: {} KiB", lead / 1024);
        assert!(lead < 1024 * 1024, "progress ran {} KiB ahead", lead / 1024);
        assert_eq!(shown.load(Ordering::Relaxed), total - total.div_ceil(100));
    }

    extern "C" fn no_close(_: i32) {}
    extern "C" fn no_add(_: *const c_char, _: u64, _: u64, _: *const c_char, _: *const c_char,
        _: u64, _: u64, _: bool, _: u64, _: bool, _: u64, _: u64) {}
    extern "C" fn no_commit(_: *const c_char, _: u64, _: u64, _: u64) {}
    extern "C" fn no_rollback(_: *const c_char, _: u64) {}
    extern "C" fn no_flags(_: u32, _: bool) {}

    // A browser-sent upload: every byte is reported, but the page has not had the reply yet.
    #[tokio::test(flavor = "multi_thread")]
    async fn browser_upload_is_not_completed_before_the_reply() {
        let dir = std::env::temp_dir().join(format!("putair-test-{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let db = Arc::new(HistoryDb::open(dir.join("h.db")).unwrap());
        let adblock = Arc::new(AdblockEngine::load_from_dir(&dir, Arc::clone(&db)));
        let tor = Arc::new(RwLock::new(TorConfig {
            enabled: false,
            socks_host: "127.0.0.1".to_string(),
            socks_port: 9050,
        }));
        let engine = Arc::new(UploadEngine::new(
            Arc::clone(&db), adblock, tor, Arc::new(|_| {}), zeros, no_close, no_add, no_commit,
            no_rollback, no_flags,
        ));
        let rt = tokio::runtime::Handle::current();
        let size: u64 = 10_000_000;
        let report = |delta: u64| {
            engine
                .report_external_upload_progress(&rt, "wv", "", "video.mp4",
                    "https://example.com/upload", delta, size, size, false, false, false)
                .unwrap()
        };
        let status = |id: &str| db.get_by_id(id).unwrap().unwrap().status;

        engine.notify_web_heartbeat(&rt, "wv", "page", 1);
        report(0);
        let id = report(size * 99 / 100);
        tokio::time::sleep(Duration::from_millis(3500)).await;
        assert_ne!(status(&id), "COMPLETED", "completed while the request was still open");

        // The reply arrives: the page reports the rest and that nothing is open.
        report(size - size * 99 / 100);
        engine.notify_web_heartbeat(&rt, "wv", "page", 0);
        tokio::time::sleep(Duration::from_millis(3500)).await;
        assert_eq!(status(&id), "COMPLETED");
        let _ = std::fs::remove_dir_all(&dir);
    }
}

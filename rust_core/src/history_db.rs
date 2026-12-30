use parking_lot::Mutex;
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UploadHistoryRecord {
    pub id: String,
    pub request_id: String,
    #[serde(default)]
    pub webview_id: String,
    #[serde(default)]
    pub picked_file_id: String,
    #[serde(default)]
    pub parent_session_id: String,
    pub aggregation_key: String,
    #[serde(default)]
    pub root_domain: String,
    pub file_name: String,
    pub target_url: String,
    pub http_method: String,
    pub mime_type: String,
    pub status: String, // ACTIVE, QUEUED, PAUSED, CAPTCHA_REQUIRED, COMPLETED, FAILED, CANCELLED
    pub route_badge: String, // "Tor .onion", "Tor", "Direct"
    pub total_bytes: u64,
    pub uploaded_bytes: u64,
    pub speed_bps: u64,
    pub avg_speed_bps: u64,
    pub eta_seconds: u64,
    pub chunk_index: u32,
    pub total_chunks: u32,
    #[serde(default = "default_chunk_count")]
    pub chunk_count: u32,
    pub sha256_hex: String,
    pub sha256_verified: bool,
    pub last_error: String,
    #[serde(default)]
    pub final_response: String,
    pub autofix_log: Vec<String>,
    #[serde(default)]
    pub bytes_uploaded_while_parked: u64,
    #[serde(default)]
    pub bytes_uploaded_while_screen_off: u64,
    #[serde(default)]
    pub last_chunk_timestamp_ms: i64,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
}

fn default_chunk_count() -> u32 {
    1
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FavoriteRecord {
    pub id: String,
    pub title: String,
    pub url: String,
    pub icon_path: String,
    pub position: i32,
    pub updated_at_ms: i64,
}

const UPLOAD_SELECT_COLS: &str = "
    id, request_id, webview_id, picked_file_id, parent_session_id, aggregation_key, root_domain,
    file_name, target_url, http_method, mime_type, status, route_badge,
    total_bytes, uploaded_bytes, speed_bps, avg_speed_bps, eta_seconds,
    chunk_index, total_chunks, chunk_count, sha256_hex, sha256_verified,
    last_error, final_response, autofix_log_json,
    bytes_uploaded_while_parked, bytes_uploaded_while_screen_off, last_chunk_timestamp_ms,
    created_at_ms, updated_at_ms
";

/// Normalizes a hostname or full URL consistently across Rust and Kotlin:
/// lowercase, strip scheme/path/port, and strip leading `www.`.
pub fn normalize_host(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let without_scheme = match trimmed.find("://") {
        Some(idx) => &trimmed[idx + 3..],
        None => trimmed,
    };
    let authority = without_scheme
        .split(&['/', '?', '#'][..])
        .next()
        .unwrap_or("");
    let after_userinfo = authority.rsplit('@').next().unwrap_or(authority);
    let host_only = if after_userinfo.starts_with('[') {
        after_userinfo
            .trim_start_matches('[')
            .split(']')
            .next()
            .unwrap_or("")
    } else {
        after_userinfo.split(':').next().unwrap_or("")
    };
    let lower = host_only.to_ascii_lowercase();
    lower.strip_prefix("www.").unwrap_or(&lower).to_string()
}

/// Extracts the registrable root domain (eTLD+1) from a hostname or full URL.
/// Example: `https://zrh-storage.proton.me/storage/blocks` -> `proton.me`.
pub fn extract_root_domain(raw: &str) -> String {
    let host = normalize_host(raw);
    if host.is_empty() || host == "localhost" || host.contains(':') {
        return host;
    }
    if host.chars().all(|c| c.is_ascii_digit() || c == '.') {
        return host;
    }
    let parts: Vec<&str> = host.split('.').filter(|p| !p.is_empty()).collect();
    if parts.len() <= 2 {
        return host;
    }
    let last_two = format!("{}.{}", parts[parts.len() - 2], parts[parts.len() - 1]);
    let is_multi_part_tld = matches!(
        last_two.as_str(),
        "co.uk"
            | "org.uk"
            | "ac.uk"
            | "gov.uk"
            | "com.au"
            | "net.au"
            | "org.au"
            | "co.jp"
            | "ne.jp"
            | "or.jp"
            | "com.br"
            | "com.mx"
            | "co.in"
            | "com.sg"
            | "co.nz"
            | "co.za"
            | "com.cn"
            | "com.tw"
            | "com.hk"
    );
    if is_multi_part_tld && parts.len() >= 3 {
        format!("{}.{}", parts[parts.len() - 3], last_two)
    } else {
        last_two
    }
}

pub struct HistoryDb {
    conn: Mutex<Connection>,
}

impl HistoryDb {
    pub fn open<P: AsRef<Path>>(db_path: P) -> rusqlite::Result<Self> {
        if let Some(parent) = db_path.as_ref().parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let conn = Connection::open(db_path)?;
        conn.execute_batch(
            "
            PRAGMA journal_mode = WAL;
            PRAGMA synchronous = NORMAL;
            PRAGMA temp_store = MEMORY;
            PRAGMA busy_timeout = 5000;

            CREATE TABLE IF NOT EXISTS upload_history (
                id TEXT PRIMARY KEY NOT NULL,
                request_id TEXT NOT NULL DEFAULT '',
                webview_id TEXT NOT NULL DEFAULT '',
                picked_file_id TEXT NOT NULL DEFAULT '',
                parent_session_id TEXT NOT NULL DEFAULT '',
                aggregation_key TEXT NOT NULL DEFAULT '',
                root_domain TEXT NOT NULL DEFAULT '',
                file_name TEXT NOT NULL,
                target_url TEXT NOT NULL,
                http_method TEXT NOT NULL DEFAULT 'POST',
                mime_type TEXT NOT NULL DEFAULT 'application/octet-stream',
                status TEXT NOT NULL DEFAULT 'ACTIVE',
                route_badge TEXT NOT NULL DEFAULT 'Direct',
                total_bytes INTEGER NOT NULL DEFAULT 0,
                uploaded_bytes INTEGER NOT NULL DEFAULT 0,
                speed_bps INTEGER NOT NULL DEFAULT 0,
                avg_speed_bps INTEGER NOT NULL DEFAULT 0,
                eta_seconds INTEGER NOT NULL DEFAULT 0,
                chunk_index INTEGER NOT NULL DEFAULT 1,
                total_chunks INTEGER NOT NULL DEFAULT 1,
                chunk_count INTEGER NOT NULL DEFAULT 1,
                sha256_hex TEXT NOT NULL DEFAULT '',
                sha256_verified INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                final_response TEXT NOT NULL DEFAULT '',
                autofix_log_json TEXT NOT NULL DEFAULT '[]',
                bytes_uploaded_while_parked INTEGER NOT NULL DEFAULT 0,
                bytes_uploaded_while_screen_off INTEGER NOT NULL DEFAULT 0,
                last_chunk_timestamp_ms INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS site_adblock_settings (
                host TEXT PRIMARY KEY NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                updated_at_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS favorites (
                id TEXT PRIMARY KEY NOT NULL,
                title TEXT NOT NULL,
                url TEXT NOT NULL,
                icon_path TEXT NOT NULL DEFAULT '',
                position INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL
            );

            CREATE INDEX IF NOT EXISTS idx_favorites_position
                ON favorites(position ASC, updated_at_ms DESC);
            ",
        )?;

        // Idempotent schema migrations for pre-existing WAL SQLite databases
        let _ = conn.execute(
            "ALTER TABLE upload_history ADD COLUMN webview_id TEXT NOT NULL DEFAULT ''",
            [],
        );
        let _ = conn.execute(
            "ALTER TABLE upload_history ADD COLUMN picked_file_id TEXT NOT NULL DEFAULT ''",
            [],
        );
        let _ = conn.execute(
            "ALTER TABLE upload_history ADD COLUMN parent_session_id TEXT NOT NULL DEFAULT ''",
            [],
        );
        let _ = conn.execute(
            "ALTER TABLE upload_history ADD COLUMN root_domain TEXT NOT NULL DEFAULT ''",
            [],
        );
        let _ = conn.execute(
            "ALTER TABLE upload_history ADD COLUMN chunk_count INTEGER NOT NULL DEFAULT 1",
            [],
        );
        let _ = conn.execute(
            "ALTER TABLE upload_history ADD COLUMN final_response TEXT NOT NULL DEFAULT ''",
            [],
        );
        let _ = conn.execute(
            "ALTER TABLE upload_history ADD COLUMN bytes_uploaded_while_parked INTEGER NOT NULL DEFAULT 0",
            [],
        );
        let _ = conn.execute(
            "ALTER TABLE upload_history ADD COLUMN bytes_uploaded_while_screen_off INTEGER NOT NULL DEFAULT 0",
            [],
        );
        let _ = conn.execute(
            "ALTER TABLE upload_history ADD COLUMN last_chunk_timestamp_ms INTEGER NOT NULL DEFAULT 0",
            [],
        );

        conn.execute_batch(
            "
            CREATE INDEX IF NOT EXISTS idx_upload_status_updated
                ON upload_history(status, updated_at_ms DESC);
            CREATE INDEX IF NOT EXISTS idx_upload_agg_key
                ON upload_history(aggregation_key);
            CREATE INDEX IF NOT EXISTS idx_upload_webview_picked_file
                ON upload_history(webview_id, picked_file_id, updated_at_ms DESC);
            CREATE INDEX IF NOT EXISTS idx_upload_webview_session
                ON upload_history(webview_id, parent_session_id, updated_at_ms DESC);
            CREATE INDEX IF NOT EXISTS idx_upload_root_domain
                ON upload_history(webview_id, root_domain, updated_at_ms DESC);
            ",
        )?;

        let db = Self {
            conn: Mutex::new(conn),
        };
        // Startup auto-purge: remove any orphaned Background Proof Test / loopback test rows
        // so synthetic test artifacts never linger in the user's Uploads list.
        let _ = db.purge_synthetic_test_records();
        let _ = db.fail_interrupted_uploads();
        Ok(db)
    }

    /// Removes any synthetic Background Proof Test, localhost loopback test rows,
    /// leftover fake analytics/beacon cards, and stale 0-byte stuck cards from `upload_history`.
    pub fn purge_synthetic_test_records(&self) -> rusqlite::Result<usize> {
        let conn = self.conn.lock();
        let stale_cutoff_ms = Self::now_ms().saturating_sub(180_000);
        conn.execute(
            "DELETE FROM upload_history
             WHERE file_name LIKE 'bg_proof_%'
                OR file_name LIKE 'truncated_%'
                OR target_url LIKE 'http://127.0.0.1:%'
                OR target_url LIKE 'http://localhost:%'
                OR target_url LIKE '%duckduckgo.com%'
                OR target_url LIKE '%/web-grpc/%'
                OR target_url LIKE '%/t/perf%'
                OR target_url LIKE '%/t/webvitals%'
                OR target_url LIKE '%/t/apss_%'
                OR target_url LIKE '%/t/atbsi_%'
                OR target_url LIKE '%/t/tqpae%'
                OR (file_name LIKE '%_upload_%.bin' AND total_bytes < 262144)
                OR ((status = 'ACTIVE' OR status = 'QUEUED' OR status = 'Uploading')
                    AND uploaded_bytes = 0
                    AND created_at_ms < ?1)",
            params![stale_cutoff_ms],
        )
    }

    /// The file handle of an unfinished upload is lost when the app process ends.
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

    pub fn now_ms() -> i64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0)
    }

    // -------------------------------------------------------------------------
    // Persistent Per-Site AdBlock Settings
    // -------------------------------------------------------------------------
    pub fn set_site_adblock(&self, raw_host: &str, enabled: bool) -> rusqlite::Result<()> {
        let host = normalize_host(raw_host);
        if host.is_empty() {
            return Ok(());
        }
        let conn = self.conn.lock();
        conn.execute(
            "
            INSERT INTO site_adblock_settings (host, enabled, updated_at_ms)
            VALUES (?1, ?2, ?3)
            ON CONFLICT(host) DO UPDATE SET
                enabled = excluded.enabled,
                updated_at_ms = excluded.updated_at_ms
            ",
            params![host, if enabled { 1i64 } else { 0i64 }, Self::now_ms()],
        )?;
        Ok(())
    }

    pub fn is_site_adblock_enabled(&self, raw_host: &str) -> rusqlite::Result<bool> {
        let host = normalize_host(raw_host);
        if host.is_empty() {
            return Ok(true);
        }
        let conn = self.conn.lock();
        let mut stmt =
            conn.prepare("SELECT enabled FROM site_adblock_settings WHERE host = ?1")?;
        let mut rows = stmt.query(params![host])?;
        if let Some(row) = rows.next()? {
            Ok(row.get::<_, i64>(0)? != 0)
        } else {
            Ok(true)
        }
    }

    pub fn get_all_site_adblock(&self) -> rusqlite::Result<HashMap<String, bool>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare("SELECT host, enabled FROM site_adblock_settings")?;
        let rows = stmt.query_map([], |row| {
            let host: String = row.get(0)?;
            let enabled: i64 = row.get(1)?;
            Ok((host, enabled != 0))
        })?;
        let mut map = HashMap::new();
        for item in rows {
            if let Ok((k, v)) = item {
                map.insert(k, v);
            }
        }
        Ok(map)
    }

    // -------------------------------------------------------------------------
    // Persistent Browser Home Screen Favorites
    // -------------------------------------------------------------------------
    pub fn get_favorites(&self) -> rusqlite::Result<Vec<FavoriteRecord>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "
            SELECT id, title, url, icon_path, position, updated_at_ms
            FROM favorites
            ORDER BY position ASC, updated_at_ms DESC
            ",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(FavoriteRecord {
                id: row.get(0)?,
                title: row.get(1)?,
                url: row.get(2)?,
                icon_path: row.get(3)?,
                position: row.get(4)?,
                updated_at_ms: row.get(5)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            if let Ok(rec) = r {
                out.push(rec);
            }
        }
        Ok(out)
    }

    pub fn upsert_favorite(
        &self,
        id: &str,
        title: &str,
        url: &str,
        icon_path: &str,
        position: i32,
    ) -> rusqlite::Result<FavoriteRecord> {
        let conn = self.conn.lock();
        let final_id = if id.trim().is_empty() {
            Uuid::new_v4().to_string()
        } else {
            id.trim().to_string()
        };

        let existing_icon: String = conn
            .query_row(
                "SELECT icon_path FROM favorites WHERE id = ?1",
                params![&final_id],
                |row| row.get(0),
            )
            .unwrap_or_default();

        let resolved_pos = if position >= 0 {
            position
        } else {
            let max_pos: i32 = conn
                .query_row(
                    "SELECT COALESCE(MAX(position), -1) FROM favorites",
                    [],
                    |row| row.get(0),
                )
                .unwrap_or(-1);
            max_pos + 1
        };

        let final_icon = if icon_path.trim().is_empty() {
            existing_icon
        } else {
            icon_path.trim().to_string()
        };
        let now = Self::now_ms();
        let clean_title = if title.trim().is_empty() {
            let host = normalize_host(url);
            if host.is_empty() {
                "Site".to_string()
            } else {
                host
            }
        } else {
            title.trim().to_string()
        };
        let clean_url = url.trim().to_string();

        conn.execute(
            "
            INSERT INTO favorites (id, title, url, icon_path, position, updated_at_ms)
            VALUES (?1, ?2, ?3, ?4, ?5, ?6)
            ON CONFLICT(id) DO UPDATE SET
                title = excluded.title,
                url = excluded.url,
                icon_path = excluded.icon_path,
                position = excluded.position,
                updated_at_ms = excluded.updated_at_ms
            ",
            params![&final_id, &clean_title, &clean_url, &final_icon, resolved_pos, now],
        )?;

        Ok(FavoriteRecord {
            id: final_id,
            title: clean_title,
            url: clean_url,
            icon_path: final_icon,
            position: resolved_pos,
            updated_at_ms: now,
        })
    }

    pub fn update_favorite_icon(&self, id: &str, icon_path: &str) -> rusqlite::Result<usize> {
        let conn = self.conn.lock();
        conn.execute(
            "UPDATE favorites SET icon_path = ?2, updated_at_ms = ?3 WHERE id = ?1",
            params![id, icon_path, Self::now_ms()],
        )
    }

    pub fn delete_favorite(&self, id: &str) -> rusqlite::Result<usize> {
        let conn = self.conn.lock();
        conn.execute("DELETE FROM favorites WHERE id = ?1", params![id])
    }

    // -------------------------------------------------------------------------
    // Upload History Persistence & Isolated (webview_id, parent_session_id) Queries
    // -------------------------------------------------------------------------
    pub fn upsert(&self, rec: &UploadHistoryRecord) -> rusqlite::Result<()> {
        let log_json = serde_json::to_string(&rec.autofix_log).unwrap_or_else(|_| "[]".into());
        let conn = self.conn.lock();
        conn.execute(
            "
            INSERT INTO upload_history (
                id, request_id, webview_id, picked_file_id, parent_session_id, aggregation_key, root_domain,
                file_name, target_url, http_method, mime_type, status, route_badge,
                total_bytes, uploaded_bytes, speed_bps, avg_speed_bps, eta_seconds,
                chunk_index, total_chunks, chunk_count, sha256_hex, sha256_verified,
                last_error, final_response, autofix_log_json,
                bytes_uploaded_while_parked, bytes_uploaded_while_screen_off, last_chunk_timestamp_ms,
                created_at_ms, updated_at_ms
            ) VALUES (
                ?1, ?2, ?3, ?4, ?5, ?6, ?7,
                ?8, ?9, ?10, ?11, ?12, ?13,
                ?14, ?15, ?16, ?17, ?18,
                ?19, ?20, ?21, ?22, ?23,
                ?24, ?25, ?26,
                ?27, ?28, ?29,
                ?30, ?31
            )
            ON CONFLICT(id) DO UPDATE SET
                request_id = excluded.request_id,
                webview_id = CASE
                    WHEN excluded.webview_id != '' THEN excluded.webview_id
                    ELSE upload_history.webview_id
                END,
                picked_file_id = CASE
                    WHEN excluded.picked_file_id != '' THEN excluded.picked_file_id
                    ELSE upload_history.picked_file_id
                END,
                parent_session_id = CASE
                    WHEN excluded.parent_session_id != '' THEN excluded.parent_session_id
                    ELSE upload_history.parent_session_id
                END,
                aggregation_key = CASE
                    WHEN excluded.aggregation_key != '' THEN excluded.aggregation_key
                    ELSE upload_history.aggregation_key
                END,
                root_domain = CASE
                    WHEN excluded.root_domain != '' THEN excluded.root_domain
                    ELSE upload_history.root_domain
                END,
                file_name = excluded.file_name,
                status = excluded.status,
                route_badge = excluded.route_badge,
                total_bytes = MAX(upload_history.total_bytes, excluded.total_bytes),
                uploaded_bytes = excluded.uploaded_bytes,
                speed_bps = excluded.speed_bps,
                avg_speed_bps = excluded.avg_speed_bps,
                eta_seconds = excluded.eta_seconds,
                chunk_index = excluded.chunk_index,
                total_chunks = excluded.total_chunks,
                chunk_count = excluded.chunk_count,
                sha256_hex = excluded.sha256_hex,
                sha256_verified = excluded.sha256_verified,
                last_error = excluded.last_error,
                final_response = CASE
                    WHEN excluded.final_response != '' THEN excluded.final_response
                    ELSE upload_history.final_response
                END,
                autofix_log_json = excluded.autofix_log_json,
                bytes_uploaded_while_parked = MAX(upload_history.bytes_uploaded_while_parked, excluded.bytes_uploaded_while_parked),
                bytes_uploaded_while_screen_off = MAX(upload_history.bytes_uploaded_while_screen_off, excluded.bytes_uploaded_while_screen_off),
                last_chunk_timestamp_ms = MAX(upload_history.last_chunk_timestamp_ms, excluded.last_chunk_timestamp_ms),
                updated_at_ms = excluded.updated_at_ms
            ",
            params![
                rec.id,
                rec.request_id,
                rec.webview_id,
                rec.picked_file_id,
                rec.parent_session_id,
                rec.aggregation_key,
                rec.root_domain,
                rec.file_name,
                rec.target_url,
                rec.http_method,
                rec.mime_type,
                rec.status,
                rec.route_badge,
                rec.total_bytes as i64,
                rec.uploaded_bytes as i64,
                rec.speed_bps as i64,
                rec.avg_speed_bps as i64,
                rec.eta_seconds as i64,
                rec.chunk_index as i64,
                rec.total_chunks as i64,
                rec.chunk_count as i64,
                rec.sha256_hex,
                if rec.sha256_verified { 1i64 } else { 0i64 },
                rec.last_error,
                rec.final_response,
                log_json,
                rec.bytes_uploaded_while_parked as i64,
                rec.bytes_uploaded_while_screen_off as i64,
                rec.last_chunk_timestamp_ms,
                rec.created_at_ms,
                rec.updated_at_ms,
            ],
        )?;
        Ok(())
    }

    /// Hard 1-File = 1-Card lookup by `(webview_id, picked_file_id)` regardless of target
    /// host or HTTP method so auxiliary/multi-step/multipart requests for one picked file
    /// NEVER spawn a second row.
    pub fn find_by_picked_file_id(
        &self,
        webview_id: &str,
        picked_file_id: &str,
    ) -> rusqlite::Result<Option<UploadHistoryRecord>> {
        let trimmed_pid = picked_file_id.trim();
        if trimmed_pid.is_empty() {
            return Ok(None);
        }
        let sql = format!(
            "
            SELECT {}
            FROM upload_history
            WHERE picked_file_id = ?1
              AND (?2 = '' OR webview_id = ?2)
              AND status != 'CANCELLED'
            ORDER BY updated_at_ms DESC
            LIMIT 1
            ",
            UPLOAD_SELECT_COLS
        );
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(&sql)?;
        let mut rows = stmt.query(params![trimmed_pid, webview_id])?;
        if let Some(row) = rows.next()? {
            Ok(Some(Self::row_to_record(row)?))
        } else {
            Ok(None)
        }
    }

    /// Finds an active or recently updated parent upload record isolated by
    /// `(webview_id, parent_session_id)` so a parked WebView and a foreground
    /// WebView never collide.
    pub fn find_by_parent_session(
        &self,
        webview_id: &str,
        parent_session_id: &str,
        window_ms: i64,
    ) -> rusqlite::Result<Option<UploadHistoryRecord>> {
        if parent_session_id.is_empty() {
            return Ok(None);
        }
        let cutoff = Self::now_ms().saturating_sub(window_ms);
        let sql = format!(
            "
            SELECT {}
            FROM upload_history
            WHERE (parent_session_id = ?1 OR aggregation_key = ?1)
              AND (?2 = '' OR webview_id = ?2)
              AND status != 'CANCELLED'
              AND (status IN ('ACTIVE', 'QUEUED', 'PAUSED', 'CAPTCHA_REQUIRED') OR updated_at_ms >= ?3)
            ORDER BY updated_at_ms DESC
            LIMIT 1
            ",
            UPLOAD_SELECT_COLS
        );
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(&sql)?;
        let mut rows = stmt.query(params![parent_session_id, webview_id, cutoff])?;
        if let Some(row) = rows.next()? {
            Ok(Some(Self::row_to_record(row)?))
        } else {
            Ok(None)
        }
    }

    /// Finds an active or recent chunked upload on the same `(webview_id, root_domain)`
    /// within `window_ms` (default 120s) to collapse synthetic `blob` bursts while keeping
    /// distinct WebViews strictly isolated.
    pub fn find_recent_blob_burst(
        &self,
        webview_id: &str,
        root_domain: &str,
        window_ms: i64,
    ) -> rusqlite::Result<Option<UploadHistoryRecord>> {
        if root_domain.is_empty() {
            return Ok(None);
        }
        let cutoff = Self::now_ms().saturating_sub(window_ms);
        let sql = format!(
            "
            SELECT {}
            FROM upload_history
            WHERE root_domain = ?1
              AND (?2 = '' OR webview_id = ?2)
              AND status IN ('ACTIVE', 'QUEUED', 'PAUSED', 'CAPTCHA_REQUIRED')
              AND updated_at_ms >= ?3
            ORDER BY updated_at_ms DESC
            LIMIT 1
            ",
            UPLOAD_SELECT_COLS
        );
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(&sql)?;
        let mut rows = stmt.query(params![root_domain, webview_id, cutoff])?;
        if let Some(row) = rows.next()? {
            Ok(Some(Self::row_to_record(row)?))
        } else {
            Ok(None)
        }
    }

    /// Finds an active upload matching `(webview_id, LOWER(file_name), total_bytes ± 1%)`
    /// regardless of `target_url` host, preventing duplicate cards when sites POST metadata
    /// to an API host and binary data to an external S3/R2/CDN storage host.
    pub fn find_by_file_identity(
        &self,
        webview_id: &str,
        file_name: &str,
        expected_total_bytes: u64,
        window_ms: i64,
    ) -> rusqlite::Result<Option<UploadHistoryRecord>> {
        let trimmed_name = file_name.trim();
        if trimmed_name.is_empty() || expected_total_bytes == 0 {
            return Ok(None);
        }
        let cutoff = Self::now_ms().saturating_sub(window_ms);
        let tolerance = (expected_total_bytes / 100).max(1024);
        let min_bytes = expected_total_bytes.saturating_sub(tolerance) as i64;
        let max_bytes = expected_total_bytes.saturating_add(tolerance) as i64;
        let sql = format!(
            "
            SELECT {}
            FROM upload_history
            WHERE LOWER(file_name) = LOWER(?1)
              AND (?2 = '' OR webview_id = ?2)
              AND status IN ('ACTIVE', 'QUEUED', 'PAUSED', 'CAPTCHA_REQUIRED')
              AND updated_at_ms >= ?3
              AND total_bytes >= ?4
              AND total_bytes <= ?5
            ORDER BY updated_at_ms DESC
            LIMIT 1
            ",
            UPLOAD_SELECT_COLS
        );
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(&sql)?;
        let mut rows = stmt.query(params![
            trimmed_name,
            webview_id,
            cutoff,
            min_bytes,
            max_bytes
        ])?;
        if let Some(row) = rows.next()? {
            Ok(Some(Self::row_to_record(row)?))
        } else {
            Ok(None)
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn update_progress(
        &self,
        id: &str,
        uploaded_bytes: u64,
        total_bytes: u64,
        speed_bps: u64,
        avg_speed_bps: u64,
        eta_seconds: u64,
        bytes_uploaded_while_parked: u64,
        bytes_uploaded_while_screen_off: u64,
        last_chunk_timestamp_ms: i64,
    ) -> rusqlite::Result<()> {
        let conn = self.conn.lock();
        conn.execute(
            "
            UPDATE upload_history
            SET uploaded_bytes = ?2,
                total_bytes = MAX(total_bytes, ?3),
                speed_bps = ?4,
                avg_speed_bps = ?5,
                eta_seconds = ?6,
                bytes_uploaded_while_parked = MAX(bytes_uploaded_while_parked, ?7),
                bytes_uploaded_while_screen_off = MAX(bytes_uploaded_while_screen_off, ?8),
                last_chunk_timestamp_ms = MAX(last_chunk_timestamp_ms, ?9),
                updated_at_ms = ?10
            WHERE id = ?1
            ",
            params![
                id,
                uploaded_bytes as i64,
                total_bytes as i64,
                speed_bps as i64,
                avg_speed_bps as i64,
                eta_seconds as i64,
                bytes_uploaded_while_parked as i64,
                bytes_uploaded_while_screen_off as i64,
                last_chunk_timestamp_ms,
                Self::now_ms()
            ],
        )?;
        Ok(())
    }

    pub fn sum_bytes_uploaded_while_parked(&self) -> u64 {
        let conn = self.conn.lock();
        conn.query_row(
            "SELECT COALESCE(SUM(bytes_uploaded_while_parked), 0) FROM upload_history",
            [],
            |row| row.get::<_, i64>(0),
        )
        .map(|v| v.max(0) as u64)
        .unwrap_or(0)
    }

    pub fn sum_bytes_uploaded_while_screen_off(&self) -> u64 {
        let conn = self.conn.lock();
        conn.query_row(
            "SELECT COALESCE(SUM(bytes_uploaded_while_screen_off), 0) FROM upload_history",
            [],
            |row| row.get::<_, i64>(0),
        )
        .map(|v| v.max(0) as u64)
        .unwrap_or(0)
    }

    pub fn update_final_response(&self, id: &str, final_response: &str) -> rusqlite::Result<()> {
        if final_response.is_empty() {
            return Ok(());
        }
        let clipped: String = final_response.chars().take(4096).collect();
        let conn = self.conn.lock();
        conn.execute(
            "UPDATE upload_history SET final_response = ?2, updated_at_ms = ?3 WHERE id = ?1",
            params![id, clipped, Self::now_ms()],
        )?;
        Ok(())
    }

    pub fn update_status_and_log(
        &self,
        id: &str,
        status: &str,
        last_error: &str,
        new_log_entry: Option<&str>,
        sha256_hex: Option<&str>,
        sha256_verified: Option<bool>,
    ) -> rusqlite::Result<Option<UploadHistoryRecord>> {
        let mut rec = match self.get_by_id(id)? {
            Some(r) => r,
            None => return Ok(None),
        };
        rec.status = status.to_string();
        rec.last_error = last_error.to_string();
        if status != "ACTIVE" {
            rec.speed_bps = 0;
            rec.eta_seconds = 0;
        }
        if let Some(entry) = new_log_entry {
            rec.autofix_log.push(entry.to_string());
            if rec.autofix_log.len() > 64 {
                let drain_count = rec.autofix_log.len() - 64;
                rec.autofix_log.drain(0..drain_count);
            }
        }
        if let Some(hash) = sha256_hex {
            rec.sha256_hex = hash.to_string();
        }
        if let Some(v) = sha256_verified {
            rec.sha256_verified = v;
        }
        rec.updated_at_ms = Self::now_ms();
        self.upsert(&rec)?;
        Ok(Some(rec))
    }

    pub fn get_by_id(&self, id: &str) -> rusqlite::Result<Option<UploadHistoryRecord>> {
        let sql = format!(
            "SELECT {} FROM upload_history WHERE id = ?1",
            UPLOAD_SELECT_COLS
        );
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(&sql)?;
        let mut rows = stmt.query(params![id])?;
        if let Some(row) = rows.next()? {
            Ok(Some(Self::row_to_record(row)?))
        } else {
            Ok(None)
        }
    }

    /// Queries uploads for the 3-tab model (`UPLOADING`, `COMPLETED`, `FAILED`) or `ALL`.
    pub fn query_section(&self, section: &str) -> rusqlite::Result<Vec<UploadHistoryRecord>> {
        let where_clause = match section.to_ascii_uppercase().as_str() {
            "UPLOADING" | "ACTIVE" => {
                "WHERE status IN ('ACTIVE', 'QUEUED', 'PAUSED', 'CAPTCHA_REQUIRED')"
            }
            "QUEUED_PAUSED" | "QUEUED" | "PAUSED" => {
                "WHERE status IN ('QUEUED', 'PAUSED', 'CAPTCHA_REQUIRED')"
            }
            "COMPLETED" => "WHERE status = 'COMPLETED'",
            "FAILED" => "WHERE status IN ('FAILED', 'CANCELLED')",
            _ => "",
        };

        let sql = format!(
            "
            SELECT {}
            FROM upload_history
            {}
            ORDER BY updated_at_ms DESC
            LIMIT 250
            ",
            UPLOAD_SELECT_COLS, where_clause
        );

        let conn = self.conn.lock();
        let mut stmt = conn.prepare(&sql)?;
        let iter = stmt.query_map([], Self::row_to_record)?;
        let mut out = Vec::new();
        for item in iter {
            if let Ok(rec) = item {
                out.push(rec);
            }
        }
        Ok(out)
    }

    pub fn delete(&self, id: &str) -> rusqlite::Result<usize> {
        let conn = self.conn.lock();
        conn.execute("DELETE FROM upload_history WHERE id = ?1", params![id])
    }

    fn row_to_record(row: &rusqlite::Row<'_>) -> rusqlite::Result<UploadHistoryRecord> {
        let log_json: String = row.get(25)?;
        let autofix_log: Vec<String> = serde_json::from_str(&log_json).unwrap_or_default();
        let chunk_idx = row.get::<_, i64>(18)?.max(1) as u32;
        let total_chunks = row.get::<_, i64>(19)?.max(1) as u32;
        let chunk_count = row.get::<_, i64>(20)?.max(1) as u32;
        Ok(UploadHistoryRecord {
            id: row.get(0)?,
            request_id: row.get(1)?,
            webview_id: row.get(2)?,
            picked_file_id: row.get(3)?,
            parent_session_id: row.get(4)?,
            aggregation_key: row.get(5)?,
            root_domain: row.get(6)?,
            file_name: row.get(7)?,
            target_url: row.get(8)?,
            http_method: row.get(9)?,
            mime_type: row.get(10)?,
            status: row.get(11)?,
            route_badge: row.get(12)?,
            total_bytes: row.get::<_, i64>(13)?.max(0) as u64,
            uploaded_bytes: row.get::<_, i64>(14)?.max(0) as u64,
            speed_bps: row.get::<_, i64>(15)?.max(0) as u64,
            avg_speed_bps: row.get::<_, i64>(16)?.max(0) as u64,
            eta_seconds: row.get::<_, i64>(17)?.max(0) as u64,
            chunk_index: chunk_idx,
            total_chunks,
            chunk_count,
            sha256_hex: row.get(21)?,
            sha256_verified: row.get::<_, i64>(22)? != 0,
            last_error: row.get(23)?,
            final_response: row.get(24)?,
            autofix_log,
            bytes_uploaded_while_parked: row.get::<_, i64>(26)?.max(0) as u64,
            bytes_uploaded_while_screen_off: row.get::<_, i64>(27)?.max(0) as u64,
            last_chunk_timestamp_ms: row.get::<_, i64>(28)?.max(0),
            created_at_ms: row.get(29)?,
            updated_at_ms: row.get(30)?,
        })
    }
}

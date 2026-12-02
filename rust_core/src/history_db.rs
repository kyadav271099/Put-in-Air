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
    pub aggregation_key: String,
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
    pub sha256_hex: String,
    pub sha256_verified: bool,
    pub last_error: String,
    pub autofix_log: Vec<String>,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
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
                aggregation_key TEXT NOT NULL DEFAULT '',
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
                chunk_index INTEGER NOT NULL DEFAULT 0,
                total_chunks INTEGER NOT NULL DEFAULT 1,
                sha256_hex TEXT NOT NULL DEFAULT '',
                sha256_verified INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                autofix_log_json TEXT NOT NULL DEFAULT '[]',
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            );

            CREATE INDEX IF NOT EXISTS idx_upload_status_updated
                ON upload_history(status, updated_at_ms DESC);
            CREATE INDEX IF NOT EXISTS idx_upload_agg_key
                ON upload_history(aggregation_key);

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

        Ok(Self {
            conn: Mutex::new(conn),
        })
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
    // Upload History Persistence
    // -------------------------------------------------------------------------
    pub fn upsert(&self, rec: &UploadHistoryRecord) -> rusqlite::Result<()> {
        let log_json = serde_json::to_string(&rec.autofix_log).unwrap_or_else(|_| "[]".into());
        let conn = self.conn.lock();
        conn.execute(
            "
            INSERT INTO upload_history (
                id, request_id, aggregation_key, file_name, target_url, http_method,
                mime_type, status, route_badge, total_bytes, uploaded_bytes,
                speed_bps, avg_speed_bps, eta_seconds, chunk_index, total_chunks,
                sha256_hex, sha256_verified, last_error, autofix_log_json,
                created_at_ms, updated_at_ms
            ) VALUES (
                ?1, ?2, ?3, ?4, ?5, ?6,
                ?7, ?8, ?9, ?10, ?11,
                ?12, ?13, ?14, ?15, ?16,
                ?17, ?18, ?19, ?20,
                ?21, ?22
            )
            ON CONFLICT(id) DO UPDATE SET
                request_id = excluded.request_id,
                status = excluded.status,
                route_badge = excluded.route_badge,
                total_bytes = excluded.total_bytes,
                uploaded_bytes = excluded.uploaded_bytes,
                speed_bps = excluded.speed_bps,
                avg_speed_bps = excluded.avg_speed_bps,
                eta_seconds = excluded.eta_seconds,
                chunk_index = excluded.chunk_index,
                total_chunks = excluded.total_chunks,
                sha256_hex = excluded.sha256_hex,
                sha256_verified = excluded.sha256_verified,
                last_error = excluded.last_error,
                autofix_log_json = excluded.autofix_log_json,
                updated_at_ms = excluded.updated_at_ms
            ",
            params![
                rec.id,
                rec.request_id,
                rec.aggregation_key,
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
                rec.sha256_hex,
                if rec.sha256_verified { 1i64 } else { 0i64 },
                rec.last_error,
                log_json,
                rec.created_at_ms,
                rec.updated_at_ms,
            ],
        )?;
        Ok(())
    }

    pub fn find_active_by_aggregation_key(
        &self,
        aggregation_key: &str,
    ) -> rusqlite::Result<Option<UploadHistoryRecord>> {
        if aggregation_key.is_empty() {
            return Ok(None);
        }
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "
            SELECT id, request_id, aggregation_key, file_name, target_url, http_method,
                   mime_type, status, route_badge, total_bytes, uploaded_bytes,
                   speed_bps, avg_speed_bps, eta_seconds, chunk_index, total_chunks,
                   sha256_hex, sha256_verified, last_error, autofix_log_json,
                   created_at_ms, updated_at_ms
            FROM upload_history
            WHERE aggregation_key = ?1
              AND status IN ('ACTIVE', 'QUEUED', 'PAUSED', 'CAPTCHA_REQUIRED')
            ORDER BY updated_at_ms DESC
            LIMIT 1
            ",
        )?;
        let mut rows = stmt.query(params![aggregation_key])?;
        if let Some(row) = rows.next()? {
            Ok(Some(Self::row_to_record(row)?))
        } else {
            Ok(None)
        }
    }

    pub fn update_progress(
        &self,
        id: &str,
        uploaded_bytes: u64,
        total_bytes: u64,
        speed_bps: u64,
        avg_speed_bps: u64,
        eta_seconds: u64,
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
                updated_at_ms = ?7
            WHERE id = ?1
            ",
            params![
                id,
                uploaded_bytes as i64,
                total_bytes as i64,
                speed_bps as i64,
                avg_speed_bps as i64,
                eta_seconds as i64,
                Self::now_ms()
            ],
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
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "
            SELECT id, request_id, aggregation_key, file_name, target_url, http_method,
                   mime_type, status, route_badge, total_bytes, uploaded_bytes,
                   speed_bps, avg_speed_bps, eta_seconds, chunk_index, total_chunks,
                   sha256_hex, sha256_verified, last_error, autofix_log_json,
                   created_at_ms, updated_at_ms
            FROM upload_history
            WHERE id = ?1
            ",
        )?;
        let mut rows = stmt.query(params![id])?;
        if let Some(row) = rows.next()? {
            Ok(Some(Self::row_to_record(row)?))
        } else {
            Ok(None)
        }
    }

    /// Queries uploads for one of the 5 sections:
    /// `ACTIVE`, `QUEUED_PAUSED`, `COMPLETED`, `FAILED`, or `ALL`.
    pub fn query_section(&self, section: &str) -> rusqlite::Result<Vec<UploadHistoryRecord>> {
        let where_clause = match section.to_ascii_uppercase().as_str() {
            "ACTIVE" => "WHERE status = 'ACTIVE'",
            "QUEUED_PAUSED" | "QUEUED" | "PAUSED" => {
                "WHERE status IN ('QUEUED', 'PAUSED', 'CAPTCHA_REQUIRED')"
            }
            "COMPLETED" => "WHERE status = 'COMPLETED'",
            "FAILED" => "WHERE status IN ('FAILED', 'CANCELLED')",
            _ => "",
        };

        let sql = format!(
            "
            SELECT id, request_id, aggregation_key, file_name, target_url, http_method,
                   mime_type, status, route_badge, total_bytes, uploaded_bytes,
                   speed_bps, avg_speed_bps, eta_seconds, chunk_index, total_chunks,
                   sha256_hex, sha256_verified, last_error, autofix_log_json,
                   created_at_ms, updated_at_ms
            FROM upload_history
            {}
            ORDER BY updated_at_ms DESC
            LIMIT 250
            ",
            where_clause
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
        let log_json: String = row.get(19)?;
        let autofix_log: Vec<String> = serde_json::from_str(&log_json).unwrap_or_default();
        Ok(UploadHistoryRecord {
            id: row.get(0)?,
            request_id: row.get(1)?,
            aggregation_key: row.get(2)?,
            file_name: row.get(3)?,
            target_url: row.get(4)?,
            http_method: row.get(5)?,
            mime_type: row.get(6)?,
            status: row.get(7)?,
            route_badge: row.get(8)?,
            total_bytes: row.get::<_, i64>(9)?.max(0) as u64,
            uploaded_bytes: row.get::<_, i64>(10)?.max(0) as u64,
            speed_bps: row.get::<_, i64>(11)?.max(0) as u64,
            avg_speed_bps: row.get::<_, i64>(12)?.max(0) as u64,
            eta_seconds: row.get::<_, i64>(13)?.max(0) as u64,
            chunk_index: row.get::<_, i64>(14)?.max(0) as u32,
            total_chunks: row.get::<_, i64>(15)?.max(1) as u32,
            sha256_hex: row.get(16)?,
            sha256_verified: row.get::<_, i64>(17)? != 0,
            last_error: row.get(18)?,
            autofix_log,
            created_at_ms: row.get(20)?,
            updated_at_ms: row.get(21)?,
        })
    }
}

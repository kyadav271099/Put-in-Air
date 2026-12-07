use crate::history_db::HistoryDb;
use crate::rclone_bridge::{DEFAULT_LOCAL_ROOT, LOCAL_ACCOUNT_NAME, LOCAL_PROVIDER_ID};
use parking_lot::Mutex;
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use std::path::Path;

const KEY_RCLONE_CONF_BACKUP: &str = "fm_rclone_conf_backup";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FmPrefs {
    pub view_layout: String, // "compact_list" | "detailed_list" | "grid_2" | "grid_3"
    pub sort_field: String,  // "name" | "size" | "date" | "type"
    pub sort_asc: bool,
    pub folders_first: bool,
    pub show_hidden: bool,
    pub last_provider_type: String,
    pub last_account_name: String,
    pub updated_at_ms: i64,
}

impl Default for FmPrefs {
    fn default() -> Self {
        Self {
            view_layout: "detailed_list".to_string(),
            sort_field: "name".to_string(),
            sort_asc: true,
            folders_first: true,
            show_hidden: false,
            last_provider_type: LOCAL_PROVIDER_ID.to_string(),
            last_account_name: LOCAL_ACCOUNT_NAME.to_string(),
            updated_at_ms: HistoryDb::now_ms(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FmAccountRecord {
    pub account_name: String,
    pub provider_type: String,
    pub params_json: String,
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FmProviderOAuthClient {
    pub provider_type: String,
    pub client_id: String,
    pub client_secret: String,
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FmWindowRecord {
    pub window_id: String,
    pub tab_order: i32,
    pub provider_type: String,
    pub account_name: String,
    pub current_path: String,
    pub updated_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FmTransferRecord {
    pub id: String,
    pub job_id: u64,
    pub stats_group: String,
    pub operation: String, // "upload" | "download" | "copy" | "move"
    pub src_provider_type: String,
    pub src_account: String,
    pub src_path: String,
    pub dst_provider_type: String,
    pub dst_account: String,
    pub dst_path: String,
    pub display_name: String,
    pub is_dir: bool,
    pub status: String, // "ACTIVE" | "COMPLETED" | "FAILED" | "CANCELLED"
    pub bytes_transferred: u64,
    pub total_bytes: u64,
    pub speed_bps: u64,
    pub eta_seconds: u64,
    pub error_message: String,
    pub created_at_ms: i64,
    pub updated_at_ms: i64,
}

pub struct FileManagerDb {
    conn: Mutex<Connection>,
}

impl FileManagerDb {
    /// Opens the File Manager SQLite WAL tables inside the same DB path (or adjacent DB file)
    /// used by `HistoryDb`.
    pub fn open<P: AsRef<Path>>(db_path: P) -> rusqlite::Result<Self> {
        if let Some(parent) = db_path.as_ref().parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let conn = Connection::open(db_path)?;
        conn.execute_batch(
            "
            PRAGMA journal_mode = WAL;
            PRAGMA synchronous = FULL;
            PRAGMA temp_store = MEMORY;
            PRAGMA busy_timeout = 5000;

            CREATE TABLE IF NOT EXISTS fm_prefs (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                view_layout TEXT NOT NULL DEFAULT 'detailed_list',
                sort_field TEXT NOT NULL DEFAULT 'name',
                sort_asc INTEGER NOT NULL DEFAULT 1,
                folders_first INTEGER NOT NULL DEFAULT 1,
                show_hidden INTEGER NOT NULL DEFAULT 0,
                last_provider_type TEXT NOT NULL DEFAULT 'local',
                last_account_name TEXT NOT NULL DEFAULT 'device',
                updated_at_ms INTEGER NOT NULL DEFAULT 0
            );

            CREATE TABLE IF NOT EXISTS fm_accounts (
                account_name TEXT PRIMARY KEY NOT NULL,
                provider_type TEXT NOT NULL,
                params_json TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL DEFAULT 0
            );

            CREATE TABLE IF NOT EXISTS fm_kv (
                key TEXT PRIMARY KEY NOT NULL,
                value TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL DEFAULT 0
            );

            CREATE TABLE IF NOT EXISTS fm_provider_oauth_clients (
                provider_type TEXT PRIMARY KEY NOT NULL,
                client_id TEXT NOT NULL,
                client_secret TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL DEFAULT 0
            );

            CREATE TABLE IF NOT EXISTS fm_windows (
                window_id TEXT PRIMARY KEY NOT NULL,
                tab_order INTEGER NOT NULL DEFAULT 0,
                provider_type TEXT NOT NULL DEFAULT 'local',
                account_name TEXT NOT NULL DEFAULT 'device',
                current_path TEXT NOT NULL DEFAULT '/storage/emulated/0',
                updated_at_ms INTEGER NOT NULL DEFAULT 0
            );

            CREATE TABLE IF NOT EXISTS fm_dir_cache (
                account_name TEXT NOT NULL,
                dir_path TEXT NOT NULL,
                entries_json TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (account_name, dir_path)
            );
            CREATE INDEX IF NOT EXISTS idx_fm_dir_cache_updated
                ON fm_dir_cache(updated_at_ms);

            CREATE TABLE IF NOT EXISTS fm_transfers (
                id TEXT PRIMARY KEY NOT NULL,
                job_id INTEGER NOT NULL DEFAULT 0,
                stats_group TEXT NOT NULL DEFAULT '',
                operation TEXT NOT NULL DEFAULT 'copy',
                src_provider_type TEXT NOT NULL DEFAULT 'local',
                src_account TEXT NOT NULL DEFAULT 'device',
                src_path TEXT NOT NULL DEFAULT '',
                dst_provider_type TEXT NOT NULL DEFAULT 'local',
                dst_account TEXT NOT NULL DEFAULT 'device',
                dst_path TEXT NOT NULL DEFAULT '',
                display_name TEXT NOT NULL DEFAULT '',
                is_dir INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'ACTIVE',
                bytes_transferred INTEGER NOT NULL DEFAULT 0,
                total_bytes INTEGER NOT NULL DEFAULT 0,
                speed_bps INTEGER NOT NULL DEFAULT 0,
                eta_seconds INTEGER NOT NULL DEFAULT 0,
                error_message TEXT NOT NULL DEFAULT '',
                created_at_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0
            );

            CREATE INDEX IF NOT EXISTS idx_fm_accounts_provider ON fm_accounts(provider_type);
            CREATE INDEX IF NOT EXISTS idx_fm_windows_order ON fm_windows(tab_order ASC);
            CREATE INDEX IF NOT EXISTS idx_fm_transfers_updated ON fm_transfers(updated_at_ms DESC);
            CREATE INDEX IF NOT EXISTS idx_fm_transfers_status ON fm_transfers(status);
            ",
        )?;

        let db = Self {
            conn: Mutex::new(conn),
        };
        let _ = db.mark_stale_active_transfers_failed();
        Ok(db)
    }

    fn mark_stale_active_transfers_failed(&self) -> rusqlite::Result<usize> {
        let now = HistoryDb::now_ms();
        let conn = self.conn.lock();
        conn.execute(
            "UPDATE fm_transfers
             SET status = 'FAILED',
                 speed_bps = 0,
                 eta_seconds = 0,
                 error_message = CASE
                     WHEN error_message = '' THEN 'Interrupted by app restart'
                     ELSE error_message
                 END,
                 updated_at_ms = ?1
             WHERE status = 'ACTIVE'",
            params![now],
        )
    }

    /// Upserts one or more cloud accounts into the durable SQLite WAL account vault.
    /// Never deletes existing accounts; removal is strictly performed via `delete_account`.
    pub fn upsert_accounts(&self, accounts: &[FmAccountRecord]) -> rusqlite::Result<()> {
        if accounts.is_empty() {
            return Ok(());
        }
        let mut conn = self.conn.lock();
        let tx = conn.transaction()?;
        let now = HistoryDb::now_ms();
        for acct in accounts {
            let clean_name = acct.account_name.trim();
            let clean_type = acct.provider_type.trim();
            if clean_name.is_empty() || clean_type.is_empty() {
                continue;
            }
            let ts = if acct.updated_at_ms > 0 {
                acct.updated_at_ms
            } else {
                now
            };
            tx.execute(
                "INSERT INTO fm_accounts (account_name, provider_type, params_json, updated_at_ms)
                 VALUES (?1, ?2, ?3, ?4)
                 ON CONFLICT(account_name) DO UPDATE SET
                    provider_type = excluded.provider_type,
                    params_json = excluded.params_json,
                    updated_at_ms = excluded.updated_at_ms",
                params![clean_name, clean_type, acct.params_json, ts],
            )?;
        }
        tx.commit()?;
        let _ = conn.execute_batch("PRAGMA wal_checkpoint(PASSIVE);");
        Ok(())
    }

    pub fn list_accounts(&self) -> Vec<FmAccountRecord> {
        let conn = self.conn.lock();
        let Ok(mut stmt) = conn.prepare(
            "SELECT account_name, provider_type, params_json, updated_at_ms
             FROM fm_accounts
             ORDER BY provider_type ASC, LOWER(account_name) ASC",
        ) else {
            return Vec::new();
        };

        let Ok(rows) = stmt.query_map([], |row| {
            Ok(FmAccountRecord {
                account_name: row.get(0)?,
                provider_type: row.get(1)?,
                params_json: row.get(2)?,
                updated_at_ms: row.get(3)?,
            })
        }) else {
            return Vec::new();
        };

        let mut out = Vec::new();
        for rec in rows.flatten() {
            if !rec.account_name.trim().is_empty() && !rec.provider_type.trim().is_empty() {
                out.push(rec);
            }
        }
        out
    }

    /// Explicitly removes a single cloud account from the durable SQLite WAL vault.
    /// Must ONLY be called when the user explicitly clicks Delete/Logout on that account.
    pub fn delete_account(&self, account_name: &str) -> rusqlite::Result<usize> {
        let clean = account_name.trim();
        if clean.is_empty() {
            return Ok(0);
        }
        let conn = self.conn.lock();
        let deleted = conn.execute(
            "DELETE FROM fm_accounts WHERE account_name = ?1",
            params![clean],
        )?;
        let _ = conn.execute_batch("PRAGMA wal_checkpoint(PASSIVE);");
        Ok(deleted)
    }

    /// Mirrors the full serialized `rclone.conf` INI text into SQLite WAL so startup can
    /// reconstruct `rclone.conf` atomically if the file was ever missing or truncated.
    pub fn save_rclone_conf_backup(&self, conf_text: &str) -> rusqlite::Result<()> {
        let now = HistoryDb::now_ms();
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO fm_kv (key, value, updated_at_ms)
             VALUES (?1, ?2, ?3)
             ON CONFLICT(key) DO UPDATE SET
                value = excluded.value,
                updated_at_ms = excluded.updated_at_ms",
            params![KEY_RCLONE_CONF_BACKUP, conf_text, now],
        )?;
        let _ = conn.execute_batch("PRAGMA wal_checkpoint(PASSIVE);");
        Ok(())
    }

    pub fn load_rclone_conf_backup(&self) -> Option<String> {
        let conn = self.conn.lock();
        conn.query_row(
            "SELECT value FROM fm_kv WHERE key = ?1",
            params![KEY_RCLONE_CONF_BACKUP],
            |row| row.get::<_, String>(0),
        )
        .ok()
        .filter(|s| !s.trim().is_empty())
    }

    /// Persists the user's custom OAuth `client_id` and `client_secret` for a provider
    /// (e.g. `"drive"`, `"dropbox"`, `"onedrive"`) so future accounts of that provider
    /// reuse them automatically across restarts.
    pub fn save_provider_oauth_client(
        &self,
        provider_type: &str,
        client_id: &str,
        client_secret: &str,
    ) -> rusqlite::Result<()> {
        let clean_provider = provider_type
            .trim()
            .split(':')
            .next()
            .unwrap_or("")
            .trim()
            .to_ascii_lowercase();
        let clean_id = client_id.trim();
        let clean_secret = client_secret.trim();
        if clean_provider.is_empty() || clean_id.is_empty() {
            return Ok(());
        }
        let now = HistoryDb::now_ms();
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO fm_provider_oauth_clients (provider_type, client_id, client_secret, updated_at_ms)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(provider_type) DO UPDATE SET
                client_id = excluded.client_id,
                client_secret = excluded.client_secret,
                updated_at_ms = excluded.updated_at_ms",
            params![clean_provider, clean_id, clean_secret, now],
        )?;
        let _ = conn.execute_batch("PRAGMA wal_checkpoint(PASSIVE);");
        Ok(())
    }

    /// Loads any saved custom OAuth `client_id` / `client_secret` for the given provider.
    pub fn load_provider_oauth_client(&self, provider_type: &str) -> Option<FmProviderOAuthClient> {
        let clean_provider = provider_type
            .trim()
            .split(':')
            .next()
            .unwrap_or("")
            .trim()
            .to_ascii_lowercase();
        if clean_provider.is_empty() {
            return None;
        }
        let conn = self.conn.lock();
        conn.query_row(
            "SELECT provider_type, client_id, client_secret, updated_at_ms
             FROM fm_provider_oauth_clients
             WHERE provider_type = ?1",
            params![clean_provider],
            |row| {
                Ok(FmProviderOAuthClient {
                    provider_type: row.get(0)?,
                    client_id: row.get(1)?,
                    client_secret: row.get(2)?,
                    updated_at_ms: row.get(3)?,
                })
            },
        )
        .ok()
        .filter(|rec| !rec.client_id.trim().is_empty())
    }

    pub fn load_prefs(&self) -> FmPrefs {
        let conn = self.conn.lock();
        let res = conn.query_row(
            "SELECT view_layout, sort_field, sort_asc, folders_first, show_hidden,
                    last_provider_type, last_account_name, updated_at_ms
             FROM fm_prefs WHERE id = 1",
            [],
            |row| {
                Ok(FmPrefs {
                    view_layout: row.get::<_, String>(0)?,
                    sort_field: row.get::<_, String>(1)?,
                    sort_asc: row.get::<_, i32>(2)? != 0,
                    folders_first: row.get::<_, i32>(3)? != 0,
                    show_hidden: row.get::<_, i32>(4)? != 0,
                    last_provider_type: row.get::<_, String>(5)?,
                    last_account_name: row.get::<_, String>(6)?,
                    updated_at_ms: row.get::<_, i64>(7)?,
                })
            },
        );
        match res {
            Ok(mut p) => {
                p.view_layout = sanitize_view_layout(&p.view_layout).to_string();
                p.sort_field = sanitize_sort_field(&p.sort_field).to_string();
                if p.last_provider_type.trim().is_empty() {
                    p.last_provider_type = LOCAL_PROVIDER_ID.to_string();
                }
                if p.last_account_name.trim().is_empty() {
                    p.last_account_name = LOCAL_ACCOUNT_NAME.to_string();
                }
                p
            }
            Err(_) => FmPrefs::default(),
        }
    }

    pub fn save_prefs(&self, prefs: &FmPrefs) -> rusqlite::Result<()> {
        let now = HistoryDb::now_ms();
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO fm_prefs (
                id, view_layout, sort_field, sort_asc, folders_first, show_hidden,
                last_provider_type, last_account_name, updated_at_ms
             ) VALUES (1, ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(id) DO UPDATE SET
                view_layout = excluded.view_layout,
                sort_field = excluded.sort_field,
                sort_asc = excluded.sort_asc,
                folders_first = excluded.folders_first,
                show_hidden = excluded.show_hidden,
                last_provider_type = excluded.last_provider_type,
                last_account_name = excluded.last_account_name,
                updated_at_ms = excluded.updated_at_ms",
            params![
                sanitize_view_layout(&prefs.view_layout),
                sanitize_sort_field(&prefs.sort_field),
                if prefs.sort_asc { 1 } else { 0 },
                if prefs.folders_first { 1 } else { 0 },
                if prefs.show_hidden { 1 } else { 0 },
                prefs.last_provider_type,
                prefs.last_account_name,
                now,
            ],
        )?;
        Ok(())
    }

    pub fn load_windows(&self) -> Vec<FmWindowRecord> {
        let conn = self.conn.lock();
        let Ok(mut stmt) = conn.prepare(
            "SELECT window_id, tab_order, provider_type, account_name, current_path, updated_at_ms
             FROM fm_windows
             ORDER BY tab_order ASC, updated_at_ms ASC",
        ) else {
            return Vec::new();
        };

        let Ok(rows) = stmt.query_map([], |row| {
            Ok(FmWindowRecord {
                window_id: row.get(0)?,
                tab_order: row.get(1)?,
                provider_type: row.get(2)?,
                account_name: row.get(3)?,
                current_path: row.get(4)?,
                updated_at_ms: row.get(5)?,
            })
        }) else {
            return Vec::new();
        };

        let mut out = Vec::new();
        for rec in rows.flatten() {
            if !rec.window_id.trim().is_empty() {
                out.push(rec);
            }
        }
        out
    }

    pub fn save_windows(&self, windows: &[FmWindowRecord]) -> rusqlite::Result<()> {
        let mut conn = self.conn.lock();
        let tx = conn.transaction()?;
        tx.execute("DELETE FROM fm_windows", [])?;
        let now = HistoryDb::now_ms();
        for (idx, w) in windows.iter().enumerate() {
            let safe_path = if w.provider_type == LOCAL_PROVIDER_ID && w.current_path.trim().is_empty() {
                DEFAULT_LOCAL_ROOT
            } else {
                w.current_path.as_str()
            };
            tx.execute(
                "INSERT INTO fm_windows (
                    window_id, tab_order, provider_type, account_name, current_path, updated_at_ms
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                params![
                    w.window_id,
                    idx as i32,
                    w.provider_type,
                    w.account_name,
                    safe_path,
                    now,
                ],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn upsert_transfer(&self, rec: &FmTransferRecord) -> rusqlite::Result<()> {
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO fm_transfers (
                id, job_id, stats_group, operation,
                src_provider_type, src_account, src_path,
                dst_provider_type, dst_account, dst_path,
                display_name, is_dir, status,
                bytes_transferred, total_bytes, speed_bps, eta_seconds,
                error_message, created_at_ms, updated_at_ms
             ) VALUES (
                ?1, ?2, ?3, ?4,
                ?5, ?6, ?7,
                ?8, ?9, ?10,
                ?11, ?12, ?13,
                ?14, ?15, ?16, ?17,
                ?18, ?19, ?20
             )
             ON CONFLICT(id) DO UPDATE SET
                job_id = excluded.job_id,
                stats_group = excluded.stats_group,
                status = excluded.status,
                bytes_transferred = excluded.bytes_transferred,
                total_bytes = excluded.total_bytes,
                speed_bps = excluded.speed_bps,
                eta_seconds = excluded.eta_seconds,
                error_message = excluded.error_message,
                updated_at_ms = excluded.updated_at_ms",
            params![
                rec.id,
                rec.job_id as i64,
                rec.stats_group,
                rec.operation,
                rec.src_provider_type,
                rec.src_account,
                rec.src_path,
                rec.dst_provider_type,
                rec.dst_account,
                rec.dst_path,
                rec.display_name,
                if rec.is_dir { 1 } else { 0 },
                rec.status,
                rec.bytes_transferred as i64,
                rec.total_bytes as i64,
                rec.speed_bps as i64,
                rec.eta_seconds as i64,
                rec.error_message,
                rec.created_at_ms,
                rec.updated_at_ms,
            ],
        )?;
        Ok(())
    }

    pub fn list_transfers(&self, limit: usize) -> Vec<FmTransferRecord> {
        let conn = self.conn.lock();
        let Ok(mut stmt) = conn.prepare(
            "SELECT id, job_id, stats_group, operation,
                    src_provider_type, src_account, src_path,
                    dst_provider_type, dst_account, dst_path,
                    display_name, is_dir, status,
                    bytes_transferred, total_bytes, speed_bps, eta_seconds,
                    error_message, created_at_ms, updated_at_ms
             FROM fm_transfers
             ORDER BY
                CASE WHEN status = 'ACTIVE' THEN 0 ELSE 1 END ASC,
                updated_at_ms DESC
             LIMIT ?1",
        ) else {
            return Vec::new();
        };

        let Ok(rows) = stmt.query_map(params![limit as i64], |row| {
            Ok(FmTransferRecord {
                id: row.get(0)?,
                job_id: row.get::<_, i64>(1)?.max(0) as u64,
                stats_group: row.get(2)?,
                operation: row.get(3)?,
                src_provider_type: row.get(4)?,
                src_account: row.get(5)?,
                src_path: row.get(6)?,
                dst_provider_type: row.get(7)?,
                dst_account: row.get(8)?,
                dst_path: row.get(9)?,
                display_name: row.get(10)?,
                is_dir: row.get::<_, i32>(11)? != 0,
                status: row.get(12)?,
                bytes_transferred: row.get::<_, i64>(13)?.max(0) as u64,
                total_bytes: row.get::<_, i64>(14)?.max(0) as u64,
                speed_bps: row.get::<_, i64>(15)?.max(0) as u64,
                eta_seconds: row.get::<_, i64>(16)?.max(0) as u64,
                error_message: row.get(17)?,
                created_at_ms: row.get(18)?,
                updated_at_ms: row.get(19)?,
            })
        }) else {
            return Vec::new();
        };

        rows.flatten().collect()
    }

    pub fn clear_finished_transfers(&self) -> rusqlite::Result<usize> {
        let conn = self.conn.lock();
        conn.execute(
            "DELETE FROM fm_transfers WHERE status != 'ACTIVE'",
            [],
        )
    }

    pub fn save_dir_cache(
        &self,
        account_name: &str,
        dir_path: &str,
        entries_json: &str,
    ) -> rusqlite::Result<()> {
        let acct = account_name.trim();
        if acct.is_empty() {
            return Ok(());
        }
        let now = HistoryDb::now_ms();
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO fm_dir_cache (account_name, dir_path, entries_json, updated_at_ms)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(account_name, dir_path) DO UPDATE SET
                entries_json = excluded.entries_json,
                updated_at_ms = excluded.updated_at_ms",
            params![acct, dir_path, entries_json, now],
        )?;
        // Cap persistent SQLite directory cache to 256 most recently accessed folders
        let _ = conn.execute(
            "DELETE FROM fm_dir_cache
             WHERE rowid NOT IN (
                 SELECT rowid FROM fm_dir_cache ORDER BY updated_at_ms DESC LIMIT 256
             )",
            [],
        );
        Ok(())
    }

    pub fn load_dir_cache(&self, account_name: &str, dir_path: &str) -> Option<(String, i64)> {
        let acct = account_name.trim();
        if acct.is_empty() {
            return None;
        }
        let conn = self.conn.lock();
        conn.query_row(
            "SELECT entries_json, updated_at_ms FROM fm_dir_cache
             WHERE account_name = ?1 AND dir_path = ?2",
            params![acct, dir_path],
            |row| Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?)),
        )
        .ok()
    }

    pub fn invalidate_dir_cache(
        &self,
        account_name: &str,
        dir_path: &str,
    ) -> rusqlite::Result<usize> {
        let acct = account_name.trim();
        if acct.is_empty() {
            return Ok(0);
        }
        let conn = self.conn.lock();
        conn.execute(
            "DELETE FROM fm_dir_cache WHERE account_name = ?1 AND dir_path = ?2",
            params![acct, dir_path],
        )
    }

    pub fn invalidate_account_dir_cache(&self, account_name: &str) -> rusqlite::Result<usize> {
        let acct = account_name.trim();
        if acct.is_empty() {
            return Ok(0);
        }
        let conn = self.conn.lock();
        conn.execute(
            "DELETE FROM fm_dir_cache WHERE account_name = ?1",
            params![acct],
        )
    }
}

pub fn sanitize_view_layout(raw: &str) -> &'static str {
    match raw.trim() {
        "compact_list" => "compact_list",
        "detailed_list" => "detailed_list",
        "grid_2" => "grid_2",
        "grid_3" => "grid_3",
        _ => "detailed_list",
    }
}

pub fn sanitize_sort_field(raw: &str) -> &'static str {
    match raw.trim() {
        "name" => "name",
        "size" => "size",
        "date" => "date",
        "type" => "type",
        _ => "name",
    }
}

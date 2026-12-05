pub mod adblock_engine;
pub mod ffi;
pub mod history_db;
pub mod inspector_fixer;
pub mod upload_engine;

use crate::adblock_engine::AdblockEngine;
use crate::history_db::HistoryDb;
use crate::upload_engine::{
    EventEmitFn, FdCloseFn, FdReadFn, TelemetryAddInFlightFn, TelemetryCommitChunkFn,
    TelemetryRollbackFn, TelemetrySetActiveFlagsFn, TorConfig, UploadEngine,
};
use once_cell::sync::OnceCell;
use parking_lot::RwLock;
use std::sync::Arc;
use tokio::runtime::{Builder, Runtime};

pub struct PutAirCore {
    pub runtime: Runtime,
    pub db: Arc<HistoryDb>,
    pub adblock: Arc<AdblockEngine>,
    pub tor_cfg: Arc<RwLock<TorConfig>>,
    pub emit_event: EventEmitFn,
    pub uploader: Arc<UploadEngine>,
}

static CORE_INSTANCE: OnceCell<Arc<PutAirCore>> = OnceCell::new();

impl PutAirCore {
    #[allow(clippy::too_many_arguments)]
    pub fn init(
        db_path: &str,
        adblock_dir: &str,
        emit_event: EventEmitFn,
        fd_read: FdReadFn,
        fd_close: FdCloseFn,
        telemetry_add_in_flight: TelemetryAddInFlightFn,
        telemetry_commit_chunk: TelemetryCommitChunkFn,
        telemetry_rollback_in_flight: TelemetryRollbackFn,
        telemetry_set_active_flags: TelemetrySetActiveFlagsFn,
    ) -> Result<Arc<PutAirCore>, String> {
        #[cfg(target_os = "android")]
        {
            android_logger::init_once(
                android_logger::Config::default()
                    .with_max_level(log::LevelFilter::Info)
                    .with_tag("PutAirRust"),
            );
        }

        if let Some(existing) = CORE_INSTANCE.get() {
            return Ok(Arc::clone(existing));
        }

        let runtime = Builder::new_multi_thread()
            .worker_threads(4)
            .thread_name("putair-tokio")
            .enable_all()
            .build()
            .map_err(|e| format!("Tokio runtime init failed: {}", e))?;

        let db = Arc::new(
            HistoryDb::open(db_path).map_err(|e| format!("SQLite WAL init failed: {}", e))?,
        );
        let adblock = Arc::new(AdblockEngine::load_from_dir(adblock_dir, Arc::clone(&db)));
        let tor_cfg = Arc::new(RwLock::new(TorConfig {
            enabled: false,
            socks_host: "127.0.0.1".to_string(),
            socks_port: 9050,
        }));

        let uploader = Arc::new(UploadEngine::new(
            Arc::clone(&db),
            Arc::clone(&adblock),
            Arc::clone(&tor_cfg),
            Arc::clone(&emit_event),
            fd_read,
            fd_close,
            telemetry_add_in_flight,
            telemetry_commit_chunk,
            telemetry_rollback_in_flight,
            telemetry_set_active_flags,
        ));

        let core = Arc::new(PutAirCore {
            runtime,
            db,
            adblock,
            tor_cfg,
            emit_event,
            uploader,
        });

        let _ = CORE_INSTANCE.set(Arc::clone(&core));
        Ok(core)
    }

    pub fn get() -> Option<Arc<PutAirCore>> {
        CORE_INSTANCE.get().cloned()
    }
}

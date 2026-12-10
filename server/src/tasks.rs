//! Background tasks spawned at startup.
//!
//! Centralises all `tokio::spawn` calls that used to live inline in `main()`,
//! making the startup sequence easier to read and each task easier to find.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use sqlx::SqlitePool;

use crate::config::AppConfig;
use crate::state::AuditBroadcast;

use crate::audit;

/// Spawn every long-running background task.
///
/// Each task runs in its own Tokio task and loops with either a fixed interval
/// or an event-driven trigger. They all tolerate transient errors gracefully —
/// a single failed cycle is logged and retried on the next tick.
pub fn spawn_all(
    pool: &SqlitePool,
    config: &AppConfig,
    storage_root_swap: &Arc<arc_swap::ArcSwap<PathBuf>>,
    scan_lock: &Arc<tokio::sync::Mutex<()>>,
    audit_tx: &tokio::sync::broadcast::Sender<AuditBroadcast>,
    storage_available: &Arc<AtomicBool>,
    ai_active: &Arc<AtomicBool>,
    ai_health: &Arc<crate::state::AiHealth>,
    geo_active: &Arc<AtomicBool>,
    geo_dataset_available: &Arc<AtomicBool>,
    geo_dataset_downloading: &Arc<AtomicBool>,
    geo_trigger: &Arc<tokio::sync::Notify>,
) {
    spawn_housekeeping(pool.clone());
    spawn_trash_purge(pool.clone(), config.storage.root.clone());
    spawn_backup_sync(
        pool.clone(),
        config.storage.root.clone(),
        config.backup.accept_invalid_certs,
    );
    spawn_diagnostics_push(
        pool.clone(),
        config.storage.root.clone(),
        PathBuf::from(&config.database.path),
        config.backup.accept_invalid_certs,
    );
    spawn_log_forward(
        pool.clone(),
        audit_tx.clone(),
        config.backup.accept_invalid_certs,
    );
    spawn_broadcast(pool.clone(), config.server.port);
    spawn_discovery_listener(pool.clone(), Arc::new(config.clone()));
    spawn_heartbeat_sender(pool.clone(), Arc::new(config.clone()));
    spawn_auto_scan(
        pool.clone(),
        storage_root_swap.clone(),
        config.scan.auto_scan_interval_secs,
        scan_lock.clone(),
        config.auth.jwt_secret.clone(),
        geo_trigger.clone(),
    );
    spawn_encryption_migration(
        pool.clone(),
        config.storage.root.clone(),
        config.auth.jwt_secret.clone(),
    );
    spawn_conversion_watchdog(
        pool.clone(),
        storage_root_swap.clone(),
        config.auth.jwt_secret.clone(),
        config.scan.conversion_stall_timeout_secs,
    );
    spawn_export_cleanup(pool.clone(), storage_root_swap.clone());
    spawn_storage_health_monitor(storage_root_swap.clone(), storage_available.clone());
    spawn_dimension_repair(pool.clone(), config.storage.root.clone());
    spawn_rung_blob_repair(pool.clone(), config.storage.root.clone());
    spawn_thumbnail_orientation_repair(pool.clone(), config.storage.root.clone());
    spawn_vertical_pano_repair(pool.clone());
    spawn_pano_repair_v2(pool.clone(), config.storage.root.clone());
    spawn_photo_subtype_backfill(pool.clone(), config.storage.root.clone());
    crate::ai::processor::spawn_ai_processor(
        pool.clone(),
        config.ai.clone(),
        config.storage.root.clone(),
        config.auth.jwt_secret.clone(),
        ai_active.clone(),
        ai_health.clone(),
    );
    crate::geo::processor::spawn_geo_processor(
        pool.clone(),
        config.geo.clone(),
        geo_active.clone(),
        geo_dataset_available.clone(),
        geo_dataset_downloading.clone(),
        geo_trigger.clone(),
    );
}

// ── Individual task spawners ─────────────────────────────────────────

/// Hourly housekeeping: purge expired refresh tokens, trim audit log
/// (30 days) and client diagnostic logs (14 days) in a single transaction,
/// then prune sync change-log tombstones (90 days) in its own.
/// Runs every hour, so the 30-day audit cutoff is enforced well within a day.
fn spawn_housekeeping(pool: SqlitePool) {
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(std::time::Duration::from_secs(3600));
        loop {
            interval.tick().await;
            let now = chrono::Utc::now().to_rfc3339();
            let audit_cutoff = (chrono::Utc::now() - chrono::Duration::days(30)).to_rfc3339();
            let log_cutoff = (chrono::Utc::now() - chrono::Duration::days(14)).to_rfc3339();

            match crate::db::begin_write(&pool).await {
                Ok(mut tx) => {
                    // 1. Expired refresh tokens. Revoked rows stay until they
                    //    expire — they are the chain a lost-response replay
                    //    is recognised by (N1a, `auth::refresh_chain`).
                    match crate::auth::refresh_chain::purge_expired(&mut *tx, &now).await {
                        Ok(n) if n > 0 => {
                            tracing::info!("Cleaned up {} expired refresh tokens", n);
                        }
                        Err(e) => tracing::error!("Failed to clean up tokens: {}", e),
                        _ => {}
                    }

                    // 2. Audit log entries older than 90 days
                    match sqlx::query("DELETE FROM audit_log WHERE created_at < ?")
                        .bind(&audit_cutoff)
                        .execute(&mut *tx)
                        .await
                    {
                        Ok(r) if r.rows_affected() > 0 => {
                            tracing::info!(
                                "Cleaned up {} old audit log entries (> 30 days)",
                                r.rows_affected()
                            );
                        }
                        Err(e) => tracing::error!("Failed to clean up audit log: {}", e),
                        _ => {}
                    }

                    // 3. Client diagnostic logs older than 14 days
                    match sqlx::query("DELETE FROM client_logs WHERE created_at < ?")
                        .bind(&log_cutoff)
                        .execute(&mut *tx)
                        .await
                    {
                        Ok(r) if r.rows_affected() > 0 => {
                            tracing::info!(
                                "Cleaned up {} old client log entries (> 14 days)",
                                r.rows_affected()
                            );
                        }
                        Err(e) => tracing::error!("Failed to clean up client logs: {}", e),
                        _ => {}
                    }

                    if let Err(e) = tx.commit().await {
                        tracing::error!("Housekeeping transaction commit failed: {}", e);
                    } else {
                        audit::log_background(
                            &pool,
                            audit::AuditEvent::HousekeepingComplete,
                            Some(serde_json::json!({"task": "housekeeping"})),
                        );
                    }
                }
                Err(e) => tracing::error!("Housekeeping: failed to begin transaction: {}", e),
            }

            // 4. Sync change-log tombstones (#38 A2).
            //
            // Deliberately OUTSIDE the transaction above. This one carries a
            // policy — it raises the retention floor that `fetch_delta`
            // enforces — and it must commit or roll back as a unit of its own;
            // sharing a transaction with the audit trim would let an unrelated
            // failure there discard a floor whose rows were already gone, which
            // is the one state that produces silent ghost rows on clients.
            match crate::gallery::retention::prune_change_log(
                &pool,
                crate::gallery::retention::TOMBSTONE_RETENTION_DAYS,
            )
            .await
            {
                Ok(outcome) if outcome.pruned > 0 => {
                    tracing::info!(
                        "Pruned {} sync change-log tombstones (> {} days); retention floor now {}",
                        outcome.pruned,
                        crate::gallery::retention::TOMBSTONE_RETENTION_DAYS,
                        outcome.floor,
                    );
                }
                Ok(_) => {}
                Err(e) => tracing::error!("Failed to prune sync change log: {}", e),
            }
        }
    });
}

/// Hourly purge of trash items past their retention window.
fn spawn_trash_purge(pool: SqlitePool, storage_root: PathBuf) {
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(std::time::Duration::from_secs(3600));
        loop {
            interval.tick().await;
            crate::trash::purge::purge_expired_trash(&pool, &storage_root).await;
        }
    });
}

/// Periodic sync to registered backup servers.
fn spawn_backup_sync(pool: SqlitePool, storage_root: PathBuf, accept_invalid_certs: bool) {
    tokio::spawn(async move {
        crate::backup::sync::background_sync_task(pool, storage_root, accept_invalid_certs).await;
    });
}

/// Push diagnostics snapshot from backup to primary every 15 min.
fn spawn_diagnostics_push(
    pool: SqlitePool,
    storage_root: PathBuf,
    db_path: PathBuf,
    accept_invalid_certs: bool,
) {
    tokio::spawn(async move {
        crate::backup::diagnostics::background_diagnostics_push_task(
            pool,
            storage_root,
            db_path,
            accept_invalid_certs,
        )
        .await;
    });
}

/// Forward audit logs from backup to primary in real time.
fn spawn_log_forward(
    pool: SqlitePool,
    audit_tx: tokio::sync::broadcast::Sender<AuditBroadcast>,
    accept_invalid_certs: bool,
) {
    tokio::spawn(async move {
        crate::backup::diagnostics::background_log_forward_task(
            pool,
            audit_tx,
            accept_invalid_certs,
        )
        .await;
    });
}

/// UDP LAN broadcast so other servers can discover us.
fn spawn_broadcast(pool: SqlitePool, server_port: u16) {
    tokio::spawn(async move {
        crate::backup::broadcast::background_broadcast_task(pool, server_port).await;
    });
}

/// Dedicated discovery listener on the configured discovery port.
fn spawn_discovery_listener(pool: SqlitePool, config: Arc<AppConfig>) {
    tokio::spawn(async move {
        crate::backup::discovery::run_discovery_listener(pool, config).await;
    });
}

/// Periodic authenticated peer heartbeat + self-healing over the discovery port
/// (item #10). No-op in practice until backup peers with shared keys exist.
fn spawn_heartbeat_sender(pool: SqlitePool, config: Arc<AppConfig>) {
    tokio::spawn(async move {
        crate::backup::heartbeat::run_heartbeat_sender(pool, config).await;
    });
}

/// Periodic filesystem scan that registers new files.
fn spawn_auto_scan(
    pool: SqlitePool,
    storage_root_swap: Arc<arc_swap::ArcSwap<PathBuf>>,
    interval_secs: u64,
    scan_lock: Arc<tokio::sync::Mutex<()>>,
    jwt_secret: String,
    geo_trigger: Arc<tokio::sync::Notify>,
) {
    tokio::spawn(async move {
        crate::backup::autoscan::background_auto_scan_task(
            pool,
            storage_root_swap,
            interval_secs,
            scan_lock,
            jwt_secret,
            geo_trigger,
        )
        .await;
    });
}

/// Conversion stuck-job watchdog (#18).
///
/// Periodically inspects the conversion pipeline. If it reports "converting" but
/// has made **zero** progress for longer than `stall_timeout_secs`, the pass is
/// wedged — a future hung outside the per-file 600s ffmpeg timeout, or a client
/// that declared an upload batch then disconnected. When that happens the
/// watchdog:
///   1. Logs the stall loudly (escalation signal for operators/monitoring).
///   2. Force-recovers via [`crate::conversion::force_reset`] — clears the
///      "converting" flag and any client batch pin so the AI/geo processors and
///      the banner resume ("system resumes subsequent jobs").
///   3. Kicks a fresh conversion pass to retry any files the wedged pass left
///      behind (best-effort: if the old pass still holds the conversion lock
///      this just queues a follow-up sweep).
///
/// `stall_timeout_secs == 0` disables the watchdog (the task isn't spawned).
fn spawn_conversion_watchdog(
    pool: SqlitePool,
    storage_root_swap: Arc<arc_swap::ArcSwap<PathBuf>>,
    jwt_secret: String,
    stall_timeout_secs: u64,
) {
    if stall_timeout_secs == 0 {
        tracing::info!("[WATCHDOG] Conversion stuck-job watchdog disabled (timeout = 0)");
        return;
    }
    tokio::spawn(async move {
        // Poll at a fraction of the threshold so detection latency stays small
        // relative to the timeout, floored/capped to sane bounds.
        let check_every = (stall_timeout_secs / 10).clamp(30, 300);
        let mut interval = tokio::time::interval(std::time::Duration::from_secs(check_every));
        tracing::info!(
            stall_timeout_secs,
            check_every,
            "[WATCHDOG] Conversion stuck-job watchdog started"
        );
        loop {
            interval.tick().await;
            if let Some(idle_secs) = crate::conversion::stall_check(stall_timeout_secs) {
                tracing::error!(
                    idle_secs,
                    stall_timeout_secs,
                    "[WATCHDOG] Conversion pipeline STALLED — no progress for {}s \
                     (threshold {}s). Force-recovering so AI/geo processing resumes.",
                    idle_secs,
                    stall_timeout_secs
                );
                crate::conversion::force_reset("watchdog: no progress past stall timeout");

                // Best-effort retry of any files the wedged pass left behind.
                let pool = pool.clone();
                let root = (**storage_root_swap.load()).clone();
                let jwt = jwt_secret.clone();
                tokio::spawn(async move {
                    crate::ingest::run_conversion_pass(pool, root, jwt).await;
                });
            }
        }
    });
}

/// Resume any interrupted encryption migration on startup.
fn spawn_encryption_migration(pool: SqlitePool, storage_root: PathBuf, jwt_secret: String) {
    tokio::spawn(async move {
        crate::photos::server_migrate::resume_migration_on_startup(pool, storage_root, jwt_secret)
            .await;
    });
}

/// Hourly cleanup of expired export zip files (24-hour TTL).
fn spawn_export_cleanup(pool: SqlitePool, storage_root_swap: Arc<arc_swap::ArcSwap<PathBuf>>) {
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(std::time::Duration::from_secs(3600));
        loop {
            interval.tick().await;
            let now = chrono::Utc::now().to_rfc3339();
            let storage_root = storage_root_swap.load();

            // Find expired export files
            let expired: Vec<(String, String, String)> = match sqlx::query_as::<_, (String, String, String)>(
                "SELECT ef.id, ef.file_path, ef.job_id FROM export_files ef WHERE ef.expires_at < ?",
            )
            .bind(&now)
            .fetch_all(&pool)
            .await
            {
                Ok(rows) => rows,
                Err(e) => {
                    tracing::error!("Export cleanup: failed to query expired files: {}", e);
                    continue;
                }
            };

            if expired.is_empty() {
                continue;
            }

            let mut deleted_count = 0u64;
            let mut job_ids = std::collections::HashSet::new();

            for (file_id, file_path, job_id) in &expired {
                // Delete file from disk
                let full_path = storage_root.join(file_path);
                if tokio::fs::try_exists(&full_path).await.unwrap_or(false) {
                    if let Err(e) = tokio::fs::remove_file(&full_path).await {
                        tracing::warn!(file_id = %file_id, error = %e, "Failed to delete expired export file");
                    }
                }

                // Delete DB record
                if let Err(e) = sqlx::query("DELETE FROM export_files WHERE id = ?")
                    .bind(file_id)
                    .execute(&pool)
                    .await
                {
                    tracing::error!(file_id = %file_id, error = %e, "Failed to delete export file record");
                } else {
                    deleted_count += 1;
                }

                job_ids.insert(job_id.clone());
            }

            // Clean up empty export directories and completed/failed jobs with no remaining files
            for job_id in &job_ids {
                let remaining: Option<(i64,)> =
                    sqlx::query_as("SELECT COUNT(*) FROM export_files WHERE job_id = ?")
                        .bind(job_id)
                        .fetch_optional(&pool)
                        .await
                        .ok()
                        .flatten();

                if remaining.map(|(c,)| c).unwrap_or(0) == 0 {
                    // Remove export directory
                    let export_dir = storage_root.join("exports").join(job_id);
                    if tokio::fs::try_exists(&export_dir).await.unwrap_or(false) {
                        let _ = tokio::fs::remove_dir_all(&export_dir).await;
                    }
                    // Delete the job record
                    let _ = sqlx::query("DELETE FROM export_jobs WHERE id = ?")
                        .bind(job_id)
                        .execute(&pool)
                        .await;
                }
            }

            if deleted_count > 0 {
                tracing::info!(
                    "Export cleanup: removed {} expired export files",
                    deleted_count
                );
                audit::log_background(
                    &pool,
                    audit::AuditEvent::HousekeepingComplete,
                    Some(
                        serde_json::json!({"task": "export_cleanup", "files_removed": deleted_count}),
                    ),
                );
            }
        }
    });
}

/// Storage health monitor — probes the storage root every 10 seconds by
/// writing and reading back a small sentinel file.  If the probe fails
/// (e.g. network drive disconnected), the `storage_available` flag is set
/// to `false` and handlers return 503 instead of hanging on stale I/O.
///
/// When the storage comes back, the flag is restored and normal operation
/// resumes automatically.
fn spawn_storage_health_monitor(
    storage_root_swap: Arc<arc_swap::ArcSwap<PathBuf>>,
    storage_available: Arc<AtomicBool>,
) {
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(std::time::Duration::from_secs(10));
        let mut was_available = true;

        loop {
            interval.tick().await;

            let storage_root = (**storage_root_swap.load()).clone();
            let probe_path = storage_root.join(".storage_probe");

            let probe_ok = probe_storage(&probe_path).await;

            let previously_available = storage_available.load(Ordering::Relaxed);
            storage_available.store(probe_ok, Ordering::Relaxed);

            if probe_ok && !previously_available {
                tracing::info!(
                    "Storage reconnected — resuming normal operation (root: {:?})",
                    storage_root
                );
                was_available = true;
            } else if !probe_ok && was_available {
                tracing::error!(
                    "Storage unavailable — probe failed at {:?}. \
                     Will retry every 10 seconds until reconnected.",
                    storage_root
                );
                was_available = false;
            } else if !probe_ok {
                tracing::warn!(
                    "Storage still unavailable — retrying in 10s (root: {:?})",
                    storage_root
                );
            }
        }
    });
}

/// Attempt to write and read back a sentinel file to verify storage is healthy.
async fn probe_storage(probe_path: &std::path::Path) -> bool {
    use tokio::io::AsyncWriteExt;

    let payload = b"storage-health-probe";

    // Try to write the probe file
    let write_result = async {
        let mut file = tokio::fs::File::create(probe_path).await?;
        file.write_all(payload).await?;
        file.flush().await?;
        Ok::<(), std::io::Error>(())
    }
    .await;

    if write_result.is_err() {
        // Clean up on failure (best-effort)
        let _ = tokio::fs::remove_file(probe_path).await;
        return false;
    }

    // Try to read it back and verify contents
    match tokio::fs::read(probe_path).await {
        Ok(data) if data == payload => {
            // Clean up probe file (best-effort)
            let _ = tokio::fs::remove_file(probe_path).await;
            true
        }
        _ => {
            let _ = tokio::fs::remove_file(probe_path).await;
            false
        }
    }
}

/// One-time startup task: re-read EXIF orientation for all photos and fix
/// width/height where orientations 5-8 had the dimensions un-swapped.
/// Every-boot, idempotent: correct the `blobs` rows of #49 rendition blobs
/// (size and format from the file on disk) — TODO.md §1 O11.
fn spawn_rung_blob_repair(pool: SqlitePool, storage_root: PathBuf) {
    tokio::spawn(async move {
        if let Err(e) = crate::transcode::rung_blob_repair::repair(&pool, &storage_root).await {
            tracing::warn!(error = %e, "[LADDER-REPAIR] rung blob row check failed");
        }
    });
}

fn spawn_dimension_repair(pool: SqlitePool, storage_root: PathBuf) {
    tokio::spawn(async move {
        crate::photos::metadata::repair_orientation_dimensions(&pool, &storage_root).await;
    });
}

/// One-time startup task: regenerate thumbnails for photos with EXIF
/// orientation ≥ 2 so portrait camera photos display correctly.
fn spawn_thumbnail_orientation_repair(pool: SqlitePool, storage_root: PathBuf) {
    tokio::spawn(async move {
        crate::photos::thumbnail::repair_thumbnail_orientation(&pool, &storage_root).await;
    });
}

/// One-time startup task (item #29): clear the `panorama` subtype off tall
/// (`height > width`) photos that the retired vertical-pano heuristic mistagged.
/// Runs before the subtype backfill (which has a 15 s delay) so the NULLed rows
/// get re-evaluated and only genuine GPano panos are re-tagged.
fn spawn_vertical_pano_repair(pool: SqlitePool) {
    tokio::spawn(async move {
        crate::photos::metadata::repair_vertical_pano_mistags(&pool).await;
    });
}

/// One-time startup task (Q6): un-tag phone backups the retired Android
/// aspect rules called panoramas, and move partial-sphere 360° tags to the
/// flat panorama viewer. Latched + undo record; see `metadata::pano_repair`.
fn spawn_pano_repair_v2(pool: SqlitePool, storage_root: PathBuf) {
    tokio::spawn(async move {
        crate::photos::metadata::repair_pano_subtypes_v2(&pool, &storage_root).await;
    });
}

/// One-time startup task: backfill `photo_subtype` for photos imported
/// before XMP / aspect-ratio panorama detection landed.  Without this,
/// users with existing libraries see panoramas and 360° photos rendered
/// as ordinary stills (no PANO/360° badge, no panorama viewer) until they
/// manually trigger a re-scan.  Bounded to 50 000 rows per boot so the
/// startup cost stays predictable on huge libraries; subsequent boots
/// pick up where this one left off.
fn spawn_photo_subtype_backfill(pool: SqlitePool, storage_root: PathBuf) {
    tokio::spawn(async move {
        // Tiny delay so we don't compete with the heavier dimension /
        // thumbnail repair tasks for I/O on first boot.
        tokio::time::sleep(std::time::Duration::from_secs(15)).await;
        let n = crate::photos::metadata::backfill_photo_subtypes_all_users(
            &pool,
            &storage_root,
            50_000,
        )
        .await;
        if n > 0 {
            tracing::info!(
                "[startup] photo_subtype backfill tagged {} existing photos",
                n
            );
        }
    });
}

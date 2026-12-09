//! Centralized API route definitions.
//!
//! Each helper builds a [`Router`] fragment for one domain. [`api_routes()`]
//! merges them all under the `/api` prefix consumed by `main.rs`.
//!
//! ## Wizard gating
//!
//! Routes are split into two groups:
//!
//! * **Wizard-open routes** (`setup_routes`, `auth_routes`) — callable while
//!   the first-run wizard is still in progress. The wizard itself, login,
//!   and 2FA endpoints all live here.
//! * **Wizard-gated routes** — every other domain. The
//!   [`crate::setup::wizard_gate::require_wizard_completed`] middleware is
//!   applied to this group so all of them return 403 with
//!   `error_code: "wizard_incomplete"` until the admin finalizes the
//!   wizard at the final step. The web frontend reads that code and
//!   redirects to `/welcome`.

use axum::routing::{delete, get, patch, post, put};
use axum::Router;

use crate::setup::wizard_gate::require_wizard_completed;
use crate::state::AppState;

/// Assemble every API route into a single router (mounted at `/api` by main).
///
/// `state` is required so the wizard-gate middleware can be constructed with
/// `from_fn_with_state` — it needs the same state to perform its DB lookup.
pub fn api_routes(state: AppState) -> Router<AppState> {
    // Routes that must remain reachable while the wizard is incomplete.
    //
    // The wizard itself drives admin endpoints (storage, port, SSL, users,
    // backup pairing/restore) so those groups stay open. They are still
    // protected by the normal `AuthUser` + `require_admin` checks at the
    // handler level. What we *don't* want is a half-finished wizard letting
    // someone manually navigate to `/gallery`, `/photos/{id}`, `/albums`,
    // etc. — those touch user content and are gated below.
    let open = Router::new()
        .merge(setup_routes())
        .merge(auth_routes())
        .merge(admin_routes())
        .merge(import_routes())
        .merge(backup_routes())
        .merge(download_routes())
        .merge(client_log_routes())
        .merge(diagnostics_routes());

    // User-data routes — gated until `wizard_completed = true`. Each one
    // returns 403 with `error_code: "wizard_incomplete"` while the flag is
    // unset; the SPA reads that code and forwards the user back to the
    // wizard at step 1.
    let gated = Router::new()
        .merge(blob_routes())
        .merge(photo_routes())
        .merge(gallery_routes())
        .merge(trash_routes())
        .merge(sharing_routes())
        .merge(tag_routes())
        .merge(export_routes())
        .merge(ai_routes())
        .merge(geo_routes())
        .layer(axum::middleware::from_fn_with_state(
            state,
            require_wizard_completed,
        ));

    // Outside the wizard gate: an unknown path is 404 whatever the wizard state.
    open.merge(gated).fallback(api_not_found)
}

/// Fallback for every unknown `/api/*` path: a JSON 404.
///
/// Without it the outer SPA `fallback_service` answered `200 text/html` with
/// `index.html`, so a client that typoed an endpoint parsed HTML (TODO §2).
/// Axum 0.8 uses a nested router's own fallback before the outer one. INFO,
/// not WARN: bots probe `/api/*`, and the deploy census counts WARNs.
pub async fn api_not_found(
    method: axum::http::Method,
    uri: axum::extract::OriginalUri,
) -> crate::error::AppError {
    tracing::info!(%method, path = %uri.0.path(), "unknown API route -> 404");
    crate::error::AppError::NotFound
}

// ── Setup & first-run ────────────────────────────────────────────────

fn setup_routes() -> Router<AppState> {
    Router::new()
        .route("/setup/status", get(crate::setup::handlers::status))
        .route("/setup/init", post(crate::setup::handlers::init))
        .route("/setup/finalize", post(crate::setup::handlers::finalize))
        .route("/setup/pair", post(crate::setup::pair::pair))
        .route("/setup/discover", get(crate::setup::discovery::discover))
        .route(
            "/setup/verify-backup",
            post(crate::setup::pair::verify_backup),
        )
}

// ── Authentication & 2FA ─────────────────────────────────────────────

fn auth_routes() -> Router<AppState> {
    Router::new()
        .route("/auth/register", post(crate::auth::handlers::register))
        .route("/auth/login", post(crate::auth::handlers::login))
        .route("/auth/login/totp", post(crate::auth::handlers::login_totp))
        .route("/auth/refresh", post(crate::auth::handlers::refresh))
        .route("/auth/logout", post(crate::auth::handlers::logout))
        .route(
            "/auth/password",
            put(crate::auth::handlers::change_password),
        )
        .route(
            "/auth/verify-password",
            post(crate::auth::handlers::verify_password),
        )
        .route(
            "/auth/2fa/status",
            get(crate::auth::handlers::get_2fa_status),
        )
        .route("/auth/2fa/setup", post(crate::auth::handlers::setup_2fa))
        .route(
            "/auth/2fa/confirm",
            post(crate::auth::handlers::confirm_2fa),
        )
        .route(
            "/auth/2fa/disable",
            post(crate::auth::handlers::disable_2fa),
        )
}

// ── Encrypted blobs ──────────────────────────────────────────────────

fn blob_routes() -> Router<AppState> {
    Router::new()
        .route("/blobs", post(crate::blobs::handlers::upload))
        .route("/blobs", get(crate::blobs::handlers::list))
        .route("/blobs/{id}", get(crate::blobs::download::download))
        // Decrypted, Range-capable media for <video>/<audio> (O11)
        .route(
            "/blobs/{id}/stream",
            get(crate::photos::serve::serve_blob_stream),
        )
        .route("/blobs/{id}", delete(crate::blobs::handlers::delete))
        .route(
            "/blobs/{id}/thumb",
            get(crate::blobs::download::download_thumb),
        )
        // Blob soft-delete to trash (encrypted mode)
        .route(
            "/blobs/{id}/trash",
            post(crate::trash::operations::soft_delete_blob),
        )
}

// ── Downloads (public, unauthenticated) ──────────────────────────────

fn download_routes() -> Router<AppState> {
    Router::new().route(
        "/downloads/android",
        get(crate::downloads::handlers::android_apk),
    )
}

// ── Admin — user management, storage, port, SSL, import ──────────────

fn admin_routes() -> Router<AppState> {
    Router::new()
        // User management
        .route("/admin/users", post(crate::setup::admin::create_user))
        .route("/admin/users", get(crate::setup::admin::list_users))
        .route(
            "/admin/users/{id}",
            delete(crate::setup::admin::delete_user),
        )
        .route(
            "/admin/users/{id}/role",
            put(crate::setup::admin::update_user_role),
        )
        .route(
            "/admin/users/{id}/password",
            put(crate::setup::admin::admin_reset_password),
        )
        .route(
            "/admin/users/{id}/2fa",
            delete(crate::setup::admin_2fa::admin_reset_2fa),
        )
        .route(
            "/admin/users/{id}/2fa/setup",
            post(crate::setup::admin_2fa::admin_setup_2fa),
        )
        .route(
            "/admin/users/{id}/2fa/confirm",
            post(crate::setup::admin_2fa::admin_confirm_2fa),
        )
        // Storage
        .route("/admin/storage", get(crate::setup::storage::get_storage))
        .route("/admin/storage", put(crate::setup::storage::update_storage))
        .route(
            "/admin/storage/test-smb",
            post(crate::setup::storage::test_smb),
        )
        .route(
            "/admin/browse",
            get(crate::setup::storage::browse_directory),
        )
        .route(
            "/admin/pick-directory",
            get(crate::setup::storage::pick_directory),
        )
        .route(
            "/admin/resolve-sentinel",
            get(crate::setup::storage::resolve_storage_sentinel),
        )
        // Port
        .route("/admin/port", get(crate::setup::port::get_port))
        .route("/admin/port", put(crate::setup::port::update_port))
        .route("/admin/restart", post(crate::setup::port::restart_server))
        // SSL/TLS
        .route("/admin/ssl", get(crate::setup::ssl::get_ssl))
        .route("/admin/ssl", put(crate::setup::ssl::update_ssl))
        .route(
            "/admin/ssl/letsencrypt",
            post(crate::setup::ssl::provision_letsencrypt),
        )
        .route(
            "/admin/ssl/local-ca",
            post(crate::setup::ssl::provision_local_ca),
        )
        .route(
            "/admin/ssl/local-ca/bundle",
            get(crate::setup::ssl::download_local_ca_bundle),
        )
        // Server-side import
        .route("/admin/import/scan", get(crate::setup::import::import_scan))
        .route("/admin/import/file", get(crate::setup::import::import_file))
        .route(
            "/admin/import/ingest",
            post(crate::setup::import::import_ingest),
        )
        // Orphan-thumbnail quarantine (TODO.md F1) — dry run unless apply
        .route(
            "/admin/maintenance/orphan-thumbnails",
            post(crate::maintenance::handlers::sweep_orphan_thumbnails),
        )
        .route(
            "/admin/maintenance/orphan-thumbnails/restore",
            post(crate::maintenance::handlers::restore_orphan_thumbnails),
        )
        .route(
            "/admin/maintenance/orphan-thumbnails/purge",
            post(crate::maintenance::handlers::purge_orphan_thumbnails),
        )
        // Legacy secure-clone reclaim (TODO.md §4d S5) — dry run unless apply
        .route(
            "/admin/maintenance/secure-clones",
            post(crate::maintenance::handlers::reclaim_secure_clones),
        )
        .route(
            "/admin/maintenance/secure-clones/undo",
            post(crate::maintenance::handlers::undo_secure_clones),
        )
        .route(
            "/admin/maintenance/secure-clones/purge",
            post(crate::maintenance::handlers::purge_secure_clones),
        )
        // Oversized GIF thumbnail regeneration (TODO.md §4e N3f) — dry run unless apply
        .route(
            "/admin/maintenance/gif-thumbnails",
            post(crate::maintenance::handlers::regenerate_gif_thumbnails),
        )
        .route(
            "/admin/maintenance/gif-thumbnails/undo",
            post(crate::maintenance::handlers::undo_gif_thumbnails),
        )
        .route(
            "/admin/maintenance/gif-thumbnails/purge",
            post(crate::maintenance::handlers::purge_gif_thumbnails),
        )
        // Re-tag animated images stored as `photo` (TODO.md §1 O1) — dry run unless apply
        .route(
            "/admin/maintenance/animated-retag",
            post(crate::maintenance::handlers::retag_animated),
        )
        .route(
            "/admin/maintenance/animated-retag/undo",
            post(crate::maintenance::handlers::undo_animated_retag),
        )
}

// ── Google Photos / metadata import ──────────────────────────────────

fn import_routes() -> Router<AppState> {
    Router::new()
        .route(
            "/import/metadata",
            post(crate::import::handlers::import_metadata),
        )
        .route(
            "/import/metadata/batch",
            post(crate::import::handlers::batch_import_metadata),
        )
        .route(
            "/import/metadata/upload",
            post(crate::import::handlers::upload_sidecar),
        )
        .route(
            "/admin/import/google-photos/scan",
            get(crate::import::takeout::scan_takeout),
        )
        .route(
            "/admin/import/google-photos",
            post(crate::import::takeout::import_takeout),
        )
        .route(
            "/admin/import/google-photos/backfill-albums",
            post(crate::import::takeout::backfill_takeout_albums),
        )
        .route(
            "/photos/{id}/metadata",
            get(crate::import::handlers::get_photo_metadata),
        )
        .route(
            "/photos/{id}/metadata",
            delete(crate::import::handlers::delete_photo_metadata),
        )
}

// ── Photos — list, serve, upload, scan, copy, render ─────────────────

fn photo_routes() -> Router<AppState> {
    Router::new()
        .route("/photos", get(crate::photos::handlers::list_photos))
        .route(
            "/photos/encrypted-sync",
            get(crate::gallery::sync::encrypted_sync),
        )
        .route(
            "/photos/source-albums",
            get(crate::import::takeout::list_source_albums),
        )
        .route(
            "/photos/source-albums/dismiss",
            post(crate::import::takeout::dismiss_source_album),
        )
        .route(
            "/photos/summary",
            get(crate::gallery::summary::photos_summary),
        )
        .route(
            "/photos/register",
            post(crate::photos::handlers::register_photo),
        )
        .route(
            "/photos/register-encrypted",
            post(crate::photos::handlers::register_encrypted_photo),
        )
        .route(
            "/photos/lookup-hashes",
            post(crate::photos::handlers::lookup_hashes),
        )
        .route("/photos/held", post(crate::photos::held::held))
        .route("/photos/upload", post(crate::photos::upload::upload_photo))
        .route("/photos/{id}/file", get(crate::photos::serve::serve_photo))
        .route(
            "/photos/{id}/source-file",
            get(crate::photos::serve::serve_source_file),
        )
        .route(
            "/photos/{id}/thumb",
            get(crate::photos::serve::serve_thumbnail),
        )
        .route(
            "/photos/{id}/thumbnail",
            get(crate::photos::serve::serve_thumbnail),
        )
        .route("/photos/{id}/web", get(crate::photos::serve::serve_web))
        .route(
            "/photos/{id}/motion-video",
            get(crate::photos::serve::serve_motion_video),
        )
        .route(
            "/photos/burst/{burst_id}",
            get(crate::photos::handlers::list_burst_photos),
        )
        .route(
            "/photos/detect-bursts",
            post(crate::photos::handlers::detect_bursts),
        )
        .route(
            "/photos/{id}/favorite",
            put(crate::photos::handlers::toggle_favorite),
        )
        .route("/photos/{id}/crop", put(crate::editing::save::set_crop))
        .route("/photos/crop-sync", get(crate::editing::save::crop_sync))
        .route(
            "/photos/favorite-sync",
            get(crate::photos::handlers::favorite_sync),
        )
        .route(
            "/photos/dimensions",
            patch(crate::photos::handlers::batch_update_dimensions),
        )
        // Photo soft-delete to trash
        .route(
            "/photos/{id}",
            delete(crate::trash::operations::soft_delete_photo),
        )
        // Edit copies
        .route(
            "/photos/{id}/copies",
            post(crate::editing::edit_copies::create_edit_copy),
        )
        .route(
            "/photos/{id}/copies",
            get(crate::editing::edit_copies::list_edit_copies),
        )
        .route(
            "/photos/{id}/copies/{copy_id}",
            delete(crate::editing::edit_copies::delete_edit_copy),
        )
        // Duplicate photo (save as rendered copy)
        .route(
            "/photos/{id}/duplicate",
            post(crate::editing::save_copy::duplicate_photo),
        )
        // Render with baked-in edits (on-demand download)
        .route(
            "/photos/{id}/render",
            post(crate::editing::render_download::render_photo),
        )
        // Scan & register
        .route(
            "/admin/photos/scan",
            post(crate::photos::scan::scan_and_register),
        )
        // Conversion progress
        .route(
            "/admin/conversion-status",
            get(crate::conversion::conversion_status),
        )
        // Client-declared conversion batch pin (banner denominator, #11)
        .route(
            "/admin/conversion-batch/start",
            post(crate::conversion::conversion_batch_start),
        )
        .route(
            "/admin/conversion-batch/end",
            post(crate::conversion::conversion_batch_end),
        )
        // Manual stuck-conversion recovery (watchdog escape hatch, #18)
        .route(
            "/admin/conversion/reset",
            post(crate::conversion::conversion_reset),
        )
        // Re-admit files retired by the three-strike conversion cap (#40)
        .route(
            "/admin/conversion/retry-failed",
            post(crate::conversion::conversion_retry_failed),
        )
        // Transcode GPU status
        .route(
            "/transcode/status",
            get(crate::transcode::handlers::transcode_status),
        )
        // Encryption key storage
        .route(
            "/admin/encryption/store-key",
            post(crate::photos::encryption::store_encryption_key),
        )
        // Re-admit photos abandoned by the encryption attempt cap (B3a). The
        // counterpart to /admin/conversion/retry-failed above — and the more
        // urgent of the two, since a parked photo is plaintext at rest.
        .route(
            "/admin/encryption/retry-parked",
            post(crate::photos::encryption::retry_parked_encryption),
        )
        // Storage stats
        .route(
            "/settings/storage-stats",
            get(crate::photos::storage_stats::get_storage_stats),
        )
        // Metadata editing
        .route(
            "/photos/{id}/metadata",
            patch(crate::photos::metadata_edit::update_metadata),
        )
        .route(
            "/photos/{id}/metadata/full",
            get(crate::photos::metadata_edit::get_full_metadata),
        )
        .route(
            "/photos/{id}/metadata/write-exif",
            post(crate::photos::metadata_edit::write_exif_to_file),
        )
        // Batch date repair — dry run by default, with undo (TODO §4b P1b)
        .route(
            "/photos/dates/repair",
            post(crate::photos::date_repair::repair_dates),
        )
        .route(
            "/photos/dates/repair/undo",
            post(crate::photos::date_repair::undo_repair),
        )
        .route(
            "/photos/dates/needs-repair",
            get(crate::photos::date_repair::needs_repair_handler),
        )
}

// ── Secure galleries ─────────────────────────────────────────────────

fn gallery_routes() -> Router<AppState> {
    Router::new()
        .route(
            "/galleries/secure",
            get(crate::gallery::secure::list_secure_galleries),
        )
        .route(
            "/galleries/secure",
            post(crate::gallery::secure::create_secure_gallery),
        )
        .route(
            "/galleries/secure/unlock",
            post(crate::gallery::secure::unlock_secure_galleries),
        )
        .route(
            "/galleries/secure/renew",
            post(crate::gallery::secure::renew_secure_token),
        )
        .route(
            "/galleries/secure/blob-ids",
            get(crate::gallery::secure::list_secure_blob_ids),
        )
        .route(
            "/galleries/secure/items",
            get(crate::gallery::secure::list_all_gallery_items),
        )
        .route(
            "/galleries/secure/{id}",
            delete(crate::gallery::secure::delete_secure_gallery)
                .patch(crate::gallery::secure::patch_secure_gallery),
        )
        .route(
            "/galleries/secure/{id}/items",
            get(crate::gallery::secure::list_gallery_items),
        )
        .route(
            "/galleries/secure/{id}/items",
            post(crate::gallery::secure::add_gallery_item),
        )
        .route(
            "/galleries/secure/{id}/items/{item_id}",
            delete(crate::gallery::secure::remove_gallery_item),
        )
        .route(
            "/galleries/secure/{id}/items/{item_id}/move",
            post(crate::gallery::secure::move_gallery_item),
        )
        .route(
            "/galleries/secure/{id}/items/{item_id}/crop",
            put(crate::gallery::secure::set_gallery_item_crop),
        )
        .route(
            "/galleries/secure/{id}/items/{item_id}/duplicate",
            post(crate::editing::save_copy::duplicate_secure_item),
        )
}

// ── Trash ────────────────────────────────────────────────────────────

fn trash_routes() -> Router<AppState> {
    Router::new()
        .route("/trash", get(crate::trash::handlers::list_trash))
        .route("/trash", delete(crate::trash::operations::empty_trash))
        .route(
            "/trash/{id}",
            delete(crate::trash::operations::permanent_delete),
        )
        .route(
            "/trash/{id}/restore",
            post(crate::trash::operations::restore_from_trash),
        )
        .route(
            "/trash/{id}/thumb",
            get(crate::trash::handlers::serve_trash_thumbnail),
        )
}

// ── Backup — server management, sync, serve, recovery ────────────────

fn backup_routes() -> Router<AppState> {
    Router::new()
        // Admin backup management
        .route(
            "/admin/backup/servers",
            get(crate::backup::handlers::list_backup_servers),
        )
        .route(
            "/admin/backup/servers",
            post(crate::backup::handlers::add_backup_server),
        )
        .route(
            "/admin/backup/servers/{id}",
            put(crate::backup::handlers::update_backup_server),
        )
        .route(
            "/admin/backup/servers/{id}",
            delete(crate::backup::handlers::remove_backup_server),
        )
        .route(
            "/admin/backup/servers/{id}/status",
            get(crate::backup::handlers::check_backup_server_status),
        )
        .route(
            "/admin/backup/servers/{id}/logs",
            get(crate::backup::mode::get_sync_logs),
        )
        .route(
            "/admin/backup/servers/{id}/sync",
            post(crate::backup::sync::trigger_sync),
        )
        .route(
            "/admin/backup/servers/{id}/recover",
            post(crate::backup::recovery::recover_from_backup),
        )
        .route(
            "/admin/backup/servers/{id}/photos",
            get(crate::backup::proxy::proxy_backup_photos),
        )
        .route(
            "/admin/backup/servers/{id}/photos/{photo_id}/thumb",
            get(crate::backup::proxy::proxy_backup_thumbnail),
        )
        .route(
            "/admin/backup/servers/{id}/diagnostics",
            get(crate::backup::diagnostics::get_backup_diagnostics),
        )
        .route(
            "/admin/backup/discover",
            get(crate::backup::discover::discover_servers),
        )
        .route(
            "/admin/backup/mode",
            get(crate::backup::mode::get_backup_mode),
        )
        .route(
            "/admin/backup/mode",
            post(crate::backup::mode::set_backup_mode),
        )
        // Audio backup setting
        .route(
            "/settings/audio-backup",
            get(crate::backup::mode::get_audio_backup_setting),
        )
        .route(
            "/admin/audio-backup",
            put(crate::backup::mode::set_audio_backup_setting),
        )
        // Auto-scan trigger
        .route(
            "/admin/photos/auto-scan",
            post(crate::backup::autoscan::trigger_auto_scan),
        )
        // Server-to-server backup endpoints (API-key auth)
        .route(
            "/backup/list",
            get(crate::backup::serve::backup_list_photos),
        )
        .route(
            "/backup/list-trash",
            get(crate::backup::serve::backup_list_trash),
        )
        .route(
            "/backup/list-users",
            get(crate::backup::serve_users::backup_list_users),
        )
        .route(
            "/backup/list-users-full",
            get(crate::backup::serve_users::backup_list_users_full),
        )
        .route(
            "/backup/upsert-user",
            post(crate::backup::serve_users::backup_upsert_user),
        )
        .route(
            "/backup/receive",
            post(crate::backup::serve_receive::backup_receive),
        )
        .route(
            "/backup/receive-photo-rows",
            post(crate::backup::serve::backup_receive_photo_rows),
        )
        .route(
            "/backup/receive-trash-rows",
            post(crate::backup::serve::backup_receive_trash_rows),
        )
        .route(
            "/backup/sync-deletions",
            post(crate::backup::serve::backup_sync_deletions),
        )
        .route(
            "/backup/sync-user-deletions",
            post(crate::backup::serve_users::backup_sync_user_deletions),
        )
        .route(
            "/backup/sync-secure-galleries",
            post(crate::backup::serve::backup_sync_secure_galleries),
        )
        .route(
            "/backup/list-blobs",
            get(crate::backup::serve::backup_list_blobs),
        )
        .route(
            "/backup/receive-blob",
            post(crate::backup::serve::backup_receive_blob),
        )
        .route(
            "/backup/sync-metadata",
            post(crate::backup::serve::backup_sync_metadata),
        )
        .route(
            "/backup/download/{photo_id}",
            get(crate::backup::serve::backup_download_photo),
        )
        .route(
            "/backup/download/{photo_id}/thumb",
            get(crate::backup::serve::backup_download_thumb),
        )
        .route(
            "/backup/request-sync",
            post(crate::backup::sync::handle_request_sync),
        )
        .route(
            "/admin/backup/force-sync",
            post(crate::backup::sync::force_sync_from_primary),
        )
        .route(
            "/backup/push-to",
            post(crate::backup::recovery::push_sync_to_target),
        )
        .route(
            "/backup/recovery-callback",
            post(crate::backup::recovery::recovery_callback),
        )
        .route(
            "/backup/report",
            post(crate::backup::diagnostics::receive_backup_report),
        )
        .route(
            "/backup/forward-logs",
            post(crate::backup::diagnostics::receive_forwarded_logs),
        )
}

// ── Shared albums ────────────────────────────────────────────────────

fn sharing_routes() -> Router<AppState> {
    Router::new()
        .route(
            "/sharing/albums",
            get(crate::gallery::shared::list_shared_albums),
        )
        .route(
            "/sharing/albums",
            post(crate::gallery::shared::create_shared_album),
        )
        .route(
            "/sharing/albums/{id}",
            delete(crate::gallery::shared::delete_shared_album),
        )
        .route(
            "/sharing/albums/{id}/members",
            get(crate::gallery::shared::list_members),
        )
        .route(
            "/sharing/albums/{id}/members",
            post(crate::gallery::shared::add_member),
        )
        .route(
            "/sharing/albums/{id}/members/{user_id}",
            delete(crate::gallery::shared::remove_member),
        )
        .route(
            "/sharing/albums/{id}/photos",
            get(crate::gallery::shared::list_shared_photos),
        )
        .route(
            "/sharing/albums/{id}/photos",
            post(crate::gallery::shared::add_photo),
        )
        .route(
            "/sharing/albums/{id}/photos/batch",
            post(crate::gallery::shared::add_photos_batch),
        )
        .route(
            "/sharing/albums/{album_id}/photos/{photo_id}",
            delete(crate::gallery::shared::remove_photo),
        )
        .route(
            "/sharing/users",
            get(crate::gallery::shared::list_users_for_sharing),
        )
}

// ── Tags & search ────────────────────────────────────────────────────

fn tag_routes() -> Router<AppState> {
    Router::new()
        .route("/tags", get(crate::tags::handlers::list_tags))
        .route(
            "/photos/{id}/tags",
            get(crate::tags::handlers::get_photo_tags),
        )
        .route("/photos/{id}/tags", post(crate::tags::handlers::add_tag))
        .route(
            "/photos/{id}/tags",
            delete(crate::tags::handlers::remove_tag),
        )
        .route("/search", get(crate::tags::handlers::search_photos))
}

// ── Client diagnostic logs ───────────────────────────────────────────

fn client_log_routes() -> Router<AppState> {
    Router::new()
        .route(
            "/client-logs",
            post(crate::client_logs::handlers::submit_logs),
        )
        .route(
            "/admin/client-logs",
            get(crate::client_logs::handlers::list_logs),
        )
        // Server activity flag (AI / geo backfill running) — open to any
        // authenticated user; the AuthUser extractor is enforced by the
        // handler itself if needed.  Placed in a wizard-open group so the
        // SPA can poll it without redirecting through the wizard.
        .route(
            "/status/activity",
            get(crate::health::handlers::activity_status),
        )
        // Server-authoritative encryption progress — single source of truth for
        // the encryption banner on every client (item #1).
        .route("/status/encryption", get(crate::status::encryption_status))
        // Clients report their own queued-upload counts so the server total
        // reflects work it can't see yet, e.g. Android local backup (item #2).
        .route(
            "/status/encryption/contribute",
            post(crate::status::contribute),
        )
        // Real-time album/gallery change stream (SSE) so clients refetch within
        // seconds instead of waiting for the next periodic sync (item #11).
        .route("/sync/events", get(crate::health::handlers::sync_events))
}

// ── Server diagnostics & audit ───────────────────────────────────────

fn diagnostics_routes() -> Router<AppState> {
    Router::new()
        .route(
            "/admin/diagnostics",
            get(crate::diagnostics::handlers::get_diagnostics),
        )
        .route(
            "/admin/diagnostics/config",
            get(crate::diagnostics::handlers::get_diagnostics_config),
        )
        .route(
            "/admin/diagnostics/config",
            put(crate::diagnostics::handlers::update_diagnostics_config),
        )
        .route(
            "/admin/audit-logs",
            get(crate::diagnostics::handlers::list_audit_logs),
        )
        .route(
            "/admin/audit-logs/stream",
            get(crate::diagnostics::handlers::stream_audit_logs),
        )
        // External diagnostics (HTTP Basic Auth)
        .route(
            "/external/diagnostics",
            get(crate::diagnostics::external::external_full),
        )
        .route(
            "/external/diagnostics/health",
            get(crate::diagnostics::external::external_health),
        )
        .route(
            "/external/diagnostics/storage",
            get(crate::diagnostics::external::external_storage),
        )
        .route(
            "/external/diagnostics/audit",
            get(crate::diagnostics::external::external_audit),
        )
}

// ── Library export ───────────────────────────────────────────────────

fn export_routes() -> Router<AppState> {
    Router::new()
        .route("/export", post(crate::export::handlers::start_export))
        .route(
            "/export/status",
            get(crate::export::handlers::export_status),
        )
        .route(
            "/export/files",
            get(crate::export::handlers::list_export_files),
        )
        .route(
            "/export/files/{id}/download",
            get(crate::export::handlers::download_export_file),
        )
        .route(
            "/export/{job_id}",
            delete(crate::export::handlers::delete_export),
        )
}

// ── AI recognition ───────────────────────────────────────────────────

fn ai_routes() -> Router<AppState> {
    Router::new()
        // Status & control
        .route("/ai/status", get(crate::ai::handlers::ai_status))
        .route("/ai/toggle", post(crate::ai::handlers::ai_toggle))
        .route("/ai/reprocess", post(crate::ai::handlers::ai_reprocess))
        // Face clusters
        .route("/ai/faces", get(crate::ai::handlers::list_face_clusters))
        .route(
            "/ai/faces/merge",
            post(crate::ai::handlers::merge_face_clusters),
        )
        .route(
            "/ai/faces/merge/undo",
            post(crate::ai::handlers::undo_face_merge),
        )
        // "Same person?" suggestions (O2).
        .route(
            "/ai/faces/suggestions",
            get(crate::ai::handlers::face_merge_suggestions),
        )
        .route(
            "/ai/faces/suggestions/dismiss",
            post(crate::ai::handlers::dismiss_face_suggestion),
        )
        .route(
            "/ai/pets/suggestions",
            get(crate::ai::handlers::pet_merge_suggestions),
        )
        .route(
            "/ai/pets/suggestions/dismiss",
            post(crate::ai::handlers::dismiss_pet_suggestion),
        )
        .route(
            "/ai/faces/split",
            post(crate::ai::handlers::split_face_cluster),
        )
        // Manual per-photo face correction: list a photo's faces and reassign
        // one to a chosen person.
        .route(
            "/ai/photos/{photo_id}/faces",
            get(crate::ai::handlers::list_photo_faces),
        )
        .route("/ai/faces/assign", post(crate::ai::handlers::assign_face))
        // People repair (N8c): admin, dry run by default, undoable.
        .route("/ai/faces/recluster", post(crate::ai::recluster::recluster))
        .route(
            "/ai/faces/recluster/undo",
            post(crate::ai::recluster::recluster_undo),
        )
        .route("/ai/pets/rebuild", post(crate::ai::pets_rebuild::rebuild))
        .route(
            "/ai/pets/rebuild/undo",
            post(crate::ai::pets_rebuild::rebuild_undo),
        )
        .route(
            "/ai/faces/{cluster_id}/photos",
            get(crate::ai::handlers::list_cluster_photos),
        )
        .route(
            "/ai/faces/{cluster_id}/name",
            put(crate::ai::handlers::rename_face_cluster),
        )
        // Object detections
        .route("/ai/objects", get(crate::ai::handlers::list_object_classes))
        .route(
            "/ai/objects/{class_name}/photos",
            get(crate::ai::handlers::list_object_photos),
        )
        // Pet clusters
        .route("/ai/pets", get(crate::ai::handlers::list_pet_clusters))
        .route(
            "/ai/pets/merge",
            post(crate::ai::handlers::merge_pet_clusters),
        )
        .route(
            "/ai/pets/merge/undo",
            post(crate::ai::handlers::undo_pet_merge),
        )
        .route(
            "/ai/pets/{cluster_id}/photos",
            get(crate::ai::handlers::list_pet_cluster_photos),
        )
        .route(
            "/ai/pets/{cluster_id}/name",
            put(crate::ai::handlers::rename_pet_cluster),
        )
}

// ── Geolocation & timeline ──────────────────────────────────────────

fn geo_routes() -> Router<AppState> {
    Router::new()
        // Settings
        .route("/settings/geo", get(crate::geo::handlers::get_geo_settings))
        .route(
            "/settings/geo",
            post(crate::geo::handlers::update_geo_settings),
        )
        // Locations
        .route("/geo/locations", get(crate::geo::handlers::list_locations))
        .route(
            "/geo/locations/{country}/{city}",
            get(crate::geo::handlers::list_location_photos),
        )
        .route("/geo/countries", get(crate::geo::handlers::list_countries))
        .route("/geo/map", get(crate::geo::handlers::list_map_photos))
        // Timeline
        .route("/geo/timeline", get(crate::geo::handlers::list_timeline))
        .route(
            "/geo/timeline/{year}",
            get(crate::geo::handlers::list_timeline_year),
        )
        .route(
            "/geo/timeline/{year}/{month}",
            get(crate::geo::handlers::list_timeline_month_photos),
        )
        // Memories (auto-generated smart albums)
        .route("/geo/memories", get(crate::geo::handlers::list_memories))
        .route(
            "/geo/memories/{memory_id}/photos",
            get(crate::geo::handlers::list_memory_photos),
        )
        .route("/geo/trips", get(crate::geo::handlers::list_trips))
        .route(
            "/geo/trips/{trip_id}/photos",
            get(crate::geo::handlers::list_trip_photos),
        )
        // Home location (manual override + inferred); excluded from trips
        .route(
            "/geo/home",
            get(crate::geo::handlers::get_home)
                .put(crate::geo::handlers::set_home)
                .delete(crate::geo::handlers::clear_home),
        )
        // Scrub
        .route("/geo/scrub", post(crate::geo::handlers::scrub_geo_data))
}

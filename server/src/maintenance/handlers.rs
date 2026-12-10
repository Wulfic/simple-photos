//! Admin endpoints for [`super::orphan_thumbs`]. Every call is a dry run unless
//! the body says `"apply": true`; each applied call is audited.

use axum::extract::State;
use axum::http::HeaderMap;
use axum::Json;
use serde::Deserialize;

use super::orphan_thumbs::{self, PurgeReport, RestoreReport, SweepOptions, SweepReport};
use super::{animated_retag, gif_thumbs, secure_reclaim};
use crate::audit::{self, AuditEvent};
use crate::auth::middleware::AuthUser;
use crate::error::AppError;
use crate::setup::admin::require_admin;
use crate::state::AppState;

#[derive(Debug, Default, Deserialize)]
pub struct SweepRequest {
    #[serde(default)]
    pub apply: bool,
    pub confirm_count: Option<u64>,
    pub limit: Option<u32>,
}

#[derive(Debug, Deserialize)]
pub struct RunRequest {
    pub run_id: String,
    #[serde(default)]
    pub apply: bool,
    pub confirm_count: Option<u64>,
}

/// `POST /api/admin/maintenance/orphan-thumbnails`
pub async fn sweep_orphan_thumbnails(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<SweepRequest>,
) -> Result<Json<SweepReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    let report = orphan_thumbs::sweep(
        &state.pool,
        &root,
        SweepOptions {
            apply: req.apply,
            confirm_count: req.confirm_count,
            limit: req.limit,
        },
    )
    .await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "orphan_thumbnails_quarantine",
                "run_id": report.run_id,
                "quarantined": report.quarantined,
                "quarantined_bytes": report.quarantined_bytes,
                "failed": report.failed,
                "remaining": report.remaining,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

/// `POST /api/admin/maintenance/orphan-thumbnails/restore`
pub async fn restore_orphan_thumbnails(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<RunRequest>,
) -> Result<Json<RestoreReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    let report = orphan_thumbs::restore(&state.pool, &root, &req.run_id, req.apply).await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "orphan_thumbnails_restore",
                "run_id": report.run_id,
                "restored": report.restored,
                "conflicts": report.conflicts,
                "failed": report.failed,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

/// `POST /api/admin/maintenance/orphan-thumbnails/purge`
pub async fn purge_orphan_thumbnails(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<RunRequest>,
) -> Result<Json<PurgeReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    let report = orphan_thumbs::purge(
        &state.pool,
        &root,
        &req.run_id,
        req.apply,
        req.confirm_count,
    )
    .await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "orphan_thumbnails_purge",
                "run_id": report.run_id,
                "purged": report.purged,
                "bytes": report.bytes,
                "skipped_live": report.skipped_live,
                "failed": report.failed,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

/// `POST /api/admin/maintenance/secure-clones` — reclaim legacy secure clones
/// (TODO.md §4d S5). Dry run unless `apply` + matching `confirm_count`.
pub async fn reclaim_secure_clones(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<SweepRequest>,
) -> Result<Json<secure_reclaim::ReclaimReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    let report = secure_reclaim::reclaim(
        &state.pool,
        &root,
        secure_reclaim::ReclaimOptions {
            apply: req.apply,
            confirm_count: req.confirm_count,
            limit: req.limit,
        },
    )
    .await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "secure_clones_reclaim",
                "run_id": report.run_id,
                "reclaimed": report.reclaimed,
                "reclaimed_memberships": report.reclaimed_memberships,
                "reclaimed_bytes": report.reclaimed_bytes,
                "failed": report.failed,
                "remaining": report.remaining,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

/// `POST /api/admin/maintenance/secure-clones/undo`
pub async fn undo_secure_clones(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<RunRequest>,
) -> Result<Json<secure_reclaim::UndoReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    let report = secure_reclaim::undo(&state.pool, &root, &req.run_id, req.apply).await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "secure_clones_undo",
                "run_id": report.run_id,
                "restored_clones": report.restored_clones,
                "reverted_memberships": report.reverted_memberships,
                "conflicts": report.conflicts,
                "failed": report.failed,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

/// `POST /api/admin/maintenance/secure-clones/purge` — the only unlink.
pub async fn purge_secure_clones(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<RunRequest>,
) -> Result<Json<PurgeReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    let report = secure_reclaim::purge(
        &state.pool,
        &root,
        &req.run_id,
        req.apply,
        req.confirm_count,
    )
    .await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "secure_clones_purge",
                "run_id": report.run_id,
                "purged": report.purged,
                "bytes": report.bytes,
                "failed": report.failed,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

#[derive(Debug, Default, Deserialize)]
pub struct GifThumbRequest {
    #[serde(default)]
    pub apply: bool,
    pub confirm_count: Option<u64>,
    pub limit: Option<u32>,
    /// Only thumbnails larger than this many bytes (default 256 KiB).
    pub min_bytes: Option<i64>,
}

/// `POST /api/admin/maintenance/gif-thumbnails` — regenerate oversized
/// server-made GIF thumbnails (TODO.md §4e N3f). Dry run unless `apply` +
/// matching `confirm_count`.
pub async fn regenerate_gif_thumbnails(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<GifThumbRequest>,
) -> Result<Json<gif_thumbs::RegenReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    let key = if req.apply {
        crate::crypto::load_wrapped_key(&state.pool, &state.config.auth.jwt_secret)
            .await
            .map_err(|e| AppError::Internal(format!("loading the server encryption key: {e}")))?
    } else {
        None
    };
    let report = gif_thumbs::regenerate(
        &state.pool,
        &root,
        key,
        gif_thumbs::RegenOptions {
            apply: req.apply,
            confirm_count: req.confirm_count,
            limit: req.limit,
            min_bytes: req.min_bytes,
        },
    )
    .await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "gif_thumbnails_regenerate",
                "run_id": report.run_id,
                "regenerated": report.regenerated,
                "old_bytes": report.old_bytes,
                "new_bytes": report.new_bytes,
                "failed": report.failed,
                "remaining": report.remaining,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

/// `POST /api/admin/maintenance/gif-thumbnails/undo`
pub async fn undo_gif_thumbnails(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<RunRequest>,
) -> Result<Json<gif_thumbs::UndoReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    let report = gif_thumbs::undo(&state.pool, &root, &req.run_id, req.apply).await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "gif_thumbnails_undo",
                "run_id": report.run_id,
                "restored": report.restored,
                "photo_changed": report.photo_changed,
                "conflicts": report.conflicts,
                "failed": report.failed,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

/// `POST /api/admin/maintenance/gif-thumbnails/purge` — the only unlink.
pub async fn purge_gif_thumbnails(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<RunRequest>,
) -> Result<Json<PurgeReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    let report = gif_thumbs::purge(
        &state.pool,
        &root,
        &req.run_id,
        req.apply,
        req.confirm_count,
    )
    .await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "gif_thumbnails_purge",
                "run_id": report.run_id,
                "purged": report.purged,
                "bytes": report.bytes,
                "failed": report.failed,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

#[derive(Debug, Default, Deserialize)]
pub struct AnimatedRetagRequest {
    #[serde(default)]
    pub apply: bool,
    pub confirm_count: Option<u64>,
}

/// `POST /api/admin/maintenance/animated-retag` — re-tag animated images
/// (animated WebP, GIFs under another name) stored as `photo` (TODO.md §1 O1).
/// Dry run unless `apply` + matching `confirm_count`.
pub async fn retag_animated(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<AnimatedRetagRequest>,
) -> Result<Json<animated_retag::RetagReport>, AppError> {
    require_admin(&state, &auth).await?;
    let root = (**state.storage_root.load()).clone();
    // Phone uploads exist only as encrypted blobs: the key is needed to read
    // them even in a dry run, or the count would miss them.
    let key = crate::crypto::load_wrapped_key(&state.pool, &state.config.auth.jwt_secret)
        .await
        .map_err(|e| AppError::Internal(format!("loading the server encryption key: {e}")))?;
    let report = animated_retag::retag(
        &state.pool,
        &root,
        key,
        animated_retag::RetagOptions {
            apply: req.apply,
            confirm_count: req.confirm_count,
        },
    )
    .await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "animated_retag",
                "run_id": report.run_id,
                "retagged": report.retagged,
                "skipped_changed": report.skipped_changed,
                "unreadable": report.unreadable,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

/// `POST /api/admin/maintenance/animated-retag/undo`
pub async fn undo_animated_retag(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<RunRequest>,
) -> Result<Json<animated_retag::UndoReport>, AppError> {
    require_admin(&state, &auth).await?;
    let report = animated_retag::undo(&state.pool, &req.run_id, req.apply).await?;
    if req.apply {
        audit::log(
            &state,
            AuditEvent::AdminAction,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "action": "animated_retag_undo",
                "run_id": report.run_id,
                "restored": report.restored,
                "photo_changed": report.photo_changed,
            })),
        )
        .await;
    }
    Ok(Json(report))
}

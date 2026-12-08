//! HTTP handlers for AI recognition endpoints.
//!
//! Provides routes for:
//! - AI status and configuration
//! - Face cluster management (list, rename, merge, split)
//! - Object detection results
//! - AI processing control (enable/disable, reprocess)

use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::Json;

use crate::auth::middleware::AuthUser;
use crate::error::AppError;
use crate::gallery::eligibility::ELIGIBLE_PREDICATE;
use crate::state::AppState;

use super::merge;
use super::models::*;
use super::tagging;

// ── Status & config ──────────────────────────────────────────────────

/// GET /api/ai/status — current AI processing status and capabilities.
pub async fn ai_status(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<AiStatusResponse>, AppError> {
    let config = &state.config.ai;

    // Check user-level toggle
    let user_enabled: Option<(String,)> =
        sqlx::query_as("SELECT value FROM user_settings WHERE user_id = ?1 AND key = 'ai_enabled'")
            .bind(&auth.user_id)
            .fetch_optional(&state.pool)
            .await?;

    let enabled = match user_enabled {
        Some((val,)) => val != "false",
        None => config.enabled,
    };

    // Count processed and pending photos
    let processed: (i64,) =
        sqlx::query_as("SELECT COUNT(*) FROM ai_processed_photos WHERE user_id = ?1")
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;

    let total: (i64,) =
        sqlx::query_as("SELECT COUNT(*) FROM photos WHERE user_id = ?1 AND file_path IS NOT NULL")
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;

    let face_count: (i64,) =
        sqlx::query_as("SELECT COUNT(*) FROM face_detections WHERE user_id = ?1")
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;

    let cluster_count: (i64,) = sqlx::query_as(
        "SELECT COUNT(DISTINCT cluster_id) FROM face_detections WHERE user_id = ?1 AND cluster_id IS NOT NULL"
    )
    .bind(&auth.user_id)
    .fetch_one(&state.pool)
    .await?;

    let object_count: (i64,) =
        sqlx::query_as("SELECT COUNT(*) FROM object_detections WHERE user_id = ?1")
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;

    let pet_det_count: (i64,) =
        sqlx::query_as("SELECT COUNT(*) FROM pet_detections WHERE user_id = ?1")
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;

    let pet_cluster_count: (i64,) =
        sqlx::query_as("SELECT COUNT(*) FROM pet_clusters WHERE user_id = ?1")
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;

    // Re-derive model availability the same way AiEngine does so the
    // status report is honest about whether real ONNX models are loaded.
    let model_dir = std::path::PathBuf::from(&config.model_dir);
    let face_model_loaded = model_dir.join("det_10g.onnx").exists()
        || model_dir.join("ultraface-RFB-320.onnx").exists()
        || model_dir.join("face_detection.onnx").exists();
    let object_model_loaded = model_dir.join("mobilenetv2-12.onnx").exists()
        || model_dir.join("object_detection.onnx").exists();
    let degraded_mode =
        !face_model_loaded && !object_model_loaded && !config.allow_heuristic_fallback;

    Ok(Json(AiStatusResponse {
        enabled,
        // Reflect the actual execution provider negotiated by AiEngine at
        // startup (honours `ai.gpu_preferred`, runtime CUDA availability,
        // AND the compile-time `cuda` cargo feature so we don't lie when
        // the binary lacks the EP). See `crate::ai::engine::AiEngine::new`.
        gpu_available: matches!(
            crate::ai::session::current().provider,
            crate::ai::engine::ExecutionProvider::Cuda
        ),
        photos_processed: processed.0,
        photos_pending: total.0 - processed.0,
        face_detections: face_count.0,
        face_clusters: cluster_count.0,
        object_detections: object_count.0,
        pet_detections: pet_det_count.0,
        pet_clusters: pet_cluster_count.0,
        face_model_loaded,
        object_model_loaded,
        degraded_mode,
        allow_heuristic_fallback: config.allow_heuristic_fallback,
    }))
}

// ── Enable / disable ─────────────────────────────────────────────────

/// POST /api/ai/toggle — enable or disable AI processing for this user.
pub async fn ai_toggle(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<AiToggleRequest>,
) -> Result<StatusCode, AppError> {
    let value = if body.enabled { "true" } else { "false" };

    sqlx::query(
        "INSERT INTO user_settings (user_id, key, value, updated_at) \
         VALUES (?1, 'ai_enabled', ?2, datetime('now')) \
         ON CONFLICT(user_id, key) DO UPDATE SET value = ?2, updated_at = datetime('now')",
    )
    .bind(&auth.user_id)
    .bind(value)
    .execute(&state.pool)
    .await?;

    Ok(StatusCode::NO_CONTENT)
}

// ── Reprocess ────────────────────────────────────────────────────────

/// POST /api/ai/reprocess — clear and reprocess all (or specific) photos.
pub async fn ai_reprocess(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<AiReprocessRequest>,
) -> Result<Json<serde_json::Value>, AppError> {
    let cleared = match &body.photo_ids {
        Some(ids) if !ids.is_empty() => {
            let mut count = 0i64;
            for id in ids {
                // Delete existing detections
                sqlx::query("DELETE FROM face_detections WHERE photo_id = ?1 AND user_id = ?2")
                    .bind(id)
                    .bind(&auth.user_id)
                    .execute(&state.pool)
                    .await?;

                sqlx::query("DELETE FROM object_detections WHERE photo_id = ?1 AND user_id = ?2")
                    .bind(id)
                    .bind(&auth.user_id)
                    .execute(&state.pool)
                    .await?;

                sqlx::query("DELETE FROM pet_detections WHERE photo_id = ?1 AND user_id = ?2")
                    .bind(id)
                    .bind(&auth.user_id)
                    .execute(&state.pool)
                    .await?;
                sqlx::query("DELETE FROM pet_scans WHERE photo_id = ?1 AND user_id = ?2")
                    .bind(id)
                    .bind(&auth.user_id)
                    .execute(&state.pool)
                    .await?;

                // Remove from processed list so the background processor picks it up
                let result = sqlx::query(
                    "DELETE FROM ai_processed_photos WHERE photo_id = ?1 AND user_id = ?2",
                )
                .bind(id)
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?;

                count += result.rows_affected() as i64;

                // Clear AI tags
                tagging::clear_ai_tags(&state.pool, &auth.user_id, id).await?;
            }
            // Clean up orphaned face clusters (clusters with no remaining detections)
            sqlx::query(
                "DELETE FROM face_clusters WHERE user_id = ?1 AND id NOT IN \
                 (SELECT DISTINCT cluster_id FROM face_detections WHERE user_id = ?1 AND cluster_id IS NOT NULL)"
            )
            .bind(&auth.user_id)
            .execute(&state.pool)
            .await?;

            // Clean up orphaned pet clusters
            sqlx::query(
                "DELETE FROM pet_clusters WHERE user_id = ?1 AND id NOT IN \
                 (SELECT DISTINCT cluster_id FROM pet_detections WHERE user_id = ?1 AND cluster_id IS NOT NULL)"
            )
            .bind(&auth.user_id)
            .execute(&state.pool)
            .await?;
            count
        }
        _ => {
            // Reprocess ALL photos
            sqlx::query("DELETE FROM face_detections WHERE user_id = ?1")
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?;

            sqlx::query("DELETE FROM object_detections WHERE user_id = ?1")
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?;

            // Clear pet detections and clusters
            sqlx::query("DELETE FROM pet_detections WHERE user_id = ?1")
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?;
            sqlx::query("DELETE FROM pet_scans WHERE user_id = ?1")
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?;

            sqlx::query("DELETE FROM pet_clusters WHERE user_id = ?1")
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?;

            // Clear face clusters to prevent orphaned cluster data
            sqlx::query("DELETE FROM face_clusters WHERE user_id = ?1")
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?;

            let result = sqlx::query("DELETE FROM ai_processed_photos WHERE user_id = ?1")
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?;

            // Clear all AI tags for this user
            sqlx::query(
                "DELETE FROM photo_tags WHERE user_id = ?1 AND (tag LIKE 'person:%' OR tag LIKE 'object:%' OR tag LIKE 'pet:%')"
            )
            .bind(&auth.user_id)
            .execute(&state.pool)
            .await?;

            result.rows_affected() as i64
        }
    };

    Ok(Json(serde_json::json!({
        "cleared": cleared,
        "message": "Photos queued for reprocessing"
    })))
}

// ── Face clusters ────────────────────────────────────────────────────

/// GET /api/ai/faces — list all face clusters for the current user.
pub async fn list_face_clusters(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<FaceClusterSummary>>, AppError> {
    // `representative` is not yet populated by the processor; fall back to
    // the highest-confidence face detection's photo so the People grid in
    // the UI shows a real thumbnail instead of a generic placeholder.
    // Smart-album rule: require at least 2 distinct photos before surfacing a
    // person card. This prevents random faces in group photos / crowds from
    // creating noisy single-photo "People" entries.
    // Read pool: a discover list must not queue behind writers (N7).
    // A cluster with no eligible representative is not listed at all (§4i d4,
    // see `representatives_cte`), so no tile can placeholder for that reason —
    // the #48(b) per-cluster WARN that used to explain one is gone with it.
    Ok(Json(
        fetch_face_clusters(&state.read_pool, &auth.user_id).await?,
    ))
}

/// Query the face-cluster summaries for a user, including the representative
/// face's bbox so clients can crop the People tile to the face.
///
/// The representative is the highest-confidence detection whose photo is
/// **eligible** — i.e. one the client can actually render. #48(b): the old
/// query took the highest-confidence detection unconditionally, so a cluster
/// whose best face happened to sit on a secure-hidden photo resolved to a
/// photo id the gallery mirror does not contain, and the tile fell back to a
/// placeholder (and, worse, would have cropped to a *secured* face had the
/// client held it). Now a stored `fc.representative` is used only if it is
/// itself eligible, else selection falls through remaining detections by
/// confidence to the first eligible one. `representative` (and the bbox) come
/// back NULL only when the whole cluster is ineligible, which the caller logs.
///
/// Extracted from the handler so it can be unit-tested against an in-memory DB.
pub(crate) async fn fetch_face_clusters(
    pool: &sqlx::SqlitePool,
    user_id: &str,
) -> Result<Vec<FaceClusterSummary>, sqlx::Error> {
    sqlx::query_as(&face_clusters_sql())
        .bind(user_id)
        .fetch_all(pool)
        .await
}

/// The People list query. See [`representatives_cte`] for why the
/// representative is resolved in a CTE rather than inline.
fn face_clusters_sql() -> String {
    face_cluster_summaries_sql(LISTED_FILTER_FC)
}

/// Which clusters the People/Pets lists show: ≥ 2 photos (plus, via the join,
/// an eligible representative).
const LISTED_FILTER_FC: &str = "fc.photo_count >= 2";

/// Face-cluster summaries for the clusters `filter` selects (a condition on
/// `fc`; `?1` is the user id), each with its eligible representative + bbox.
/// Clusters without an eligible photo never come back.
///
/// O2: the People list and the "Same person?" suggestions (which also show
/// one-photo people, by id) must describe a person identically — one query.
pub(crate) fn face_cluster_summaries_sql(filter: &str) -> String {
    let reps = representatives_cte("fc", "face_clusters", "face_detections", filter);
    let bbox_join = representative_bbox_join("fc", "face_detections");
    format!(
        "{reps} \
         SELECT fc.id, fc.label, fc.photo_count, \
                r.rep_photo AS representative, \
                rep.bbox_x AS rep_bbox_x, rep.bbox_y AS rep_bbox_y, \
                rep.bbox_w AS rep_bbox_w, rep.bbox_h AS rep_bbox_h, \
                fc.created_at, fc.updated_at \
         FROM face_clusters fc \
         JOIN reps r ON r.cluster_id = fc.id AND r.rep_photo IS NOT NULL \
         {bbox_join} \
         ORDER BY fc.photo_count DESC"
    )
}

/// `WITH reps AS MATERIALIZED (...)`: one row per cluster of the user's that
/// `filter` selects (the lists: `photo_count >= 2`) with its eligible
/// representative photo as `rep_photo`.
///
/// §4i d4: both list queries join it with `r.rep_photo IS NOT NULL`. A NULL
/// representative means the cluster has no eligible photo at all — every
/// detection is in the Secure Gallery — so its drill-down is empty (d2) and its
/// card was a blank tile announcing that a secured person exists. Listing it
/// also logged one WARN per such cluster per request: 8,480 an hour live.
///
/// D1 (TODO §4f): the representative used to be inlined twice — once in the
/// SELECT list and once inside the bbox join's correlated subquery, where
/// SQLite re-evaluated it for EVERY detection row of the cluster. Measured on
/// the live box (5,185 face clusters, the largest 1,140 photos): 52.6 s on a
/// snapshot, 10.3 s live, vs 0.39 s with the representative resolved once here,
/// identical results for all 1,046 listed clusters. `MATERIALIZED` stops the
/// planner from flattening the CTE back into the inline form.
fn representatives_cte(
    cluster_alias: &str,
    clusters: &str,
    detections: &str,
    filter: &str,
) -> String {
    let rep_photo = eligible_representative_sql(cluster_alias, detections);
    format!(
        "WITH reps AS MATERIALIZED ( \
            SELECT {cluster_alias}.id AS cluster_id, {rep_photo} AS rep_photo \
            FROM {clusters} {cluster_alias} \
            WHERE {cluster_alias}.user_id = ?1 AND ({filter}))"
    )
}

/// SQL selecting a cluster's representative photo id, resolved to one the client
/// can actually render: the stored `representative` if it is still eligible,
/// else the highest-confidence eligible detection on a **still photo**, else
/// the highest-confidence eligible detection of any kind.
///
/// O4: still photos rank first because the bbox describes ONE frame (a GIF's
/// first frame, a video's chosen face frame) while the tile shows an animated
/// GIF or a different poster frame — so a GIF/video cover crops off the face.
/// Live 12-03: 19 of the 119 listed People covers were videos (2 after this).
///
/// `?1` is the user id — bound once and reused by every occurrence, per SQLite
/// numbered-parameter semantics. `cluster_alias` is the clusters table's alias in
/// the caller's `FROM`; `detections` is the per-photo detection table.
///
/// **One derivation, two callers, deliberately.** This started as face-only, and
/// when the pet path needed the same thing the obvious move was to write a second
/// copy — which is the exact failure mode recorded five times over in `todo.md`
/// (#42 counts, #48a crop formula, #51 blob URLs, #52/E3 album lists). The pet
/// path had in fact already drifted: it resolved its representative with no
/// eligibility filter at all, so a pet cluster whose best detection sat on a
/// secure-album photo pointed the tile at a photo the client must not render —
/// the #48(b) defect the face path had fixed in `9046915`. Adding a bbox on top
/// of that would have made it worse, not better: an unrenderable id merely
/// placeholders, but a bbox tells the tile to crop *into* a secured photo.
fn eligible_representative_sql(cluster_alias: &str, detections: &str) -> String {
    format!(
        "COALESCE(\
            (SELECT p.id FROM photos p \
             WHERE p.id = {cluster_alias}.representative AND p.user_id = ?1 AND {ELIGIBLE_PREDICATE}), \
            (SELECT d.photo_id FROM {detections} d \
             JOIN photos p ON p.id = d.photo_id \
             WHERE d.cluster_id = {cluster_alias}.id AND p.user_id = ?1 AND {ELIGIBLE_PREDICATE} \
             ORDER BY (p.media_type = 'photo') DESC, d.confidence DESC LIMIT 1))"
    )
}

/// `LEFT JOIN` exposing the representative detection's bbox as `rep.bbox_*`.
///
/// Joins the highest-confidence detection *on the representative photo* rather
/// than the cluster's best overall, so the box always belongs to the photo the
/// tile is actually showing. It is a LEFT join because both inputs legitimately
/// fail to resolve — a fully-secured cluster has no eligible representative, and
/// a pet row processed before migration 039 has no stored box — and in both cases
/// the client must get NULLs and fall back to a plain crop, not lose the row.
///
/// Reads the representative from `r.rep_photo` (the [`representatives_cte`]
/// row joined as `r`) and never re-derives it; see that function for the cost.
fn representative_bbox_join(cluster_alias: &str, detections: &str) -> String {
    format!(
        "LEFT JOIN {detections} rep ON rep.id = (\
             SELECT d2.id FROM {detections} d2 \
             WHERE d2.cluster_id = {cluster_alias}.id \
               AND d2.photo_id = r.rep_photo \
             ORDER BY d2.confidence DESC LIMIT 1)"
    )
}

/// GET /api/ai/faces/:cluster_id/photos — list photos in a face cluster.
pub async fn list_cluster_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(cluster_id): Path<i64>,
) -> Result<Json<Vec<FaceDetectionRecord>>, AppError> {
    // Verify cluster belongs to user
    let _cluster: (i64,) =
        sqlx::query_as("SELECT id FROM face_clusters WHERE id = ?1 AND user_id = ?2")
            .bind(cluster_id)
            .bind(&auth.user_id)
            .fetch_optional(&state.read_pool)
            .await?
            .ok_or(AppError::NotFound)?;

    Ok(Json(
        fetch_cluster_photos(&state.read_pool, &auth.user_id, cluster_id).await?,
    ))
}

/// One face cluster's detections, restricted to photos the gallery feed shows.
///
/// §4i d2: these drill-downs had no [`ELIGIBLE_PREDICATE`], so a face on a
/// photo in the Secure Gallery was listed here. No pixels leaked
/// (`serve_thumbnail` 404s without the gallery token), but the client drew a
/// blank tile and the list itself revealed that a secured photo exists. The
/// cluster *representative* already applied the predicate; the drill-down
/// under the same card did not. Still one row per DETECTION (each carries its
/// own bbox) — clients de-duplicate photo ids (Android `gridPhotoIds`, web
/// `PeopleView`).
pub(crate) async fn fetch_cluster_photos(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    cluster_id: i64,
) -> Result<Vec<FaceDetectionRecord>, sqlx::Error> {
    sqlx::query_as(&format!(
        "SELECT fd.id, fd.photo_id, fd.cluster_id, fd.bbox_x, fd.bbox_y, fd.bbox_w, fd.bbox_h, \
                fd.confidence, fd.created_at \
         FROM face_detections fd \
         JOIN photos p ON p.id = fd.photo_id \
         WHERE fd.cluster_id = ?2 AND fd.user_id = ?1 AND p.user_id = ?1 AND {ELIGIBLE_PREDICATE} \
         ORDER BY fd.confidence DESC"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .fetch_all(pool)
    .await
}

/// PUT /api/ai/faces/:cluster_id/name — rename a face cluster.
pub async fn rename_face_cluster(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(cluster_id): Path<i64>,
    Json(body): Json<RenameFaceRequest>,
) -> Result<StatusCode, AppError> {
    let name = body.name.trim();
    if name.is_empty() {
        return Err(AppError::BadRequest("Name cannot be empty".into()));
    }
    if name.len() > 100 {
        return Err(AppError::BadRequest("Name too long (max 100 chars)".into()));
    }

    // Label + tags in ONE write transaction (R1): a failure leaves neither
    // changed, and the rename takes the write lock once instead of per photo.
    let mut tx = crate::db::begin_write(&state.pool).await?;
    // Verify cluster belongs to user
    let result = sqlx::query(
        "UPDATE face_clusters SET label = ?1, updated_at = datetime('now') \
         WHERE id = ?2 AND user_id = ?3",
    )
    .bind(name)
    .bind(cluster_id)
    .bind(&auth.user_id)
    .execute(&mut *tx)
    .await?;

    if result.rows_affected() == 0 {
        return Err(AppError::NotFound);
    }

    let photos = tagging::rename_cluster_tags(&mut tx, &auth.user_id, cluster_id, name).await?;
    tx.commit().await?;
    tracing::info!(cluster_id, photos, "Renamed face cluster");

    Ok(StatusCode::NO_CONTENT)
}

/// POST /api/ai/faces/merge — merge people into `cluster_ids[0]` (O2: one
/// logged, undoable transaction; see `ai::merge`).
pub async fn merge_face_clusters(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<MergeFacesRequest>,
) -> Result<Json<merge::MergeOutcome>, AppError> {
    let out = merge::merge(
        &state.pool,
        &auth.user_id,
        merge::Kind::Face,
        &body.cluster_ids,
        body.label.as_deref(),
    )
    .await
    .inspect_err(
        |e| tracing::warn!(ids = ?body.cluster_ids, error = %e, "Face merge refused/failed"),
    )?;
    Ok(Json(out))
}

/// POST /api/ai/faces/merge/undo — undo one face merge.
pub async fn undo_face_merge(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<MergeUndoRequest>,
) -> Result<Json<merge::UndoOutcome>, AppError> {
    let out = merge::undo(
        &state.pool,
        &auth.user_id,
        merge::Kind::Face,
        &body.merge_id,
    )
    .await
    .inspect_err(
        |e| tracing::warn!(merge_id = %body.merge_id, error = %e, "Face merge undo refused/failed"),
    )?;
    Ok(Json(out))
}

/// GET /api/ai/faces/suggestions — "Same person?" pairs, best first (O2).
pub async fn face_merge_suggestions(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<super::suggestions::MergeSuggestion<FaceClusterSummary>>>, AppError> {
    let out = super::suggestions::face_suggestions(&state.read_pool, &auth.user_id)
        .await
        .inspect_err(|e| tracing::warn!(error = %e, "People merge suggestions failed"))?;
    Ok(Json(out))
}

/// POST /api/ai/faces/suggestions/dismiss — "Not the same" for a pair.
pub async fn dismiss_face_suggestion(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<DismissPairRequest>,
) -> Result<StatusCode, AppError> {
    super::suggestions::dismiss_face_pair(&state.pool, &auth.user_id, body.a, body.b)
        .await
        .inspect_err(|e| tracing::warn!(a = body.a, b = body.b, error = %e, "People suggestion dismiss failed"))?;
    Ok(StatusCode::NO_CONTENT)
}

/// GET /api/ai/pets/suggestions — the "Same pet?" queue (O3).
pub async fn pet_merge_suggestions(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<super::suggestions::MergeSuggestion<PetClusterSummary>>>, AppError> {
    let out = super::suggestions::pet_suggestions(&state.read_pool, &auth.user_id)
        .await
        .inspect_err(|e| tracing::warn!(error = %e, "Pet merge suggestions failed"))?;
    Ok(Json(out))
}

/// POST /api/ai/pets/suggestions/dismiss — "Not the same" for a pair of pets.
pub async fn dismiss_pet_suggestion(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<DismissPairRequest>,
) -> Result<StatusCode, AppError> {
    super::suggestions::dismiss_pair(
        &state.pool,
        &auth.user_id,
        super::suggestions::Kind::Pet,
        body.a,
        body.b,
    )
    .await
    .inspect_err(
        |e| tracing::warn!(a = body.a, b = body.b, error = %e, "Pet suggestion dismiss failed"),
    )?;
    Ok(StatusCode::NO_CONTENT)
}

/// POST /api/ai/faces/split — move specific face detections to a new cluster.
pub async fn split_face_cluster(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<SplitFacesRequest>,
) -> Result<Json<serde_json::Value>, AppError> {
    if body.detection_ids.is_empty() {
        return Err(AppError::BadRequest("No detection IDs provided".into()));
    }

    // Verify all detections belong to user
    for did in &body.detection_ids {
        let exists: Option<(i64,)> =
            sqlx::query_as("SELECT id FROM face_detections WHERE id = ?1 AND user_id = ?2")
                .bind(did)
                .bind(&auth.user_id)
                .fetch_optional(&state.pool)
                .await?;

        if exists.is_none() {
            return Err(AppError::BadRequest(format!("Detection {did} not found")));
        }
    }

    // Create a new cluster
    let result = sqlx::query(
        "INSERT INTO face_clusters (user_id, photo_count, created_at, updated_at) \
         VALUES (?1, ?2, datetime('now'), datetime('now'))",
    )
    .bind(&auth.user_id)
    .bind(body.detection_ids.len() as i64)
    .execute(&state.pool)
    .await?;

    let new_cluster_id = result.last_insert_rowid();

    // Move detections to the new cluster
    // Track the old cluster IDs so we can update their counts
    let mut old_cluster_ids = std::collections::HashSet::new();
    for did in &body.detection_ids {
        let old: Option<(Option<i64>,)> =
            sqlx::query_as("SELECT cluster_id FROM face_detections WHERE id = ?1")
                .bind(did)
                .fetch_optional(&state.pool)
                .await?;

        if let Some((Some(old_cid),)) = old {
            old_cluster_ids.insert(old_cid);
        }

        sqlx::query("UPDATE face_detections SET cluster_id = ?1 WHERE id = ?2 AND user_id = ?3")
            .bind(new_cluster_id)
            .bind(did)
            .bind(&auth.user_id)
            .execute(&state.pool)
            .await?;
    }

    // Update photo counts on old clusters
    for old_cid in &old_cluster_ids {
        let count: (i64,) = sqlx::query_as(
            "SELECT COUNT(DISTINCT photo_id) FROM face_detections WHERE cluster_id = ?1 AND user_id = ?2"
        )
        .bind(old_cid)
        .bind(&auth.user_id)
        .fetch_one(&state.pool)
        .await?;

        if count.0 == 0 {
            // Delete empty clusters
            sqlx::query("DELETE FROM face_clusters WHERE id = ?1 AND user_id = ?2")
                .bind(old_cid)
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?;
        } else {
            sqlx::query(
                "UPDATE face_clusters SET photo_count = ?1, updated_at = datetime('now') WHERE id = ?2"
            )
            .bind(count.0)
            .bind(old_cid)
            .execute(&state.pool)
            .await?;
        }
    }

    Ok(Json(serde_json::json!({
        "new_cluster_id": new_cluster_id,
        "detection_count": body.detection_ids.len()
    })))
}

/// GET /api/ai/photos/:photo_id/faces — list the faces detected in one photo,
/// each joined to its current person (cluster) label. Powers the manual
/// "fix the person" UI in the photo info panel.
pub async fn list_photo_faces(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(photo_id): Path<String>,
) -> Result<Json<Vec<PhotoFaceRecord>>, AppError> {
    let faces: Vec<PhotoFaceRecord> = sqlx::query_as(
        "SELECT fd.id, fd.cluster_id, fc.label AS cluster_label, \
                fd.bbox_x, fd.bbox_y, fd.bbox_w, fd.bbox_h, fd.confidence \
         FROM face_detections fd \
         LEFT JOIN face_clusters fc ON fc.id = fd.cluster_id AND fc.user_id = fd.user_id \
         WHERE fd.user_id = ?1 AND fd.photo_id = ?2 \
         ORDER BY fd.confidence DESC",
    )
    .bind(&auth.user_id)
    .bind(&photo_id)
    .fetch_all(&state.pool)
    .await?;

    Ok(Json(faces))
}

/// Recompute and persist `photo_count` for a face cluster. When `prune_empty`
/// is set and the cluster no longer has any detections it is deleted (used for
/// the *source* cluster of a move so orphans don't linger in the People grid).
async fn refresh_face_cluster_count(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    cluster_id: i64,
    prune_empty: bool,
) -> Result<(), AppError> {
    let count: (i64,) = sqlx::query_as(
        "SELECT COUNT(DISTINCT photo_id) FROM face_detections WHERE cluster_id = ?1 AND user_id = ?2",
    )
    .bind(cluster_id)
    .bind(user_id)
    .fetch_one(pool)
    .await?;

    if prune_empty && count.0 == 0 {
        sqlx::query("DELETE FROM face_clusters WHERE id = ?1 AND user_id = ?2")
            .bind(cluster_id)
            .bind(user_id)
            .execute(pool)
            .await?;
    } else {
        sqlx::query(
            "UPDATE face_clusters SET photo_count = ?1, updated_at = datetime('now') \
             WHERE id = ?2 AND user_id = ?3",
        )
        .bind(count.0)
        .bind(cluster_id)
        .bind(user_id)
        .execute(pool)
        .await?;
    }
    Ok(())
}

/// POST /api/ai/faces/assign — manually move one face detection into a chosen
/// person (cluster). This is the correction path when the AI grouped a face
/// under the wrong person. Keeps cluster photo-counts and the photo's
/// `person:*` tags consistent, and prunes the source cluster if it empties out.
pub async fn assign_face(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<AssignFaceRequest>,
) -> Result<Json<serde_json::Value>, AppError> {
    // Look up the detection (must belong to this user) and remember where it was.
    let detection: Option<(Option<i64>, String)> = sqlx::query_as(
        "SELECT cluster_id, photo_id FROM face_detections WHERE id = ?1 AND user_id = ?2",
    )
    .bind(body.detection_id)
    .bind(&auth.user_id)
    .fetch_optional(&state.pool)
    .await?;
    let (old_cluster_id, photo_id) = detection.ok_or(AppError::NotFound)?;

    // The target person must exist and belong to this user.
    let target: Option<(Option<String>,)> =
        sqlx::query_as("SELECT label FROM face_clusters WHERE id = ?1 AND user_id = ?2")
            .bind(body.cluster_id)
            .bind(&auth.user_id)
            .fetch_optional(&state.pool)
            .await?;
    if target.is_none() {
        return Err(AppError::BadRequest("Target person not found".into()));
    }

    // No-op if it's already assigned to the requested person.
    if old_cluster_id == Some(body.cluster_id) {
        return Ok(Json(serde_json::json!({
            "detection_id": body.detection_id,
            "cluster_id": body.cluster_id,
            "photo_id": photo_id,
            "unchanged": true,
        })));
    }

    sqlx::query("UPDATE face_detections SET cluster_id = ?1 WHERE id = ?2 AND user_id = ?3")
        .bind(body.cluster_id)
        .bind(body.detection_id)
        .bind(&auth.user_id)
        .execute(&state.pool)
        .await?;

    // Keep counts honest: bump the target, and prune the source if now empty.
    refresh_face_cluster_count(&state.pool, &auth.user_id, body.cluster_id, false).await?;
    if let Some(old) = old_cluster_id {
        refresh_face_cluster_count(&state.pool, &auth.user_id, old, true).await?;
    }

    // Person tags on a photo are derived from every cluster present in it, so
    // rebuild them for this photo after the move.
    tagging::resync_photo_face_tags(&state.pool, &auth.user_id, &photo_id).await?;

    tracing::info!(
        user_id = %auth.user_id,
        detection_id = body.detection_id,
        photo_id = %photo_id,
        from_cluster = ?old_cluster_id,
        to_cluster = body.cluster_id,
        "Manual face reassignment"
    );

    Ok(Json(serde_json::json!({
        "detection_id": body.detection_id,
        "cluster_id": body.cluster_id,
        "photo_id": photo_id,
    })))
}

// ── Object detections ────────────────────────────────────────────────

/// GET /api/ai/objects — list unique object classes detected for this user.
pub async fn list_object_classes(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<ObjectClassSummary>>, AppError> {
    let classes: Vec<ObjectClassSummary> = sqlx::query_as(
        "SELECT class_name, COUNT(*) as photo_count, AVG(confidence) as avg_confidence \
         FROM object_detections \
         WHERE user_id = ?1 \
         GROUP BY class_name \
         ORDER BY photo_count DESC",
    )
    .bind(&auth.user_id)
    .fetch_all(&state.pool)
    .await?;

    Ok(Json(classes))
}

/// GET /api/ai/objects/:class_name/photos — list photos containing a specific object.
pub async fn list_object_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(class_name): Path<String>,
) -> Result<Json<Vec<ObjectDetectionRecord>>, AppError> {
    Ok(Json(
        fetch_object_photos(&state.read_pool, &auth.user_id, &class_name).await?,
    ))
}

/// One object class's detections on eligible photos only — see
/// [`fetch_cluster_photos`] for why (§4i d2).
pub(crate) async fn fetch_object_photos(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    class_name: &str,
) -> Result<Vec<ObjectDetectionRecord>, sqlx::Error> {
    sqlx::query_as(&format!(
        "SELECT od.id, od.photo_id, od.class_name, od.confidence, \
                od.bbox_x, od.bbox_y, od.bbox_w, od.bbox_h, od.created_at \
         FROM object_detections od \
         JOIN photos p ON p.id = od.photo_id \
         WHERE od.user_id = ?1 AND od.class_name = ?2 AND p.user_id = ?1 AND {ELIGIBLE_PREDICATE} \
         ORDER BY od.confidence DESC"
    ))
    .bind(user_id)
    .bind(class_name)
    .fetch_all(pool)
    .await
}

// ── Pet clusters ────────────────────────────────────────────────────

/// GET /api/ai/pets — list all pet clusters for the current user.
pub async fn list_pet_clusters(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<PetClusterSummary>>, AppError> {
    // Read pool: a discover list must not queue behind writers (N7).
    // Fully-secured clusters are dropped in SQL, as on the face path (§4i d4).
    Ok(Json(
        fetch_pet_clusters(&state.read_pool, &auth.user_id).await?,
    ))
}

/// Query the pet-cluster summaries for a user, including the representative
/// animal's bbox so clients can frame the Pets tile the way People tiles are
/// framed (#48(d)).
///
/// Shares [`eligible_representative_sql`] with [`fetch_face_clusters`], which is
/// what brings the eligibility guarantee of `9046915` to the pet path: this query
/// previously had no eligibility filter whatsoever, so a cluster whose
/// highest-confidence detection sat on a secure-album photo resolved the tile to
/// a photo id the gallery mirror does not contain.
///
/// Extracted from the handler so it can be unit-tested against an in-memory DB.
pub(crate) async fn fetch_pet_clusters(
    pool: &sqlx::SqlitePool,
    user_id: &str,
) -> Result<Vec<PetClusterSummary>, sqlx::Error> {
    sqlx::query_as(&pet_clusters_sql())
        .bind(user_id)
        .fetch_all(pool)
        .await
}

/// The Pets list query. Smart-album rule (in [`representatives_cte`]): at
/// least 2 distinct photos before surfacing a pet card — same rationale as
/// faces, a single lone detection is noise.
fn pet_clusters_sql() -> String {
    pet_cluster_summaries_sql("pc.photo_count >= 2")
}

/// Pet-cluster summaries for the clusters `filter` selects (a condition on
/// `pc`; `?1` is the user id) — the Pets list and the "Same pet?" suggestions
/// (O3) describe a pet with this one query, as on the face path.
pub(crate) fn pet_cluster_summaries_sql(filter: &str) -> String {
    let reps = representatives_cte("pc", "pet_clusters", "pet_detections", filter);
    let bbox_join = representative_bbox_join("pc", "pet_detections");
    format!(
        "{reps} \
         SELECT pc.id, pc.label, pc.species, pc.photo_count, \
                r.rep_photo AS representative, \
                rep.bbox_x AS rep_bbox_x, rep.bbox_y AS rep_bbox_y, \
                rep.bbox_w AS rep_bbox_w, rep.bbox_h AS rep_bbox_h, \
                pc.created_at, pc.updated_at \
         FROM pet_clusters pc \
         JOIN reps r ON r.cluster_id = pc.id AND r.rep_photo IS NOT NULL \
         {bbox_join} \
         ORDER BY pc.photo_count DESC, pc.species ASC"
    )
}

/// GET /api/ai/pets/:cluster_id/photos — list photos in a pet cluster.
pub async fn list_pet_cluster_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(cluster_id): Path<i64>,
) -> Result<Json<Vec<PetDetectionRecord>>, AppError> {
    // Verify cluster belongs to user
    let _cluster: (i64,) =
        sqlx::query_as("SELECT id FROM pet_clusters WHERE id = ?1 AND user_id = ?2")
            .bind(cluster_id)
            .bind(&auth.user_id)
            .fetch_optional(&state.read_pool)
            .await?
            .ok_or(AppError::NotFound)?;

    Ok(Json(
        fetch_pet_cluster_photos(&state.read_pool, &auth.user_id, cluster_id).await?,
    ))
}

/// One pet cluster's detections on eligible photos only — see
/// [`fetch_cluster_photos`] for why (§4i d2).
pub(crate) async fn fetch_pet_cluster_photos(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    cluster_id: i64,
) -> Result<Vec<PetDetectionRecord>, sqlx::Error> {
    sqlx::query_as(&format!(
        "SELECT pd.id, pd.photo_id, pd.cluster_id, pd.species, pd.confidence, pd.created_at \
         FROM pet_detections pd \
         JOIN photos p ON p.id = pd.photo_id \
         WHERE pd.cluster_id = ?2 AND pd.user_id = ?1 AND p.user_id = ?1 AND {ELIGIBLE_PREDICATE} \
         ORDER BY pd.confidence DESC"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .fetch_all(pool)
    .await
}

/// PUT /api/ai/pets/:cluster_id/name — rename a pet cluster.
pub async fn rename_pet_cluster(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(cluster_id): Path<i64>,
    Json(body): Json<RenameFaceRequest>,
) -> Result<StatusCode, AppError> {
    let name = body.name.trim();
    if name.is_empty() {
        return Err(AppError::BadRequest("Name cannot be empty".into()));
    }
    if name.len() > 100 {
        return Err(AppError::BadRequest("Name too long (max 100 chars)".into()));
    }

    // Label + tags in ONE write transaction (R1), as for faces.
    let mut tx = crate::db::begin_write(&state.pool).await?;
    let result = sqlx::query(
        "UPDATE pet_clusters SET label = ?1, updated_at = datetime('now') \
         WHERE id = ?2 AND user_id = ?3",
    )
    .bind(name)
    .bind(cluster_id)
    .bind(&auth.user_id)
    .execute(&mut *tx)
    .await?;

    if result.rows_affected() == 0 {
        return Err(AppError::NotFound);
    }

    let photos = tagging::rename_pet_cluster_tags(&mut tx, &auth.user_id, cluster_id, name).await?;
    tx.commit().await?;
    tracing::info!(cluster_id, photos, "Renamed pet cluster");

    Ok(StatusCode::NO_CONTENT)
}

/// POST /api/ai/pets/merge — merge pets into `cluster_ids[0]` (O2; same path
/// as people, see `ai::merge`).
pub async fn merge_pet_clusters(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<MergeFacesRequest>,
) -> Result<Json<merge::MergeOutcome>, AppError> {
    let out = merge::merge(
        &state.pool,
        &auth.user_id,
        merge::Kind::Pet,
        &body.cluster_ids,
        body.label.as_deref(),
    )
    .await
    .inspect_err(
        |e| tracing::warn!(ids = ?body.cluster_ids, error = %e, "Pet merge refused/failed"),
    )?;
    Ok(Json(out))
}

/// POST /api/ai/pets/merge/undo — undo one pet merge.
pub async fn undo_pet_merge(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<MergeUndoRequest>,
) -> Result<Json<merge::UndoOutcome>, AppError> {
    let out = merge::undo(&state.pool, &auth.user_id, merge::Kind::Pet, &body.merge_id)
        .await
        .inspect_err(|e| tracing::warn!(merge_id = %body.merge_id, error = %e, "Pet merge undo refused/failed"))?;
    Ok(Json(out))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::str::FromStr;

    async fn memory_pool() -> sqlx::SqlitePool {
        // See gallery::summary tests: single connection to a shared in-memory DB
        // and FKs off so we can insert bare face rows without the users/photos graph.
        let opts = sqlx::sqlite::SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();
        pool
    }

    async fn insert_cluster(pool: &sqlx::SqlitePool, id: i64, user: &str, photo_count: i64) {
        sqlx::query(
            "INSERT INTO face_clusters (id, user_id, label, representative, photo_count, created_at, updated_at) \
             VALUES (?, ?, NULL, NULL, ?, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')",
        )
        .bind(id)
        .bind(user)
        .bind(photo_count)
        .execute(pool)
        .await
        .unwrap();
    }

    async fn insert_detection(
        pool: &sqlx::SqlitePool,
        user: &str,
        photo: &str,
        cluster: i64,
        bbox: (f64, f64, f64, f64),
        confidence: f64,
    ) {
        sqlx::query(
            "INSERT INTO face_detections (photo_id, user_id, cluster_id, bbox_x, bbox_y, bbox_w, bbox_h, confidence, created_at) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, '2026-01-01T00:00:00Z')",
        )
        .bind(photo)
        .bind(user)
        .bind(cluster)
        .bind(bbox.0)
        .bind(bbox.1)
        .bind(bbox.2)
        .bind(bbox.3)
        .bind(confidence)
        .execute(pool)
        .await
        .unwrap();
    }

    /// A minimal, eligible photo row. The representative selection now joins to
    /// `photos`, so a detection with no backing photo resolves to nothing —
    /// which mirrors production, where `face_detections` cascades on photo delete.
    async fn insert_photo(pool: &sqlx::SqlitePool, id: &str, user: &str) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, mime_type, created_at) \
             VALUES (?, ?, ?, 'image/jpeg', '2026-01-01T00:00:00Z')",
        )
        .bind(id)
        .bind(user)
        .bind(format!("{id}.jpg"))
        .execute(pool)
        .await
        .unwrap();
    }

    /// Hide a photo inside a secure gallery, making it ineligible without
    /// touching its `photos` row — exactly how a client loses the ability to
    /// render it.
    async fn secure_photo(pool: &sqlx::SqlitePool, photo_id: &str) {
        sqlx::query(
            "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at) \
             VALUES (?, 'g1', ?, '2026-01-01T00:00:00Z')",
        )
        .bind(format!("egi-{photo_id}"))
        .bind(photo_id)
        .execute(pool)
        .await
        .unwrap();
    }

    #[tokio::test]
    async fn face_clusters_carry_representative_bbox() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_cluster(&pool, 1, u, 2).await;
        insert_photo(&pool, "p1", u).await;
        insert_photo(&pool, "p2", u).await;
        // Highest-confidence detection (0.9) on photo "p1" is the representative;
        // its bbox must be the one surfaced, not the lower-confidence one.
        insert_detection(&pool, u, "p1", 1, (0.1, 0.2, 0.3, 0.4), 0.9).await;
        insert_detection(&pool, u, "p2", 1, (0.5, 0.5, 0.1, 0.1), 0.5).await;

        let clusters = fetch_face_clusters(&pool, u).await.unwrap();
        assert_eq!(clusters.len(), 1);
        let c = &clusters[0];
        assert_eq!(c.representative.as_deref(), Some("p1"));
        assert_eq!(c.rep_bbox_x, Some(0.1));
        assert_eq!(c.rep_bbox_y, Some(0.2));
        assert_eq!(c.rep_bbox_w, Some(0.3));
        assert_eq!(c.rep_bbox_h, Some(0.4));
    }

    /// Set a photo's media type — the representative ranks still photos first.
    async fn set_media_type(pool: &sqlx::SqlitePool, id: &str, media_type: &str) {
        sqlx::query("UPDATE photos SET media_type = ? WHERE id = ?")
            .bind(media_type)
            .bind(id)
            .execute(pool)
            .await
            .unwrap();
    }

    /// O4: the box comes from ONE frame (a GIF's first frame, a video's chosen
    /// frame) but the tile shows an animated GIF or a different poster frame,
    /// so a GIF/video cover crops off the face. Live: 19 of 119 listed covers.
    /// A still photo must win over a higher-confidence GIF or video detection.
    #[tokio::test]
    async fn representative_prefers_a_still_photo_over_gif_and_video() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_cluster(&pool, 1, u, 3).await;
        insert_photo(&pool, "gif", u).await;
        insert_photo(&pool, "vid", u).await;
        insert_photo(&pool, "still", u).await;
        set_media_type(&pool, "gif", "gif").await;
        set_media_type(&pool, "vid", "video").await;
        set_media_type(&pool, "still", "photo").await;
        insert_detection(&pool, u, "gif", 1, (0.1, 0.1, 0.2, 0.2), 0.99).await;
        insert_detection(&pool, u, "vid", 1, (0.2, 0.2, 0.2, 0.2), 0.95).await;
        insert_detection(&pool, u, "still", 1, (0.5, 0.6, 0.1, 0.1), 0.6).await;

        let clusters = fetch_face_clusters(&pool, u).await.unwrap();
        assert_eq!(clusters.len(), 1);
        let c = &clusters[0];
        assert_eq!(c.representative.as_deref(), Some("still"));
        assert_eq!(
            c.rep_bbox_x,
            Some(0.5),
            "bbox must be the still photo's face"
        );
    }

    /// A cluster seen only in GIFs/videos still gets a cover — its best one.
    #[tokio::test]
    async fn gif_only_cluster_keeps_its_best_gif_cover() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_cluster(&pool, 1, u, 2).await;
        insert_photo(&pool, "g1", u).await;
        insert_photo(&pool, "g2", u).await;
        set_media_type(&pool, "g1", "gif").await;
        set_media_type(&pool, "g2", "gif").await;
        insert_detection(&pool, u, "g1", 1, (0.1, 0.1, 0.2, 0.2), 0.5).await;
        insert_detection(&pool, u, "g2", 1, (0.3, 0.3, 0.2, 0.2), 0.9).await;

        let clusters = fetch_face_clusters(&pool, u).await.unwrap();
        assert_eq!(clusters.len(), 1);
        assert_eq!(clusters[0].representative.as_deref(), Some("g2"));
    }

    #[tokio::test]
    async fn cluster_below_two_photos_and_detectionless_cluster_are_hidden() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_photo(&pool, "p1", u).await;
        insert_photo(&pool, "p2", u).await;
        // Single-photo cluster is filtered out (photo_count < 2).
        insert_cluster(&pool, 1, u, 1).await;
        insert_detection(&pool, u, "p1", 1, (0.1, 0.1, 0.2, 0.2), 0.8).await;
        // A stale photo_count with no linked detections: nothing to show, so —
        // since §4i d4 — not listed (it used to list with a NULL representative).
        insert_cluster(&pool, 2, u, 2).await;
        // The control that must surface.
        insert_cluster(&pool, 3, u, 2).await;
        insert_detection(&pool, u, "p1", 3, (0.1, 0.1, 0.2, 0.2), 0.8).await;
        insert_detection(&pool, u, "p2", 3, (0.3, 0.3, 0.2, 0.2), 0.7).await;

        let clusters = fetch_face_clusters(&pool, u).await.unwrap();
        assert_eq!(
            clusters.iter().map(|c| c.id).collect::<Vec<_>>(),
            vec![3],
            "only the >=2-photo cluster with an eligible photo surfaces"
        );
    }

    /// #48(b): the highest-confidence detection sits on a SECURED photo, so it
    /// cannot be the tile (the client cannot render it, and cropping to it would
    /// surface a hidden face). Selection must fall through to the next
    /// detection whose photo is eligible, and surface THAT face's bbox.
    ///
    /// Verified RED against the old unconditional highest-confidence query:
    /// representative came back as the secured "p1".
    #[tokio::test]
    async fn representative_falls_through_a_secured_photo_to_an_eligible_one() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_cluster(&pool, 1, u, 2).await;
        insert_photo(&pool, "p1", u).await;
        insert_photo(&pool, "p2", u).await;
        // Best face is on p1 — but p1 is secure-hidden.
        insert_detection(&pool, u, "p1", 1, (0.1, 0.2, 0.3, 0.4), 0.9).await;
        insert_detection(&pool, u, "p2", 1, (0.5, 0.6, 0.1, 0.1), 0.5).await;
        secure_photo(&pool, "p1").await;

        let clusters = fetch_face_clusters(&pool, u).await.unwrap();
        assert_eq!(clusters.len(), 1);
        let c = &clusters[0];
        assert_eq!(
            c.representative.as_deref(),
            Some("p2"),
            "must skip the secured photo"
        );
        assert_eq!(c.rep_bbox_x, Some(0.5), "bbox must be p2's face, not p1's");
        assert_eq!(c.rep_bbox_y, Some(0.6));
    }

    /// A stored `fc.representative` that is no longer eligible must not win over
    /// an eligible detection — the COALESCE first arm is guarded on eligibility.
    #[tokio::test]
    async fn stored_representative_is_ignored_when_secured() {
        let pool = memory_pool().await;
        let u = "user-1";
        // Cluster explicitly names p1 as representative, but p1 is secured.
        sqlx::query(
            "INSERT INTO face_clusters (id, user_id, label, representative, photo_count, created_at, updated_at) \
             VALUES (1, ?, NULL, 'p1', 2, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')",
        )
        .bind(u)
        .execute(&pool)
        .await
        .unwrap();
        insert_photo(&pool, "p1", u).await;
        insert_photo(&pool, "p2", u).await;
        insert_detection(&pool, u, "p1", 1, (0.1, 0.2, 0.3, 0.4), 0.9).await;
        insert_detection(&pool, u, "p2", 1, (0.5, 0.6, 0.1, 0.1), 0.5).await;
        secure_photo(&pool, "p1").await;

        let clusters = fetch_face_clusters(&pool, u).await.unwrap();
        assert_eq!(clusters[0].representative.as_deref(), Some("p2"));
    }

    // ── Pet clusters (#48d) ──────────────────────────────────────────────

    async fn insert_pet_cluster(
        pool: &sqlx::SqlitePool,
        id: i64,
        user: &str,
        species: &str,
        photo_count: i64,
    ) {
        sqlx::query(
            "INSERT INTO pet_clusters (id, user_id, label, species, representative, photo_count, created_at, updated_at) \
             VALUES (?, ?, NULL, ?, NULL, ?, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')",
        )
        .bind(id)
        .bind(user)
        .bind(species)
        .bind(photo_count)
        .execute(pool)
        .await
        .unwrap();
    }

    async fn insert_pet_detection(
        pool: &sqlx::SqlitePool,
        user: &str,
        photo: &str,
        cluster: i64,
        species: &str,
        bbox: Option<(f64, f64, f64, f64)>,
        confidence: f64,
    ) {
        sqlx::query(
            "INSERT INTO pet_detections (photo_id, user_id, cluster_id, species, confidence, bbox_x, bbox_y, bbox_w, bbox_h, created_at) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, '2026-01-01T00:00:00Z')",
        )
        .bind(photo)
        .bind(user)
        .bind(cluster)
        .bind(species)
        .bind(confidence)
        .bind(bbox.map(|b| b.0))
        .bind(bbox.map(|b| b.1))
        .bind(bbox.map(|b| b.2))
        .bind(bbox.map(|b| b.3))
        .execute(pool)
        .await
        .unwrap();
    }

    async fn insert_object_detection(
        pool: &sqlx::SqlitePool,
        user: &str,
        photo: &str,
        class_name: &str,
        bbox: (f64, f64, f64, f64),
        confidence: f64,
    ) {
        sqlx::query(
            "INSERT INTO object_detections (photo_id, user_id, class_name, confidence, bbox_x, bbox_y, bbox_w, bbox_h) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(photo)
        .bind(user)
        .bind(class_name)
        .bind(confidence)
        .bind(bbox.0)
        .bind(bbox.1)
        .bind(bbox.2)
        .bind(bbox.3)
        .execute(pool)
        .await
        .unwrap();
    }

    /// The headline of #48(d): Pet tiles get a box to frame, exactly as People
    /// tiles do. RED before this change — `PetClusterSummary` had no
    /// `rep_bbox_*` and `pet_detections` had no columns to read them from.
    #[tokio::test]
    async fn pet_clusters_carry_representative_bbox() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_pet_cluster(&pool, 1, u, "dog", 2).await;
        insert_photo(&pool, "p1", u).await;
        insert_photo(&pool, "p2", u).await;
        insert_pet_detection(&pool, u, "p1", 1, "dog", Some((0.1, 0.2, 0.3, 0.4)), 0.9).await;
        insert_pet_detection(&pool, u, "p2", 1, "dog", Some((0.5, 0.5, 0.1, 0.1)), 0.5).await;

        let clusters = fetch_pet_clusters(&pool, u).await.unwrap();
        assert_eq!(clusters.len(), 1);
        let c = &clusters[0];
        assert_eq!(c.representative.as_deref(), Some("p1"));
        assert_eq!(c.rep_bbox_x, Some(0.1));
        assert_eq!(c.rep_bbox_y, Some(0.2));
        assert_eq!(c.rep_bbox_w, Some(0.3));
        assert_eq!(c.rep_bbox_h, Some(0.4));
    }

    /// The defect the todo only half-named. The pet query had **no eligibility
    /// filter at all**, so this returned the secured "p1" — the #48(b) bug the
    /// face path fixed in `9046915`, still live on the pet path. Verified RED
    /// against the old query.
    ///
    /// Shipping the bbox without this would have made it worse rather than
    /// better: an unrenderable id merely placeholders, but a bbox instructs the
    /// tile to crop *into* the secured photo.
    #[tokio::test]
    async fn pet_representative_falls_through_a_secured_photo() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_pet_cluster(&pool, 1, u, "cat", 2).await;
        insert_photo(&pool, "p1", u).await;
        insert_photo(&pool, "p2", u).await;
        insert_pet_detection(&pool, u, "p1", 1, "cat", Some((0.1, 0.2, 0.3, 0.4)), 0.9).await;
        insert_pet_detection(&pool, u, "p2", 1, "cat", Some((0.5, 0.6, 0.1, 0.1)), 0.5).await;
        secure_photo(&pool, "p1").await;

        let clusters = fetch_pet_clusters(&pool, u).await.unwrap();
        assert_eq!(clusters.len(), 1);
        let c = &clusters[0];
        assert_eq!(
            c.representative.as_deref(),
            Some("p2"),
            "must skip the secured photo"
        );
        assert_eq!(c.rep_bbox_x, Some(0.5), "bbox must be p2's pet, not p1's");
        assert_eq!(c.rep_bbox_y, Some(0.6));
    }

    /// A stored `pc.representative` that is no longer eligible must not win.
    /// The old query used a bare `COALESCE(pc.representative, …)`, so a pet
    /// later moved into a secure album stayed the tile forever.
    #[tokio::test]
    async fn pet_stored_representative_is_ignored_when_secured() {
        let pool = memory_pool().await;
        let u = "user-1";
        sqlx::query(
            "INSERT INTO pet_clusters (id, user_id, label, species, representative, photo_count, created_at, updated_at) \
             VALUES (1, ?, NULL, 'dog', 'p1', 2, '2026-01-01T00:00:00Z', '2026-01-01T00:00:00Z')",
        )
        .bind(u)
        .execute(&pool)
        .await
        .unwrap();
        insert_photo(&pool, "p1", u).await;
        insert_photo(&pool, "p2", u).await;
        insert_pet_detection(&pool, u, "p1", 1, "dog", Some((0.1, 0.2, 0.3, 0.4)), 0.9).await;
        insert_pet_detection(&pool, u, "p2", 1, "dog", Some((0.5, 0.6, 0.1, 0.1)), 0.5).await;
        secure_photo(&pool, "p1").await;

        let clusters = fetch_pet_clusters(&pool, u).await.unwrap();
        assert_eq!(clusters[0].representative.as_deref(), Some("p2"));
    }

    /// A pet row processed before migration 039, whose bbox the backfill could
    /// not recover, must still list — with NULL boxes, so the client draws a
    /// plain crop. This is why the bbox join is a LEFT join; an inner join would
    /// drop every pre-039 cluster out of the Pets grid entirely.
    #[tokio::test]
    async fn pet_cluster_without_bbox_still_lists() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_pet_cluster(&pool, 1, u, "bird", 2).await;
        insert_photo(&pool, "p1", u).await;
        insert_pet_detection(&pool, u, "p1", 1, "bird", None, 0.9).await;

        let clusters = fetch_pet_clusters(&pool, u).await.unwrap();
        assert_eq!(clusters.len(), 1, "the cluster still lists");
        assert_eq!(clusters[0].representative.as_deref(), Some("p1"));
        assert_eq!(clusters[0].rep_bbox_x, None);
        assert_eq!(clusters[0].rep_bbox_w, None);
    }

    /// Migration 039's backfill, which is the only reason this feature works on
    /// a library that is already processed. The pet row is written the way the
    /// pre-039 processor wrote it (no bbox) and must come back carrying the box
    /// of the object detection it was derived from.
    ///
    /// Also pins the many-to-one arm of the species map: 'big cat' folds into
    /// species 'cat', so comparing `class_name` to `species` directly — the
    /// obvious shortcut — silently backfills nothing here.
    #[tokio::test]
    async fn migration_039_backfills_bbox_from_the_originating_object_detection() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_pet_cluster(&pool, 1, u, "cat", 2).await;
        insert_photo(&pool, "p1", u).await;
        insert_photo(&pool, "p2", u).await;

        // Two 'cat'-species detections on p1 with different boxes. The pet row
        // copied `confidence` from the 'big cat' one, so that is the box owed.
        insert_object_detection(&pool, u, "p1", "cat", (0.9, 0.9, 0.05, 0.05), 0.42).await;
        insert_object_detection(&pool, u, "p1", "big cat", (0.2, 0.3, 0.4, 0.5), 0.77).await;
        insert_object_detection(&pool, u, "p2", "cat", (0.6, 0.6, 0.2, 0.2), 0.60).await;
        // A non-pet class on the same photo must never be picked up.
        insert_object_detection(&pool, u, "p1", "landscape", (0.0, 0.0, 1.0, 1.0), 0.99).await;

        // Pet rows exactly as the pre-039 processor left them: bbox NULL.
        insert_pet_detection(&pool, u, "p1", 1, "cat", None, 0.77).await;
        insert_pet_detection(&pool, u, "p2", 1, "cat", None, 0.60).await;

        // Replay the migration's backfill over the rows just inserted; the
        // migration itself ran against an empty table when the pool was built.
        // Read from the file rather than restating the SQL here, so this test
        // fails if the shipped backfill regresses — a copy would only ever prove
        // the copy works. Both passes are replayed; running only the first would
        // pass whether or not pass 2 exists.
        let backfill = std::fs::read_to_string("migrations/039_pet_detection_bbox.sql").unwrap();
        // Strip `--` comments before splitting on `;`. SQLite's own parser knows
        // a semicolon inside a comment does not end a statement; a naive split
        // does not, and the prose in that file legitimately contains one.
        let sql: String = backfill
            .lines()
            .filter(|l| !l.trim_start().starts_with("--"))
            .collect::<Vec<_>>()
            .join("\n");
        let updates: Vec<&str> = sql
            .split(';')
            .map(str::trim)
            .filter(|s| s.starts_with("UPDATE pet_detections"))
            .collect();
        assert_eq!(updates.len(), 2, "expected both backfill passes");
        for stmt in updates {
            sqlx::query(stmt).execute(&pool).await.unwrap();
        }

        let clusters = fetch_pet_clusters(&pool, u).await.unwrap();
        let c = &clusters[0];
        assert_eq!(c.representative.as_deref(), Some("p1"));
        assert_eq!(
            c.rep_bbox_x,
            Some(0.2),
            "must take the 'big cat' box matched by confidence, not the 'cat' one"
        );
        assert_eq!(c.rep_bbox_y, Some(0.3));
        assert_eq!(c.rep_bbox_w, Some(0.4));
        assert_eq!(c.rep_bbox_h, Some(0.5));
    }

    /// §4i d4: a cluster whose every detection is secured has no eligible
    /// photo, so its card would be a blank tile over an empty drill-down (d2)
    /// that announces a secured person exists. It is not listed — on either
    /// path. Replaces `all_secured_yields_null_representative`, which asserted
    /// it still listed with a NULL representative (and the handler then logged
    /// a WARN per such cluster per request: 8,480/hour live).
    ///
    /// The partly-secured control must still list, through its eligible photo.
    #[tokio::test]
    async fn fully_secured_clusters_are_not_listed() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_photo(&pool, "s1", u).await;
        insert_photo(&pool, "s2", u).await;
        insert_photo(&pool, "open", u).await;
        secure_photo(&pool, "s1").await;
        secure_photo(&pool, "s2").await;

        insert_cluster(&pool, 1, u, 2).await; // fully secured
        insert_detection(&pool, u, "s1", 1, (0.1, 0.2, 0.3, 0.4), 0.9).await;
        insert_detection(&pool, u, "s2", 1, (0.5, 0.6, 0.1, 0.1), 0.5).await;
        insert_cluster(&pool, 2, u, 2).await; // partly secured
        insert_detection(&pool, u, "s1", 2, (0.1, 0.1, 0.1, 0.1), 0.9).await;
        insert_detection(&pool, u, "open", 2, (0.2, 0.2, 0.1, 0.1), 0.5).await;

        let faces = fetch_face_clusters(&pool, u).await.unwrap();
        assert_eq!(
            faces.iter().map(|c| c.id).collect::<Vec<_>>(),
            vec![2],
            "faces: the fully-secured cluster must not list; the partly-secured one must"
        );
        assert_eq!(faces[0].representative.as_deref(), Some("open"));

        insert_pet_cluster(&pool, 7, u, "dog", 2).await; // fully secured
        insert_pet_detection(&pool, u, "s1", 7, "dog", None, 0.9).await;
        insert_pet_detection(&pool, u, "s2", 7, "dog", None, 0.5).await;
        insert_pet_cluster(&pool, 8, u, "cat", 2).await; // partly secured
        insert_pet_detection(&pool, u, "s1", 8, "cat", None, 0.9).await;
        insert_pet_detection(&pool, u, "open", 8, "cat", None, 0.5).await;

        let pets = fetch_pet_clusters(&pool, u).await.unwrap();
        assert_eq!(
            pets.iter().map(|c| c.id).collect::<Vec<_>>(),
            vec![8],
            "pets: the fully-secured cluster must not list; the partly-secured one must"
        );
    }

    /// §4i d2: a detection on a Secure Gallery photo must not appear in the
    /// People / Pets / Things drill-downs. Live, both 12-02 crash ids were
    /// secured photos listed under a person; Android drew blank tiles for them.
    /// The eligible photo keeps BOTH its detections — the drill-down stays one
    /// row per detection; de-duplication is the client's job (d1).
    #[tokio::test]
    async fn drill_downs_hide_secured_photos() {
        let pool = memory_pool().await;
        let u = "user-1";
        insert_photo(&pool, "open", u).await;
        insert_photo(&pool, "hidden", u).await;
        secure_photo(&pool, "hidden").await;

        insert_cluster(&pool, 1, u, 2).await;
        insert_detection(&pool, u, "hidden", 1, (0.1, 0.1, 0.1, 0.1), 0.99).await;
        insert_detection(&pool, u, "open", 1, (0.2, 0.2, 0.1, 0.1), 0.9).await;
        insert_detection(&pool, u, "open", 1, (0.6, 0.6, 0.1, 0.1), 0.8).await;
        let faces = fetch_cluster_photos(&pool, u, 1).await.unwrap();
        assert_eq!(
            faces
                .iter()
                .map(|d| d.photo_id.as_str())
                .collect::<Vec<_>>(),
            vec!["open", "open"],
            "faces: secured photo listed, or an eligible detection dropped"
        );

        insert_pet_cluster(&pool, 7, u, "dog", 2).await;
        insert_pet_detection(&pool, u, "hidden", 7, "dog", None, 0.99).await;
        insert_pet_detection(&pool, u, "open", 7, "dog", None, 0.9).await;
        let pets = fetch_pet_cluster_photos(&pool, u, 7).await.unwrap();
        assert_eq!(
            pets.iter().map(|d| d.photo_id.as_str()).collect::<Vec<_>>(),
            vec!["open"],
            "pets: secured photo listed"
        );

        insert_object_detection(&pool, u, "hidden", "bicycle", (0.0, 0.0, 0.5, 0.5), 0.99).await;
        insert_object_detection(&pool, u, "open", "bicycle", (0.0, 0.0, 0.5, 0.5), 0.9).await;
        let things = fetch_object_photos(&pool, u, "bicycle").await.unwrap();
        assert_eq!(
            things
                .iter()
                .map(|d| d.photo_id.as_str())
                .collect::<Vec<_>>(),
            vec!["open"],
            "objects: secured photo listed"
        );
    }

    /// The body of `fn <name>` in `src`, brace-matched from its first `{`.
    fn fn_body<'a>(src: &'a str, name: &str) -> &'a str {
        let sig = format!("fn {name}(");
        let start = src
            .find(&sig)
            .unwrap_or_else(|| panic!("`{sig}` not found — the guard would pass vacuously"));
        let open = start + src[start..].find('{').expect("fn has a body");
        let mut depth = 0usize;
        for (i, c) in src[open..].char_indices() {
            match c {
                '{' => depth += 1,
                '}' => {
                    depth -= 1;
                    if depth == 0 {
                        return &src[open..=open + i];
                    }
                }
                _ => {}
            }
        }
        panic!("unbalanced braces in `fn {name}`");
    }

    /// N7: the People / Pets / Memories / Trips sections vanished on both
    /// clients while the server was processing. These lists are pure reads, but
    /// they went through the WRITE pool, whose connections `begin_write` callers
    /// hold while queued on SQLite's write lock (up to `busy_timeout`) — so during
    /// a busy pass they waited out the 15 s acquire timeout and 500'd, while the
    /// gallery (already on `read_pool`, `721dc8c`) kept working. Reads that a
    /// client shows as a whole section must never queue behind writers.
    #[test]
    fn discover_lists_read_through_the_read_pool() {
        let ai = include_str!("handlers.rs");
        let geo = include_str!("../geo/handlers.rs");
        for (src, name) in [
            (ai, "list_face_clusters"),
            (ai, "list_pet_clusters"),
            // §4i d2: the drill-downs under those cards are whole pages too.
            (ai, "list_cluster_photos"),
            (ai, "list_pet_cluster_photos"),
            (ai, "list_object_photos"),
            (geo, "list_memories"),
            (geo, "list_trips"),
        ] {
            let body = fn_body(src, name);
            assert!(
                body.contains("state.read_pool"),
                "{name} must read through state.read_pool"
            );
            assert!(
                !body.contains("state.pool"),
                "{name} reads through the write pool (state.pool) — it starves during processing (N7)"
            );
        }
    }

    /// D1 guard: the eligible-representative derivation (three secure-gallery
    /// arms per branch, two branches) must appear exactly ONCE per list query.
    /// Inlining it a second time inside the bbox join is what made `/ai/faces`
    /// take 10 s live — it is evaluated per detection row there.
    #[test]
    fn cluster_list_queries_resolve_the_representative_once() {
        for (name, sql) in [("faces", face_clusters_sql()), ("pets", pet_clusters_sql())] {
            assert_eq!(
                sql.matches("encrypted_gallery_items").count(),
                6,
                "{name}: representative derivation must appear exactly once (3 arms x 2 branches)"
            );
            assert!(
                sql.contains("AS MATERIALIZED"),
                "{name}: CTE must stay materialized"
            );
            assert!(
                sql.contains("d2.photo_id = r.rep_photo"),
                "{name}: bbox join must read the CTE"
            );
        }
    }
}

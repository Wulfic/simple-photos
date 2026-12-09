//! Shared album handlers — create, manage members, add/remove photos.
//!
//! Shared albums allow users to collaborate on photo collections:
//! - Owner creates an album and adds members (other registered users).
//! - Members can view and download every photo in the album (media access
//!   is decided by [`crate::sharing::access`]).
//! - Owner and members can add photos they own (never Secure Gallery items).
//! - Only the album owner or whoever added a photo can remove it.
//! - Only the owner can delete the album or manage membership.
//!
//! Authorization is enforced per-endpoint: viewers cannot modify,
//! non-members cannot access, and the owner role is checked for
//! destructive operations.

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::Json;
use chrono::Utc;
use uuid::Uuid;

use crate::audit::{self, AuditEvent};
use crate::auth::middleware::AuthUser;
use crate::error::AppError;
use crate::sanitize;
use crate::state::AppState;

use crate::sharing::models::*;

// ── Helpers ────────────────────────────────────────────────────────────────

/// Grid order of a shared album (owner, session 39: date taken, newest first).
/// The album list's cover is the first photo in this order, so both use it.
/// Aliases `photos p`, `shared_album_photos sap`; `sap.id` makes ties stable.
const SHARED_PHOTO_ORDER: &str =
    "COALESCE(p.taken_at, p.created_at) DESC, sap.added_at DESC, sap.id";

/// Whether a caller may put a photo into a shared album.
#[derive(Debug, PartialEq, Eq)]
enum Shareable {
    Yes,
    /// Missing OR someone else's — one answer, so adding is not an existence
    /// oracle for other users' photo ids.
    NotOwned,
    /// In a Secure Gallery: it must never leave it. (Read access re-checks
    /// eligibility on every request, so a photo secured AFTER sharing is
    /// withdrawn too.)
    Secure,
}

/// The single add-time rule for both `add_photo` and `add_photos_batch`:
/// the caller owns the photo AND it is in the gallery feed. Without the owner
/// check any member could inject arbitrary photo ids into the album.
async fn shareable(
    pool: &sqlx::SqlitePool,
    photo_ref: &str,
    user_id: &str,
) -> Result<Shareable, AppError> {
    let (owns_ref, eligible): (bool, bool) = sqlx::query_as(&format!(
        "SELECT EXISTS(SELECT 1 FROM photos p WHERE p.id = ?1 AND p.user_id = ?2), \
                EXISTS(SELECT 1 FROM photos p WHERE p.id = ?1 AND p.user_id = ?2 AND {})",
        crate::gallery::eligibility::ELIGIBLE_PREDICATE
    ))
    .bind(photo_ref)
    .bind(user_id)
    .fetch_one(pool)
    .await?;
    Ok(match (owns_ref, eligible) {
        (false, _) => Shareable::NotOwned,
        (true, false) => Shareable::Secure,
        (true, true) => Shareable::Yes,
    })
}

/// Check whether the user is the owner or a member of the shared album.
async fn require_album_access(
    pool: &sqlx::SqlitePool,
    album_id: &str,
    user_id: &str,
) -> Result<bool, AppError> {
    // Check owner
    let owner: Option<String> =
        sqlx::query_scalar("SELECT owner_user_id FROM shared_albums WHERE id = ?")
            .bind(album_id)
            .fetch_optional(pool)
            .await?;

    let owner_id = owner.ok_or(AppError::NotFound)?;
    if owner_id == user_id {
        return Ok(true); // is_owner = true
    }

    // Check membership
    let is_member: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM shared_album_members WHERE album_id = ? AND user_id = ?)",
    )
    .bind(album_id)
    .bind(user_id)
    .fetch_one(pool)
    .await?;

    if !is_member {
        return Err(AppError::Forbidden(
            "You do not have access to this album".into(),
        ));
    }
    Ok(false) // is_owner = false
}

// ── List shared albums ─────────────────────────────────────────────────────

/// List all shared albums the user owns or is a member of.
///
/// GET /api/sharing/albums
pub async fn list_shared_albums(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<SharedAlbumInfo>>, AppError> {
    let rows = sqlx::query_as::<_, (String, String, String, String)>(
        r#"
        SELECT sa.id, sa.name, sa.owner_user_id, sa.created_at
        FROM shared_albums sa
        WHERE sa.owner_user_id = ?
        UNION
        SELECT sa.id, sa.name, sa.owner_user_id, sa.created_at
        FROM shared_albums sa
        JOIN shared_album_members sam ON sam.album_id = sa.id
        WHERE sam.user_id = ?
        ORDER BY sa.created_at DESC
        "#,
    )
    .bind(&auth.user_id)
    .bind(&auth.user_id)
    .fetch_all(&state.read_pool)
    .await?;

    let mut albums = Vec::with_capacity(rows.len());
    for (id, name, owner_user_id, created_at) in rows {
        let owner_username: String = sqlx::query_scalar("SELECT username FROM users WHERE id = ?")
            .bind(&owner_user_id)
            .fetch_optional(&state.read_pool)
            .await?
            .unwrap_or_else(|| "unknown".to_string());

        // Counts exactly what `list_shared_photos` lists.
        let photo_count: i64 = sqlx::query_scalar(&format!(
            "SELECT COUNT(*) FROM shared_album_photos sap \
             JOIN shared_albums sa ON sa.id = sap.album_id \
             JOIN photos p ON {} \
             WHERE sap.album_id = ?",
            crate::sharing::access::visible_in_album()
        ))
        .bind(&id)
        .fetch_one(&state.read_pool)
        .await?;

        // The first photo `list_shared_photos` would list (same predicate + order).
        let cover_photo_ref: Option<String> = sqlx::query_scalar(&format!(
            "SELECT sap.photo_ref FROM shared_album_photos sap \
             JOIN shared_albums sa ON sa.id = sap.album_id \
             JOIN photos p ON {} \
             WHERE sap.album_id = ? ORDER BY {} LIMIT 1",
            crate::sharing::access::visible_in_album(),
            SHARED_PHOTO_ORDER
        ))
        .bind(&id)
        .fetch_optional(&state.read_pool)
        .await?;

        let member_count: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM shared_album_members WHERE album_id = ?")
                .bind(&id)
                .fetch_one(&state.read_pool)
                .await?;

        albums.push(SharedAlbumInfo {
            id,
            name,
            owner_username,
            is_owner: owner_user_id == auth.user_id,
            photo_count,
            member_count,
            cover_photo_ref,
            created_at,
        });
    }

    Ok(Json(albums))
}

// ── Create shared album ────────────────────────────────────────────────────

/// Create a new shared album. The creator is the owner.
///
/// POST /api/sharing/albums
pub async fn create_shared_album(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<CreateSharedAlbumRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), AppError> {
    let name = sanitize::sanitize_display_name(&req.name, 200)
        .map_err(|reason| AppError::BadRequest(reason.into()))?;

    let album_id = Uuid::new_v4().to_string();
    let now = Utc::now().to_rfc3339();

    sqlx::query(
        "INSERT INTO shared_albums (id, owner_user_id, name, created_at) VALUES (?, ?, ?, ?)",
    )
    .bind(&album_id)
    .bind(&auth.user_id)
    .bind(&name)
    .bind(&now)
    .execute(&state.pool)
    .await?;

    audit::log(
        &state,
        AuditEvent::SharedAlbumCreate,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({
            "album_id": album_id,
            "name": name,
        })),
    )
    .await;

    Ok((
        StatusCode::CREATED,
        Json(serde_json::json!({
            "id": album_id,
            "name": name,
            "created_at": now,
        })),
    ))
}

// ── Delete shared album ────────────────────────────────────────────────────

/// Delete a shared album. Only the owner can delete it.
///
/// DELETE /api/sharing/albums/{id}
pub async fn delete_shared_album(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Path(album_id): Path<String>,
) -> Result<StatusCode, AppError> {
    let owner: Option<String> =
        sqlx::query_scalar("SELECT owner_user_id FROM shared_albums WHERE id = ?")
            .bind(&album_id)
            .fetch_optional(&state.read_pool)
            .await?;

    let owner_id = owner.ok_or(AppError::NotFound)?;
    if owner_id != auth.user_id {
        return Err(AppError::Forbidden(
            "Only the album owner can delete it".into(),
        ));
    }

    sqlx::query("DELETE FROM shared_albums WHERE id = ?")
        .bind(&album_id)
        .execute(&state.pool)
        .await?;

    audit::log(
        &state,
        AuditEvent::SharedAlbumDelete,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({
            "album_id": album_id,
        })),
    )
    .await;

    Ok(StatusCode::NO_CONTENT)
}

// ── List members ───────────────────────────────────────────────────────────

/// List members of a shared album.
///
/// GET /api/sharing/albums/{id}/members
pub async fn list_members(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(album_id): Path<String>,
) -> Result<Json<Vec<SharedAlbumMember>>, AppError> {
    require_album_access(&state.read_pool, &album_id, &auth.user_id).await?;

    let members = sqlx::query_as::<_, SharedAlbumMember>(
        r#"
        SELECT sam.id, sam.user_id, u.username, sam.added_at
        FROM shared_album_members sam
        JOIN users u ON u.id = sam.user_id
        WHERE sam.album_id = ?
        ORDER BY sam.added_at ASC
        "#,
    )
    .bind(&album_id)
    .fetch_all(&state.read_pool)
    .await?;

    Ok(Json(members))
}

// ── Add member ─────────────────────────────────────────────────────────────

/// Add a user to a shared album. Only the owner can add members.
///
/// POST /api/sharing/albums/{id}/members
pub async fn add_member(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Path(album_id): Path<String>,
    Json(req): Json<AddMemberRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), AppError> {
    // Only owner can add members
    let owner: Option<String> =
        sqlx::query_scalar("SELECT owner_user_id FROM shared_albums WHERE id = ?")
            .bind(&album_id)
            .fetch_optional(&state.read_pool)
            .await?;

    let owner_id = owner.ok_or(AppError::NotFound)?;
    if owner_id != auth.user_id {
        return Err(AppError::Forbidden(
            "Only the album owner can add members".into(),
        ));
    }

    // Can't add yourself
    if req.user_id == auth.user_id {
        return Err(AppError::BadRequest(
            "Cannot add yourself as a member".into(),
        ));
    }

    // Verify user exists
    let user_exists: bool = sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM users WHERE id = ?)")
        .bind(&req.user_id)
        .fetch_one(&state.read_pool)
        .await?;

    if !user_exists {
        return Err(AppError::NotFound);
    }

    let member_id = Uuid::new_v4().to_string();
    let now = Utc::now().to_rfc3339();

    sqlx::query(
        "INSERT OR IGNORE INTO shared_album_members (id, album_id, user_id, added_at) VALUES (?, ?, ?, ?)",
    )
    .bind(&member_id)
    .bind(&album_id)
    .bind(&req.user_id)
    .bind(&now)
    .execute(&state.pool)
    .await?;

    audit::log(
        &state,
        AuditEvent::SharedAlbumAddMember,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({
            "album_id": album_id,
            "added_user_id": req.user_id,
        })),
    )
    .await;

    Ok((
        StatusCode::CREATED,
        Json(serde_json::json!({
            "member_id": member_id,
            "user_id": req.user_id,
        })),
    ))
}

// ── Remove member ──────────────────────────────────────────────────────────

/// Remove a user from a shared album: the owner removes anyone, a member
/// removes only themself (Leave, Q12b). The owner can't leave their own album —
/// they delete it instead. Either way the departed user's contributions are
/// hidden, not deleted (`sharing::access` rule 3), and come back on re-adding.
///
/// DELETE /api/sharing/albums/{album_id}/members/{user_id}
pub async fn remove_member(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Path((album_id, user_id)): Path<(String, String)>,
) -> Result<StatusCode, AppError> {
    let is_owner = require_album_access(&state.read_pool, &album_id, &auth.user_id).await?;
    let leaving = user_id == auth.user_id;
    if is_owner && leaving {
        tracing::warn!(user_id = %auth.user_id, album_id = %album_id,
            "shared remove_member refused: the owner can't leave their own album");
        return Err(AppError::BadRequest(
            "You own this album — delete it instead of leaving".into(),
        ));
    }
    if !is_owner && !leaving {
        tracing::warn!(user_id = %auth.user_id, album_id = %album_id, target = %user_id,
            "shared remove_member refused: a member can only remove themself");
        return Err(AppError::Forbidden(
            "Only the owner can remove other members".into(),
        ));
    }

    let removed =
        sqlx::query("DELETE FROM shared_album_members WHERE album_id = ? AND user_id = ?")
            .bind(&album_id)
            .bind(&user_id)
            .execute(&state.pool)
            .await?
            .rows_affected();
    // Undo = re-add the member: their album rows were never touched.
    tracing::info!(user_id = %auth.user_id, album_id = %album_id, target = %user_id,
        left = leaving, removed, "shared album member removed");

    audit::log(
        &state,
        AuditEvent::SharedAlbumRemoveMember,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({
            "album_id": album_id,
            "removed_user_id": user_id,
            "left": leaving,
        })),
    )
    .await;

    Ok(StatusCode::NO_CONTENT)
}

// ── List photos in shared album ────────────────────────────────────────────

/// List photos in a shared album.
///
/// GET /api/sharing/albums/{id}/photos
pub async fn list_shared_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(album_id): Path<String>,
) -> Result<Json<Vec<SharedAlbumPhoto>>, AppError> {
    let is_owner = require_album_access(&state.read_pool, &album_id, &auth.user_id).await?;

    // Only photos a member can actually fetch: the same predicate the media
    // routes use, so the grid never shows a tile that would 404.
    let mut photos = sqlx::query_as::<_, SharedAlbumPhoto>(&format!(
        "SELECT sap.id, sap.photo_ref, sap.ref_type, sap.added_at, sap.added_by_user_id, \
                u.username AS added_by_username, p.user_id AS owner_user_id, \
                p.filename, p.mime_type, p.media_type, p.width, p.height, p.taken_at, \
                p.created_at, p.duration_secs, p.photo_subtype, p.crop_metadata \
         FROM shared_album_photos sap \
         JOIN shared_albums sa ON sa.id = sap.album_id \
         JOIN photos p ON {} \
         LEFT JOIN users u ON u.id = sap.added_by_user_id \
         WHERE sap.album_id = ? \
         ORDER BY {}",
        crate::sharing::access::visible_in_album(),
        SHARED_PHOTO_ORDER
    ))
    .bind(&album_id)
    .fetch_all(&state.read_pool)
    .await?;

    for photo in &mut photos {
        photo.can_remove =
            is_owner || photo.added_by_user_id.as_deref() == Some(auth.user_id.as_str());
    }

    Ok(Json(photos))
}

// ── Add photo to shared album ──────────────────────────────────────────────

/// Add a photo to a shared album. Any member (or owner) can add photos.
///
/// POST /api/sharing/albums/{id}/photos
pub async fn add_photo(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Path(album_id): Path<String>,
    Json(req): Json<AddPhotoRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), AppError> {
    require_album_access(&state.read_pool, &album_id, &auth.user_id).await?;

    // Only library photos: a member is served the owner's photo through the
    // server (instance key), but a raw `blob` is only readable with its
    // owner's own key — sharing one would list a tile nobody else can open.
    if req.ref_type != "photo" {
        tracing::warn!(user_id = %auth.user_id, album_id = %album_id, ref_type = %req.ref_type,
            "shared add_photo refused: only ref_type 'photo' can be shared");
        return Err(AppError::BadRequest(
            "Only library photos can be shared (ref_type must be 'photo')".into(),
        ));
    }

    match shareable(&state.read_pool, &req.photo_ref, &auth.user_id).await? {
        Shareable::Yes => {}
        Shareable::NotOwned => {
            tracing::warn!(user_id = %auth.user_id, album_id = %album_id, photo_ref = %req.photo_ref,
                "shared add_photo refused: caller does not own the photo");
            return Err(AppError::Forbidden(
                "You can only add photos you own to a shared album".into(),
            ));
        }
        Shareable::Secure => {
            tracing::warn!(user_id = %auth.user_id, album_id = %album_id, photo_ref = %req.photo_ref,
                "shared add_photo refused: photo is in a Secure Gallery");
            return Err(AppError::BadRequest(
                "Secure Gallery items can't be shared".into(),
            ));
        }
    }

    let photo_id = Uuid::new_v4().to_string();
    let now = Utc::now().to_rfc3339();

    sqlx::query(
        "INSERT OR IGNORE INTO shared_album_photos \
         (id, album_id, photo_ref, ref_type, added_at, added_by_user_id) VALUES (?, ?, ?, ?, ?, ?)",
    )
    .bind(&photo_id)
    .bind(&album_id)
    .bind(&req.photo_ref)
    .bind(&req.ref_type)
    .bind(&now)
    .bind(&auth.user_id)
    .execute(&state.pool)
    .await?;

    audit::log(
        &state,
        AuditEvent::SharedAlbumAddPhoto,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({
            "album_id": album_id,
            "photo_ref": req.photo_ref,
            "ref_type": req.ref_type,
        })),
    )
    .await;

    Ok((
        StatusCode::CREATED,
        Json(serde_json::json!({ "photo_id": photo_id })),
    ))
}

// ── Add many photos to a shared album ─────────────────────────────────────

/// Most refs one batch call takes; clients chunk above it.
pub const MAX_BATCH_REFS: usize = 500;

/// Add a selection of the caller's photos in one call (Q12b): the web picker
/// sends a whole selection, which was one request + audit row per photo.
/// Each ref passes the same [`shareable`] rule as `add_photo`; refused refs are
/// reported, not fatal; a ref already in the album counts as `already`, one
/// named twice in the request counts once. Only `photo` refs (no `ref_type`).
///
/// POST /api/sharing/albums/{id}/photos/batch
pub async fn add_photos_batch(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Path(album_id): Path<String>,
    Json(req): Json<AddPhotosBatchRequest>,
) -> Result<Json<AddPhotosBatchResponse>, AppError> {
    if req.photo_refs.is_empty() || req.photo_refs.len() > MAX_BATCH_REFS {
        tracing::warn!(user_id = %auth.user_id, album_id = %album_id, count = req.photo_refs.len(),
            "shared add_photos_batch refused: ref count out of range");
        return Err(AppError::BadRequest(format!(
            "photo_refs must hold 1 to {MAX_BATCH_REFS} ids"
        )));
    }
    require_album_access(&state.read_pool, &album_id, &auth.user_id).await?;

    let mut seen = std::collections::HashSet::new();
    let mut accepted = Vec::new();
    let mut refused = Vec::new();
    let mut already = 0usize;
    for photo_ref in &req.photo_refs {
        if !seen.insert(photo_ref.as_str()) {
            continue; // the request named it twice; counted once
        }
        match shareable(&state.read_pool, photo_ref, &auth.user_id).await? {
            Shareable::Yes => accepted.push(photo_ref.clone()),
            Shareable::NotOwned => refused.push(BatchRefusal {
                photo_ref: photo_ref.clone(),
                reason: "not_owned",
            }),
            Shareable::Secure => refused.push(BatchRefusal {
                photo_ref: photo_ref.clone(),
                reason: "secure",
            }),
        }
    }

    let now = Utc::now().to_rfc3339();
    let mut added_refs = Vec::new();
    if !accepted.is_empty() {
        let mut tx = crate::db::begin_write(&state.pool).await?;
        for photo_ref in &accepted {
            let inserted = sqlx::query(
                "INSERT OR IGNORE INTO shared_album_photos \
                 (id, album_id, photo_ref, ref_type, added_at, added_by_user_id) \
                 VALUES (?, ?, ?, 'photo', ?, ?)",
            )
            .bind(Uuid::new_v4().to_string())
            .bind(&album_id)
            .bind(photo_ref)
            .bind(&now)
            .bind(&auth.user_id)
            .execute(&mut *tx)
            .await?
            .rows_affected();
            if inserted == 1 {
                added_refs.push(photo_ref.as_str());
            } else {
                already += 1;
            }
        }
        tx.commit().await?;
    }

    if !refused.is_empty() {
        tracing::warn!(user_id = %auth.user_id, album_id = %album_id, refused = refused.len(),
            first = %refused[0].photo_ref, reason = refused[0].reason,
            "shared add_photos_batch: some refs refused");
    }
    tracing::info!(user_id = %auth.user_id, album_id = %album_id, requested = req.photo_refs.len(),
        added = added_refs.len(), already, refused = refused.len(), "shared add_photos_batch");

    if !added_refs.is_empty() {
        audit::log(
            &state,
            AuditEvent::SharedAlbumAddPhoto,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({
                "album_id": album_id,
                "photo_refs": added_refs,
                "ref_type": "photo",
                "batch": true,
            })),
        )
        .await;
    }

    Ok(Json(AddPhotosBatchResponse {
        added: added_refs.len(),
        already,
        refused,
    }))
}

// ── Remove photo from shared album ────────────────────────────────────────

/// Remove a photo from a shared album: the album owner can remove any photo,
/// a member only the photos they added (owner rule, Q12). The photo itself is
/// untouched — this only takes it out of the album.
///
/// DELETE /api/sharing/albums/{album_id}/photos/{photo_id}
pub async fn remove_photo(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Path((album_id, photo_id)): Path<(String, String)>,
) -> Result<StatusCode, AppError> {
    let is_owner = require_album_access(&state.read_pool, &album_id, &auth.user_id).await?;

    let added_by: Option<Option<String>> = sqlx::query_scalar(
        "SELECT added_by_user_id FROM shared_album_photos WHERE album_id = ? AND id = ?",
    )
    .bind(&album_id)
    .bind(&photo_id)
    .fetch_optional(&state.read_pool)
    .await?;
    let Some(added_by) = added_by else {
        tracing::warn!(user_id = %auth.user_id, album_id = %album_id, entry_id = %photo_id,
            "shared remove_photo: no such album entry");
        return Err(AppError::NotFound);
    };
    if !is_owner && added_by.as_deref() != Some(auth.user_id.as_str()) {
        tracing::warn!(user_id = %auth.user_id, album_id = %album_id, entry_id = %photo_id,
            added_by = ?added_by, "shared remove_photo refused: not the album owner or the adder");
        return Err(AppError::Forbidden(
            "Only the album owner or whoever added a photo can remove it".into(),
        ));
    }

    // Scoped to this one entry of this one album.
    let removed = sqlx::query("DELETE FROM shared_album_photos WHERE album_id = ? AND id = ?")
        .bind(&album_id)
        .bind(&photo_id)
        .execute(&state.pool)
        .await?
        .rows_affected();
    tracing::info!(user_id = %auth.user_id, album_id = %album_id, entry_id = %photo_id, removed,
        "shared remove_photo: album entry removed (photo untouched; re-add to undo)");

    audit::log(
        &state,
        AuditEvent::SharedAlbumRemovePhoto,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({
            "album_id": album_id,
            "photo_id": photo_id,
        })),
    )
    .await;

    Ok(StatusCode::NO_CONTENT)
}

// ── List all users (for sharing picker) ────────────────────────────────────

/// List all registered users (id + username) so the UI can show a picker.
/// Only authenticated users may call this.
///
/// GET /api/sharing/users
pub async fn list_users_for_sharing(
    State(state): State<AppState>,
    _auth: AuthUser,
) -> Result<Json<Vec<serde_json::Value>>, AppError> {
    let rows = sqlx::query_as::<_, (String, String)>(
        "SELECT id, username FROM users ORDER BY username ASC",
    )
    .fetch_all(&state.read_pool)
    .await?;

    let users: Vec<serde_json::Value> = rows
        .into_iter()
        .map(|(id, username)| serde_json::json!({ "id": id, "username": username }))
        .collect();

    Ok(Json(users))
}

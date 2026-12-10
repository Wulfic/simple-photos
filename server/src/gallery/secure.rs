//! Secure gallery management endpoints.
//!
//! Secure galleries use the user's account password for authentication,
//! not a separate gallery-specific password.

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::Json;
use chrono::Utc;
use serde::Deserialize;
use sqlx::FromRow;
use uuid::Uuid;

use crate::auth::middleware::AuthUser;
use crate::error::AppError;
use crate::gallery::secure_library::{
    drop_other_memberships, ensure_album_in_library, ensure_in_library, ensure_library,
    gallery_kind, KIND_LIBRARY,
};
use crate::sanitize;
use crate::state::AppState;

use crate::photos::models::*;

/// Correlates a membership row with the photo a caller is naming, in either of
/// the two id spaces a client may use: the canonical **photo id** (stored as
/// `original_blob_id`) or the **clone blob id** the secure album serves.
///
/// `?1` = the resolved canonical original id, `?2` = the id as the client sent
/// it. Both are needed: Android sends `serverBlobId` (a `blobs` row) while web
/// sends the photo id, and a second add must recognise the first one's row
/// whichever space it arrived in.
///
/// Shared verbatim by [`existing_memberships`] (which decides whether an add is
/// a duplicate, a new clone, or an adoption) and by the tests, rather than being
/// re-typed at each site. This repo has now recorded nine separate instances of
/// one list derived twice and drifting; the membership correlation is a tenth
/// candidate and is deliberately not written out by hand anywhere.
/// `gi.blob_id = ?1` is the **Z1f** arm and is not redundant with `= ?2`. It
/// exists because [`resolve_canonical_original_id`] has **two admissible
/// answers** for one input, and only one of them was previously correlated.
///
/// After a secured server-side photo's clone is encrypted, the encryption pass
/// dedups on plaintext content hash and hands the clone the *original's* blob
/// (`server_migrate_encrypt` names this case by name). So **two `photos` rows —
/// the original and the clone — carry the same `encrypted_blob_id`**, and the
/// resolver's `SELECT id FROM photos WHERE encrypted_blob_id = ?` has no
/// `ORDER BY` and no tie-break. It returns the original today, purely by
/// insertion order; a clone-id answer is equally admissible and is what an
/// index change, a re-created original or a trashed original would produce.
/// With only `gi.original_blob_id = ?1` the clone-id answer finds nothing —
/// minting a second full clone and skipping the same-album 409. Matching both
/// makes the outcome identical whichever row the planner picks, which is the
/// property worth having: correctness that does not depend on row order.
///
/// Safe because a clone id is a fresh v4 UUID: it cannot collide with an
/// unrelated photo id, and the lookup is owner-scoped on top.
pub const SECURE_MEMBERSHIP_MATCH: &str =
    "(gi.original_blob_id = ?1 OR gi.blob_id = ?1 OR gi.blob_id = ?2)";

/// The `blob_id` both secure feeds publish for an item — the id every client
/// hands back to [`add_gallery_item`] when pushing a photo into a second album.
///
/// Shared verbatim by [`list_gallery_items`] and [`list_all_gallery_items`]
/// (which must agree — the smart albums are derived from the aggregate feed) and
/// by the Z1f test, which resolves an id through *this* expression rather than
/// re-typing it. That distinction is the whole lesson of Z1f: `test_94` added
/// with the client-uploaded blob id, where this COALESCE collapses to
/// `gi.blob_id`, so the tested path and the UI path were different id spaces and
/// the correlation miss below was invisible for both.
pub const SECURE_ITEM_PUBLISHED_BLOB_ID: &str =
    "COALESCE(gi.encrypted_blob_id, p.encrypted_blob_id, gi.blob_id)";

/// The date a secure item sorts and displays by (P2, TODO §4c): the photo's own
/// date, newest first, exactly like the main gallery. `p` is a server-side
/// clone's row (it copies `taken_at`), `op` the original; `gi.added_at` only when
/// neither row survives. Both feeds used to `ORDER BY gi.added_at` and returned
/// no date at all, so a batch secured while its dates were wrong (1970) kept
/// that wrong order forever, whatever the dates became later.
///
/// Requires [`SECURE_ITEM_CLONE_JOIN`] (`p`) and `LEFT JOIN photos op ON op.id =
/// gi.original_blob_id`.
pub const SECURE_ITEM_DATE: &str =
    "COALESCE(p.taken_at, op.taken_at, p.created_at, op.created_at, gi.added_at)";

/// Feed order: [`SECURE_ITEM_DATE`] newest first; a date tie breaks on the base
/// name, then the filename ([`crate::photos::utils::copy_base_name`], O9 — a
/// Save Copy shares its original's date and lands next to it, not after every
/// photo secured in between). Memberships of one photo share its date AND its
/// name, so the `added_at DESC` tie-break still keeps them
/// newest-membership-first — the order [`collapse_by_clone`] depends on.
/// `gi.id` makes it total. The name expressions are pinned against the Rust
/// rule by `secure_name_order_terms_match_copy_base_name`.
pub const SECURE_ITEM_ORDER: &str =
    "COALESCE(p.taken_at, op.taken_at, p.created_at, op.created_at, gi.added_at) DESC, \
     CASE WHEN substr(COALESCE(p.filename, op.filename, ''), 1, 8) = 'Copy of ' \
       THEN substr(COALESCE(p.filename, op.filename, ''), 9) \
       ELSE COALESCE(p.filename, op.filename, '') END ASC, \
     COALESCE(p.filename, op.filename, '') ASC, \
     gi.added_at DESC, gi.id ASC";

/// [`SECURE_ITEM_ORDER`] for the aggregate feed, with a photo's Secure Gallery
/// row ahead of its album rows (L1). [`collapse_by_clone`] takes a photo's LAST
/// row as the tile's representative, so this makes the representative an album
/// membership whenever the photo is in one: the shape every pre-L1 client
/// filters the aggregate feed by (`gallery_id == album`). Without it the
/// library twin (same date, same `added_at`) won about half the ties on random
/// id, and photos vanished from those clients' album views (test_105).
/// Requires `g` = `encrypted_galleries`.
pub const SECURE_AGGREGATE_ORDER: &str =
    "COALESCE(p.taken_at, op.taken_at, p.created_at, op.created_at, gi.added_at) DESC, \
     CASE WHEN substr(COALESCE(p.filename, op.filename, ''), 1, 8) = 'Copy of ' \
       THEN substr(COALESCE(p.filename, op.filename, ''), 9) \
       ELSE COALESCE(p.filename, op.filename, '') END ASC, \
     COALESCE(p.filename, op.filename, '') ASC, \
     (g.kind = 'library') DESC, gi.added_at DESC, gi.id ASC";

/// The join that makes `p` — the **clone's own** `photos` row — available to
/// [`SECURE_ITEM_PUBLISHED_BLOB_ID`]. Shared for the same reason the expression
/// is: without it the COALESCE silently falls through to `gi.blob_id`, which is
/// precisely the vacuous shape that hid Z1f.
pub const SECURE_ITEM_CLONE_JOIN: &str =
    "LEFT JOIN photos p ON p.id = gi.blob_id AND p.encrypted_blob_id IS NOT NULL";

/// Resolve the id a client sent to the canonical **photo id** the membership
/// rows are keyed on, matching `?1` of [`SECURE_MEMBERSHIP_MATCH`].
///
/// For a server-side photo id this is the id itself; for an *encrypted* blob id
/// it is the owning photo's id.
///
/// **This lookup is ambiguous by construction and the caller must not rely on
/// which row it returns.** Encryption dedups on plaintext content hash, so a
/// secure clone ends up sharing the original's `encrypted_blob_id`; both rows
/// then satisfy the `WHERE`, and there is no `ORDER BY` to choose between them.
/// Adding one here would be a false fix — it would pin an arbitrary winner
/// rather than remove the dependence on one. [`SECURE_MEMBERSHIP_MATCH`]
/// correlates **both** admissible answers instead, so the add behaves the same
/// either way. See its docs for what the un-correlated answer used to cost.
///
/// Extracted from [`add_gallery_item`] so the test can drive the real resolution
/// instead of asserting against a hand-computed id.
pub async fn resolve_canonical_original_id(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    requested_blob_id: &str,
) -> Result<String, AppError> {
    Ok(sqlx::query_scalar::<_, String>(
        "SELECT id FROM photos WHERE encrypted_blob_id = ? AND user_id = ?",
    )
    .bind(requested_blob_id)
    .bind(user_id)
    .fetch_optional(pool)
    .await?
    .unwrap_or_else(|| requested_blob_id.to_string()))
}

/// One existing secure-album membership for a photo, in any of the user's
/// galleries. Carries everything an *adoption* needs to reuse the clone rather
/// than paying for a second one.
#[derive(Debug, Clone, FromRow)]
pub struct ExistingMembership {
    pub id: String,
    pub gallery_id: String,
    pub blob_id: String,
    pub original_blob_id: Option<String>,
    pub original_photo_hash: Option<String>,
    pub encrypted_blob_id: Option<String>,
    pub encrypted_thumb_blob_id: Option<String>,
    pub crop_metadata: Option<String>,
    /// `'clone'` (legacy copy) or `'moved'` (points at the original). An
    /// adoption must inherit it: a moved row read as a clone would make a later
    /// removal destroy the original.
    pub storage_mode: String,
}

/// Every secure-album membership this photo already has, across all galleries
/// the user owns. Empty means "not secured anywhere".
///
/// A photo may now live in **several** secure albums (Z1), so this returns a
/// list where it once returned an `Option`. The two callers ask different
/// questions of it: `add_gallery_item` asks "is one of these in the album I am
/// adding to" (a true duplicate) and "is there one anywhere else" (a clone it
/// can adopt).
pub async fn existing_memberships(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    canonical_original_id: &str,
    requested_blob_id: &str,
) -> Result<Vec<ExistingMembership>, AppError> {
    let rows = sqlx::query_as::<_, ExistingMembership>(&format!(
        "SELECT gi.id, gi.gallery_id, gi.blob_id, gi.original_blob_id, \
                gi.original_photo_hash, gi.encrypted_blob_id, gi.encrypted_thumb_blob_id, \
                gi.crop_metadata, gi.storage_mode \
         FROM encrypted_gallery_items gi \
         JOIN encrypted_galleries g ON g.id = gi.gallery_id \
         WHERE g.user_id = ?3 AND {SECURE_MEMBERSHIP_MATCH} \
         ORDER BY gi.added_at ASC"
    ))
    .bind(canonical_original_id)
    .bind(requested_blob_id)
    .bind(user_id)
    .fetch_all(pool)
    .await?;
    Ok(rows)
}

/// Whether some **other** membership row still points at `clone_blob_id`.
///
/// This is the guard that makes multi-album membership safe to remove from.
/// [`remove_gallery_item`] destroys the clone blob, the clone `photos` row, its
/// encrypted blobs and its thumbnail files — correct when the row being removed
/// is the only one referencing them, and **silent data loss for every other
/// album** the moment it is not. Removing a photo from one album would blank its
/// tile in the others while leaving their membership rows intact, which reads as
/// corruption rather than as a deletion.
///
/// Deliberately scoped to galleries owned by `user_id`, matching every other
/// query here: a clone blob is never shared across users (each add clones), so a
/// row belonging to somebody else can only be a bug, and treating it as a
/// reference would leak a blob rather than protect one.
pub async fn clone_is_shared(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    clone_blob_id: &str,
    excluding_item_id: &str,
) -> Result<bool, AppError> {
    let shared: bool = sqlx::query_scalar(
        "SELECT EXISTS(\
           SELECT 1 FROM encrypted_gallery_items gi \
           JOIN encrypted_galleries g ON g.id = gi.gallery_id \
           WHERE g.user_id = ? AND gi.blob_id = ? AND gi.id != ?\
         )",
    )
    .bind(user_id)
    .bind(clone_blob_id)
    .bind(excluding_item_id)
    .fetch_one(pool)
    .await?;
    Ok(shared)
}

/// `encrypted_gallery_items.storage_mode` of a legacy row that owns a COPY.
pub const STORAGE_CLONE: &str = "clone";
/// `encrypted_gallery_items.storage_mode` of a row that points at the original
/// photo (migration 044) — nothing was copied, so nothing may be destroyed.
pub const STORAGE_MOVED: &str = "moved";

/// Whether removing a membership of this mode may destroy bytes. Only an exact
/// `'clone'` may: an unknown value is treated as "the original" — a leaked
/// copy is recoverable, a destroyed original is not.
pub fn removal_destroys_bytes(storage_mode: &str) -> bool {
    storage_mode == STORAGE_CLONE
}

/// What removing a **clone-mode** membership may destroy (S1, TODO §4d).
#[derive(Debug, Default, PartialEq, Eq)]
pub struct CloneDestroyPlan {
    /// `blobs` rows (and their files) to delete, in a stable order.
    pub blob_ids: Vec<String>,
    /// Candidates refused because some other `photos` row still names them —
    /// i.e. they are the ORIGINAL's bytes, not the clone's. Logged, never deleted.
    pub kept_blob_ids: Vec<String>,
}

/// Decide which blobs a clone-mode removal may delete.
///
/// The removal used to delete every id it could find on the membership and on
/// the clone's `photos` row. Two of those ids are routinely **the original's**:
///
/// - `gi.encrypted_thumb_blob_id` is copied from the original at add time
///   (11,421 / 11,421 live rows, 2026-11-30), so un-securing a phone photo
///   deleted its thumbnail and returned it to the gallery as a blank tile.
/// - a server-side clone's `encrypted_blob_id` is deduped by the encryption
///   pass onto the original's blob (see [`SECURE_MEMBERSHIP_MATCH`]), so
///   un-securing it deleted the original's encrypted bytes outright.
///
/// The rule is therefore positive ownership, not "whatever the row mentions":
/// a candidate is destroyed only when no `photos` row other than the clone's own
/// (`id = clone_blob_id`) references it. Failing closed costs a leaked blob,
/// which the orphan sweeps can reclaim; failing open costs the user's photo.
pub async fn clone_destroy_plan(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    clone_blob_id: &str,
    item_encrypted_blob_id: Option<&str>,
    item_encrypted_thumb_blob_id: Option<&str>,
) -> Result<CloneDestroyPlan, AppError> {
    let clone_photo_blobs: Option<(Option<String>, Option<String>)> = sqlx::query_as(
        "SELECT encrypted_blob_id, encrypted_thumb_blob_id FROM photos WHERE id = ? AND user_id = ?",
    )
    .bind(clone_blob_id)
    .bind(user_id)
    .fetch_optional(pool)
    .await?;
    let (photo_enc, photo_thumb) = clone_photo_blobs.unwrap_or((None, None));

    let mut candidates: Vec<String> = Vec::new();
    for id in [
        Some(clone_blob_id),
        photo_enc.as_deref(),
        photo_thumb.as_deref(),
        item_encrypted_blob_id,
        item_encrypted_thumb_blob_id,
    ]
    .into_iter()
    .flatten()
    {
        if !candidates.iter().any(|c| c == id) {
            candidates.push(id.to_string());
        }
    }

    let mut plan = CloneDestroyPlan::default();
    for id in candidates {
        let referenced_elsewhere: bool = sqlx::query_scalar(
            "SELECT EXISTS(SELECT 1 FROM photos \
               WHERE user_id = ?1 AND id != ?2 \
                 AND (id = ?3 OR encrypted_blob_id = ?3 OR encrypted_thumb_blob_id = ?3 \
                      OR motion_video_blob_id = ?3))",
        )
        .bind(user_id)
        .bind(clone_blob_id)
        .bind(&id)
        .fetch_one(pool)
        .await?;
        if referenced_elsewhere {
            plan.kept_blob_ids.push(id);
        } else {
            plan.blob_ids.push(id);
        }
    }
    Ok(plan)
}

/// One `(clone, gallery)` pair — a membership, named by the album that holds it.
#[derive(Debug, Clone, FromRow)]
struct CloneMembershipRow {
    clone_blob_id: String,
    gallery_id: String,
    gallery_name: String,
}

/// Every secure album each clone in `gallery_id` is filed in, keyed by the clone
/// blob id, **oldest membership first** — the same order and the same meaning as
/// [`CollapsedItem::galleries`], so one field name means one thing on both feeds.
///
/// This exists because the per-album feed could not answer a question Z1 made
/// unavoidable: **removing a photo from one secure album now does two entirely
/// different things** depending on whether another album still holds it (leaves
/// the secure domain vs. stays secured and hidden), and a confirmation that
/// picks the wrong one tells the user they exposed something they did not, or
/// hid something they did not.
///
/// The alternative was to let each client join the per-album listing against the
/// aggregate feed it already holds. That works only by an accident of the schema
/// — an adoption copies `encrypted_blob_id` and `original_blob_id` verbatim, so
/// the two feeds' `COALESCE`d `blob_id`s happen to agree — and it is a second
/// derivation of membership in every client, which is the drift this file has
/// already refused once (`planSecureAddsToTarget` declines to guess the same
/// fact). Ten instances of that shape are recorded in `todo.md`. One query here
/// is cheaper than two clients agreeing forever.
async fn memberships_by_clone(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    gallery_id: &str,
) -> Result<std::collections::HashMap<String, Vec<(String, String)>>, AppError> {
    // Scoped to this user's galleries on the OUTER query, which is what makes
    // the answer safe to publish: the inner set is only "which clones does the
    // (already ownership-checked) open album contain", and every album named in
    // the result had to clear `g.user_id`.
    let rows = sqlx::query_as::<_, CloneMembershipRow>(
        "SELECT gi.blob_id as clone_blob_id, gi.gallery_id, g.name as gallery_name \
         FROM encrypted_gallery_items gi \
         JOIN encrypted_galleries g ON g.id = gi.gallery_id \
         WHERE g.user_id = ?1 \
           AND gi.blob_id IN (\
             SELECT blob_id FROM encrypted_gallery_items WHERE gallery_id = ?2\
           ) \
         ORDER BY gi.added_at ASC",
    )
    .bind(user_id)
    .bind(gallery_id)
    .fetch_all(pool)
    .await?;

    let mut out: std::collections::HashMap<String, Vec<(String, String)>> =
        std::collections::HashMap::new();
    for r in rows {
        out.entry(r.clone_blob_id)
            .or_default()
            .push((r.gallery_id, r.gallery_name));
    }
    Ok(out)
}

/// One row of the aggregate secure feed: an item plus the gallery it is filed
/// in. A photo in N secure albums produces N of these.
#[derive(Debug, Clone, FromRow)]
pub struct AllGalleryItemRow {
    pub id: String,
    pub blob_id: String,
    /// Identity key for the collapse — the clone blob every membership of one
    /// photo shares. Selected raw rather than `COALESCE`d like `blob_id`,
    /// because it is precisely the column an adoption reuses.
    pub clone_blob_id: String,
    pub added_at: String,
    pub gallery_id: String,
    pub gallery_name: String,
    pub encrypted_thumb_blob_id: Option<String>,
    pub width: Option<i64>,
    pub height: Option<i64>,
    pub media_type: Option<String>,
    pub photo_subtype: Option<String>,
    pub burst_id: Option<String>,
    pub duration_secs: Option<f64>,
    pub motion_video_blob_id: Option<String>,
    pub crop_metadata: Option<String>,
    /// [`SECURE_ITEM_DATE`] — what the feed is ordered by.
    pub taken_at: Option<String>,
    /// The photo's name (clone row, else the original) — for the Name sort (N9).
    pub filename: Option<String>,
}

/// One tile of the aggregate feed after multi-album memberships are collapsed.
pub struct CollapsedItem<'a> {
    /// The membership that represents the tile.
    pub rep: &'a AllGalleryItemRow,
    /// Every album the photo is in, **oldest membership first**, as
    /// `(gallery_id, gallery_name)`.
    pub galleries: Vec<(&'a str, &'a str)>,
}

/// Collapse multi-album memberships into one tile per photo (Z1).
///
/// A photo may now sit in several secure albums sharing a clone, which would
/// otherwise surface in the aggregate feed as N identical tiles. That feed is
/// not merely a listing: the secure smart albums are derived from it, so a
/// duplicated row becomes a **double-counted** tile in "Secure Videos" and
/// friends. Raw rows vs collapsed tiles is the single most repeated defect
/// shape in this repo's history, which is why the collapse happens once, at the
/// source of the feed, instead of in each consumer.
///
/// `rows` are expected in [`SECURE_ITEM_ORDER`] (as the query returns them): by
/// photo date, and within one photo — all its memberships share that date — in
/// `added_at DESC` order. The
/// representative is the **oldest** membership, so the tile's `added_at` is when
/// the photo entered the secure domain rather than when it was later filed into
/// an additional album — a photo does not become "new" again because it was
/// added to a second album. Tile order follows first appearance, i.e. the
/// photo's date.
pub fn collapse_by_clone(rows: &[AllGalleryItemRow]) -> Vec<CollapsedItem<'_>> {
    let mut out: Vec<CollapsedItem<'_>> = Vec::new();
    let mut index: std::collections::HashMap<&str, usize> = std::collections::HashMap::new();

    for r in rows {
        match index.get(r.clone_blob_id.as_str()) {
            Some(&i) => {
                let slot: &mut CollapsedItem<'_> = &mut out[i];
                // Rows arrive newest-first, so each later row is older: it
                // becomes the representative, and prepending keeps `galleries`
                // oldest-first.
                slot.rep = r;
                slot.galleries.insert(0, (&r.gallery_id, &r.gallery_name));
            }
            None => {
                index.insert(r.clone_blob_id.as_str(), out.len());
                out.push(CollapsedItem {
                    rep: r,
                    galleries: vec![(&r.gallery_id, &r.gallery_name)],
                });
            }
        }
    }
    out
}

/// GET /api/galleries/secure
/// List secure galleries for the authenticated user.
pub async fn list_secure_galleries(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<SecureGalleryListResponse>, AppError> {
    // The Secure Gallery always exists (L1): a user with nothing secured yet
    // still gets the tile to import into.
    ensure_library(&state.pool, &auth.user_id).await?;
    let galleries = sqlx::query_as::<_, SecureGalleryRecord>(&secure_gallery_list_sql())
        .bind(&auth.user_id)
        .fetch_all(&state.pool)
        .await?;

    Ok(Json(SecureGalleryListResponse { galleries }))
}

/// The album list with each album's cover (N3a). One ranked pass over the
/// user's memberships instead of one full item list per album: the cover is the
/// row `ROW_NUMBER() = 1` — the album's chosen cover (`cover_item_id`, Q4) while
/// that row is still one of its items, else the first item of the album's own
/// feed under [`SECURE_ITEM_ORDER`]. Its ids are the feed's own expressions, so
/// a cover and the album's tile for that item can never disagree.
///
/// Ids only: the bytes behind them stay behind `require_secure_access` and the
/// unlock token, exactly like the item feeds.
fn secure_gallery_list_sql() -> String {
    format!(
        "WITH ranked AS ( \
            SELECT gi.gallery_id, \
                   {SECURE_ITEM_PUBLISHED_BLOB_ID} AS cover_blob_id, \
                   COALESCE(gi.encrypted_thumb_blob_id, p.encrypted_thumb_blob_id, op.encrypted_thumb_blob_id) AS cover_thumb_blob_id, \
                   COALESCE(p.media_type, op.media_type) AS cover_media_type, \
                   gi.crop_metadata AS cover_crop_metadata, \
                   ROW_NUMBER() OVER (PARTITION BY gi.gallery_id \
                       ORDER BY (gi.id IS og.cover_item_id) DESC, {SECURE_ITEM_ORDER}) AS rn \
            FROM encrypted_gallery_items gi \
            JOIN encrypted_galleries og ON og.id = gi.gallery_id AND og.user_id = ?1 \
            {SECURE_ITEM_CLONE_JOIN} \
            LEFT JOIN photos op ON op.id = gi.original_blob_id \
         ) \
         SELECT g.id, g.name, g.created_at, g.kind, \
                (SELECT COUNT(*) FROM encrypted_gallery_items WHERE gallery_id = g.id) AS item_count, \
                r.cover_blob_id, r.cover_thumb_blob_id, r.cover_media_type, r.cover_crop_metadata \
         FROM encrypted_galleries g \
         LEFT JOIN ranked r ON r.gallery_id = g.id AND r.rn = 1 \
         WHERE g.user_id = ?1 \
         ORDER BY (g.kind = 'library') DESC, g.created_at DESC"
    )
}

/// POST /api/galleries/secure
/// Create a new secure gallery (no separate password — uses account password).
pub async fn create_secure_gallery(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<CreateSecureGalleryRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), AppError> {
    let name = sanitize::sanitize_display_name(&req.name, 100)
        .map_err(|reason| AppError::BadRequest(reason.into()))?;

    let gallery_id = Uuid::new_v4().to_string();
    let now = Utc::now().to_rfc3339();

    // Store a placeholder for password_hash (column is NOT NULL for legacy compat).
    // Auth is handled via the user's account password at unlock time.
    sqlx::query(
        "INSERT INTO encrypted_galleries (id, user_id, name, password_hash, created_at) \
         VALUES (?, ?, ?, ?, ?)",
    )
    .bind(&gallery_id)
    .bind(&auth.user_id)
    .bind(&name)
    .bind("account-auth") // placeholder — not used for verification
    .bind(&now)
    .execute(&state.pool)
    .await?;

    Ok((
        StatusCode::CREATED,
        Json(serde_json::json!({
            "gallery_id": gallery_id,
            "name": name,
        })),
    ))
}

/// POST /api/galleries/secure/unlock
/// Verify the user's account password. Returns a gallery access token
/// (keyed-SHA256 signed, 1-hour TTL) that must be presented as
/// `X-Gallery-Token` to list a gallery's items.
///
/// The token is now verified server-side on the read path — see
/// [`crate::gallery::secure_token`] and [`list_gallery_items`].
pub async fn unlock_secure_galleries(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<UnlockSecureGalleryRequest>,
) -> Result<Json<SecureGalleryUnlockResponse>, AppError> {
    // Verify against the user's account password
    let password_hash: String = sqlx::query_scalar("SELECT password_hash FROM users WHERE id = ?")
        .bind(&auth.user_id)
        .fetch_one(&state.pool)
        .await?;

    let valid = bcrypt::verify(&req.password, &password_hash)
        .map_err(|e| AppError::Internal(format!("Bcrypt verify failed: {e}")))?;

    if !valid {
        return Err(AppError::Unauthorized("Invalid password".into()));
    }

    let (token, expires_in) =
        crate::gallery::secure_token::generate(&auth.user_id, &state.config.auth.jwt_secret);

    Ok(Json(SecureGalleryUnlockResponse {
        gallery_token: token,
        expires_in,
    }))
}

/// POST /api/galleries/secure/renew
/// Trade a still-valid unlock token (`X-Gallery-Token`) for a fresh one (O7),
/// so a gallery in use stays unlocked past the token's TTL. No password: the
/// caller proved it within the last TTL. An expired token is refused with the
/// marked 401 like every other gallery-token check, so a gallery left unused
/// for the TTL still locks.
pub async fn renew_secure_token(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
) -> Result<Json<SecureGalleryUnlockResponse>, AppError> {
    crate::gallery::secure_token::require_header(
        &headers,
        &auth.user_id,
        &state.config.auth.jwt_secret,
    )?;
    let (token, expires_in) =
        crate::gallery::secure_token::generate(&auth.user_id, &state.config.auth.jwt_secret);
    tracing::debug!(user_id = %auth.user_id, "secure gallery token renewed");
    Ok(Json(SecureGalleryUnlockResponse {
        gallery_token: token,
        expires_in,
    }))
}

/// DELETE /api/galleries/secure/:id
/// Delete a secure gallery and its items.
///
/// Ownership is verified first — only the gallery owner can delete it.
pub async fn delete_secure_gallery(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(gallery_id): Path<String>,
) -> Result<StatusCode, AppError> {
    // Verify ownership BEFORE deleting items to prevent IDOR:
    // without this check any authenticated user who guesses a gallery UUID
    // could wipe another user's gallery items.
    let kind = gallery_kind(&state.pool, &auth.user_id, &gallery_id)
        .await?
        .ok_or(AppError::NotFound)?;
    if kind == KIND_LIBRARY {
        return Err(AppError::Conflict(
            "The Secure Gallery can't be deleted".into(),
        ));
    }

    // Deleting an ALBUM keeps its photos secure (L1, owner 2026-12-01): only
    // its membership rows go. The net first: any row without a library twin
    // gets one, or dropping it would silently un-secure the photo.
    let mut tx = crate::db::begin_write(&state.pool).await?;
    let repaired = ensure_album_in_library(&mut tx, &auth.user_id, &gallery_id).await?;
    let items = sqlx::query("DELETE FROM encrypted_gallery_items WHERE gallery_id = ?")
        .bind(&gallery_id)
        .execute(&mut *tx)
        .await?
        .rows_affected();
    sqlx::query("DELETE FROM encrypted_galleries WHERE id = ? AND user_id = ?")
        .bind(&gallery_id)
        .bind(&auth.user_id)
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;

    if repaired > 0 {
        tracing::warn!(
            gallery_id = %gallery_id,
            repaired,
            "[DIAG:SECURE_LIBRARY] Album rows had no Secure Gallery twin; added before delete"
        );
    }
    tracing::info!(
        gallery_id = %gallery_id,
        memberships_dropped = items,
        "[DIAG:SECURE_DELETE] Deleted secure album; its photos stay in the Secure Gallery"
    );

    Ok(StatusCode::NO_CONTENT)
}

/// `Some(x)` for a present field (`x` may be `None` for JSON `null`), `None`
/// for an absent one — so `{"cover_item_id": null}` clears the cover while a
/// body without the field leaves it alone.
fn present<'de, D, T>(d: D) -> Result<Option<T>, D::Error>
where
    D: serde::Deserializer<'de>,
    T: Deserialize<'de>,
{
    T::deserialize(d).map(Some)
}

/// Request body for `PATCH /api/galleries/secure/{id}` (Q4). Every field is
/// optional; an absent field is left unchanged.
#[derive(Debug, Deserialize)]
pub struct UpdateSecureGalleryRequest {
    #[serde(default)]
    pub name: Option<String>,
    /// A membership row of THIS album to show as its cover, or `null` to go
    /// back to the first item.
    #[serde(default, deserialize_with = "present")]
    pub cover_item_id: Option<Option<String>>,
}

/// What [`update_secure_gallery`] changed, for the response and the log.
#[derive(Debug, PartialEq, Eq)]
pub struct SecureGalleryUpdate {
    pub name: Option<String>,
    pub cover_item_id: Option<Option<String>>,
}

/// Rename an album and/or choose its cover (Q4). Owner-scoped (NotFound for
/// another user's id — no existence leak); the Secure Gallery itself is
/// refused like delete (it is not a user album); a cover must be an item of
/// THIS album, so a client cannot point one album's cover at another's photo.
/// An empty request is refused rather than treated as a no-op success.
pub async fn update_secure_gallery(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    gallery_id: &str,
    req: UpdateSecureGalleryRequest,
) -> Result<SecureGalleryUpdate, AppError> {
    if req.name.is_none() && req.cover_item_id.is_none() {
        return Err(AppError::BadRequest("Nothing to update".into()));
    }
    let kind = gallery_kind(pool, user_id, gallery_id)
        .await?
        .ok_or(AppError::NotFound)?;
    if kind == KIND_LIBRARY {
        return Err(AppError::Conflict(
            "The Secure Gallery can't be renamed or given a cover".into(),
        ));
    }

    let name = match &req.name {
        Some(raw) => Some(
            sanitize::sanitize_display_name(raw, 100)
                .map_err(|reason| AppError::BadRequest(reason.into()))?,
        ),
        None => None,
    };
    if let Some(Some(item_id)) = &req.cover_item_id {
        let member: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM encrypted_gallery_items WHERE id = ? AND gallery_id = ?",
        )
        .bind(item_id)
        .bind(gallery_id)
        .fetch_one(pool)
        .await?;
        if member == 0 {
            return Err(AppError::BadRequest(
                "The cover must be a photo in this album".into(),
            ));
        }
    }

    let mut tx = crate::db::begin_write(pool).await?;
    if let Some(name) = &name {
        sqlx::query("UPDATE encrypted_galleries SET name = ? WHERE id = ? AND user_id = ?")
            .bind(name)
            .bind(gallery_id)
            .bind(user_id)
            .execute(&mut *tx)
            .await?;
    }
    if let Some(cover) = &req.cover_item_id {
        sqlx::query(
            "UPDATE encrypted_galleries SET cover_item_id = ? WHERE id = ? AND user_id = ?",
        )
        .bind(cover)
        .bind(gallery_id)
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
    }
    tx.commit().await?;

    Ok(SecureGalleryUpdate {
        name,
        cover_item_id: req.cover_item_id,
    })
}

/// PATCH /api/galleries/secure/:id
/// Rename a secure album and/or set its cover (Q4). See [`update_secure_gallery`].
pub async fn patch_secure_gallery(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(gallery_id): Path<String>,
    Json(req): Json<UpdateSecureGalleryRequest>,
) -> Result<Json<serde_json::Value>, AppError> {
    let update = match update_secure_gallery(&state.pool, &auth.user_id, &gallery_id, req).await {
        Ok(u) => u,
        Err(e) => {
            tracing::warn!(gallery_id = %gallery_id, error = %e, "[DIAG:SECURE_ALBUM] Update refused");
            return Err(e);
        }
    };
    tracing::info!(
        gallery_id = %gallery_id,
        renamed = update.name.is_some(),
        cover = ?update.cover_item_id,
        "[DIAG:SECURE_ALBUM] Updated secure album"
    );
    let mut body = serde_json::json!({ "gallery_id": gallery_id });
    if let Some(name) = update.name {
        body["name"] = name.into();
    }
    if let Some(cover) = update.cover_item_id {
        body["cover_item_id"] = cover.into();
    }
    Ok(Json(body))
}

/// DELETE /api/galleries/secure/:gallery_id/items/:item_id
///
/// Remove an item from a secure gallery, returning the original photo to
/// the regular gallery.  This deletes the cloned blob (and clone photos
/// row, if any) created by `add_gallery_item`, and removes the
/// `encrypted_gallery_items` membership row.  The original photo —
/// referenced via `original_blob_id` — is automatically un-hidden the
/// next time the main gallery polls `/api/galleries/secure/blob-ids`.
///
/// Ownership of the gallery is verified before any deletion.
pub async fn remove_gallery_item(
    State(state): State<AppState>,
    auth: AuthUser,
    Path((gallery_id, item_id)): Path<(String, String)>,
) -> Result<StatusCode, AppError> {
    // Verify gallery ownership first.
    let kind = gallery_kind(&state.pool, &auth.user_id, &gallery_id)
        .await?
        .ok_or(AppError::NotFound)?;

    if kind != KIND_LIBRARY {
        // Removing from an ALBUM keeps the photo secure (L1): drop this row
        // only. Its library twin keeps it hidden — and keeps any legacy clone
        // referenced, so no bytes are touched in either storage mode.
        let mut tx = crate::db::begin_write(&state.pool).await?;
        let exists: bool = sqlx::query_scalar(
            "SELECT EXISTS(SELECT 1 FROM encrypted_gallery_items WHERE id = ? AND gallery_id = ?)",
        )
        .bind(&item_id)
        .bind(&gallery_id)
        .fetch_one(&mut *tx)
        .await?;
        if !exists {
            return Err(AppError::NotFound);
        }
        if ensure_in_library(&mut tx, &auth.user_id, &item_id).await? {
            tracing::warn!(
                item_id = %item_id,
                "[DIAG:SECURE_LIBRARY] Album row had no Secure Gallery twin; added before removal"
            );
        }
        sqlx::query("DELETE FROM encrypted_gallery_items WHERE id = ? AND gallery_id = ?")
            .bind(&item_id)
            .bind(&gallery_id)
            .execute(&mut *tx)
            .await?;
        tx.commit().await?;
        tracing::info!(
            gallery_id = %gallery_id,
            item_id = %item_id,
            "[DIAG:SECURE_REMOVE] Removed from secure album; still in the Secure Gallery"
        );
        return Ok(StatusCode::NO_CONTENT);
    }

    // Removing from the Secure Gallery = "Move out of Secure": every album
    // membership of this photo goes first, then this row through the normal
    // removal below (which, with no other reference left, returns the photo to
    // the main gallery — or destroys a legacy clone it alone now owns).
    let mut conn = state.pool.acquire().await?;
    let dropped = drop_other_memberships(&mut conn, &auth.user_id, &item_id).await?;
    drop(conn);
    if dropped > 0 {
        tracing::info!(
            item_id = %item_id,
            album_memberships_dropped = dropped,
            "[DIAG:SECURE_REMOVE] Moving out of Secure: dropped the photo's album memberships"
        );
    }

    // Look up the item — we need the cloned blob_id (and encrypted_*) to
    // delete the underlying files and DB rows.
    let item: Option<(String, Option<String>, Option<String>, String)> = sqlx::query_as(
        "SELECT blob_id, encrypted_blob_id, encrypted_thumb_blob_id, storage_mode \
         FROM encrypted_gallery_items WHERE id = ? AND gallery_id = ?",
    )
    .bind(&item_id)
    .bind(&gallery_id)
    .fetch_optional(&state.pool)
    .await?;

    let (clone_blob_id, enc_blob_id, enc_thumb_blob_id, storage_mode) =
        item.ok_or(AppError::NotFound)?;

    // A moved row's `blob_id` IS the user's photo — there is no copy to
    // destroy. Dropping the membership is the whole removal; the photo returns
    // to the gallery when no other secure album still holds it.
    if !removal_destroys_bytes(&storage_mode) {
        sqlx::query("DELETE FROM encrypted_gallery_items WHERE id = ? AND gallery_id = ?")
            .bind(&item_id)
            .bind(&gallery_id)
            .execute(&state.pool)
            .await?;
        if storage_mode != STORAGE_MOVED {
            tracing::warn!(
                item_id = %item_id,
                storage_mode = %storage_mode,
                "[DIAG:SECURE_REMOVE] Unknown storage_mode — dropped membership only (fail closed)"
            );
        }
        tracing::info!(
            gallery_id = %gallery_id,
            item_id = %item_id,
            photo_id = %clone_blob_id,
            "[DIAG:SECURE_REMOVE] Dropped membership of a moved photo; no bytes touched"
        );
        return Ok(StatusCode::NO_CONTENT);
    }

    // A photo may sit in several secure albums sharing ONE clone (Z1).  If any
    // other membership still points at this clone, removing it from *this*
    // album must drop the membership row and nothing else — the destruction
    // below would otherwise delete the bytes the other albums are still
    // displaying, leaving their rows intact and their tiles blank.  That is
    // silent data loss, and it looks like corruption rather than like a
    // deletion the user asked for.
    if clone_is_shared(&state.pool, &auth.user_id, &clone_blob_id, &item_id).await? {
        sqlx::query("DELETE FROM encrypted_gallery_items WHERE id = ? AND gallery_id = ?")
            .bind(&item_id)
            .bind(&gallery_id)
            .execute(&state.pool)
            .await?;

        tracing::info!(
            gallery_id = %gallery_id,
            item_id = %item_id,
            clone_blob_id = %clone_blob_id,
            "[DIAG:SECURE_REMOVE] Dropped membership only — clone still referenced by another secure album"
        );

        // Deliberately NOT returned to the regular gallery: the photo is still
        // secured elsewhere, so `list_secure_blob_ids` still reports its
        // original id and the main gallery keeps hiding it.  Un-hiding here
        // would surface a photo the user still has in a secure album.
        return Ok(StatusCode::NO_CONTENT);
    }

    let storage_root = (**state.storage_root.load()).clone();

    // Only blobs the clone positively owns are destroyed — see
    // `clone_destroy_plan` for the two ways the old "delete whatever the row
    // mentions" removal deleted the ORIGINAL's thumbnail or bytes.
    let plan = clone_destroy_plan(
        &state.pool,
        &auth.user_id,
        &clone_blob_id,
        enc_blob_id.as_deref(),
        enc_thumb_blob_id.as_deref(),
    )
    .await?;
    if !plan.kept_blob_ids.is_empty() {
        tracing::info!(
            item_id = %item_id,
            clone_blob_id = %clone_blob_id,
            kept = ?plan.kept_blob_ids,
            "[DIAG:SECURE_REMOVE] Kept blobs another photo still references (the original's)"
        );
    }

    // Server-side clone `photos` row (same id as the clone blob): its own
    // plaintext file and thumbnail file are unique to the clone.
    let clone_photo: Option<(String, Option<String>)> =
        sqlx::query_as("SELECT file_path, thumb_path FROM photos WHERE id = ? AND user_id = ?")
            .bind(&clone_blob_id)
            .bind(&auth.user_id)
            .fetch_optional(&state.pool)
            .await?;
    if let Some((fp, tp)) = clone_photo {
        for path in [Some(fp).filter(|p| !p.is_empty()), tp]
            .into_iter()
            .flatten()
        {
            if let Err(e) = crate::blobs::storage::delete_blob(&storage_root, &path).await {
                tracing::warn!(path = %path, error = %e, "[DIAG:SECURE_REMOVE] Clone file delete failed (leaked)");
            }
        }
        sqlx::query("DELETE FROM photos WHERE id = ? AND user_id = ?")
            .bind(&clone_blob_id)
            .bind(&auth.user_id)
            .execute(&state.pool)
            .await?;
    }

    for eb in &plan.blob_ids {
        let sp: Option<String> =
            sqlx::query_scalar("SELECT storage_path FROM blobs WHERE id = ? AND user_id = ?")
                .bind(eb)
                .bind(&auth.user_id)
                .fetch_optional(&state.pool)
                .await?;
        let Some(sp) = sp else { continue };
        if let Err(e) = crate::blobs::storage::delete_blob(&storage_root, &sp).await {
            tracing::warn!(blob_id = %eb, error = %e, "[DIAG:SECURE_REMOVE] Clone blob file delete failed (leaked)");
        }
        sqlx::query("DELETE FROM blobs WHERE id = ? AND user_id = ?")
            .bind(eb)
            .bind(&auth.user_id)
            .execute(&state.pool)
            .await?;
    }

    // Finally drop the membership row — the original photo becomes visible
    // again because `list_secure_blob_ids` will no longer include its id.
    sqlx::query("DELETE FROM encrypted_gallery_items WHERE id = ? AND gallery_id = ?")
        .bind(&item_id)
        .bind(&gallery_id)
        .execute(&state.pool)
        .await?;

    tracing::info!(
        gallery_id = %gallery_id,
        item_id = %item_id,
        clone_blob_id = %clone_blob_id,
        "[DIAG:SECURE_REMOVE] Removed item from secure gallery; original returned to gallery"
    );

    Ok(StatusCode::NO_CONTENT)
}

/// Request body for `POST /api/galleries/secure/{id}/items`.
/// Associates an encrypted blob with a secure gallery.
#[derive(Debug, Deserialize)]
pub struct AddGalleryItemRequest {
    pub blob_id: String,
}

/// The id both secure feeds publish for membership `item_id`, through the SAME
/// expression and join they use, never re-derived (the Z1f lesson). This is what
/// `add_gallery_item` reports as `new_blob_id`, for a fresh add and an adoption
/// alike, so a client may key on it exactly as it keys feed items.
pub(crate) async fn published_blob_id_of(
    pool: &sqlx::SqlitePool,
    item_id: &str,
) -> Result<String, AppError> {
    Ok(sqlx::query_scalar(&format!(
        "SELECT {SECURE_ITEM_PUBLISHED_BLOB_ID} \
         FROM encrypted_gallery_items gi {SECURE_ITEM_CLONE_JOIN} \
         WHERE gi.id = ?"
    ))
    .bind(item_id)
    .fetch_one(pool)
    .await?)
}

/// POST /api/galleries/secure/{id}/items — add a blob to a secure gallery.
///
/// MOVES the photo into the album: the membership row points at the user's
/// own photo and nothing is copied (migration 044, `storage_mode = 'moved'`).
/// A photo already secured elsewhere ADOPTS that membership's target instead.
/// Responds with `new_blob_id` = the id the secure feeds publish for the item.
pub async fn add_gallery_item(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(gallery_id): Path<String>,
    Json(req): Json<AddGalleryItemRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), AppError> {
    let kind = gallery_kind(&state.pool, &auth.user_id, &gallery_id)
        .await?
        .ok_or(AppError::NotFound)?;
    // An album add also secures the photo in the Secure Gallery (L1), so the
    // library must exist before the twin row below is written.
    if kind != KIND_LIBRARY {
        ensure_library(&state.pool, &auth.user_id).await?;
    }

    // Determine the canonical "original" identity for this add: for a
    // server-side photo id it's the id itself; for a client-encrypted blob id
    // it's the owning photo's id (photos.encrypted_blob_id = req.blob_id).
    let candidate_original_id =
        resolve_canonical_original_id(&state.pool, &auth.user_id, &req.blob_id).await?;

    // A photo may now live in SEVERAL secure albums (Z1).  What survives from
    // the old one-secure-album invariant is only its useful half: a photo may
    // not be added to the *same* album twice.  That still has to be enforced
    // here rather than client-side, for the reason the original invariant was
    // moved server-side in the first place — two windows, a stale picker, or a
    // raw API call can all double-add.
    let existing = existing_memberships(
        &state.pool,
        &auth.user_id,
        &candidate_original_id,
        &req.blob_id,
    )
    .await?;

    if let Some(dup) = existing.iter().find(|m| m.gallery_id == gallery_id) {
        tracing::info!(
            target_gallery_id = %gallery_id,
            existing_item_id = %dup.id,
            req_blob_id = %req.blob_id,
            candidate_original_id = %candidate_original_id,
            "[DIAG:SECURE_ADD] Rejected duplicate add — photo already in THIS secure album"
        );
        return Err(AppError::Conflict(
            "Photo is already in this secure album".into(),
        ));
    }

    // Already secured elsewhere → ADOPT that album's clone instead of making a
    // second one.  This is the whole reason multi-album membership is cheap:
    // the plaintext clone has already been produced and re-encrypted at rest,
    // so a second membership row costs one INSERT and zero bytes.  Cloning
    // again would double the storage, spend a second decrypt+encrypt pass on
    // (potentially) a multi-gigabyte video, and — because the two clones would
    // encrypt to different blobs — leave the album showing what is physically a
    // different file, so an edit applied in one album could never reach the
    // other.
    //
    // The original photo is already hidden from the main gallery by the first
    // membership, and `list_secure_blob_ids` dedups into a HashSet, so nothing
    // about the hiding behaviour changes.
    if let Some(donor) = existing.first() {
        let item_id = Uuid::new_v4().to_string();
        let now = Utc::now().to_rfc3339();

        sqlx::query(
            "INSERT INTO encrypted_gallery_items \
             (id, gallery_id, blob_id, added_at, original_blob_id, original_photo_hash, \
              encrypted_blob_id, encrypted_thumb_blob_id, crop_metadata, storage_mode) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(&item_id)
        .bind(&gallery_id)
        .bind(&donor.blob_id)
        .bind(&now)
        .bind(&donor.original_blob_id)
        .bind(&donor.original_photo_hash)
        .bind(&donor.encrypted_blob_id)
        .bind(&donor.encrypted_thumb_blob_id)
        // Carry the crop across so the photo looks the same in both albums.
        // Edits stay per-item after this point (migration 032 put crop on the
        // membership row deliberately); this only sets the starting state, so
        // the second album does not open showing an uncropped photo the user
        // already framed.
        .bind(&donor.crop_metadata)
        .bind(&donor.storage_mode)
        .execute(&state.pool)
        .await?;
        if kind != KIND_LIBRARY {
            let mut conn = state.pool.acquire().await?;
            ensure_in_library(&mut conn, &auth.user_id, &item_id).await?;
        }

        tracing::info!(
            gallery_id = %gallery_id,
            donor_gallery_id = %donor.gallery_id,
            donor_item_id = %donor.id,
            clone_blob_id = %donor.blob_id,
            item_id = %item_id,
            total_memberships = existing.len() + 1,
            "[DIAG:SECURE_ADD] Adopted existing clone into an additional secure album"
        );

        // Same contract as a fresh add: the id the feeds publish. A moved
        // donor's `blob_id` is a PHOTO id, which no blob endpoint serves.
        let published_blob_id = published_blob_id_of(&state.pool, &item_id).await?;
        return Ok((
            StatusCode::CREATED,
            Json(serde_json::json!({
                "item_id": item_id,
                "new_blob_id": published_blob_id,
                "adopted": true,
            })),
        ));
    }

    // Not secured anywhere yet → MOVE the photo in (S2, TODO §4d). The
    // membership points at the user's own photo and nothing is copied.
    //
    // The old path cloned the media into a fresh blob: a byte copy of the
    // phone's ciphertext, or a decrypt + re-encrypt of a server-side file. On
    // the live box that was 11,362 copies / 36.9 GB of bytes the server already
    // held, and a membership that "owned" a copy is what let removal destroy
    // the original's thumbnail (S1). The original was hidden from every regular
    // feed by `original_blob_id` either way; the copy bought nothing.
    //
    // Identity: the membership is keyed on the canonical PHOTO id — the id the
    // regular feeds hide by and the id `SECURE_ITEM_CLONE_JOIN` joins on, so the
    // published blob / thumbnail ids resolve LIVE through the photo row and
    // follow any later re-encryption or heal that repoints it. A bare blob that
    // no `photos` row owns is its own identity.
    let original_id = candidate_original_id;
    let known: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM photos WHERE id = ?1 AND user_id = ?2) \
             OR EXISTS(SELECT 1 FROM blobs WHERE id = ?1 AND user_id = ?2)",
    )
    .bind(&original_id)
    .bind(&auth.user_id)
    .fetch_one(&state.pool)
    .await?;
    if !known {
        tracing::warn!(
            req_blob_id = %req.blob_id,
            "[DIAG:SECURE_ADD] Rejected add — no photo or blob with this id for the user"
        );
        return Err(AppError::BadRequest("Photo or blob not found".into()));
    }

    // Kept so autoscan (after a recovery) can skip a file whose content matches
    // a photo hidden in a secure album, even if it was renamed or moved.
    let original_photo_hash: Option<String> = sqlx::query_scalar::<_, Option<String>>(
        "SELECT photo_hash FROM photos WHERE id = ? AND user_id = ?",
    )
    .bind(&original_id)
    .bind(&auth.user_id)
    .fetch_optional(&state.pool)
    .await?
    .flatten();

    let item_id = Uuid::new_v4().to_string();
    let now = Utc::now().to_rfc3339();
    sqlx::query(
        "INSERT INTO encrypted_gallery_items \
         (id, gallery_id, blob_id, added_at, original_blob_id, original_photo_hash, \
          encrypted_blob_id, encrypted_thumb_blob_id, storage_mode) \
         VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, ?)",
    )
    .bind(&item_id)
    .bind(&gallery_id)
    .bind(&original_id)
    .bind(&now)
    .bind(&original_id)
    .bind(&original_photo_hash)
    .bind(STORAGE_MOVED)
    .execute(&state.pool)
    .await?;
    if kind != KIND_LIBRARY {
        let mut conn = state.pool.acquire().await?;
        ensure_in_library(&mut conn, &auth.user_id, &item_id).await?;
    }

    // What the feeds will publish for this item — through the SAME expression
    // and join, never re-derived here (the Z1f lesson).
    let published_blob_id = published_blob_id_of(&state.pool, &item_id).await?;

    tracing::info!(
        gallery_id = %gallery_id,
        item_id = %item_id,
        photo_id = %original_id,
        req_blob_id = %req.blob_id,
        published_blob_id = %published_blob_id,
        "[DIAG:SECURE_ADD] Moved photo into secure gallery (no copy)"
    );

    Ok((
        StatusCode::CREATED,
        Json(serde_json::json!({
            "item_id": item_id,
            "new_blob_id": published_blob_id,
            "moved": true,
        })),
    ))
}

/// GET /api/galleries/secure/blob-ids
/// Return all blob IDs that live in any of the user's secure galleries.
/// This is used by the main gallery to filter out "private" items without
/// requiring the gallery unlock token.
pub async fn list_secure_blob_ids(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<serde_json::Value>, AppError> {
    // Return BOTH the cloned blob IDs and the original blob IDs so the
    // main gallery can hide originals that have been moved to secure albums.
    // Also include encrypted_blob_id and encrypted_thumb_blob_id of photos
    // in secure galleries so the web client can filter those from blob listings.
    let rows: Vec<(String, Option<String>)> = sqlx::query_as(
        "SELECT gi.blob_id, gi.original_blob_id \
         FROM encrypted_gallery_items gi \
         JOIN encrypted_galleries g ON g.id = gi.gallery_id \
         WHERE g.user_id = ?",
    )
    .bind(&auth.user_id)
    .fetch_all(&state.pool)
    .await?;

    let mut ids = std::collections::HashSet::new();
    for (cloned_id, original_id) in &rows {
        ids.insert(cloned_id.clone());
        if let Some(orig) = original_id {
            ids.insert(orig.clone());
        }
    }

    // Also include encrypted_blob_id and encrypted_thumb_blob_id of photos
    // that are in secure galleries.  These blobs are created by server-side
    // encryption migration and have different IDs from the photos.id entries.
    let enc_blob_rows: Vec<(Option<String>, Option<String>)> = sqlx::query_as(
        "SELECT p.encrypted_blob_id, p.encrypted_thumb_blob_id \
         FROM photos p \
         WHERE (p.id IN (SELECT gi.blob_id FROM encrypted_gallery_items gi \
                         JOIN encrypted_galleries g ON g.id = gi.gallery_id \
                         WHERE g.user_id = ?) \
                OR p.id IN (SELECT gi.original_blob_id FROM encrypted_gallery_items gi \
                            JOIN encrypted_galleries g ON g.id = gi.gallery_id \
                            WHERE g.user_id = ? AND gi.original_blob_id IS NOT NULL)) \
         AND (p.encrypted_blob_id IS NOT NULL OR p.encrypted_thumb_blob_id IS NOT NULL)",
    )
    .bind(&auth.user_id)
    .bind(&auth.user_id)
    .fetch_all(&state.pool)
    .await?;

    for (enc_blob, enc_thumb) in &enc_blob_rows {
        if let Some(eb) = enc_blob {
            ids.insert(eb.clone());
        }
        if let Some(et) = enc_thumb {
            ids.insert(et.clone());
        }
    }

    // Also include encrypted_blob_id and encrypted_thumb_blob_id stored
    // directly on encrypted_gallery_items (populated on backup servers by
    // gallery metadata sync).  On the primary these columns are typically
    // NULL, but on backup the clone photos row may not exist in the photos
    // table, so the JOIN above would miss them.
    let egi_enc_rows: Vec<(Option<String>, Option<String>)> = sqlx::query_as(
        "SELECT gi.encrypted_blob_id, gi.encrypted_thumb_blob_id \
         FROM encrypted_gallery_items gi \
         JOIN encrypted_galleries g ON g.id = gi.gallery_id \
         WHERE g.user_id = ? \
         AND (gi.encrypted_blob_id IS NOT NULL OR gi.encrypted_thumb_blob_id IS NOT NULL)",
    )
    .bind(&auth.user_id)
    .fetch_all(&state.pool)
    .await?;

    for (enc_blob, enc_thumb) in &egi_enc_rows {
        if let Some(eb) = enc_blob {
            ids.insert(eb.clone());
        }
        if let Some(et) = enc_thumb {
            ids.insert(et.clone());
        }
    }

    let id_vec: Vec<&str> = ids.iter().map(|s| s.as_str()).collect();

    tracing::debug!(
        user_id = %auth.user_id,
        total_ids = id_vec.len(),
        cloned_count = rows.len(),
        "[DIAG:SECURE_IDS] Returning secure blob IDs (cloned + originals)"
    );

    Ok(Json(serde_json::json!({ "blob_ids": id_vec })))
}

/// GET /api/galleries/secure/:id/items
/// List items in a secure gallery (requires unlock token in header).
pub async fn list_gallery_items(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Path(gallery_id): Path<String>,
) -> Result<Json<serde_json::Value>, AppError> {
    let count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM encrypted_galleries WHERE id = ? AND user_id = ?")
            .bind(&gallery_id)
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;

    if count == 0 {
        return Err(AppError::NotFound);
    }

    // Verify the unlock token: it must be a non-expired, correctly-signed
    // token issued to *this* user. Previously any non-empty string was
    // accepted, which made the password gate cosmetic.
    crate::gallery::secure_token::require_header(
        &headers,
        &auth.user_id,
        &state.config.auth.jwt_secret,
    )?;

    // The subtype/burst/duration/motion fields live on the ORIGINAL photo
    // (`op`, joined via original_blob_id) — `add_gallery_item` does not copy
    // them onto the server-side clone row (`p`), so COALESCE falls through to
    // `op`. These let the Android secure viewer render videos, panoramas/360,
    // motion (LIVE) photos and collapse bursts the same way the main gallery
    // does.
    #[derive(FromRow)]
    struct GalleryItemRow {
        id: String,
        blob_id: String,
        /// Identity key for the membership lookup — the clone blob every
        /// membership of one photo shares. Selected raw rather than `COALESCE`d
        /// like `blob_id`, for the same reason the aggregate feed does it: it is
        /// precisely the column an adoption reuses.
        clone_blob_id: String,
        added_at: String,
        encrypted_thumb_blob_id: Option<String>,
        width: Option<i64>,
        height: Option<i64>,
        media_type: Option<String>,
        photo_subtype: Option<String>,
        burst_id: Option<String>,
        duration_secs: Option<f64>,
        motion_video_blob_id: Option<String>,
        // Non-destructive edit metadata stored on the item itself (#31). Lives
        // on `gi` only — never falls through to the original photo, so an edit
        // in the secure album can't leak back onto the regular-gallery original.
        crop_metadata: Option<String>,
        taken_at: Option<String>,
        filename: Option<String>,
    }

    let items = sqlx::query_as::<_, GalleryItemRow>(&format!(
        "SELECT gi.id, \
                {SECURE_ITEM_PUBLISHED_BLOB_ID} as blob_id, \
                gi.blob_id as clone_blob_id, \
                gi.added_at, \
                COALESCE(gi.encrypted_thumb_blob_id, p.encrypted_thumb_blob_id, op.encrypted_thumb_blob_id) as encrypted_thumb_blob_id, \
                COALESCE(p.width, op.width) as width, \
                COALESCE(p.height, op.height) as height, \
                COALESCE(p.media_type, op.media_type) as media_type, \
                COALESCE(p.photo_subtype, op.photo_subtype) as photo_subtype, \
                COALESCE(p.burst_id, op.burst_id) as burst_id, \
                COALESCE(p.duration_secs, op.duration_secs) as duration_secs, \
                COALESCE(p.motion_video_blob_id, op.motion_video_blob_id) as motion_video_blob_id, \
                gi.crop_metadata as crop_metadata, \
                {SECURE_ITEM_DATE} as taken_at, \
                COALESCE(p.filename, op.filename) as filename \
         FROM encrypted_gallery_items gi \
         {SECURE_ITEM_CLONE_JOIN} \
         LEFT JOIN photos op ON op.id = gi.original_blob_id \
         WHERE gi.gallery_id = ? \
         ORDER BY {SECURE_ITEM_ORDER}"
    ))
    .bind(&gallery_id)
    .fetch_all(&state.pool)
    .await?;

    // The ladder of each secured video (#49). Keyed by item id — see
    // `list_renditions_for_secure_items` for why a secured video still has one
    // and why a video secured before its rung existed never will.
    let mut ladders = crate::transcode::renditions::list_renditions_for_secure_items(
        &state.pool,
        &auth.user_id,
        Some(&gallery_id),
    )
    .await?;

    // Every album each of these photos is in (Z1) — one query, not one per row.
    let memberships = memberships_by_clone(&state.pool, &auth.user_id, &gallery_id).await?;

    let items_json: Vec<serde_json::Value> = items
        .iter()
        .map(|r| {
            // A miss is unreachable — this row is itself one of the memberships
            // the map was built from — so the empty fallback exists only so a
            // future refactor of the query cannot silently publish a *wrong*
            // count. Empty means "unknown", and a client must treat it as such:
            // the one thing it may not do is read 0 as "no other album" and
            // promise the photo leaves the secure domain.
            let galleries_json: Vec<serde_json::Value> = memberships
                .get(&r.clone_blob_id)
                .map(|gs| {
                    gs.iter()
                        .map(|(id, name)| serde_json::json!({ "id": id, "name": name }))
                        .collect()
                })
                .unwrap_or_default();
            serde_json::json!({
                "id": r.id,
                "blob_id": r.blob_id,
                "added_at": r.added_at,
                "gallery_id": gallery_id,
                // Same field, same meaning and same order as the aggregate feed
                // publishes. A client must not have to know which endpoint it
                // came from to interpret it.
                "galleries": galleries_json,
                "renditions": ladders.remove(&r.id).unwrap_or_default(),
                "encrypted_thumb_blob_id": r.encrypted_thumb_blob_id,
                "width": r.width,
                "height": r.height,
                "media_type": r.media_type,
                "photo_subtype": r.photo_subtype,
                "burst_id": r.burst_id,
                "duration_secs": r.duration_secs,
                "motion_video_blob_id": r.motion_video_blob_id,
                "crop_metadata": r.crop_metadata,
                "taken_at": r.taken_at,
                "filename": r.filename,
            })
        })
        .collect();

    Ok(Json(serde_json::json!({ "items": items_json })))
}

/// GET /api/galleries/secure/items
/// List items across ALL of the user's secure galleries (requires unlock token
/// in header).  This is the aggregate feed the clients use to derive the
/// built-in secure smart albums (Secure Gallery / Photos / GIFs / Videos /
/// Audio) without an N+1 per-gallery fetch.
///
/// Each item carries its owning `gallery_id` (+ `gallery_name` for the detail
/// header) so a "remove" from a smart view can route to the real album.
///
/// Token verification is identical to [`list_gallery_items`]; there is no
/// gallery-id ownership check because the scope is simply `g.user_id = ?`.
pub async fn list_all_gallery_items(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
) -> Result<Json<serde_json::Value>, AppError> {
    // Verify the unlock token — same contract as the per-gallery endpoint.
    crate::gallery::secure_token::require_header(
        &headers,
        &auth.user_id,
        &state.config.auth.jwt_secret,
    )?;

    let items = sqlx::query_as::<_, AllGalleryItemRow>(&format!(
        "SELECT gi.id, \
                {SECURE_ITEM_PUBLISHED_BLOB_ID} as blob_id, \
                gi.blob_id as clone_blob_id, \
                gi.added_at, \
                gi.gallery_id, \
                g.name as gallery_name, \
                COALESCE(gi.encrypted_thumb_blob_id, p.encrypted_thumb_blob_id, op.encrypted_thumb_blob_id) as encrypted_thumb_blob_id, \
                COALESCE(p.width, op.width) as width, \
                COALESCE(p.height, op.height) as height, \
                COALESCE(p.media_type, op.media_type) as media_type, \
                COALESCE(p.photo_subtype, op.photo_subtype) as photo_subtype, \
                COALESCE(p.burst_id, op.burst_id) as burst_id, \
                COALESCE(p.duration_secs, op.duration_secs) as duration_secs, \
                COALESCE(p.motion_video_blob_id, op.motion_video_blob_id) as motion_video_blob_id, \
                gi.crop_metadata as crop_metadata, \
                {SECURE_ITEM_DATE} as taken_at, \
                COALESCE(p.filename, op.filename) as filename \
         FROM encrypted_gallery_items gi \
         JOIN encrypted_galleries g ON g.id = gi.gallery_id \
         {SECURE_ITEM_CLONE_JOIN} \
         LEFT JOIN photos op ON op.id = gi.original_blob_id \
         WHERE g.user_id = ? \
         ORDER BY {SECURE_AGGREGATE_ORDER}"
    ))
    .bind(&auth.user_id)
    .fetch_all(&state.pool)
    .await?;

    // Same ladder hydration as the per-gallery endpoint, unscoped. Both feeds
    // must agree: the smart albums (Secure Videos in particular) are derived
    // from this one, and a picker that appears in the album but not the smart
    // view would read as the album being a different place.
    let mut ladders = crate::transcode::renditions::list_renditions_for_secure_items(
        &state.pool,
        &auth.user_id,
        None,
    )
    .await?;

    let items_json: Vec<serde_json::Value> = collapse_by_clone(&items)
        .into_iter()
        .map(|CollapsedItem { rep: r, galleries }| {
            let galleries_json: Vec<serde_json::Value> = galleries
                .iter()
                .map(|(id, name)| serde_json::json!({ "id": id, "name": name }))
                .collect();
            serde_json::json!({
                "id": r.id,
                "blob_id": r.blob_id,
                "added_at": r.added_at,
                "gallery_id": r.gallery_id,
                "gallery_name": r.gallery_name,
                // Every album this photo is in. Existing clients read only the
                // singular pair above and keep working; a client routing a
                // "remove" needs the full set, because with N memberships
                // "which album am I removing it from" is a real question.
                "galleries": galleries_json,
                "renditions": ladders.remove(&r.id).unwrap_or_default(),
                "encrypted_thumb_blob_id": r.encrypted_thumb_blob_id,
                "width": r.width,
                "height": r.height,
                "media_type": r.media_type,
                "photo_subtype": r.photo_subtype,
                "burst_id": r.burst_id,
                "duration_secs": r.duration_secs,
                "motion_video_blob_id": r.motion_video_blob_id,
                "crop_metadata": r.crop_metadata,
                "taken_at": r.taken_at,
                "filename": r.filename,
            })
        })
        .collect();

    Ok(Json(serde_json::json!({ "items": items_json })))
}

/// Request body for `POST /api/galleries/secure/{gallery_id}/items/{item_id}/move`.
#[derive(Debug, Deserialize)]
pub struct MoveGalleryItemRequest {
    /// Destination secure gallery (must be owned by the same user).
    pub target_gallery_id: String,
}

/// POST /api/galleries/secure/:gallery_id/items/:item_id/move
///
/// Move a secure item from one of the user's secure galleries to another (#31,
/// the cross-secure-album picker).  Because a photo may live in **at most one**
/// secure gallery (enforced in [`add_gallery_item`]), pulling media in "from
/// other secure albums" is a MOVE, not a copy — we simply reassign the
/// membership row's `gallery_id`.  No re-clone, no re-encryption: the encrypted
/// blob and the hidden original are untouched, so the one-secure-album invariant
/// and the "original stays hidden" behaviour both hold.
///
/// Ownership of BOTH the source and target gallery is verified first (IDOR
/// guard) — a caller can only shuffle items between galleries they own.
pub async fn move_gallery_item(
    State(state): State<AppState>,
    auth: AuthUser,
    Path((gallery_id, item_id)): Path<(String, String)>,
    Json(req): Json<MoveGalleryItemRequest>,
) -> Result<StatusCode, AppError> {
    // Verify the caller owns the SOURCE gallery.
    let source_kind = gallery_kind(&state.pool, &auth.user_id, &gallery_id)
        .await?
        .ok_or(AppError::NotFound)?;

    // Verify the caller owns the TARGET gallery.
    let target_kind = gallery_kind(&state.pool, &auth.user_id, &req.target_gallery_id)
        .await?
        .ok_or_else(|| AppError::BadRequest("Target secure album not found".into()))?;

    // Moving a row out of the Secure Gallery would strip the photo's library
    // membership (L1); moving one in is just an add. Album → album only.
    if source_kind == KIND_LIBRARY || target_kind == KIND_LIBRARY {
        return Err(AppError::Conflict(
            "Add to an album instead; photos stay in the Secure Gallery".into(),
        ));
    }

    // Multi-album membership (Z1) makes a same-album duplicate reachable here in
    // a way it was not when a photo could only live in one gallery: if the
    // TARGET already holds this photo, reassigning would leave it in the target
    // twice.  "At most once per album" is the half of the old invariant that
    // survives, so this is refused rather than merged — silently deleting the
    // source row would be a destructive reading of a request the user made as a
    // move.
    let clone_blob_id: Option<String> = sqlx::query_scalar(
        "SELECT blob_id FROM encrypted_gallery_items WHERE id = ? AND gallery_id = ?",
    )
    .bind(&item_id)
    .bind(&gallery_id)
    .fetch_optional(&state.pool)
    .await?;
    let clone_blob_id = clone_blob_id.ok_or(AppError::NotFound)?;

    let already_in_target: bool = sqlx::query_scalar(
        "SELECT EXISTS(\
           SELECT 1 FROM encrypted_gallery_items \
           WHERE gallery_id = ? AND blob_id = ? AND id != ?\
         )",
    )
    .bind(&req.target_gallery_id)
    .bind(&clone_blob_id)
    .bind(&item_id)
    .fetch_one(&state.pool)
    .await?;

    if already_in_target {
        tracing::info!(
            source_gallery_id = %gallery_id,
            target_gallery_id = %req.target_gallery_id,
            item_id = %item_id,
            "[DIAG:SECURE_MOVE] Rejected move — photo already in the target secure album"
        );
        return Err(AppError::Conflict(
            "Photo is already in the target secure album".into(),
        ));
    }

    // Reassign the membership row.  Scoped to (item_id, source gallery_id) so a
    // guessed item id from another gallery can't be moved.
    let result = sqlx::query(
        "UPDATE encrypted_gallery_items SET gallery_id = ? WHERE id = ? AND gallery_id = ?",
    )
    .bind(&req.target_gallery_id)
    .bind(&item_id)
    .bind(&gallery_id)
    .execute(&state.pool)
    .await?;

    if result.rows_affected() == 0 {
        return Err(AppError::NotFound);
    }

    tracing::info!(
        source_gallery_id = %gallery_id,
        target_gallery_id = %req.target_gallery_id,
        item_id = %item_id,
        "[DIAG:SECURE_MOVE] Moved item between secure galleries"
    );

    Ok(StatusCode::NO_CONTENT)
}

/// Request body for `PUT /api/galleries/secure/{gallery_id}/items/{item_id}/crop`.
#[derive(Debug, Deserialize)]
pub struct SetGalleryItemCropRequest {
    /// Crop/edit metadata JSON (same shape as `photos.crop_metadata`), or
    /// `null` to clear all edits.
    pub crop_metadata: Option<String>,
}

/// PUT /api/galleries/secure/:gallery_id/items/:item_id/crop
///
/// Persist non-destructive edit metadata (crop / brightness / rotate / trim) for
/// a secure item (#31).  Stored on the item row itself, not the photos table, so
/// it stays inside the secure domain and never leaks onto the regular-gallery
/// original.  Clients apply it at display time exactly like `photos.crop_metadata`
/// — no re-render / re-encryption of the encrypted blob.
///
/// Ownership of the gallery is verified first (IDOR guard), matching
/// [`add_gallery_item`] / [`remove_gallery_item`].
pub async fn set_gallery_item_crop(
    State(state): State<AppState>,
    auth: AuthUser,
    Path((gallery_id, item_id)): Path<(String, String)>,
    Json(req): Json<SetGalleryItemCropRequest>,
) -> Result<Json<serde_json::Value>, AppError> {
    let owner: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM encrypted_galleries WHERE id = ? AND user_id = ?")
            .bind(&gallery_id)
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;
    if owner == 0 {
        return Err(AppError::NotFound);
    }

    // One photo, one edit (L1): with the Secure Gallery holding every secured
    // photo, a per-album crop would show the photo edited in the album and
    // unedited in the Secure Gallery. The edit applies to all of this user's
    // memberships of the photo (same `blob_id`).
    let result = sqlx::query(
        "UPDATE encrypted_gallery_items SET crop_metadata = ?1 \
         WHERE blob_id = (SELECT blob_id FROM encrypted_gallery_items WHERE id = ?2 AND gallery_id = ?3) \
           AND gallery_id IN (SELECT id FROM encrypted_galleries WHERE user_id = ?4)",
    )
    .bind(&req.crop_metadata)
    .bind(&item_id)
    .bind(&gallery_id)
    .bind(&auth.user_id)
    .execute(&state.pool)
    .await?;

    if result.rows_affected() == 0 {
        return Err(AppError::NotFound);
    }

    tracing::info!(
        gallery_id = %gallery_id,
        item_id = %item_id,
        has_crop = req.crop_metadata.is_some(),
        "[DIAG:SECURE_CROP] Updated secure item crop metadata"
    );

    Ok(Json(serde_json::json!({
        "item_id": item_id,
        "crop_metadata": req.crop_metadata,
    })))
}

#[cfg(test)]
mod tests {
    //! Core SQL behaviour for the #31 move + crop mutations, exercised against
    //! an in-memory DB with the REAL migrations (so migration 032's new
    //! `crop_metadata` column is proven to apply). The handlers themselves need
    //! a full `AppState`; these tests target the exact UPDATE statements the
    //! handlers run, plus their gallery-scoping (the IDOR guard's teeth).
    // The Z1 tests below drive the REAL helpers (`existing_memberships`,
    // `clone_is_shared`, `collapse_by_clone`) rather than a copy of their SQL,
    // which is why this module now imports its parent at all. The older tests
    // here re-type the statement under test — fine for a two-line UPDATE, and
    // exactly the drift this repo has recorded nine times for anything bigger.
    use super::*;
    use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};
    use sqlx::SqlitePool;
    use std::str::FromStr;

    async fn mem_pool() -> SqlitePool {
        // FKs off: we insert bare gallery/item rows without the full users graph.
        let opts = SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();
        pool
    }

    /// Insert a secure gallery owned by `user_id`.
    async fn insert_gallery(pool: &SqlitePool, id: &str, user_id: &str) {
        sqlx::query(
            "INSERT INTO encrypted_galleries (id, user_id, name, password_hash, created_at) \
             VALUES (?, ?, ?, 'x', '2026-07-18T00:00:00Z')",
        )
        .bind(id)
        .bind(user_id)
        .bind(format!("gallery-{id}"))
        .execute(pool)
        .await
        .unwrap();
    }

    /// Insert a membership row into `gallery_id`.
    async fn insert_item(pool: &SqlitePool, item_id: &str, gallery_id: &str) {
        sqlx::query(
            "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at) \
             VALUES (?, ?, ?, '2026-07-18T00:00:00Z')",
        )
        .bind(item_id)
        .bind(gallery_id)
        .bind(format!("blob-{item_id}"))
        .execute(pool)
        .await
        .unwrap();
    }

    /// Insert a membership row with an explicit clone `blob_id` — the shape
    /// multi-album membership produces, where several rows share one clone.
    async fn insert_shared_item(
        pool: &SqlitePool,
        item_id: &str,
        gallery_id: &str,
        blob_id: &str,
        original_blob_id: &str,
        added_at: &str,
    ) {
        sqlx::query(
            "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at, original_blob_id) \
             VALUES (?, ?, ?, ?, ?)",
        )
        .bind(item_id)
        .bind(gallery_id)
        .bind(blob_id)
        .bind(added_at)
        .bind(original_blob_id)
        .execute(pool)
        .await
        .unwrap();
    }

    /// Insert a `photos` row, optionally already encrypted.
    async fn insert_photo(
        pool: &SqlitePool,
        id: &str,
        user_id: &str,
        encrypted_blob_id: Option<&str>,
    ) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, mime_type, created_at, encrypted_blob_id) \
             VALUES (?, ?, ?, 'image/jpeg', '2026-08-01T00:00:00Z', ?)",
        )
        .bind(id)
        .bind(user_id)
        .bind(format!("{id}.jpg"))
        .bind(encrypted_blob_id)
        .execute(pool)
        .await
        .unwrap();
    }

    /// The `blob_id` the secure feeds actually publish for `item_id`, evaluated
    /// through the REAL shared expression and join rather than a copy of them.
    /// Re-typing this is how Z1f stayed invisible: the id a test computes by
    /// hand and the id a client is handed were different values.
    async fn published_blob_id(pool: &SqlitePool, item_id: &str) -> String {
        sqlx::query_scalar::<_, String>(&format!(
            "SELECT {SECURE_ITEM_PUBLISHED_BLOB_ID} \
             FROM encrypted_gallery_items gi {SECURE_ITEM_CLONE_JOIN} \
             WHERE gi.id = ?"
        ))
        .bind(item_id)
        .fetch_one(pool)
        .await
        .unwrap()
    }

    /// Build an aggregate-feed row with only the fields the collapse reads.
    fn feed_row(
        id: &str,
        clone_blob_id: &str,
        gallery_id: &str,
        gallery_name: &str,
        added_at: &str,
    ) -> AllGalleryItemRow {
        AllGalleryItemRow {
            id: id.into(),
            blob_id: clone_blob_id.into(),
            clone_blob_id: clone_blob_id.into(),
            added_at: added_at.into(),
            gallery_id: gallery_id.into(),
            gallery_name: gallery_name.into(),
            encrypted_thumb_blob_id: None,
            width: None,
            height: None,
            media_type: None,
            photo_subtype: None,
            burst_id: None,
            duration_secs: None,
            motion_video_blob_id: None,
            crop_metadata: None,
            taken_at: None,
            filename: None,
        }
    }

    // ── P2: secure feeds sort by the photo's date ───────────────────────────

    /// The ids the feeds would publish, in the REAL order constant.
    async fn feed_order(pool: &SqlitePool, gallery_id: &str) -> Vec<String> {
        sqlx::query_scalar::<_, String>(&format!(
            "SELECT gi.id FROM encrypted_gallery_items gi {SECURE_ITEM_CLONE_JOIN} \
             LEFT JOIN photos op ON op.id = gi.original_blob_id \
             WHERE gi.gallery_id = ? ORDER BY {SECURE_ITEM_ORDER}"
        ))
        .bind(gallery_id)
        .fetch_all(pool)
        .await
        .unwrap()
    }

    #[tokio::test]
    async fn secure_items_sort_by_photo_date_not_by_when_they_were_secured() {
        // The live shape (2026-11-26): a batch secured on 08-07 in the phone's
        // 1970-sorted order. Add order must no longer decide the grid.
        let pool = mem_pool().await;
        insert_gallery(&pool, "g", "u").await;
        for (id, taken, added) in [
            (
                "old",
                "2019-05-01T00:00:00.000Z",
                "2026-08-07T00:00:03.000Z",
            ),
            (
                "new",
                "2025-08-05T00:00:00.000Z",
                "2026-08-07T00:00:01.000Z",
            ),
            (
                "mid",
                "2022-01-01T00:00:00.000Z",
                "2026-08-07T00:00:02.000Z",
            ),
        ] {
            insert_photo(
                &pool,
                &format!("orig-{id}"),
                "u",
                Some(&format!("enc-{id}")),
            )
            .await;
            sqlx::query("UPDATE photos SET taken_at = ? WHERE id = ?")
                .bind(taken)
                .bind(format!("orig-{id}"))
                .execute(&pool)
                .await
                .unwrap();
            insert_shared_item(
                &pool,
                id,
                "g",
                &format!("clone-{id}"),
                &format!("orig-{id}"),
                added,
            )
            .await;
        }
        assert_eq!(feed_order(&pool, "g").await, vec!["new", "mid", "old"]);
    }

    /// O9 in the Secure Gallery: a secure Save Copy keeps its original's date
    /// and is filed last, so under `added_at DESC` a photo secured in between
    /// with the same date sat between them. The base-name tie-break groups the
    /// pair, in both the per-gallery and the aggregate order.
    #[tokio::test]
    async fn a_secure_copy_sorts_next_to_its_original_within_a_date_tie() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "g", "u").await;
        let t = "2019-02-04T23:58:06.000Z";
        for (id, filename, added) in [
            ("orig", "m_shot.jpg", "2026-12-01T00:00:01.000Z"),
            ("between", "f_other.jpg", "2026-12-01T00:00:02.000Z"),
            ("copy", "Copy of m_shot.jpg", "2026-12-01T00:00:03.000Z"),
        ] {
            insert_photo(&pool, id, "u", Some(&format!("enc-{id}"))).await;
            sqlx::query("UPDATE photos SET taken_at = ?, filename = ? WHERE id = ?")
                .bind(t)
                .bind(filename)
                .bind(id)
                .execute(&pool)
                .await
                .unwrap();
            // 'moved' shape: the membership points at the photo's own row.
            insert_shared_item(&pool, &format!("i-{id}"), "g", id, id, added).await;
        }
        assert_eq!(
            feed_order(&pool, "g").await,
            vec!["i-between", "i-copy", "i-orig"]
        );
        let aggregate: Vec<String> = sqlx::query_scalar(&format!(
            "SELECT gi.id FROM encrypted_gallery_items gi \
             JOIN encrypted_galleries g ON g.id = gi.gallery_id \
             {SECURE_ITEM_CLONE_JOIN} \
             LEFT JOIN photos op ON op.id = gi.original_blob_id \
             WHERE g.user_id = 'u' ORDER BY {SECURE_AGGREGATE_ORDER}"
        ))
        .fetch_all(&pool)
        .await
        .unwrap();
        assert_eq!(aggregate, vec!["i-between", "i-copy", "i-orig"]);
    }

    /// The order constants spell the base-name term out (they must be `const`
    /// strings for `format!`); this pins them to the one SQL twin of the rule.
    #[test]
    fn secure_name_order_terms_match_copy_base_name() {
        let squash = |s: &str| s.split_whitespace().collect::<Vec<_>>().join(" ");
        let term = squash(&crate::photos::utils::copy_base_name_sql(
            "COALESCE(p.filename, op.filename, '')",
        ));
        for (name, order) in [
            ("SECURE_ITEM_ORDER", SECURE_ITEM_ORDER),
            ("SECURE_AGGREGATE_ORDER", SECURE_AGGREGATE_ORDER),
        ] {
            assert!(
                squash(order).contains(&format!("{term} ASC")),
                "{name} lost the base-name term: {order}"
            );
        }
    }

    #[tokio::test]
    async fn a_secure_item_with_no_dated_row_falls_back_to_when_it_was_added() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "g", "u").await;
        insert_shared_item(
            &pool,
            "orphan",
            "g",
            "clone-x",
            "gone",
            "2030-01-01T00:00:00.000Z",
        )
        .await;
        insert_photo(&pool, "orig-a", "u", Some("enc-a")).await; // created_at 2026-08-01
        insert_shared_item(
            &pool,
            "dated",
            "g",
            "clone-a",
            "orig-a",
            "2020-01-01T00:00:00.000Z",
        )
        .await;
        assert_eq!(feed_order(&pool, "g").await, vec!["orphan", "dated"]);
    }

    #[tokio::test]
    async fn memberships_of_one_photo_stay_newest_membership_first_for_the_collapse() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "g", "u").await;
        insert_photo(&pool, "orig", "u", Some("enc")).await;
        insert_shared_item(
            &pool,
            "first",
            "g",
            "clone",
            "orig",
            "2026-01-01T00:00:00.000Z",
        )
        .await;
        insert_shared_item(
            &pool,
            "second",
            "g",
            "clone",
            "orig",
            "2026-02-01T00:00:00.000Z",
        )
        .await;
        assert_eq!(feed_order(&pool, "g").await, vec!["second", "first"]);
    }

    // ── Z1: multi-album secure membership ───────────────────────────────────

    #[tokio::test]
    async fn membership_is_found_through_either_id_space() {
        // Android sends the encrypted `blobs` id, web sends the photo id. A
        // second add must recognise the first one's row whichever space it
        // arrives in — the reason SECURE_MEMBERSHIP_MATCH takes two params.
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_shared_item(
            &pool,
            "i1",
            "g1",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;

        let by_photo = existing_memberships(&pool, "u1", "photo-1", "photo-1")
            .await
            .unwrap();
        assert_eq!(by_photo.len(), 1, "photo-id space must match");

        let by_clone = existing_memberships(&pool, "u1", "unrelated", "clone-1")
            .await
            .unwrap();
        assert_eq!(by_clone.len(), 1, "clone/blob-id space must match");

        let neither = existing_memberships(&pool, "u1", "nope", "nope")
            .await
            .unwrap();
        assert!(
            neither.is_empty(),
            "an unsecured photo must match nothing — otherwise the two \
             assertions above pass for any input"
        );
    }

    // ── Z1f: the id the feed publishes must correlate back to the membership ──

    /// The live shape: a **server-side (autoscanned)** photo secured into an
    /// album, whose clone has since been encrypted.
    ///
    /// The clone and the original share **one** `encrypted_blob_id`, which is
    /// not a simplification — it is what the server actually produces.
    /// `encrypt_one_photo` dedups on plaintext content hash and a clone is a
    /// byte-for-byte copy, so the clone is handed the original's existing blob
    /// (`server_migrate_encrypt` names this case in a comment of its own).
    /// Verified end to end by `test_94`, which asserts the published id equals
    /// the original's encrypted blob id.
    ///
    /// That sharing IS the defect: `resolve_canonical_original_id` then has two
    /// rows satisfying its `WHERE` and no `ORDER BY` to choose between them.
    ///
    /// Returns `(item_id, clone_id, published_blob_id)`.
    async fn secured_server_side_photo(pool: &SqlitePool) -> (String, String, String) {
        insert_gallery(pool, "g1", "u1").await;
        insert_photo(pool, "photo-1", "u1", Some("enc-shared-1")).await;
        insert_photo(pool, "clone-1", "u1", Some("enc-shared-1")).await;
        // Server-side adds leave `gi.encrypted_blob_id` NULL — it is only set
        // for client-encrypted uploads, and there it equals `gi.blob_id`.
        insert_shared_item(
            pool,
            "i1",
            "g1",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;

        let published = published_blob_id(pool, "i1").await;
        (String::from("i1"), String::from("clone-1"), published)
    }

    #[tokio::test]
    async fn the_published_id_correlates_whichever_row_resolution_returns() {
        // Z1f, stated as what it actually is: the add must not depend on which
        // of two equally-valid rows SQLite happens to hand back.
        //
        // A client can only push back the id it was given, and for a secured
        // server-side photo that is the SHARED encrypted blob. Resolving it can
        // legitimately yield either the original's photo id or the clone's.
        // Both are asserted, because the handler cannot tell which it got — and
        // the clone arm is the one that used to find nothing, mint a second
        // full clone (double storage, a second decrypt+encrypt of a possibly
        // multi-GB video) and skip the same-album 409.
        let pool = mem_pool().await;
        let (_item, clone_id, published) = secured_server_side_photo(&pool).await;

        // Preconditions. Without these the arms below could pass trivially —
        // and `test_94` missing this bug is precisely what an unasserted
        // precondition looks like.
        assert_ne!(
            published, clone_id,
            "the feed must publish the ENCRYPTED blob, not the clone id — \
             otherwise this re-tests the already-working id space"
        );
        let sharers: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM photos WHERE encrypted_blob_id = ?")
                .bind(&published)
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(
            sharers, 2,
            "the original and the clone must SHARE one encrypted blob — that is \
             what makes resolution ambiguous, and without it there is nothing \
             here to be robust against"
        );

        // Whatever the real resolver returns must work...
        let canonical = resolve_canonical_original_id(&pool, "u1", &published)
            .await
            .unwrap();
        assert_eq!(
            existing_memberships(&pool, "u1", &canonical, &published)
                .await
                .unwrap()
                .len(),
            1,
            "the resolver's actual answer ({canonical}) must correlate"
        );

        // ...and so must the OTHER admissible answer — the arm the old
        // correlation dropped. Both are pinned because row order is not a
        // contract and today's winner is an accident of insertion order.
        for canonical in ["photo-1", "clone-1"] {
            let found = existing_memberships(&pool, "u1", canonical, &published)
                .await
                .unwrap();
            assert_eq!(
                found.len(),
                1,
                "resolving to `{canonical}` must find the membership; finding \
                 none mints a second clone and drops the same-album 409"
            );
            assert_eq!(found[0].blob_id, clone_id, "and must adopt THAT clone");
        }
    }

    #[tokio::test]
    async fn re_adding_a_secured_photo_to_its_own_album_is_still_a_duplicate() {
        // The half of the old one-album invariant Z1 deliberately kept. It is
        // enforced by `add_gallery_item` finding a membership whose gallery_id
        // matches — so a correlation miss silently disables it and the user gets
        // a duplicate tile instead of a 409. Checked for BOTH resolutions.
        let pool = mem_pool().await;
        let (_item, _clone, published) = secured_server_side_photo(&pool).await;

        for canonical in ["photo-1", "clone-1"] {
            let found = existing_memberships(&pool, "u1", canonical, &published)
                .await
                .unwrap();
            assert!(
                found.iter().any(|m| m.gallery_id == "g1"),
                "resolving to `{canonical}`, re-adding to the SAME album must \
                 still be detectable as a duplicate"
            );
        }
    }

    #[tokio::test]
    async fn the_widened_correlation_is_not_a_catch_all() {
        // `gi.blob_id = ?1` widens the match, so guard that it stays keyed on
        // identity: another user's clone and an unrelated photo must still miss.
        // Without this, deleting the WHERE clause outright would satisfy every
        // assertion above.
        let pool = mem_pool().await;
        let (_item, _clone, published) = secured_server_side_photo(&pool).await;

        let other_user = existing_memberships(&pool, "u2", "clone-1", &published)
            .await
            .unwrap();
        assert!(
            other_user.is_empty(),
            "the widened match must stay scoped to the owner"
        );

        let unrelated = existing_memberships(&pool, "u1", "photo-999", "photo-999")
            .await
            .unwrap();
        assert!(
            unrelated.is_empty(),
            "an unsecured photo must still match nothing"
        );
    }

    #[tokio::test]
    async fn membership_lookup_is_scoped_to_the_owner() {
        // Another user's secure album must not make this user's photo look
        // already-secured (and must never donate its clone to an adoption).
        let pool = mem_pool().await;
        insert_gallery(&pool, "theirs", "u2").await;
        insert_shared_item(
            &pool,
            "i1",
            "theirs",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;

        let found = existing_memberships(&pool, "u1", "photo-1", "photo-1")
            .await
            .unwrap();
        assert!(
            found.is_empty(),
            "cross-user membership must not be visible"
        );
    }

    #[tokio::test]
    async fn a_photo_can_hold_memberships_in_several_albums() {
        // The core Z1 property: one clone, N membership rows, all discoverable.
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_gallery(&pool, "g2", "u1").await;
        insert_shared_item(
            &pool,
            "i1",
            "g1",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;
        insert_shared_item(
            &pool,
            "i2",
            "g2",
            "clone-1",
            "photo-1",
            "2026-08-02T00:00:00Z",
        )
        .await;

        let found = existing_memberships(&pool, "u1", "photo-1", "photo-1")
            .await
            .unwrap();
        assert_eq!(found.len(), 2, "the photo is in both albums");
        // Oldest first — `add_gallery_item` adopts `first()`, and adopting the
        // original clone rather than a later one keeps the donor stable.
        assert_eq!(found[0].gallery_id, "g1");
        assert_eq!(found[1].gallery_id, "g2");
        assert!(
            found.iter().all(|m| m.blob_id == "clone-1"),
            "both memberships share ONE clone — a second clone is the storage \
             cost adoption exists to avoid"
        );
    }

    #[tokio::test]
    async fn a_lone_clone_is_not_shared_but_a_sibling_makes_it_shared() {
        // The guard that decides whether remove_gallery_item may destroy bytes.
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_gallery(&pool, "g2", "u1").await;
        insert_shared_item(
            &pool,
            "i1",
            "g1",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;

        assert!(
            !clone_is_shared(&pool, "u1", "clone-1", "i1").await.unwrap(),
            "the only membership must NOT read as shared, or the clone is \
             never reclaimed and every removal leaks its bytes"
        );

        insert_shared_item(
            &pool,
            "i2",
            "g2",
            "clone-1",
            "photo-1",
            "2026-08-02T00:00:00Z",
        )
        .await;

        assert!(
            clone_is_shared(&pool, "u1", "clone-1", "i1").await.unwrap(),
            "a sibling membership must read as shared — this is the arm that \
             stops removal from one album blanking the photo in the other"
        );
        assert!(
            clone_is_shared(&pool, "u1", "clone-1", "i2").await.unwrap(),
            "and it must hold from either side"
        );
    }

    #[tokio::test]
    async fn clone_sharing_ignores_the_row_being_removed() {
        // Without the `id != ?` exclusion the predicate is TRUE for every
        // removal, so the destruction path becomes unreachable and every
        // secure-album removal silently leaks its clone forever.
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_shared_item(
            &pool,
            "i1",
            "g1",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;

        assert!(!clone_is_shared(&pool, "u1", "clone-1", "i1").await.unwrap());
    }

    #[tokio::test]
    async fn clone_sharing_is_scoped_to_the_owner() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "mine", "u1").await;
        insert_gallery(&pool, "theirs", "u2").await;
        insert_shared_item(
            &pool,
            "i1",
            "mine",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;
        insert_shared_item(
            &pool,
            "i2",
            "theirs",
            "clone-1",
            "photo-1",
            "2026-08-02T00:00:00Z",
        )
        .await;

        assert!(
            !clone_is_shared(&pool, "u1", "clone-1", "i1").await.unwrap(),
            "another user's row must not pin this user's clone — clones are \
             never shared across users, so that can only be a bug"
        );
    }

    // ── Z1: the per-album feed answers "which albums is this in" ────────────
    //
    // These drive `memberships_by_clone` itself rather than a copy of its SQL.
    // What hangs off the answer is not a listing detail: it decides whether a
    // removal confirmation may promise the photo becomes visible in the regular
    // gallery, and that promise is false the moment a second album holds it.

    #[tokio::test]
    async fn a_multi_album_photo_names_every_album_it_is_in() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_gallery(&pool, "g2", "u1").await;
        // One clone, two memberships — what an adoption produces.
        insert_shared_item(
            &pool,
            "i1",
            "g1",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;
        insert_shared_item(
            &pool,
            "i2",
            "g2",
            "clone-1",
            "photo-1",
            "2026-08-02T00:00:00Z",
        )
        .await;

        let map = memberships_by_clone(&pool, "u1", "g1").await.unwrap();
        let got = map.get("clone-1").expect("the open album's own clone");

        assert_eq!(
            got,
            &vec![
                ("g1".to_string(), "gallery-g1".to_string()),
                ("g2".to_string(), "gallery-g2".to_string()),
            ],
            "both albums, oldest membership first — the same order and meaning \
             `CollapsedItem::galleries` publishes on the aggregate feed"
        );
    }

    #[tokio::test]
    async fn a_single_album_photo_names_only_itself() {
        // The vacuity guard for the test above, and the arm that carries the
        // user-visible consequence: exactly one membership is what licenses a
        // client to say "this returns to your regular gallery". A query that
        // over-matched would pass the multi-album assertion while making every
        // ordinary removal claim the photo stays secured.
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_gallery(&pool, "g2", "u1").await;
        insert_shared_item(
            &pool,
            "i1",
            "g1",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;
        // A different photo, filed elsewhere. Must not bleed in.
        insert_shared_item(
            &pool,
            "i2",
            "g2",
            "clone-2",
            "photo-2",
            "2026-08-02T00:00:00Z",
        )
        .await;

        let map = memberships_by_clone(&pool, "u1", "g1").await.unwrap();

        assert_eq!(map.get("clone-1").map(Vec::len), Some(1));
        assert!(
            !map.contains_key("clone-2"),
            "a clone the open album does not hold is not this listing's business"
        );
    }

    #[tokio::test]
    async fn membership_naming_is_scoped_to_the_owner() {
        // Clones are never shared across users, so a foreign row on the same
        // blob id can only be a bug — and here it would be a *disclosing* one:
        // the album names in this map are rendered verbatim in a confirmation
        // dialog, so an unscoped query would print a stranger's album name.
        let pool = mem_pool().await;
        insert_gallery(&pool, "mine", "u1").await;
        insert_gallery(&pool, "theirs", "u2").await;
        insert_shared_item(
            &pool,
            "i1",
            "mine",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;
        insert_shared_item(
            &pool,
            "i2",
            "theirs",
            "clone-1",
            "photo-1",
            "2026-08-02T00:00:00Z",
        )
        .await;

        let map = memberships_by_clone(&pool, "u1", "mine").await.unwrap();

        assert_eq!(
            map.get("clone-1"),
            Some(&vec![("mine".to_string(), "gallery-mine".to_string())]),
            "only the owner's albums may be named"
        );
    }

    #[tokio::test]
    async fn move_into_an_album_that_already_holds_the_photo_is_detected() {
        // "At most once per album" is the half of the old invariant that
        // survives; multi-membership is what makes this reachable via move.
        let pool = mem_pool().await;
        insert_gallery(&pool, "src", "u1").await;
        insert_gallery(&pool, "dst", "u1").await;
        insert_shared_item(
            &pool,
            "i1",
            "src",
            "clone-1",
            "photo-1",
            "2026-08-01T00:00:00Z",
        )
        .await;
        insert_shared_item(
            &pool,
            "i2",
            "dst",
            "clone-1",
            "photo-1",
            "2026-08-02T00:00:00Z",
        )
        .await;

        // The exact predicate move_gallery_item runs.
        let already: bool = sqlx::query_scalar(
            "SELECT EXISTS(SELECT 1 FROM encrypted_gallery_items \
             WHERE gallery_id = ? AND blob_id = ? AND id != ?)",
        )
        .bind("dst")
        .bind("clone-1")
        .bind("i1")
        .fetch_one(&pool)
        .await
        .unwrap();
        assert!(already, "moving into dst would duplicate the photo there");

        let fresh: bool = sqlx::query_scalar(
            "SELECT EXISTS(SELECT 1 FROM encrypted_gallery_items \
             WHERE gallery_id = ? AND blob_id = ? AND id != ?)",
        )
        .bind("dst")
        .bind("clone-2")
        .bind("i1")
        .fetch_one(&pool)
        .await
        .unwrap();
        assert!(!fresh, "an unrelated photo must still be movable into dst");
    }

    #[test]
    fn collapse_folds_multi_album_memberships_into_one_tile() {
        // Rows arrive added_at DESC, as the query orders them.
        let rows = vec![
            feed_row("i2", "clone-1", "g2", "Trip", "2026-08-02T00:00:00Z"),
            feed_row("i1", "clone-1", "g1", "Private", "2026-08-01T00:00:00Z"),
        ];
        let out = collapse_by_clone(&rows);

        assert_eq!(out.len(), 1, "one photo in two albums is ONE tile");
        assert_eq!(
            out[0].galleries,
            vec![("g1", "Private"), ("g2", "Trip")],
            "every album the photo is in, oldest membership first"
        );
        assert_eq!(
            out[0].rep.id, "i1",
            "the oldest membership represents the tile, so added_at is when the \
             photo was secured — not when it was filed into a second album"
        );
    }

    #[test]
    fn collapse_keeps_distinct_photos_distinct() {
        // Vacuity guard for the test above: collapsing EVERYTHING to a single
        // tile satisfies `out.len() == 1` while destroying the feed.
        let rows = vec![
            feed_row("i2", "clone-2", "g1", "Private", "2026-08-02T00:00:00Z"),
            feed_row("i1", "clone-1", "g1", "Private", "2026-08-01T00:00:00Z"),
        ];
        let out = collapse_by_clone(&rows);

        assert_eq!(out.len(), 2, "two different photos are two tiles");
        assert_eq!(out[0].rep.id, "i2", "feed order is preserved");
        assert_eq!(out[1].rep.id, "i1");
        assert!(
            out.iter().all(|c| c.galleries.len() == 1),
            "a photo in one album lists exactly one gallery"
        );
    }

    #[test]
    fn collapse_of_a_single_album_feed_changes_nothing() {
        // The no-op property: before anyone uses multi-album membership, this
        // feed must be byte-identical to what it was. If this fails, the
        // collapse is a regression for every existing library.
        let rows = vec![
            feed_row("i3", "clone-3", "g1", "Private", "2026-08-03T00:00:00Z"),
            feed_row("i2", "clone-2", "g1", "Private", "2026-08-02T00:00:00Z"),
            feed_row("i1", "clone-1", "g2", "Trip", "2026-08-01T00:00:00Z"),
        ];
        let out = collapse_by_clone(&rows);

        assert_eq!(out.len(), 3);
        let ids: Vec<&str> = out.iter().map(|c| c.rep.id.as_str()).collect();
        assert_eq!(ids, vec!["i3", "i2", "i1"], "order and count untouched");
    }

    async fn gallery_of(pool: &SqlitePool, item_id: &str) -> Option<String> {
        sqlx::query_scalar("SELECT gallery_id FROM encrypted_gallery_items WHERE id = ?")
            .bind(item_id)
            .fetch_optional(pool)
            .await
            .unwrap()
    }

    #[tokio::test]
    async fn migration_032_adds_crop_metadata_column() {
        // If the column didn't exist this query would error, failing the test.
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_item(&pool, "i1", "g1").await;
        let crop: Option<String> =
            sqlx::query_scalar("SELECT crop_metadata FROM encrypted_gallery_items WHERE id = 'i1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert!(crop.is_none(), "new items start with no crop metadata");
    }

    #[tokio::test]
    async fn move_reassigns_gallery_id() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "src", "u1").await;
        insert_gallery(&pool, "dst", "u1").await;
        insert_item(&pool, "i1", "src").await;

        // The exact statement move_gallery_item runs.
        let res = sqlx::query(
            "UPDATE encrypted_gallery_items SET gallery_id = ? WHERE id = ? AND gallery_id = ?",
        )
        .bind("dst")
        .bind("i1")
        .bind("src")
        .execute(&pool)
        .await
        .unwrap();
        assert_eq!(res.rows_affected(), 1);
        assert_eq!(gallery_of(&pool, "i1").await.as_deref(), Some("dst"));
    }

    #[tokio::test]
    async fn move_is_scoped_to_source_gallery() {
        // A move claiming the wrong source gallery must NOT touch the item — this
        // is what stops a guessed item id in another gallery being moved.
        let pool = mem_pool().await;
        insert_gallery(&pool, "src", "u1").await;
        insert_gallery(&pool, "dst", "u1").await;
        insert_item(&pool, "i1", "src").await;

        let res = sqlx::query(
            "UPDATE encrypted_gallery_items SET gallery_id = ? WHERE id = ? AND gallery_id = ?",
        )
        .bind("dst")
        .bind("i1")
        .bind("wrong-source")
        .execute(&pool)
        .await
        .unwrap();
        assert_eq!(res.rows_affected(), 0, "wrong source must be a no-op");
        assert_eq!(gallery_of(&pool, "i1").await.as_deref(), Some("src"));
    }

    #[tokio::test]
    async fn set_and_clear_crop_metadata() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_item(&pool, "i1", "g1").await;

        let json = r#"{"x":0.1,"y":0.1,"width":0.8,"height":0.8,"rotate":90,"brightness":0}"#;
        let set = sqlx::query(
            "UPDATE encrypted_gallery_items SET crop_metadata = ? WHERE id = ? AND gallery_id = ?",
        )
        .bind(Some(json))
        .bind("i1")
        .bind("g1")
        .execute(&pool)
        .await
        .unwrap();
        assert_eq!(set.rows_affected(), 1);
        let stored: Option<String> =
            sqlx::query_scalar("SELECT crop_metadata FROM encrypted_gallery_items WHERE id = 'i1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(stored.as_deref(), Some(json));

        // Clearing (null) wipes the edit.
        sqlx::query(
            "UPDATE encrypted_gallery_items SET crop_metadata = ? WHERE id = ? AND gallery_id = ?",
        )
        .bind(Option::<String>::None)
        .bind("i1")
        .bind("g1")
        .execute(&pool)
        .await
        .unwrap();
        let cleared: Option<String> =
            sqlx::query_scalar("SELECT crop_metadata FROM encrypted_gallery_items WHERE id = 'i1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert!(cleared.is_none());
    }

    // ── S1: a clone-mode removal destroys only what the clone owns ──────────

    async fn set_thumb(pool: &SqlitePool, photo_id: &str, thumb: &str) {
        sqlx::query("UPDATE photos SET encrypted_thumb_blob_id = ? WHERE id = ?")
            .bind(thumb)
            .bind(photo_id)
            .execute(pool)
            .await
            .unwrap();
    }

    /// The live shape (11,421 / 11,421 rows on 2026-11-30): a phone photo `orig`
    /// (blob `B`, thumb `T`) was byte-copied to clone blob `C`, and the
    /// membership copied the ORIGINAL's thumbnail id onto itself. Un-securing
    /// must delete `C` and keep `T` — before S1 it deleted both, so the photo
    /// came back to the gallery with no thumbnail.
    #[tokio::test]
    async fn removing_a_phone_clone_keeps_the_originals_thumbnail() {
        let pool = mem_pool().await;
        insert_photo(&pool, "orig", "u1", Some("B")).await;
        set_thumb(&pool, "orig", "T").await;

        let plan = clone_destroy_plan(&pool, "u1", "C", Some("C"), Some("T"))
            .await
            .unwrap();
        assert_eq!(plan.blob_ids, vec!["C".to_string()]);
        assert_eq!(plan.kept_blob_ids, vec!["T".to_string()]);
    }

    /// A server-side clone `photos` row whose encryption was deduped onto the
    /// original's blob `E`. Its own thumbnail `T3` and plaintext blob `C` are
    /// the clone's; `E` is the original's bytes and must survive.
    #[tokio::test]
    async fn removing_a_deduped_server_clone_keeps_the_originals_bytes() {
        let pool = mem_pool().await;
        insert_photo(&pool, "orig", "u1", Some("E")).await;
        set_thumb(&pool, "orig", "T2").await;
        insert_photo(&pool, "C", "u1", Some("E")).await;
        set_thumb(&pool, "C", "T3").await;

        let plan = clone_destroy_plan(&pool, "u1", "C", None, None)
            .await
            .unwrap();
        assert_eq!(plan.blob_ids, vec!["C".to_string(), "T3".to_string()]);
        assert_eq!(plan.kept_blob_ids, vec!["E".to_string()]);
    }

    /// Ownership is per user: another user's photo naming the same id (only a
    /// bug could produce one) does not make this user's clone undeletable.
    #[tokio::test]
    async fn another_users_photo_does_not_pin_a_clone_blob() {
        let pool = mem_pool().await;
        insert_photo(&pool, "theirs", "u2", Some("C")).await;

        let plan = clone_destroy_plan(&pool, "u1", "C", Some("C"), None)
            .await
            .unwrap();
        assert_eq!(plan.blob_ids, vec!["C".to_string()]);
        assert!(plan.kept_blob_ids.is_empty());
    }

    // ── S2: moved memberships ───────────────────────────────────────────────

    #[test]
    fn only_an_exact_clone_row_may_destroy_bytes() {
        assert!(removal_destroys_bytes(STORAGE_CLONE));
        assert!(!removal_destroys_bytes(STORAGE_MOVED));
        // Fail closed: anything unrecognised is treated as the original.
        assert!(!removal_destroys_bytes(""));
        assert!(!removal_destroys_bytes("Clone"));
        assert!(!removal_destroys_bytes("copy"));
    }

    /// FKs ON with real `users` rows — the trigger's user-exists clause and the
    /// user-delete cascade are exactly what these tests are about.
    async fn fk_pool() -> SqlitePool {
        let opts = SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(true);
        let pool = SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();
        for u in ["u1", "u2"] {
            sqlx::query(
                "INSERT INTO users (id, username, password_hash, created_at) \
                 VALUES (?, ?, 'x', '2026-01-01T00:00:00Z')",
            )
            .bind(u)
            .bind(format!("name-{u}"))
            .execute(&pool)
            .await
            .unwrap();
        }
        pool
    }

    async fn insert_member(pool: &SqlitePool, item: &str, gallery: &str, photo: &str, mode: &str) {
        sqlx::query(
            "INSERT INTO encrypted_gallery_items \
             (id, gallery_id, blob_id, added_at, original_blob_id, storage_mode) \
             VALUES (?, ?, ?, '2026-11-30T00:00:00Z', ?, ?)",
        )
        .bind(item)
        .bind(gallery)
        .bind(photo)
        .bind(photo)
        .bind(mode)
        .execute(pool)
        .await
        .unwrap();
    }

    async fn delete_photo(pool: &SqlitePool, id: &str) -> Result<u64, sqlx::Error> {
        sqlx::query("DELETE FROM photos WHERE id = ?")
            .bind(id)
            .execute(pool)
            .await
            .map(|r| r.rows_affected())
    }

    #[tokio::test]
    async fn a_moved_original_cannot_be_deleted_behind_the_album() {
        let pool = fk_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_photo(&pool, "p1", "u1", Some("B1")).await;
        insert_member(&pool, "i1", "g1", "p1", STORAGE_MOVED).await;

        let err = delete_photo(&pool, "p1").await.unwrap_err();
        assert!(err.to_string().contains("secure_original"), "{err}");

        // Once the membership is gone the photo is an ordinary photo again.
        sqlx::query("DELETE FROM encrypted_gallery_items WHERE id = 'i1'")
            .execute(&pool)
            .await
            .unwrap();
        assert_eq!(delete_photo(&pool, "p1").await.unwrap(), 1);
    }

    #[tokio::test]
    async fn the_trigger_leaves_legacy_clone_rows_and_other_users_alone() {
        let pool = fk_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_photo(&pool, "orig", "u1", Some("B1")).await;
        insert_member(&pool, "i1", "g1", "orig", STORAGE_CLONE).await;
        // A legacy clone membership's original was never protected by a trigger
        // (the clone held its own bytes) — unchanged.
        assert_eq!(delete_photo(&pool, "orig").await.unwrap(), 1);

        // u2's photo with the same id shape as a u1 moved membership target is
        // not u1's photo.
        insert_photo(&pool, "p2", "u1", Some("B2")).await;
        insert_member(&pool, "i2", "g1", "p2", STORAGE_MOVED).await;
        insert_photo(&pool, "theirs", "u2", Some("B3")).await;
        assert_eq!(delete_photo(&pool, "theirs").await.unwrap(), 1);
    }

    #[tokio::test]
    async fn deleting_a_user_is_not_blocked_by_their_own_secure_albums() {
        let pool = fk_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_photo(&pool, "p1", "u1", Some("B1")).await;
        insert_member(&pool, "i1", "g1", "p1", STORAGE_MOVED).await;

        sqlx::query("DELETE FROM users WHERE id = 'u1'")
            .execute(&pool)
            .await
            .expect("admin delete_user cascades through photos; the trigger must not block it");
        let left: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM photos WHERE user_id = 'u1'")
            .fetch_one(&pool)
            .await
            .unwrap();
        assert_eq!(left, 0);
    }

    /// The trigger's user-exists clause, exercised directly. The cascade test
    /// above passes either way on today's schema (SQLite happens to cascade the
    /// galleries and memberships before `photos`), so it cannot prove the clause;
    /// this does: with the owner row gone, the trigger must stand aside whatever
    /// order a future schema cascades in.
    #[tokio::test]
    async fn the_trigger_stands_aside_once_the_owner_is_gone() {
        let pool = mem_pool().await; // FKs off, no users rows at all
        insert_gallery(&pool, "g1", "u1").await;
        insert_photo(&pool, "p1", "u1", Some("B1")).await;
        insert_member(&pool, "i1", "g1", "p1", STORAGE_MOVED).await;
        assert_eq!(delete_photo(&pool, "p1").await.unwrap(), 1);
    }

    #[tokio::test]
    async fn migration_044_documented_reverse_runs() {
        let pool = fk_pool().await;
        sqlx::query("DROP TRIGGER IF EXISTS trg_secure_moved_original_no_delete")
            .execute(&pool)
            .await
            .unwrap();
        sqlx::query("ALTER TABLE encrypted_gallery_items DROP COLUMN storage_mode")
            .execute(&pool)
            .await
            .unwrap();
        let left: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM sqlite_master WHERE name = 'trg_secure_moved_original_no_delete'",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(left, 0);
        // The pre-044 membership insert still works.
        insert_gallery(&pool, "g1", "u1").await;
        insert_item(&pool, "i1", "g1").await;
    }

    /// A moved row publishes the ORIGINAL's encrypted blob, resolved live
    /// through the photo row — so a later repoint of the photo is followed.
    #[tokio::test]
    async fn a_moved_row_publishes_the_photos_current_blob() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_photo(&pool, "p1", "u1", Some("B1")).await;
        insert_member(&pool, "i1", "g1", "p1", STORAGE_MOVED).await;
        assert_eq!(published_blob_id(&pool, "i1").await, "B1");

        sqlx::query("UPDATE photos SET encrypted_blob_id = 'B1-healed' WHERE id = 'p1'")
            .execute(&pool)
            .await
            .unwrap();
        assert_eq!(published_blob_id(&pool, "i1").await, "B1-healed");

        // Not yet encrypted (server-side file): the photo id itself, which is
        // what a clone row published in the same state.
        insert_photo(&pool, "p2", "u1", None).await;
        insert_member(&pool, "i2", "g1", "p2", STORAGE_MOVED).await;
        assert_eq!(published_blob_id(&pool, "i2").await, "p2");
    }

    #[tokio::test]
    async fn an_adoption_sees_the_donors_storage_mode() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_photo(&pool, "p1", "u1", Some("B1")).await;
        insert_member(&pool, "i1", "g1", "p1", STORAGE_MOVED).await;

        // Android sends the encrypted blob id; it resolves to the photo.
        let orig = resolve_canonical_original_id(&pool, "u1", "B1")
            .await
            .unwrap();
        assert_eq!(orig, "p1");
        let m = existing_memberships(&pool, "u1", &orig, "B1")
            .await
            .unwrap();
        assert_eq!(m.len(), 1);
        assert_eq!(m[0].storage_mode, STORAGE_MOVED);
    }
    // ── N3a: the album list carries each album's cover ──────────────────────

    async fn insert_dated_photo(pool: &SqlitePool, id: &str, taken_at: &str, media_type: &str) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, mime_type, media_type, created_at, taken_at, \
             encrypted_blob_id, encrypted_thumb_blob_id) \
             VALUES (?, 'u1', ?, 'image/gif', ?, '2026-08-01T00:00:00Z', ?, ?, ?)",
        )
        .bind(id)
        .bind(format!("{id}.gif"))
        .bind(media_type)
        .bind(taken_at)
        .bind(format!("enc-{id}"))
        .bind(format!("thumb-{id}"))
        .execute(pool)
        .await
        .unwrap();
    }

    async fn gallery_list(pool: &SqlitePool, user_id: &str) -> Vec<SecureGalleryRecord> {
        sqlx::query_as::<_, SecureGalleryRecord>(&secure_gallery_list_sql())
            .bind(user_id)
            .fetch_all(pool)
            .await
            .unwrap()
    }

    #[tokio::test]
    async fn the_album_list_publishes_each_albums_first_feed_item_as_its_cover() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_gallery(&pool, "empty", "u1").await;
        insert_gallery(&pool, "theirs", "u2").await;
        // Added newest-first on purpose: the cover must follow the photo's date
        // (the feed order), not insertion or membership order.
        insert_dated_photo(&pool, "old", "2019-01-01T00:00:00Z", "photo").await;
        insert_dated_photo(&pool, "new", "2025-06-01T00:00:00Z", "gif").await;
        insert_member(&pool, "i-new", "g1", "new", STORAGE_MOVED).await;
        insert_member(&pool, "i-old", "g1", "old", STORAGE_MOVED).await;
        insert_member(&pool, "i-theirs", "theirs", "old", STORAGE_MOVED).await;

        let list = gallery_list(&pool, "u1").await;
        assert_eq!(list.len(), 2, "only u1's albums");
        let g1 = list.iter().find(|g| g.id == "g1").unwrap();
        assert_eq!(g1.item_count, 2);
        // A moved row publishes the ORIGINAL's encrypted blob and thumbnail.
        assert_eq!(g1.cover_blob_id.as_deref(), Some("enc-new"));
        assert_eq!(g1.cover_thumb_blob_id.as_deref(), Some("thumb-new"));
        assert_eq!(g1.cover_media_type.as_deref(), Some("gif"));
        // And it is exactly the album's first tile.
        assert_eq!(feed_order(&pool, "g1").await[0], "i-new");
        assert_eq!(published_blob_id(&pool, "i-new").await, "enc-new");

        let empty = list.iter().find(|g| g.id == "empty").unwrap();
        assert_eq!(empty.item_count, 0);
        assert!(empty.cover_blob_id.is_none() && empty.cover_thumb_blob_id.is_none());
    }

    #[tokio::test]
    async fn an_album_cover_carries_the_items_own_crop_not_the_originals() {
        let pool = mem_pool().await;
        insert_gallery(&pool, "g1", "u1").await;
        insert_dated_photo(&pool, "p", "2025-06-01T00:00:00Z", "photo").await;
        insert_member(&pool, "i", "g1", "p", STORAGE_MOVED).await;
        sqlx::query(
            "UPDATE encrypted_gallery_items SET crop_metadata = '{\"rotate\":90}' WHERE id = 'i'",
        )
        .execute(&pool)
        .await
        .unwrap();
        let list = gallery_list(&pool, "u1").await;
        assert_eq!(
            list[0].cover_crop_metadata.as_deref(),
            Some("{\"rotate\":90}")
        );
    }

    // ── Q4: rename + chosen cover ───────────────────────────────────────────

    fn req(name: Option<&str>, cover: Option<Option<&str>>) -> UpdateSecureGalleryRequest {
        UpdateSecureGalleryRequest {
            name: name.map(str::to_string),
            cover_item_id: cover.map(|c| c.map(str::to_string)),
        }
    }

    /// g1 (u1) holds an old and a new photo — feed order puts "i-new" first.
    async fn two_photo_album(pool: &SqlitePool) {
        insert_gallery(pool, "g1", "u1").await;
        insert_dated_photo(pool, "old", "2019-01-01T00:00:00Z", "photo").await;
        insert_dated_photo(pool, "new", "2025-06-01T00:00:00Z", "photo").await;
        insert_member(pool, "i-new", "g1", "new", STORAGE_MOVED).await;
        insert_member(pool, "i-old", "g1", "old", STORAGE_MOVED).await;
    }

    async fn cover_of(pool: &SqlitePool, gallery: &str) -> Option<String> {
        gallery_list(pool, "u1")
            .await
            .into_iter()
            .find(|g| g.id == gallery)
            .unwrap()
            .cover_blob_id
    }

    #[tokio::test]
    async fn a_chosen_cover_is_published_until_it_leaves_the_album() {
        let pool = mem_pool().await;
        two_photo_album(&pool).await;
        assert_eq!(cover_of(&pool, "g1").await.as_deref(), Some("enc-new"));

        update_secure_gallery(&pool, "u1", "g1", req(None, Some(Some("i-old"))))
            .await
            .unwrap();
        assert_eq!(cover_of(&pool, "g1").await.as_deref(), Some("enc-old"));
        // The feed itself is untouched: the cover is a list concern only.
        assert_eq!(feed_order(&pool, "g1").await[0], "i-new");

        // Removing the cover's row falls back to the first item — no dangling
        // cover, and nothing blocked the removal.
        sqlx::query("DELETE FROM encrypted_gallery_items WHERE id = 'i-old'")
            .execute(&pool)
            .await
            .unwrap();
        assert_eq!(cover_of(&pool, "g1").await.as_deref(), Some("enc-new"));
    }

    #[tokio::test]
    async fn null_cover_goes_back_to_the_first_item_and_absent_leaves_it() {
        let pool = mem_pool().await;
        two_photo_album(&pool).await;
        update_secure_gallery(&pool, "u1", "g1", req(None, Some(Some("i-old"))))
            .await
            .unwrap();
        // A rename alone keeps the chosen cover.
        let u = update_secure_gallery(&pool, "u1", "g1", req(Some("  Trip  "), None))
            .await
            .unwrap();
        assert_eq!(u.cover_item_id, None);
        assert_eq!(cover_of(&pool, "g1").await.as_deref(), Some("enc-old"));
        let list = gallery_list(&pool, "u1").await;
        assert_eq!(list[0].name, u.name.unwrap(), "stored name = returned name");

        update_secure_gallery(&pool, "u1", "g1", req(None, Some(None)))
            .await
            .unwrap();
        assert_eq!(cover_of(&pool, "g1").await.as_deref(), Some("enc-new"));
    }

    #[tokio::test]
    async fn a_cover_from_another_album_is_refused_and_nothing_changes() {
        let pool = mem_pool().await;
        two_photo_album(&pool).await;
        insert_gallery(&pool, "g2", "u1").await;
        insert_member(&pool, "i-g2", "g2", "old", STORAGE_MOVED).await;

        let err = update_secure_gallery(&pool, "u1", "g1", req(Some("New"), Some(Some("i-g2"))))
            .await
            .unwrap_err();
        assert!(matches!(err, AppError::BadRequest(_)), "{err:?}");
        let list = gallery_list(&pool, "u1").await;
        let g1 = list.iter().find(|g| g.id == "g1").unwrap();
        assert_eq!(g1.name, "gallery-g1", "a refused request renames nothing");
        assert_eq!(g1.cover_blob_id.as_deref(), Some("enc-new"));
    }

    #[tokio::test]
    async fn another_users_album_the_library_and_an_empty_request_are_refused() {
        let pool = mem_pool().await;
        two_photo_album(&pool).await;
        let err = update_secure_gallery(&pool, "u2", "g1", req(Some("Mine"), None))
            .await
            .unwrap_err();
        assert!(matches!(err, AppError::NotFound), "{err:?}");

        let lib = ensure_library(&pool, "u1").await.unwrap();
        let err = update_secure_gallery(&pool, "u1", &lib, req(Some("Renamed"), None))
            .await
            .unwrap_err();
        assert!(matches!(err, AppError::Conflict(_)), "{err:?}");

        let err = update_secure_gallery(&pool, "u1", "g1", req(None, None))
            .await
            .unwrap_err();
        assert!(matches!(err, AppError::BadRequest(_)), "{err:?}");

        let err = update_secure_gallery(&pool, "u1", "g1", req(Some("   "), None))
            .await
            .unwrap_err();
        assert!(
            matches!(err, AppError::BadRequest(_)),
            "blank name: {err:?}"
        );

        let names: Vec<String> = gallery_list(&pool, "u1")
            .await
            .into_iter()
            .map(|g| g.name)
            .collect();
        assert!(names.contains(&"gallery-g1".to_string()), "{names:?}");
    }

    #[test]
    fn the_patch_body_tells_null_from_absent() {
        let r: UpdateSecureGalleryRequest =
            serde_json::from_str(r#"{"cover_item_id":null}"#).unwrap();
        assert_eq!(r.cover_item_id, Some(None));
        let r: UpdateSecureGalleryRequest = serde_json::from_str(r#"{"name":"x"}"#).unwrap();
        assert_eq!(r.cover_item_id, None);
        let r: UpdateSecureGalleryRequest =
            serde_json::from_str(r#"{"cover_item_id":"i"}"#).unwrap();
        assert_eq!(r.cover_item_id, Some(Some("i".into())));
    }

    #[tokio::test]
    async fn migration_053_documented_reverse_runs() {
        let pool = fk_pool().await;
        sqlx::query("ALTER TABLE encrypted_galleries DROP COLUMN cover_item_id")
            .execute(&pool)
            .await
            .unwrap();
        // The pre-053 album insert still works.
        insert_gallery(&pool, "g1", "u1").await;
    }
}

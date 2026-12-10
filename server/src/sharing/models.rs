//! DTOs for the shared albums feature.

use serde::{Deserialize, Serialize};

/// Shared album with extra metadata for listing.
#[derive(Debug, Serialize)]
pub struct SharedAlbumInfo {
    pub id: String,
    pub name: String,
    pub owner_username: String,
    pub is_owner: bool,
    pub photo_count: i64,
    pub member_count: i64,
    /// The album's first photo in grid order (`null` when nothing is
    /// viewable) — `/api/photos/{cover_photo_ref}/thumb`.
    pub cover_photo_ref: Option<String>,
    pub created_at: String,
}

/// A member of a shared album.
#[derive(Debug, Serialize, sqlx::FromRow)]
pub struct SharedAlbumMember {
    pub id: String,
    pub user_id: String,
    pub username: String,
    pub added_at: String,
}

/// A photo in a shared album, with what a client needs to lay out a grid and
/// open a viewer. Only photos the caller can actually fetch are listed (see
/// `sharing::access::visible_in_album`).
#[derive(Debug, Serialize, sqlx::FromRow)]
pub struct SharedAlbumPhoto {
    /// The album entry id (what `DELETE .../photos/{id}` takes).
    pub id: String,
    /// The photo id — `/api/photos/{photo_ref}/file|thumb|web`.
    pub photo_ref: String,
    pub ref_type: String,
    pub added_at: String,
    pub added_by_user_id: Option<String>,
    pub added_by_username: Option<String>,
    pub owner_user_id: String,
    pub filename: String,
    pub mime_type: String,
    pub media_type: String,
    pub width: i64,
    pub height: i64,
    pub taken_at: Option<String>,
    pub created_at: String,
    pub duration_secs: Option<f64>,
    pub photo_subtype: Option<String>,
    pub crop_metadata: Option<String>,
    /// The caller owns the album or added this photo (owner rule, Q12).
    #[sqlx(skip)]
    pub can_remove: bool,
}

// ── Request types ──────────────────────────────────────────────────────────

/// Request body for `POST /api/sharing/albums`.
#[derive(Debug, Deserialize)]
pub struct CreateSharedAlbumRequest {
    pub name: String,
}

/// Request body for `POST /api/sharing/albums/:id/members`.
#[derive(Debug, Deserialize)]
pub struct AddMemberRequest {
    pub user_id: String,
}

#[derive(Debug, Deserialize)]
pub struct AddPhotoRequest {
    pub photo_ref: String,
    /// "photo" (photos table) or "blob" (blobs table)
    #[serde(default = "default_ref_type")]
    pub ref_type: String,
}

/// Request body for `POST /api/sharing/albums/:id/photos/batch` (Q12b).
#[derive(Debug, Deserialize)]
pub struct AddPhotosBatchRequest {
    /// The caller's own photo ids (`photos.id`).
    pub photo_refs: Vec<String>,
}

/// One ref the batch did not add, and why.
#[derive(Debug, Serialize)]
pub struct BatchRefusal {
    pub photo_ref: String,
    /// `not_owned` (missing or someone else's — one answer) or `secure`.
    pub reason: &'static str,
}

/// Response of the batch add.
#[derive(Debug, Serialize)]
pub struct AddPhotosBatchResponse {
    pub added: usize,
    /// Already in the album. A ref named twice in the request counts once.
    pub already: usize,
    pub refused: Vec<BatchRefusal>,
}

fn default_ref_type() -> String {
    "photo".to_string()
}

/**
 * Shared album DTOs — album CRUD, member management, and photo
 * add/remove payloads for multi-user album sharing.
 */
package com.simplephotos.data.remote.dto

import com.google.gson.annotations.SerializedName

// ── Shared Albums ────────────────────────────────────────────────────────────

/** Response item from `GET /api/sharing/albums`. */
data class SharedAlbumInfo(
    val id: String,
    val name: String,
    @SerializedName("owner_username") val ownerUsername: String,
    @SerializedName("is_owner") val isOwner: Boolean,
    @SerializedName("photo_count") val photoCount: Long,
    @SerializedName("member_count") val memberCount: Long,
    /** First photo in grid order, null when the album shows nothing (Q12b). */
    @SerializedName("cover_photo_ref") val coverPhotoRef: String? = null,
    @SerializedName("created_at") val createdAt: String,
)

/** Response from `POST /api/sharing/albums`. */
data class CreateSharedAlbumResponse(
    val id: String,
    val name: String,
    @SerializedName("created_at") val createdAt: String,
)

/** Request body for `POST /api/sharing/albums`. */
data class CreateSharedAlbumRequest(
    val name: String,
)

// ── Members ──────────────────────────────────────────────────────────────────

/** Response item from `GET /api/sharing/albums/{id}/members`. */
data class SharedAlbumMember(
    val id: String,
    @SerializedName("user_id") val userId: String,
    val username: String,
    @SerializedName("added_at") val addedAt: String,
)

/** Request body for `POST /api/sharing/albums/{id}/members`. */
data class AddMemberRequest(
    @SerializedName("user_id") val userId: String,
)

/** Response from `POST /api/sharing/albums/{id}/members`. */
data class AddMemberResponse(
    @SerializedName("member_id") val memberId: String,
    @SerializedName("user_id") val userId: String,
)

// ── Photos ───────────────────────────────────────────────────────────────────

/**
 * Response item from `GET /api/sharing/albums/{id}/photos` — only photos the
 * caller can fetch, in grid order (date taken, newest first). Media comes from
 * `/api/photos/{photoRef}/file|thumb`, served to the owner AND every member.
 * Nullable where Gson may leave a field null (it ignores Kotlin defaults).
 */
data class SharedAlbumPhoto(
    /** Album entry id — what removal takes. */
    val id: String,
    /** Server photo id. */
    @SerializedName("photo_ref") val photoRef: String,
    @SerializedName("ref_type") val refType: String,
    @SerializedName("added_at") val addedAt: String,
    @SerializedName("added_by_user_id") val addedByUserId: String? = null,
    @SerializedName("added_by_username") val addedByUsername: String? = null,
    @SerializedName("owner_user_id") val ownerUserId: String? = null,
    val filename: String? = null,
    @SerializedName("mime_type") val mimeType: String? = null,
    @SerializedName("media_type") val mediaType: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    @SerializedName("taken_at") val takenAt: String? = null,
    @SerializedName("created_at") val createdAt: String? = null,
    @SerializedName("duration_secs") val durationSecs: Double? = null,
    @SerializedName("photo_subtype") val photoSubtype: String? = null,
    @SerializedName("crop_metadata") val cropMetadata: String? = null,
    /** The caller owns the album or added this photo. */
    @SerializedName("can_remove") val canRemove: Boolean = false,
)

/** Request body for `POST /api/sharing/albums/{id}/photos`. */
data class AddSharedPhotoRequest(
    @SerializedName("photo_ref") val photoRef: String,
    @SerializedName("ref_type") val refType: String = "photo",
)

/** Response from `POST /api/sharing/albums/{id}/photos`. */
data class AddSharedPhotoResponse(
    @SerializedName("photo_id") val photoId: String,
)

/** Request body for `POST /api/sharing/albums/{id}/photos/batch` (1..=500 refs). */
data class AddSharedPhotosBatchRequest(
    @SerializedName("photo_refs") val photoRefs: List<String>,
)

/** One ref the batch add did not take: `not_owned` (missing or someone else's) or `secure`. */
data class SharedBatchRefusal(
    @SerializedName("photo_ref") val photoRef: String,
    val reason: String,
)

/** Response from `POST /api/sharing/albums/{id}/photos/batch`. */
data class SharedBatchResult(
    val added: Int,
    val already: Int,
    val refused: List<SharedBatchRefusal> = emptyList(),
)

// ── User picker ──────────────────────────────────────────────────────────────

/** Response item from `GET /api/sharing/users`. */
data class ShareableUser(
    val id: String,
    val username: String,
)

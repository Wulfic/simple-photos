/**
 * Secure gallery DTOs — create, unlock, list items, and manage
 * password-protected photo galleries.
 */
package com.simplephotos.data.remote.dto

import com.google.gson.annotations.SerializedName

// ── Secure Galleries ─────────────────────────────────────────────────────────

data class SecureGallery(
    val id: String,
    val name: String,
    @SerializedName("created_at") val createdAt: String,
    @SerializedName("item_count") val itemCount: Int,
    /** `library` = the Secure Gallery (L1, server migr 048); `album` or null = a custom album. */
    val kind: String? = null,
    /** The album's first feed item (N3a); null for an empty album or an older server. */
    @SerializedName("cover_blob_id") val coverBlobId: String? = null,
    @SerializedName("cover_thumb_blob_id") val coverThumbBlobId: String? = null,
)

/** The user's Secure Gallery — every secured photo lives here (L1). */
val SecureGallery.isLibrary: Boolean get() = kind == "library"

data class SecureGalleryListResponse(
    val galleries: List<SecureGallery>
)

/**
 * `PATCH /api/galleries/secure/{id}` (Q4). Gson omits nulls (no
 * `serializeNulls()`), so an unset field is left unchanged by the server — a
 * rename never touches the cover and vice versa.
 */
data class SecureGalleryUpdateRequest(
    val name: String? = null,
    @SerializedName("cover_item_id") val coverItemId: String? = null,
)

data class SecureGalleryCreateRequest(
    val name: String
)

data class SecureGalleryCreateResponse(
    @SerializedName("gallery_id") val galleryId: String,
    val name: String
)

data class SecureGalleryUnlockRequest(
    val password: String
)

data class SecureGalleryUnlockResponse(
    @SerializedName("gallery_token") val galleryToken: String,
    @SerializedName("expires_in") val expiresIn: Int
)

/**
 * One secure album a secure item is filed in (Z1).
 *
 * A photo may live in several secure albums at once, sharing a single encrypted
 * clone, so "which album" became a real question — and so did "what does
 * removing it from THIS one actually do". Both secure feeds publish the full
 * membership list under the same field name, in the same oldest-first order,
 * with the same meaning; see `AlbumRemoval.otherSecureAlbumCount` for the one
 * misreading that turns it back into the bug it exists to fix.
 */
data class SecureGalleryRef(
    val id: String,
    val name: String
)

data class SecureGalleryItem(
    val id: String,
    @SerializedName("blob_id") val blobId: String,
    @SerializedName("added_at") val addedAt: String,
    /** The photo's date — what both secure feeds are ordered by, newest first (TODO §4c P2). */
    @SerializedName("taken_at") val takenAt: String? = null,
    /** The photo's name, for the Name sort (N9). Null on an older server. */
    val filename: String? = null,
    // Owning album — present on both the per-gallery and aggregate responses.
    // Needed to route a "remove" from a smart view to the real album; null only
    // on responses from older servers.
    @SerializedName("gallery_id") val galleryId: String? = null,
    // EVERY secure album this photo is in (Z1), oldest membership first —
    // including the owning one, which is what makes "how many OTHERS" answerable
    // and its absence detectable.
    //
    // Null (older server, or a renamed wire key Gson silently left at its
    // default) and empty both mean UNKNOWN, never "no other album": the server's
    // own comment says a miss is unreachable by construction, so an empty array
    // can only mean the feed did not publish memberships at all. The removal
    // prompt refuses rather than guesses — reading it as 0 is precisely how a
    // client comes to promise a photo returns to the regular gallery when it
    // would stay secured.
    val galleries: List<SecureGalleryRef>? = null,
    // Only set by the aggregate /galleries/secure/items feed (smart-album header).
    @SerializedName("gallery_name") val galleryName: String? = null,
    @SerializedName("encrypted_thumb_blob_id") val encryptedThumbBlobId: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    @SerializedName("media_type") val mediaType: String? = null,
    // Subtype-aware fields (mirrors the main gallery) so the secure viewer can
    // play videos, pan panoramas/360, play motion (LIVE) photos, and collapse
    // bursts. Sourced from the original photo server-side; see list_gallery_items.
    @SerializedName("photo_subtype") val photoSubtype: String? = null,
    @SerializedName("burst_id") val burstId: String? = null,
    @SerializedName("duration_secs") val durationSecs: Float? = null,
    @SerializedName("motion_video_blob_id") val motionVideoBlobId: String? = null,
    // Non-destructive crop/edit JSON stored on the secure item itself (#31),
    // same shape as a regular photo's crop_metadata. Applied at display time in
    // the tile + viewer; null = no edits.
    @SerializedName("crop_metadata") val cropMetadata: String? = null,
    // The #49 resolution ladder of the video this item hides, highest first.
    // Carried here for the same reason photoSubtype is: secured photos are
    // excluded from main-gallery sync, so the Room row the regular viewer reads
    // its ladder from never exists for them.
    //
    // Only a video secured AFTER its rungs were generated has one — generation
    // is gated on gallery eligibility, so securing first means no picker ever.
    // Null (pre-#49 server) and empty (no rungs) both collapse to "draw no
    // picker" via toDomain(), which is the same contract PhotoDto uses.
    val renditions: List<RenditionDto>? = null
)

data class SecureGalleryItemsResponse(
    val items: List<SecureGalleryItem>
)

data class SecureGalleryAddItemRequest(
    @SerializedName("blob_id") val blobId: String
)

data class SecureGalleryAddItemResponse(
    @SerializedName("item_id") val itemId: String
)

data class SecureBlobIdsResponse(
    @SerializedName("blob_ids") val blobIds: List<String>
)

/** Persist (or clear, with null) a secure item's crop/edit metadata (#31). */
data class SecureGallerySetCropRequest(
    @SerializedName("crop_metadata") val cropMetadata: String?
)

/**
 * A secure Save Copy (V5): the server renders the edits in and files the copy
 * in the Secure Gallery + every secure album holding the original.
 */
data class SecureGalleryDuplicateRequest(
    @SerializedName("crop_metadata") val cropMetadata: String?
)

data class SecureGalleryDuplicateResponse(
    @SerializedName("photo_id") val photoId: String,
    @SerializedName("item_id") val itemId: String,
    @SerializedName("blob_id") val blobId: String,
    val galleries: List<SecureGalleryDuplicateMembership> = emptyList(),
)

data class SecureGalleryDuplicateMembership(
    @SerializedName("gallery_id") val galleryId: String,
    @SerializedName("item_id") val itemId: String,
)

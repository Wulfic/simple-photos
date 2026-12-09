/**
 * Repository for shared album operations, wrapping the server sharing endpoints.
 */
package com.simplephotos.data.repository

import android.util.Log
import com.simplephotos.data.local.AppDatabase
import com.simplephotos.data.remote.ApiService
import com.simplephotos.data.remote.dto.*
import com.simplephotos.data.sharing.SHARED_BATCH_MAX
import com.simplephotos.data.sharing.SharedAddTotals
import com.simplephotos.data.sharing.resolveShareRefs
import com.simplephotos.data.sharing.sendInChunks
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Repository for shared album operations.
 *
 * Thin wrapper around the `/api/sharing/` Retrofit endpoints.
 * All methods are suspend-only (no local caching) — shared albums
 * are always fetched live from the server. The DELETE routes answer a
 * `Response`, which Retrofit does NOT throw on: [requireOk] turns a refused
 * removal (403 / 404) into an exception instead of a silent "done".
 */
@Singleton
class SharingRepository @Inject constructor(
    private val api: ApiService,
    private val db: AppDatabase,
) {
    private companion object {
        const val TAG = "SharingRepository"
        /** Below SQLite's bound-parameter limit on older devices (999). */
        const val ID_LOOKUP_CHUNK = 900
    }

    private fun requireOk(r: retrofit2.Response<Unit>, what: String) {
        if (r.isSuccessful) return
        val body = try {
            r.errorBody()?.string()?.take(200)
        } catch (e: java.io.IOException) {
            Log.w(TAG, "$what: reading the error body failed", e)
            null
        }
        Log.e(TAG, "$what refused: HTTP ${r.code()} $body")
        throw java.io.IOException("$what failed (HTTP ${r.code()})")
    }

    // ── Albums ───────────────────────────────────────────────────────────

    /** List all shared albums the current user owns or is a member of. */
    suspend fun listAlbums(): List<SharedAlbumInfo> = api.listSharedAlbums()

    /** Create a new shared album. Returns the created album's info. */
    suspend fun createAlbum(name: String): CreateSharedAlbumResponse =
        api.createSharedAlbum(CreateSharedAlbumRequest(name))

    /** Delete a shared album (owner only). */
    suspend fun deleteAlbum(albumId: String) =
        requireOk(api.deleteSharedAlbum(albumId), "Delete shared album $albumId")

    // ── Members ──────────────────────────────────────────────────────────

    /** List members of a shared album. */
    suspend fun listMembers(albumId: String): List<SharedAlbumMember> =
        api.listSharedAlbumMembers(albumId)

    /** Add a user to a shared album (owner only). */
    suspend fun addMember(albumId: String, userId: String): AddMemberResponse =
        api.addSharedAlbumMember(albumId, AddMemberRequest(userId))

    /**
     * Remove a member (album owner), or leave the album (a member passing their
     * own user id). A departed member's photos are hidden, not deleted.
     */
    suspend fun removeMember(albumId: String, userId: String) =
        requireOk(api.removeSharedAlbumMember(albumId, userId), "Remove member $userId from $albumId")

    // ── Photos ───────────────────────────────────────────────────────────

    /** List photos in a shared album. */
    suspend fun listPhotos(albumId: String): List<SharedAlbumPhoto> =
        api.listSharedAlbumPhotos(albumId)

    /**
     * Add the caller's own library photos ([localIds] = local rows, already
     * burst-expanded) to a shared album: rows → server photo ids → batch calls of
     * at most [SHARED_BATCH_MAX]. Items with no server id (not backed up yet) are
     * counted in [SharedAddTotals.unshareable], never sent. A failed chunk throws
     * [com.simplephotos.data.sharing.SharedAddException] with what landed first.
     */
    suspend fun addLocalPhotos(albumId: String, localIds: List<String>): SharedAddTotals {
        val byId = HashMap<String, String?>()
        for (chunk in localIds.distinct().chunked(ID_LOOKUP_CHUNK)) {
            for (row in db.photoDao().getByIds(chunk)) byId[row.localId] = row.serverPhotoId
        }
        val (refs, unshareable) = resolveShareRefs(localIds.distinct().map { byId[it] })
        Log.i(TAG, "addLocalPhotos: album=$albumId selected=${localIds.size} refs=${refs.size} unshareable=$unshareable")
        val totals = sendInChunks(refs, unshareable, SHARED_BATCH_MAX) { chunk ->
            api.addSharedAlbumPhotosBatch(albumId, AddSharedPhotosBatchRequest(chunk))
        }
        Log.i(TAG, "addLocalPhotos: album=$albumId $totals")
        return totals
    }

    /** Remove a photo (album entry id) — album owner, or whoever added it. */
    suspend fun removePhoto(albumId: String, entryId: String) =
        requireOk(api.removeSharedAlbumPhoto(albumId, entryId), "Remove $entryId from shared album $albumId")

    // ── User picker ──────────────────────────────────────────────────────

    /** List all users on this server (for member picker UI). */
    suspend fun listUsersForSharing(): List<ShareableUser> =
        api.listUsersForSharing()
}

package com.simplephotos.data.album

import com.simplephotos.data.local.dao.PhotoDao
import com.simplephotos.data.local.entities.AlbumEntity
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.repository.SQLITE_VARIABLE_CHUNK

/**
 * Regular-album membership across clients (O9).
 *
 * A manifest names its members by id, and the clients disagree on which: this
 * app writes the photo's encrypted blob id ([PhotoEntity.serverBlobId]), web
 * writes its IDB key — the server photo id ([PhotoEntity.serverPhotoId]) for a
 * synced row. On the live server the two never coincide, so a photo added on
 * one client was missing from the album on the other.
 *
 * Readers accept either id, removal drops both, and adding never lists a photo
 * a second time under its other id. What this app WRITES is unchanged (the blob
 * id), so no manifest has to be rewritten. Web mirrors this rule in
 * `gallery/albumMembership.ts`.
 */

/** Every id a manifest may name this photo by. Empty for a never-uploaded row. */
fun PhotoEntity.albumKeys(): List<String> = listOfNotNull(serverBlobId, serverPhotoId).distinct()

/** Mirror photos by every id a manifest may use for them; one lookup per album. */
class AlbumMemberIndex(mirror: List<PhotoEntity>) {
    private val byKey = HashMap<String, PhotoEntity>(mirror.size * 2)

    init {
        for (p in mirror) for (k in p.albumKeys()) byKey.putIfAbsent(k, p)
    }

    /** The photos [manifestIds] name, in manifest order, each once. */
    fun members(manifestIds: List<String>): List<PhotoEntity> =
        manifestIds.mapNotNull { byKey[it] }.distinctBy { it.localId }
}

/** Every local photo a manifest names, by either id. Chunked for SQLite's variable cap. */
suspend fun PhotoDao.byManifestIds(ids: List<String>): List<PhotoEntity> =
    ids.chunked(SQLITE_VARIABLE_CHUNK)
        .flatMap { getByServerBlobIds(it) + getByServerPhotoIds(it) }
        .distinctBy { it.localId }

/** [current] after adding [photos]: new members by blob id, none listed twice. */
fun membershipAfterAdd(current: List<String>, photos: List<PhotoEntity>): List<String> {
    val present = current.toHashSet()
    val added = photos
        .filter { p -> p.albumKeys().none { it in present } }
        .mapNotNull { it.serverBlobId }
    return (current + added).distinct()
}

/** [current] without any id of [photos]. */
fun membershipAfterRemove(current: List<String>, photos: List<PhotoEntity>): List<String> {
    if (photos.isEmpty()) return current
    val drop = photos.flatMap { it.albumKeys() }.toHashSet()
    return current.filter { it !in drop }
}

/**
 * The album's cover among its [visibleMembers] (Q4): the chosen one
 * ([coverLocalId]) while it is still a visible member, else the first — what
 * every album list showed before a cover could be chosen. Web mirrors this in
 * `gallery/albumCover.ts`.
 */
fun albumCover(visibleMembers: List<PhotoEntity>, coverLocalId: String?): PhotoEntity? =
    visibleMembers.firstOrNull { it.localId == coverLocalId } ?: visibleMembers.firstOrNull()

/**
 * The id to write as the manifest's `cover_photo_blob_id` for [photo]: the one
 * [members] already lists it by (a web-made manifest names it by photo id, O9),
 * else its blob id. Web only shows a cover that appears in the member list
 * verbatim, so writing the other id would silently lose the choice there.
 */
fun coverManifestId(photo: PhotoEntity, members: List<String>): String? =
    photo.albumKeys().firstOrNull { it in members } ?: photo.serverBlobId

/**
 * The albums whose manifest names [photo] under either id — where a Save Copy
 * of it must also go (O9; owner 12-07: "a copy joins every album holding the
 * original", the rule the Secure Gallery already follows). Sorted by name so
 * the order of uploads and of any error message is stable.
 */
fun albumsHolding(albums: List<AlbumEntity>, photo: PhotoEntity): List<AlbumEntity> {
    val keys = photo.albumKeys().toHashSet()
    if (keys.isEmpty()) return emptyList()
    return albums.filter { a -> a.photoBlobIds.any { it in keys } }.sortedBy { it.name }
}

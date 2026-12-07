/**
 * Room DAO for photo CRUD operations, reactive queries, and sync-status management.
 */
package com.simplephotos.data.local.dao

import androidx.room.*
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.local.entities.SyncStatus
import kotlinx.coroutines.flow.Flow

/** Room DAO for [PhotoEntity] CRUD, reactive queries, and sync-status management. */
@Dao
interface PhotoDao {
    /**
     * Every row a library surface may draw (grid, viewer pager, album grids and
     * counts, smart albums, the secure-add picker) — NOT the whole table; batch
     * work uses [getAllPhotosSnapshot].
     *
     * A device row (a `localPath`, no server ids) is drawn only once the backup
     * triage has cleared it: it carries a `photoHash` (written only after the
     * server said it does NOT hold that content) and no SYNCED row holds the same
     * hash. Before this, a re-login drew every scanned device file at once — 5,179
     * were Secure Gallery photos, which `excludeSecure` cannot catch on a row with
     * no server ids, and thousands more were duplicates of server rows (O10).
     * Unverified fails closed: the row appears when the triage adopts it (server
     * ids) or clears it as new (hash). A row with any server id is drawn here and
     * left to `excludeSecure`.
     *
     * A takenAt tie breaks on the base name, then filename, then id — the
     * server's order (O9: a Save Copy shares its original's date and must sit
     * beside it). The CASE is [com.simplephotos.data.album.COPY_BASE_NAME_SQL].
     */
    @Query(
        "SELECT * FROM photos WHERE serverPhotoId IS NOT NULL OR serverBlobId IS NOT NULL " +
            "OR localPath IS NULL " +
            "OR (photoHash IS NOT NULL AND photoHash NOT IN " +
            "(SELECT photoHash FROM photos WHERE syncStatus = 'SYNCED' AND photoHash IS NOT NULL)) " +
            "ORDER BY takenAt DESC, " +
            "CASE WHEN substr(filename, 1, 8) = 'Copy of ' THEN substr(filename, 9) ELSE filename END ASC, " +
            "filename ASC, localId ASC"
    )
    fun getLibraryPhotos(): Flow<List<PhotoEntity>>

    /** Non-reactive snapshot of all photos (for dedup and batch operations). */
    @Query("SELECT * FROM photos")
    suspend fun getAllPhotosSnapshot(): List<PhotoEntity>

    /** How many photos the local mirror holds. Counts in SQLite rather than
     *  materialising every row, so it stays cheap on large libraries. */
    @Query("SELECT COUNT(*) FROM photos")
    suspend fun countAll(): Int

    @Query("SELECT * FROM photos WHERE localId = :id")
    suspend fun getById(id: String): PhotoEntity?

    @Query("SELECT * FROM photos WHERE syncStatus = :status")
    suspend fun getByStatus(status: SyncStatus): List<PhotoEntity>

    /**
     * Count what this device will really ENCRYPT and upload — fed to the server's
     * `/status/encryption/contribute`, so the unified banner's "Encrypting
     * photos… n/N" includes local backup work (TODO #2).
     *
     * Only rows a backup pass has hashed and found genuinely new: PENDING or
     * FAILED, never uploaded, with a content hash that no SYNCED row holds. A
     * row not hashed yet is unverified, and a row whose content a synced row
     * already holds is a registration — neither is encryption (N4: after a
     * re-login this counted 9,312 rows, of which ONE was uploaded). `NOT IN`
     * over a subquery is materialized once by SQLite; no index needed (a Room
     * version bump would wipe the mirror — see gotchas).
     */
    @Query(
        "SELECT COUNT(*) FROM photos WHERE (syncStatus = 'PENDING' OR syncStatus = 'FAILED') " +
            "AND serverBlobId IS NULL AND photoHash IS NOT NULL " +
            "AND photoHash NOT IN (SELECT photoHash FROM photos WHERE syncStatus = 'SYNCED' AND photoHash IS NOT NULL)"
    )
    suspend fun countPendingUploads(): Int

    /** Every content hash a SYNCED row holds — the backup triage's local-twin set, read once per pass. */
    @Query("SELECT DISTINCT photoHash FROM photos WHERE syncStatus = 'SYNCED' AND photoHash IS NOT NULL")
    suspend fun getSyncedHashes(): List<String>

    /**
     * Store a not-yet-uploaded row's FRESH content hash (the backup triage, N4).
     * Unlike [setPhotoHashIfMissing] it overwrites — a file edited in place keeps
     * its URI, so last pass's hash may be stale — but it never touches a row that
     * has been uploaded, whose hash names what the server holds.
     */
    @Query("UPDATE photos SET photoHash = :hash WHERE localId = :localId AND serverBlobId IS NULL")
    suspend fun setPendingPhotoHash(localId: String, hash: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(photo: PhotoEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(photos: List<PhotoEntity>)

    @Update
    suspend fun update(photo: PhotoEntity)

    @Query("UPDATE photos SET syncStatus = :status WHERE localId = :id")
    suspend fun updateSyncStatus(id: String, status: SyncStatus)

    /**
     * Forget a row's device file after Free up space deleted it (V6). Matches the
     * path too, so a row re-pointed at a new file since the scan keeps it.
     * Returns rows changed.
     */
    @Query("UPDATE photos SET localPath = NULL WHERE localId = :localId AND localPath = :expectedPath")
    suspend fun clearLocalPath(localId: String, expectedPath: String): Int

    /**
     * Record a row's content hash WITHOUT touching any other column.
     *
     * The backup pass used to write `photo.copy(photoHash = …)` through [update]
     * — a whole-row replace from the snapshot it took at pass start. Right after
     * a hash-dedup registration that snapshot still said PENDING with no server
     * ids, so the write reverted the row it had just synced, and the next pass
     * registered or fully re-uploaded it again (3,837 rows on 2026-11-17).
     */
    @Query("UPDATE photos SET photoHash = :hash WHERE localId = :localId AND photoHash IS NULL")
    suspend fun setPhotoHashIfMissing(localId: String, hash: String)

    /** Correct a row's display dimensions WITHOUT touching any other column (see [setPhotoHashIfMissing]). */
    @Query("UPDATE photos SET width = :width, height = :height WHERE localId = :localId")
    suspend fun updateDimensions(localId: String, width: Int, height: Int)

    /**
     * Reset photos stuck at UPLOADING (from a crash) back to PENDING so they get retried.
     * Only resets photos that haven't already been successfully uploaded
     * (no serverBlobId and no serverPhotoId) — prevents re-uploading duplicates.
     */
    @Query("UPDATE photos SET syncStatus = 'PENDING' WHERE syncStatus = 'UPLOADING' AND serverBlobId IS NULL AND serverPhotoId IS NULL")
    suspend fun resetStuckUploading()

    /** Find a photo with the given photoHash that is already SYNCED. */
    @Query("SELECT * FROM photos WHERE photoHash = :hash AND syncStatus = 'SYNCED' LIMIT 1")
    suspend fun getSyncedByHash(hash: String): PhotoEntity?

    /** Find a local entity (has localPath, no serverPhotoId) matching by photoHash — for merge during sync. */
    @Query("SELECT * FROM photos WHERE photoHash = :hash AND serverPhotoId IS NULL AND localPath IS NOT NULL LIMIT 1")
    suspend fun getLocalByHash(hash: String): PhotoEntity?

    /** Find a local entity (has localPath, no serverPhotoId) matching by filename + takenAt — fallback merge. */
    @Query("SELECT * FROM photos WHERE filename = :filename AND takenAt = :takenAt AND serverPhotoId IS NULL AND localPath IS NOT NULL LIMIT 1")
    suspend fun getLocalByFilenameAndDate(filename: String, takenAt: Long): PhotoEntity?

    @Query("UPDATE photos SET serverPhotoId = :serverPhotoId, serverBlobId = :blobId, thumbnailBlobId = :thumbBlobId, photoHash = :photoHash, syncStatus = 'SYNCED' WHERE localId = :localId")
    suspend fun markSynced(localId: String, serverPhotoId: String, blobId: String, thumbBlobId: String?, photoHash: String?)

    @Query("UPDATE photos SET serverPhotoId = :photoId, syncStatus = 'SYNCED' WHERE localId = :localId")
    suspend fun markSynced(localId: String, photoId: String)

    /** Merge a server photo into an existing local entity — sets serverPhotoId, blobId, thumbBlobId, cropMetadata, photoHash, isFavorite. */
    @Query("UPDATE photos SET serverPhotoId = :serverPhotoId, serverBlobId = :blobId, thumbnailBlobId = :thumbBlobId, cropMetadata = :cropMetadata, photoHash = :photoHash, isFavorite = :isFavorite, syncStatus = 'SYNCED' WHERE localId = :localId")
    suspend fun mergeServerPhoto(localId: String, serverPhotoId: String, blobId: String, thumbBlobId: String?, cropMetadata: String?, photoHash: String?, isFavorite: Boolean)

    /**
     * Back-fill the burst / motion / photo-subtype fields on an already-synced
     * row. The encrypted-sync pull skips photos that already exist locally, so
     * subtype data added on the server (or computed after first sync) would
     * otherwise never reach the device.
     */
    @Query("UPDATE photos SET photoSubtype = :subtype, burstId = :burstId, motionVideoBlobId = :motionBlobId WHERE serverPhotoId = :serverPhotoId")
    suspend fun backfillSubtypeFields(
        serverPhotoId: String,
        subtype: String?,
        burstId: String?,
        motionBlobId: String?,
    )

    /**
     * Land the #49 resolution ladder on an already-synced photo.
     *
     * Separate from [backfillSubtypeFields] because it fires on a different
     * schedule: a rung is produced by a background sweep *long after* the photo
     * synced, so the ladder arrives on a row that has been local for weeks. The
     * caller must guard with `renditionsEqual` — the ladder is unchanged for
     * every photo on every pass, and writing it unconditionally is the
     * O(library) write amplification #38 spent a workstream removing.
     */
    @Query("UPDATE photos SET renditions = :renditions WHERE serverPhotoId = :serverPhotoId")
    suspend fun updateRenditions(serverPhotoId: String, renditions: List<com.simplephotos.data.media.Rendition>)

    @Query("UPDATE photos SET thumbnailPath = :path WHERE localId = :id")
    suspend fun updateThumbnailPath(id: String, path: String)

    @Query("UPDATE photos SET isFavorite = :isFavorite WHERE localId = :id")
    suspend fun updateFavorite(id: String, isFavorite: Boolean)

    @Query("UPDATE photos SET cropMetadata = :metadata WHERE localId = :id")
    suspend fun updateCropMetadata(id: String, metadata: String?)

    /** Server-wins classification on sync (O1): an animated image re-tagged `gif`. */
    @Query("UPDATE photos SET mediaType = :mediaType, mimeType = :mimeType WHERE localId = :id")
    suspend fun updateMediaType(id: String, mediaType: String, mimeType: String)

    /** Server-wins date adoption on sync (TODO §4b P1c). */
    @Query("UPDATE photos SET takenAt = :takenAt WHERE localId = :id")
    suspend fun updateTakenAt(id: String, takenAt: Long)

    /** Date repair: apply a server-confirmed new date to every row of that photo. */
    @Query("UPDATE photos SET takenAt = :takenAt WHERE serverPhotoId = :serverPhotoId")
    suspend fun updateTakenAtByServerId(serverPhotoId: String, takenAt: Long)

    /** Rows that link a server photo to a file on this phone — the only rows a date repair may touch. */
    @Query("SELECT serverPhotoId, localPath FROM photos WHERE serverPhotoId IS NOT NULL AND localPath IS NOT NULL")
    suspend fun getServerFileLinks(): List<ServerFileLink>

    /** Persist a manual photo-subtype correction (Info-panel edit) WITHOUT
     *  clobbering the burst/motion fields that [backfillSubtypeFields] also
     *  writes. Matched by serverPhotoId so it lines up with the edit API. */
    @Query("UPDATE photos SET photoSubtype = :subtype WHERE serverPhotoId = :serverPhotoId")
    suspend fun updatePhotoSubtype(serverPhotoId: String, subtype: String?)

    @Query("SELECT * FROM photos WHERE serverBlobId = :blobId LIMIT 1")
    suspend fun getByServerBlobId(blobId: String): PhotoEntity?

    @Query("SELECT * FROM photos WHERE serverPhotoId = :photoId LIMIT 1")
    suspend fun getByServerPhotoId(photoId: String): PhotoEntity?

    /** EVERY row holding [photoId] — normally one; more is a twin (TODO.md D2). */
    @Query("SELECT * FROM photos WHERE serverPhotoId = :photoId")
    suspend fun getAllByServerPhotoId(photoId: String): List<PhotoEntity>

    /** Server photo ids drawn by more than one row — the duplicate tiles. */
    @Query("SELECT serverPhotoId FROM photos WHERE serverPhotoId IS NOT NULL GROUP BY serverPhotoId HAVING COUNT(*) > 1")
    suspend fun twinnedServerPhotoIds(): List<String>

    /** Batch lookup: get all photos whose serverPhotoId is in the given list.
     *  Callers must chunk — see [com.simplephotos.data.repository.SQLITE_VARIABLE_CHUNK]. */
    @Query("SELECT * FROM photos WHERE serverPhotoId IN (:photoIds)")
    suspend fun getByServerPhotoIds(photoIds: List<String>): List<PhotoEntity>

    /** Batch lookup: get all photos whose serverBlobId is in the given list.
     *  Callers must chunk — see [com.simplephotos.data.repository.SQLITE_VARIABLE_CHUNK]. */
    @Query("SELECT * FROM photos WHERE serverBlobId IN (:blobIds)")
    suspend fun getByServerBlobIds(blobIds: List<String>): List<PhotoEntity>

    /** Batch lookup: get all photos whose localId is in the given list. */
    @Query("SELECT * FROM photos WHERE localId IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<PhotoEntity>

    /**
     * Get every frame belonging to one of the given burst groups. Used to
     * expand a collapsed burst representative back to its full stack when
     * adding to an album / secure album.
     */
    @Query("SELECT * FROM photos WHERE burstId IN (:burstIds)")
    suspend fun getByBurstIds(burstIds: List<String>): List<PhotoEntity>

    @Query("SELECT * FROM photos WHERE localPath = :path LIMIT 1")
    suspend fun getByLocalPath(path: String): PhotoEntity?

    /** Find a SYNCED photo with the same filename (for server dedup). */
    @Query("SELECT * FROM photos WHERE filename = :filename AND syncStatus = 'SYNCED' LIMIT 1")
    suspend fun getSyncedByFilename(filename: String): PhotoEntity?

    @Delete
    suspend fun delete(photo: PhotoEntity)

    @Query("DELETE FROM photos WHERE localId = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM photos")
    suspend fun deleteAll()
}

/** Projection for [PhotoDao.getServerFileLinks]: server photo id ↔ the phone file's content URI. */
data class ServerFileLink(
    val serverPhotoId: String,
    val localPath: String,
)

package com.simplephotos.data.cleanup

import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.local.entities.SyncStatus
import com.simplephotos.data.remote.dto.PhotosHeldResponse
import kotlinx.coroutines.CancellationException

/**
 * "Free up space" (TODO §4h V6) — which phone originals may be deleted.
 *
 * Everything that decides a deletion lives here, pure, so every guard has a JVM
 * test that feeds it the bad input. [FreeUpRepository] only does the I/O.
 *
 * The rule: a device file may be deleted only when
 *  1. its Room row is SYNCED with a content hash and a MediaStore URI;
 *  2. the server answered that hash from `POST /photos/held` — a photo of this
 *     user whose encrypted blob is verified on the server's disk. Secured photos
 *     count (owner, 2026-12-02); trashed ones never do;
 *  3. the file, re-hashed right before deletion, still has that hash.
 * Anything unproven is kept. There is no "unknown ⇒ delete" path.
 */

/** A server copy proven by `/photos/held`. */
data class HeldCopy(val photoId: String, val blobId: String, val secured: Boolean)

/** A device file the plan says may go, pending the fresh-hash check. */
data class FreeUpCandidate(
    val localId: String,
    val filename: String,
    /** MediaStore content URI (`content://media/…`). */
    val uri: String,
    /** Content hash the server holds — the fresh hash must equal it. */
    val hash: String,
    val secured: Boolean,
)

data class FreeUpPlan(
    val candidates: List<FreeUpCandidate>,
    /** SYNCED rows with a file but no content hash — cannot be proven. */
    val skippedNoHash: Int,
    /** The server does not hold this hash on disk (or not at all). */
    val skippedNotHeld: Int,
    /** Not a MediaStore URI (picker/SAF import) — the system delete cannot take it. */
    val skippedNotMediaStore: Int,
) {
    val securedCount: Int get() = candidates.count { it.secured }
    val skipped: Int get() = skippedNoHash + skippedNotHeld + skippedNotMediaStore
}

/** Only MediaStore URIs go into `MediaStore.createDeleteRequest`; anything else fails the whole request. */
fun isMediaStoreUri(uri: String): Boolean = uri.startsWith("content://media/")

/** Rows worth asking the server about: SYNCED, on the device, hashed. */
fun hashesToAsk(rows: List<PhotoEntity>): List<String> =
    rows.asSequence()
        .filter { it.syncStatus == SyncStatus.SYNCED && it.localPath != null }
        .mapNotNull { it.photoHash?.takeIf(String::isNotBlank) }
        .distinct()
        .toList()

fun planFreeUp(rows: List<PhotoEntity>, held: Map<String, HeldCopy>): FreeUpPlan {
    val candidates = ArrayList<FreeUpCandidate>()
    var noHash = 0
    var notHeld = 0
    var notMediaStore = 0
    for (row in rows) {
        if (row.syncStatus != SyncStatus.SYNCED) continue
        val path = row.localPath ?: continue
        val hash = row.photoHash?.takeIf(String::isNotBlank)
        if (hash == null) { noHash++; continue }
        val copy = held[hash]
        if (copy == null) { notHeld++; continue }
        if (!isMediaStoreUri(path)) { notMediaStore++; continue }
        candidates += FreeUpCandidate(row.localId, row.filename, path, hash, copy.secured)
    }
    return FreeUpPlan(candidates, noHash, notHeld, notMediaStore)
}

/** What the fresh re-hash says about one candidate. */
sealed interface FreeUpVerdict {
    object Delete : FreeUpVerdict
    /** Could not read the file — unproven, keep it. */
    object SkipUnreadable : FreeUpVerdict
    /** The file changed since it was backed up — the server holds other bytes. */
    data class SkipChanged(val freshHash: String) : FreeUpVerdict
}

fun verdictFor(candidate: FreeUpCandidate, freshHash: String?): FreeUpVerdict = when {
    freshHash == null -> FreeUpVerdict.SkipUnreadable
    freshHash != candidate.hash -> FreeUpVerdict.SkipChanged(freshHash)
    else -> FreeUpVerdict.Delete
}

/**
 * After a delete, which candidates are really gone. [exists] answers true/false,
 * or null when the check itself failed — treated as still present, so a row is
 * never told its file is gone unless the system says so.
 */
fun goneAfterDelete(
    requested: List<FreeUpCandidate>,
    exists: (String) -> Boolean?,
): List<FreeUpCandidate> = requested.filter { exists(it.uri) == false }

/**
 * Ask `/photos/held` about [hashes] in batches of [batchSize] (the server's cap).
 * Any failed batch THROWS — a partial answer would under-report, and a
 * half-planned cleanup is worse than an honest error. Malformed entries (no
 * photo or blob id) are dropped, i.e. treated as not held.
 */
suspend fun fetchHeld(
    hashes: List<String>,
    batchSize: Int = HELD_BATCH,
    call: suspend (List<String>) -> PhotosHeldResponse,
): Map<String, HeldCopy> {
    require(batchSize > 0) { "batchSize must be positive" }
    val out = HashMap<String, HeldCopy>()
    for (batch in hashes.distinct().chunked(batchSize)) {
        val res = try {
            call(batch)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw FreeUpCheckFailed("server held-check failed for ${batch.size} hashes", e)
        }
        val asked = batch.toSet()
        for ((hash, dto) in res.held.orEmpty()) {
            if (hash !in asked) continue
            val photoId = dto.photoId?.takeIf(String::isNotBlank) ?: continue
            val blobId = dto.encryptedBlobId?.takeIf(String::isNotBlank) ?: continue
            out[hash] = HeldCopy(photoId, blobId, dto.secured == true)
        }
    }
    return out
}

/** The server could not prove what it holds — nothing may be deleted. */
class FreeUpCheckFailed(message: String, cause: Throwable) : Exception(message, cause)

/** Server cap per `/photos/held` request (`LOOKUP_HASHES_MAX`). */
const val HELD_BATCH = 500

/**
 * URIs per `MediaStore.createDeleteRequest`. The URI list crosses Binder in one
 * parcel (~1 MB budget); 2,000 short content URIs is ~200 KB.
 */
const val DELETE_REQUEST_BATCH = 2_000

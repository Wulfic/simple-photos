package com.simplephotos.data.sync

import com.simplephotos.data.remote.dto.LookupHashesResponse
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException

/**
 * What the server said about one content hash, asked before uploading it.
 *
 * TODO.md F2: a reinstalled phone re-uploaded every photo it held. The server
 * discarded each media blob as a content-hash duplicate but stored the
 * thumbnail, then answered `duplicate` — one orphan thumbnail per photo
 * (298/298 measured on CT132, 2026-11-25). Asking first sends no bytes at all.
 */
sealed interface HashLookup {
    /** The server already holds this content: adopt these ids, upload nothing. */
    data class Held(
        val photoId: String,
        val blobId: String,
        val thumbBlobId: String?,
    ) : HashLookup

    /** The server does not hold it: upload. */
    object Absent : HashLookup

    /**
     * No usable answer (network error, old server, malformed hit): upload, exactly
     * as before this lookup existed. Fails open on bandwidth, never on correctness —
     * a wrong "held" would mark an un-uploaded photo as backed up.
     */
    object Unknown : HashLookup
}

/**
 * Per-pass lookup. A server that has no `lookup-hashes` route (404/405 — every
 * server before `87927fd`) disables it for the rest of the pass, so a phone on an
 * older server costs one wasted request per pass, not one per photo.
 *
 * Plain JVM class: the network call and the logger are injected, because
 * `android.util.Log` throws in JVM tests.
 */
class ServerHashLookup(
    private val lookup: suspend (List<String>) -> LookupHashesResponse,
    private val onFailure: (error: Throwable, disabledForPass: Boolean) -> Unit,
) {
    var disabled: Boolean = false
        private set

    /** Answers already fetched this pass — the lookup object lives for ONE pass. */
    private val answers = HashMap<String, HashLookup>()

    /** Network calls made, for the pass summary. */
    var requests: Int = 0
        private set

    /**
     * Ask about many hashes in batches of [MAX_BATCH] (the server's cap), so a
     * re-login's thousands of rows cost tens of calls instead of one per photo
     * (N4). A failed batch stops the prefetch; its hashes are simply not cached
     * and [find] asks for them one by one, exactly as before.
     */
    suspend fun prefetch(hashes: Collection<String>) {
        val todo = hashes.filter { it !in answers }.distinct()
        for (batch in todo.chunked(MAX_BATCH)) {
            if (disabled) return
            val res = call(batch) ?: return
            for (h in batch) answers[h] = answerFor(res, h)
        }
    }

    suspend fun find(hash: String): HashLookup {
        answers[hash]?.let { return it }
        if (disabled) return HashLookup.Unknown
        val res = call(listOf(hash)) ?: return HashLookup.Unknown
        return answerFor(res, hash).also { answers[hash] = it }
    }

    private suspend fun call(hashes: List<String>): LookupHashesResponse? {
        requests++
        return try {
            lookup(hashes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            disabled = e is HttpException && e.code() in UNSUPPORTED
            onFailure(e, disabled)
            null
        }
    }

    private fun answerFor(res: LookupHashesResponse, hash: String): HashLookup {
        val match = res.matches?.get(hash) ?: return HashLookup.Absent
        val photoId = match.photoId
        val blobId = match.encryptedBlobId
        if (photoId.isNullOrEmpty() || blobId.isNullOrEmpty()) return HashLookup.Unknown
        return HashLookup.Held(photoId, blobId, match.encryptedThumbBlobId)
    }

    companion object {
        /** `LOOKUP_HASHES_MAX` in server/src/photos/models.rs. */
        const val MAX_BATCH = 500
        private val UNSUPPORTED = setOf(404, 405)
    }
}

package com.simplephotos.data.cleanup

import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.simplephotos.data.local.AppDatabase
import com.simplephotos.data.local.entities.SyncStatus
import com.simplephotos.data.media.ContentHash
import com.simplephotos.data.remote.ApiService
import com.simplephotos.data.remote.dto.LookupHashesRequest
import com.simplephotos.sync.DiagnosticLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The I/O half of Free up space (TODO §4h V6). Every decision is in
 * [FreeUpPlan.kt]; this reads Room, asks the server, hashes files and talks to
 * MediaStore. Every skip and failure is logged to [DiagnosticLogger] so it
 * reaches the server's client_logs, not just logcat.
 *
 * Deleting on Android 11+ (API 30) goes through [deleteRequest]: the SYSTEM asks
 * the user and deletes. A plain `ContentResolver.delete` of a camera photo
 * throws `SecurityException` there (this app does not own it), which the old
 * code swallowed — it deleted nothing on the S21+.
 */
@Singleton
class FreeUpRepository @Inject constructor(
    private val api: ApiService,
    private val db: AppDatabase,
    @ApplicationContext private val context: Context,
) {
    data class Scan(val plan: FreeUpPlan, val bytes: Long)

    /** Plan from Room + the server's on-disk proof. Throws [FreeUpCheckFailed] if the server can't answer. */
    suspend fun scan(diag: DiagnosticLogger): Scan = withContext(Dispatchers.IO) {
        val rows = db.photoDao().getByStatus(SyncStatus.SYNCED)
        val hashes = hashesToAsk(rows)
        val held = fetchHeld(hashes) { api.photosHeld(LookupHashesRequest(it)) }
        val plan = planFreeUp(rows, held)
        val bytes = plan.candidates.sumOf { sizeOf(it.uri, diag) }
        diag.info(TAG, "Free up scan", mapOf(
            "syncedRows" to rows.size.toString(),
            "hashesAsked" to hashes.size.toString(),
            "held" to held.size.toString(),
            "candidates" to plan.candidates.size.toString(),
            "secured" to plan.securedCount.toString(),
            "bytes" to bytes.toString(),
            "skippedNoHash" to plan.skippedNoHash.toString(),
            "skippedNotHeld" to plan.skippedNotHeld.toString(),
            "skippedNotMediaStore" to plan.skippedNotMediaStore.toString(),
        ))
        Scan(plan, bytes)
    }

    /** Re-hash each candidate's file now; only those still matching the server's hash survive. */
    suspend fun verify(plan: FreeUpPlan, diag: DiagnosticLogger): List<FreeUpCandidate> =
        withContext(Dispatchers.IO) {
            val proven = ArrayList<FreeUpCandidate>(plan.candidates.size)
            for (c in plan.candidates) {
                when (val v = verdictFor(c, freshHash(c.uri, diag))) {
                    FreeUpVerdict.Delete -> proven += c
                    FreeUpVerdict.SkipUnreadable ->
                        diag.warn(TAG, "Keeping ${c.filename}: file unreadable, cannot prove it", mapOf(
                            "localId" to c.localId, "uri" to c.uri,
                        ))
                    is FreeUpVerdict.SkipChanged ->
                        diag.warn(TAG, "Keeping ${c.filename}: file changed since backup", mapOf(
                            "localId" to c.localId, "uri" to c.uri,
                            "serverHash" to c.hash, "freshHash" to v.freshHash,
                        ))
                }
            }
            diag.info(TAG, "Free up verify", mapOf(
                "candidates" to plan.candidates.size.toString(),
                "proven" to proven.size.toString(),
            ))
            proven
        }

    /** API 30+: the system confirmation + delete for [batch] (≤ [DELETE_REQUEST_BATCH]). */
    @RequiresApi(Build.VERSION_CODES.R)
    fun deleteRequest(batch: List<FreeUpCandidate>): IntentSender {
        require(batch.isNotEmpty()) { "refusing an empty delete request" }
        require(batch.size <= DELETE_REQUEST_BATCH) { "delete batch too large: ${batch.size}" }
        val uris = batch.map { Uri.parse(it.uri) }
        return MediaStore.createDeleteRequest(context.contentResolver, uris).intentSender
    }

    /** API < 30: delete one by one. Every failure is logged and counted, never swallowed. */
    suspend fun deleteDirect(batch: List<FreeUpCandidate>, diag: DiagnosticLogger): Int =
        withContext(Dispatchers.IO) {
            require(batch.isNotEmpty()) { "refusing an empty delete" }
            var failed = 0
            for (c in batch) {
                try {
                    if (context.contentResolver.delete(Uri.parse(c.uri), null, null) == 0) failed++
                } catch (e: SecurityException) {
                    failed++
                    diag.error(TAG, "Delete refused for ${c.filename}", mapOf(
                        "localId" to c.localId, "uri" to c.uri, "error" to (e.message ?: e.javaClass.name),
                    ))
                }
            }
            if (failed > 0) diag.warn(TAG, "Direct delete: $failed of ${batch.size} not deleted")
            settle(batch, diag)
        }

    /**
     * After a delete: clear `localPath` ONLY for files MediaStore confirms gone.
     * Returns how many were gone. Logs the before/after counts.
     */
    suspend fun settle(batch: List<FreeUpCandidate>, diag: DiagnosticLogger): Int =
        withContext(Dispatchers.IO) {
            val gone = goneAfterDelete(batch) { exists(it, diag) }
            var cleared = 0
            for (c in gone) cleared += db.photoDao().clearLocalPath(c.localId, c.uri)
            diag.info(TAG, "Free up settled", mapOf(
                "requested" to batch.size.toString(),
                "gone" to gone.size.toString(),
                "rowsCleared" to cleared.toString(),
                "secured" to gone.count { it.secured }.toString(),
                "recovery" to "originals remain on the server (verified by /photos/held)",
            ))
            gone.size
        }

    private fun freshHash(uri: String, diag: DiagnosticLogger): String? = try {
        context.contentResolver.openInputStream(Uri.parse(uri))?.use { ContentHash.shortHex(ContentHash.sha256(it)) }
    } catch (e: Exception) {
        diag.warn(TAG, "Hash read failed", mapOf("uri" to uri, "error" to (e.message ?: e.javaClass.name)))
        null
    }

    private fun sizeOf(uri: String, diag: DiagnosticLogger): Long = try {
        context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { it.statSize } ?: 0L
    } catch (e: Exception) {
        diag.warn(TAG, "Size read failed", mapOf("uri" to uri, "error" to (e.message ?: e.javaClass.name)))
        0L
    }

    /** true/false from MediaStore; null when the query itself failed (⇒ treated as present). */
    private fun exists(uri: String, diag: DiagnosticLogger): Boolean? = try {
        context.contentResolver.query(
            Uri.parse(uri), arrayOf(MediaStore.MediaColumns._ID), null, null, null,
        )?.use { it.count > 0 } // a null cursor proves nothing ⇒ null ⇒ keep
    } catch (e: Exception) {
        diag.warn(TAG, "Existence check failed — keeping row", mapOf(
            "uri" to uri, "error" to (e.message ?: e.javaClass.name),
        ))
        null
    }

    companion object {
        private const val TAG = "FreeUpSpace"
    }
}

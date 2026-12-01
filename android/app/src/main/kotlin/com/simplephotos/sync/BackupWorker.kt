/**
 * WorkManager-based background worker that scans, deduplicates, and uploads
 * new photos and videos to the server.
 */
package com.simplephotos.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.exifinterface.media.ExifInterface
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.simplephotos.crypto.ChunkedBlob
import com.simplephotos.data.local.AppDatabase
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.local.entities.SyncStatus
import com.simplephotos.data.remote.ApiService
import com.simplephotos.data.remote.dto.LookupHashesRequest
import com.simplephotos.data.repository.PhotoRepository
import com.simplephotos.data.repository.SyncRepository
import com.simplephotos.data.sync.BackupTriage
import com.simplephotos.data.sync.HashLookup
import com.simplephotos.data.sync.ServerHashLookup
import com.simplephotos.data.sync.canonicalBlobIds
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_DIAGNOSTIC_LOGGING
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_WIFI_ONLY_BACKUP
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import androidx.work.WorkInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * WorkManager worker that performs the automatic photo/video backup pipeline:
 *
 * 1. Scan MediaStore for new media in user-selected folders.
 * 2. Reset any uploads stuck at UPLOADING (from a previous crash).
 * 3. Deduplicate by content hash.
 * 4. Generate JPEG thumbnails (256×256) for each new item.
 * 5. Upload via [PhotoRepository] in encrypted mode.
 * 6. Re-register the reactive MediaStore content-URI observer for next trigger.
 *
 * Retries on failure using WorkManager's exponential backoff.
 */
@HiltWorker
class BackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val photoRepository: PhotoRepository,
    private val syncRepository: SyncRepository,
    private val db: AppDatabase,
    private val api: ApiService,
    private val dataStore: DataStore<Preferences>,
    private val dateRepair: com.simplephotos.data.repository.DateRepairRepository,
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "BackupWorker"
        private const val MAX_ATTEMPTS = 5
        private val EXIF_DIM_REPAIR_DONE = booleanPreferencesKey("exif_dim_repair_done")

        // Foreground-service notification (TODO #9). IMPORTANCE_LOW = no sound;
        // the notification is only to satisfy the OS FGS requirement and keep the
        // upload alive past Doze/background limits.
        private const val NOTIF_CHANNEL_ID = "photo_backup_progress"
        private const val NOTIF_ID = 4711

        /** Process-wide: every BackupWorker instance in this process shares it. */
        private val backupGate = SingleFlight()
    }

    /**
     * Required for expedited work on API < 31 and used to promote the worker to a
     * foreground service. Provides a minimal placeholder; the real progress text
     * is set via [setForeground] once the batch size is known.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo =
        buildForegroundInfo("Preparing photo backup…")

    /** Lazily create the low-importance notification channel (API 26+). */
    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(NOTIF_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        NOTIF_CHANNEL_ID,
                        "Photo backup",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Shows progress while photos and videos are backing up"
                        setShowBadge(false)
                    }
                )
            }
        }
    }

    /** Build the ongoing progress notification wrapped as [ForegroundInfo]. */
    private fun buildForegroundInfo(text: String): ForegroundInfo {
        ensureNotificationChannel()
        val notification = NotificationCompat.Builder(applicationContext, NOTIF_CHANNEL_ID)
            .setContentTitle("Backing up photos")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        // API 34+ requires an explicit foreground-service type on the ForegroundInfo.
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notification)
        }
    }

    /**
     * Best-effort promotion to a foreground service. Never throws — if the OS
     * refuses (e.g. notifications disabled, background-start restriction) the
     * backup still runs; it just isn't protected from Doze. Guards long uploads
     * (large videos) from being killed mid-batch (TODO #9).
     */
    private suspend fun promoteToForeground(text: String, diag: DiagnosticLogger) {
        try {
            setForeground(buildForegroundInfo(text))
        } catch (e: Exception) {
            diag.warn(TAG, "Could not run backup as foreground service: ${e.message}", backgroundState())
        }
    }

    /**
     * Why a background pass may be refused its foreground service (N11b):
     * Android lets a background app start one only when the user has turned
     * battery optimisation off for it. The standby bucket says how often the
     * system lets the app run at all (10 active … 45 rare, 50 restricted).
     */
    private fun backgroundState(): Map<String, String> {
        val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val ignoring = pm?.isIgnoringBatteryOptimizations(applicationContext.packageName)
        val bucket = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            (applicationContext.getSystemService(Context.USAGE_STATS_SERVICE) as? android.app.usage.UsageStatsManager)
                ?.appStandbyBucket?.toString()
        } else null
        return mapOf(
            "ignoringBatteryOptimizations" to (ignoring?.toString() ?: "unknown"),
            "standbyBucket" to (bucket ?: "unknown"),
        )
    }

    /**
     * Single-flight entry point (TODO.md D1): periodic, reactive and "back up
     * now" are separately-named unique works and WorkManager runs them side by
     * side, so the gate is what keeps two passes off the same pending rows.
     */
    override suspend fun doWork(): Result {
        val result = backupGate.runExclusive { runBackupPass() }
        if (result != null) return result
        Log.i(TAG, "Another backup pass is already running in this process — skipping this trigger")
        // A skipped run must still re-arm the reactive content-URI trigger: it is
        // a one-shot that only a finishing pass re-registers, and if THIS run was
        // the reactive one, nothing else would — new photos would then wait for
        // the 15-minute periodic instead of backing up within seconds.
        val wifiOnly = dataStore.data.first()[KEY_WIFI_ONLY_BACKUP] ?: true
        SyncScheduler.rescheduleReactive(applicationContext, wifiOnly)
        return Result.success()
    }

    private suspend fun runBackupPass(): Result = withContext(Dispatchers.IO) {
        val prefs = dataStore.data.first()
        // The server is the authority for client diagnostics (admins toggle it
        // centrally and SettingsViewModel mirrors it locally). Query it at backup
        // start so diagnostics enabled server-side take effect even if the user
        // never opened the Android Settings screen to seed the local pref.
        // Best-effort: fall back to the last-known local pref when offline.
        val localPref = prefs[KEY_DIAGNOSTIC_LOGGING] ?: false
        val loggingEnabled = try {
            api.getDiagnosticsConfig().clientDiagnosticsEnabled
        } catch (e: Exception) {
            Log.w(TAG, "Could not fetch diagnostics config, using local pref: ${e.message}")
            localPref
        }
        val diag = DiagnosticLogger(api, loggingEnabled)
        // Out here so a system stop (N11b) can say how far the pass got.
        var uploaded = 0
        var adopted = 0
        var skipped = 0
        var failed = 0
        var purged = 0
        var reached = 0
        var total = 0
        try {
            diag.info(TAG, "Backup worker started", mapOf(
                "runAttemptCount" to runAttemptCount.toString()
            ))

            // Step 1: Scan MediaStore for new photos and videos
            diag.info(TAG, "Scanning MediaStore for new media")
            syncRepository.scanForNewMedia()

            // Step 1.5: One-time EXIF dimension repair for previously uploaded photos
            repairExifDimensions(diag)

            // Step 1.6: Reconcile — detect server reset / data loss.
            // If the server's encrypted-sync returns zero photos but we have
            // locally SYNCED entries with server blob IDs, the server was reset.
            // Reset those items to PENDING so they get re-uploaded.
            reconcileSyncedWithServer(diag)

            // Step 2: Recover stuck uploads — photos left at UPLOADING from a crash
            // are reset to PENDING so they get retried.
            db.photoDao().resetStuckUploading()
            diag.debug(TAG, "Reset any stuck UPLOADING photos back to PENDING")

            // Step 3: Mark exhausted queue entries as failed
            db.blobQueueDao().markExhaustedAsFailed()

            // Step 4: Process photos that need uploading:
            //   - PENDING (newly scanned or manually imported)
            //   - FAILED  (previous attempt hit an error — retry)
            val pending = db.photoDao().getByStatus(SyncStatus.PENDING) +
                          db.photoDao().getByStatus(SyncStatus.FAILED)

            // Pre-filter: skip photos that already have a server ID from a
            // previous successful upload (shouldn't normally happen, but guards
            // against edge cases where status was reset despite a completed upload)
            val genuinelyPending = pending.filter { photo ->
                val alreadyUploaded = photo.serverBlobId != null
                if (alreadyUploaded) {
                    diag.debug(TAG, "Skipping ${photo.filename} — already has server ID", mapOf(
                        "localId" to photo.localId,
                        "serverPhotoId" to (photo.serverPhotoId ?: ""),
                        "serverBlobId" to (photo.serverBlobId ?: "")
                    ))
                    // Fix status back to SYNCED
                    db.photoDao().updateSyncStatus(photo.localId, SyncStatus.SYNCED)
                    false
                } else true
            }

            diag.info(TAG, "Found ${genuinelyPending.size} photos to process", mapOf(
                "pendingCount" to db.photoDao().getByStatus(SyncStatus.PENDING).size.toString(),
                "failedCount" to db.photoDao().getByStatus(SyncStatus.FAILED).size.toString()
            ))

            // Asked before any bytes move: the server may already hold this content
            // from an earlier install (TODO.md F2). One per pass, so a server that
            // lacks the route is detected once and then left alone.
            val hashLookup = ServerHashLookup(
                lookup = { hashes -> api.lookupHashes(LookupHashesRequest(hashes)) },
                onFailure = { e, disabledForPass ->
                    diag.warn(TAG, "Hash lookup failed — uploading instead: ${e.message}", mapOf(
                        "error" to e.javaClass.simpleName,
                        "disabledForPass" to disabledForPass.toString()
                    ))
                }
            )

            // N4 (TODO §4g): verify BEFORE announcing. After a re-login nearly every
            // PENDING row is already on the server; hash them, ask in batches, adopt
            // what is held — chunk by chunk, so a stopped pass keeps its progress —
            // and only then say how much will really be encrypted.
            val triageRows = genuinelyPending.filter { it.localPath != null }
            if (triageRows.isNotEmpty()) {
                promoteToForeground("Checking ${triageRows.size} item(s) against the server…", diag)
            }
            val byLocalId = triageRows.associateBy { it.localId }
            val triage = BackupTriage(
                hashOf = { row -> byLocalId[row.localId]?.let { triageHash(it) } },
                syncedHashes = db.photoDao().getSyncedHashes().toSet(),
                lookup = hashLookup,
                adopt = { row, hash, held ->
                    val photo = byLocalId.getValue(row.localId)
                    adoptServerCopy(photo.localId, photo.filename, hash, held, diag)
                },
                remember = { row, hash -> db.photoDao().setPendingPhotoHash(row.localId, hash) },
            ).run(triageRows.map { BackupTriage.Row(it.localId, askServer = it.serverPhotoId == null) })
            adopted += triage.adopted
            diag.info(TAG, "Backup triage", mapOf(
                "candidates" to triageRows.size.toString(),
                "adoptedFromServer" to triage.adopted.toString(),
                "localTwins" to triage.localTwins.toString(),
                "toUpload" to triage.toUpload.toString(),
                "unreadable" to triage.unreadable.toString(),
                "lookupRequests" to triage.lookupRequests.toString(),
                "hashLookupDisabled" to hashLookup.disabled.toString()
            ))

            // Publish this device's queued-upload count so the server's unified
            // encryption banner total includes local backup work (TODO #2) — now
            // only what the triage found genuinely new. The foreground banner keeps
            // this fresh on its own poll; this covers the background-worker case.
            EncryptionContribution.report(api, applicationContext, db.photoDao().countPendingUploads())

            // Promote to a foreground service for the actual upload so a long
            // batch (large videos) isn't killed under Doze / background limits
            // (TODO #9). Only when there's real work — empty checks stay silent.
            if (triage.toUpload > 0) {
                promoteToForeground("${triage.toUpload} item(s) to back up", diag)
            }

            // Track content hashes uploaded in this session to prevent
            // re-uploading the same content under different filenames.
            val uploadedHashes = mutableSetOf<String>()

            total = genuinelyPending.size
            for (snapshot in genuinelyPending) {
                reached++
                // Re-read: this list was taken at pass start, and a long batch
                // outlives it (manual import uploads its own rows; an earlier
                // hash-dedup or twin collapse may already have settled this one).
                val current = db.photoDao().getById(snapshot.localId)
                if (current == null || !stillNeedsUpload(current)) {
                    diag.debug(TAG, "Skipping ${snapshot.filename} — settled since this pass began", mapOf(
                        "localId" to snapshot.localId,
                        "status" to (current?.syncStatus?.name ?: "gone")
                    ))
                    skipped++
                    continue
                }
                val photo: PhotoEntity = current
                val localPath = photo.localPath
                if (localPath == null) {
                    diag.warn(TAG, "Photo has no localPath, skipping", mapOf(
                        "localId" to photo.localId,
                        "filename" to photo.filename
                    ))
                    failed++
                    continue
                }

                try {
                    val uri = android.net.Uri.parse(localPath)

                    // Pre-flight: a PENDING/FAILED row whose underlying MediaStore
                    // item was deleted on-device can never upload. Without this it is
                    // retried — and re-logs a FileNotFoundException — on every backup
                    // pass forever. genuinelyPending already excludes anything with a
                    // serverBlobId, so a "gone" row here was never uploaded; purge the
                    // dangling reference instead of re-failing it. The serverBlobId
                    // guard is belt-and-suspenders for a destructive delete: if the
                    // invariant ever changes, an already-backed-up row is just settled
                    // to SYNCED rather than deleted.
                    if (!localMediaExists(uri)) {
                        if (photo.serverBlobId == null) {
                            diag.warn(TAG, "Local media deleted — purging dangling pending row", mapOf(
                                "localId" to photo.localId,
                                "filename" to photo.filename,
                                "uri" to localPath
                            ))
                            db.photoDao().deleteById(photo.localId)
                            purged++
                        } else {
                            db.photoDao().updateSyncStatus(photo.localId, SyncStatus.SYNCED)
                            skipped++
                        }
                        continue
                    }

                    // Decide the upload path by size BEFORE reading the file. Large
                    // media (videos, the occasional huge photo) streams as a v2
                    // chunked container with bounded heap; buffering it whole here
                    // (read → base64 → JSON → encrypt, ~5×) is the phone-OOM bug
                    // this guards against. Small media keeps the simple v1 path.
                    val sizeBytes = querySize(uri)
                    val useChunked = sizeBytes >= ChunkedBlob.CHUNKED_THRESHOLD_BYTES
                    if (sizeBytes < 0) {
                        diag.warn(TAG, "Could not determine media size — using in-memory v1 path", mapOf(
                            "localId" to photo.localId,
                            "filename" to photo.filename,
                            "uri" to localPath
                        ))
                    }

                    // The triage hashed this file earlier in THIS pass (N4): a row it
                    // proved held or twinned needs no bytes, so they are read only for
                    // an upload (or a twin's subtype sniff, below). Small media is read
                    // whole (thumbnail, EXIF, subtype, v1 upload); large media is never
                    // buffered — photoData stays null and every step streams the URI.
                    val triaged = triage.hashes[photo.localId]
                    var photoData: ByteArray? = null
                    if (!useChunked && triaged == null) {
                        photoData = readAllBytes(uri)
                        if (photoData == null) {
                            diag.warn(TAG, "Cannot open content URI — inaccessible", mapOf(
                                "localId" to photo.localId,
                                "filename" to photo.filename,
                                "uri" to localPath
                            ))
                            failed++
                            continue
                        }
                    }

                    // ── Content hash dedup ─────────────────────────────
                    // Short content hash (sha256(original)[..6]) keys cross-session
                    // dedup. Small media hashes the buffered bytes; large media
                    // streams a hash pass so it still never holds the whole file.
                    var contentHash: String
                    if (triaged != null) {
                        contentHash = triaged
                    } else {
                        val digestBytes = photoData?.let(::sha256) ?: streamDigest(uri)
                        if (digestBytes == null) {
                            diag.warn(TAG, "Cannot read content URI for hashing — inaccessible", mapOf(
                                "localId" to photo.localId,
                                "filename" to photo.filename,
                                "uri" to localPath
                            ))
                            failed++
                            continue
                        }
                        contentHash = contentHashHex(digestBytes)
                    }

                    val isDupSession = contentHash in uploadedHashes
                    val existingSynced = if (!isDupSession) db.photoDao().getSyncedByHash(contentHash) else null
                    if (isDupSession || existingSynced != null) {
                        // Content already uploaded. If this entity has no server
                        // photo record yet, register it reusing the existing blob
                        // — this handles "Save Copy" duplicates that share the
                        // same raw content but need their own serverPhotoId.
                        val donor = existingSynced ?: db.photoDao().getSyncedByHash(contentHash)
                        if (donor?.serverBlobId != null && photo.serverPhotoId == null) {
                            try {
                                // Identical content ⇒ same subtype. Detect from the
                                // plaintext bytes so dedup copies still classify
                                // (mirrors the main upload path in PhotoRepository).
                                val isPhoto = (photo.mediaType ?: "photo") == "photo"
                                if (isPhoto && !useChunked && photoData == null) photoData = readAllBytes(uri)
                                val sniffBytes = photoData
                                val dedupSubtype = if (sniffBytes != null && isPhoto) {
                                    com.simplephotos.data.media.MediaSubtypeDetector.detect(
                                        sniffBytes, photo.width, photo.height
                                    )
                                } else com.simplephotos.data.media.MediaSubtype()
                                val regReq = com.simplephotos.data.remote.dto.RegisterEncryptedPhotoRequest(
                                    filename = photo.filename,
                                    mimeType = photo.mimeType,
                                    mediaType = photo.mediaType ?: "photo",
                                    width = photo.width,
                                    height = photo.height,
                                    durationSecs = photo.durationSecs?.toDouble(),
                                    takenAt = java.time.Instant.ofEpochMilli(photo.takenAt).toString(),
                                    encryptedBlobId = donor.serverBlobId!!,
                                    encryptedThumbBlobId = donor.thumbnailBlobId,
                                    photoHash = contentHash,
                                    photoSubtype = dedupSubtype.photoSubtype,
                                    burstId = dedupSubtype.burstId,
                                    cameraModel = donor.cameraModel
                                )
                                val regRes = api.registerEncryptedPhoto(regReq)
                                val (blob, thumb) = canonicalBlobIds(
                                    regRes, donor.serverBlobId!!, donor.thumbnailBlobId
                                )
                                db.photoDao().markSynced(photo.localId, regRes.photoId, blob, thumb, contentHash)
                                // Identical content resolves to the donor's server
                                // photo, so this row and the donor now draw one photo
                                // twice — collapse them (TODO.md D2). This may delete
                                // THIS row; everything after uses column writes that
                                // no-op on a missing row.
                                val removed = photoRepository.collapseTwinsOf(regRes.photoId)
                                diag.debug(TAG, "Registered copy via hash-dedup: ${photo.filename} → ${regRes.photoId}", mapOf(
                                    "localId" to photo.localId,
                                    "donorId" to donor.localId,
                                    "contentHash" to contentHash,
                                    "twinRowsCollapsed" to removed.toString()
                                ))
                                uploaded++
                            } catch (e: CancellationException) {
                                throw e // the system stopped the pass — not this row's failure (N11b)
                            } catch (e: Exception) {
                                // FAILED, not SYNCED: a row marked synced with no
                                // server identity is never retried and never
                                // matches its twin, so it stays a separate tile.
                                diag.warn(TAG, "Failed to register hash-dedup copy — will retry: ${e.message}", mapOf(
                                    "localId" to photo.localId,
                                    "contentHash" to contentHash
                                ))
                                db.photoDao().updateSyncStatus(photo.localId, SyncStatus.FAILED)
                                failed++
                            }
                        } else {
                            diag.debug(TAG, "Skipping ${photo.filename} — duplicate content hash", mapOf(
                                "localId" to photo.localId,
                                "contentHash" to contentHash
                            ))
                            db.photoDao().updateSyncStatus(photo.localId, SyncStatus.SYNCED)
                            skipped++
                        }
                        // Column write, never a whole-row `update(photo.copy(…))`:
                        // `photo` predates the markSynced above, and writing it
                        // back reverted the row to PENDING (TODO.md D4).
                        db.photoDao().setPhotoHashIfMissing(photo.localId, contentHash)
                        continue
                    }

                    // ── Server already holds this content? ──────────────
                    // Adopt its photo instead of uploading media + thumbnail
                    // only for the server to discard one and orphan the other.
                    if (photo.serverPhotoId == null) {
                        val held = hashLookup.find(contentHash)
                        if (held is HashLookup.Held) {
                            // May delete THIS row; nothing below touches it.
                            adoptServerCopy(photo.localId, photo.filename, contentHash, held, diag)
                            adopted++
                            continue
                        }
                    }

                    // An upload needs the bytes. A triaged file was hashed earlier in
                    // this pass; if it was edited in place since, upload the bytes as
                    // they are now, under THEIR hash.
                    if (!useChunked && photoData == null) {
                        val bytes = readAllBytes(uri)
                        if (bytes == null) {
                            diag.warn(TAG, "Cannot open content URI — inaccessible", mapOf(
                                "localId" to photo.localId,
                                "filename" to photo.filename,
                                "uri" to localPath
                            ))
                            failed++
                            continue
                        }
                        photoData = bytes
                        val fresh = contentHashHex(sha256(bytes))
                        if (fresh != contentHash) {
                            diag.warn(TAG, "File changed since this pass hashed it — uploading its current bytes", mapOf(
                                "localId" to photo.localId,
                                "hashAtTriage" to contentHash,
                                "hashNow" to fresh
                            ))
                            contentHash = fresh
                            db.photoDao().setPendingPhotoHash(photo.localId, fresh)
                        }
                    }

                    // Store hash in entity for future dedup
                    db.photoDao().setPhotoHashIfMissing(photo.localId, contentHash)

                    diag.debug(TAG, "Prepared ${photo.filename} for upload", mapOf(
                        "localId" to photo.localId,
                        "filename" to photo.filename,
                        "sizeBytes" to sizeBytes.toString(),
                        "path" to (if (useChunked) "chunked-v2" else "inline-v1"),
                        "mediaType" to (photo.mediaType ?: "unknown"),
                        "mimeType" to photo.mimeType
                    ))

                    // Generate thumbnail based on media type. Thumbnails preserve
                    // the original aspect ratio (longest edge scaled to 512px) so
                    // the justified grid doesn't double-crop portrait photos. Large
                    // (chunked) media has no buffered bytes, so it decodes a
                    // downsampled thumbnail straight from the URI stream.
                    val thumbnailData = when (photo.mediaType) {
                        "video" -> generateVideoThumbnail(uri)
                        "gif" -> if (photoData != null) {
                            // For GIFs, decode first frame
                            val opts = BitmapFactory.Options().apply { inSampleSize = 1 }
                            val bitmap = BitmapFactory.decodeByteArray(photoData, 0, photoData.size, opts)
                            // fitThumbnail recycles the original if it creates a new scaled bitmap;
                            // bitmapToJpeg recycles whatever it receives — no extra recycle needed.
                            bitmapToJpeg(fitThumbnail(bitmap, 512))
                        } else generateDownsampledImageThumbnail(uri)
                        else -> if (photoData != null) {
                            // Photos: decode, apply EXIF rotation, then thumbnail
                            val bitmap = BitmapFactory.decodeByteArray(photoData, 0, photoData.size)
                            val rotated = applyExifRotation(bitmap, photoData)
                            bitmapToJpeg(fitThumbnail(rotated, 512))
                        } else generateDownsampledImageThumbnail(uri)
                    }

                    if (thumbnailData != null) {
                        diag.debug(TAG, "Generated thumbnail (${thumbnailData.size} bytes)", mapOf(
                            "localId" to photo.localId
                        ))
                    } else {
                        diag.warn(TAG, "Thumbnail generation returned null", mapOf(
                            "localId" to photo.localId,
                            "mediaType" to (photo.mediaType ?: "unknown")
                        ))
                    }

                    // Cache thumbnail locally if we were able to generate one
                    if (thumbnailData != null) {
                        val thumbPath = photoRepository.saveThumbnailToDisk(photo.localId, thumbnailData)
                        db.photoDao().updateThumbnailPath(photo.localId, thumbPath)
                    }

                    // Correct width/height for EXIF orientation before uploading.
                    // scanImages() already swaps dimensions for 90°/270° EXIF
                    // rotation, so only swap here if they still appear to be raw
                    // sensor dimensions (width > height for a portrait-EXIF photo).
                    val correctedPhoto = if (photo.mediaType == "photo") {
                        try {
                            val orient = readExifOrientation(uri, photoData)
                            val needsSwap = orient == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90
                                    || orient == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270
                                    || orient == androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSPOSE
                                    || orient == androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSVERSE
                            if (needsSwap && photo.width > 0 && photo.height > 0 && photo.width > photo.height) {
                                // Column write: a whole-row update here wiped the
                                // thumbnailPath saved just above (and the hash).
                                photo.copy(width = photo.height, height = photo.width).also {
                                    db.photoDao().updateDimensions(it.localId, it.width, it.height)
                                }
                            } else photo
                        } catch (_: Exception) { photo }
                    } else photo

                    // Upload (encrypted mode bundles thumbnail inside the
                    // encrypted payload, so we must have a thumbnail to proceed)
                    if (thumbnailData != null) {
                        diag.info(TAG, "Uploading photo (encrypted, ${if (useChunked) "chunked v2" else "inline v1"})", mapOf(
                            "localId" to correctedPhoto.localId,
                            "filename" to correctedPhoto.filename,
                            "sizeBytes" to sizeBytes.toString()
                        ))
                        if (useChunked) {
                            // Stream straight from the URI to a v2 chunked container —
                            // peak heap ≈ one 4 MiB chunk, no matter the file size.
                            photoRepository.uploadPhotoChunked(
                                correctedPhoto,
                                sizeBytes,
                                openSource = {
                                    applicationContext.contentResolver.openInputStream(uri)
                                        ?: throw java.io.IOException("Cannot open $uri for chunked upload")
                                },
                                thumbnailData = thumbnailData,
                            )
                        } else {
                            // Small media: the buffered bytes are guaranteed present
                            // on this path (useChunked == false ⇒ photoData != null).
                            val data = requireNotNull(photoData) { "inline upload path requires buffered bytes" }
                            photoRepository.uploadPhoto(correctedPhoto, data, thumbnailData)
                        }
                        uploadedHashes.add(contentHash)
                        diag.info(TAG, "Upload succeeded", mapOf(
                            "localId" to photo.localId,
                            "filename" to photo.filename
                        ))
                        uploaded++
                    } else {
                        diag.warn(TAG, "Skipping upload — requires thumbnail", mapOf(
                            "localId" to photo.localId,
                            "filename" to photo.filename
                        ))
                        failed++
                    }
                } catch (e: CancellationException) {
                    // The system stopped the pass (N11b): leave this row as it was
                    // for the next pass instead of failing it and every row after it.
                    throw e
                } catch (e: Exception) {
                    diag.error(TAG, "Upload failed: ${e.message}", mapOf(
                        "localId" to photo.localId,
                        "filename" to photo.filename,
                        "exception" to (e::class.simpleName ?: "Unknown"),
                        "errorDetail" to (e.message ?: "no message")
                    ))
                    failed++
                    // uploadPhoto already sets FAILED status internally
                }
            }

            // Belt and braces for D2: a sync running beside this pass can insert a
            // server-only row for a photo this pass registered after its targeted
            // collapse ran. One GROUP BY over the mirror, and only after real work.
            if (uploaded + adopted > 0) {
                try {
                    val healed = photoRepository.collapseAllTwins()
                    if (healed > 0) diag.info(TAG, "Collapsed $healed twin row(s) after the batch")
                } catch (e: Exception) {
                    diag.warn(TAG, "Twin sweep after batch failed: ${e.message}", emptyMap())
                }
            }

            diag.info(TAG, "Backup worker finished", mapOf(
                "uploaded" to uploaded.toString(),
                "adoptedFromServer" to adopted.toString(),
                "hashLookupDisabled" to hashLookup.disabled.toString(),
                "skipped" to skipped.toString(),
                "failed" to failed.toString(),
                "purged" to purged.toString(),
                "totalProcessed" to genuinelyPending.size.toString()
            ))

            // Refresh the server-side contribution with whatever remains queued
            // (typically 0, or leftover FAILED rows) so the unified banner total
            // reflects the drained queue instead of the pre-batch count (TODO #2).
            EncryptionContribution.report(api, applicationContext, db.photoDao().countPendingUploads())

            // Now that this batch's frames are all registered (with camera_model),
            // ask the server to timestamp-group bursts that carry no XMP BurstID
            // (Samsung et al.). Best-effort — a failure here must not fail backup.
            if (uploaded > 0) {
                try {
                    val res = api.detectBursts()
                    diag.info(TAG, "Burst detection done", mapOf(
                        "burstGroupsCreated" to res.burstGroupsCreated.toString()
                    ))
                } catch (e: Exception) {
                    diag.warn(TAG, "Burst detection request failed: ${e.message}", emptyMap())
                }
            }

            // Automatic photo-date repair (TODO §4c P2): photos the old scanner
            // stored at 1970 — secure ones included — move to the day they
            // landed. Self-throttled; best-effort, never fails the backup.
            try {
                dateRepair.autoRepairIfDue()?.let { r ->
                    diag.info(TAG, "Automatic date repair", r.toLogMap())
                }
            } catch (e: Exception) {
                diag.warn(TAG, "Automatic date repair failed: ${e.message}", mapOf(
                    "exception" to (e::class.simpleName ?: "Unknown"),
                ))
            }

            // Re-register the reactive content-URI observer so the next
            // new photo/video also triggers a backup automatically.
            val wifiOnly = prefs[KEY_WIFI_ONLY_BACKUP] ?: true
            SyncScheduler.rescheduleReactive(applicationContext, wifiOnly)

            diag.flush()
            Result.success()
        } catch (e: CancellationException) {
            // The system stopped this pass (N11b) — in the background that is
            // usually the ~10 min cap on a worker refused its foreground service.
            // Not a crash and not a retry: say how far it got, then let the
            // cancellation propagate. NonCancellable, or the line never leaves.
            val reason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stopReason else WorkInfo.STOP_REASON_UNKNOWN
            withContext(NonCancellable) {
                diag.warn(TAG, "Backup pass stopped by the system",
                    backupStopContext(reason, reached, total, uploaded, adopted))
                diag.flush()
            }
            Log.w(TAG, "Backup pass stopped by the system after $reached of $total (${stopReasonName(reason)})")
            throw e
        } catch (e: Exception) {
            diag.error(TAG, "Backup worker crashed: ${e.message}", mapOf(
                "exception" to (e::class.simpleName ?: "Unknown"),
                "errorDetail" to (e.stackTraceToString().take(1000))
            ))
            diag.flush()
            Log.e(TAG, "Backup worker failed", e)
            Result.retry()
        }
    }

    /**
     * Generate a JPEG thumbnail from a video by seeking to ~10% of duration.
     */
    private fun generateVideoThumbnail(uri: android.net.Uri): ByteArray? {
        return try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(applicationContext, uri)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            // Seek to 10% of duration, minimum 1 second
            val seekTimeUs = (maxOf(durationMs * 100, 1000_000L)) // microseconds
            val frame = retriever.getFrameAtTime(seekTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            retriever.release()

            frame?.let { bitmapToJpeg(fitThumbnail(it, 512)) }
        } catch (e: Exception) {
            Log.w(TAG, "Video thumbnail generation failed", e)
            null
        }
    }

    /**
     * Scale a bitmap so the longest edge is at most [maxEdge] pixels,
     * preserving the original aspect ratio.  Unlike ThumbnailUtils.extractThumbnail
     * (which center-crops to a square), this produces a non-square thumbnail
     * that matches the source's proportions — avoiding double-crop in the
     * justified grid.
     */
    private fun fitThumbnail(bitmap: Bitmap?, maxEdge: Int): Bitmap? {
        bitmap ?: return null
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return bitmap
        val scale = maxEdge.toFloat() / maxOf(w, h)
        if (scale >= 1f) return bitmap
        val tw = (w * scale).toInt().coerceAtLeast(1)
        val th = (h * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, tw, th, true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    /**
     * Read EXIF orientation from raw image bytes and apply the matching
     * rotation/flip to the decoded bitmap so thumbnails are correctly oriented.
     */
    private fun applyExifRotation(bitmap: Bitmap?, imageBytes: ByteArray): Bitmap? {
        bitmap ?: return null
        val orientation = try {
            ExifInterface(java.io.ByteArrayInputStream(imageBytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            return bitmap
        }
        return rotateBitmap(bitmap, orientation)
    }

    /**
     * Apply an EXIF [orientation] (rotation/flip) to [bitmap], recycling the
     * source when a new bitmap is produced. Shared by the in-memory
     * ([applyExifRotation]) and streamed ([generateDownsampledImageThumbnail])
     * thumbnail paths.
     */
    private fun rotateBitmap(bitmap: Bitmap?, orientation: Int): Bitmap? {
        bitmap ?: return null
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.setRotate(270f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            else -> return bitmap
        }
        return try {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            rotated
        } catch (_: Exception) {
            bitmap
        }
    }

    /**
     * Read EXIF orientation either from already-buffered [buffered] bytes (small
     * media) or by streaming the header from [uri] (large media) — ExifInterface
     * only reads the file head, so a multi-GB source is never buffered.
     */
    private fun readExifOrientation(uri: android.net.Uri, buffered: ByteArray?): Int {
        return try {
            val stream = if (buffered != null) {
                java.io.ByteArrayInputStream(buffered)
            } else {
                applicationContext.contentResolver.openInputStream(uri)
                    ?: return ExifInterface.ORIENTATION_NORMAL
            }
            stream.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    /**
     * Decode a downsampled, EXIF-rotated thumbnail straight from a large image's
     * URI stream — without ever holding the full-resolution bitmap (or the file
     * bytes) in memory. Two passes: bounds-only to pick an [calculateInSampleSize]
     * factor, then a sampled decode capped near 1024px before fitting to 512px.
     */
    private fun generateDownsampledImageThumbnail(uri: android.net.Uri): ByteArray? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            applicationContext.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                Log.w(TAG, "generateDownsampledImageThumbnail: could not read bounds for $uri")
                return null
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, 1024)
            }
            val sampled = applicationContext.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null
            val rotated = rotateBitmap(sampled, readExifOrientation(uri, null))
            bitmapToJpeg(fitThumbnail(rotated, 512))
        } catch (e: Exception) {
            Log.w(TAG, "generateDownsampledImageThumbnail failed for $uri", e)
            null
        }
    }

    /**
     * Largest power-of-two sample factor that keeps the decoded longest edge at or
     * above [targetMaxEdge] — the standard BitmapFactory downsample idiom.
     */
    private fun calculateInSampleSize(width: Int, height: Int, targetMaxEdge: Int): Int {
        var sample = 1
        var longest = maxOf(width, height)
        while (longest / 2 >= targetMaxEdge) {
            longest /= 2
            sample *= 2
        }
        return sample
    }

    /**
     * Resolve a media item's byte size without reading its contents. Prefers the
     * MediaStore `SIZE` column, falling back to the file-descriptor length.
     * Returns `-1` when the size can't be determined (caller treats that as the
     * conservative in-memory v1 path).
     */
    /**
     * True when the MediaStore item behind [uri] is still present. A deleted item
     * throws [java.io.FileNotFoundException]; we treat *only* that as "gone" so a
     * transient permission/IO error never purges a still-present photo. Used to
     * detect dangling PENDING/FAILED rows whose underlying file the user deleted,
     * which would otherwise re-fail (and re-log an error) on every backup pass.
     */
    private fun localMediaExists(uri: android.net.Uri): Boolean {
        return try {
            applicationContext.contentResolver.openAssetFileDescriptor(uri, "r")?.close()
            true
        } catch (_: java.io.FileNotFoundException) {
            false
        } catch (_: Exception) {
            // Unknown/transient error — assume present; the normal path will decide.
            true
        }
    }

    private fun querySize(uri: android.net.Uri): Long {
        try {
            applicationContext.contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null
            )?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) return c.getLong(idx)
            }
        } catch (e: Exception) {
            Log.w(TAG, "querySize: column query failed for $uri: ${e.message}")
        }
        return try {
            applicationContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                val len = afd.length
                if (len == android.content.res.AssetFileDescriptor.UNKNOWN_LENGTH) -1L else len
            } ?: -1L
        } catch (e: Exception) {
            Log.w(TAG, "querySize: fd length failed for $uri: ${e.message}")
            -1L
        }
    }

    /** The dedup content hash: sha256(original)[..6] as lowercase hex. */
    private fun contentHashHex(digest: ByteArray): String =
        digest.take(6).joinToString("") { "%02x".format(it) }

    private fun sha256(bytes: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)

    /** The whole file at [uri], or null when it cannot be opened. */
    private fun readAllBytes(uri: android.net.Uri): ByteArray? =
        applicationContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }

    /**
     * The backup triage's hash for [photo] (N4): streamed, never buffered, so a
     * large video costs no heap. Null when the file is gone or unreadable — the
     * upload loop then purges or fails the row exactly as before.
     */
    private fun triageHash(photo: PhotoEntity): String? {
        val uri = android.net.Uri.parse(photo.localPath ?: return null)
        if (!localMediaExists(uri)) return null
        return streamDigest(uri)?.let(::contentHashHex)
    }

    /**
     * The server already holds this content (F2): take its photo instead of
     * uploading — mark the row synced with the server's ids and collapse any row
     * that already draws the same server photo (D2). May delete the row itself.
     */
    private suspend fun adoptServerCopy(
        localId: String,
        filename: String,
        contentHash: String,
        held: HashLookup.Held,
        diag: DiagnosticLogger,
    ) {
        db.photoDao().markSynced(localId, held.photoId, held.blobId, held.thumbBlobId, contentHash)
        val removed = photoRepository.collapseTwinsOf(held.photoId)
        diag.debug(TAG, "Adopted server copy — nothing uploaded: $filename → ${held.photoId}", mapOf(
            "localId" to localId,
            "contentHash" to contentHash,
            "serverBlobId" to held.blobId,
            "twinRowsCollapsed" to removed.toString()
        ))
    }

    /**
     * Stream the full SHA-256 digest of a media item from [uri] without buffering
     * it — used to compute the dedup content hash for large media. Returns null if
     * the URI can't be opened.
     */
    private fun streamDigest(uri: android.net.Uri): ByteArray? {
        return try {
            applicationContext.contentResolver.openInputStream(uri)?.use { input ->
                val md = java.security.MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
                md.digest()
            }
        } catch (e: Exception) {
            Log.w(TAG, "streamDigest failed for $uri: ${e.message}")
            null
        }
    }

    private fun bitmapToJpeg(bitmap: Bitmap?): ByteArray? {
        bitmap ?: return null
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, stream)
        bitmap.recycle()
        return stream.toByteArray()
    }

    /**
     * Detect server reset / data loss: if the server has no encrypted photos
     * but we have locally SYNCED entries with serverBlobId, the server was
     * wiped after our last sync.  Reset those entries to PENDING (clear their
     * server IDs) so they get re-uploaded on this run.
     */
    private suspend fun reconcileSyncedWithServer(diag: DiagnosticLogger) {
        val synced = db.photoDao().getByStatus(SyncStatus.SYNCED)
        val withServerBlob = synced.filter { it.serverBlobId != null && it.localPath != null }
        if (withServerBlob.isEmpty()) return  // nothing to reconcile

        try {
            // Quick check: fetch the first page of the server's encrypted-sync.
            // If the server has zero encrypted photos, all local SYNCED entries
            // are stale.
            val page = api.encryptedSync(limit = 1)
            if (page.photos.isNotEmpty()) return  // server still has data — nothing to do

            // Server has zero photos — reset local entries
            diag.info(TAG, "Server appears empty but we have ${withServerBlob.size} SYNCED photos — resetting to PENDING for re-upload")
            for (photo in withServerBlob) {
                db.photoDao().update(photo.copy(
                    syncStatus = SyncStatus.PENDING,
                    serverBlobId = null,
                    thumbnailBlobId = null,
                    serverPhotoId = null
                ))
            }
        } catch (e: Exception) {
            diag.warn(TAG, "Reconcile check failed: ${e.message}")
            // Non-fatal — skip reconciliation this run
        }
    }

    /**
     * One-time repair: scan all SYNCED photos in the local DB, read EXIF
     * orientation from the original file, and correct width/height if the
     * raw pixel dimensions were stored instead of display dimensions.
     * Sends corrected dimensions to the server in a batch update.
     */
    private suspend fun repairExifDimensions(diag: DiagnosticLogger) {
        val prefs = dataStore.data.first()
        val alreadyDone = prefs[EXIF_DIM_REPAIR_DONE] ?: false
        if (alreadyDone) return

        diag.info(TAG, "Starting one-time EXIF dimension repair")

        val synced = db.photoDao().getByStatus(SyncStatus.SYNCED)
        val photosToFix = synced.filter {
            it.localPath != null && it.serverBlobId != null
                    && it.mediaType == "photo"
                    && it.width > 0 && it.height > 0
        }

        if (photosToFix.isEmpty()) {
            diag.info(TAG, "EXIF dimension repair: no photos to check")
            dataStore.edit { it[EXIF_DIM_REPAIR_DONE] = true }
            return
        }

        val serverUpdates = mutableListOf<com.simplephotos.data.remote.dto.DimensionUpdateItem>()

        for (photo in photosToFix) {
            try {
                val uri = android.net.Uri.parse(photo.localPath)
                val inputStream = applicationContext.contentResolver.openInputStream(uri) ?: continue
                val bytes = inputStream.use { it.readBytes() }

                val exif = ExifInterface(java.io.ByteArrayInputStream(bytes))
                val orient = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
                val needsSwap = orient == ExifInterface.ORIENTATION_ROTATE_90
                        || orient == ExifInterface.ORIENTATION_ROTATE_270
                        || orient == ExifInterface.ORIENTATION_TRANSPOSE
                        || orient == ExifInterface.ORIENTATION_TRANSVERSE

                if (needsSwap && photo.width > photo.height) {
                    // Width/height are currently raw pixels (W > H for a portrait
                    // EXIF photo); swap to display dimensions
                    val corrected = photo.copy(width = photo.height, height = photo.width)
                    db.photoDao().update(corrected)
                    serverUpdates.add(
                        com.simplephotos.data.remote.dto.DimensionUpdateItem(
                            blobId = photo.serverBlobId,
                            width = corrected.width,
                            height = corrected.height
                        )
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "EXIF dim repair: failed for ${photo.filename}: ${e.message}")
            }
        }

        // Batch-send to server
        if (serverUpdates.isNotEmpty()) {
            try {
                val resp = api.batchUpdateDimensions(
                    com.simplephotos.data.remote.dto.BatchDimensionUpdateRequest(serverUpdates)
                )
                diag.info(TAG, "EXIF dimension repair: fixed ${serverUpdates.size} locally, ${resp.updated} on server")
            } catch (e: Exception) {
                diag.warn(TAG, "EXIF dimension repair: server update failed: ${e.message}")
                // Don't mark as done so it retries next time
                return
            }
        } else {
            diag.info(TAG, "EXIF dimension repair: all dimensions already correct")
        }

        dataStore.edit { it[EXIF_DIM_REPAIR_DONE] = true }
    }
}

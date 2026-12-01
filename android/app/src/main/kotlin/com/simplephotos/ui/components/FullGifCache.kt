/**
 * Full GIFs for grid tiles whose thumbnail is a still (G, TODO.md §4f).
 *
 * A phone-uploaded GIF's thumbnail is its JPEG first frame (N10), so a grid
 * can only animate it from the full file. This decrypts each such GIF ONCE to
 * `cacheDir/gif_full/<blobId>.gif` and hands later tiles the file. That is the
 * same plaintext-on-disk class as the thumbnails the app already keeps for the
 * main gallery; SECURE items never come here (they have their own in-memory,
 * session-only cache — `SecureThumbCache`).
 *
 * Bounded: [FullGifStore.MAX_IN_FLIGHT] downloads at once, one per blob even
 * when many tiles ask, and a byte budget enforced oldest-first after each add.
 */
package com.simplephotos.ui.components

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.simplephotos.data.repository.PhotoRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "FullGifCache"

/**
 * The cache proper, free of Android so it is JVM-testable: a directory, a byte
 * budget and a download function.
 */
class FullGifStore(
    private val dir: File,
    private val budgetBytes: Long,
    private val download: suspend (blobId: String, out: File) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val gate = Semaphore(MAX_IN_FLIGHT)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<File?>>()

    /** The cached file for [blobId] if present — no download. */
    fun peek(blobId: String): File? = fileFor(blobId)?.takeIf { it.isFile && it.length() > 0 }

    /**
     * The full GIF for [blobId], downloading it if needed. Null when it cannot
     * be had (refused id, failed download, not a GIF) — the tile keeps its still.
     */
    suspend fun get(blobId: String): File? {
        peek(blobId)?.let { it.setLastModified(System.currentTimeMillis()); return it }
        val target = fileFor(blobId) ?: return null
        val mine = CompletableDeferred<File?>()
        // One download per blob: later callers wait on the first one's result.
        inFlight.putIfAbsent(blobId, mine)?.let { return it.await() }
        var result: File? = null
        try {
            result = gate.withPermit { fetch(blobId, target) }
        } finally {
            // Waiters get the file, or null when this caller was cancelled
            // (they keep their still; the next composition retries).
            inFlight.remove(blobId, mine)
            mine.complete(result)
        }
        return result
    }

    private suspend fun fetch(blobId: String, target: File): File? {
        dir.mkdirs()
        val part = File(dir, "${target.name}.part")
        return try {
            download(blobId, part)
            if (!isGif(part)) {
                log("blob $blobId is not a GIF (${part.length()} bytes); tile keeps its still")
                part.delete()
                return null
            }
            if (!part.renameTo(target)) {
                log("could not move ${part.name} into place; tile keeps its still")
                part.delete()
                return null
            }
            trim()
            target
        } catch (e: CancellationException) {
            part.delete()
            throw e
        } catch (e: Exception) {
            log("download failed for $blobId: ${e.message}")
            part.delete()
            null
        }
    }

    /**
     * Delete the oldest cached GIFs until the cache fits [budgetBytes]. Only
     * ever touches `*.gif` files directly inside [dir]; logs what it removed.
     */
    fun trim() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".gif") && f.parentFile == dir }
            ?: return
        val plan = trimPlan(files.map { CachedGif(it.name, it.length(), it.lastModified()) }, budgetBytes)
        if (plan.isEmpty()) return
        var freed = 0L
        var removed = 0
        for (name in plan) {
            val f = File(dir, name)
            val size = f.length()
            if (f.delete()) { freed += size; removed++ }
        }
        log("trimmed $removed of ${plan.size} cached GIF(s), freed $freed bytes (budget $budgetBytes)")
    }

    /** `<dir>/<blobId>.gif`, or null for an id that is not a plain token (path guard). */
    private fun fileFor(blobId: String): File? {
        if (!SAFE_ID.matches(blobId)) {
            log("refusing blob id that is not a plain token: ${blobId.take(40)}")
            return null
        }
        return File(dir, "$blobId.gif")
    }

    companion object {
        const val MAX_IN_FLIGHT = 2
        private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,128}$")

        private fun isGif(f: File): Boolean {
            if (f.length() < 6) return false
            val head = ByteArray(3)
            f.inputStream().use { it.read(head) }
            return head[0] == 'G'.code.toByte() && head[1] == 'I'.code.toByte() && head[2] == 'F'.code.toByte()
        }
    }
}

data class CachedGif(val name: String, val size: Long, val lastModified: Long)

/** Names to delete, oldest first, until the rest fit [budgetBytes]. Pure. */
fun trimPlan(files: List<CachedGif>, budgetBytes: Long): List<String> {
    var total = files.sumOf { it.size }
    if (total <= budgetBytes) return emptyList()
    val out = mutableListOf<String>()
    for (f in files.sortedBy { it.lastModified }) {
        if (total <= budgetBytes) break
        out += f.name
        total -= f.size
    }
    return out
}

@Singleton
class FullGifCache @Inject constructor(
    @ApplicationContext context: Context,
    photoRepository: PhotoRepository,
) {
    val store = FullGifStore(
        dir = File(context.cacheDir, DIR_NAME),
        budgetBytes = BUDGET_BYTES,
        download = { blobId, out -> photoRepository.downloadAndDecryptBlobToFile(blobId, out) },
        log = { Log.w(TAG, it) },
    )

    companion object {
        /** Under `cacheDir`; logout deletes it (`AuthRepository.wipeLocalAccount`). */
        const val DIR_NAME = "gif_full"

        /** Room for a few hundred typical GIFs; the OS may also clear cacheDir. */
        const val BUDGET_BYTES = 256L * 1024 * 1024
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface FullGifCacheEntryPoint {
    fun fullGifCache(): FullGifCache
}

/**
 * The Coil model a grid tile should load: animates GIFs wherever any source
 * can (see [GifTileSource]); otherwise [fallback] — the tile's normal model.
 * A [GifTileSource.NeedsFull] tile shows [fallback] (its still) until the full
 * GIF is on disk.
 */
@Composable
fun rememberGridImageModel(
    mediaType: String?,
    localPath: String?,
    thumbnailPath: String?,
    serverBlobId: String?,
    fallback: Any?,
): Any? {
    val source = remember(mediaType, localPath, thumbnailPath, serverBlobId) {
        GifTileSource.resolve(mediaType, localPath, thumbnailPath, serverBlobId)
    }
    return when (source) {
        is GifTileSource.Local -> remember(source.path) { android.net.Uri.parse(source.path) }
        is GifTileSource.AnimatedThumb -> remember(source.path) { File(source.path) }
        is GifTileSource.NotAnimatable -> fallback
        is GifTileSource.NeedsFull -> {
            val context = LocalContext.current
            val store = remember(context) {
                EntryPointAccessors.fromApplication(
                    context.applicationContext,
                    FullGifCacheEntryPoint::class.java,
                ).fullGifCache().store
            }
            var full by remember(source.serverBlobId) { mutableStateOf(store.peek(source.serverBlobId)) }
            LaunchedEffect(source.serverBlobId) {
                if (full == null) full = withContext(Dispatchers.IO) { store.get(source.serverBlobId) }
            }
            full ?: fallback
        }
    }
}

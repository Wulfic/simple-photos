/**
 * ExoPlayer [DataSource] that plays encrypted media blobs by fetching and
 * decrypting only the frames the player actually reads — instead of downloading
 * and decrypting the whole file to a temp file before playback could begin.
 *
 * That old whole-file path is exactly why issue #17 happened: a large video had
 * to be fully downloaded + decrypted (multi-gigabyte, cache-filling, slow or
 * OOM) before the first frame, and even a small video waited on the full
 * download before it could start.
 *
 * A `spblob://<blobId>` URI routes here; any other scheme (`file://`,
 * `content://` for local originals / motion trailers) delegates to a standard
 * [DefaultDataSource].
 *
 * ## Two ways to read a blob (O11)
 *
 * 1. **Server stream** (default): `GET /api/blobs/{id}/stream` through the app's
 *    own OkHttp client — the server decrypts and serves plaintext with Range, and
 *    ExoPlayer reads it as one continuous HTTP body with its normal read-ahead.
 *    The client's interceptor supplies the server address, the bearer token and
 *    the secure-album unlock token; its authenticator refreshes a token that
 *    expires mid-video. This is the only path for the Secure Gallery's videos.
 * 2. **Client-side frames** (fallback, only when the server answers 404 — an
 *    APK newer than its server): fetch encrypted v2 frames by Range and decrypt
 *    here, one blocking 4 MiB request per frame with no read-ahead — the reason
 *    the regular viewer still felt slow. v1 monolithic blobs (< 32 MiB) decrypt
 *    once into memory, bounded by the v2 threshold.
 */
package com.simplephotos.ui.screens.viewer

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.simplephotos.crypto.ChunkedBlob
import com.simplephotos.crypto.ChunkedRandomReader
import com.simplephotos.data.repository.EncryptedBlobStream
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import java.io.IOException

@UnstableApi
class MediaBlobDataSource(
    context: Context,
    private val blobStream: EncryptedBlobStream,
    httpClient: Call.Factory,
) : BaseDataSource(/* isNetwork = */ true) {

    companion object {
        const val SCHEME = "spblob"
        private const val TAG = "MediaBlobDataSource"

        /** Build a `spblob://<blobId>` URI for the encrypted-blob streaming path. */
        fun uriFor(blobId: String): Uri = Uri.parse("$SCHEME://$blobId")

        /**
         * The stream route for [blobId]. The host is the app-wide placeholder —
         * the client's interceptor rewrites scheme/host/port to the configured
         * server, exactly as for every Retrofit call (`baseUrl("http://localhost/")`).
         */
        fun streamUrlFor(blobId: String): Uri =
            Uri.parse("http://localhost/api/blobs/${Uri.encode(blobId)}/stream")

        /**
         * Whether an HTTP failure of the stream route means "this server has no
         * such route" (fall back to client-side frames) rather than a real
         * error. Only 404 qualifies: a 401/403 is auth — the fallback would hit
         * the same gate — and anything else is the server failing, not absent.
         */
        fun shouldFallBack(e: IOException): Boolean =
            e is HttpDataSource.InvalidResponseCodeException && e.responseCode == 404
    }

    // Delegate for non-spblob URIs (local file:// originals, motion trailers, …).
    private val defaultSource: DataSource = DefaultDataSource.Factory(context).createDataSource()
    private var usingDefault = false

    // The server stream (path 1). Same client as the API ⇒ same auth + host.
    private val httpSource: DataSource = OkHttpDataSource.Factory(httpClient).createDataSource()
    private var usingHttp = false
    // The blob whose stream route 404'd: its later opens (every seek) skip
    // straight to frames instead of paying a failed request each time.
    private var noStreamFor: String? = null

    private var uri: Uri? = null

    // Resolved geometry, cached by blob id so a seek (close→open) neither
    // re-probes the header nor — critically for v1 — re-downloads the whole blob.
    private var resolvedBlobId: String? = null
    private var reader: ChunkedRandomReader? = null
    private var v1Plain: ByteArray? = null
    private var plaintextTotal: Long = 0

    // Per-open cursor.
    private var position: Long = 0
    private var bytesRemaining: Long = 0

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        if (!SCHEME.equals(dataSpec.uri.scheme, ignoreCase = true)) {
            usingDefault = true
            return defaultSource.open(dataSpec)
        }
        usingDefault = false

        val blobId = dataSpec.uri.host?.takeIf { it.isNotEmpty() }
            ?: throw IOException("spblob URI missing blob id: ${dataSpec.uri}")

        if (noStreamFor != blobId) {
            try {
                val length = httpSource.open(dataSpec.buildUpon().setUri(streamUrlFor(blobId)).build())
                usingHttp = true
                return length
            } catch (e: IOException) {
                // The caller closes THIS source after a failed open, which does
                // not reach the delegate — release it here.
                try {
                    httpSource.close()
                } catch (closeErr: IOException) {
                    Log.w(TAG, "closing failed stream for $blobId", closeErr)
                }
                if (!shouldFallBack(e)) {
                    Log.e(TAG, "stream open failed for $blobId at ${dataSpec.position}", e)
                    throw e
                }
                Log.w(TAG, "no stream route (404) for $blobId — decrypting frames on the device")
                noStreamFor = blobId
            }
        }
        usingHttp = false
        transferInitializing(dataSpec)

        if (blobId != resolvedBlobId) {
            resolveGeometry(blobId)
            resolvedBlobId = blobId
        }

        position = dataSpec.position
        bytesRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            plaintextTotal - position
        } else {
            dataSpec.length
        }
        if (bytesRemaining < 0) {
            throw IOException("open position ${dataSpec.position} beyond media length $plaintextTotal")
        }

        transferStarted(dataSpec)
        return bytesRemaining
    }

    /** Probe the header (magic + metadata length) and set up the reader (v2) or
     *  the whole-file plaintext (v1). Blocking — runs on ExoPlayer's loader thread. */
    private fun resolveGeometry(blobId: String) {
        reader = null
        v1Plain = null
        // 12 bytes = MAGIC(8) + metaLen:u32(4); the 206 Content-Range gives the total.
        val probe = runBlocking { blobStream.fetchRange(blobId, 0, 11) }
        val head = probe.bytes
        if (ChunkedBlob.isChunked(head, head.size)) {
            val metaLen = ChunkedBlob.readU32BE(head, ChunkedBlob.MAGIC_SIZE)
            val chunksStart = ChunkedBlob.chunksStart(metaLen)
            plaintextTotal = ChunkedBlob.plaintextTotalOf(probe.encryptedTotal, chunksStart)
            reader = ChunkedRandomReader(
                chunksStart = chunksStart,
                plaintextTotal = plaintextTotal,
                fetchBlock = { off, len ->
                    runBlocking { blobStream.fetchRange(blobId, off, off + len - 1).bytes }
                },
                decryptFrame = { frame -> blobStream.decryptFrame(frame) },
            )
        } else {
            // v1 monolithic (< 32 MiB) — no per-frame seeking; decrypt once.
            val plain = runBlocking { blobStream.fetchWholePlaintext(blobId) }
            v1Plain = plain
            plaintextTotal = plain.size.toLong()
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (usingDefault) return defaultSource.read(buffer, offset, length)
        if (usingHttp) return httpSource.read(buffer, offset, length)
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val toRead = minOf(length.toLong(), bytesRemaining).toInt()
        val n = readPlaintext(position, buffer, offset, toRead)
        if (n < 0) return C.RESULT_END_OF_INPUT

        position += n
        bytesRemaining -= n
        bytesTransferred(n)
        return n
    }

    private fun readPlaintext(pos: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
        reader?.let { return it.readInto(pos, dst, dstOffset, length) }
        val plain = v1Plain ?: return -1
        if (pos >= plain.size) return -1
        val n = minOf(length.toLong(), plain.size - pos).toInt()
        System.arraycopy(plain, pos.toInt(), dst, dstOffset, n)
        return n
    }

    override fun getUri(): Uri? = when {
        usingDefault -> defaultSource.uri
        else -> uri
    }

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (usingHttp) httpSource.responseHeaders else emptyMap()

    override fun close() {
        val wasDefault = usingDefault
        val wasHttp = usingHttp
        try {
            if (wasDefault) defaultSource.close()
            if (wasHttp) httpSource.close()
        } finally {
            uri = null
            position = 0
            bytesRemaining = 0
            usingDefault = false
            usingHttp = false
            // Keep resolved geometry cached across close→open so seeks are cheap;
            // it is dropped when a different blob opens or the instance is GC'd.
            if (!wasDefault && !wasHttp) transferEnded()
        }
    }

    @UnstableApi
    class Factory(
        private val context: Context,
        private val blobStream: EncryptedBlobStream,
        private val httpClient: Call.Factory,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            MediaBlobDataSource(context, blobStream, httpClient)
    }
}

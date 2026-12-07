package com.simplephotos.ui.screens.viewer

import android.app.Application
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.simplephotos.data.repository.BlobRange
import com.simplephotos.data.repository.EncryptedBlobStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * O11: encrypted video plays from the server's `/api/blobs/{id}/stream` through
 * the app's HTTP client, and falls back to on-device frame decryption ONLY when
 * the server has no such route (404) — never on an auth failure.
 *
 * The HTTP client is an in-memory interceptor: every request is recorded and
 * answered with a canned response, so no socket is opened.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MediaBlobDataSourceTest {

    private val requests = mutableListOf<Request>()

    private fun client(code: Int, body: ByteArray = ByteArray(0)): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests += req
            val builder = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("x")
                .body(body.toResponseBody("video/mp4".toMediaType()))
            if (code == 206) {
                builder.header("Content-Range", "bytes 100-${100 + body.size - 1}/${100 + body.size}")
            }
            builder.build()
        }.build()

    /** Device-side path: a v1 blob (no v2 magic), served whole by [fetchWholePlaintext]. */
    private class FakeFrames(private val plain: ByteArray) : EncryptedBlobStream {
        var calls = 0
        override suspend fun fetchRange(blobId: String, start: Long, endInclusive: Long): BlobRange {
            calls++
            return BlobRange(ByteArray(12) { 1 }, 1_000)
        }
        override fun decryptFrame(frame: ByteArray): ByteArray = frame
        override suspend fun fetchWholePlaintext(blobId: String): ByteArray {
            calls++
            return plain
        }
    }

    private fun source(http: OkHttpClient, frames: FakeFrames) = MediaBlobDataSource(
        RuntimeEnvironment.getApplication(), frames, http,
    )

    private fun readAll(ds: MediaBlobDataSource, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = ds.read(out, off, n - off)
            if (r < 0) break
            off += r
        }
        return out.copyOf(off)
    }

    @Test
    fun `opens the server stream at the requested position`() {
        val body = ByteArray(50) { it.toByte() }
        val frames = FakeFrames(ByteArray(0))
        val ds = source(client(206, body), frames)

        ds.open(DataSpec.Builder().setUri(MediaBlobDataSource.uriFor("abc")).setPosition(100).build())
        assertArrayEquals(body, readAll(ds, body.size))
        ds.close()

        assertEquals(1, requests.size)
        assertEquals("/api/blobs/abc/stream", requests[0].url.encodedPath)
        assertEquals("bytes=100-", requests[0].header("Range"))
        assertEquals("the device decrypted nothing", 0, frames.calls)
    }

    @Test
    fun `a 404 falls back to device frames, once per blob`() {
        val plain = ByteArray(40) { (it * 3).toByte() }
        val frames = FakeFrames(plain)
        val ds = source(client(404), frames)

        ds.open(DataSpec(MediaBlobDataSource.uriFor("old-server")))
        assertArrayEquals(plain, readAll(ds, plain.size))
        ds.close()
        // A seek re-opens: no second doomed request to the missing route.
        ds.open(DataSpec.Builder().setUri(MediaBlobDataSource.uriFor("old-server")).setPosition(10).build())
        ds.close()

        assertEquals(1, requests.size)
        assertTrue(frames.calls > 0)
    }

    @Test
    fun `an auth failure is an error, not a fallback`() {
        val frames = FakeFrames(ByteArray(10))
        val ds = source(client(401), frames)
        try {
            ds.open(DataSpec(MediaBlobDataSource.uriFor("secure")))
            fail("a 401 must surface to the player")
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            assertEquals(401, e.responseCode)
        } finally {
            ds.close()
        }
        assertEquals(0, frames.calls)
    }

    @Test
    fun `non-spblob uris never touch the network`() {
        val frames = FakeFrames(ByteArray(0))
        val ds = source(client(206, ByteArray(1)), frames)
        val f = java.io.File.createTempFile("mbds_", ".mp4").apply {
            writeBytes(ByteArray(8) { 9 })
            deleteOnExit()
        }
        ds.open(DataSpec(Uri.fromFile(f)))
        assertArrayEquals(ByteArray(8) { 9 }, readAll(ds, 8))
        ds.close()
        assertEquals(0, requests.size)
    }
}

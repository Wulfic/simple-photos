package com.simplephotos.data.remote

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O7. Live 12-03 10:27Z: an hour into a Secure Gallery session the phone made
 * 30 `/auth/refresh` calls in 28 s while its access token was still valid —
 * every secure thumbnail's gallery-token 401 was read as an expired session.
 * A 401 the server marks as gallery-locked must never refresh the session.
 */
class UnauthorizedPolicyTest {

    private fun unauthorized(
        galleryLocked: Boolean,
        galleryToken: String? = "sec_1_old",
        retried: Boolean = false,
    ): Response {
        val request = Request.Builder()
            .url("http://server/api/blobs/b1/thumb")
            .header("Authorization", "Bearer access-0")
            .apply { galleryToken?.let { header(GalleryTokenHolder.TOKEN_HEADER, it) } }
            .apply { if (retried) header(UnauthorizedPolicy.RETRY_MARKER, "true") }
            .build()
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .apply { if (galleryLocked) header(GalleryTokenHolder.LOCKED_HEADER, "1") }
            .build()
    }

    private class Spy {
        val refreshedWith = mutableListOf<String?>()
        val locked = mutableListOf<String?>()
        fun refresh(access: String?): String? { refreshedWith += access; return "access-1" }
        fun lock(token: String?) { locked += token }
    }

    @Test
    fun `a gallery-locked 401 never refreshes the session and reports the token it carried`() {
        val spy = Spy()
        val retry = UnauthorizedPolicy.retryRequest(unauthorized(galleryLocked = true), spy::refresh, spy::lock)
        assertNull("the 401 must stand", retry)
        assertEquals("no /auth/refresh for a gallery 401", emptyList<String?>(), spy.refreshedWith)
        assertEquals(listOf<String?>("sec_1_old"), spy.locked)
    }

    @Test
    fun `a gallery-locked 401 with no token sent reports null`() {
        val spy = Spy()
        UnauthorizedPolicy.retryRequest(unauthorized(galleryLocked = true, galleryToken = null), spy::refresh, spy::lock)
        assertEquals(listOf<String?>(null), spy.locked)
        assertTrue(spy.refreshedWith.isEmpty())
    }

    @Test
    fun `thirty marked 401s cost zero refreshes`() {
        val spy = Spy()
        repeat(30) { UnauthorizedPolicy.retryRequest(unauthorized(galleryLocked = true), spy::refresh, spy::lock) }
        assertTrue(spy.refreshedWith.isEmpty())
        assertEquals(30, spy.locked.size)
    }

    @Test
    fun `a plain 401 still refreshes and retries once with the new access token`() {
        val spy = Spy()
        val retry = UnauthorizedPolicy.retryRequest(unauthorized(galleryLocked = false), spy::refresh, spy::lock)
        assertEquals(listOf<String?>("access-0"), spy.refreshedWith)
        assertEquals("Bearer access-1", retry?.header("Authorization"))
        assertEquals("true", retry?.header(UnauthorizedPolicy.RETRY_MARKER))
        assertTrue(spy.locked.isEmpty())
    }

    @Test
    fun `a plain 401 on the retry gives up without another refresh`() {
        val spy = Spy()
        val retry = UnauthorizedPolicy.retryRequest(
            unauthorized(galleryLocked = false, retried = true), spy::refresh, spy::lock,
        )
        assertNull(retry)
        assertTrue(spy.refreshedWith.isEmpty())
    }
}

package com.simplephotos.data.remote

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * In-memory holder for the secure-gallery unlock token.
 *
 * When the user unlocks their secure albums (re-entering the account
 * password), the server returns a short-lived token. The server now requires
 * that token to serve secure-album media via the generic photo/blob endpoints,
 * so the OkHttp auth interceptor attaches it as the `X-Gallery-Token` header on
 * every request that doesn't carry one already (harmless for non-secure
 * endpoints, which the server ignores).
 *
 * Kept in memory only — session-scoped, cleared on process death, on logout and
 * when the Secure Gallery that published it goes away — which mirrors the web
 * client's use of `sessionStorage` for the same token.
 *
 * O7: the server marks a refused gallery token with [LOCKED_HEADER]. The 401
 * authenticator reports those here ([reportRejected]) instead of refreshing the
 * account session; the Secure Gallery listens on [rejected] and drops back to
 * its unlock gate.
 */
object GalleryTokenHolder {
    /** Response header the server sets on every gallery-token 401 (O7). */
    const val LOCKED_HEADER = "X-Gallery-Locked"
    const val TOKEN_HEADER = "X-Gallery-Token"

    @Volatile
    var token: String? = null

    /** Drop [expected] — only if it is still the published token (another window may own a newer one). */
    @Synchronized
    fun clearIfCurrent(expected: String?) {
        if (expected != null && token == expected) token = null
    }

    private val _rejected = MutableSharedFlow<String?>(extraBufferCapacity = 16)

    /** The gallery token each marked 401 was sent with (null = none was sent). */
    val rejected: SharedFlow<String?> = _rejected.asSharedFlow()

    /** Called from an OkHttp thread: must not block, so it never suspends. */
    fun reportRejected(sentToken: String?) {
        _rejected.tryEmit(sentToken)
    }
}

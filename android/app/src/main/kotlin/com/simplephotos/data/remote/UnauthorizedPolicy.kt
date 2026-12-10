package com.simplephotos.data.remote

import android.util.Log
import okhttp3.Request
import okhttp3.Response

/**
 * What the OkHttp authenticator does with one 401 (pure: the refresh and the
 * gallery signal are injected, so it is JVM-tested).
 *
 * Two different things answer 401:
 *  - the ACCOUNT session (expired access token) ⇒ refresh it and retry once;
 *  - the secure-gallery gate (unlock token missing/expired), marked by the
 *    server with [GalleryTokenHolder.LOCKED_HEADER] ⇒ the account session is
 *    fine; refreshing it fixes nothing. Report it and let the 401 stand.
 *
 * O7: before the marker existed, an hour into a Secure Gallery session every
 * secure thumbnail 401'd, and each one refreshed the account session — 30
 * `/auth/refresh` calls in 28 s on the owner's phone (12-03 10:27Z), with the
 * tiles still broken afterwards.
 */
object UnauthorizedPolicy {
    private const val TAG = "UnauthorizedPolicy"
    const val RETRY_MARKER = "X-Retry-After-Refresh"

    /**
     * @param refresh given the access token the request was sent with, the
     *   access token to retry with, or null to give up ([SessionRefresher.authenticate]).
     * @param onGalleryLocked receives the gallery token the refused request carried.
     * @return the request to retry, or null to deliver the 401.
     */
    fun retryRequest(
        response: Response,
        refresh: (requestAccess: String?) -> String?,
        onGalleryLocked: (sentGalleryToken: String?) -> Unit,
    ): Request? {
        val request = response.request
        if (response.header(GalleryTokenHolder.LOCKED_HEADER) != null) {
            val sent = request.header(GalleryTokenHolder.TOKEN_HEADER)
            Log.w(TAG, "Secure gallery token refused (${request.url.encodedPath}); not refreshing the session")
            onGalleryLocked(sent)
            return null
        }
        if (request.header(RETRY_MARKER) != null) return null
        val requestAccess = request.header("Authorization")?.removePrefix("Bearer ")?.trim()
        return refresh(requestAccess)?.let { access ->
            request.newBuilder()
                .header("Authorization", "Bearer $access")
                .header(RETRY_MARKER, "true")
                .build()
        }
    }
}

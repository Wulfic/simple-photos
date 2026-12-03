package com.simplephotos.data.remote

/**
 * When the Secure Gallery trades its unlock token for a fresh one (O7). Pure,
 * so it is JVM-tested.
 *
 * The server's token expires [TTL_SECS] after issue and can be renewed only
 * while still valid. The owner's rule (12-03): stay unlocked while the gallery
 * is in use, lock after about an hour unused. The screen renews only while it
 * is STARTED (on screen, app in front), checking every [CHECK_INTERVAL_MS] and
 * renewing a token held for [RENEW_AFTER_MS] — so the idle lock lands 50–60 min
 * after the gallery was last open, and an in-use token never reaches expiry.
 *
 * Age is measured from when THIS device received the token, on a monotonic
 * clock (`SystemClock.elapsedRealtime`), not from the token's server-side
 * `issued_at`: a phone clock that disagrees with the server's must not decide
 * when to renew. A token past the TTL is still "due" — the renewal is refused
 * with the marked 401, which is exactly what locks the gallery promptly.
 *
 * Mirrors `server/src/gallery/secure_token.rs::TOKEN_TTL_SECS` and the web's
 * `utils/galleryToken.ts`.
 */
object GalleryTokenRenewal {
    const val TTL_SECS = 3600L
    const val RENEW_AFTER_MS = 10 * 60_000L
    const val CHECK_INTERVAL_MS = 60_000L

    /** True when a token received at [obtainedAtMs] should be renewed at [nowMs]. */
    fun isDue(obtainedAtMs: Long, nowMs: Long): Boolean = nowMs - obtainedAtMs >= RENEW_AFTER_MS
}

/**
 * Load-with-retry for screen sections that must not silently vanish (N7).
 *
 * The Albums screen's People / Pets / Memories / Trips sections loaded once
 * inside `catch (_: Exception) {}`: a failed request (the server 500'd while
 * processing) dropped the section with nothing logged and no second try. This
 * reports every failure and retries after each delay; the caller keeps whatever
 * it last showed. Mirrors web's `utils/loadWithRetry.ts`.
 */
package com.simplephotos.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Waits between attempts: a server busy with a processing pass gets ~1.5 min. */
val SECTION_RETRY_DELAYS_MS: List<Long> = listOf(5_000L, 20_000L, 60_000L)

/**
 * Return [load]'s value, retrying after each of [delaysMs] on failure; null
 * after the last failure. [onError] sees every failure — it is the only record.
 *
 * Cancellation is NOT a failure: it propagates untouched, so leaving the screen
 * stops the retries instead of logging them as errors (N11b: catch-all blocks
 * that swallowed cancellation turned a system stop into failed rows).
 */
suspend fun <T> loadWithRetry(
    delaysMs: List<Long> = SECTION_RETRY_DELAYS_MS,
    sleep: suspend (Long) -> Unit = { delay(it) },
    onError: (error: Exception, attempt: Int, willRetry: Boolean) -> Unit,
    load: suspend () -> T,
): T? {
    for (attempt in 1..delaysMs.size + 1) {
        try {
            return load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val willRetry = attempt <= delaysMs.size
            onError(e, attempt, willRetry)
            if (!willRetry) return null
            sleep(delaysMs[attempt - 1])
        }
    }
    return null
}

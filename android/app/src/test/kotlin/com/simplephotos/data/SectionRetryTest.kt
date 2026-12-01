package com.simplephotos.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** N7: discover sections retry and report instead of vanishing silently. */
class SectionRetryTest {

    private val sleeps = mutableListOf<Long>()
    private val errors = mutableListOf<Triple<String, Int, Boolean>>()
    private val sleep: suspend (Long) -> Unit = { sleeps += it }
    private val onError: (Exception, Int, Boolean) -> Unit =
        { e, attempt, willRetry -> errors += Triple(e.message.orEmpty(), attempt, willRetry) }

    private fun flaky(failures: Int): suspend () -> List<String> {
        var calls = 0
        return {
            calls++
            if (calls <= failures) throw IOException("HTTP 500 #$calls")
            listOf("alice")
        }
    }

    @Test
    fun `a first success reports nothing`() = runBlocking {
        assertEquals(listOf("alice"), loadWithRetry(sleep = sleep, onError = onError, load = flaky(0)))
        assertTrue(errors.isEmpty())
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun `a busy server recovers, and each failure is reported`() = runBlocking {
        assertEquals(listOf("alice"), loadWithRetry(sleep = sleep, onError = onError, load = flaky(2)))
        assertEquals(
            listOf(Triple("HTTP 500 #1", 1, true), Triple("HTTP 500 #2", 2, true)),
            errors
        )
        assertEquals(listOf(5_000L, 20_000L), sleeps)
    }

    @Test
    fun `it gives up after the last delay and says so`() = runBlocking {
        assertNull(loadWithRetry(sleep = sleep, onError = onError, load = flaky(99)))
        assertEquals(SECTION_RETRY_DELAYS_MS.size + 1, errors.size)
        assertEquals(false, errors.last().third)
        assertEquals(SECTION_RETRY_DELAYS_MS, sleeps)
    }

    @Test
    fun `an empty list is a success`() = runBlocking {
        assertEquals(emptyList<String>(), loadWithRetry(sleep = sleep, onError = onError) { emptyList<String>() })
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `leaving the screen cancels instead of logging a failure`() = runBlocking {
        try {
            loadWithRetry<List<String>>(sleep = sleep, onError = onError) {
                throw CancellationException("screen closed")
            }
            fail("cancellation was swallowed")
        } catch (e: CancellationException) {
            assertEquals("screen closed", e.message)
        }
        assertTrue("cancellation was reported as an error: $errors", errors.isEmpty())
    }
}

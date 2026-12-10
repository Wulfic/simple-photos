package com.simplephotos.ui.screens.securegallery

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pins [SecureThumbCache] (N3, TODO §4e): the live secure grid re-downloaded and
 * re-decrypted every thumbnail on every scroll-back, with no sharing and no
 * limit. Each test names the property the grid relies on.
 */
class SecureThumbCacheTest {

    private fun cache(budget: Long = 1_000, concurrency: Int = 4) = SecureThumbCache(
        budgetBytes = budget,
        concurrency = concurrency,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    private fun bytes(n: Int, fill: Int = 1) = ByteArray(n) { fill.toByte() }

    /** Poll until [cond] holds (the loads run on Dispatchers.Default). */
    private suspend fun eventually(cond: () -> Boolean) = withTimeout(5_000) {
        while (!cond()) delay(5)
    }

    @Test
    fun scrolling_back_hits_the_cache_instead_of_loading_again() = runBlocking {
        val c = cache()
        val calls = AtomicInteger()
        val first = c.getOrLoad("a") { calls.incrementAndGet(); bytes(10) }
        val again = c.getOrLoad("a") { calls.incrementAndGet(); bytes(99) }
        assertEquals(1, calls.get())
        assertArrayEquals(first, again)
    }

    @Test
    fun two_tiles_showing_one_item_load_it_once() = runBlocking {
        val c = cache()
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val loader: suspend () -> ByteArray = { calls.incrementAndGet(); gate.await(); bytes(5) }
        val a = async(Dispatchers.Default) { c.getOrLoad("same", loader) }
        val b = async(Dispatchers.Default) { c.getOrLoad("same", loader) }
        eventually { calls.get() == 1 }
        gate.complete(Unit)
        assertArrayEquals(a.await(), b.await())
        assertEquals(1, calls.get())
    }

    @Test
    fun never_more_than_the_permitted_loads_at_once() = runBlocking {
        val c = cache(budget = 10_000, concurrency = 2)
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val jobs = (0 until 6).map { i ->
            async(Dispatchers.Default) {
                c.getOrLoad("k$i") {
                    peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                    gate.await()
                    running.decrementAndGet()
                    bytes(1)
                }
            }
        }
        eventually { running.get() == 2 }
        delay(50)
        assertEquals(2, peak.get())
        gate.complete(Unit)
        jobs.forEach { it.await() }
        assertEquals(2, peak.get())
    }

    @Test
    fun a_tile_that_scrolled_away_before_its_turn_costs_nothing() = runBlocking {
        val c = cache(concurrency = 1)
        val busy = CompletableDeferred<Unit>()
        val holding = CompletableDeferred<Unit>()
        val blocker = async(Dispatchers.Default) {
            c.getOrLoad("busy") { holding.complete(Unit); busy.await(); bytes(1) }
        }
        holding.await() // the only slot is taken
        val ran = AtomicInteger()
        val waiting = launch(Dispatchers.Default) { c.getOrLoad("scrolled-past") { ran.incrementAndGet(); bytes(1) } }
        delay(20)
        waiting.cancel() // tile disposed
        waiting.join()
        busy.complete(Unit)
        blocker.await()
        delay(50)
        assertEquals("the abandoned load must never run", 0, ran.get())
        assertNull(c.peek("scrolled-past"))
    }

    @Test
    fun a_load_already_running_finishes_and_is_cached_when_its_tile_leaves() = runBlocking {
        val c = cache()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val tile = launch(Dispatchers.Default) {
            c.getOrLoad("k") { started.complete(Unit); gate.await(); bytes(7) }
        }
        started.await()
        tile.cancel()
        tile.join()
        gate.complete(Unit)
        eventually { c.peek("k") != null }
        assertEquals(7, c.peek("k")!!.size)
    }

    @Test
    fun least_recently_used_goes_first_once_over_budget() = runBlocking {
        val c = cache(budget = 25)
        c.getOrLoad("a") { bytes(10) }
        c.getOrLoad("b") { bytes(10) }
        c.getOrLoad("a") { fail("cached"); bytes(0) } // touch a
        c.getOrLoad("c") { bytes(10) }
        assertNull(c.peek("b"))
        assertNotNull(c.peek("a"))
        assertNotNull(c.peek("c"))
        assertEquals(20L, c.bytes)
    }

    @Test
    fun one_item_larger_than_the_budget_is_still_returned_and_kept() = runBlocking {
        val c = cache(budget = 5)
        assertEquals(50, c.getOrLoad("huge") { bytes(50) }.size)
        assertNotNull(c.peek("huge"))
    }

    @Test
    fun leaving_the_screen_forgets_everything_including_loads_in_flight() = runBlocking {
        val c = cache()
        c.getOrLoad("done") { bytes(3) }
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val inFlight = async(Dispatchers.Default) {
            c.getOrLoad("late") { started.complete(Unit); gate.await(); bytes(4) }
        }
        started.await()
        c.clear()
        gate.complete(Unit)
        inFlight.await() // the caller still gets its bytes...
        assertNull("...but they are not stored after the lock", c.peek("late"))
        assertNull(c.peek("done"))
        assertEquals(0L, c.bytes)
    }

    @Test
    fun a_failed_load_is_not_cached_and_the_next_ask_retries() = runBlocking {
        val c = cache()
        try {
            c.getOrLoad("k") { throw IllegalStateException("503") }
            fail("expected the failure")
        } catch (e: IllegalStateException) {
            assertEquals("503", e.message)
        }
        yield()
        assertArrayEquals(bytes(2), c.getOrLoad("k") { bytes(2) })
    }

    @Test
    fun refuses_nonsense_sizes() {
        assertTrue(runCatching { SecureThumbCache(budgetBytes = 0) }.isFailure)
        assertTrue(runCatching { SecureThumbCache(budgetBytes = 1, concurrency = 0) }.isFailure)
        assertFalse(runCatching { SecureThumbCache(budgetBytes = 1) }.isFailure)
    }
}

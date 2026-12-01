package com.simplephotos.ui.screens.library

import com.simplephotos.data.repository.RenameRejectedException
import com.simplephotos.data.repository.requireRenameAccepted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** R2 (TODO §4f): "Save does nothing, the box stays up". */
class ClusterRenameStateTest {

    @Test
    fun `a non-2xx rename response is a failure, not a success`() {
        // Retrofit's Response<Unit> does not throw on 4xx/5xx; before R2 the
        // repository returned normally and the UI showed the new name.
        try {
            requireRenameAccepted(isSuccessful = false, code = 500)
            fail("expected RenameRejectedException")
        } catch (e: RenameRejectedException) {
            assertEquals(500, e.code)
            assertTrue(e.message!!.contains("500"))
        }
        requireRenameAccepted(isSuccessful = true, code = 204) // no throw
    }

    @Test
    fun `saving is true while the request is in flight and a second submit is ignored`() = runBlocking {
        val state = ClusterRenameState()
        val gate = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val first = async {
            state.submit("Rex", rename = { calls += it; gate.await() }, report = {})
        }
        while (!state.saving) yield()
        val second = state.submit("Max", rename = { calls += it }, report = {})
        assertEquals(RenameOutcome.Skipped, second)
        gate.complete(Unit)
        assertEquals(RenameOutcome.Renamed("Rex"), first.await())
        assertFalse(state.saving)
        assertEquals(listOf("Rex"), calls)
    }

    @Test
    fun `a failure keeps the message for the dialog and reports it`() = runBlocking {
        val state = ClusterRenameState()
        val reported = mutableListOf<String>()
        val outcome = state.submit(
            "Rex",
            rename = { throw RenameRejectedException(404) },
            report = { reported += it },
        )
        assertTrue(outcome is RenameOutcome.Failed)
        assertEquals("Server refused the rename (HTTP 404)", state.error)
        assertEquals(listOf("Server refused the rename (HTTP 404)"), reported)
        assertFalse(state.saving)

        state.clearError()
        assertNull(state.error)
    }

    @Test
    fun `a new submit clears the previous error`() = runBlocking {
        val state = ClusterRenameState()
        state.submit("Rex", rename = { throw RenameRejectedException(500) }, report = {})
        state.submit("Rex", rename = {}, report = {})
        assertNull(state.error)
    }

    @Test
    fun `cancellation is not swallowed as a failed rename`() = runBlocking {
        val state = ClusterRenameState()
        try {
            state.submit("Rex", rename = { throw CancellationException("screen closed") }, report = {})
            fail("cancellation must propagate")
        } catch (e: CancellationException) {
            assertNull(state.error)
            assertFalse(state.saving)
        }
    }
}

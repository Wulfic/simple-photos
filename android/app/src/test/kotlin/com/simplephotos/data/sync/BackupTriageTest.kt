package com.simplephotos.data.sync

import com.simplephotos.data.remote.dto.HashMatchDto
import com.simplephotos.data.remote.dto.LookupHashesResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * N4 (TODO §4g): a re-login's thousands of PENDING rows are mostly already on
 * the server. The triage must find that out — cheaply, durably — before the
 * pass tells anyone how much it will encrypt.
 */
class BackupTriageTest {

    /** row id → file hash; "?" = unreadable. */
    private class World(
        val files: Map<String, String>,
        val serverHolds: Set<String> = emptySet(),
        synced: Set<String> = emptySet(),
        chunk: Int = BackupTriage.DEFAULT_CHUNK,
        val stopAfterAdoptions: Int = Int.MAX_VALUE,
        val lookupFails: Boolean = false,
    ) {
        val calls = mutableListOf<List<String>>()
        val adopted = mutableListOf<String>()
        val remembered = mutableMapOf<String, String>()
        val triage = BackupTriage(
            hashOf = { row -> files[row.localId]?.takeIf { it != "?" } },
            syncedHashes = synced,
            lookup = ServerHashLookup(
                lookup = { hashes ->
                    calls += hashes
                    if (lookupFails) throw java.io.IOException("server unreachable")
                    LookupHashesResponse(hashes.filter { it in serverHolds }
                        .associateWith { HashMatchDto("photo-$it", "blob-$it", "thumb-$it") })
                },
                onFailure = { _, _ -> },
            ),
            adopt = { row, _, _ ->
                if (adopted.size == stopAfterAdoptions) throw CancellationException("system stop")
                adopted += row.localId
            },
            remember = { row, h -> remembered[row.localId] = h },
            chunkSize = chunk,
        )
    }

    private fun rows(vararg ids: String, askServer: Boolean = true) =
        ids.map { BackupTriage.Row(it, askServer) }

    @Test
    fun `held content is adopted, a local twin is a registration, the rest is upload work`() = runBlocking {
        val w = World(
            files = mapOf("held" to "h1", "twin" to "h2", "new" to "h3"),
            serverHolds = setOf("h1"),
            synced = setOf("h2"),
        )
        val r = w.triage.run(rows("held", "twin", "new"))

        assertEquals(listOf("held"), w.adopted)
        assertEquals(1, r.adopted)
        assertEquals(1, r.localTwins)
        assertEquals("only the genuinely new file is encryption work", 1, r.toUpload)
        assertEquals(mapOf("held" to "h1", "twin" to "h2", "new" to "h3"), r.hashes)
        // O10: the stored hash is what clears a device row for the library grid and
        // what the banner counts — so only a decided, NOT-held row gets one. The
        // adopted row takes its hash from markSynced; storing it first made each
        // chunk read as upload work until adopted (banner flicker).
        assertEquals("only the twin and the genuinely new row are remembered",
            mapOf("twin" to "h2", "new" to "h3"), w.remembered)
        assertEquals("the synced twin's hash is never sent", listOf(listOf("h1", "h3")), w.calls)
    }

    @Test
    fun `thousands of rows cost one lookup per chunk, not one per photo`() = runBlocking {
        val files = (1..1000).associate { "r$it" to "h$it" }
        val w = World(files, serverHolds = files.values.toSet(), chunk = 200)
        val r = w.triage.run(files.keys.map { BackupTriage.Row(it, true) })

        assertEquals(1000, r.adopted)
        assertEquals(0, r.toUpload)
        assertEquals(5, w.calls.size)
        assertEquals(5, r.lookupRequests)
    }

    @Test
    fun `a pass stopped mid-triage keeps every adoption it already made`() = runBlocking {
        val files = (1..10).associate { "r$it" to "h$it" }
        val w = World(files, serverHolds = files.values.toSet(), chunk = 4, stopAfterAdoptions = 6)
        try {
            w.triage.run(files.keys.map { BackupTriage.Row(it, true) })
            fail("the system stop must propagate")
        } catch (_: CancellationException) {
        }
        // Adoptions are the durable progress: the next pass re-triages only the rest.
        assertEquals((1..6).map { "r$it" }, w.adopted)
    }

    @Test
    fun `a second local copy of content adopted this pass is a twin, not a second adoption`() = runBlocking {
        val w = World(files = mapOf("a" to "same", "b" to "same"), serverHolds = setOf("same"))
        val r = w.triage.run(rows("a", "b"))
        assertEquals(listOf("a"), w.adopted)
        assertEquals(1, r.localTwins)
        assertEquals(0, r.toUpload)
    }

    @Test
    fun `rows with a server photo id never ask and count as upload work`() = runBlocking {
        val w = World(files = mapOf("x" to "hx"), serverHolds = setOf("hx"))
        val r = w.triage.run(rows("x", askServer = false))
        assertTrue(w.calls.isEmpty())
        assertTrue(w.adopted.isEmpty())
        assertEquals(1, r.toUpload)
    }

    @Test
    fun `an unreadable file is counted, not hashed, and left to the upload loop`() = runBlocking {
        val w = World(files = mapOf("gone" to "?", "ok" to "h"))
        val r = w.triage.run(rows("gone", "ok"))
        assertEquals(1, r.unreadable)
        assertEquals(setOf("ok"), r.hashes.keys)
        assertEquals(1, r.toUpload)
    }

    @Test
    fun `adopted rows are never remembered as pending work`() = runBlocking {
        val files = (1..450).associate { "r$it" to "h$it" }
        val w = World(files, serverHolds = files.values.toSet(), chunk = 200)
        w.triage.run(files.keys.map { BackupTriage.Row(it, true) })
        assertEquals(450, w.adopted.size)
        assertTrue("an adopted row's pending hash would count as encryption work (O10a)",
            w.remembered.isEmpty())
    }

    @Test
    fun `no server answer leaves the row unverified - nothing remembered`() = runBlocking {
        val w = World(files = mapOf("a" to "ha", "b" to "hb"), lookupFails = true)
        val r = w.triage.run(rows("a", "b"))
        assertTrue(w.adopted.isEmpty())
        assertEquals("the upload loop still tries them", 2, r.toUpload)
        assertEquals("the hashes stay usable by the upload loop", setOf("a", "b"), r.hashes.keys)
        assertTrue("an unanswered row must not be cleared for the grid (could be secured)",
            w.remembered.isEmpty())
    }
}

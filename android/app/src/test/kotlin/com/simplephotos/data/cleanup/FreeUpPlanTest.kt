package com.simplephotos.data.cleanup

import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.local.entities.SyncStatus
import com.simplephotos.data.media.ContentHash
import com.simplephotos.data.remote.dto.HeldPhotoDto
import com.simplephotos.data.remote.dto.PhotosHeldResponse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * TODO §4h V6 — Free up space deletes phone originals. Every guard gets the bad
 * input and must keep the file.
 */
class FreeUpPlanTest {

    private val h1 = "aaaaaaaaaaaa"
    private val h2 = "bbbbbbbbbbbb"

    private fun row(
        id: String,
        hash: String? = h1,
        path: String? = "content://media/external/images/media/$id",
        status: SyncStatus = SyncStatus.SYNCED,
    ) = PhotoEntity(
        localId = id, filename = "$id.jpg", takenAt = 0L, mimeType = "image/jpeg",
        width = 1, height = 1, localPath = path, syncStatus = status, photoHash = hash,
        serverBlobId = "stale-room-blob-id",
    )

    private fun held(vararg pairs: Pair<String, Boolean>) =
        pairs.associate { (hash, secured) -> hash to HeldCopy("p-$hash", "b-$hash", secured) }

    // ── planFreeUp ──────────────────────────────────────────────────────

    @Test
    fun `a held synced media file is a candidate`() {
        val plan = planFreeUp(listOf(row("1")), held(h1 to false))
        assertEquals(listOf("1"), plan.candidates.map { it.localId })
        assertEquals(0, plan.skipped)
    }

    /** The V6 bug: secured photos must be freeable, and say so. */
    @Test
    fun `a secured held file is a candidate and counted as secured`() {
        val plan = planFreeUp(listOf(row("1"), row("2", hash = h2)), held(h1 to true, h2 to false))
        assertEquals(2, plan.candidates.size)
        assertEquals(1, plan.securedCount)
    }

    @Test
    fun `a file the server does not hold is kept`() {
        val plan = planFreeUp(listOf(row("1")), held(h2 to false))
        assertTrue(plan.candidates.isEmpty())
        assertEquals(1, plan.skippedNotHeld)
    }

    @Test
    fun `nothing held means nothing to delete`() {
        val plan = planFreeUp(listOf(row("1"), row("2", hash = h2)), emptyMap())
        assertTrue(plan.candidates.isEmpty())
        assertEquals(2, plan.skippedNotHeld)
    }

    @Test
    fun `a row with no content hash is kept`() {
        val plan = planFreeUp(listOf(row("1", hash = null), row("2", hash = " ")), held(h1 to false))
        assertTrue(plan.candidates.isEmpty())
        assertEquals(2, plan.skippedNoHash)
    }

    @Test
    fun `rows that are not synced or not on the device are never candidates`() {
        val rows = listOf(
            row("pending", status = SyncStatus.PENDING),
            row("uploading", status = SyncStatus.UPLOADING),
            row("failed", status = SyncStatus.FAILED),
            row("server-only", path = null),
        )
        assertTrue(planFreeUp(rows, held(h1 to false)).candidates.isEmpty())
    }

    /** `createDeleteRequest` rejects the WHOLE batch on one non-MediaStore URI. */
    @Test
    fun `a picker or document uri is kept`() {
        val rows = listOf(
            row("1", path = "content://com.android.providers.media.documents/document/image%3A1"),
            row("2", path = "file:///sdcard/DCIM/a.jpg"),
        )
        val plan = planFreeUp(rows, held(h1 to false))
        assertTrue(plan.candidates.isEmpty())
        assertEquals(2, plan.skippedNotMediaStore)
    }

    @Test
    fun `hashes to ask are the synced on-device hashed rows, once each`() {
        val rows = listOf(
            row("1"), row("1b"), row("2", hash = h2),
            row("3", hash = "cccccccccccc", status = SyncStatus.PENDING),
            row("4", hash = "dddddddddddd", path = null),
            row("5", hash = null),
        )
        assertEquals(listOf(h1, h2), hashesToAsk(rows))
    }

    // ── verdictFor ──────────────────────────────────────────────────────

    private val candidate = FreeUpCandidate("1", "1.jpg", "content://media/x/1", h1, secured = false)

    @Test
    fun `an unreadable file is kept`() {
        assertEquals(FreeUpVerdict.SkipUnreadable, verdictFor(candidate, null))
    }

    @Test
    fun `a file whose bytes changed since backup is kept`() {
        assertEquals(FreeUpVerdict.SkipChanged(h2), verdictFor(candidate, h2))
    }

    @Test
    fun `a file whose fresh hash matches the server is deleted`() {
        assertEquals(FreeUpVerdict.Delete, verdictFor(candidate, h1))
    }

    // ── goneAfterDelete ─────────────────────────────────────────────────

    @Test
    fun `only files the system confirms gone are forgotten`() {
        val cs = listOf("gone", "still-there", "unknown").map {
            candidate.copy(localId = it, uri = "content://media/x/$it")
        }
        val answers = mapOf("gone" to false, "still-there" to true, "unknown" to null)
        val gone = goneAfterDelete(cs) { uri -> answers[uri.substringAfterLast('/')] }
        assertEquals(listOf("gone"), gone.map { it.localId })
    }

    // ── fetchHeld ───────────────────────────────────────────────────────

    @Test
    fun `held is asked in server-sized batches`() = runBlocking {
        val calls = mutableListOf<Int>()
        val hashes = (0 until 1001).map { "%012x".format(it) }
        fetchHeld(hashes) { calls += it.size; PhotosHeldResponse(emptyMap()) }
        assertEquals(listOf(HELD_BATCH, HELD_BATCH, 1), calls)
    }

    /** A partial answer must not become a plan — the user gets an error, not a silently short list. */
    @Test
    fun `a failed batch fails the whole check`() = runBlocking {
        var n = 0
        try {
            fetchHeld(listOf(h1, h2), batchSize = 1) {
                if (n++ == 1) throw IOException("boom")
                PhotosHeldResponse(mapOf(it[0] to HeldPhotoDto("p", "b", 1, false)))
            }
            fail("expected FreeUpCheckFailed")
        } catch (e: FreeUpCheckFailed) {
            assertTrue(e.cause is IOException)
        }
    }

    @Test
    fun `malformed or unasked entries are treated as not held`() = runBlocking {
        val got = fetchHeld(listOf(h1, h2)) {
            PhotosHeldResponse(
                mapOf(
                    h1 to HeldPhotoDto(photoId = "p1", encryptedBlobId = null),
                    h2 to HeldPhotoDto(photoId = "p2", encryptedBlobId = "b2", secured = true),
                    "ffffffffffff" to HeldPhotoDto("p3", "b3"),
                )
            )
        }
        assertEquals(mapOf(h2 to HeldCopy("p2", "b2", secured = true)), got)
    }

    @Test
    fun `an old server with no held map holds nothing`() = runBlocking {
        assertTrue(fetchHeld(listOf(h1)) { PhotosHeldResponse(null) }.isEmpty())
    }

    // ── ContentHash (shared with the backup pass) ───────────────────────

    @Test
    fun `content hash is sha256 first six bytes as hex, streamed`() {
        // sha256("abc") = ba7816bf8f01cfea…
        assertEquals("ba7816bf8f01", ContentHash.shortHex(ContentHash.sha256("abc".byteInputStream())))
        val big = ByteArray(200_000) { (it % 251).toByte() }
        val direct = java.security.MessageDigest.getInstance("SHA-256").digest(big)
        assertEquals(ContentHash.shortHex(direct), ContentHash.shortHex(ContentHash.sha256(big.inputStream())))
    }
}

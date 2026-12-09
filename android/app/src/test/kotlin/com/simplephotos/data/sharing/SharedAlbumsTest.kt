package com.simplephotos.data.sharing

import com.simplephotos.data.remote.dto.SharedAlbumMember
import com.simplephotos.data.remote.dto.SharedAlbumPhoto
import com.simplephotos.data.remote.dto.SharedBatchRefusal
import com.simplephotos.data.remote.dto.SharedBatchResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Q12c — the same vectors as web `gallery/sharedAdd.test.ts` +
 * `gallery/sharedViewer.test.ts`, so both clients answer alike.
 */
class SharedAlbumsTest {

    @Test
    fun `resolveShareRefs maps to server ids, deduped, counting items without one`() {
        val r = resolveShareRefs(listOf("p1", null, "", "p1", "p5"))
        assertEquals(listOf("p1", "p5"), r.refs)
        assertEquals(2, r.unshareable)
    }

    @Test
    fun `chunkRefs splits at the server cap and refuses a zero cap`() {
        val refs = (0 until 1001).map { "p$it" }
        assertEquals(listOf(500, 500, 1), chunkRefs(refs, 500).map { it.size })
        assertEquals(emptyList<List<String>>(), chunkRefs(emptyList(), 500))
        assertThrows(IllegalArgumentException::class.java) { chunkRefs(refs, 0) }
    }

    @Test
    fun `sendInChunks sums every chunk and splits refusals by reason`() = runBlocking {
        val calls = ArrayList<Int>()
        val totals = sendInChunks(listOf("a", "b", "c"), unshareable = 1, max = 2) { chunk ->
            calls.add(chunk.size)
            if (chunk[0] == "a") SharedBatchResult(added = 1, already = 1)
            else SharedBatchResult(0, 0, listOf(SharedBatchRefusal("c", "secure")))
        }
        assertEquals(listOf(2, 1), calls)
        assertEquals(SharedAddTotals(added = 1, already = 1, secure = 1, notOwned = 0, unshareable = 1), totals)
    }

    @Test
    fun `sendInChunks stops at a failed chunk and reports what already landed`() = runBlocking {
        var n = 0
        try {
            sendInChunks(listOf("a", "b", "c"), 0, 1) {
                n++
                if (n == 2) throw java.io.IOException("HTTP 500")
                SharedBatchResult(added = 1, already = 0)
            }
            fail("a failed chunk must throw")
        } catch (e: SharedAddException) {
            assertEquals(1, e.partial.added)
            assertTrue(e.message!!, e.message!!.contains("1 added before it failed"))
        }
        assertEquals(2, n)
    }

    @Test
    fun `not_owned and unknown refusal reasons both count as not owned`() {
        val t = SharedAddTotals() + SharedBatchResult(
            0, 0, listOf(SharedBatchRefusal("x", "not_owned"), SharedBatchRefusal("y", "secure")),
        )
        assertEquals(1, t.notOwned)
        assertEquals(1, t.secure)
    }

    @Test
    fun `sharedAddMessage leads with what was added and names what was not`() {
        assertEquals(
            SharedAddMessage(Tone.SUCCESS, "Added 3 items to Trip"),
            sharedAddMessage(SharedAddTotals(added = 3), "Trip"),
        )
        assertEquals(
            "Added 1 item to Trip (2 already there, 2 can't be shared, 1 in Secure Gallery)",
            sharedAddMessage(
                SharedAddTotals(added = 1, already = 2, unshareable = 1, notOwned = 1, secure = 1), "Trip",
            ).text,
        )
    }

    @Test
    fun `sharedAddMessage says already only when nothing was refused`() {
        assertEquals(SharedAddMessage(Tone.INFO, "Already in Trip"), sharedAddMessage(SharedAddTotals(already = 2), "Trip"))
        assertEquals(
            SharedAddMessage(Tone.ERROR, "Nothing added to Trip (2 in Secure Gallery)"),
            sharedAddMessage(SharedAddTotals(secure = 2), "Trip"),
        )
    }

    @Test
    fun `sharedMediaPath builds the server media route, encoded`() {
        assertEquals("/api/photos/p%201/thumb", sharedMediaPath("p 1", "thumb"))
        assertEquals("/api/photos/p1/file", sharedMediaPath("p1", "file"))
        assertThrows(IllegalArgumentException::class.java) { sharedMediaPath("p1", "web") }
    }

    @Test
    fun `viewKind plays videos and audio, shows everything else as an image`() {
        assertEquals(SharedViewKind.VIDEO, viewKind("video", "video/mp4"))
        assertEquals(SharedViewKind.VIDEO, viewKind("photo", "video/quicktime"))
        assertEquals(SharedViewKind.AUDIO, viewKind("audio", "audio/mpeg"))
        assertEquals(SharedViewKind.IMAGE, viewKind("gif", "image/gif"))
        assertEquals(SharedViewKind.IMAGE, viewKind("photo", "image/jpeg"))
        assertEquals(SharedViewKind.IMAGE, viewKind(null, null))
    }

    private fun photo(ref: String) = SharedAlbumPhoto(id = "e-$ref", photoRef = ref, refType = "photo", addedAt = "")

    @Test
    fun `neighbourRef steps within the album and stops at both ends`() {
        val items = listOf(photo("a"), photo("b"), photo("c"))
        assertEquals("c", neighbourRef(items, "b", 1))
        assertEquals("a", neighbourRef(items, "b", -1))
        assertNull(neighbourRef(items, "a", -1))
        assertNull(neighbourRef(items, "c", 1))
        assertNull(neighbourRef(items, "gone", 1))
        assertEquals(1, indexOfRef(items, "b"))
        assertEquals(-1, indexOfRef(items, null))
    }

    @Test
    fun `addedByLabel says you for the caller's own contributions`() {
        assertEquals("Added by you", addedByLabel("sam", "sam"))
        assertEquals("Added by sam", addedByLabel("sam", "kim"))
        assertNull(addedByLabel(null, "sam"))
    }

    @Test
    fun `myMemberUserId finds the caller for Leave, or null when not a member`() {
        val members = listOf(
            SharedAlbumMember("m1", "u1", "sam", ""),
            SharedAlbumMember("m2", "u2", "kim", ""),
        )
        assertEquals("u2", myMemberUserId(members, "kim"))
        assertNull(myMemberUserId(members, "owner"))
        assertNull(myMemberUserId(members, null))
    }
}

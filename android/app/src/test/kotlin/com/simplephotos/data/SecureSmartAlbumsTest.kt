package com.simplephotos.data

import com.simplephotos.data.remote.dto.SecureGalleryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure [SecureSmartAlbums] classifier that drives the built-in secure
 * smart albums (Secure Gallery / Photos / GIFs / Videos / Audio). Mirrors the
 * web `secureSmartAlbums.test.ts`. Covers NULL media_type, per-type filters,
 * count>0 visibility, and newest-first cover selection.
 */
class SecureSmartAlbumsTest {

    private fun item(
        id: String,
        mediaType: String?,
        galleryId: String = "g1",
        addedAt: String = "2026-07-16T00:00:00Z",
        takenAt: String? = null,
        burstId: String? = null,
    ) = SecureGalleryItem(
        id = id,
        blobId = "blob-$id",
        addedAt = addedAt,
        takenAt = takenAt,
        galleryId = galleryId,
        mediaType = mediaType,
        burstId = burstId,
    )

    @Test
    fun `isSmart only matches the secure-smart namespace`() {
        // L1: the Secure Gallery is a real gallery now, not a smart album.
        assertFalse(SecureSmartAlbums.isSmart("secure-smart-all"))
        assertTrue(SecureSmartAlbums.isSmart("secure-smart-videos"))
        assertFalse(SecureSmartAlbums.isSmart("smart-photos")) // main-gallery ns
        assertFalse(SecureSmartAlbums.isSmart("some-uuid"))
        assertFalse(SecureSmartAlbums.isSmart(null))
    }

    @Test
    fun `labelOf resolves ids`() {
        assertEquals("GIFs", SecureSmartAlbums.labelOf("secure-smart-gifs"))
        assertNull(SecureSmartAlbums.labelOf("nope"))
    }

    @Test
    fun `photos filter includes photo, gif and NULL media_type`() {
        val f = { mt: String? -> SecureSmartAlbums.filter(listOf(item("x", mt)), SecureSmartAlbums.PHOTOS).size }
        assertEquals(1, f("photo"))
        assertEquals(1, f("gif"))
        assertEquals(1, f(null))
        assertEquals(0, f("video"))
        assertEquals(0, f("audio"))
    }

    @Test
    fun `gifs videos audio are exact matches, excluding NULL`() {
        assertEquals(1, SecureSmartAlbums.filter(listOf(item("a", "gif")), SecureSmartAlbums.GIFS).size)
        assertEquals(0, SecureSmartAlbums.filter(listOf(item("a", null)), SecureSmartAlbums.GIFS).size)
        assertEquals(1, SecureSmartAlbums.filter(listOf(item("a", "video")), SecureSmartAlbums.VIDEOS).size)
        assertEquals(0, SecureSmartAlbums.filter(listOf(item("a", null)), SecureSmartAlbums.VIDEOS).size)
        assertEquals(1, SecureSmartAlbums.filter(listOf(item("a", "audio")), SecureSmartAlbums.AUDIO).size)
    }

    @Test
    fun `compute returns only non-empty albums with correct counts`() {
        val items = listOf(
            item("v1", "video"),
            item("p1", "photo"),
            item("g1", "gif"),
            item("p2", "photo"),
        )
        val byId = SecureSmartAlbums.compute(items).associateBy { it.id }
        assertFalse(byId.containsKey(SecureSmartAlbums.AUDIO)) // no audio → no tile
        assertEquals(3, byId[SecureSmartAlbums.PHOTOS]!!.count) // 2 photos + 1 gif
        assertEquals(1, byId[SecureSmartAlbums.GIFS]!!.count)
        assertEquals(1, byId[SecureSmartAlbums.VIDEOS]!!.count)
    }

    @Test
    fun `NULL media_type lands in Photos only`() {
        val ids = SecureSmartAlbums.compute(listOf(item("x", null))).map { it.id }
        assertTrue(ids.contains(SecureSmartAlbums.PHOTOS))
        assertFalse(ids.contains(SecureSmartAlbums.GIFS))
        assertFalse(ids.contains(SecureSmartAlbums.VIDEOS))
        assertFalse(ids.contains(SecureSmartAlbums.AUDIO))
    }

    @Test
    fun `cover is the first (newest) matching item in the input order`() {
        // Input is added_at DESC (newest first) per the server contract.
        val items = listOf(
            item("newest-video", "video"),
            item("old-photo", "photo"),
            item("newer-photo", "photo"),
        )
        val byId = SecureSmartAlbums.compute(items).associateBy { it.id }
        assertEquals("old-photo", byId[SecureSmartAlbums.PHOTOS]!!.coverItem.id)
        assertEquals("newest-video", byId[SecureSmartAlbums.VIDEOS]!!.coverItem.id)
    }

    @Test
    fun `empty input yields no albums`() {
        assertTrue(SecureSmartAlbums.compute(emptyList()).isEmpty())
    }

    @Test
    fun `filter with unknown id returns empty`() {
        assertTrue(SecureSmartAlbums.filter(listOf(item("a", "photo")), "not-smart").isEmpty())
    }

    @Test
    fun `defs are ordered recently added, photos, gifs, videos, audio`() {
        val allTypes = listOf(
            item("a", "photo"), item("b", "gif"),
            item("c", "video"), item("d", "audio"),
        )
        assertEquals(
            listOf(
                SecureSmartAlbums.RECENT,
                SecureSmartAlbums.PHOTOS,
                SecureSmartAlbums.GIFS,
                SecureSmartAlbums.VIDEOS,
                SecureSmartAlbums.AUDIO,
            ),
            SecureSmartAlbums.compute(allTypes).map { it.id },
        )
    }

    // ── Q8: "Recently Added" — the main library's rule over the Secure Gallery ──
    // Same vectors as web `secureSmartAlbums.test.ts`. The feed arrives in the
    // photo's DATE order; "added" = when the photo entered Secure.

    /** Feed order (date DESC) deliberately differs from the add order. */
    private val feed = listOf(
        item("new-shot-added-first", "photo", takenAt = "2026-12-05T00:00:00Z",
            addedAt = "2026-08-07T10:00:00.000000+00:00"),
        item("old-shot-added-last", "photo", takenAt = "2026-12-01T00:00:00Z",
            addedAt = "2026-12-08T17:31:23.569512841+00:00"),
        item("mid-video", "video", takenAt = "2026-11-01T00:00:00Z",
            addedAt = "2026-11-26T10:00:58.926158870+00:00"),
    )

    private fun ids(items: List<SecureGalleryItem>) = items.map { it.id }

    @Test
    fun `Q8 recently added is a secure smart album`() {
        assertTrue(SecureSmartAlbums.isSmart(SecureSmartAlbums.RECENT))
        assertEquals("secure-smart-recent", SecureSmartAlbums.RECENT) // same id as web (deep links)
        assertEquals("Recently Added", SecureSmartAlbums.labelOf(SecureSmartAlbums.RECENT))
    }

    @Test
    fun `Q8 orders by when the photo entered Secure, not by its date`() {
        assertEquals(
            listOf("old-shot-added-last", "mid-video", "new-shot-added-first"),
            ids(SecureSmartAlbums.filter(feed, SecureSmartAlbums.RECENT)),
        )
    }

    @Test
    fun `Q8 ties keep the feed order`() {
        val t = "2026-12-01T00:00:00Z"
        val tied = listOf(item("a", "photo", addedAt = t), item("b", "photo", addedAt = t))
        assertEquals(listOf("a", "b"), ids(SecureSmartAlbums.filter(tied, SecureSmartAlbums.RECENT)))
    }

    @Test
    fun `Q8 caps at the 100 most recently added`() {
        val many = (0 until 105).map { i ->
            item("i$i", "photo",
                addedAt = "2026-12-01T00:00:%02d.%03dZ".format(i % 60, i))
        }
        val got = SecureSmartAlbums.filter(many, SecureSmartAlbums.RECENT)
        assertEquals(100, got.size)
        assertEquals(many.map { it.addedAt }.sortedDescending().take(100), got.map { it.addedAt })
    }

    @Test
    fun `Q8 a burst is one tile toward the cap and keeps every frame`() {
        val burst = listOf("f1", "f2", "f3").mapIndexed { k, id ->
            item(id, "photo", burstId = "B", addedAt = "2026-12-09T00:00:0${k}Z")
        }
        val singles = (0 until 99).map { i ->
            item("s$i", "photo", addedAt = "2026-12-0${1 + i % 7}T00:%02d:00Z".format(i % 60))
        }
        val extra = item("too-old", "photo", addedAt = "2025-01-01T00:00:00Z")
        val got = SecureSmartAlbums.filter(singles + extra + burst, SecureSmartAlbums.RECENT)
        assertEquals(102, got.size) // 99 singles + the 3 burst frames = 100 tiles
        assertEquals(listOf("f1", "f2", "f3"), got.filter { it.burstId == "B" }.map { it.id }.sorted())
        assertFalse(ids(got).contains("too-old"))
    }

    @Test
    fun `Q8 a burst first reached past the cap is dropped whole`() {
        val singles = (0 until 100).map { i ->
            item("s$i", "photo", addedAt = "2026-12-08T00:%02d:%02dZ".format(i % 60, i / 60))
        }
        val oldBurst = listOf("o1", "o2").map {
            item(it, "photo", burstId = "OLD", addedAt = "2026-01-01T00:00:00Z")
        }
        val got = SecureSmartAlbums.filter(oldBurst + singles, SecureSmartAlbums.RECENT)
        assertEquals(100, got.size)
        assertFalse(got.any { it.burstId == "OLD" })
    }

    @Test
    fun `Q8 tile count is tiles capped at 100, cover is newest added, pinned first`() {
        val burst = listOf("f1", "f2").map {
            item(it, "photo", burstId = "B", addedAt = "2026-12-02T00:00:00Z")
        }
        val albums = SecureSmartAlbums.compute(feed + burst)
        val recent = albums.first { it.id == SecureSmartAlbums.RECENT }
        assertEquals(4, recent.count) // 3 singles + 1 burst
        assertEquals("old-shot-added-last", recent.coverItem.id)
        assertEquals(SecureSmartAlbums.RECENT, albums.first().id)

        val many = (0 until 150).map { item("m$it", "photo") }
        assertEquals(100, SecureSmartAlbums.compute(many).first { it.id == SecureSmartAlbums.RECENT }.count)
    }

    @Test
    fun `Q8 other smart albums keep the feed date order`() {
        assertEquals(
            listOf("new-shot-added-first", "old-shot-added-last"),
            ids(SecureSmartAlbums.filter(feed, SecureSmartAlbums.PHOTOS)),
        )
    }
}

package com.simplephotos.ui.components

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class FullGifStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val gifBytes = "GIF89a".toByteArray() + ByteArray(100)

    private fun store(
        dir: File,
        budget: Long = 1_000_000,
        calls: AtomicInteger = AtomicInteger(),
        payload: ByteArray = gifBytes,
    ) = FullGifStore(dir, budget, download = { _, out ->
        calls.incrementAndGet()
        delay(20)
        out.writeBytes(payload)
    })

    @Test
    fun `downloads once and serves the file after`() = runBlocking {
        val dir = tmp.newFolder("gif_full")
        val calls = AtomicInteger()
        val s = store(dir, calls = calls)
        val f = s.get("blob-1")
        assertNotNull(f)
        assertEquals(File(dir, "blob-1.gif"), f)
        assertNotNull(s.get("blob-1"))
        assertEquals(1, calls.get())
    }

    @Test
    fun `many tiles asking at once share one download`() = runBlocking {
        val dir = tmp.newFolder("gif_full")
        val calls = AtomicInteger()
        val s = store(dir, calls = calls)
        val results = (1..6).map { async { s.get("blob-1") } }.awaitAll()
        assertTrue(results.all { it != null })
        assertEquals(1, calls.get())
    }

    @Test
    fun `an id that is not a plain token is refused and nothing is written`() = runBlocking {
        val root = tmp.newFolder("root")
        val dir = File(root, "gif_full").apply { mkdirs() }
        val calls = AtomicInteger()
        val s = store(dir, calls = calls)
        for (bad in listOf("../escape", "a/b", "", "x".repeat(200), "..")) {
            assertNull("must refuse '$bad'", s.get(bad))
        }
        assertEquals("a refused id must never reach the network", 0, calls.get())
        assertTrue(dir.listFiles()!!.isEmpty())
        assertFalse(File(root, "escape.gif").exists())
    }

    @Test
    fun `a payload that is not a GIF is discarded, not cached`() = runBlocking {
        val dir = tmp.newFolder("gif_full")
        val s = store(dir, payload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3, 4))
        assertNull(s.get("blob-1"))
        assertTrue("no partial or bogus file may stay behind", dir.listFiles()!!.isEmpty())
    }

    @Test
    fun `a failed download leaves nothing behind`() = runBlocking {
        val dir = tmp.newFolder("gif_full")
        val s = FullGifStore(dir, 1_000_000, download = { _, out ->
            out.writeBytes(byteArrayOf(1, 2, 3))
            error("network down")
        })
        assertNull(s.get("blob-1"))
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun `trim keeps the cache within budget, oldest first, and touches only its own GIFs`() {
        val dir = tmp.newFolder("gif_full")
        fun put(name: String, size: Int, age: Long) = File(dir, name).apply {
            writeBytes(ByteArray(size)); setLastModified(1_000_000_000_000L + age)
        }
        put("old.gif", 400, 1)
        put("mid.gif", 400, 2)
        put("new.gif", 400, 3)
        val other = put("notes.txt", 5_000, 0) // not ours: never deleted
        val sub = File(dir, "nested").apply { mkdirs() }
        val nested = File(sub, "deep.gif").apply { writeBytes(ByteArray(5_000)) }

        FullGifStore(dir, budgetBytes = 900, download = { _, _ -> }).trim()

        assertFalse(File(dir, "old.gif").exists())
        assertTrue(File(dir, "mid.gif").exists())
        assertTrue(File(dir, "new.gif").exists())
        assertTrue(other.exists())
        assertTrue(nested.exists())
    }

    @Test
    fun `trimPlan is empty within budget and oldest-first over it`() {
        val files = listOf(CachedGif("b", 10, 2), CachedGif("a", 10, 1), CachedGif("c", 10, 3))
        assertEquals(emptyList<String>(), trimPlan(files, 30))
        assertEquals(listOf("a"), trimPlan(files, 25))
        assertEquals(listOf("a", "b", "c"), trimPlan(files, 0))
    }
}

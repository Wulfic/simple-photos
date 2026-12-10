package com.simplephotos.data.repository

import com.simplephotos.data.remote.dto.FaceCluster
import com.simplephotos.data.remote.dto.GeoMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DiscoverCacheFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val people = listOf(FaceCluster(id = 7, label = "Ana", photoCount = 12, representative = "p1"))
    private val memories = listOf(GeoMemory(id = "m1", name = "Lisbon", city = "Lisbon", photoCount = 40))

    @Test
    fun `nothing cached reads as null`() {
        assertNull(DiscoverCacheFile(File(tmp.root, "d.json")).read())
    }

    @Test
    fun `updating one section keeps the others`() {
        val c = DiscoverCacheFile(File(tmp.root, "d.json"))
        c.update { it.copy(people = people) }
        c.update { it.copy(memories = memories) }
        val snap = c.read()!!
        assertEquals(people, snap.people)
        assertEquals(memories, snap.memories)
        assertNull("never cached ≠ cached empty", snap.pets)
    }

    @Test
    fun `a cached empty list stays distinguishable from never cached`() {
        val c = DiscoverCacheFile(File(tmp.root, "d.json"))
        c.update { it.copy(pets = emptyList()) }
        assertEquals(emptyList<Any>(), c.read()!!.pets)
    }

    @Test
    fun `a corrupt file is logged and ignored, then overwritten`() {
        val f = File(tmp.root, "d.json").apply { writeText("{not json") }
        val logged = mutableListOf<String>()
        val c = DiscoverCacheFile(f, log = { msg, _ -> logged += msg })
        assertNull(c.read())
        assertTrue("the failure must be logged", logged.isNotEmpty())
        c.update { it.copy(people = people) }
        assertEquals(people, c.read()!!.people)
    }

    @Test
    fun `delete removes the file and is idempotent`() {
        val f = File(tmp.root, "d.json")
        val c = DiscoverCacheFile(f)
        c.update { it.copy(people = people) }
        assertTrue(c.delete())
        assertFalse(f.exists())
        assertTrue(c.delete())
        assertNull(c.read())
    }
}

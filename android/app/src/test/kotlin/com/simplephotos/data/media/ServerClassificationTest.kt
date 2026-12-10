package com.simplephotos.data.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** O1: a server re-tag of an animated image reaches a row this device already holds. */
class ServerClassificationTest {

    @Test
    fun `an animated WebP becomes gif and keeps its webp mime`() {
        assertEquals(
            "gif" to "image/webp",
            ServerClassification.adopt("photo", "image/webp", "gif", "image/webp"),
        )
    }

    @Test
    fun `a GIF registered under a jpeg name becomes a gif`() {
        assertEquals(
            "gif" to "image/gif",
            ServerClassification.adopt("photo", "image/jpeg", "gif", "image/gif"),
        )
    }

    @Test
    fun `an unchanged classification writes nothing`() {
        assertNull(ServerClassification.adopt("photo", "image/jpeg", "photo", "image/jpeg"))
    }

    @Test
    fun `a blank server value never overwrites the cached one`() {
        assertNull(ServerClassification.adopt("gif", "image/gif", "", null))
        assertEquals(
            "gif" to "image/gif",
            ServerClassification.adopt("photo", "image/gif", "gif", ""),
        )
    }
}

package com.simplephotos.ui.screens.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Q4: the order an Android slideshow walks the viewer's pages in (web parity). */
class SlideshowPlanTest {

    // Pages: 0 photo, 1 video, 2 gif, 3 audio, 4 photo
    private val pages = listOf("photo", "video", "gif", "audio", "photo")

    @Test
    fun `photos and GIFs only, in grid order, looping`() {
        val plan = SlideshowPlan.build(pages, startPage = 0, shuffle = false)
        assertEquals(listOf(0, 2, 4), plan.order)
        assertEquals(2, plan.next(0))
        assertEquals(4, plan.next(2))
        assertEquals("loops back to the start", 0, plan.next(4))
    }

    @Test
    fun `starts on the opened photo, or the next slide after a video`() {
        assertEquals(listOf(2, 4, 0), SlideshowPlan.build(pages, startPage = 2, shuffle = false).order)
        assertEquals(2, SlideshowPlan.build(pages, startPage = 1, shuffle = false).first())
        // Past the last slide wraps to the first.
        assertEquals(listOf(0, 2, 4), SlideshowPlan.build(listOf("photo", "video", "gif", "audio", "photo", "video"), 5, false).order)
    }

    @Test
    fun `a swipe onto a video continues with the next slide after it`() {
        val plan = SlideshowPlan.build(pages, startPage = 0, shuffle = false)
        assertEquals(2, plan.next(1))
        assertEquals(4, plan.next(3))
    }

    @Test
    fun `shuffle keeps the start first and visits every slide once per round`() {
        val types = List(50) { if (it % 5 == 0) "video" else "photo" }
        val plan = SlideshowPlan.build(types, startPage = 7, shuffle = true, random = Random(42))
        assertEquals(7, plan.first())
        assertEquals(40, plan.order.size)
        assertEquals(plan.order.toSet(), types.indices.filter { it % 5 != 0 }.toSet())
        assertTrue("actually shuffled", plan.order != plan.order.sorted())
        // A full round returns to the start.
        var p = plan.first()!!
        repeat(plan.order.size) { p = plan.next(p)!! }
        assertEquals(7, p)
    }

    @Test
    fun `nothing to show without photos or GIFs`() {
        val plan = SlideshowPlan.build(listOf("video", "audio"), startPage = 0, shuffle = false)
        assertTrue(plan.isEmpty)
        assertNull(plan.first())
        assertNull(plan.next(0))
    }

    @Test
    fun `an unknown media type counts as a photo, like web`() {
        assertTrue(SlideshowPlan.isSlide(null))
        assertTrue(SlideshowPlan.isSlide(""))
    }
}

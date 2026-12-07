package com.simplephotos.ui.screens.viewer

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [VideoLoadTracker] — the per-open timing behind O11's "Video ready" lines. */
class VideoLoadTrackerTest {

    private var clock = 0L
    private val tracker = VideoLoadTracker { clock }

    @Test
    fun `first ready returns the elapsed ms, later readies return null`() {
        clock = 10
        tracker.open("spblob:abc")
        clock = 260
        assertEquals(250L, tracker.onState(Player.STATE_READY))
        tracker.onState(Player.STATE_BUFFERING)
        clock = 900
        assertNull(tracker.onState(Player.STATE_READY))
    }

    @Test
    fun `buffering before the first ready is loading, after it is a rebuffer`() {
        tracker.open("spblob:abc")
        tracker.onState(Player.STATE_BUFFERING)
        tracker.onState(Player.STATE_READY)
        tracker.onState(Player.STATE_BUFFERING)
        tracker.onState(Player.STATE_READY)
        tracker.onState(Player.STATE_BUFFERING)
        val s = tracker.finish()!!
        assertEquals(2, s.rebuffers)
    }

    @Test
    fun `opening the next source closes the previous one with its summary`() {
        clock = 0
        tracker.open("spblob:first")
        clock = 100
        tracker.onState(Player.STATE_READY)
        val previous = tracker.open("spblob:second")!!
        assertEquals("spblob:first", previous.source)
        assertEquals(100L, previous.msToReady)
        assertEquals("spblob:second", tracker.finish()!!.source)
    }

    @Test
    fun `a source that failed before ready reports no time and its error`() {
        tracker.open("spblob:bad")
        tracker.onState(Player.STATE_BUFFERING)
        tracker.onError("ERROR_CODE_IO_BAD_HTTP_STATUS: 404")
        tracker.onError("a second error is not the cause")
        val s = tracker.finish()!!
        assertNull(s.msToReady)
        assertEquals("ERROR_CODE_IO_BAD_HTTP_STATUS: 404", s.error)
    }

    @Test
    fun `nothing open means nothing to report`() {
        assertNull(tracker.finish())
        assertNull(tracker.onState(Player.STATE_READY))
        tracker.open("spblob:x")
        tracker.finish()
        assertNull(tracker.finish())
    }
}

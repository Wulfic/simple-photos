package com.simplephotos.ui.screens.viewer

import com.simplephotos.testutil.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V5 follow-up: a saved trim is enforced on secure videos too, through the
 * same code the regular viewer uses. The player itself can't run here, so the
 * decision is the pure [trimAction] and the call sites are checked in source.
 */
class VideoTrimTest {

    // ── Viewing ────────────────────────────────────────────────────────────

    @Test
    fun `no trim never acts`() {
        for (pos in listOf(0L, 5_000L, 999_999L)) {
            assertEquals(TrimAction.None, trimAction(pos, 0f, 0f, editMode = false))
            assertEquals(TrimAction.None, trimAction(pos, 0f, 0f, editMode = true))
        }
    }

    @Test
    fun `viewing inside the range plays on`() {
        assertEquals(TrimAction.None, trimAction(2_000L, 2f, 8f, editMode = false))
        assertEquals(TrimAction.None, trimAction(7_999L, 2f, 8f, editMode = false))
    }

    @Test
    fun `viewing at or past the end loops to the start`() {
        assertEquals(TrimAction.SeekTo(2_000L), trimAction(8_000L, 2f, 8f, editMode = false))
        assertEquals(TrimAction.SeekTo(2_000L), trimAction(9_500L, 2f, 8f, editMode = false))
        // End-only trim loops to 0.
        assertEquals(TrimAction.SeekTo(0L), trimAction(8_000L, 0f, 8f, editMode = false))
    }

    @Test
    fun `viewing well before the start is pulled to the start`() {
        // The player's own repeat wrapped to 0 on a start-only trim.
        assertEquals(TrimAction.SeekTo(2_000L), trimAction(0L, 2f, 0f, editMode = false))
        assertEquals(TrimAction.SeekTo(2_000L), trimAction(1_499L, 2f, 8f, editMode = false))
    }

    @Test
    fun `a seek that lands just short of the start is not re-seeked`() {
        // Sync-frame landing slack: without it the poll would seek forever.
        assertEquals(TrimAction.None, trimAction(2_000L - TRIM_START_SLACK_MS, 2f, 8f, editMode = false))
    }

    // ── Editing ────────────────────────────────────────────────────────────

    @Test
    fun `editing pauses on the end handle`() {
        assertEquals(TrimAction.PauseAt(8_000L), trimAction(8_000L, 2f, 8f, editMode = true))
        assertEquals(TrimAction.PauseAt(8_000L), trimAction(8_400L, 2f, 8f, editMode = true))
    }

    @Test
    fun `editing lets the user watch what they cut before the start`() {
        assertEquals(TrimAction.None, trimAction(0L, 2f, 8f, editMode = true))
    }

    @Test
    fun `an end at or before the start is ignored rather than looping forever`() {
        assertEquals(TrimAction.None, trimAction(5_000L, 5f, 5f, editMode = true))
        // Viewing still pulls to the start, but never bounces off the bad end.
        assertEquals(TrimAction.None, trimAction(5_000L, 5f, 4f, editMode = false))
    }

    // ── Edit session duration ──────────────────────────────────────────────

    @Test
    fun `durationKnown fills an unset end and the range`() {
        val e = ViewerEditState()
        e.durationKnown(12.5f)
        assertEquals(12.5f, e.mediaDuration)
        assertEquals(12.5f, e.trimEnd)
    }

    @Test
    fun `durationKnown never moves an end the user set`() {
        val e = ViewerEditState()
        e.trimEnd = 4f
        e.durationKnown(12.5f)
        assertEquals(12.5f, e.mediaDuration)
        assertEquals(4f, e.trimEnd)
    }

    @Test
    fun `durationKnown ignores an unknown length`() {
        val e = ViewerEditState()
        e.mediaDuration = 3f
        e.durationKnown(0f)
        e.durationKnown(-1f)
        assertEquals(3f, e.mediaDuration)
        assertEquals(0f, e.trimEnd)
    }

    // ── Wiring ─────────────────────────────────────────────────────────────

    @Test
    fun `both video pages enforce the trim through the shared effect`() {
        val regular = mainSource("com/simplephotos/ui/screens/viewer/VideoPlayer.kt")
        val secure = mainSource("com/simplephotos/ui/screens/securegallery/SecurePhotoViewer.kt")
        assertTrue("regular viewer lost EnforceVideoTrim", "EnforceVideoTrim(" in regular)
        assertTrue("secure viewer lost EnforceVideoTrim", "EnforceVideoTrim(" in secure)
        // The secure page reads the SAVED trim when not editing.
        assertTrue("secure viewer ignores the saved trim", "savedTrim.trimStart" in secure && "savedTrim.trimEnd" in secure)
        // No second, private copy of the enforcement left behind.
        assertFalse("regular viewer still has its own trim listener", "override fun onEvents" in regular)
    }

    @Test
    fun `both viewers feed the player's length to the edit session`() {
        val regular = mainSource("com/simplephotos/ui/screens/viewer/PhotoViewerScreen.kt")
        val secure = mainSource("com/simplephotos/ui/screens/securegallery/SecurePhotoViewer.kt")
        assertTrue("edit.durationKnown(" in regular)
        assertTrue("edit.durationKnown(" in secure)
    }
}

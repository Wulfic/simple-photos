package com.simplephotos.ui.screens.securegallery

import com.simplephotos.testutil.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q1: Back inside a secure album used to pop the whole `secure_gallery` route
 * (nothing in the Secure Gallery registered a BackHandler), landing in the
 * regular gallery. Back now peels one layer and the last step closes the album.
 */
class SecureBackTest {

    private fun step(
        addPicker: Boolean = false,
        pickerAlbum: Boolean = false,
        libraryPicker: Boolean = false,
        selecting: Boolean = false,
    ) = SecureBack.detailBackStep(addPicker, pickerAlbum, libraryPicker, selecting)

    @Test
    fun `a plain open album closes to the Secure Gallery list`() {
        assertEquals(SecureBackStep.CLOSE_ALBUM, step())
    }

    @Test
    fun `selection is left before the album closes`() {
        assertEquals(SecureBackStep.EXIT_SELECTION, step(selecting = true))
    }

    @Test
    fun `the add picker peels its open album first, then itself`() {
        assertEquals(SecureBackStep.CLOSE_PICKER_ALBUM, step(addPicker = true, pickerAlbum = true))
        assertEquals(SecureBackStep.CLOSE_ADD_PICKER, step(addPicker = true))
        // A stale browsing id with the picker closed must not swallow Back.
        assertEquals(SecureBackStep.CLOSE_ALBUM, step(pickerAlbum = true))
    }

    @Test
    fun `the library picker wins, as it does on screen`() {
        assertEquals(
            SecureBackStep.CLOSE_LIBRARY_PICKER,
            step(addPicker = true, pickerAlbum = true, libraryPicker = true, selecting = true),
        )
    }

    // ── Wiring: Compose + the Hilt view model can't run on the JVM, so pin that
    // the screens route system Back through the order above (as
    // SecureEditWiringTest does for the edit path).

    private val detail = mainSource("com/simplephotos/ui/screens/securegallery/GalleryDetailView.kt")
    private val viewer = mainSource("com/simplephotos/ui/screens/securegallery/SecurePhotoViewer.kt")

    @Test
    fun `the album handles system Back through detailBackStep, not the route pop`() {
        assertTrue("GalleryDetailView must register a BackHandler", detail.contains("BackHandler("))
        assertTrue(detail.contains("SecureBack.detailBackStep("))
        // Each step does something; CLOSE_ALBUM is the album's own onBack (deselect).
        for (s in SecureBackStep.entries) {
            assertTrue("GalleryDetailView must handle $s", detail.contains("SecureBackStep.${s.name} ->"))
        }
        // The album's handler stands down while the viewer (which has its own) is up.
        assertTrue(detail.contains("BackHandler(enabled = viewerIndex == null)"))
    }

    @Test
    fun `the viewer handles system Back - edit first, then close the viewer`() {
        val at = viewer.indexOf("BackHandler {")
        assertTrue("SecurePhotoViewer must register a BackHandler", at > 0)
        val body = viewer.substring(at, viewer.indexOf("\n    }", at))
        assertTrue(body.contains("if (edit.editMode) edit.editMode = false else onBack()"))
    }
}

package com.simplephotos.ui.screens.securegallery

import com.simplephotos.testutil.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V5: the secure viewer edits through the REGULAR viewer's shared pieces, and
 * its Save Copy goes through the SECURE endpoint.
 *
 * The second half is the confidentiality property: the regular
 * `/photos/:id/duplicate` files its copy in the main library, so a secure
 * viewer wired to it would publish an edited copy of a hidden photo. The
 * server side is E2E-tested (test_111); this pins that the client asks for the
 * right one. Source-level for the reason SecureRemovalWiringTest gives —
 * Compose UI can't be asserted on the JVM.
 */
class SecureEditWiringTest {

    private val viewer = mainSource("com/simplephotos/ui/screens/securegallery/SecurePhotoViewer.kt")
    private val viewModel = mainSource("com/simplephotos/ui/screens/securegallery/SecureGalleryViewModel.kt")

    /** Body of view-model member [signature], up to the next KDoc. */
    private fun vmMember(signature: String): String {
        val start = viewModel.indexOf(signature)
        assertTrue("$signature must exist", start > 0)
        val end = viewModel.indexOf("\n    /**", start)
        assertTrue("$signature must be followed by another member", end > start)
        return viewModel.substring(start, end)
    }

    @Test
    fun `the secure viewer uses the shared edit pieces, not copies`() {
        for (call in listOf(
            "rememberViewerEditState()",
            "ViewerEditPanel(",
            "ViewerCropOverlay(",
            ".editDisplay(",
            "editBrightnessFilter(",
        )) {
            assertTrue("SecurePhotoViewer must call $call", viewer.contains(call))
        }
    }

    @Test
    fun `secure Save Copy goes through the secure endpoint only`() {
        assertTrue(
            "the viewer's Save Copy must call the secure view-model path",
            viewer.contains("viewModel.saveSecureCopy("),
        )
        assertTrue(
            "saveSecureCopy must call the secure duplicate",
            vmMember("fun saveSecureCopy(").contains("secureGalleryRepository.duplicateItem("),
        )
        for (src in listOf(viewer, viewModel)) {
            assertFalse(
                "the regular duplicate files the copy in the MAIN library — never from the secure viewer",
                src.contains("duplicatePhoto("),
            )
        }
    }

    @Test
    fun `in-place Save writes the secure item's crop`() {
        assertTrue(viewer.contains("viewModel.setItemCrop(item, meta)"))
    }
}

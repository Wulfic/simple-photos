package com.simplephotos.ui.screens.securegallery

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards that the Z1 helpers are actually **called**, and that the sentences
 * they replaced are gone.
 *
 * This exists because of exactly how Z1 shipped on web: `56f995c` wrote
 * `secureRemovalPrompt`, unit-tested it fully, and wired it into nothing, while
 * the component kept a raw prompt containing the very sentence the helper was
 * written to kill. Its twin *was* wired, which is what made the omission read as
 * done. **A tested helper with no call site is worse than no helper** — the
 * green suite is what stops anyone looking.
 *
 * Compose UI cannot be asserted here (that needs a device, which is the whole
 * reason this class of bug survives on Android longer than on web), so what is
 * checkable is the source: the call site exists, and the false claims do not.
 * Reading source in a test follows web's `safeArea.test.ts` precedent.
 */
class SecureRemovalWiringTest {

    /**
     * Module source root. Gradle runs unit tests with the module directory as
     * the working directory, but walking up makes this survive being run from
     * the repo root too — and a wrong guess would make every assertion below
     * pass vacuously, which is the failure this whole file is about.
     */
    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/src/main/kotlin/$relative")
            if (candidate.isFile) return candidate.readText()
            val here = File(dir, "src/main/kotlin/$relative")
            if (here.isFile) return here.readText()
            dir = dir.parentFile
        }
        throw AssertionError(
            "could not locate $relative from ${System.getProperty("user.dir")} — " +
                "this test cannot pass without reading it"
        )
    }

    private val galleryDetailView =
        source("com/simplephotos/ui/screens/securegallery/GalleryDetailView.kt")
    private val secureViewModel =
        source("com/simplephotos/ui/screens/securegallery/SecureGalleryViewModel.kt")
    private val securePhotoViewer =
        source("com/simplephotos/ui/screens/securegallery/SecurePhotoViewer.kt")
    private val albumDetailScreen =
        source("com/simplephotos/ui/screens/album/AlbumDetailScreen.kt")
    private val galleryListView =
        source("com/simplephotos/ui/screens/securegallery/GalleryListView.kt")
    private val secureLibrary =
        source("com/simplephotos/ui/screens/securegallery/SecureLibrary.kt")

    /** The body of member [signature] of the view model, up to the next KDoc. */
    private fun vmMember(signature: String): String {
        val start = secureViewModel.indexOf(signature)
        assertTrue("$signature must exist", start > 0)
        val end = secureViewModel.indexOf("\n    /**", start)
        assertTrue("$signature must be followed by another member", end > start)
        return secureViewModel.substring(start, end)
    }

    @Test
    fun `the secure removal prompt has a call site`() {
        // L1 routes the decision through SecureLibrary (library / album / legacy);
        // the legacy arm is still the Z1e count path.
        assertTrue(
            "GalleryDetailView must ASK SecureLibrary what removal means — a helper " +
                "nobody calls is how Z1 shipped half-wired the first time",
            galleryDetailView.contains("SecureLibrary.removalDecision("),
        )
        assertTrue(
            "the legacy arm must still ask AlbumRemoval and resolve membership " +
                "rather than assuming it",
            secureLibrary.contains("AlbumRemoval.secureRemovalPrompt(") &&
                secureLibrary.contains("AlbumRemoval.otherSecureAlbumCount("),
        )
    }

    @Test
    fun `the blocked verdict is rendered, not just returned`() {
        // A `when` that handles only Confirm would not compile, but a call site
        // could still drop the refusal by never offering the recovery.
        assertTrue(
            "the refusal must offer the refresh that can resolve it",
            galleryDetailView.contains("SecureRemovalVerdict.Blocked") &&
                galleryDetailView.contains("refreshFeeds()"),
        )
    }

    @Test
    fun `the confirmation counts the same batch the removal will act on`() {
        assertTrue(
            "the prompt must expand bursts through the shared planner, or it " +
                "describes a different set than the one being removed",
            galleryDetailView.contains("SecureMovePlan.expandForRemoval("),
        )
        assertTrue(
            "and so must the removal itself",
            secureViewModel.contains("SecureMovePlan.expandForRemoval("),
        )
    }

    @Test
    fun `pushing to another secure album ADDS instead of moving`() {
        // The reported Z1 bug, in the one place it lived on Android. Both add
        // entry points share one body since L1.
        assertTrue(
            "pushItemsTo must go through the shared add path",
            vmMember("fun pushItemsTo(").contains("addItemsTo("),
        )
        val body = vmMember("private fun addItemsTo(")

        assertTrue(
            "the add path must call addItem — a '+' that moves is the reported bug",
            body.contains("secureGalleryRepository.addItem("),
        )
        assertFalse(
            "the add path must NOT call moveItem: adding a secure photo to a " +
                "second album emptied it out of the first",
            body.contains("moveItem("),
        )
        assertTrue(
            "a 409 is 'already in that album', not a failure",
            body.contains("isConflict("),
        )
    }

    @Test
    fun `an album's picker ADDS from the Secure Gallery (L1)`() {
        // Until L1 the #31 picker pulled rows OUT of other albums (a move). With
        // a Secure Gallery holding every secured photo, an album is a subset of
        // it: filling one is an add, and a move would strip a membership the
        // owner never asked to lose.
        assertTrue(
            "addFromLibrary must go through the shared add path",
            vmMember("fun addFromLibrary(").contains("addItemsTo("),
        )
        assertTrue(
            "the picker must offer Secure Gallery photos the album lacks",
            secureViewModel.contains("SecureLibrary.addableToAlbum("),
        )
        assertFalse(
            "nothing on the secure screen moves rows between albums any more",
            secureViewModel.contains("secureGalleryRepository.moveItem("),
        )
        assertTrue(
            "and the detail view must call it",
            galleryDetailView.contains("viewModel.addFromLibrary("),
        )
    }

    @Test
    fun `no screen still promises the photo returns to the regular gallery`() {
        // The exact literals Z1e deleted. Matching literals rather than the
        // phrase keeps the doc comments — which discuss the false sentence at
        // length, on purpose — from tripping this.
        val lies = listOf(
            "\"The selected photos will return to your regular gallery.\"",
            "\"The photo will return to your regular gallery.\"",
            "\"This burst (all of its frames) will return to your regular gallery.\"",
        )
        for (file in listOf(galleryDetailView, securePhotoViewer)) {
            for (lie in lies) {
                assertFalse("a screen still states $lie unconditionally", file.contains(lie))
            }
        }
    }

    @Test
    fun `the regular album header confirms and offers an add`() {
        // The other half of the reported divergence: a Close icon, no
        // confirmation at all, and no way to file a selection elsewhere.
        assertTrue(
            "removing from an ordinary album must confirm",
            albumDetailScreen.contains("AlbumRemoval.albumRemovalPrompt("),
        )
        assertTrue(
            "and the header must offer the add the report asked for",
            albumDetailScreen.contains("AlbumPickerDialog("),
        )
    }

    @Test
    fun `deleting a secure album asks first, in web's words, from inside the album (S4, L1)`() {
        // It used to arm a destructive delete on the first tap and fire on the
        // second, with no dialog and no statement of what happens to the photos.
        assertTrue(
            "the album view must ask AlbumRemoval what to say, with the count, before deleting",
            galleryDetailView.contains("AlbumRemoval.secureAlbumDeletePrompt(openAlbum.name, openAlbum.itemCount)") &&
                galleryDetailView.contains("AlertDialog("),
        )
        assertFalse(
            "the two-tap delete must be gone",
            galleryListView.contains("Tap again to confirm delete"),
        )
        // Owner, 2026-12-01: no trash icon on every album tile.
        assertFalse(
            "album tiles must not carry a delete icon",
            galleryListView.contains("Icons.Default.Delete"),
        )
    }

    @Test
    fun `adds carry whole stacks (S5)`() {
        assertTrue(
            "the add path must expand picks through SecureMovePlan.expandBurstSelection, " +
                "or a burst tile carries only its cover",
            vmMember("private fun addItemsTo(").contains("SecureMovePlan.expandBurstSelection("),
        )
    }

    @Test
    fun `logout deletes the decrypted full-GIF cache (G)`() {
        // FullGifCache keeps DECRYPTED copies of the account's GIFs on disk. A
        // logout that forgets it leaves them for the next account to read.
        val auth = source("com/simplephotos/data/repository/AuthRepository.kt")
        val start = auth.indexOf("private suspend fun wipeLocalAccount(")
        assertTrue("wipeLocalAccount must exist", start > 0)
        val body = auth.substring(start)
        assertTrue(
            "wipeLocalAccount must delete FullGifCache.DIR_NAME recursively",
            body.contains("FullGifCache.DIR_NAME") && body.contains("gifCache.deleteRecursively()"),
        )
        assertTrue(
            "and the Albums tab's cached Discover lists (D2) — this account's names",
            body.contains("DiscoverCache.FILE_NAME") && body.contains("discover.delete()"),
        )
        val cache = source("com/simplephotos/ui/components/FullGifCache.kt")
        assertTrue(
            "and the cache must live under that name",
            cache.contains("File(context.cacheDir, DIR_NAME)"),
        )
    }
}

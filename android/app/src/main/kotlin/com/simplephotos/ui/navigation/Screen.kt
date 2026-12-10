/**
 * Sealed hierarchy of navigation route definitions used by [NavGraph].
 */
package com.simplephotos.ui.navigation

/** Navigation route definitions for [NavGraph]. */
sealed class Screen(val route: String) {
    data object ServerSetup : Screen("server_setup")
    data object Login : Screen("login")
    data object Register : Screen("register")
    data object Gallery : Screen("gallery")
    data object AlbumList : Screen("album_list")
    data object AlbumDetail : Screen("album_detail/{albumId}") {
        fun createRoute(albumId: String) = "album_detail/$albumId"
    }
    data object PhotoViewer : Screen("photo_viewer/{photoId}?albumId={albumId}&slideshow={slideshow}&handoff={handoff}") {
        /**
         * [slideshow]: open in slideshow mode (Q4) — the pager advances on a timer.
         * [handoff]: a `ViewerHandoffStore` nonce for the launching grid's list (Q9).
         */
        fun createRoute(
            photoId: String,
            albumId: String? = null,
            slideshow: Boolean = false,
            handoff: String? = null,
        ): String {
            val params = buildList {
                if (albumId != null) add("albumId=$albumId")
                if (slideshow) add("slideshow=true")
                if (handoff != null) add("handoff=$handoff")
            }
            val base = "photo_viewer/$photoId"
            return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
        }
    }
    data object Settings : Screen("settings")
    data object Search : Screen("search")
    data object Trash : Screen("trash")
    data object TwoFactorSetup : Screen("two_factor_setup")
    data object FolderSelection : Screen("folder_selection")
    data object SecureGallery : Screen("secure_gallery")
    /**
     * One secure photo, opened from a viewer's "Open in new window" (V1). Lands
     * on the Secure Gallery's password gate first — a new window has its own
     * ViewModel, so it is never already unlocked — then opens [albumId] (an
     * album, the Secure Gallery, or a secure smart album) on [itemId].
     */
    data object SecureItem : Screen("secure_item/{albumId}/{itemId}") {
        fun createRoute(albumId: String, itemId: String) = "secure_item/$albumId/$itemId"
    }
    data object SharedAlbums : Screen("shared_albums")
    /** One shared album (Q12c): grid + members + ⋮. */
    data object SharedAlbumDetail : Screen("shared_album/{albumId}") {
        fun createRoute(albumId: String) = "shared_album/${android.net.Uri.encode(albumId)}"
    }
    /** The shared-album viewer (Q12c); [slideshow] opens it in slideshow mode. */
    data object SharedViewer : Screen("shared_album/{albumId}/photo/{ref}?slideshow={slideshow}") {
        fun createRoute(albumId: String, ref: String, slideshow: Boolean = false) =
            "shared_album/${android.net.Uri.encode(albumId)}/photo/${android.net.Uri.encode(ref)}" +
                if (slideshow) "?slideshow=true" else ""
    }
    data object Diagnostics : Screen("diagnostics")
    // ── Smart album sub-pages (entered from Albums screen, not Library hub) ──
    // Optional query args put the People list into "assign a face to a person"
    // mode, launched from the photo viewer's Info panel.
    data object People : Screen("library/people?assignPhoto={assignPhoto}&assignDetection={assignDetection}") {
        /** Plain entry (no assign mode) — used from the Albums screen. */
        const val base = "library/people"
        fun createAssignRoute(photoId: String, detectionId: Long) =
            "library/people?assignPhoto=$photoId&assignDetection=$detectionId"
    }
    /** O2 "Same person?" review. Not under `library/people/` — that is
     *  `PersonDetail`'s `{clusterId}` pattern. */
    data object PeopleSuggestions : Screen("library/people-suggestions")
    /** O3 "Same pet?" review (not under `library/pets/` — `PetDetail`'s pattern). */
    data object PetSuggestions : Screen("library/pet-suggestions")
    data object Pets : Screen("library/pets")
    data object Memories : Screen("library/memories")
    data object Trips : Screen("library/trips")
    data object PersonDetail : Screen("library/people/{clusterId}") {
        fun createRoute(clusterId: Long) = "library/people/$clusterId"
    }
    data object PetDetail : Screen("library/pets/{clusterId}") {
        fun createRoute(clusterId: Long) = "library/pets/$clusterId"
    }
    data object MemoryDetail : Screen("library/memories/{memoryId}") {
        fun createRoute(memoryId: String) = "library/memories/$memoryId"
    }
    data object TripDetail : Screen("library/trips/{tripId}") {
        fun createRoute(tripId: String) = "library/trips/$tripId"
    }
}

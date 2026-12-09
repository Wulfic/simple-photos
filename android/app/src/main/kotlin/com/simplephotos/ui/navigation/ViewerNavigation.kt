package com.simplephotos.ui.navigation

import androidx.navigation.NamedNavArgument
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.navArgument
import com.simplephotos.data.album.VIEWER_HANDOFF_ARG
import com.simplephotos.data.album.ViewerHandoffStore

/**
 * The viewer destination's arguments. Defined once so `NavGraph` and the
 * real-navigation test (`ViewerHandoffNavTest`) declare the same destination —
 * a missing `handoff` argument would silently drop the grid's list (Q9).
 */
internal val photoViewerArguments: List<NamedNavArgument> = listOf(
    navArgument("photoId") { type = NavType.StringType },
    navArgument("albumId") { type = NavType.StringType; nullable = true; defaultValue = null },
    navArgument("slideshow") { type = NavType.BoolType; defaultValue = false },
    navArgument(VIEWER_HANDOFF_ARG) { type = NavType.StringType; nullable = true; defaultValue = null },
)

/**
 * Open the viewer on [photoId], handing it [photoIds] — the launching grid's own
 * resolved order (#52 E3a, Q9).
 *
 * For the grids that resolve from *server* endpoints (Search, People, Pets,
 * Memories, Trips): relevance ranking / cluster order / curation order, none of
 * which the viewer can rebuild. The gallery and album detail deliberately do
 * NOT use this — `AlbumPhotoResolver` rebuilds their grids' lists exactly (E3).
 *
 * The list is parked in [ViewerHandoffStore] and the route carries its nonce.
 * It must NOT ride `currentBackStackEntry.savedStateHandle` (the E3a version):
 * that handle is never the one Hilt gives the viewer's ViewModel, so the list
 * never arrived and the viewer paged the whole gallery (Q9).
 */
internal fun NavController.navigateToViewer(
    photoId: String,
    photoIds: List<String>,
    slideshow: Boolean = false,
) {
    val handoff = ViewerHandoffStore.put(photoIds)
    navigate(Screen.PhotoViewer.createRoute(photoId, slideshow = slideshow, handoff = handoff))
}

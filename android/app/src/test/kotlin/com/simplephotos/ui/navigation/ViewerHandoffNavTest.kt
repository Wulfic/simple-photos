package com.simplephotos.ui.navigation

import android.app.Application
import androidx.compose.foundation.text.BasicText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.compose.ui.test.junit4.createComposeRule
import com.simplephotos.data.album.takeViewerHandoff
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Q9: the People / Pets / Memories / Trips / Search grids hand their list to the
 * viewer through REAL Navigation, and the viewer's ViewModel must see it.
 *
 * E3a's handoff was only ever tested as pure functions. Through Navigation it
 * never arrived: it rode `NavBackStackEntry.savedStateHandle`, which is a
 * different object from the `SavedStateHandle` Hilt injects into the ViewModel
 * (`SavedStateHandleSupport.createSavedStateHandle(extras)`, keyed per
 * ViewModel). The ViewModel saw null and paged the whole gallery.
 *
 * [ProbeViewModel] is built with `createSavedStateHandle()` — the exact call
 * Hilt's `HiltViewModelFactory` makes — and reads with the production
 * [takeViewerHandoff], so it sees what `PhotoViewerViewModel` sees.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ViewerHandoffNavTest {

    @get:Rule
    val compose = createComposeRule()

    class ProbeViewModel(handle: SavedStateHandle) : ViewModel() {
        val photoId: String? = handle["photoId"]
        val handoff: List<String>? = takeViewerHandoff(handle)
    }

    private lateinit var nav: NavHostController
    private var probe: ProbeViewModel? = null

    private fun host() {
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "grid") {
                composable("grid") { BasicText("grid") }
                composable(Screen.PhotoViewer.route, arguments = photoViewerArguments) {
                    probe = viewModel { ProbeViewModel(createSavedStateHandle()) }
                    BasicText("viewer")
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `the viewer's ViewModel receives the grid's list through real navigation`() {
        host()
        compose.runOnUiThread { nav.navigateToViewer("b", listOf("a", "b", "c")) }
        compose.waitForIdle()

        val vm = checkNotNull(probe) { "viewer destination never composed" }
        assertEquals("b", vm.photoId)
        assertEquals(listOf("a", "b", "c"), vm.handoff)
    }

    @Test
    fun `a second tap hands over the second list, not the first`() {
        host()
        compose.runOnUiThread { nav.navigateToViewer("a", listOf("a", "b")) }
        compose.waitForIdle()
        compose.runOnUiThread { nav.popBackStack() }
        compose.waitForIdle()
        compose.runOnUiThread { nav.navigateToViewer("y", listOf("x", "y", "z")) }
        compose.waitForIdle()

        assertEquals(listOf("x", "y", "z"), checkNotNull(probe).handoff)
    }
}

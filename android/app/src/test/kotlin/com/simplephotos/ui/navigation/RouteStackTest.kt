package com.simplephotos.ui.navigation

import android.app.Application
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The #37 back cap used `NavController.currentBackStack`, which is
 * `@RestrictTo(LIBRARY_GROUP)` — the one Android lint ERROR on dev. Its
 * replacement rebuilds the stack from public API; these tests pin the rebuild
 * against a real NavHost so the cap keeps seeing the same depth.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RouteStackTest {

    @get:Rule
    val compose = createComposeRule()

    private fun e(id: String, route: String = id) = TrackedEntry(id, route)

    // ── reconcileBackStack (pure) ────────────────────────────────────────

    @Test
    fun `the root entry starts the stack`() {
        assertEquals(listOf(e("g")), reconcileBackStack(emptyList(), e("g"), null))
    }

    @Test
    fun `a push keeps everything below it`() {
        val s = listOf(e("g"), e("a"))
        assertEquals(listOf(e("g"), e("a"), e("b")), reconcileBackStack(s, e("b"), e("a")))
    }

    @Test
    fun `a pop lands on the older entry and drops what was above it`() {
        val s = listOf(e("g"), e("a"), e("b"), e("c"))
        assertEquals(listOf(e("g"), e("a")), reconcileBackStack(s, e("a"), e("g")))
    }

    @Test
    fun `popUpTo plus push drops the popped entries`() {
        val s = listOf(e("g"), e("a"), e("b"), e("c"))
        assertEquals(listOf(e("g"), e("x")), reconcileBackStack(s, e("x"), e("g")))
    }

    @Test
    fun `an untracked predecessor re-anchors instead of inventing depth`() {
        val s = listOf(e("g"), e("a"))
        assertEquals(listOf(e("p"), e("x")), reconcileBackStack(s, e("x"), e("p")))
    }

    @Test
    fun `the same route twice is two entries`() {
        val s = listOf(e("g", "gallery"), e("1", "albums"))
        assertEquals(
            listOf(e("g", "gallery"), e("1", "albums"), e("2", "albums")),
            reconcileBackStack(s, e("2", "albums"), e("1", "albums")),
        )
    }

    // ── rememberRouteStack against a real NavHost ────────────────────────

    @Test
    fun `the tracked stack follows pushes, pops and popUpTo on a real NavHost`() {
        lateinit var nav: NavHostController
        var seen: List<String?> = emptyList()
        compose.setContent {
            nav = rememberNavController()
            val stack by rememberRouteStack(nav)
            seen = stack
            NavHost(nav, startDestination = "gallery") {
                for (r in listOf("gallery", "albums", "search", "people")) {
                    composable(r) { BasicText(r) }
                }
            }
        }
        fun go(block: () -> Unit, expected: List<String>) {
            compose.runOnIdle(block)
            compose.waitForIdle()
            assertEquals(expected, seen.filterNotNull())
        }
        compose.waitForIdle()
        assertEquals(listOf("gallery"), seen.filterNotNull())
        go({ nav.navigate("albums") }, listOf("gallery", "albums"))
        go({ nav.navigate("search") }, listOf("gallery", "albums", "search"))
        go({ nav.navigate("albums") }, listOf("gallery", "albums", "search", "albums"))
        go({ nav.popBackStack() }, listOf("gallery", "albums", "search"))
        go({ nav.navigate("people") { popUpTo("gallery") } }, listOf("gallery", "people"))
        repeat(MAX_BACK_HISTORY + 1) { i ->
            go({ nav.navigate(if (i % 2 == 0) "albums" else "search") },
                listOf("gallery", "people") + (0..i).map { if (it % 2 == 0) "albums" else "search" })
        }
        assertTrue(
            "the cap must see the real depth",
            shouldJumpToGalleryOnBack(seen, seen.last()),
        )
    }

    // ── guard: the restricted API stays out ──────────────────────────────

    @Test
    fun `no main source reads the restricted currentBackStack`() {
        val root = listOf("src/main/kotlin", "app/src/main/kotlin")
            .map(::File).firstOrNull { it.isDirectory }
            ?: error("main sources not found from ${File(".").absolutePath}")
        val restricted = Regex("""\.currentBackStack\b(?!Entry)""")
        val hits = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { f -> f.readLines().mapIndexedNotNull { i, l -> if (restricted.containsMatchIn(l) && !l.trimStart().startsWith("*")) "${f.name}:${i + 1}" else null } }
            .toList()
        assertEquals("RestrictedApi currentBackStack is back: $hits", emptyList<String>(), hits)
    }
}

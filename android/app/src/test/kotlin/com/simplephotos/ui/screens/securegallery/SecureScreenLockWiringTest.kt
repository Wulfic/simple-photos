package com.simplephotos.ui.screens.securegallery

import com.simplephotos.testutil.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q11 wiring. [LockOnScreenOffTest] proves the trigger and [SecureLockedBarTest]
 * the bar; what's left is that the real screen, view-model and nav graph are
 * connected to them — Compose with the Hilt view-model can't run on the JVM
 * (same reason as SecureEditWiringTest), so the source is what's checkable.
 */
class SecureScreenLockWiringTest {

    private val screen = mainSource("com/simplephotos/ui/screens/securegallery/SecureGalleryScreen.kt")
    private val viewModel = mainSource("com/simplephotos/ui/screens/securegallery/SecureGalleryViewModel.kt")
    private val navGraph = mainSource("com/simplephotos/ui/navigation/NavGraph.kt")

    /** Body of view-model function [signature], up to the next member at class depth. */
    private fun vmFun(signature: String): String {
        val start = viewModel.indexOf(signature)
        assertTrue("$signature must exist", start > 0)
        val end = viewModel.indexOf("\n    }\n", start)
        assertTrue(end > start)
        return viewModel.substring(start, end)
    }

    @Test
    fun `the secure screen locks through the view-model and only then leaves`() {
        assertTrue("SecureGalleryScreen must use LockOnScreenOff", screen.contains("LockOnScreenOff {"))
        assertTrue(
            "the screen leaves only when something was actually locked",
            Regex("""if \(viewModel\.lockForScreenOff\([^)]*\)\) onLocked\(\)""").containsMatchIn(screen),
        )
    }

    /**
     * The lock flips isAuthenticated off before the route is gone; the
     * outgoing route still composes during the nav exit transition. Drawing
     * the gate there would auto-launch the fingerprint prompt over the gallery.
     */
    @Test
    fun `a screen-off lock never draws the gate (it would pop the fingerprint prompt)`() {
        val guard = screen.indexOf("if (viewModel.lockedForScreenOff) return")
        val gate = screen.indexOf("PasswordGate(")
        assertTrue("the screen must draw nothing while leaving after a screen-off lock", guard in 0 until gate)
        assertTrue("lockForScreenOff must raise the flag", vmFun("fun lockForScreenOff(").contains("lockedForScreenOff = true"))
    }

    @Test
    fun `both secure routes go home and show the bar on a lock`() {
        val calls = Regex("""SecureGalleryScreen\(""").findAll(navGraph).count()
        val wired = Regex("""onLocked = onSecureLocked""").findAll(navGraph).count()
        assertEquals("every SecureGalleryScreen route (gallery + V1 new window) must pass onLocked", calls, wired)
        assertTrue(calls >= 2)
        assertTrue("the lock goes to the regular gallery", navGraph.contains("navigateHome()\n        secureLockedNotice = true"))
        assertTrue("the bar is drawn by the nav graph", navGraph.contains("SecureLockedBar("))
    }

    @Test
    fun `the lock forgets the token and caches, and stops an unlock still in flight`() {
        val lock = vmFun("fun lockForScreenOff(")
        assertTrue("must bump the epoch first", lock.contains("lockEpoch++"))
        assertTrue("must run the shared reset", lock.contains("forgetUnlock()"))
        val reset = vmFun("private fun forgetUnlock(")
        for (step in listOf("GalleryTokenHolder.clearIfCurrent(", "galleryToken = \"\"", "isAuthenticated = false",
            "thumbCache.clear()", "fullGifCache.clear()", "deselectGallery()")) {
            assertTrue("forgetUnlock must do $step", reset.contains(step))
        }
        val unlock = vmFun("fun unlock(")
        val captured = unlock.indexOf("val epoch = lockEpoch")
        val request = unlock.indexOf("secureGalleryRepository.unlock(")
        val check = unlock.indexOf("if (epoch != lockEpoch)")
        val adopt = unlock.indexOf("adoptToken(")
        assertTrue("unlock must capture the epoch before asking", captured in 0 until request)
        assertTrue("and drop the answer if locked meanwhile, before adopting it", check in request until adopt)
    }
}

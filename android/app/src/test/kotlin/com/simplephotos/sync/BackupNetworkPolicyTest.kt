package com.simplephotos.sync

import androidx.work.NetworkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * N11a: automatic backup follows the Wi-Fi-only setting (owner, 2026-12-01);
 * a backup the user asked for may use any network.
 *
 * Measured before this: the setting's key was never written by anything, the
 * background schedule always waited for Wi-Fi, and opening the app uploaded on
 * any network — the two automatic paths disagreed, and neither read the pref.
 */
class BackupNetworkPolicyTest {

    @Test
    fun `automatic backup on Wi-Fi only waits for an unmetered network`() {
        assertEquals(NetworkType.UNMETERED, backupNetworkType(wifiOnly = true, userInitiated = false))
    }

    @Test
    fun `automatic backup with Wi-Fi only off uses any network`() {
        assertEquals(NetworkType.CONNECTED, backupNetworkType(wifiOnly = false, userInitiated = false))
    }

    @Test
    fun `a backup the user asked for uses any network either way`() {
        assertEquals(NetworkType.CONNECTED, backupNetworkType(wifiOnly = true, userInitiated = true))
        assertEquals(NetworkType.CONNECTED, backupNetworkType(wifiOnly = false, userInitiated = true))
    }

    // ── Wiring ───────────────────────────────────────────────────────────

    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/src/main/kotlin/$relative")
            if (candidate.isFile) return candidate.readText()
            val here = File(dir, "src/main/kotlin/$relative")
            if (here.isFile) return here.readText()
            dir = dir.parentFile
        }
        throw AssertionError("could not locate $relative from ${System.getProperty("user.dir")}")
    }

    private val scheduler = source("com/simplephotos/sync/SyncScheduler.kt")

    @Test
    fun `every request's network comes from the one policy`() {
        assertFalse("no hard-coded network choice left", scheduler.contains("NetworkType.UNMETERED else NetworkType.CONNECTED"))
        assertFalse(scheduler.contains(".setRequiredNetworkType(NetworkType.CONNECTED)"))
        assertTrue(scheduler.contains("backupNetworkType("))
    }

    @Test
    fun `a changed setting replaces the periodic schedule instead of keeping the old one`() {
        assertTrue(scheduler.contains("ExistingPeriodicWorkPolicy.UPDATE"))
        assertFalse(scheduler.contains("ExistingPeriodicWorkPolicy.KEEP"))
    }

    @Test
    fun `opening the app reads the setting instead of the defaults`() {
        val gallery = source("com/simplephotos/ui/screens/gallery/GalleryScreen.kt")
        assertFalse(gallery.contains("SyncScheduler.schedule(context)"))
        assertFalse(gallery.contains("SyncScheduler.triggerNow(context)"))
        assertTrue(gallery.contains("viewModel.startBackups("))
    }

    @Test
    fun `the setting can actually be changed`() {
        val settings = source("com/simplephotos/ui/screens/settings/SettingsViewModel.kt")
        assertTrue(settings.contains("it[KEY_WIFI_ONLY_BACKUP] ="))
        assertTrue("a change must re-schedule", settings.contains("SyncScheduler.schedule("))
    }
}

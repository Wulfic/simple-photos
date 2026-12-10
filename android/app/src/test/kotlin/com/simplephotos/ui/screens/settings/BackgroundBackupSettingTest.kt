package com.simplephotos.ui.screens.settings

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * N11c: Android lets a background app start a foreground service only when the
 * user has turned battery optimisation off for it ("The user turns off battery
 * optimizations for your app" — developer.android.com, restrictions on
 * background starts). Without it every background backup pass is refused its
 * foreground service and cut at ~10 min (measured in the phone's logs). The
 * setting must exist, show its real state, and ask for the exemption.
 */
class BackgroundBackupSettingTest {

    private fun file(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            listOf("app/src/main/$relative", "src/main/$relative").forEach {
                val f = File(dir, it)
                if (f.isFile) return f.readText()
            }
            dir = dir.parentFile
        }
        throw AssertionError("could not locate $relative from ${System.getProperty("user.dir")}")
    }

    private val screen = file("kotlin/com/simplephotos/ui/screens/settings/SettingsScreen.kt")
    private val vm = file("kotlin/com/simplephotos/ui/screens/settings/SettingsViewModel.kt")
    private val manifest = file("AndroidManifest.xml")

    @Test
    fun `the app may ask for the exemption`() {
        assertTrue(manifest.contains("android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"))
    }

    @Test
    fun `the setting shows the real state and re-reads it when the user comes back`() {
        assertTrue(vm.contains("isIgnoringBatteryOptimizations("))
        assertTrue(screen.contains("viewModel.refreshBackgroundBackup()"))
        // Via the UI-provided owner + an observer. This used to assert
        // `LifecycleResumeEffect`, which crashed Settings on open (N12 —
        // see LifecycleComposeGuardTest).
        assertTrue(screen.contains("LocalLifecycleOwner.current"))
        assertTrue(screen.contains("Lifecycle.Event.ON_RESUME) viewModel.refreshBackgroundBackup()"))
    }

    @Test
    fun `the button asks for the exemption, with a fallback when the dialog is missing`() {
        assertTrue(screen.contains("Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"))
        assertTrue(screen.contains("Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS"))
    }
}

package com.simplephotos.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * N12: opening Settings crashed the app on every tap (5 crashes in the phone's
 * logs, 2026-12-01) with
 * `IllegalStateException: CompositionLocal LocalLifecycleOwner not present`.
 *
 * Every API in `androidx.lifecycle.compose` (lifecycle 2.8: `LifecycleResumeEffect`,
 * `LifecycleStartEffect`, `LifecycleEventEffect`, `collectAsStateWithLifecycle`,
 * its `LocalLifecycleOwner`) reads lifecycle's OWN `LocalLifecycleOwner`. Only
 * Compose UI 1.7+ provides that local; this app's BOM is older, so the call
 * compiles cleanly and throws on first composition. No JVM test can compose a
 * screen, so the only checkable guard is the source: while the BOM is pre-UI-1.7,
 * no main source may touch that package. Use
 * `androidx.compose.ui.platform.LocalLifecycleOwner` + `DisposableEffect` +
 * `LifecycleEventObserver` (see `AlbumListScreen`) instead.
 */
class LifecycleComposeGuardTest {

    /** First BOM that ships Compose UI 1.7, which provides lifecycle's local. */
    private val firstSafeBom = "2024.09.00"

    private fun moduleRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "app/src/main/kotlin").isDirectory) return File(dir, "app")
            if (File(dir, "src/main/kotlin").isDirectory && File(dir, "build.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("could not locate the app module from ${System.getProperty("user.dir")}")
    }

    private fun composeBom(): String {
        val toml = File(moduleRoot().parentFile, "gradle/libs.versions.toml")
        assertTrue("missing $toml — this guard cannot judge the BOM without it", toml.isFile)
        val line = toml.readLines().firstOrNull { it.trim().startsWith("compose-bom =") }
            ?: throw AssertionError("no compose-bom version in $toml")
        return line.substringAfter('"').substringBefore('"')
    }

    @Test
    fun `no screen uses lifecycle-compose effects while Compose UI cannot provide their owner`() {
        val bom = composeBom()
        if (bom >= firstSafeBom) return // UI 1.7+ provides the local; the hazard is gone.

        val sources = moduleRoot().resolve("src/main/kotlin").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        assertTrue("found no main sources — the scan would pass vacuously", sources.size > 50)

        val offenders = sources.flatMap { f ->
            f.readLines().withIndex()
                .filter { (_, l) -> "androidx.lifecycle.compose." in l }
                .map { (i, l) -> "${f.name}:${i + 1}: ${l.trim()}" }
        }
        assertEquals(
            "Compose BOM $bom (< $firstSafeBom) does not provide lifecycle's " +
                "LocalLifecycleOwner — these crash on first composition (N12):\n" +
                offenders.joinToString("\n"),
            emptyList<String>(),
            offenders
        )
    }
}

package com.simplephotos.ui.screens.album

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * N7: People / Pets / Memories / Trips vanished while the server was busy —
 * each was loaded once inside `catch (_: Exception) {}`. A ViewModel with nine
 * injected repositories can't be built in a JVM test, so this guards the
 * source: every discover list goes through loadWithRetry and reports to the
 * diagnostic logger (→ the server's client_logs), and the silent catches are gone.
 */
class DiscoverSectionsWiringTest {

    private val vm: String by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        val rel = "com/simplephotos/ui/screens/album/AlbumViewModel.kt"
        while (dir != null) {
            listOf("app/src/main/kotlin/$rel", "src/main/kotlin/$rel").forEach {
                val f = File(dir, it)
                // Normalised: a Windows checkout is CRLF (autocrlf).
                if (f.isFile) return@lazy f.readText().replace("\r\n", "\n")
            }
            dir = dir.parentFile
        }
        throw AssertionError("could not locate AlbumViewModel.kt from ${System.getProperty("user.dir")}")
    }

    private val body: String by lazy {
        val start = vm.indexOf("fun loadDiscoverSections(")
        assertTrue("loadDiscoverSections not found", start >= 0)
        val end = vm.indexOf("\n    }\n", start)
        assertTrue("could not find the end of loadDiscoverSections", end > start)
        vm.substring(start, end)
    }

    @Test
    fun `no discover list swallows its failure`() {
        assertFalse(body.contains("catch (_: Exception) {}"))
    }

    @Test
    fun `every discover list retries and is reported by section`() {
        for ((section, call) in listOf(
            "people" to "aiRepository.listFaceClusters()",
            "pets" to "aiRepository.listPetClusters()",
            "memories" to "geoRepository.listMemories()",
            "trips" to "geoRepository.listTrips()",
        )) {
            assertTrue("$section is not loaded through loadSection", body.contains("loadSection(diag, \"$section\") { $call }"))
        }
        assertTrue(vm.contains("loadWithRetry("))
        assertTrue(vm.contains("diag.warn("))
        assertTrue("the logger is never flushed to the server", body.contains("diag.flush()"))
    }
}

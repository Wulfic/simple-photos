package com.simplephotos.sync

import androidx.work.WorkInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BackupStopReportTest {

    @Test
    fun `the reasons a background pass is cut off read as words`() {
        assertEquals("timeout", stopReasonName(WorkInfo.STOP_REASON_TIMEOUT))
        assertEquals("network_lost", stopReasonName(WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY))
        assertEquals("app_standby", stopReasonName(WorkInfo.STOP_REASON_APP_STANDBY))
        assertEquals("background_restriction", stopReasonName(WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION))
        assertEquals("unknown(9999)", stopReasonName(9999))
    }

    @Test
    fun `the stop line says how far the pass got`() {
        val ctx = backupStopContext(WorkInfo.STOP_REASON_TIMEOUT, reached = 4310, total = 9743, uploaded = 1, adopted = 4100)
        assertEquals("timeout", ctx["stopReason"])
        assertEquals("4310", ctx["reached"])
        assertEquals("9743", ctx["total"])
        assertEquals("4100", ctx["adoptedFromServer"])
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

    private val worker = source("com/simplephotos/sync/BackupWorker.kt")

    @Test
    fun `a system stop is logged and re-thrown, not reported as a crash to retry`() {
        val cancel = worker.indexOf("catch (e: CancellationException)")
        val generic = worker.indexOf("catch (e: Exception) {\n            diag.error(TAG, \"Backup worker crashed")
            .let { if (it < 0) worker.indexOf("Backup worker crashed") else it }
        assertTrue("the pass must catch cancellation on its own", cancel >= 0)
        assertTrue("…before the generic crash handler", cancel < generic)
        assertTrue(worker.contains("backupStopContext("))
        assertTrue("the stop line must survive the cancellation", worker.contains("withContext(NonCancellable)"))
    }

    @Test
    fun `a stop mid-upload does not fail the row it was on, or every row after it`() {
        val uploadFailed = worker.indexOf("diag.error(TAG, \"Upload failed:")
        val rethrowBefore = worker.lastIndexOf("catch (e: CancellationException)", uploadFailed)
        val previousGenericCatch = worker.lastIndexOf("catch (e: Exception)", uploadFailed)
        assertTrue("per-item catch must rethrow cancellation first",
            rethrowBefore in 0 until previousGenericCatch)
        val dedupFailed = worker.indexOf("Failed to register hash-dedup copy")
        assertTrue(worker.lastIndexOf("catch (e: CancellationException)", dedupFailed) >
            worker.lastIndexOf("Registered copy via hash-dedup", dedupFailed))
    }

    @Test
    fun `a refused foreground service says whether battery optimisation is off`() {
        assertTrue(worker.contains("\"ignoringBatteryOptimizations\""))
    }
}

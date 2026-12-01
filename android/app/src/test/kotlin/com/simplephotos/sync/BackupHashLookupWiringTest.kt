package com.simplephotos.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TODO.md F2b — the upload loop asks the server before it moves any bytes.
 *
 * `ServerHashLookupTest` proves the decision; this proves the loop acts on it.
 * Room cannot run in a JVM test here (no Robolectric), so — as with the D4 and
 * Z1 guards — what is checkable is the source of the loop. A lookup wired in
 * *after* thumbnail generation or the upload would pass every helper test and
 * still send every byte.
 */
class BackupHashLookupWiringTest {

    private val worker: String = source("com/simplephotos/sync/BackupWorker.kt")

    private val pass: String = run {
        val src = worker
        val start = src.indexOf("private suspend fun runBackupPass()")
        val end = src.indexOf("private fun generateVideoThumbnail(")
        check(start >= 0 && end > start) { "could not isolate the backup pass — the guard would pass vacuously" }
        src.substring(start, end)
    }

    private fun at(needle: String): Int = pass.indexOf(needle).also {
        check(it >= 0) { "'$needle' not found in the backup pass — update this guard with the code" }
    }

    @Test
    fun `the lookup is made once per pass, not once per photo`() {
        assertTrue(at("ServerHashLookup(") < at("for (snapshot in genuinelyPending)"))
    }

    @Test
    fun `the server is asked before a thumbnail is made or a byte is uploaded`() {
        val ask = at("hashLookup.find(contentHash)")
        assertTrue("asked before the hash exists", at("var contentHash: String") < ask)
        assertTrue("thumbnail generated before asking", ask < at("val thumbnailData ="))
        assertTrue("chunked upload before asking", ask < at("photoRepository.uploadPhotoChunked("))
        assertTrue("inline upload before asking", ask < at("photoRepository.uploadPhoto("))
    }

    @Test
    fun `a held hash adopts the server photo and skips the upload`() {
        val held = pass.substring(at("is HashLookup.Held")).substringBefore("continue")
        assertTrue("the loop adopts through the shared helper", held.contains("adoptServerCopy("))
        assertFalse("a held hash must not upload", Regex("""upload\w*\(""").containsMatchIn(held))

        val adopt = worker.substring(worker.indexOf("private suspend fun adoptServerCopy(")).substringBefore("\n    }\n")
        check(adopt.length > 40) { "could not isolate adoptServerCopy" }
        assertTrue("the row must take the server's ids", adopt.contains("markSynced(") && adopt.contains("held.blobId"))
        assertTrue("another row may already draw that photo (D2)", adopt.contains("collapseTwinsOf(held.photoId)"))
        assertFalse("adopting must not upload", Regex("""upload\w*\(""").containsMatchIn(adopt))
    }

    // ── N4 (TODO §4g): verify before announcing ─────────────────────────

    @Test
    fun `the triage runs before the pass reports or announces any encryption work`() {
        val triage = at("BackupTriage(")
        assertTrue("lookup must exist before the triage uses it", at("ServerHashLookup(") < triage)
        assertTrue("contribution reported before the triage", triage < at("EncryptionContribution.report("))
        assertTrue("notification announced before the triage", triage < at("item(s) to back up"))
        assertTrue("and both come before the upload loop", at("item(s) to back up") < at("for (snapshot in genuinelyPending)"))
    }

    @Test
    fun `the notification counts what the triage found new, not every pending row`() {
        assertTrue(pass.contains("\"\${triage.toUpload} item(s) to back up\""))
        assertFalse(pass.contains("\"\${genuinelyPending.size} item(s) to back up\""))
    }

    @Test
    fun `the triage adopts through the same helper as the loop`() {
        val triage = pass.substring(at("BackupTriage(")).substringBefore(").run(")
        assertTrue(triage.contains("adoptServerCopy("))
        assertTrue("the fresh hash is stored for the pending count", triage.contains("setPendingPhotoHash("))
    }

    @Test
    fun `the upload loop reuses the triage hash instead of re-reading every file`() {
        assertTrue(pass.contains("triage.hashes[photo.localId]"))
        val read = at("val triaged = triage.hashes[photo.localId]")
        assertTrue("bytes are read only when the triage did not hash the file", pass.substring(read).contains("if (!useChunked && triaged == null)"))
    }

    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (prefix in listOf("app/src/main/kotlin/", "src/main/kotlin/")) {
                val f = File(dir, prefix + relative)
                if (f.isFile) return f.readText()
            }
            dir = dir.parentFile
        }
        throw AssertionError("could not locate $relative from ${System.getProperty("user.dir")}")
    }
}

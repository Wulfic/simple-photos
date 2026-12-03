package com.simplephotos.testutil

import java.io.File

/**
 * The text of a main-source file, for wiring tests that assert a call site
 * exists (Compose UI can't be driven here, so the source is what's checkable).
 *
 * Walks up from the working directory so it works whether Gradle runs from the
 * module or the repo root. Throws rather than returning "" when the file can't
 * be found: an empty string would make every `contains` assertion pass or fail
 * for the wrong reason.
 *
 * Five older tests carry a private copy of this walk (SecureRemovalWiringTest,
 * ServerPhotoTwinsTest, BackupHashLookupWiringTest, BackupNetworkPolicyTest,
 * BackupRunGateTest, BackupStaleWriteTest); new tests use this one.
 */
fun mainSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
    while (dir != null) {
        val candidate = File(dir, "app/src/main/kotlin/$relative")
        if (candidate.isFile) return candidate.readText()
        val here = File(dir, "src/main/kotlin/$relative")
        if (here.isFile) return here.readText()
        dir = dir.parentFile
    }
    throw AssertionError("could not locate $relative from ${System.getProperty("user.dir")}")
}

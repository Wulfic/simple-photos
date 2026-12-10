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
 * Line endings are normalised to `\n`: a Windows checkout may be CRLF
 * (autocrlf), and tests slice bodies on `"\n    }\n"`.
 *
 * Every single-file wiring test reads through this. Tests that walk the whole
 * source tree (FastScrollWiringTest, RouteStackTest, LifecycleComposeGuardTest)
 * locate the root themselves.
 */
fun mainSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
    while (dir != null) {
        for (prefix in listOf("app/src/main/kotlin/", "src/main/kotlin/")) {
            val f = File(dir, prefix + relative)
            if (f.isFile) return f.readText().replace("\r\n", "\n")
        }
        dir = dir.parentFile
    }
    throw AssertionError("could not locate $relative from ${System.getProperty("user.dir")}")
}

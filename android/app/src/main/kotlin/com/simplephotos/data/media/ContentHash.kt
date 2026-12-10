package com.simplephotos.data.media

import java.io.InputStream
import java.security.MessageDigest

/**
 * The content hash every client and the server key photos on (`photo_hash`):
 * sha256(original bytes)[..6] as 12 lowercase hex chars.
 *
 * One definition: the backup pass records it and Free up space (V6) re-checks a
 * file against it before deleting — two copies of the formula could drift and
 * turn every check into a mismatch (safe) or, worse, a false match.
 */
object ContentHash {
    private const val BUFFER = 64 * 1024

    /** Short hex of a full SHA-256 digest. */
    fun shortHex(digest: ByteArray): String =
        digest.take(6).joinToString("") { "%02x".format(it) }

    /** Full SHA-256 of [input], streamed — a large video costs no heap. Does not close [input]. */
    fun sha256(input: InputStream): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest()
    }
}

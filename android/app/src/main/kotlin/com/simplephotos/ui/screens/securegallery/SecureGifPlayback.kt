package com.simplephotos.ui.screens.securegallery

/** True when [data] starts with the GIF signature (`GIF87a` / `GIF89a`). */
fun isGifBytes(data: ByteArray): Boolean =
    data.size > 3 &&
        data[0] == 0x47.toByte() && data[1] == 0x49.toByte() && data[2] == 0x46.toByte()

/**
 * Must a secure grid tile load the FULL GIF to animate (N10)?
 *
 * Phone uploads store a still JPEG first frame as a GIF's thumbnail
 * (`BackupWorker`), so ~half the secure GIFs on the live server have a
 * thumbnail that cannot move. Server-made GIF thumbnails are animated GIFs and
 * play as they are. Decided from what the decrypted thumbnail bytes ARE, not
 * from a stored MIME — secure items have no local row to carry one (same rule
 * as web's `gifSniff`, N3c).
 */
fun needsFullGif(mediaType: String?, thumb: ByteArray): Boolean =
    mediaType == "gif" && !isGifBytes(thumb)

/** Concurrent full-GIF loads for the secure grid — whole files, so fewer than thumbnails. */
const val FULL_GIF_CONCURRENCY = 2

/** Upper bound for the full-GIF cache's byte budget (an eighth of the heap if smaller). */
const val FULL_GIF_CACHE_MAX_BYTES = 96L * 1024 * 1024

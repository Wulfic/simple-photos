package com.simplephotos.data.media

/**
 * Server-wins adoption of a photo's classification on sync (O1).
 *
 * The server re-tags a `photo` that is really an animated image — a GIF saved
 * under a `.jpeg` name, or an animated WebP, which becomes `media_type = gif`
 * while keeping `mime_type = image/webp`. A row this device already holds
 * learns of that only through the sync feed, so the existing-row branch must
 * adopt it like it adopts dates and crops.
 *
 * Pure (no `android.util.Log`, which throws in JVM tests).
 */
object ServerClassification {

    /**
     * The `(mediaType, mimeType)` to store when the server's differ from the
     * cached row's, or null when nothing changed. A blank server value never
     * overwrites a cached one.
     */
    fun adopt(
        cachedMediaType: String,
        cachedMimeType: String,
        serverMediaType: String?,
        serverMimeType: String?,
    ): Pair<String, String>? {
        val media = serverMediaType?.takeIf { it.isNotBlank() } ?: cachedMediaType
        val mime = serverMimeType?.takeIf { it.isNotBlank() } ?: cachedMimeType
        return if (media != cachedMediaType || mime != cachedMimeType) media to mime else null
    }
}

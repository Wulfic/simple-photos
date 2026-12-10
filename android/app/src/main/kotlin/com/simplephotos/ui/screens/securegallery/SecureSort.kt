package com.simplephotos.ui.screens.securegallery

import com.simplephotos.data.album.AlbumSort
import com.simplephotos.data.album.sortAlbumItems
import com.simplephotos.data.remote.dto.SecureGalleryItem
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * Secure album sort (N9) — the regular albums' Date/Name sort (#52) over secure
 * feed items, through the same [sortAlbumItems] comparator.
 *
 * `null` (no choice yet) keeps the feed's order, which the server already makes
 * date-desc — the menu's default. Apply it to the burst-COLLAPSED list, so a
 * burst sorts by its representative frame, like regular albums.
 */
fun sortSecureItems(items: List<SecureGalleryItem>, sort: AlbumSort?): List<SecureGalleryItem> =
    if (sort == null) items
    else sortAlbumItems(items, sort, { secureTakenAtMillis(it.takenAt) }, { it.filename ?: "" }, { it.id })

/** The feed's RFC 3339 `taken_at` in epoch ms; missing or unreadable = 0 (oldest). */
internal fun secureTakenAtMillis(takenAt: String?): Long {
    if (takenAt.isNullOrBlank()) return 0L
    return try {
        OffsetDateTime.parse(takenAt).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        0L
    }
}

/** DataStore key suffix for a secure album's (or secure smart album's) sort. */
fun secureSortAlbumKey(albumId: String) = "secure:$albumId"

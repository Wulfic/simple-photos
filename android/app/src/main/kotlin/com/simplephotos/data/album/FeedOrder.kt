package com.simplephotos.data.album

import com.simplephotos.data.local.entities.PhotoEntity

/**
 * Date-tie order shared by every Android photo sorter (O9).
 *
 * A Save Copy keeps its original's capture date, so the two tie, and a third
 * photo taken in the same second used to land between them ("Copy of …" sorts
 * under C by filename; album sorts broke ties on the id). Breaking every date
 * tie on the base name — the filename minus one leading [COPY_PREFIX] — then the
 * filename, then the id makes a copy and its original neighbours.
 *
 * Same rule as the server (`photos::utils::copy_base_name`) and web
 * (`gallery/feedOrder.ts`). `String.compareTo` is a code-unit order, like
 * SQLite's BINARY collation, so all three agree.
 */
const val COPY_PREFIX = "Copy of "

/** `filename` minus ONE leading [COPY_PREFIX]; case-sensitive. */
fun copyBaseName(filename: String): String = filename.removePrefix(COPY_PREFIX)

/**
 * SQL twin of [copyBaseName] over the `filename` column. Room needs a constant
 * expression, so [com.simplephotos.data.local.dao.PhotoDao] spells it out; the
 * DAO order is pinned by `FeedOrderTest`.
 */
const val COPY_BASE_NAME_SQL =
    "CASE WHEN substr(filename, 1, 8) = 'Copy of ' THEN substr(filename, 9) ELSE filename END"

/** The main feed's order: newest capture first, then the date-tie rule. */
val PHOTO_FEED_ORDER: Comparator<PhotoEntity> =
    compareByDescending<PhotoEntity> { it.takenAt }
        .thenBy { copyBaseName(it.filename) }
        .thenBy { it.filename }
        .thenBy { it.localId }

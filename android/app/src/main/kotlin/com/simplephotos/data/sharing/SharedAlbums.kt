/**
 * Shared albums (TODO.md §2b Q12c) — the pure half, a port of the web's
 * `gallery/sharedAdd.ts` + `gallery/sharedViewer.ts`. The JVM tests use the
 * same vectors as the web tests, so the two clients answer alike.
 *
 * A shared album's photos may belong to other users, so nothing here touches
 * the local photo table on the viewing side: media comes from the server's
 * `/api/photos/{photoRef}/file|thumb` routes (served to the owner and every
 * member, `server/src/sharing/access.rs`). On the adding side, a selection is
 * local row ids and the server shares by `photos.id` (`PhotoEntity.serverPhotoId`).
 */
package com.simplephotos.data.sharing

import com.simplephotos.data.remote.dto.SharedAlbumMember
import com.simplephotos.data.remote.dto.SharedAlbumPhoto
import com.simplephotos.data.remote.dto.SharedBatchResult

/** Server cap on one batch add (`MAX_BATCH_REFS`). */
const val SHARED_BATCH_MAX = 500

/** What a selection becomes before it is sent. */
data class ShareRefs(
    /** Unique server photo ids, in selection order. */
    val refs: List<String>,
    /** Selected items with no server photo id (not uploaded yet, or no row at all). */
    val unshareable: Int,
)

/**
 * Map a selection's server photo ids (one per selected item, same order; null
 * when the item has none) to refs. Unsendable items are counted, never dropped
 * silently. Secure items never reach the gallery's rows, so they land in that
 * count too — and the server refuses them again (`secure`) if one slips through.
 */
fun resolveShareRefs(serverPhotoIds: List<String?>): ShareRefs {
    val refs = ArrayList<String>()
    val seen = HashSet<String>()
    var unshareable = 0
    for (ref in serverPhotoIds) {
        if (ref.isNullOrEmpty()) {
            unshareable++
            continue
        }
        if (seen.add(ref)) refs.add(ref)
    }
    return ShareRefs(refs, unshareable)
}

/** Split into calls the server accepts (1..=[max] refs each). */
fun chunkRefs(refs: List<String>, max: Int): List<List<String>> {
    require(max >= 1) { "chunkRefs: max must be >= 1 (got $max)" }
    return refs.chunked(max)
}

data class SharedAddTotals(
    val added: Int = 0,
    val already: Int = 0,
    /** Refused by the server as Secure Gallery items. */
    val secure: Int = 0,
    /** Refused by the server as not the caller's. */
    val notOwned: Int = 0,
    /** Never sent: no server photo id (see [resolveShareRefs]). */
    val unshareable: Int = 0,
) {
    /** Fold one batch response into the running totals. */
    operator fun plus(r: SharedBatchResult): SharedAddTotals {
        val secureN = r.refused.count { it.reason == "secure" }
        return copy(
            added = added + r.added,
            already = already + r.already,
            secure = secure + secureN,
            notOwned = notOwned + (r.refused.size - secureN),
        )
    }
}

/** A chunk failed: [partial] is what landed before it, and the message says so. */
class SharedAddException(message: String, val partial: SharedAddTotals, cause: Throwable) :
    Exception(message, cause)

/**
 * Send every chunk in order. A failed chunk stops the run and rethrows with
 * what already landed, so the message can say so instead of "failed" alone.
 */
suspend fun sendInChunks(
    refs: List<String>,
    unshareable: Int,
    max: Int,
    send: suspend (List<String>) -> SharedBatchResult,
): SharedAddTotals {
    var totals = SharedAddTotals(unshareable = unshareable)
    for (chunk in chunkRefs(refs, max)) {
        totals = try {
            totals + send(chunk)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SharedAddException("${e.message ?: e.javaClass.simpleName} (${totals.added} added before it failed)", totals, e)
        }
    }
    return totals
}

enum class Tone { SUCCESS, INFO, ERROR }

data class SharedAddMessage(val tone: Tone, val text: String)

private fun items(n: Int) = "$n item${if (n == 1) "" else "s"}"

/** One line for the whole add: what landed, then what didn't and why. */
fun sharedAddMessage(t: SharedAddTotals, albumName: String): SharedAddMessage {
    val notes = ArrayList<String>()
    if (t.already > 0) notes.add("${t.already} already there")
    val cant = t.unshareable + t.notOwned
    if (cant > 0) notes.add("$cant can't be shared")
    if (t.secure > 0) notes.add("${t.secure} in Secure Gallery")
    val tail = if (notes.isNotEmpty()) " (${notes.joinToString(", ")})" else ""
    if (t.added > 0) return SharedAddMessage(Tone.SUCCESS, "Added ${items(t.added)} to $albumName$tail")
    if (t.already > 0 && cant == 0 && t.secure == 0) return SharedAddMessage(Tone.INFO, "Already in $albumName")
    return SharedAddMessage(Tone.ERROR, "Nothing added to $albumName$tail")
}

// ── Grid + viewer ────────────────────────────────────────────────────────────

/** Server media route for a shared photo (relative to the server base URL). */
fun sharedMediaPath(photoRef: String, kind: String): String {
    require(kind == "file" || kind == "thumb") { "sharedMediaPath: kind must be file or thumb (got $kind)" }
    return "/api/photos/${java.net.URLEncoder.encode(photoRef, "UTF-8").replace("+", "%20")}/$kind"
}

enum class SharedViewKind { IMAGE, VIDEO, AUDIO }

/** How the viewer shows an item (GIFs animate as images). */
fun viewKind(mediaType: String?, mimeType: String?): SharedViewKind {
    val mime = mimeType.orEmpty()
    return when {
        mediaType == "video" || mime.startsWith("video/") -> SharedViewKind.VIDEO
        mediaType == "audio" || mime.startsWith("audio/") -> SharedViewKind.AUDIO
        else -> SharedViewKind.IMAGE
    }
}

/** The index of [ref] in [items], or -1. */
fun indexOfRef(items: List<SharedAlbumPhoto>, ref: String?): Int =
    if (ref == null) -1 else items.indexOfFirst { it.photoRef == ref }

/** The photo ref [delta] steps from [ref], or null at either end / when absent. */
fun neighbourRef(items: List<SharedAlbumPhoto>, ref: String, delta: Int): String? {
    val i = indexOfRef(items, ref)
    if (i < 0) return null
    return items.getOrNull(i + delta)?.photoRef
}

/** Who added it, for the viewer's caption ("you" for the caller). */
fun addedByLabel(addedByUsername: String?, myUsername: String?): String? {
    if (addedByUsername.isNullOrEmpty()) return null
    if (!myUsername.isNullOrEmpty() && addedByUsername == myUsername) return "Added by you"
    return "Added by $addedByUsername"
}

/** The caller's own member user id for Leave (the app stores a username, not an id). */
fun myMemberUserId(members: List<SharedAlbumMember>, myUsername: String?): String? {
    if (myUsername.isNullOrEmpty()) return null
    return members.firstOrNull { it.username == myUsername }?.userId
}

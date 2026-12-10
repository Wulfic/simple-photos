/**
 * ViewerHandoff — the list a non-album grid hands to the full-screen pager, and
 * the id space it is expressed in (#52 follow-up, E3a).
 *
 * ## Two defects, one cause
 *
 * E3 gave the album grid and the pager one resolver, so an album pages exactly
 * what its grid drew. The five grids that are *not* albums — Search, People,
 * Pets, Memories, Trips — navigate with `Screen.PhotoViewer.createRoute(photoId)`
 * and no list, so the viewer fell through to the resolver's gallery branch. Two
 * things were wrong with that, and only the second was recorded:
 *
 *  1. **The id space did not match.** Those grids list *server* photo ids —
 *     `listFaceClusterPhotos(...).map { it.photoId }` and friends — while the
 *     viewer locates the tapped photo by [PhotoEntity.localId], which
 *     `PhotoRepository.buildSyncedEntity` assigns as a fresh random UUID. A
 *     server id can therefore never equal a local id. Tapping a face, pet,
 *     memory or trip photo resolved to no page **every single time**: before E3
 *     that was silently coerced to page 0 (an unrelated photo — and a leak in a
 *     different hat if page 0 happened to be sensitive), and after E3 it renders
 *     "Photo not found". Search was the only one of the five that mapped
 *     (`localPhoto?.localId ?: result.id`), which is why only Search ever
 *     appeared to work.
 *  2. **The order did not match.** Even with the ids fixed, the gallery branch
 *     pages `takenAt DESC` — not the order a face cluster, a trip or a relevance
 *     -ranked search actually displayed.
 *
 * Both are the same root cause: the grid resolved a list and then threw it away.
 * The fix is the shape this repo keeps arriving at — hand the resolved list over
 * instead of re-deriving it — which is what web has always done via
 * `location.state` (`web/src/pages/Viewer.tsx`, `navigateToPhoto`).
 *
 * ## Why the projection is not "just a map lookup"
 *
 * The grid draws thumbnails straight from the server (`/api/photos/{id}/thumb`),
 * so it can render a photo this device has never mirrored. The pager cannot: it
 * renders a [PhotoEntity]. The two lists are therefore legitimately different
 * lengths, and [GridPhotoIds] keeps both rather than pretending otherwise —
 * [GridPhotoIds.serverIds] for the tiles, [GridPhotoIds.viewerIds] for the pager.
 *
 * A tap on an unmirrored tile falls back to the raw server id, which is in no
 * one's local mirror, so [AlbumPhotoResolver] answers `pageIndexOf == -1` and the
 * viewer says "Photo not found". That is the same bounded, logged failure E3
 * chose deliberately. **Do not "fix" it by coercing to page 0** — that is defect
 * 1 above, restored.
 */
package com.simplephotos.data.album

import androidx.lifecycle.SavedStateHandle
import com.simplephotos.data.local.entities.PhotoEntity
import java.util.UUID

/**
 * The key the viewer's ViewModel keeps the handed-over [GridPhotoIds.viewerIds]
 * under in its OWN `SavedStateHandle` once [takeViewerHandoff] has taken them,
 * so a ViewModel recreated after process death still pages the grid's list.
 */
const val VIEWER_PHOTO_IDS_KEY = "viewerPhotoIds"

/**
 * The viewer route's optional `handoff` argument: a [ViewerHandoffStore] nonce.
 *
 * Q9: the list used to ride `NavBackStackEntry.savedStateHandle`, which is NOT
 * the handle the viewer's ViewModel gets — Navigation keeps the entry's handle
 * in a private `SavedStateViewModel`, and Hilt builds each ViewModel its own
 * with `createSavedStateHandle()`. Only route arguments seed both, so the
 * handoff never arrived and every non-album grid paged the whole gallery.
 * A route argument cannot carry thousands of ids, so it carries this nonce.
 */
const val VIEWER_HANDOFF_ARG = "handoff"

/**
 * In-process hand-over of a grid's list from `navigateToViewer` to the viewer's
 * ViewModel (Q9). Take-once: the ViewModel moves the list into its own
 * `SavedStateHandle` ([takeViewerHandoff]), which survives config change and
 * process death; this store only has to bridge the one navigation.
 *
 * Bounded: a list that is never taken (navigation cancelled) is evicted once
 * [MAX_PENDING] newer ones are waiting, so nothing grows without limit.
 */
object ViewerHandoffStore {
    const val MAX_PENDING = 4
    private val pending = LinkedHashMap<String, ArrayList<String>>()

    /** Park [ids]; returns the nonce to put in the viewer route. */
    @Synchronized
    fun put(ids: List<String>): String {
        val nonce = UUID.randomUUID().toString()
        pending[nonce] = ArrayList(ids)
        while (pending.size > MAX_PENDING) pending.remove(pending.keys.first())
        return nonce
    }

    /** The list parked under [nonce], removed; null if unknown or evicted. */
    @Synchronized
    fun take(nonce: String): ArrayList<String>? = pending.remove(nonce)
}

/**
 * The handed-over list for the viewer whose ViewModel owns [handle]; null = none.
 *
 * First call: takes the list from [store] by the route's [VIEWER_HANDOFF_ARG]
 * nonce and writes it into [handle] under [VIEWER_PHOTO_IDS_KEY]. Later calls
 * (a ViewModel recreated after process death) read it back from [handle] — the
 * store is empty by then.
 */
fun takeViewerHandoff(
    handle: SavedStateHandle,
    store: ViewerHandoffStore = ViewerHandoffStore,
): List<String>? {
    handle.get<ArrayList<String>>(VIEWER_PHOTO_IDS_KEY)?.let { return it.takeIf { ids -> ids.isNotEmpty() } }
    val nonce = handle.get<String>(VIEWER_HANDOFF_ARG) ?: return null
    val ids = store.take(nonce) ?: return null
    handle[VIEWER_PHOTO_IDS_KEY] = ids
    return ids.takeIf { it.isNotEmpty() }
}

/**
 * One non-album grid's photo ids, in the order it renders them, in both id spaces.
 *
 * @property serverIds the grid's own order, as it received it from the server
 *   endpoint. What the tiles fetch thumbnails by; never handed to the viewer.
 * @property viewerIds the same list projected onto the local mirror and reduced
 *   to what the pager can actually render, order preserved. This is the handoff.
 * @property serverToLocal the projection itself, kept so a tap can be resolved
 *   without a second lookup — see [viewerIdFor].
 */
data class GridPhotoIds(
    val serverIds: List<String> = emptyList(),
    val viewerIds: List<String> = emptyList(),
    private val serverToLocal: Map<String, String> = emptyMap(),
    /** Mirrored GIF rows by server id, so the grid can animate them (G). */
    private val gifs: Map<String, PhotoEntity> = emptyMap(),
) {
    /** The mirrored row for [serverId] when it is a GIF, else null. */
    fun gifPhoto(serverId: String): PhotoEntity? = gifs[serverId]

    /**
     * The id to navigate with when [serverId]'s tile is tapped.
     *
     * Falls back to [serverId] itself when the photo is not mirrored locally,
     * matching what `SearchScreen` already did. That id resolves to no page, so
     * the viewer reports "Photo not found" rather than opening a stranger's
     * photo — see this file's header.
     */
    fun viewerIdFor(serverId: String): String = serverToLocal[serverId] ?: serverId

    companion object {
        val EMPTY = GridPhotoIds()
    }
}

/**
 * Project a grid's server photo ids onto the local mirror, preserving grid order.
 *
 * Pure so the id-space rule is unit-testable without a device — the rule is the
 * whole defect, and it is invisible in a debugger because both id spaces are
 * strings that look alike.
 *
 * De-duplicates [serverIds] (first occurrence wins, order kept). The grids key
 * their tiles on the server id, and a repeated key crashes `LazyVerticalGrid`
 * ("Key … was already used"). The server legitimately repeats ids: the People
 * drill-down returns one row per face DETECTION, so a photo with two faces of
 * the same person arrives twice (§4i d1 — 365 such pairs on the live box).
 * The client must survive any list the server sends, so this is not left to
 * the endpoints.
 *
 * @param serverIds the grid's order, straight from the server endpoint.
 * @param mirror the rows `PhotoRepository.getPhotosByServerPhotoIds(serverIds)`
 *   returned — a subset, in arbitrary order.
 */
fun gridPhotoIds(serverIds: List<String>, mirror: List<PhotoEntity>): GridPhotoIds {
    val unique = serverIds.distinct()
    val serverToLocal = mirror.asSequence()
        .mapNotNull { photo -> photo.serverPhotoId?.let { it to photo.localId } }
        .toMap()
    return GridPhotoIds(
        serverIds = unique,
        // mapNotNull, not map: an unmirrored id has nothing for the pager to
        // render, so carrying it would only make the handoff claim a page that
        // cannot exist. The grid still shows the tile.
        viewerIds = unique.mapNotNull { serverToLocal[it] },
        serverToLocal = serverToLocal,
        gifs = mirror.asSequence()
            .filter { it.mediaType == "gif" }
            .mapNotNull { photo -> photo.serverPhotoId?.let { it to photo } }
            .toMap(),
    )
}

/**
 * Restore [requested]'s order over the rows the mirror returned.
 *
 * The Room `IN (...)` lookup answers in arbitrary order, and the handed-over
 * order *is* the thing E3a exists to preserve — sorting or re-querying here
 * would be a second derivation of the list, which is precisely the defect E3
 * removed.
 *
 * Drops ids with no row (the photo is not mirrored) and de-duplicates. The
 * de-duplication is not defensive tidiness: `HorizontalPager` is keyed on
 * `localId`, and a repeated key crashes it.
 */
fun orderPhotosBy(requested: List<String>, found: List<PhotoEntity>): List<PhotoEntity> {
    val byLocalId = found.associateBy { it.localId }
    val seen = HashSet<String>(requested.size)
    return requested.mapNotNull { if (seen.add(it)) byLocalId[it] else null }
}

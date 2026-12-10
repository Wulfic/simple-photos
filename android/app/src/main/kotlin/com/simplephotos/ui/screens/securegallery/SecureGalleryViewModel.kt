/**
 * ViewModel for the secure gallery screen, managing encrypted photo loading,
 * decryption, and secure album state.
 */
package com.simplephotos.ui.screens.securegallery

import com.simplephotos.data.decodeThumbEnvelope

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.simplephotos.data.SecureBlobIds
import com.simplephotos.data.album.AlbumSort
import com.simplephotos.data.album.AlbumSortField
import com.simplephotos.data.album.DEFAULT_ALBUM_SORT
import com.simplephotos.data.album.albumSortPrefKey
import com.simplephotos.data.album.nextSort
import com.simplephotos.data.album.parseAlbumSort
import com.simplephotos.data.album.serialize
import com.simplephotos.data.SecureSmartAlbum
import com.simplephotos.data.SecureSmartAlbums
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.remote.GalleryTokenHolder
import com.simplephotos.data.remote.GalleryTokenRenewal
import com.simplephotos.data.remote.isConflict
import com.simplephotos.data.remote.dto.SecureGallery
import com.simplephotos.data.remote.dto.SecureGalleryItem
import com.simplephotos.data.repository.AlbumRepository
import com.simplephotos.data.repository.PhotoRepository
import com.simplephotos.data.repository.SecureGalleryRepository
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_BIOMETRIC_ENABLED
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

private const val TAG = "SecureGalleryVM"

/**
 * A selectable source shown in the secure "Add Photos" album browser
 * (the "Albums" tab). [coverThumbPath] is an optional cached-thumbnail file
 * path for a small cover preview; null falls back to a folder icon.
 */
data class PickerAlbum(
    val id: String,
    val name: String,
    val coverThumbPath: String? = null,
)

// ─────────────────────────────────────────────────────────────────────────────
// ViewModel
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Manages password-protected secure galleries: unlock with account password,
 * browse galleries, view encrypted items, and add photos.
 */
@HiltViewModel
class SecureGalleryViewModel @Inject constructor(
    private val secureGalleryRepository: SecureGalleryRepository,
    private val photoRepository: PhotoRepository,
    private val albumRepository: AlbumRepository,
    private val dataStore: DataStore<Preferences>,
    /** The app's authenticated client — secure videos stream on it (O11). */
    val okHttpClient: okhttp3.OkHttpClient,
    /** Video time-to-ready lines for client_logs (O11). */
    val playbackTelemetry: com.simplephotos.ui.screens.viewer.PlaybackTelemetry,
) : ViewModel() {

    /**
     * The app's Biometric Lock toggle (N5): the secure gate offers biometrics
     * only when the user turned it on. `null` until read; read failures fail
     * CLOSED to false (the password still works).
     */
    var biometricToggleOn by mutableStateOf<Boolean?>(null)
        private set

    init {
        viewModelScope.launch {
            biometricToggleOn = try {
                dataStore.data.first()[KEY_BIOMETRIC_ENABLED] ?: false
            } catch (e: Exception) {
                Log.e(TAG, "could not read the Biometric Lock preference; not offering biometrics", e)
                false
            }
        }
        // O7: the server refused a gallery token (marked 401). Ours ⇒ the
        // session is over: back to the gate. Someone else's (another window's,
        // an old pre-renewal one, or none) ⇒ ours is still good: republish it.
        viewModelScope.launch {
            GalleryTokenHolder.rejected.collect { sent ->
                if (!isAuthenticated) return@collect
                if (sent == galleryToken) lockExpired() else GalleryTokenHolder.token = galleryToken
            }
        }
    }

    // Auth gate
    var isAuthenticated by mutableStateOf(false)
        private set
    var galleryToken by mutableStateOf("")
        private set
    var authError by mutableStateOf<String?>(null)
        private set
    var authLoading by mutableStateOf(false)
        private set

    // Gallery list
    var galleries by mutableStateOf<List<SecureGallery>>(emptyList())
        private set
    var galleriesLoading by mutableStateOf(false)
        private set

    /** The Secure Gallery (L1), or null on a server older than migration 048. */
    val libraryGallery: SecureGallery? get() = SecureLibrary.split(galleries).first

    /** User-created secure albums — everything listed except the Secure Gallery. */
    val albumGalleries: List<SecureGallery> get() = SecureLibrary.split(galleries).second

    // Selected gallery detail
    var selectedGallery by mutableStateOf<SecureGallery?>(null)
        private set
    var items by mutableStateOf<List<SecureGalleryItem>>(emptyList())
        private set
    var itemsLoading by mutableStateOf(false)
        private set

    /**
     * Which view [items] were loaded for ("album:<id>", "smart:<id>"), set in
     * the same step as [items]. Grid anchors are keyed on it rather than on
     * [selectedGallery], which switches before the new album's items arrive —
     * else one album's photos would be recorded as another's position (O8).
     */
    var itemsView by mutableStateOf<String?>(null)
        private set

    /** Grid and picker positions per view / picker source (O8). */
    val anchors = com.simplephotos.ui.components.ScrollAnchors()

    // ── Secure smart albums (built-in, media-type derived) ──────────────────
    // The Secure Gallery's feed (L1) — one row per secured photo — fetched after
    // unlock and refreshed on every mutation. Smart albums filter it and an
    // album's "Add photos" picker draws from it. A server older than migration
    // 048 lists no library: the aggregate feed across all albums stands in.
    var allItems by mutableStateOf<List<SecureGalleryItem>>(emptyList())
        private set
    var allItemsLoading by mutableStateOf(false)
        private set
    // When a smart album is open, `selectedGallery` is null and this holds the
    // smart id (a synthetic selection — never a fake SecureGallery instance, so
    // smart ids can't leak into deleteGallery/addPhotosToGallery).
    var selectedSmartAlbumId by mutableStateOf<String?>(null)
        private set

    /** What kind of view is open (decides which actions exist); null on the list. */
    val viewKind: SecureViewKind?
        get() = (selectedGallery?.id ?: selectedSmartAlbumId)?.let {
            SecureLibrary.viewKind(it, libraryGallery?.id)
        }

    // ── Sort (N9) — the regular albums' Date / Name sort, per secure album ──

    /** The user's choice for the open secure album, or null (feed order = date desc). */
    var secureSort by mutableStateOf<AlbumSort?>(null)
        private set

    /** Concrete sort for the menu's visual state. */
    val displaySecureSort: AlbumSort get() = secureSort ?: DEFAULT_ALBUM_SORT

    /** The open album's id (real or smart), the key its sort is stored under. */
    val openAlbumId: String? get() = selectedGallery?.id ?: selectedSmartAlbumId

    // ── Deep link (V1: a secure photo opened in a new window) ───────────────
    // Held until unlock; never applied before it. The album part is applied when
    // the gallery list arrives, the item part by GalleryDetailView once the
    // album's items are on screen (it owns the pager index).
    private var pendingOpenAlbumId: String? = null

    /** The item a deep link asked to open, until GalleryDetailView opens it. */
    var pendingOpenItemId by mutableStateOf<String?>(null)
        private set

    /** Record a deep link. One-shot: a recomposition can't re-arm it. */
    fun setDeepLink(albumId: String?, itemId: String?) {
        if (deepLinkSet || albumId.isNullOrEmpty() || itemId.isNullOrEmpty()) return
        deepLinkSet = true
        pendingOpenAlbumId = albumId
        pendingOpenItemId = itemId
        Log.i(TAG, "Deep link recorded: album=$albumId item=$itemId (applies after unlock)")
    }
    private var deepLinkSet = false

    private fun applyDeepLink() {
        val albumId = pendingOpenAlbumId ?: return
        pendingOpenAlbumId = null
        when (val t = SecureDeepLink.target(albumId, galleries)) {
            is SecureDeepLink.Target.Album -> selectGallery(t.gallery)
            is SecureDeepLink.Target.Smart -> selectSmartAlbum(t.id)
            SecureDeepLink.Target.Missing -> {
                Log.w(TAG, "Deep link names no secure album '$albumId' — showing the list")
                pendingOpenItemId = null
                // An empty list is a failed fetch (already reported), not proof
                // the album is gone — don't overwrite that error with a guess.
                if (galleries.isNotEmpty()) error = "That secure album no longer exists"
            }
        }
    }

    /** GalleryDetailView opened (or gave up on) the deep-linked item. */
    fun consumeOpenItem() {
        pendingOpenItemId = null
    }

    fun selectSecureSortField(field: AlbumSortField) {
        val albumId = openAlbumId ?: return
        val next = nextSort(displaySecureSort, field)
        secureSort = next
        viewModelScope.launch {
            try {
                dataStore.edit { it[albumSortPrefKey(secureSortAlbumKey(albumId))] = next.serialize() }
            } catch (e: Exception) {
                // The sort still applies this session; only persistence is lost.
                Log.w(TAG, "could not persist secure sort for $albumId", e)
            }
        }
    }

    private fun loadSecureSort(albumId: String) {
        secureSort = null
        viewModelScope.launch {
            val stored = try {
                dataStore.data.first()[albumSortPrefKey(secureSortAlbumKey(albumId))]
            } catch (e: Exception) {
                Log.w(TAG, "could not read secure sort for $albumId", e)
                null
            }
            // Ignore a late read for an album the user already left.
            if (openAlbumId == albumId) secureSort = parseAlbumSort(stored)
        }
    }

    /**
     * Non-empty secure smart albums, recomputed only when the feed changes:
     * Recently Added (Q8) sorts the whole Secure Gallery (11k+ items), which must
     * not rerun on every recomposition that reads this.
     */
    val smartAlbums: List<SecureSmartAlbum> by derivedStateOf { SecureSmartAlbums.compute(allItems) }

    // ── Picker source selection ─────────────────────────────────────────────
    // The "Add Photos" picker can draw from the full library OR a specific
    // album / smart album, mirroring the web flow. `pickerAlbums` are the
    // (id, displayName) sources offered alongside the implicit "All Photos";
    // `pickerPhotos` is the resolved list for the currently-selected source.
    var pickerAlbums by mutableStateOf<List<PickerAlbum>>(emptyList())
        private set
    var pickerSourceId by mutableStateOf("all")
        private set
    var pickerPhotos by mutableStateOf<List<PhotoEntity>>(emptyList())
        private set

    /** The source [pickerPhotos] was loaded from — set with it, unlike
     *  [pickerSourceId], which changes before the load lands (O8). */
    var pickerPhotosSource by mutableStateOf("all")
        private set

    // Blob/photo/encrypted IDs that already live in ANY secure gallery. The
    // picker hides these so a photo already secured can't be added a second
    // time — same set the main gallery uses to hide secured originals.
    var secureBlobIds by mutableStateOf<Set<String>>(emptySet())
        private set

    var error by mutableStateOf<String?>(null)
        private set

    /**
     * Decrypted thumbnails for this unlocked session, in memory only (N3). The
     * ViewModel is scoped to the secure screen, so leaving it — the only way to
     * lock — discards them in [onCleared].
     */
    private val thumbCache = SecureThumbCache(
        budgetBytes = minOf(Runtime.getRuntime().maxMemory() / 8, THUMB_CACHE_MAX_BYTES),
    )

    /**
     * Decrypted FULL GIFs for grid tiles whose thumbnail is a still (N10) — same
     * session-only, in-memory rules as [thumbCache], fewer loads at once
     * because each is a whole file.
     */
    private val fullGifCache = SecureThumbCache(
        budgetBytes = minOf(Runtime.getRuntime().maxMemory() / 8, FULL_GIF_CACHE_MAX_BYTES),
        concurrency = FULL_GIF_CONCURRENCY,
    )

    override fun onCleared() {
        // Leaving the Secure Gallery locks it (owner, 12-03): stop attaching
        // our token to every request — unless another window has published its own.
        GalleryTokenHolder.clearIfCurrent(galleryToken.ifEmpty { null })
        thumbCache.close()
        fullGifCache.close()
        super.onCleared()
    }

    fun unlock(password: String) {
        viewModelScope.launch {
            authLoading = true
            authError = null
            val epoch = lockEpoch
            try {
                Log.d(TAG, "Unlocking secure galleries…")
                val res = withContext(Dispatchers.IO) {
                    secureGalleryRepository.unlock(password)
                }
                if (epoch != lockEpoch) {
                    Log.i(TAG, "Unlock answered after a screen-off lock — dropping the token (Q11)")
                    return@launch
                }
                // Published to the network holder too, so the auth interceptor
                // attaches X-Gallery-Token to secure-album media requests.
                adoptToken(res.galleryToken)
                isAuthenticated = true
                if (inUse) startRenewal()
                Log.i(TAG, "Unlock successful, token obtained")
                // Galleries FIRST: which feed the smart albums read depends on
                // whether the server lists a Secure Gallery.
                fetchGalleries()
                applyDeepLink()
                loadAllItems()
            } catch (e: Exception) {
                Log.e(TAG, "Unlock failed", e)
                authError = e.message ?: "Invalid password"
            } finally {
                authLoading = false
            }
        }
    }

    // ── Unlock-token lifetime (O7) ─────────────────────────────────────────
    // The token dies an hour after issue. Before O7 nothing renewed it: an hour
    // into a session every secure tile 401'd until the user left and came back.

    /** When this device received [galleryToken] (`SystemClock.elapsedRealtime`). */
    private var tokenObtainedAt = 0L
    private var renewJob: Job? = null
    /** The screen is STARTED: on screen with the app in front. */
    private var inUse = false

    private fun adoptToken(token: String) {
        galleryToken = token
        tokenObtainedAt = SystemClock.elapsedRealtime()
        GalleryTokenHolder.token = token
    }

    /**
     * The screen's lifecycle drives renewal: while STARTED the token is renewed
     * ([GalleryTokenRenewal]); stopped, it is left to expire, so an hour unused
     * locks. Coming back renews at once if due — before any request uses it.
     */
    fun setInUse(active: Boolean) {
        inUse = active
        if (!active) {
            renewJob?.cancel()
            renewJob = null
            return
        }
        if (!isAuthenticated) return
        // Another window may have published its own token while we were away.
        GalleryTokenHolder.token = galleryToken
        startRenewal()
    }

    private fun startRenewal() {
        if (renewJob?.isActive == true) return
        renewJob = viewModelScope.launch {
            while (isActive) {
                if (isAuthenticated &&
                    GalleryTokenRenewal.isDue(tokenObtainedAt, SystemClock.elapsedRealtime())
                ) {
                    renewToken()
                }
                delay(GalleryTokenRenewal.CHECK_INTERVAL_MS)
            }
        }
    }

    private suspend fun renewToken() {
        val current = galleryToken
        try {
            val res = withContext(Dispatchers.IO) { secureGalleryRepository.renew(current) }
            // A lock or a fresh unlock while the call was out wins over this answer.
            if (isAuthenticated && galleryToken == current) {
                adoptToken(res.galleryToken)
                Log.i(TAG, "Secure gallery token renewed")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: retrofit2.HttpException) {
            if (e.code() == 401 && e.response()?.headers()?.get(GalleryTokenHolder.LOCKED_HEADER) != null) {
                Log.i(TAG, "Token renewal refused (expired) — locking the Secure Gallery")
                lockExpired()
            } else {
                Log.w(TAG, "Token renewal failed: HTTP ${e.code()}; retrying at the next check", e)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Token renewal failed; the token stays valid until its expiry, retrying at the next check", e)
        }
    }

    /**
     * The server no longer accepts our token: drop back to the unlock gate with
     * a reason, forgetting decrypted thumbnails (N3) and the open album — the
     * same reset the web's `lock()` does.
     */
    private fun lockExpired() {
        if (!isAuthenticated) return
        Log.i(TAG, "Secure session expired — back to the unlock gate")
        forgetUnlock()
        authError = "Your secure session expired. Unlock to continue."
    }

    /**
     * Bumped by every lock. An unlock captures it before asking the server and
     * drops the answer if it moved — otherwise an unlock still in flight when
     * the screen went off would land afterwards and re-open the gallery (Q11).
     */
    private var lockEpoch = 0

    /**
     * Q11: the screen went off — lock at once (owner: ANY screen-off, not the
     * phone's own lock delay). Same reset as an expiry, without the error text:
     * the caller leaves for the regular gallery, which says what happened.
     *
     * @return whether anything was unlocked or unlocking. Repeats for the same
     *   screen-off (broadcast + pause + stop) return false, so the caller
     *   leaves once.
     */
    fun lockForScreenOff(reason: String): Boolean {
        lockEpoch++
        val wasOpen = isAuthenticated || authLoading
        if (!wasOpen) return false
        Log.i(TAG, "Screen off ($reason) — locking the Secure Gallery; token and decrypted caches dropped")
        forgetUnlock()
        authLoading = false
        authError = null
        lockedForScreenOff = true
        return true
    }

    /**
     * Set by [lockForScreenOff]: this screen is on its way out. It draws nothing
     * rather than the gate — the outgoing route still composes during the nav
     * exit transition, and the gate would auto-launch the fingerprint prompt
     * over the gallery. Never cleared: the route (and this view-model) is gone.
     */
    var lockedForScreenOff by mutableStateOf(false)
        private set

    /**
     * Forgets everything an unlock gave us: the token (here and on the network
     * holder, unless another window published its own), decrypted thumbnails
     * (N3), and the open album — the same reset the web's `lock()` does.
     */
    private fun forgetUnlock() {
        renewJob?.cancel()
        renewJob = null
        GalleryTokenHolder.clearIfCurrent(galleryToken.ifEmpty { null })
        galleryToken = ""
        isAuthenticated = false
        thumbCache.clear()
        fullGifCache.clear()
        deselectGallery()
    }

    fun loadGalleries() {
        viewModelScope.launch { fetchGalleries() }
    }

    private suspend fun fetchGalleries() {
        galleriesLoading = true
        try {
            val res = withContext(Dispatchers.IO) { secureGalleryRepository.listGalleries() }
            galleries = res.galleries
            // Keep an open album's header (name, count) in step with the list.
            selectedGallery?.let { open ->
                galleries.firstOrNull { it.id == open.id }?.let { selectedGallery = it }
            }
            Log.d(TAG, "Loaded ${galleries.size} galleries (library=${libraryGallery != null})")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load galleries", e)
            error = "Failed to load galleries: ${e.message}"
        } finally {
            galleriesLoading = false
        }
    }

    /**
     * Load the Secure Gallery feed (the aggregate feed on a pre-048 server) for
     * the smart albums and the album "Add photos" picker. If a smart album is
     * currently open, its item list is re-derived from the fresh feed so a
     * mutation (remove) reflects immediately.
     */
    fun loadAllItems() {
        viewModelScope.launch {
            allItemsLoading = true
            val libraryId = libraryGallery?.id
            try {
                val res = withContext(Dispatchers.IO) {
                    if (libraryId != null) secureGalleryRepository.listItems(libraryId, galleryToken)
                    else secureGalleryRepository.listAllItems(galleryToken)
                }
                allItems = res.items
                val source = if (libraryId != null) "Secure Gallery" else "aggregate, pre-048 server"
                Log.d(TAG, "Loaded ${allItems.size} secure items ($source)")
                selectedSmartAlbumId?.let { items = SecureSmartAlbums.filter(allItems, it) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load aggregate secure items", e)
                error = "Failed to load secure albums: ${e.message}"
            } finally {
                allItemsLoading = false
            }
        }
    }

    fun selectGallery(gallery: SecureGallery) {
        Log.d(TAG, "selectGallery: id=${gallery.id} name=${gallery.name} items=${gallery.itemCount}")
        selectedSmartAlbumId = null
        selectedGallery = gallery
        loadSecureSort(gallery.id)
        loadItems(gallery.id)
        loadPhotos()
    }

    /**
     * Open a built-in secure smart album. No per-gallery fetch and no picker
     * prep (nothing is imported into a filter) — items derive from [allItems].
     */
    fun selectSmartAlbum(id: String) {
        Log.d(TAG, "selectSmartAlbum: id=$id")
        selectedGallery = null
        selectedSmartAlbumId = id
        loadSecureSort(id)
        items = SecureSmartAlbums.filter(allItems, id)
        itemsView = "smart:$id"
    }

    fun deselectGallery() {
        // A deep-linked item that never resolved (e.g. the album was empty) must
        // not fire later in whichever album the user opens next.
        pendingOpenItemId = null
        selectedGallery = null
        selectedSmartAlbumId = null
        items = emptyList()
        itemsView = null
    }

    private fun loadItems(galleryId: String) {
        viewModelScope.launch {
            itemsLoading = true
            try {
                val res = withContext(Dispatchers.IO) {
                    secureGalleryRepository.listItems(galleryId, galleryToken)
                }
                items = res.items
                itemsView = "album:$galleryId"
                // One line, not one per item: the main album is 11k+ items and
                // logged every one of them on every open (N3).
                Log.d(TAG, "Loaded ${items.size} items for gallery $galleryId")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load items for gallery $galleryId", e)
                error = "Failed to load items: ${e.message}"
            } finally {
                itemsLoading = false
            }
        }
    }

    private fun loadPhotos() {
        viewModelScope.launch {
            try {
                val all = withContext(Dispatchers.IO) {
                    photoRepository.getLibraryPhotos().first()
                }
                // Default the picker to the full library each time an album opens.
                pickerSourceId = "all"
                pickerPhotos = all
                pickerPhotosSource = "all"
                Log.d(TAG, "Loaded ${all.size} photos for picker")

                // Photos already in ANY secure gallery must not be offered for
                // re-adding. This is the same id set the main gallery filters on
                // (see GalleryScreen) — originals, clones, and encrypted blobs.
                // Fails CLOSED (B5). An unavailable set keeps the previous one
                // rather than reading as "nothing is secured" — which here would
                // offer already-secured photos back in the add picker, and let a
                // user "add" a photo that is already inside the album.
                when (val read = withContext(Dispatchers.IO) {
                    secureGalleryRepository.secureBlobIds()
                }) {
                    is SecureBlobIds.Known -> secureBlobIds = read.ids
                    SecureBlobIds.Unavailable -> Log.w(TAG, "secure id set " +
                        "unavailable — picker dedup falls back to the previous " +
                        "${secureBlobIds.size} id(s)")
                }
                Log.d(TAG, "Loaded ${secureBlobIds.size} secure blob ids for dedup")

                // Build the "Albums" browser sources: the user's own albums, then
                // the non-empty smart albums (Recently Added is its own top-level
                // chip, so it's intentionally not duplicated here).
                val byLocalId = all.associateBy { it.localId }
                val userAlbums = withContext(Dispatchers.IO) {
                    albumRepository.getAllAlbums().first()
                }
                val sources = mutableListOf<PickerAlbum>()
                for (a in userAlbums) {
                    val cover = a.coverPhotoLocalId?.let { byLocalId[it]?.thumbnailPath }
                    sources.add(PickerAlbum(a.localId, a.name, cover))
                }
                if (all.any { it.isFavorite }) {
                    sources.add(PickerAlbum("smart-favorites", "Favorites",
                        all.firstOrNull { it.isFavorite }?.thumbnailPath))
                }
                if (all.any { it.mediaType == "video" }) {
                    sources.add(PickerAlbum("smart-videos", "Videos",
                        all.firstOrNull { it.mediaType == "video" }?.thumbnailPath))
                }
                pickerAlbums = sources
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load photos for picker", e)
            }
        }
    }

    /**
     * Switch the "Add Photos" picker to a different source — the full library
     * ("all") or a specific album / smart album id. Resolves the photo list off
     * the main thread; [PhotoRepository.getAlbumPhotos] handles both real and
     * smart albums.
     */
    fun selectPickerSource(sourceId: String) {
        pickerSourceId = sourceId
        viewModelScope.launch {
            try {
                pickerPhotos = withContext(Dispatchers.IO) {
                    if (sourceId == "all") photoRepository.getLibraryPhotos().first()
                    else photoRepository.getAlbumPhotos(sourceId)
                }
                pickerPhotosSource = sourceId
                Log.d(TAG, "Picker source '$sourceId' → ${pickerPhotos.size} photos")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load picker source $sourceId", e)
                pickerPhotos = emptyList()
                pickerPhotosSource = sourceId
            }
        }
    }

    /**
     * The decrypted cover thumbnail of [gallery], for the album-list preview.
     * The cover ids come with the album list (N3a); this used to fetch the
     * album's ENTIRE item list per card just to read its first row. Returns
     * null for an empty album or a failed load.
     */
    suspend fun fetchGalleryCover(gallery: SecureGallery): ByteArray? {
        val coverBlobId = gallery.coverBlobId ?: return null
        return try {
            downloadThumb(coverBlobId, gallery.coverThumbBlobId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "fetchGalleryCover failed for ${gallery.id}", e)
            null
        }
    }

    fun createGallery(name: String) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    secureGalleryRepository.createGallery(name)
                }
                Log.i(TAG, "Created gallery: $name")
                loadGalleries()
            } catch (e: Exception) {
                Log.e(TAG, "Create gallery failed: $name", e)
                error = "Create failed: ${e.message}"
            }
        }
    }

    /** ⋮ → Rename on a custom secure album (Q4). */
    fun renameGallery(gallery: SecureGallery, newName: String) {
        val name = newName.trim()
        if (name.isEmpty() || name == gallery.name) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { secureGalleryRepository.updateGallery(gallery.id, name = name) }
                Log.i(TAG, "Renamed secure album ${gallery.id}")
                loadGalleries()
            } catch (e: Exception) {
                Log.e(TAG, "Rename secure album failed: ${gallery.id}", e)
                error = "Rename failed: ${e.message}"
            }
        }
    }

    /** ⋮ → Set cover (Q4): [item] must be a membership of [gallery] (its own row). */
    fun setGalleryCover(gallery: SecureGallery, item: SecureGalleryItem) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    secureGalleryRepository.updateGallery(gallery.id, coverItemId = item.id)
                }
                Log.i(TAG, "Secure album ${gallery.id} cover -> item ${item.id}")
                loadGalleries()
            } catch (e: Exception) {
                Log.e(TAG, "Set cover failed: ${gallery.id} / ${item.id}", e)
                error = "Set cover failed: ${e.message}"
            }
        }
    }

    fun deleteGallery(gallery: SecureGallery) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { secureGalleryRepository.deleteGallery(gallery.id) }
                // L1: its photos stay in the Secure Gallery (the server keeps them).
                Log.i(TAG, "Deleted secure album ${gallery.id}; its ${gallery.itemCount} item(s) stay secure")
                if (selectedGallery?.id == gallery.id) {
                    selectedGallery = null
                    items = emptyList()
                    itemsView = null
                }
                loadGalleries()
                loadAllItems()
            } catch (e: Exception) {
                Log.e(TAG, "Delete gallery failed: ${gallery.id}", e)
                error = "Delete failed: ${e.message}"
            }
        }
    }

    fun addPhotosToGallery(blobIds: List<String>) {
        val gallery = selectedGallery ?: return
        Log.d(TAG, "addPhotosToGallery: ${blobIds.size} blobs → gallery ${gallery.id}")
        viewModelScope.launch {
            // Secure each photo independently. Previously one failing addItem made
            // awaitAll() rethrow and cancel every sibling coroutine, aborting the
            // whole batch — some photos moved, the rest stayed in the regular
            // gallery ("most items removed but not all", #16). Each job now catches
            // its own failure and reports success/failure so the batch always
            // finishes and the user is told when photos are left behind.
            val outcomes = withContext(Dispatchers.IO) {
                coroutineScope {
                    blobIds.map { blobId ->
                        async {
                            try {
                                secureGalleryRepository.addItem(gallery.id, blobId)
                                true
                            } catch (e: Exception) {
                                Log.e(TAG, "  add failed for blobId=$blobId", e)
                                false
                            }
                        }
                    }.awaitAll()
                }
            }
            val added = outcomes.count { it }
            val failed = outcomes.size - added
            Log.i(TAG, "Added $added/${blobIds.size} photos to gallery ${gallery.id} ($failed failed)")
            if (failed > 0) {
                error = "$failed photo${if (failed != 1) "s" else ""} couldn't be secured and remain in your gallery"
            }
            loadItems(gallery.id)
            loadGalleries()
            loadAllItems()
        }
    }

    // ── Album "Add photos" — FROM the Secure Gallery (L1) ────────────────────
    // A custom album is a subset of the Secure Gallery, so it is filled from
    // there: library photos not yet in the open album. This replaced the #31
    // move picker, which pulled rows OUT of other albums — with a Secure Gallery
    // a photo is never moved between albums, only added (web does the same).
    val addableFromLibrary: List<SecureGalleryItem>
        get() {
            if (viewKind != SecureViewKind.ALBUM) return emptyList()
            return SecureLibrary.addableToAlbum(allItems, items)
        }

    /**
     * Add the picked Secure Gallery tiles (by item id) to the open album. A burst
     * tile carries its whole stack; each add is isolated; 409 = already there.
     */
    fun addFromLibrary(itemIds: List<String>) {
        val target = selectedGallery ?: return
        if (itemIds.isEmpty()) return
        addItemsTo(target.id, addableFromLibrary, itemIds)
    }

    // ── Push direction (#43, an ADD since Z1) ────────────────────────────────
    // Custom albums the current selection can be filed INTO. Excludes the open
    // album and the Secure Gallery (every secured photo is already there); in a
    // smart view (`selectedGallery` null) every album is a target.
    val addTargets: List<SecureGallery>
        get() = SecureMovePlan.addTargets(albumGalleries, selectedGallery?.id)

    /**
     * File the given selected items (by id) into [targetGalleryId] **without
     * removing them from the album they are in** (Z1).
     *
     * This called `moveItem` until Z1e, which is the originally reported bug:
     * the affordance was always a "+", so adding a secure photo to a second
     * album silently emptied it out of the first. Web was switched in `56f995c`;
     * the phone was not, so the bug stayed live there for the whole of Z1.
     *
     * Expands bursts so a stack travels as one, dedups by clone, and isolates
     * each add so one failure never aborts the rest (mirrors the pull picker and
     * secure-add). A 409 is the server answering "already in that album" —
     * counted as a no-op, never as a failure.
     */
    fun pushItemsTo(itemIds: List<String>, targetGalleryId: String) {
        if (itemIds.isEmpty()) return
        addItemsTo(targetGalleryId, items, itemIds)
    }

    /**
     * Add the tiles [itemIds] of [pool] to [targetGalleryId] — the one add path
     * behind both [pushItemsTo] and [addFromLibrary] (web's `addItemsTo`).
     * Expands bursts so a stack travels as one, dedups by clone, and isolates
     * each add so one failure never aborts the rest.
     */
    private fun addItemsTo(
        targetGalleryId: String,
        pool: List<SecureGalleryItem>,
        itemIds: List<String>,
    ) {
        val expanded = SecureMovePlan.expandBurstSelection(pool, itemIds.toSet())
        val adds = SecureMovePlan.planAddsToTarget(pool, expanded)
        if (adds.isEmpty()) {
            Log.w(TAG, "addItemsTo: ${itemIds.size} tile(s) resolved to no items in a pool of ${pool.size}")
            return
        }
        viewModelScope.launch {
            val outcomes = withContext(Dispatchers.IO) {
                coroutineScope {
                    adds.map { ad ->
                        async {
                            try {
                                secureGalleryRepository.addItem(targetGalleryId, ad.blobId)
                                AddOutcome.ADDED
                            } catch (e: Exception) {
                                // 409 = already in the target album. That is the
                                // server answering the membership question
                                // authoritatively rather than the client guessing
                                // it from a feed that cannot see the target — a
                                // no-op, and reporting it as a failure would tell
                                // the user something went wrong when nothing did.
                                if (isConflict(e)) {
                                    Log.i(TAG, "  item ${ad.itemId} already in $targetGalleryId (409)")
                                    AddOutcome.ALREADY
                                } else {
                                    Log.e(TAG, "  add failed for item ${ad.itemId}", e)
                                    AddOutcome.FAILED
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
            val added = outcomes.count { it == AddOutcome.ADDED }
            val already = outcomes.count { it == AddOutcome.ALREADY }
            val failed = outcomes.count { it == AddOutcome.FAILED }
            Log.i(
                TAG,
                "Added $added/${adds.size} items to $targetGalleryId " +
                    "($already already there, $failed failed)"
            )
            if (failed > 0) {
                error = "$failed item${if (failed != 1) "s" else ""} couldn't be added"
            }
            loadAllItems()
            loadGalleries()
            selectedGallery?.let { loadItems(it.id) }
        }
    }

    /** Per-item result of a push add — "already there" is not a failure. */
    private enum class AddOutcome { ADDED, ALREADY, FAILED }

    /**
     * Re-fetch both secure feeds and the album list.
     *
     * The recovery path for a removal blocked on unknown membership (Z1e): a
     * re-fetch is the only thing that can turn "this server did not report which
     * albums hold it" into a real answer. A fail-closed guard with no way out is
     * one the next person deletes, which is why the refusal offers this rather
     * than only a Cancel.
     */
    fun refreshFeeds() {
        loadAllItems()
        loadGalleries()
        selectedGallery?.let { loadItems(it.id) }
    }

    /**
     * Persist (or clear, with null) a secure item's crop/edit metadata (#31),
     * then refresh so the tile + viewer re-render with the applied crop.
     */
    fun setItemCrop(item: SecureGalleryItem, cropMetadata: String?, onDone: () -> Unit = {}) {
        val gid = item.galleryId ?: selectedGallery?.id
        if (gid == null) {
            Log.e(TAG, "setItemCrop: no owning gallery for item ${item.id}")
            error = "Could not determine which album this photo belongs to."
            return
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    secureGalleryRepository.setItemCrop(gid, item.id, cropMetadata)
                }
                Log.i(TAG, "Saved crop for secure item ${item.id} (hasCrop=${cropMetadata != null})")
                loadAllItems()
                selectedGallery?.let { loadItems(it.id) }
            } catch (e: Exception) {
                Log.e(TAG, "setItemCrop failed for ${item.id}", e)
                error = "Save failed: ${e.message}"
            } finally {
                onDone()
            }
        }
    }

    /**
     * Save Copy of a secure item (V5): the server renders the edit in and files
     * the copy in the Secure Gallery + every secure album holding the original.
     * Refreshes the feeds so the copy's tile appears. [onDone] gets whether it
     * worked; a failure is logged and surfaced through [error].
     */
    fun saveSecureCopy(item: SecureGalleryItem, cropMetadata: String?, onDone: (Boolean) -> Unit = {}) {
        val gid = item.galleryId ?: selectedGallery?.id
        if (gid == null) {
            Log.e(TAG, "saveSecureCopy: no owning gallery for item ${item.id}")
            error = "Could not determine which album this photo belongs to."
            onDone(false)
            return
        }
        viewModelScope.launch {
            var ok = false
            try {
                val res = withContext(Dispatchers.IO) {
                    secureGalleryRepository.duplicateItem(gid, item.id, cropMetadata, galleryToken)
                }
                Log.i(TAG, "Secure copy of ${item.id} stored as ${res.photoId} in " +
                    "${res.galleries.size} galleries (hasEdit=${cropMetadata != null})")
                ok = true
                refreshFeeds()
            } catch (e: Exception) {
                Log.e(TAG, "saveSecureCopy failed for ${item.id}", e)
                error = "Save Copy failed: ${e.message}"
            } finally {
                onDone(ok)
            }
        }
    }

    /**
     * Remove a single item (or whole burst) from the selected secure gallery.
     * Delegates to [removeItems] so burst stacks are removed in full.
     */
    fun removeItem(item: SecureGalleryItem) = removeItems(listOf(item))

    /**
     * Remove items from the selected secure gallery (mirrors the web's per-item
     * removal).
     *
     * With a Secure Gallery (L1): removing from it — or from a smart view, whose
     * rows ARE library rows — is "Move out of Secure" (the server drops every
     * membership and the photo returns); removing from an album only un-files.
     * On an older server the originals return only when this was their LAST
     * secure membership. The UI must have said which outcome it is before
     * calling this; that verdict comes from [SecureLibrary.removalDecision].
     *
     * Burst-aware: any target that belongs to a burst pulls in ALL sibling
     * frames sharing its `burst_id`, via the same [SecureMovePlan.expandForRemoval]
     * the confirmation dialog counts. The grid and viewer collapse a burst to a
     * single tile/page, so a naive single-item delete would strand the other
     * frames in the album while only the cover returned to the gallery — the
     * exact bug this fixes.
     */
    fun removeItems(targets: List<SecureGalleryItem>) {
        if (targets.isEmpty()) return
        // Route each item to its OWNING album: in a smart view `selectedGallery`
        // is null and items span multiple galleries, so we can't assume one
        // target gallery. Fall back to the selected real gallery when an item
        // predates gallery_id (older server).
        val fallbackGalleryId = selectedGallery?.id
        // Burst expansion lives in SecureMovePlan so the confirmation dialog can
        // describe the SAME set this removes — see `expandForRemoval`.
        val toRemove = SecureMovePlan.expandForRemoval(items, targets)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    coroutineScope {
                        toRemove.mapNotNull { item ->
                            val gid = item.galleryId ?: fallbackGalleryId
                            if (gid == null) {
                                Log.e(TAG, "  cannot remove item ${item.id}: no owning gallery id")
                                null
                            } else {
                                async { secureGalleryRepository.removeItem(gid, item.id) }
                            }
                        }.awaitAll()
                    }
                }
                Log.i(TAG, "Removed ${toRemove.size} item(s) from secure album(s)")
                // Refresh the aggregate feed (re-derives smart items) and the
                // album list; real albums also re-fetch their own items.
                loadAllItems()
                loadGalleries()
                selectedGallery?.let { loadItems(it.id) }
            } catch (e: Exception) {
                Log.e(TAG, "Remove items failed (${toRemove.size} targets)", e)
                error = "Remove failed: ${e.message}"
            }
        }
    }

    /**
     * Streaming source for secure videos (O11): `spblob://` URIs resolve to the
     * server's decrypting Range route on [okHttpClient] — no whole-file decrypt
     * to a temp file, no plaintext on disk. See `MediaBlobDataSource`.
     */
    val encryptedBlobStream: com.simplephotos.data.repository.EncryptedBlobStream
        get() = photoRepository

    /** Cache dir for ephemeral decrypted media (motion-video trailers, etc.). */
    fun cacheDir(): File = photoRepository.getCacheDir()

    /**
     * Download and decrypt an encrypted blob, returning the raw image bytes.
     *
     * Uses file-based streaming to avoid OOM on large blobs:
     * encrypted blob → temp file → decrypt → stream-extract base64 → output file → read.
     */
    suspend fun downloadAndDecrypt(blobId: String): ByteArray = withContext(Dispatchers.IO) {
        Log.d(TAG, "downloadAndDecrypt: blobId=$blobId")
        val outputFile = File.createTempFile("secure_dec_", ".tmp", photoRepository.getCacheDir())
        try {
            photoRepository.downloadAndDecryptBlobToFile(blobId, outputFile)
            val bytes = outputFile.readBytes()
            Log.d(TAG, "downloadAndDecrypt: blobId=$blobId → ${bytes.size} bytes decoded")
            bytes
        } catch (e: Exception) {
            Log.e(TAG, "downloadAndDecrypt failed: blobId=$blobId", e)
            throw e
        } finally {
            outputFile.delete()
        }
    }

    /**
     * The decrypted thumbnail of a secure item, from the session cache or the
     * network (N3: shared, limited, kept after its tile leaves — see
     * [SecureThumbCache]). Throws when no thumbnail can be had; the tile then
     * shows its "Encrypted" placeholder.
     *
     * Resolution order on a miss:
     * 1. If [encryptedThumbBlobId] is provided (from server item metadata),
     *    download that blob directly.
     * 2. Otherwise `GET /api/blobs/{blobId}/thumb`, which asks the server to
     *    resolve the thumbnail from the photos table.
     *
     * There used to be a third tier — download the FULL blob — reached by any
     * network blip on tier 1. For a grid tile that meant pulling a whole photo
     * or video into the heap to draw a 100 dp square, again on every
     * scroll-back. A thumbnail that cannot be had is a placeholder, not that.
     */
    suspend fun downloadThumb(blobId: String, encryptedThumbBlobId: String? = null): ByteArray =
        thumbCache.getOrLoad(blobId) { loadThumbUncached(blobId, encryptedThumbBlobId) }

    /** The cached thumbnail for [blobId], without loading. */
    fun peekThumb(blobId: String): ByteArray? = thumbCache.peek(blobId)

    /**
     * The decrypted full GIF of a secure item, for a grid tile whose thumbnail
     * cannot animate (N10). Session cache first; a load whose tile left before
     * it started is dropped. Throws what the download throws.
     */
    suspend fun downloadFullGif(blobId: String): ByteArray =
        fullGifCache.getOrLoad(blobId) { downloadAndDecrypt(blobId) }

    /** The cached full GIF for [blobId], without loading. */
    fun peekFullGif(blobId: String): ByteArray? = fullGifCache.peek(blobId)

    private suspend fun loadThumbUncached(blobId: String, encryptedThumbBlobId: String?): ByteArray =
        withContext(Dispatchers.IO) {
            // 1. Direct thumbnail blob download (most reliable for cloned/Android items)
            if (encryptedThumbBlobId != null) {
                try {
                    val thumbBytes = photoRepository.downloadAndDecryptBlob(encryptedThumbBlobId)
                    decodeThumbEnvelope(thumbBytes)?.let { return@withContext it }
                    Log.w(TAG, "downloadThumb: thumb $encryptedThumbBlobId decrypted to no image, trying /thumb")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "downloadThumb: direct thumb download failed for $encryptedThumbBlobId, trying /thumb endpoint", e)
                }
            }

            // 2. Server-resolved thumbnail endpoint
            try {
                val thumbBytes = photoRepository.downloadAndDecryptThumbBlob(blobId)
                if (thumbBytes != null) {
                    decodeThumbEnvelope(thumbBytes)?.let { return@withContext it }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "downloadThumb: /thumb endpoint failed for $blobId", e)
            }

            Log.w(TAG, "downloadThumb: no thumbnail for $blobId (thumb id $encryptedThumbBlobId)")
            throw NoThumbnailException(blobId)
        }
}

/** A secure item has no thumbnail the client can fetch; the tile shows its placeholder. */
class NoThumbnailException(blobId: String) : Exception("no thumbnail available for $blobId")

/** Upper bound for [SecureThumbCache]'s byte budget (an eighth of the heap if smaller). */
private const val THUMB_CACHE_MAX_BYTES = 64L * 1024 * 1024

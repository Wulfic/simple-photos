/**
 * "Add to a SHARED album" from a selection (TODO.md §2b Q12c) — the one piece
 * the gallery, an album's selection and the viewer's ⋮ all hold, so the three
 * cannot drift (web: `AddToAlbumModal`'s shared section + `gallery/sharedAdd.ts`).
 *
 * The picker lists [targets] under the user's own albums. Picking one sends the
 * burst-expanded selection through [SharingRepository.addLocalPhotos] (server
 * photo ids, batches of ≤ 500) and leaves ONE line in [notice] — what was added,
 * what was already there, what can't be shared and why — for the screen to show.
 */
package com.simplephotos.ui.components

import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.simplephotos.data.remote.dto.SharedAlbumInfo
import com.simplephotos.data.repository.SharingRepository
import com.simplephotos.data.sharing.sharedAddMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Stable
class SharedAddState(
    private val sharing: SharingRepository,
    /** Burst expansion — the same call the local add-to-album uses. */
    private val expand: suspend (Collection<String>) -> List<String>,
    private val scope: CoroutineScope,
) {
    private companion object {
        const val TAG = "SharedAdd"
    }

    /** Shared albums offered by the picker (owned and joined), by name. */
    var targets by mutableStateOf<List<SharedAlbumInfo>>(emptyList())
        private set

    /** One line to show after an add; the screen shows it and clears it. */
    var notice by mutableStateOf<String?>(null)

    /** Refresh [targets]. A failure leaves the section empty — local albums still work. */
    fun loadTargets() {
        scope.launch {
            targets = try {
                withContext(Dispatchers.IO) { sharing.listAlbums() }.sortedBy { it.name.lowercase() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "listing shared albums failed — picker shows local albums only", e)
                emptyList()
            }
        }
    }

    /** Add [localIds] (local rows) to [album]; [onDone] runs after a completed add. */
    fun add(album: SharedAlbumInfo, localIds: Collection<String>, onDone: () -> Unit = {}) {
        if (localIds.isEmpty()) {
            Log.w(TAG, "add to ${album.id}: empty selection, nothing sent")
            return
        }
        scope.launch {
            try {
                val totals = withContext(Dispatchers.IO) {
                    sharing.addLocalPhotos(album.id, expand(localIds))
                }
                notice = sharedAddMessage(totals, album.name).text
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A SharedAddException's message already says how many landed first.
                Log.e(TAG, "add ${localIds.size} to shared album ${album.id} failed", e)
                notice = "Add to ${album.name} failed: ${e.message}"
            }
        }
    }
}

/** Shows [state]'s notice as a Toast, once, then clears it. */
@Composable
fun SharedAddNotice(state: SharedAddState) {
    val context = LocalContext.current
    val msg = state.notice
    LaunchedEffect(msg) {
        if (msg != null) {
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            state.notice = null
        }
    }
}

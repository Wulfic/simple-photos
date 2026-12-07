/**
 * How long a video takes to become playable, per open (O11).
 *
 * "Video loading is extremely slow" had no client-side evidence: nothing logged a
 * video open, so `client_logs` held zero timings. Each media item a player opens
 * now produces one line — time to first READY, rebuffers after that, and the
 * error if it never got there — in logcat always, and in `client_logs` when the
 * user has diagnostic logging on.
 */
package com.simplephotos.ui.screens.viewer

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.simplephotos.data.repository.DiagnosticRepository
import com.simplephotos.ui.navigation.NavViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure bookkeeping for one player: which source is open, when it opened, when it
 * first became READY, how often it re-buffered after that. JVM-tested; the
 * clock is injected.
 */
class VideoLoadTracker(private val now: () -> Long) {

    data class Summary(
        val source: String,
        /** Null when the source never became ready (closed first, or failed). */
        val msToReady: Long?,
        /** Times playback stalled to buffer AFTER it had first become ready. */
        val rebuffers: Int,
        val error: String?,
    )

    private var source: String? = null
    private var openedAt = 0L
    private var msToReady: Long? = null
    private var rebuffers = 0
    private var error: String? = null

    /** A new source starts loading. Returns the previous source's summary, if any. */
    fun open(source: String): Summary? {
        val previous = finish()
        this.source = source
        openedAt = now()
        return previous
    }

    /**
     * A playback-state change. Returns the time-to-ready the first time the open
     * source reaches READY (so the caller can log it at once), else null.
     */
    fun onState(state: Int): Long? {
        if (source == null) return null
        return when (state) {
            Player.STATE_READY -> if (msToReady == null) {
                (now() - openedAt).also { msToReady = it }
            } else {
                null
            }
            Player.STATE_BUFFERING -> {
                if (msToReady != null) rebuffers++
                null
            }
            else -> null
        }
    }

    fun onError(message: String) {
        if (source != null && error == null) error = message
    }

    /** Close the open source; its summary, or null when nothing was open. */
    fun finish(): Summary? {
        val s = source ?: return null
        val summary = Summary(s, msToReady, rebuffers, error)
        source = null
        msToReady = null
        rebuffers = 0
        error = null
        return summary
    }
}

/**
 * Where summaries go: logcat always, `client_logs` when diagnostic logging is on
 * (read per summary, so flipping the setting takes effect at the next video).
 */
@Singleton
class PlaybackTelemetry @Inject constructor(
    private val diagnostics: DiagnosticRepository,
    private val dataStore: DataStore<Preferences>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun report(viewer: String, summary: VideoLoadTracker.Summary) {
        val ctx = buildMap {
            put("viewer", viewer)
            put("source", summary.source)
            summary.msToReady?.let { put("ms_to_ready", it.toString()) }
            put("rebuffers", summary.rebuffers.toString())
            summary.error?.let { put("error", it) }
        }
        val failed = summary.error != null || summary.msToReady == null
        val message = if (failed) "Video never became ready" else "Video playback summary"
        if (summary.error != null) Log.w(TAG, "$message $ctx") else Log.i(TAG, "$message $ctx")
        scope.launch {
            try {
                val enabled = dataStore.data.first()[NavViewModel.KEY_DIAGNOSTIC_LOGGING] ?: false
                val logger = diagnostics.createLogger(enabled)
                if (summary.error != null) logger.warn(TAG, message, ctx) else logger.info(TAG, message, ctx)
                logger.flush()
            } catch (e: Exception) {
                // Telemetry must never break playback — but a lost line is logged.
                Log.w(TAG, "could not send video telemetry", e)
            }
        }
    }

    /** Attach to [player]; call the returned function when the player is released. */
    fun attach(player: Player, viewer: String): () -> Unit {
        val tracker = VideoLoadTracker(System::currentTimeMillis)
        fun labelOf(item: MediaItem?): String {
            val uri = item?.localConfiguration?.uri ?: return "unknown"
            // A blob id or a file name — never a full local path.
            return "${uri.scheme}:${uri.host ?: uri.lastPathSegment ?: "?"}"
        }
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                tracker.open(labelOf(mediaItem))?.let { report(viewer, it) }
            }
            override fun onPlaybackStateChanged(state: Int) {
                tracker.onState(state)?.let { ms ->
                    Log.i(TAG, "$viewer video ready in $ms ms (${labelOf(player.currentMediaItem)})")
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                tracker.onError("${error.errorCodeName}: ${error.message}")
            }
        }
        player.addListener(listener)
        // The item set before attaching never fires a transition.
        player.currentMediaItem?.let { tracker.open(labelOf(it)) }
        return {
            player.removeListener(listener)
            tracker.finish()?.let { report(viewer, it) }
        }
    }

    private companion object {
        const val TAG = "VideoLoad"
    }
}

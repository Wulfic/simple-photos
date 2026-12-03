package com.simplephotos.ui.screens.viewer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Saved-trim enforcement for a playing video, shared by the regular viewer
 * (`VideoPlayerPage`) and the secure viewer (`SecureVideoPage`) so the two
 * cannot drift. Trim values are seconds as stored in `crop_metadata`; 0 means
 * "not set" (start of clip / end of clip).
 */

/** What the player should do at a given playhead. */
internal sealed interface TrimAction {
    data object None : TrimAction
    data class SeekTo(val positionMs: Long) : TrimAction
    data class PauseAt(val positionMs: Long) : TrimAction
}

/**
 * How far before `trimStart` the playhead may sit before it is pulled back.
 * A seek lands on the nearest sync frame, which can be a little before the
 * target; without slack the poll would re-seek forever.
 */
internal const val TRIM_START_SLACK_MS = 500L

/**
 * The action for [positionMs] under a trim of [trimStart]..[trimEnd] seconds.
 *
 * - Viewing: at/after the end ⇒ loop back to the start (#22: trimmed videos
 *   loop within their range); well before the start (the player's own repeat
 *   wrapped to 0) ⇒ seek to the start.
 * - Editing: at/after the end ⇒ pause on the end so the handle can be scrubbed.
 *   Before the start is allowed — the user is looking at what they cut.
 */
internal fun trimAction(positionMs: Long, trimStart: Float, trimEnd: Float, editMode: Boolean): TrimAction {
    val startMs = if (trimStart > 0.01f) (trimStart * 1000).toLong() else 0L
    val endMs = if (trimEnd > 0.01f) (trimEnd * 1000).toLong() else null
    if (endMs != null && endMs > startMs && positionMs >= endMs) {
        return if (editMode) TrimAction.PauseAt(endMs) else TrimAction.SeekTo(startMs)
    }
    if (!editMode && startMs > 0L && positionMs < startMs - TRIM_START_SLACK_MS) {
        return TrimAction.SeekTo(startMs)
    }
    return TrimAction.None
}

/** How often the playhead is checked while playing. */
private const val TRIM_POLL_MS = 100L

/**
 * Keeps [player] inside the trim while it plays. The position is POLLED: media3
 * calls `Player.Listener.onEvents` only when an event fires, never as frames
 * advance, so a listener alone can play straight past the end.
 */
@Composable
internal fun EnforceVideoTrim(player: Player, trimStart: Float, trimEnd: Float, editMode: Boolean) {
    // Once ready, start at trimStart (both modes — editing opens on the kept range).
    LaunchedEffect(player, trimStart) {
        val startMs = if (trimStart > 0.01f) (trimStart * 1000).toLong() else return@LaunchedEffect
        fun seekIfBefore() {
            if (player.currentPosition < startMs - TRIM_START_SLACK_MS) player.seekTo(startMs)
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) seekIfBefore()
            }
        }
        player.addListener(listener)
        if (player.playbackState == Player.STATE_READY) seekIfBefore()
        suspendCancellableCoroutine<Unit> { cont ->
            cont.invokeOnCancellation { player.removeListener(listener) }
        }
    }

    LaunchedEffect(player, trimStart, trimEnd, editMode) {
        if (trimStart <= 0.01f && trimEnd <= 0.01f) return@LaunchedEffect
        while (true) {
            if (player.isPlaying) {
                when (val action = trimAction(player.currentPosition, trimStart, trimEnd, editMode)) {
                    TrimAction.None -> Unit
                    is TrimAction.SeekTo -> player.seekTo(action.positionMs)
                    is TrimAction.PauseAt -> {
                        player.playWhenReady = false
                        player.seekTo(action.positionMs)
                    }
                }
            }
            delay(TRIM_POLL_MS)
        }
    }
}

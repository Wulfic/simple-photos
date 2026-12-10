package com.simplephotos.ui.screens.viewer

import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.Player

private const val TAG = "PauseWhenHidden"

/**
 * Q10: whether a lifecycle [event] must pause playback.
 *
 * `ON_STOP` always: the app is no longer visible (screen off, lock, Home, app
 * switch). `ON_PAUSE` only once the screen is no longer interactive, so a
 * screen-off pauses at once even where `ON_STOP` comes late; an `ON_PAUSE`
 * with the screen on is split-screen focus moving to the other app, and the
 * still-visible video keeps playing.
 */
internal fun pausesOn(event: Lifecycle.Event, screenInteractive: Boolean): Boolean = when (event) {
    Lifecycle.Event.ON_STOP -> true
    Lifecycle.Event.ON_PAUSE -> !screenInteractive
    else -> false
}

/**
 * Pauses [player] when the app is hidden (Q10 — it used to play on with the
 * screen off). Every ExoPlayer in the app must sit next to one of these;
 * `PauseWhenHiddenTest` counts them.
 *
 * Only a player that was actually playing is paused, and only that pause is
 * ever undone: with [resumeOnReturn] (the muted Live-photo loops) it plays
 * again on `ON_START`; without it (real videos — owner: stay paused on return)
 * the user taps Play. A pause the user made before leaving always stands.
 *
 * Compose UI's `LocalLifecycleOwner` + an observer, not lifecycle-compose's
 * effects: those crash on this BOM (N12).
 */
@Composable
internal fun PauseWhenHidden(player: Player?, resumeOnReturn: Boolean = false) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val resume = rememberUpdatedState(resumeOnReturn)
    DisposableEffect(player, lifecycleOwner) {
        if (player == null) return@DisposableEffect onDispose { }
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        var pausedByUs = false
        val observer = LifecycleEventObserver { _, event ->
            // No PowerManager ⇒ treat the screen as off: pausing a hidden
            // video by mistake is harmless, playing one on is the bug.
            val interactive = power?.isInteractive ?: false
            if (pausesOn(event, interactive)) {
                if (player.playWhenReady) {
                    player.playWhenReady = false
                    pausedByUs = true
                    Log.i(TAG, "paused on $event (screen ${if (interactive) "on" else "off"})")
                }
            } else if (event == Lifecycle.Event.ON_START && pausedByUs) {
                pausedByUs = false
                if (resume.value) {
                    player.playWhenReady = true
                    Log.i(TAG, "resumed a muted loop on return")
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

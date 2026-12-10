package com.simplephotos.ui.screens.securegallery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

private const val TAG = "SecureScreenLock"

/**
 * Q11: whether a lifecycle [event] means the screen went off with the Secure
 * Gallery in front. Only with the screen off — an `ON_PAUSE`/`ON_STOP` with the
 * screen on is an app switch, Home, split-screen focus, rotation or the
 * fingerprint prompt, and those keep O7's one-hour rule (owner, session 26).
 */
internal fun locksOn(event: Lifecycle.Event, screenInteractive: Boolean): Boolean =
    (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) && !screenInteractive

/**
 * Calls [onScreenOff] whenever the screen goes off while this is composed
 * (Q11 — owner: ANY screen-off locks, at once). Two signals, because neither
 * covers both cases alone:
 *  - the lifecycle check ([locksOn]) runs synchronously as the activity pauses
 *    with the app in front;
 *  - the `SCREEN_OFF` broadcast catches a screen-off that happens after the app
 *    was already backgrounded (no lifecycle event is left to see it). Android
 *    14+ may hold it for a frozen cached app until the app comes back; it is
 *    still delivered before anything can be done in the gallery.
 *
 * May fire more than once for one screen-off; the receiver must be idempotent.
 * Compose UI's `LocalLifecycleOwner` + an observer, not lifecycle-compose's
 * effects: those crash on this BOM (N12).
 */
@Composable
internal fun LockOnScreenOff(onScreenOff: (reason: String) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val callback = rememberUpdatedState(onScreenOff)
    DisposableEffect(lifecycleOwner, context) {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (power == null) Log.w(TAG, "No PowerManager — every pause will count as screen-off (fail closed)")
        val observer = LifecycleEventObserver { _, event ->
            // No PowerManager ⇒ treat the screen as off: an extra lock costs a
            // fingerprint, a missed one leaves secure photos open.
            val interactive = power?.isInteractive ?: false
            if (locksOn(event, interactive)) callback.value("$event with the screen off")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) callback.value("screen-off broadcast")
            }
        }
        // SCREEN_OFF is sent by system_server (system UID): NOT_EXPORTED still gets
        // it — the docs exclude only "highly privileged apps" with their own UID
        // (Bluetooth, telephony) — and no other app can send it to us.
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            try {
                context.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "screen-off receiver was already unregistered", e)
            }
        }
    }
}

package com.simplephotos.ui.screens.sharing

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * Runs [onReturn] each time the screen resumes AFTER its first start — i.e. on
 * coming back from a screen pushed on top. The shared list, grid and viewer each
 * hold their own view model, so a removal / leave / delete in one must reload
 * the one below when the user comes back to it.
 *
 * A plain observer, not `LifecycleResumeEffect`: that API crashes on this
 * Compose BOM (N12, gotchas 12-01).
 */
@Composable
internal fun OnReturn(onReturn: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val current by rememberUpdatedState(onReturn)
    DisposableEffect(owner) {
        var seenFirstResume = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (seenFirstResume) current() else seenFirstResume = true
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}

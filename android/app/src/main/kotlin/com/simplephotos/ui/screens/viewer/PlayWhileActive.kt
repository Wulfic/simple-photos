package com.simplephotos.ui.screens.viewer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.media3.common.Player

/**
 * Autoplay for a pager page that owns its own player (the Secure Gallery
 * viewer; the main viewer shares one player — see [loadSharedVideo]).
 *
 * Becoming the active page loads the video if it hasn't been yet and plays it;
 * ceasing to be active pauses it, so a page being swiped away stops its sound
 * at once instead of when the pager finally disposes it. O5: the secure page
 * used to prepare but never play, so a secure video only ever started on a tap.
 *
 * Keyed on activity only, so it never fights the user: a pause tapped on the
 * active page, or the trim's pause at the end handle while editing, stands
 * until the page is swiped away and back. [canPlay] false (the video failed)
 * leaves the player alone except to pause it on leaving.
 */
@Composable
internal fun PlayWhileActive(player: Player, isActivePage: Boolean, canPlay: Boolean) {
    LaunchedEffect(player, isActivePage, canPlay) {
        if (!isActivePage) {
            player.playWhenReady = false
        } else if (canPlay) {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.playWhenReady = true
        }
    }
}

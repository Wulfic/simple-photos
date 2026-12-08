/**
 * Video player composables — ExoPlayer-backed video/audio playback with
 * custom controls overlay, extracted from PhotoViewerComponents.
 */
package com.simplephotos.ui.screens.viewer

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.simplephotos.ui.theme.Violet
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.simplephotos.data.media.Rendition
import com.simplephotos.data.media.chooseDefaultRendition
import com.simplephotos.data.media.formatRenditionLabel
import com.simplephotos.data.media.offerableRenditions
import com.simplephotos.data.media.shouldOfferPicker
import kotlinx.coroutines.delay

/**
 * Playback state carried across a media-source swap (#49).
 *
 * A quality change re-prepares the player, which otherwise restarts from zero
 * and — because the load path sets `playWhenReady = true` — silently resumes a
 * video the user had deliberately paused. Both directions must be restored, so
 * this carries the play state as well as the playhead.
 *
 * Null at a call site means "fresh load": start at the beginning and play,
 * which is what opening a new video should do.
 */
data class VideoResume(val positionMs: Long, val playing: Boolean)

/**
 * Load [uri] into the viewer's shared player (PhotoViewerScreen owns it; the
 * caller has already checked the URI actually changed).
 *
 * Don't call stop() first — it releases the MediaCodec, then prepare()
 * allocates a new one. The old native buffers (~128 MB for 4K) may not be
 * freed yet, causing a transient peak that triggers OOM. setMediaItem +
 * prepare reuses the codec if the format is compatible (e.g. both H.264 MP4).
 *
 * A non-null [resume] means a #49 quality swap rather than a new video, so the
 * playhead and play/pause state carry across. The start position goes through
 * setMediaItem rather than a seekTo after prepare(): seeking afterwards makes
 * the player visibly start at zero and jump, and a rendition has the same
 * duration as its source so the position transfers directly. Null means a
 * fresh load, which plays (O5: swiping onto a video starts it).
 */
internal fun loadSharedVideo(player: Player, uri: Uri, resume: VideoResume?) {
    if (resume != null) {
        player.setMediaItem(MediaItem.fromUri(uri), resume.positionMs)
        player.prepare()
        // Restore BOTH directions: the fresh-load path always plays, so without
        // this a video the user had paused would silently resume on every
        // quality change.
        player.playWhenReady = resume.playing
    } else {
        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
        player.playWhenReady = true
    }
}

// ---------------------------------------------------------------------------
// Video/Audio page — renders the shared ExoPlayer's PlayerView when this
// is the active page.  No per-page ExoPlayer creation; the single shared
// instance is owned by PhotoViewerScreen.
// ---------------------------------------------------------------------------

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun VideoPlayerPage(
    uri: Uri,
    sharedPlayer: ExoPlayer,
    activeVideoUri: Uri?,
    isActivePage: Boolean,
    filename: String,
    onVideoUriReady: (Uri, String, VideoResume?) -> Unit,
    onDurationKnown: ((Float) -> Unit)? = null,
    /**
     * The #49 resolution ladder for this video, or empty for the normal
     * one-quality case (which draws no gear icon at all).
     */
    renditions: List<Rendition> = emptyList(),
    /** Whether to default to a reduced quality — see [rememberQualityConstrained]. */
    qualityConstrained: Boolean = false,
    // Trim boundaries (seconds) — applied during playback
    trimStart: Float = 0f,
    trimEnd: Float = 0f,
    editMode: Boolean = false,
    editBrightness: Float = 0f,
    editRotation: Int = 0,
    savedBrightness: Float = 0f,
    savedRotation: Int = 0,
    // Saved crop rect (fractions of the displayed frame). Applied during
    // playback in non-edit mode so a cropped video shows only its crop rect.
    savedCropX: Float = 0f,
    savedCropY: Float = 0f,
    savedCropW: Float = 1f,
    savedCropH: Float = 1f,
    photoWidth: Int = 0,
    photoHeight: Int = 0,
    playerError: String?,
    onMediaSizeLoaded: ((Float, Float) -> Unit)? = null,
    // Toggles the viewer's top bar (edit/download/trash) in addition to the
    // in-player controls, so the chrome is reachable on video pages too.
    onToggleControls: () -> Unit = {}
) {
    // ── Resolution ladder (#49) ─────────────────────────────────────────────
    // Keyed on `uri` so navigating to another video resets the choice: a
    // different photo has a different ladder, and carrying a selection across
    // would point at another video's rung.
    //
    // Android's swap is far simpler than web's and it is worth saying why, so
    // nobody "fixes" it by porting web's machinery. Web downloads and decrypts
    // a whole blob into an object URL, which forces it to worry about caching
    // the rendition under the original's key and about revoking a URL somebody
    // else owns. Here every quality is just `spblob://<blobId>` streamed
    // lazily by MediaBlobDataSource over range requests — no download, no
    // cache keyed by blob id, no URL to own. Switching quality is only ever a
    // change of URI.
    var selectedRendition by remember(uri) { mutableStateOf<Rendition?>(null) }
    var pendingResume by remember(uri) { mutableStateOf<VideoResume?>(null) }
    var defaultApplied by remember(uri) { mutableStateOf(false) }

    // Editing must operate on the original: a crop or trim saved while a 1080p
    // rung is on screen would re-encode the DOWNSCALE over the user's 4K
    // master. Reverting the selection rather than merely hiding the gear icon
    // is the point — hiding a control does not change what is playing.
    val pickerEnabled = !editMode
    LaunchedEffect(editMode) {
        if (editMode && selectedRendition != null) {
            pendingResume = VideoResume(sharedPlayer.currentPosition, sharedPlayer.isPlaying)
            selectedRendition = null
        }
    }

    val offerable = remember(renditions) { offerableRenditions(renditions) }
    val hasPicker = pickerEnabled && shouldOfferPicker(renditions)

    // The URI actually handed to the player. The SOURCE rung's blobId is the
    // photo's own encrypted blob — a second reference to bytes the photo
    // already owns, not a copy (which is why migration 037 had to stop the
    // orphan trigger queueing it). So selecting "Original" resolves to exactly
    // the URI already loaded, and PhotoViewerScreen's `uri != activeVideoUri`
    // guard turns it into a genuine no-op rather than a re-prepare.
    val effectiveUri = remember(uri, selectedRendition) {
        val r = selectedRendition
        if (r == null || r.isSource || r.blobId == null) uri
        else MediaBlobDataSource.uriFor(r.blobId)
    }

    // Default to a capped rung on a metered link, once per video, and only
    // when a genuine choice exists. On an unmetered link the default is the
    // source — the URI already loaded — so the common case costs nothing.
    LaunchedEffect(isActivePage, hasPicker, qualityConstrained) {
        if (!isActivePage || !hasPicker || defaultApplied) return@LaunchedEffect
        defaultApplied = true
        // `offerable`, not the raw list — defaulting to a rung the picker
        // refuses to show would leave the menu ticking nothing and no way back.
        val preferred = chooseDefaultRendition(offerable, qualityConstrained)
        // A source default costs nothing: it is the URI already loaded.
        if (preferred != null && !preferred.isSource) {
            selectedRendition = preferred
        }
    }

    // When this page becomes active, notify the screen to load our URI
    // into the shared player.
    LaunchedEffect(isActivePage, effectiveUri) {
        if (isActivePage) {
            val resume = pendingResume
            pendingResume = null
            onVideoUriReady(effectiveUri, filename, resume)
        }
    }

    // Report duration when the player reports it
    LaunchedEffect(isActivePage, uri) {
        if (!isActivePage) return@LaunchedEffect
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == androidx.media3.common.Player.STATE_READY) {
                    val dur = sharedPlayer.duration
                    if (dur > 0 && onDurationKnown != null) {
                        onDurationKnown(dur / 1000f)
                    }
                }
            }
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    // videoSize doesn't account for display rotation directly in all players,
                    // but ExoPlayer often returns the rotated intrinsic dimensions or provides unappliedRotationDegrees.
                    // For now, return what ExoPlayer says is the video size.
                    onMediaSizeLoaded?.invoke(videoSize.width.toFloat(), videoSize.height.toFloat())
                }
            }
        }
        sharedPlayer.addListener(listener)
        // Also check current state in case already ready
        if (sharedPlayer.playbackState == androidx.media3.common.Player.STATE_READY) {
            if (sharedPlayer.duration > 0 && onDurationKnown != null) {
                onDurationKnown(sharedPlayer.duration / 1000f)
            }
            if (sharedPlayer.videoSize.width > 0 && sharedPlayer.videoSize.height > 0) {
                onMediaSizeLoaded?.invoke(sharedPlayer.videoSize.width.toFloat(), sharedPlayer.videoSize.height.toFloat())
            }
        }
        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
            cont.invokeOnCancellation { sharedPlayer.removeListener(listener) }
        }
    }

    // Saved trim: start at trimStart, loop within the range while viewing,
    // pause on the end handle while editing. Shared with the secure viewer
    // (VideoTrim.kt); only the active page drives the shared player.
    if (isActivePage) EnforceVideoTrim(sharedPlayer, trimStart, trimEnd, editMode)

    // Pause the shared player when swiping away from a video page, so its sound
    // stops even while the next page is still loading (a spinner, an audio
    // temp file). Only if the player still holds THIS page's item, read from
    // the player when the effect runs — never the `activeVideoUri` parameter:
    // that was captured at composition and still names this page, so when the
    // incoming page's load effect ran first, this pause stopped the video that
    // had just started (O5: "videos don't autoplay when swiping").
    LaunchedEffect(isActivePage) {
        if (!isActivePage) {
            val loaded = sharedPlayer.currentMediaItem?.localConfiguration?.uri
            if (loaded == uri || loaded == effectiveUri) sharedPlayer.playWhenReady = false
        }
    }

    if (playerError != null && isActivePage) {
        // Fallback UI for unsupported formats
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "Unable to play this video format",
                    color = Color.White,
                    fontSize = 14.sp
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    filename,
                    color = Color.Gray,
                    fontSize = 12.sp
                )
            }
        }
    } else if (isActivePage && activeVideoUri == uri) {
        // This is the active video page and the shared player has our URI loaded.
        // Apply brightness and rotation transforms.
        val activeBrightness = if (editMode) editBrightness else savedBrightness
        val activeRotation = if (editMode) editRotation else savedRotation

        Box(modifier = Modifier.fillMaxSize()) {
            // Frame geometry, container rotation, saved crop and brightness —
            // shared with the secure viewer so the two cannot drift (V3).
            VideoSurface(
                player = sharedPlayer,
                rotation = activeRotation,
                brightness = activeBrightness,
                crop = CropInfo(
                    x = savedCropX, y = savedCropY,
                    width = savedCropW, height = savedCropH,
                    brightness = savedBrightness, rotate = savedRotation,
                ),
                photoWidth = photoWidth,
                photoHeight = photoHeight,
                editMode = editMode,
            )

            // Tap catcher — toggles custom controls visibility.
            // Sits between the video and the controls overlay so taps on
            // the video area trigger show/hide while taps on control widgets
            // are handled by those widgets directly (they stack above this).
            var showControls by remember { mutableStateOf(true) }

            // Auto-hide controls after 3 seconds when video is playing
            val playerIsPlaying = remember { mutableStateOf(sharedPlayer.isPlaying) }
            DisposableEffect(sharedPlayer) {
                val listener = object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) {
                        playerIsPlaying.value = playing
                    }
                }
                sharedPlayer.addListener(listener)
                onDispose { sharedPlayer.removeListener(listener) }
            }
            LaunchedEffect(showControls, playerIsPlaying.value) {
                if (showControls && playerIsPlaying.value) {
                    delay(3000)
                    showControls = false
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        showControls = !showControls
                        onToggleControls()
                    }
            )

            // Custom controls overlay — NOT rotated
            VideoControlsOverlay(
                player = sharedPlayer,
                visible = showControls,
                modifier = Modifier.align(Alignment.BottomCenter),
                renditions = if (hasPicker) offerable else emptyList(),
                selectedRendition = selectedRendition,
                onSelectRendition = { target ->
                    val alreadyOnSource = selectedRendition == null && target.isSource
                    val alreadyOnTarget = target.shortEdge == selectedRendition?.shortEdge
                    // Re-picking what is already playing must be a no-op, and
                    // the source case is the one that bites: selecting
                    // "Original" while it is already playing leaves
                    // `effectiveUri` unchanged, so the swap effect never fires
                    // and a resume snapshot captured here would sit stale until
                    // some LATER quality change consumed it — seeking the video
                    // back to wherever the user happened to be at this tap.
                    if (!alreadyOnSource && !alreadyOnTarget) {
                        // Capture the playhead BEFORE the URI changes. Read
                        // after the swap it would already be 0, and the video
                        // would restart from the beginning every time.
                        pendingResume = VideoResume(
                            sharedPlayer.currentPosition,
                            sharedPlayer.isPlaying,
                        )
                        selectedRendition = if (target.isSource) null else target
                    }
                }
            )
        }
    } else {
        // Not active or player showing a different video — black placeholder
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            // Intentionally blank
        }
    }
}

// ---------------------------------------------------------------------------
// Custom video controls overlay — always renders upright (outside rotation)
// ---------------------------------------------------------------------------

@Composable
internal fun VideoControlsOverlay(
    player: ExoPlayer,
    visible: Boolean,
    modifier: Modifier = Modifier,
    /** Qualities to offer, highest first. Empty ⇒ no gear icon (#49). */
    renditions: List<Rendition> = emptyList(),
    /** Null means the source rung — the photo's own blob — is playing. */
    selectedRendition: Rendition? = null,
    onSelectRendition: (Rendition) -> Unit = {},
) {
    // ── Reactive player state ──────────────────────────────────────────────
    var isPlaying by remember { mutableStateOf(player.isPlaying) }
    var currentPosition by remember { mutableLongStateOf(player.currentPosition) }
    var duration by remember { mutableLongStateOf(player.duration.coerceAtLeast(0L)) }
    var isMuted by remember { mutableStateOf(player.volume == 0f) }
    var isSeeking by remember { mutableStateOf(false) }
    var seekFraction by remember { mutableFloatStateOf(0f) }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
            override fun onPlaybackStateChanged(state: Int) {
                val d = player.duration
                if (d > 0) duration = d
            }
        }
        player.addListener(listener)
        isPlaying = player.isPlaying
        isMuted = player.volume == 0f
        val d = player.duration; if (d > 0) duration = d
        onDispose { player.removeListener(listener) }
    }

    // Poll position for smooth seek bar (every 250ms)
    LaunchedEffect(player) {
        while (true) {
            if (!isSeeking) currentPosition = player.currentPosition
            delay(250)
        }
    }

    val progress = if (duration > 0) currentPosition.toFloat() / duration.toFloat() else 0f

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.8f))
                    )
                )
                // Clear the navigation bar (#50). An 8dp bottom margin put
                // play/pause/mute directly under a 48dp 3-button nav bar.
                //
                // Placed AFTER .background on purpose: the gradient is sized
                // before this inset, so it keeps painting behind the nav bar
                // instead of cutting off in a hard line above it. Only the
                // controls move up. Same ordering as ViewerEditPanel /
                // ViewerTagPanel / ViewerInfoPanel.
                .navigationBarsPadding()
                // Consume taps within the controls area so they don't toggle visibility
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { /* no-op */ }
                .padding(horizontal = 16.dp)
                .padding(top = 32.dp, bottom = 8.dp)
        ) {
            // Seek bar
            Slider(
                value = if (isSeeking) seekFraction else progress,
                onValueChange = {
                    isSeeking = true
                    seekFraction = it
                },
                onValueChangeFinished = {
                    player.seekTo((seekFraction * duration).toLong())
                    isSeeking = false
                },
                colors = SliderDefaults.colors(
                    thumbColor = Color.White,
                    activeTrackColor = Violet.v500,
                    inactiveTrackColor = Color.White.copy(alpha = 0.2f)
                ),
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Play / Pause
                IconButton(onClick = {
                    if (player.isPlaying) player.pause() else player.play()
                }) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }

                // Time
                Text(
                    text = "${formatPlayerTime(currentPosition)} / ${formatPlayerTime(duration)}",
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )

                Spacer(Modifier.weight(1f))

                // Quality picker (#49) — drawn only when there is a genuine
                // choice. A one-entry menu implies a choice the user does not
                // have, and one quality is the normal case for the great
                // majority of the library.
                if (renditions.size >= 2) {
                    var menuOpen by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(
                                imageVector = Icons.Filled.Settings,
                                contentDescription = "Video quality",
                                tint = Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false }
                        ) {
                            renditions.forEach { r ->
                                // Null selection means the source rung is
                                // playing, so the tick belongs on the source
                                // entry — not on nothing.
                                val isSelected = if (selectedRendition == null) r.isSource
                                else r.shortEdge == selectedRendition.shortEdge
                                DropdownMenuItem(
                                    text = { Text(formatRenditionLabel(r)) },
                                    onClick = {
                                        menuOpen = false
                                        onSelectRendition(r)
                                    },
                                    trailingIcon = {
                                        if (isSelected) {
                                            Icon(
                                                imageVector = Icons.Filled.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                // Mute / unmute
                IconButton(onClick = {
                    if (player.volume == 0f) { player.volume = 1f; isMuted = false }
                    else { player.volume = 0f; isMuted = true }
                }) {
                    Icon(
                        imageVector = if (isMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                        contentDescription = if (isMuted) "Unmute" else "Mute",
                        tint = Color.White.copy(alpha = 0.7f),
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
    }
}

private fun formatPlayerTime(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

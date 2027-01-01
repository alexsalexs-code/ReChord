package com.music.bitchord.ui.player

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.util.Rational
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.lifecycleScope
import coil3.compose.AsyncImage
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Picture-in-picture for a playing music video, YouTube-Premium style:
 * leaving the app with a video on screen shrinks it into the floating
 * window instead of stopping the picture, and locking the phone keeps the
 * song (the playback service already does that) and the video stream going
 * in the background, so unlocking lands back on a picture that never fell
 * behind. The picture only streams in the background after PiP or a lock
 * with a video showing — leaving the app any other way keeps the old
 * data-saving behaviour.
 */
object PipController {

    private val _inPip = MutableStateFlow(false)
    val inPip: StateFlow<Boolean> = _inPip.asStateFlow()

    private var bindJob: Job? = null
    private var leaveHintAt: Long = 0L
    private var syncJob: Job? = null

    /** Bounds of the video itself in the window, for the shrink animation. */
    private val _videoBounds = MutableStateFlow<Rect?>(null)

    fun reportVideoBounds(rect: Rect) {
        if (!rect.isEmpty && _videoBounds.value != rect) _videoBounds.value = Rect(rect)
    }

    /** A picture is on screen, playing or paused: leaving must shrink it. */
    private fun videoShowing(): Boolean = MusicVideoEngine.shownVideoId.value != null

    private fun params(
        autoEnter: Boolean,
        withHint: Boolean = true,
    ): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        // MIUI's shrink animation wants to know where the picture sits;
        // without a source rect some builds drop the transition entirely.
        // The hint must be the video's own rectangle, not the whole window:
        // with the full decor view MIUI shrinks a crop of the player screen
        // into the thumbnail instead of the picture alone. It must also be
        // 16:9 like the PiP window: the full player's video box is not, and
        // a hint whose aspect disagrees with the window makes MIUI shrink
        // the wrong crop on a straight exit from the expanded player.
        if (withHint) {
            val bounds = _videoBounds.value?.takeIf { !it.isEmpty }
            bounds?.let { builder.setSourceRectHint(sixteenNineInside(it)) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    /** The largest centred 16:9 rectangle inside [bounds]. */
    private fun sixteenNineInside(bounds: Rect): Rect {
        val width = bounds.width()
        val height = bounds.height()
        return if (width * 9 > height * 16) {
            val w = height * 16 / 9
            val left = bounds.left + (width - w) / 2
            Rect(left, bounds.top, left + w, bounds.bottom)
        } else {
            val h = width * 9 / 16
            val top = bounds.top + (height - h) / 2
            Rect(bounds.left, top, bounds.right, top + h)
        }
    }

    /**
     * Ask for PiP now. If the hinted enter is refused, ask again without a
     * source rect — a thumbnail without the shrink animation beats none.
     */
    private fun enter(activity: Activity) {
        val entered = runCatching {
            activity.enterPictureInPictureMode(params(autoEnter = true))
        }.getOrDefault(false)
        if (!entered && !activity.isInPictureInPictureMode) {
            runCatching {
                activity.enterPictureInPictureMode(
                    params(autoEnter = true, withHint = false),
                )
            }
        }
        scheduleSync(activity)
    }

    /**
     * MIUI does not always deliver onPictureInPictureModeChanged, and the
     * one sync at pause can run before isInPictureInPictureMode flips true
     * on a system auto-enter. Then the thumbnail shows the player screen
     * cropped instead of the video alone, because the PiP-only content
     * never mounts — leaving after collapsing the player first happened to
     * get the callback, leaving straight from it did not. Re-read the
     * activity a few times over the transition so the content follows the
     * window either way.
     */
    private fun scheduleSync(activity: Activity) {
        val owner = activity as? androidx.activity.ComponentActivity ?: return
        syncJob?.cancel()
        syncJob = owner.lifecycleScope.launch {
            for (wait in longArrayOf(150L, 350L, 700L, 1_200L, 2_000L)) {
                delay(wait)
                sync(activity)
                if (_inPip.value) break
            }
        }
    }

    private fun supported(activity: Activity): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /**
     * Android 12+ (and MIUI's gesture navigation especially) only auto-enters
     * PiP on swipe-home when the params were handed over BEFORE the gesture,
     * with auto-enter already on. Setting them in onUserLeaveHint is too
     * late there — the window just closes and no thumbnail appears — so keep
     * them current from the moment a picture shows, and turn auto-enter off
     * again when none does.
     */
    fun bind(activity: androidx.activity.ComponentActivity) {
        if (!supported(activity)) return
        bindJob?.cancel()
        bindJob = activity.lifecycleScope.launch {
            combine(
                MusicVideoEngine.shownVideoId,
                MusicVideoEngine.playing,
                _videoBounds,
            ) { shown, _, _ -> shown != null }
                .collect { showing ->
                    if (!activity.isInPictureInPictureMode) {
                        runCatching { activity.setPictureInPictureParams(params(showing)) }
                    }
                }
        }
    }

    /** The user is leaving (Home, Recents): shrink a showing video into PiP. */
    fun onUserLeaveHint(activity: Activity) {
        if (!supported(activity)) return
        if (!videoShowing() || activity.isInPictureInPictureMode) return
        leaveHintAt = System.currentTimeMillis()
        enter(activity)
    }

    fun onPipModeChanged(inPip: Boolean) {
        _inPip.value = inPip
        if (inPip) MusicVideoEngine.keepPictureInBackground = true
    }

    /** MIUI does not always deliver the mode callback; trust the activity. */
    fun sync(activity: Activity) {
        if (supported(activity)) onPipModeChanged(activity.isInPictureInPictureMode)
    }

    /**
     * Screen locked with a video showing: keep the picture streaming behind
     * the lock. Also the second chance for PiP: MIUI sometimes swallows the
     * enter call from onUserLeaveHint, so if that hint just fired and we are
     * still not in PiP while pausing, ask once more before the window goes.
     * Either way, re-sync over the transition (see scheduleSync): a system
     * auto-enter can land after this pause, with no callback.
     */
    fun onActivityPause(activity: Activity) {
        MusicVideoEngine.appInForeground = false
        val power = activity.getSystemService(PowerManager::class.java)
        if (power?.isInteractive == false) {
            if (videoShowing()) MusicVideoEngine.keepPictureInBackground = true
            return
        }
        if (!videoShowing()) return
        scheduleSync(activity)
        val justLeft = System.currentTimeMillis() - leaveHintAt < 1_500L
        if (justLeft && supported(activity) &&
            !activity.isInPictureInPictureMode && !activity.isFinishing &&
            !activity.isChangingConfigurations
        ) {
            leaveHintAt = 0L
            enter(activity)
        }
    }

    fun onActivityResume() {
        MusicVideoEngine.appInForeground = true
        if (!_inPip.value) MusicVideoEngine.keepPictureInBackground = false
    }
}

/** The PiP window's whole content: the video, edge to edge, nothing else. */
@Composable
fun PipOverlay() {
    // Plain collectAsState, not lifecycle-bound: in PiP the activity is
    // paused, and a lifecycle-bound collector can miss the mode change and
    // leave the player screen showing in the thumbnail.
    val inPip by PipController.inPip.collectAsState()
    if (!inPip) return
    val videoId by MusicVideoEngine.shownVideoId.collectAsState()
    val song by MusicVideoEngine.currentSong.collectAsState()
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val id = videoId
        if (id != null) {
            // A fresh surface per video, so a track change can never leave
            // the previous song's frame frozen in the thumbnail.
            key(id) {
                AndroidMusicVideo(
                    videoId = id,
                    fit = true,
                    onRenderedChanged = {},
                    modifier = Modifier.fillMaxSize(),
                    priority = 10,
                )
            }
        } else {
            // No picture for this track (yet, or at all): its own cover,
            // keyed by track so it changes with the song.
            song?.let { current ->
                key(current.videoId) {
                    AsyncImage(
                        model = current.thumbnailUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

/**
 * In PiP only the video shows, like JW Library: the app UI stays composed
 * (so returning is seamless) but invisible under the PiP surface.
 */
@Composable
fun PipAwareContent(content: @Composable () -> Unit) {
    val inPip by PipController.inPip.collectAsState()
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (inPip) 0f else 1f }) { content() }
    PipOverlay()
}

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

    /** Bounds of the video itself in the window, for the shrink animation. */
    private val _videoBounds = MutableStateFlow<Rect?>(null)

    fun reportVideoBounds(rect: Rect) {
        if (!rect.isEmpty && _videoBounds.value != rect) _videoBounds.value = Rect(rect)
    }

    /** A picture is on screen, playing or paused: leaving must shrink it. */
    private fun videoShowing(): Boolean = MusicVideoEngine.shownVideoId.value != null

    private fun params(activity: Activity, autoEnter: Boolean): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        // MIUI's shrink animation wants to know where the picture sits;
        // without a source rect some builds drop the transition entirely.
        // The hint must be the video's own rectangle, not the whole window:
        // with the full decor view MIUI shrinks a crop of the player screen
        // into the thumbnail instead of the picture alone.
        val hint = _videoBounds.value?.takeIf { !it.isEmpty } ?: runCatching {
            Rect().also { activity.window.decorView.getGlobalVisibleRect(it) }
        }.getOrNull()?.takeIf { !it.isEmpty }
        hint?.let { builder.setSourceRectHint(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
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
                        runCatching { activity.setPictureInPictureParams(params(activity, showing)) }
                    }
                }
        }
    }

    /** The user is leaving (Home, Recents): shrink a showing video into PiP. */
    fun onUserLeaveHint(activity: Activity) {
        if (!supported(activity)) return
        if (!videoShowing() || activity.isInPictureInPictureMode) return
        leaveHintAt = System.currentTimeMillis()
        runCatching { activity.enterPictureInPictureMode(params(activity, autoEnter = true)) }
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
     */
    fun onActivityPause(activity: Activity) {
        val power = activity.getSystemService(PowerManager::class.java)
        if (power?.isInteractive == false && videoShowing()) {
            MusicVideoEngine.keepPictureInBackground = true
            return
        }
        val justLeft = System.currentTimeMillis() - leaveHintAt < 1_500L
        if (justLeft && supported(activity) && videoShowing() &&
            !activity.isInPictureInPictureMode && !activity.isFinishing &&
            !activity.isChangingConfigurations
        ) {
            leaveHintAt = 0L
            runCatching { activity.enterPictureInPictureMode(params(activity, autoEnter = true)) }
        }
    }

    fun onActivityResume() {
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

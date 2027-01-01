package com.music.bitchord.ui.player

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.graphics.Rect
import android.util.Rational
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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

    /** A picture is on screen, playing or paused: leaving must shrink it. */
    private fun videoShowing(): Boolean = MusicVideoEngine.shownVideoId.value != null

    private fun params(activity: Activity, autoEnter: Boolean): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        // MIUI's shrink animation wants to know where the picture sits;
        // without a source rect some builds drop the transition entirely.
        runCatching {
            val rect = Rect()
            activity.window.decorView.getGlobalVisibleRect(rect)
            if (!rect.isEmpty) builder.setSourceRectHint(rect)
        }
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
            combine(MusicVideoEngine.shownVideoId, MusicVideoEngine.playing) { shown, _ -> shown != null }
                .distinctUntilChanged()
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
    val inPip by PipController.inPip.collectAsStateWithLifecycle()
    if (!inPip) return
    val videoId by MusicVideoEngine.shownVideoId.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        videoId?.let { id ->
            AndroidMusicVideo(
                videoId = id,
                fit = true,
                onRenderedChanged = {},
                modifier = Modifier.fillMaxSize(),
                priority = 10,
            )
        }
    }
}

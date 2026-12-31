package com.music.bitchord.ui.player

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.util.Rational
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

    private fun videoShowing(): Boolean =
        MusicVideoEngine.shownVideoId.value != null && MusicVideoEngine.playing.value

    /** The user is leaving (Home, Recents): shrink a playing video into PiP. */
    fun onUserLeaveHint(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        if (!videoShowing() || activity.isInPictureInPictureMode) return
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setAutoEnterEnabled(true)
                    setSeamlessResizeEnabled(true)
                }
            }
            .build()
        runCatching { activity.enterPictureInPictureMode(params) }
    }

    fun onPipModeChanged(inPip: Boolean) {
        _inPip.value = inPip
        if (inPip) MusicVideoEngine.keepPictureInBackground = true
    }

    /** Screen locked with a video showing: keep the picture streaming behind the lock. */
    fun onActivityPause(activity: Activity) {
        val power = activity.getSystemService(PowerManager::class.java)
        if (power?.isInteractive == false && videoShowing()) {
            MusicVideoEngine.keepPictureInBackground = true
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

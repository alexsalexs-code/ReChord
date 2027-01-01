package com.music.bitchord.ui.components

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.music.bitchord.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps a playlist import running at full speed after its dialog closes.
 *
 * The import itself lives in [PlaylistImportJob]; without a foreground
 * service Android (MIUI especially) throttles the process the moment the
 * user leaves the import screen, and a 1,400-track match that was moving
 * briskly crawls. This service only holds the process in the foreground
 * and reflects progress into a notification; it stops itself as soon as
 * the job is no longer running. Playback still wins over matching via
 * PlaybackPriority, so foreground import never starves the video picture.
 */
class PlaylistImportService : Service() {

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        scope.launch {
            PlaylistImportJob.state.collect { state ->
                when (state) {
                    is PlaylistImportJob.State.Running -> postNotification(state)
                    else -> {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
                // Progress arrives per matched track; coalesce shade updates.
                delay(PROGRESS_REFRESH_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Promote immediately: a foreground service that never promotes
        // takes the app down with it.
        promote(PlaylistImportJob.state.value as? PlaylistImportJob.State.Running)
        if (intent?.action == ACTION_CANCEL) {
            PlaylistImportJob.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (PlaylistImportJob.state.value !is PlaylistImportJob.State.Running) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun promote(state: PlaylistImportJob.State.Running?) {
        val notification = buildNotification(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun postNotification(state: PlaylistImportJob.State.Running) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(state)) }
    }

    private fun buildNotification(state: PlaylistImportJob.State.Running?): Notification {
        val done = state?.done ?: 0
        val total = state?.total ?: 0
        val text = if (total > 0) {
            getString(R.string.spotify_import_matching, done, total)
        } else {
            getString(R.string.playlist_link_fetching)
        }
        val cancel = PendingIntent.getService(
            this,
            0,
            Intent(this, PlaylistImportService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(getString(R.string.spotify_import_title))
            .setContentText(text)
            .setProgress(total.coerceAtLeast(0), done.coerceAtMost(total.coerceAtLeast(0)), total <= 0)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, getString(android.R.string.cancel), cancel)
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.spotify_import_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            },
        )
    }

    companion object {
        private const val CHANNEL_ID = "playlist_import"
        private const val NOTIFICATION_ID = 0x8176
        private const val ACTION_CANCEL = "com.music.bitchord.import.CANCEL"
        private const val PROGRESS_REFRESH_MS = 500L

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, PlaylistImportService::class.java),
                )
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, PlaylistImportService::class.java)) }
        }
    }
}

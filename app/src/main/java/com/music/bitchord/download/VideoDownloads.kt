package com.music.bitchord.download

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.innertube.InnerTubeXResolver
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.model.Song
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * The music video that rides along with a downloaded song, so offline mode
 * still has a picture to minimize into PiP and to keep going behind the lock
 * screen. Stored privately next to the app's other downloads; a catalogue
 * track whose "video" is its cover held still is skipped, as in the player.
 */
object VideoDownloads {

    private const val TAG = "VideoDownloads"
    private const val MAX_HEIGHT = 720
    private const val MIN_ASPECT = 1.2f

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = HashSet<String>()

    private fun dir(context: Context): File =
        File(context.filesDir, "video-downloads").apply { mkdirs() }

    fun file(context: Context, videoId: String): File =
        File(dir(context), videoId.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".mp4")

    fun has(context: Context, videoId: String): Boolean =
        videoId.isNotBlank() && file(context, videoId).let { it.isFile && it.length() > 0L }

    /** Width to height of a downloaded picture, for the player's aspect math. */
    fun dimensions(file: File): Pair<Int, Int> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            width to height
        } catch (_: Exception) {
            0 to 0
        } finally {
            runCatching { retriever.release() }
        }
    }

    const val LOCAL_PROFILE = "local-download"

    /** A downloaded picture as a playable stream, or null when none is on disk. */
    fun localStream(context: Context?, videoId: String): InnerTubeXResolver.VideoStream? {
        val app = context ?: return null
        if (!has(app, videoId)) return null
        val file = file(app, videoId)
        val (width, height) = dimensions(file)
        return InnerTubeXResolver.VideoStream(
            videoId = videoId,
            url = android.net.Uri.fromFile(file).toString(),
            width = width,
            height = height,
            mimeType = "video/mp4",
            headers = emptyMap(),
            heights = listOf(height).filter { it > 0 },
            profileId = LOCAL_PROFILE,
        )
    }

    /** Disk for a downloaded picture, the network (with its headers) otherwise. */
    @UnstableApi
    fun dataSourceFactory(
        context: Context?,
        stream: InnerTubeXResolver.VideoStream,
    ): DataSource.Factory = if (stream.profileId == LOCAL_PROFILE && context != null) {
        DefaultDataSource.Factory(context, OkHttpDataSource.Factory(Http.client))
    } else {
        OkHttpDataSource.Factory(Http.client).setDefaultRequestProperties(stream.headers)
    }

    /** Queue the picture for each song being downloaded; failures stay silent. */
    fun enqueue(context: Context, songs: List<Song>) {
        val app = context.applicationContext
        for (song in songs) {
            val id = song.videoId
            if (id.isBlank() || song.localUri != null || has(app, id)) continue
            synchronized(inFlight) { if (!inFlight.add(id)) continue }
            scope.launch {
                try {
                    download(app, id)
                } catch (e: Exception) {
                    TrackLog.w(TAG, "video download failed: ${e.message}", about = id)
                } finally {
                    synchronized(inFlight) { inFlight.remove(id) }
                }
            }
        }
    }

    private suspend fun download(context: Context, videoId: String) {
        val stream = withContext(Dispatchers.IO) {
            runCatching {
                InnerTubeXResolver.extractVideo(
                    videoId = videoId,
                    maxHeight = MAX_HEIGHT,
                    skipClients = emptySet(),
                    ageRestricted = false,
                    allowHls = false,
                )
            }.getOrNull() ?: StreamResolver.extractVideoFallback(videoId, MAX_HEIGHT)
        } ?: return
        if (stream.aspect < MIN_ASPECT) return
        if (InnerTubeXResolver.isHlsStream(stream.url, stream.mimeType)) return
        val target = file(context, videoId)
        val part = File(target.parentFile, target.name + ".part")
        val request = Request.Builder().url(stream.url).apply {
            stream.headers.forEach { (name, value) -> header(name, value) }
        }.build()
        Http.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return
            val body = response.body ?: return
            part.outputStream().use { out -> body.byteStream().copyTo(out) }
        }
        if (part.length() > 0L) {
            target.delete()
            part.renameTo(target)
            TrackLog.d(TAG, "video downloaded (${target.length()} bytes)", about = videoId)
        } else {
            part.delete()
        }
    }
}

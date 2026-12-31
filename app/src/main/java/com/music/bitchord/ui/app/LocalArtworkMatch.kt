package com.music.bitchord.ui.app

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.music.bitchord.data.ArtworkSearchRepository
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A local file's original album cover, found online by album and artist
 * (title and artist when the file names no album) and remembered per track,
 * so the player shows the real cover instead of whatever the file carried.
 * Online only: in local-only mode the file's own artwork stands.
 */
@Composable
internal fun rememberMatchedLocalArtwork(song: Song, localOnly: Boolean): String? {
    val context = LocalContext.current
    var matched by remember(song.videoId) { mutableStateOf<String?>(null) }
    LaunchedEffect(song.videoId, localOnly) {
        if (localOnly || song.localUri == null) {
            matched = null
            return@LaunchedEffect
        }
        val prefs = context.getSharedPreferences("local_artwork_match", Context.MODE_PRIVATE)
        prefs.getString(song.videoId, null)?.let {
            matched = it
            return@LaunchedEffect
        }
        val query = listOfNotNull(song.albumName?.takeIf { it.isNotBlank() } ?: song.title, song.artist)
            .joinToString(" ")
            .trim()
        if (query.isBlank()) return@LaunchedEffect
        val found = withContext(Dispatchers.IO) {
            runCatching {
                ArtworkSearchRepository.search(query, albumMode = song.albumName != null)
                    .firstOrNull()?.fullUrl
            }.getOrNull()
        }
        if (found != null) {
            prefs.edit().putString(song.videoId, found).apply()
            matched = found
        }
    }
    return matched
}

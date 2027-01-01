package com.music.bitchord.ui.components

import android.content.Context
import com.music.bitchord.data.LocalLibraryIndex
import com.music.bitchord.data.spotify.LocalPlaylistStore
import com.music.bitchord.data.spotify.PlaylistLinkImporter
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * A playlist import that keeps matching songs after its dialog closes, so a
 * 1,400-track playlist never locks the user out of the rest of the app.
 * Reopening the import dialog picks the running job (or its finished
 * preview) back up exactly where it is.
 */
object PlaylistImportJob {

    sealed interface State {
        data object Idle : State
        data class Running(val link: String, val done: Int, val total: Int) : State
        data class Done(val link: String, val preview: PlaylistLinkImporter.Preview) : State
        data class Failed(val link: String, val message: String) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    fun start(context: Context, link: String, language: String?) {
        job?.cancel()
        _state.value = State.Running(link, 0, 0)
        PlaylistImportService.start(context)
        val highestDone = AtomicInteger(0)
        job = scope.launch {
            try {
                val result = PlaylistLinkImporter.load(
                    link,
                    language,
                    knownSongsFor = { sourceKey, title ->
                        LocalPlaylistStore.findImported(sourceKey, title)?.songs.orEmpty()
                    },
                    localSongs = LocalLibraryIndex.songs.value,
                ) { done, total ->
                    val prev = highestDone.getAndAccumulate(done, ::maxOf)
                    if (done > prev) _state.value = State.Running(link, done, total)
                }
                _state.value = if (result.songs.isEmpty()) {
                    State.Failed(link, "")
                } else {
                    State.Done(link, result)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = State.Failed(link, e.message.orEmpty())
            }
        }
    }

    fun retryMissed(context: Context, language: String?) {
        val current = (_state.value as? State.Done) ?: return
        if (current.preview.missed.isEmpty()) return
        val link = current.link
        val highestDone = AtomicInteger(0)
        _state.value = State.Running(link, 0, current.preview.missed.size)
        PlaylistImportService.start(context)
        job = scope.launch {
            try {
                val (rescued, stillMissed) = PlaylistLinkImporter.retryMissed(
                    missed = current.preview.missed,
                    language = language,
                ) { done, total ->
                    val prev = highestDone.getAndAccumulate(done, ::maxOf)
                    if (done > prev) _state.value = State.Running(link, done, total)
                }
                val merged = (current.preview.songs + rescued).distinctBy { it.videoId }
                _state.value = State.Done(
                    link,
                    current.preview.copy(
                        songs = merged,
                        missed = stillMissed,
                        newlyMatched = current.preview.newlyMatched + (merged.size - current.preview.songs.size),
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = State.Failed(link, e.message.orEmpty())
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        _state.value = State.Idle
    }

    fun clear() {
        job = null
        _state.value = State.Idle
    }
}

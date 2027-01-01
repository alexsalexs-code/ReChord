package com.music.bitchord.data

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * Playback wins over background playlist matching.
 *
 * Importing a 1,400-track playlist runs eight matching cascades at once, each
 * firing sequential Innertube searches through the same HTTP transport and
 * JSON parse permits the player needs. On a modest phone that starved the
 * audio/video switch: tapping Video while an import ran left the play button
 * spinning and the picture never arrived, even for songs with an official
 * video. While a [withPriority] block is active (resolving/showing the video
 * picture), import matching waits between its searches instead of competing;
 * the search already in flight finishes, then matching resumes on its own
 * when the picture is up. The wait is capped so a stuck priority block can
 * never wedge an import forever.
 */
object PlaybackPriority {

    private val active = AtomicInteger(0)

    val isActive: Boolean get() = active.get() > 0

    /** Runs [block] as foreground playback work imports must yield to. */
    suspend fun <T> withPriority(block: suspend () -> T): T {
        val lease = acquire()
        try {
            return block()
        } finally {
            lease.close()
        }
    }

    /**
     * Holds priority across callbacks (e.g. until a video's first frame
     * renders, which no single suspend block spans). Close exactly once;
     * closing twice is a no-op.
     */
    fun acquire(): Lease {
        active.incrementAndGet()
        return Lease()
    }

    class Lease internal constructor() {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        fun close() {
            if (closed.compareAndSet(false, true)) active.decrementAndGet()
        }
    }

    /**
     * Background work calls this before each network search: waits while
     * playback priority is held, up to [maxWaitMs], then proceeds anyway.
     */
    suspend fun awaitClear(maxWaitMs: Long = MAX_WAIT_MS) {
        if (!isActive) return
        var waited = 0L
        while (isActive && waited < maxWaitMs) {
            currentCoroutineContext().ensureActive()
            delay(POLL_MS)
            waited += POLL_MS
        }
    }

    private const val POLL_MS = 150L
    private const val MAX_WAIT_MS = 90_000L
}

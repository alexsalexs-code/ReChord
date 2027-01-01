package com.music.bitchord.data

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPriorityTest {

    @Test
    fun `background work waits while playback priority is held`() = runBlocking {
        val order = mutableListOf<String>()
        val playback = async {
            PlaybackPriority.withPriority {
                delay(300)
                order += "video"
            }
        }
        delay(50)
        assertTrue(PlaybackPriority.isActive)
        val background = async {
            PlaybackPriority.awaitClear()
            order += "import"
        }
        withTimeout(5_000) {
            playback.await()
            background.await()
        }
        assertEquals(listOf("video", "import"), order)
        assertFalse(PlaybackPriority.isActive)
    }

    @Test
    fun `awaitClear proceeds after its cap even if priority is stuck`() = runBlocking {
        val stuck = async {
            PlaybackPriority.withPriority { delay(10_000) }
        }
        delay(50)
        withTimeout(5_000) { PlaybackPriority.awaitClear(maxWaitMs = 300) }
        stuck.cancel()
    }
}

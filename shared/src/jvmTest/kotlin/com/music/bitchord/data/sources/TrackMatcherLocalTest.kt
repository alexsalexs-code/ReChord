package com.music.bitchord.data.sources

import com.music.bitchord.data.model.Song
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrackMatcherLocalTest {

    private fun local(title: String, artist: String, duration: String? = null) = Song(
        videoId = "local:1",
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = duration,
        localUri = "content://media/external/audio/media/1",
    )

    @Test
    fun localFileWithPackagingTagsMatchesStreamingTrack() {
        assertTrue(
            TrackMatcher.matchesLocal(
                local("Blinding Lights (Official Audio)", "The Weeknd", "3:22"),
                TrackMatcher.Target("Blinding Lights", "The Weeknd", 202),
            ),
        )
        assertTrue(
            TrackMatcher.matchesLocal(
                local("Save Your Tears", "The Weeknd", null),
                TrackMatcher.Target("Save Your Tears", "The Weeknd", 215),
            ),
        )
    }

    @Test
    fun localDifferentTakeOrSongDoesNotMatch() {
        assertFalse(
            TrackMatcher.matchesLocal(
                local("Blinding Lights (Live)", "The Weeknd", "3:22"),
                TrackMatcher.Target("Blinding Lights", "The Weeknd", 202),
            ),
        )
        assertFalse(
            TrackMatcher.matchesLocal(
                local("Levitating", "Dua Lipa", "3:23"),
                TrackMatcher.Target("Blinding Lights", "The Weeknd", 202),
            ),
        )
    }
}

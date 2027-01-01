package com.music.bitchord.data.spotify

import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SpotifyImporterMatchTest {

    private fun testSong(
        videoId: String,
        title: String,
        artist: String,
        durationText: String,
    ) = Song(
        videoId = videoId,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        durationText = durationText,
        fromAutoplay = false,
    )

    @Test
    fun `primary songs match exits after single search call`() = runBlocking {
        val track = SpotifyTrack(
            id = "sp1",
            title = "Blinding Lights",
            artist = "The Weeknd",
            album = "After Hours",
            durationMs = 200_000,
            imageUrl = null,
        )
        val expected = testSong("yt1", "Blinding Lights", "The Weeknd", "3:20")
        val calls = mutableListOf<Pair<String, SearchFilter>>()
        val result = SpotifyImporter.matchTrackWith(track) { query, filter ->
            calls += query to filter
            Result.success(listOf(SearchResult.Track(expected)))
        }
        assertEquals(expected, result)
        assertEquals(1, calls.size)
        assertEquals(SearchFilter.SONGS, calls.first().second)
    }

    @Test
    fun `falls back to secondary artist when primary query misses`() = runBlocking {
        val track = SpotifyTrack(
            id = "sp2",
            title = "Jhak Maar Ke",
            artist = "Neeraj Shridhar, Harshdeep Kaur",
            album = "Desi Boyz",
            durationMs = 233_000,
            imageUrl = null,
        )
        val expected = testSong("yt2", "Jhak Maar Ke", "Harshdeep Kaur", "3:53")
        val queries = mutableListOf<String>()
        val result = SpotifyImporter.matchTrackWith(track) { query, filter ->
            queries += "$filter:$query"
            if (filter == SearchFilter.SONGS && query.contains("Harshdeep Kaur", ignoreCase = true)) {
                Result.success(listOf(SearchResult.Track(expected)))
            } else {
                Result.success(emptyList())
            }
        }
        assertEquals(expected, result)
        assertTrue(queries.any { it.contains("Harshdeep Kaur", ignoreCase = true) })
    }

    @Test
    fun `falls back to ALL search filter when SONGS and VIDEOS miss`() = runBlocking {
        val track = SpotifyTrack(
            id = "sp3",
            title = "Nightcall",
            artist = "Kavinsky",
            album = "OutRun",
            durationMs = 258_000,
            imageUrl = null,
        )
        val expected = testSong("yt3", "Nightcall", "Kavinsky", "4:18")
        val result = SpotifyImporter.matchTrackWith(track) { _, filter ->
            if (filter == SearchFilter.ALL) {
                Result.success(listOf(SearchResult.Track(expected)))
            } else {
                Result.success(emptyList())
            }
        }
        assertEquals(expected, result)
    }

    @Test
    fun `fallback still rejects karaoke and remix false positives`() = runBlocking {
        val track = SpotifyTrack(
            id = "sp4",
            title = "Blinding Lights",
            artist = "The Weeknd",
            album = null,
            durationMs = 200_000,
            imageUrl = null,
        )
        val karaoke = testSong("yt-k", "Blinding Lights (Karaoke Version)", "The Weeknd", "3:20")
        val result = SpotifyImporter.matchTrackWith(track) { _, _ ->
            Result.success(listOf(SearchResult.Track(karaoke)))
        }
        assertNull(result)
    }

    @Test
    fun `one failed search does not abort the cascade`() = runBlocking {
        val track = SpotifyTrack(
            id = "sp6",
            title = "El Perdedor",
            artist = "Enrique Iglesias, Marco Antonio Solís",
            album = null,
            durationMs = 261_000,
            imageUrl = null,
        )
        val expected = testSong("yt6", "El Perdedor", "Enrique Iglesias", "4:21")
        var calls = 0
        val result = SpotifyImporter.matchTrackWith(track) { _, filter ->
            calls++
            if (calls == 1) {
                Result.failure(IOException("rate limited"))
            } else if (filter == SearchFilter.VIDEOS) {
                Result.success(listOf(SearchResult.Track(expected)))
            } else {
                Result.success(emptyList())
            }
        }
        assertEquals(expected, result)
    }

    @Test
    fun `close official row rescues runtime drift strict matching refuses`() = runBlocking {
        val track = SpotifyTrack(
            id = "sp7",
            title = "Como Mirarte",
            artist = "Sebastian Yatra",
            album = "Mantra",
            durationMs = 200_000,
            imageUrl = null,
        )
        // Label credit and 45s of intro: strict matching refuses the
        // disagreeing credit, the album corroborates the rescue.
        val expected = Song(
            videoId = "yt7",
            title = "Como Mirarte",
            artist = "Universal Music Latin",
            thumbnailUrl = null,
            durationText = "4:05",
            albumName = "Mantra",
        )
        val result = SpotifyImporter.matchTrackWith(track) { _, filter ->
            if (filter == SearchFilter.SONGS) {
                Result.success(listOf(SearchResult.Track(expected)))
            } else {
                Result.success(emptyList())
            }
        }
        assertEquals(expected, result)
    }

    @Test
    fun `top result song is a match candidate`() = runBlocking {
        val track = SpotifyTrack(
            id = "sp8",
            title = "Blinding Lights",
            artist = "The Weeknd",
            album = "After Hours",
            durationMs = 200_000,
            imageUrl = null,
        )
        val expected = testSong("yt8", "Blinding Lights", "The Weeknd", "3:20")
        var calls = 0
        val result = SpotifyImporter.matchTrackWith(track) { _, _ ->
            calls++
            Result.success(listOf(SearchResult.TopTrack(expected)))
        }
        assertEquals(expected, result)
        assertEquals(1, calls)
    }

    @Test
    fun `plain youtube video rescues title music catalogue misses`() = runBlocking {
        // Alexs's case: "TMBTLA" by The Weeknd exists only as a video
        // upload; YouTube Music search returns nothing for it.
        val track = SpotifyTrack(
            id = "sp9",
            title = "TMBTLA",
            artist = "The Weeknd",
            album = null,
            durationMs = 130_000,
            imageUrl = null,
        )
        val expected = Song(
            videoId = "yt9",
            title = "The Weeknd - TMBTLA (Official Audio)",
            artist = "The Weeknd",
            thumbnailUrl = null,
            durationText = "2:10",
            isVideo = true,
        )
        var webCalls = 0
        val result = SpotifyImporter.matchTrackWith(
            track,
            webSearch = { webCalls++; Result.success(listOf(expected)) },
        ) { _, _ -> Result.success(emptyList()) }
        assertEquals(expected, result)
        assertTrue(webCalls >= 1)
    }

    @Test
    fun `network failure propagates instead of returning null`() = runBlocking {
        val track = SpotifyTrack(
            id = "sp5",
            title = "Blinding Lights",
            artist = "The Weeknd",
            album = null,
            durationMs = 200_000,
            imageUrl = null,
        )
        var threw = false
        try {
            SpotifyImporter.matchTrackWith(track) { _, _ ->
                Result.failure(IOException("offline"))
            }
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
    }
}

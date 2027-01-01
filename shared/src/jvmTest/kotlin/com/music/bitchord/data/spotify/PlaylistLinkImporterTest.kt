package com.music.bitchord.data.spotify

import com.music.bitchord.data.model.Song
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaylistLinkImporterTest {
    @Test
    fun applePageKeepsOrderAndRepeatedTracksAndFlagsPartialResults() {
        val html = """
            <script id="serialized-server-data">[{"data":{"sections":[
              {"itemKind":"containerDetailHeaderLockup","items":[{"title":"Mix","trackCount":4}]},
              {"itemKind":"trackLockup","items":[
                {"title":"First","subtitleLinks":[{"title":"Artist"}]},
                {"title":"Second","artistName":"Another Artist"},
                {"title":"First","artistName":"Artist"}
              ]}
            ]}}]</script>
        """.trimIndent()
        val (title, tracks, partial) = PlaylistLinkImporter.parseApplePage(html)
        assertEquals("Mix", title)
        assertEquals(listOf("First", "Second", "First"), tracks.map { it.title })
        assertEquals("Artist", tracks.first().artist)
        assertTrue(partial)
    }

    @Test
    fun extractsPlaylistUrlFromSharedTextAndStripsTrailingPunctuation() {
        assertEquals(
            "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
            PlaylistLinkImporter.extractSupportedUrl("Check out this playlist! https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M)."),
        )
        assertEquals(
            "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M",
            PlaylistLinkImporter.extractSupportedUrl("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"),
        )
        assertNull(PlaylistLinkImporter.extractSupportedUrl("no link here"))
    }

    @Test
    fun validatesAppleQobuzAndDeezerUrlsIncludingTrailingSlashes() {
        assertTrue(
            PlaylistLinkImporter.isApplePlaylistUrl(
                "https://music.apple.com/us/playlist/favorites/pl.u-12345/".toHttpUrl(),
            ),
        )
        assertEquals(
            "12345678",
            PlaylistLinkImporter.extractQobuzPlaylistId("https://open.qobuz.com/playlist/12345678/".toHttpUrl()),
        )
        assertEquals(
            "987654",
            PlaylistLinkImporter.extractQobuzPlaylistId("https://play.qobuz.com/playlist/987654".toHttpUrl()),
        )
        assertEquals(
            "908622995",
            PlaylistLinkImporter.extractDeezerPlaylistId("https://www.deezer.com/us/playlist/908622995/".toHttpUrl()),
        )
        assertTrue(PlaylistLinkImporter.isExternalPlaylistLink("https://open.qobuz.com/playlist/12345678"))
        assertTrue(PlaylistLinkImporter.isExternalPlaylistLink("https://dzr.page.link/abc123"))
        assertFalse(PlaylistLinkImporter.isExternalPlaylistLink("https://music.youtube.com/playlist?list=PL123456"))
        assertFalse(PlaylistLinkImporter.isExternalPlaylistLink("https://open.spotify.com/track/1234567890123456789012"))
    }

    @Test
    fun parsesDeezerPlaylistAndFlagsPrivateError() {
        val body = """
            {
              "title": "Road Trip",
              "picture_xl": "https://cdn.deezer.com/cover.jpg",
              "nb_tracks": 2,
              "tracks": {
                "data": [
                  {"id": 111, "title": "Song A", "duration": 215, "isrc": "USABC1234567",
                   "artist": {"name": "Artist A"},
                   "album": {"title": "Album A", "cover_xl": "https://cdn.deezer.com/a.jpg"}},
                  {"title": "Song B", "duration": 180, "artist": {"name": "Artist B"}}
                ],
                "next": "https://api.deezer.com/playlist/1/tracks?index=2"
              }
            }
        """.trimIndent()
        val parsed = PlaylistLinkImporter.parseDeezerPlaylist(body)
        assertEquals("Road Trip", parsed.title)
        assertEquals("https://cdn.deezer.com/cover.jpg", parsed.coverUrl)
        assertEquals(2, parsed.tracks.size)
        assertEquals(215_000L, parsed.tracks[0].durationMs)
        assertEquals("Artist A", parsed.tracks[0].artist)
        assertEquals("111", parsed.tracks[0].sourceTrackId)
        assertEquals("Album A", parsed.tracks[0].album)
        assertEquals("https://cdn.deezer.com/a.jpg", parsed.tracks[0].imageUrl)
        assertEquals("USABC1234567", parsed.tracks[0].isrc)
        assertEquals("https://api.deezer.com/playlist/1/tracks?index=2", parsed.nextUrl)

        val privateBody = """{"error":{"type":"DataException","message":"no data","code":800}}"""
        val err = assertFailsWith<IllegalStateException> {
            PlaylistLinkImporter.parseDeezerPlaylist(privateBody)
        }
        assertTrue(err.message.orEmpty().contains("private", ignoreCase = true))
    }

    @Test
    fun dedupeTracksKeepsFirstOccurrenceBySourceIdAndMetadata() {
        val tracks = listOf(
            SpotifyImportTrack("Song A", "Artist", 200_000, sourceTrackId = "aaa"),
            SpotifyImportTrack("Song B", "Artist", 180_000, sourceTrackId = "bbb"),
            SpotifyImportTrack("Song A", "Artist", 200_000, sourceTrackId = "aaa"),
            SpotifyImportTrack("Song C", "Artist", 190_000),
            SpotifyImportTrack("Song C", "Artist", 190_000),
        )
        assertEquals(
            listOf("Song A", "Song B", "Song C"),
            SpotifyImporter.dedupeTracks(tracks).map { it.title },
        )
    }

    @Test
    fun partitionKnownSkipsTracksAlreadyInExistingCopy() {
        val knownSongs = listOf(
            Song(videoId = "v1", title = "Blinding Lights", artist = "The Weeknd", thumbnailUrl = null, durationText = "3:20"),
            Song(videoId = "v2", title = "Tagged Song", artist = "Someone", thumbnailUrl = null, setVideoId = "sp:xyz"),
        )
        val tracks = listOf(
            SpotifyImportTrack("Blinding Lights", "The Weeknd", 200_000, sourceTrackId = "t1"),
            SpotifyImportTrack("Tagged Song (Remastered)", "Someone", 210_000, sourceTrackId = "xyz"),
            SpotifyImportTrack("Brand New", "New Artist", 180_000, sourceTrackId = "t3"),
            // Same title as a known song but a different artist is not known.
            SpotifyImportTrack("Blinding Lights", "Cover Band", 200_000, sourceTrackId = "t4"),
        )
        val (known, unknown) = PlaylistLinkImporter.partitionKnown(tracks, knownSongs)
        assertEquals(listOf("v1", "v2"), known.map { it.second.videoId })
        assertEquals(listOf("Brand New", "Blinding Lights"), unknown.map { it.title })
        assertEquals("Cover Band", unknown[1].artist)
    }

    @Test
    fun partitionKnownDoesNotResearchStoredPlaceholdersOnReimport() {
        // Alexs's case: 776 stored placeholders + 1 new song in Spotify
        // must search only the new one, not 777.
        val placeholder = PlaylistLinkImporter.placeholderSong(
            SpotifyImportTrack("TMBTLA", "The Weeknd", 130_000, sourceTrackId = "old1"),
        )
        val matched = Song(
            videoId = "v9", title = "Blinding Lights", artist = "The Weeknd",
            thumbnailUrl = null, durationText = "3:20", setVideoId = "sp:old2",
        )
        val tracks = listOf(
            SpotifyImportTrack("TMBTLA", "The Weeknd", 130_000, sourceTrackId = "old1"),
            SpotifyImportTrack("Blinding Lights", "The Weeknd", 200_000, sourceTrackId = "old2"),
            SpotifyImportTrack("Take Me Back To LA", "The Weeknd", 240_000, sourceTrackId = "new1"),
        )
        val (known, unknown) = PlaylistLinkImporter.partitionKnown(tracks, listOf(placeholder, matched))
        assertEquals(listOf("sp-miss:old1", "v9"), known.map { it.second.videoId })
        assertEquals(listOf("Take Me Back To LA"), unknown.map { it.title })
    }

    @Test
    fun placeholderKeepsUnmatchedTrackMetadata() {
        val placeholder = PlaylistLinkImporter.placeholderSong(
            SpotifyImportTrack(
                title = "Lost on You",
                artist = "LP",
                durationMs = 268_000,
                sourceTrackId = "abc123",
                album = "Death Valley",
                imageUrl = "https://img.example/cover.jpg",
            ),
        )
        assertEquals("sp-miss:abc123", placeholder.videoId)
        assertEquals("sp:abc123", placeholder.setVideoId)
        assertEquals("Lost on You", placeholder.title)
        assertEquals("4:28", placeholder.durationText)
        assertEquals("Death Valley", placeholder.albumName)
    }
}

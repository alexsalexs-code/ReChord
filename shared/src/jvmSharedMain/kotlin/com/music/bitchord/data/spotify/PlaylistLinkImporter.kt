package com.music.bitchord.data.spotify

import com.music.bitchord.data.Http
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SPOTIFY_MISSING_PREFIX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.isUnresolvedSpotify
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

object PlaylistLinkImporter {
    data class Preview(
        val title: String,
        val songs: List<Song>,
        val missed: List<SpotifyImportTrack> = emptyList(),
        val partial: Boolean = false,
        val coverUrl: String? = null,
        /** Stable identity of the source playlist ("spotify:<id>"), for updating instead of duplicating. */
        val sourceKey: String? = null,
        /** Distinct tracks the source playlist carries. */
        val totalTracks: Int = songs.size + missed.size,
        /** Tracks already in the user's existing copy, skipped without re-matching. */
        val alreadyKnown: Int = 0,
        /** Songs matched in this pass that the existing copy did not have. */
        val newlyMatched: Int = songs.size,
    )

    data class ExternalPlaylistFetch(
        val title: String,
        val tracks: List<SpotifyImportTrack>,
        val partial: Boolean = false,
        val coverUrl: String? = null,
    )

    /**
     * Installed by the app at startup so `:shared` can fetch Qobuz playlists
     * (public and private) using the app's existing `QobuzClient` + `QobuzAuth`.
     */
    @Volatile
    var qobuzPlaylistFetcher: (suspend (playlistId: String) -> ExternalPlaylistFetch)? = null

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val YOUTUBE_HOSTS = setOf("music.youtube.com", "www.youtube.com", "youtube.com", "m.youtube.com")
    private val QOBUZ_HOSTS = setOf("open.qobuz.com", "play.qobuz.com", "www.qobuz.com", "qobuz.com")
    private val DEEZER_HOSTS = setOf("deezer.com", "www.deezer.com", "m.deezer.com")
    private val DEEZER_SHORT_HOSTS = setOf("dzr.page.link", "deezer.page.link", "link.deezer.com")

    /** Services read from their public page's embedded track list. */
    private val GENERIC_HOSTS = setOf(
        "tidal.com", "www.tidal.com", "listen.tidal.com",
        "music.amazon.com", "music.amazon.es", "music.amazon.com.mx", "music.amazon.co.uk",
        "soundcloud.com", "www.soundcloud.com", "on.soundcloud.com",
        "napster.com", "www.napster.com", "web.napster.com",
        "anghami.com", "www.anghami.com", "play.anghami.com",
        "boomplay.com", "www.boomplay.com",
        "jiosaavn.com", "www.jiosaavn.com",
        "gaana.com", "www.gaana.com",
        "bandcamp.com",
    )

    private fun isGenericPlaylistUrl(url: HttpUrl): Boolean {
        val host = url.host.lowercase()
        if (host in YOUTUBE_HOSTS || host == "youtu.be" || host == "open.spotify.com") return false
        if (host in GENERIC_HOSTS || host.endsWith(".bandcamp.com")) return true
        // Any other service's share link whose path names a playlist or album.
        val path = url.encodedPath.lowercase()
        return "/playlist" in path || "/album" in path || "/sets/" in path
    }

    private val URL_IN_TEXT = Regex("""(?:spotify:playlist:[A-Za-z0-9]{22}|https?://\S+)""", RegexOption.IGNORE_CASE)
    private val TRAILING_PUNCTUATION = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '>', '"', '\'')

    /** Extracts the first playlist URI or HTTP(S) URL from raw pasted or shared text. */
    fun extractSupportedUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val match = URL_IN_TEXT.find(trimmed)?.value ?: return null
        return match.trimEnd(*TRAILING_PUNCTUATION).ifBlank { null }
    }

    /**
     * True when [raw] is a supported third-party playlist link (Spotify, Apple Music,
     * Qobuz, or Deezer) that should route to the playlist import dialog rather than
     * YouTube Music link handling.
     */
    fun isExternalPlaylistLink(raw: String): Boolean {
        val candidate = extractSupportedUrl(raw) ?: return false
        if (SpotifyImporter.extractPlaylistId(candidate) != null) return true
        val url = candidate.toHttpUrlOrNull() ?: return false
        if (!url.isHttps) return false
        val host = url.host.lowercase()
        return isApplePlaylistUrl(url) ||
            extractQobuzPlaylistId(url) != null ||
            extractDeezerPlaylistId(url) != null ||
            host in DEEZER_SHORT_HOSTS ||
            isGenericPlaylistUrl(url)
    }

    /**
     * Loads a playlist link and matches only the tracks the user does not
     * already have. [knownSongsFor] returns the songs of the user's existing
     * copy of this playlist (looked up by source key, then title); tracks
     * already in it are kept as-is and never re-scanned, so re-importing
     * after adding a few songs in Spotify only searches for those few.
     */
    suspend fun load(
        link: String,
        language: String?,
        knownSongsFor: (sourceKey: String?, title: String) -> List<Song> = { _, _ -> emptyList() },
        /** Songs already on the phone: a track found locally is used as-is. */
        localSongs: List<Song> = emptyList(),
        progress: (Int, Int) -> Unit,
    ): Preview {
        val cleaned = extractSupportedUrl(link) ?: link.trim()
        if (extractSupportedUrl(link) == null) {
            // A shared plain-text track list from any local music app.
            val textTracks = GenericPlaylistPage.parseTextList(link)
            require(textTracks.isNotEmpty()) {
                "Enter a playlist link, or paste a track list (one Title - Artist per line)."
            }
            return resolvePreview(
                title = "Imported playlist",
                tracks = textTracks,
                partial = false,
                coverUrl = null,
                sourceKey = null,
                language = language,
                progress = progress,
                knownSongsFor = knownSongsFor,
                localSongs = localSongs,
            )
        }
        val spotify = SpotifyImporter.extractPlaylistId(cleaned)
        if (spotify != null) {
            val fetched = SpotifyImporter.fetchPlaylistTracksDetailed(spotify)
            return resolvePreview(
                title = fetched.title,
                tracks = fetched.tracks,
                partial = fetched.partial,
                coverUrl = fetched.coverUrl,
                sourceKey = "spotify:$spotify",
                language = language,
                progress = progress,
                knownSongsFor = knownSongsFor,
                localSongs = localSongs,
            )
        }

        val url = cleaned.toHttpUrlOrNull()
        require(url != null && url.isHttps) { "Enter a supported HTTPS playlist link." }
        val host = url.host.lowercase()

        if (host in YOUTUBE_HOSTS) {
            val id = url.queryParameter("list")?.takeIf {
                it.matches(Regex("[A-Za-z0-9_-]{2,100}")) && !it.startsWith("RD")
            } ?: error("Enter a YouTube playlist link.")
            val browseId = "VL$id"
            val first = YtMusicRepository.browseSongs(browseId).getOrThrow()
            val songs = first.songs.toMutableList()
            val seen = mutableSetOf<String>()
            var next = first.continuation
            var partial = false
            while (next != null) {
                if (!seen.add(next) || seen.size > 200) {
                    partial = true
                    break
                }
                val page = YtMusicRepository.moreSongs(next).getOrNull()
                if (page == null) {
                    partial = true
                    break
                }
                songs.addAll(page.songs)
                next = page.continuation
            }
            val unique = songs.distinctBy { it.videoId }
            return Preview(
                title = first.header?.title ?: "YouTube Music",
                songs = unique,
                partial = partial,
                coverUrl = first.header?.thumbnailUrl,
                sourceKey = "youtube:$id",
                totalTracks = unique.size,
            )
        }

        val qobuzId = extractQobuzPlaylistId(url)
        if (qobuzId != null) {
            val fetcher = qobuzPlaylistFetcher
                ?: error("Qobuz playlist import is not available in this build.")
            val fetched = fetcher(qobuzId)
            return resolvePreview(
                title = fetched.title,
                tracks = fetched.tracks,
                partial = fetched.partial,
                coverUrl = fetched.coverUrl,
                sourceKey = "qobuz:$qobuzId",
                language = language,
                progress = progress,
                knownSongsFor = knownSongsFor,
                localSongs = localSongs,
            )
        }

        val deezerId = extractDeezerPlaylistId(url)
            ?: if (host in DEEZER_SHORT_HOSTS) resolveDeezerShortLink(url) else null
        if (deezerId != null) {
            val fetched = fetchDeezerPlaylist(deezerId)
            return resolvePreview(
                title = fetched.title,
                tracks = fetched.tracks,
                partial = fetched.partial,
                coverUrl = fetched.coverUrl,
                sourceKey = "deezer:$deezerId",
                language = language,
                progress = progress,
                knownSongsFor = knownSongsFor,
                localSongs = localSongs,
            )
        }

        if (!isApplePlaylistUrl(url)) {
            require(isGenericPlaylistUrl(url)) {
                "Enter a playlist link from Spotify, YouTube Music, Apple Music, Deezer, Qobuz, Tidal, Amazon Music, SoundCloud or another music service."
            }
            val html = withContext(Dispatchers.IO) {
                Http.client.newCall(
                    Request.Builder().url(url)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                        .build(),
                ).execute().use {
                    check(it.isSuccessful) { "Playlist page unavailable (HTTP ${it.code})." }
                    it.body?.string().orEmpty()
                }
            }
            val parsed = GenericPlaylistPage.parse(html, host)
                ?: error("No readable tracks on that page. The playlist may be private.")
            return resolvePreview(
                title = parsed.title,
                tracks = parsed.tracks,
                partial = false,
                coverUrl = parsed.coverUrl,
                sourceKey = "$host:${url.encodedPath}",
                language = language,
                progress = progress,
                knownSongsFor = knownSongsFor,
                localSongs = localSongs,
            )
        }
        val html = withContext(Dispatchers.IO) {
            Http.client.newCall(Request.Builder().url(url).build()).execute().use {
                check(it.isSuccessful) { "Apple Music playlist unavailable (HTTP ${it.code})." }
                it.body?.string().orEmpty()
            }
        }
        val (title, tracks, partial) = parseApplePage(html)
        val appleId = url.pathSegments.filter { it.isNotBlank() }.lastOrNull()
        return resolvePreview(
            title = title,
            tracks = tracks,
            partial = partial,
            coverUrl = null,
            sourceKey = appleId?.let { "apple:$it" },
            language = language,
            progress = progress,
            knownSongsFor = knownSongsFor,
            localSongs = localSongs,
        )
    }

    /**
     * Splits [tracks] into the ones already in [knownSongs] and the rest.
     * A track is known when a stored song carries its source id, or when a
     * stored song with the same searchable title passes the strict matcher
     * for it (title, artist, duration). Each stored song satisfies at most
     * one track.
     */
    internal fun partitionKnown(
        tracks: List<SpotifyImportTrack>,
        knownSongs: List<Song>,
    ): Pair<List<Pair<SpotifyImportTrack, Song>>, List<SpotifyImportTrack>> {
        if (knownSongs.isEmpty()) return Pair(emptyList(), tracks)
        val bySourceId = HashMap<String, Song>()
        val byTitle = HashMap<String, MutableList<Song>>()
        // Resolved songs first so a real match wins over its placeholder.
        for (song in knownSongs.sortedBy { it.isUnresolvedSpotify }) {
            // A stored placeholder is already in the playlist: re-importing
            // must not re-search hundreds of them in bulk (Alexs added one
            // song and got "13 de 777"). Only genuinely new tracks are
            // searched; a placeholder retries when its row is tapped, or
            // via the explicit missed-retry, never as a mass re-import.
            song.setVideoId?.takeIf { it.startsWith("sp:") }?.let { bySourceId.putIfAbsent(it, song) }
            if (song.videoId.startsWith(SPOTIFY_MISSING_PREFIX)) {
                bySourceId.putIfAbsent(
                    "sp:" + song.videoId.removePrefix(SPOTIFY_MISSING_PREFIX), song,
                )
            }
            val key = TrackMatcher.titleQuery(TrackMatcher.targetOf(song)).lowercase()
            if (key.isNotBlank()) byTitle.getOrPut(key) { mutableListOf() }.add(song)
            // Local files are also indexed by title core: their tags carry
            // packaging the streaming title does not, and they must be
            // preferred over an online search for the same recording.
            if (song.localUri != null) {
                val core = TrackMatcher.coreTitleKey(song.title, song.artist)
                if (core.isNotBlank() && core != key) {
                    byTitle.getOrPut(core) { mutableListOf() }.add(song)
                }
            }
        }
        val usedVideoIds = HashSet<String>()
        val known = mutableListOf<Pair<SpotifyImportTrack, Song>>()
        val unknown = mutableListOf<SpotifyImportTrack>()
        for (track in tracks) {
            val byId = track.sourceTrackId?.let { bySourceId["sp:$it"] }
                ?.takeIf { it.videoId !in usedVideoIds }
            val match = byId ?: run {
                val target = TrackMatcher.Target(
                    track.title, track.artist, track.durationMs?.div(1000)?.toInt(), track.album,
                )
                val keys = listOf(
                    TrackMatcher.titleQuery(target).lowercase(),
                    TrackMatcher.coreTitleKey(track.title, track.artist),
                ).distinct()
                val candidates = keys.flatMap { byTitle[it].orEmpty() }.distinctBy { it.videoId }
                // Phone first: a local file that is this recording wins
                // over any stored streaming row, and is never re-searched
                // online.
                candidates.firstOrNull { song ->
                    song.localUri != null && song.videoId !in usedVideoIds &&
                        TrackMatcher.matchesLocal(song, target)
                } ?: candidates.firstOrNull { song ->
                    song.videoId !in usedVideoIds &&
                        TrackMatcher.matches(song, track.title, track.artist, track.durationMs?.div(1000)?.toInt())
                }
            }
            if (match != null) {
                usedVideoIds.add(match.videoId)
                known.add(track to match)
            } else {
                unknown.add(track)
            }
        }
        return Pair(known, unknown)
    }

    /**
     * A track with no YouTube Music match yet, kept in the imported playlist
     * with its Spotify metadata instead of being dropped. The playlist shows
     * every track immediately (all 1,404, not only the matched ones) and a
     * tap on the row retries the match. [SPOTIFY_MISSING_PREFIX] rows are
     * already excluded from playback queues and YouTube Music uploads.
     */
    internal fun placeholderSong(track: SpotifyImportTrack, playlistCoverUrl: String? = null): Song {
        val identity = track.sourceTrackId?.takeIf { it.isNotBlank() }
            ?: Integer.toHexString("${track.title}|${track.artist}".lowercase().hashCode())
        return Song(
            videoId = SPOTIFY_MISSING_PREFIX + identity,
            title = track.title,
            artist = track.artist,
            // Its own cover only: an image shared with the playlist cover
            // is not this track's artwork (every missed row once wore the
            // same stranger's cover); no cover beats a wrong one.
            thumbnailUrl = track.imageUrl?.takeIf { it.isNotBlank() && it != playlistCoverUrl },
            durationText = track.durationMs?.takeIf { it > 0 }?.let { ms ->
                "%d:%02d".format(ms / 60000, ms / 1000 % 60)
            },
            albumName = track.album,
            setVideoId = track.sourceTrackId?.let { "sp:$it" },
        )
    }

    private suspend fun resolvePreview(
        title: String,
        tracks: List<SpotifyImportTrack>,
        partial: Boolean,
        coverUrl: String?,
        sourceKey: String?,
        language: String?,
        progress: (Int, Int) -> Unit,
        knownSongsFor: (sourceKey: String?, title: String) -> List<Song>,
        localSongs: List<Song> = emptyList(),
    ): Preview {
        val distinct = SpotifyImporter.dedupeTracks(tracks)
        // The phone first: a track already downloaded or in local music is
        // added from the device, no streaming match needed.
        val knownSongs = runCatching { knownSongsFor(sourceKey, title) }.getOrDefault(emptyList()) +
            localSongs.filter { it.localUri != null }
        val (known, unknown) = partitionKnown(distinct, knownSongs)
        val resolved = if (unknown.isEmpty()) {
            progress(0, 0)
            emptyList()
        } else {
            SpotifyImporter.resolveTracks(unknown, language, allowLooseMatches = false, onProgress = progress)
        }
        // Index-aligned, not keyed by track: two distinct source rows can
        // carry identical metadata and must not collapse into one entry.
        val knownByIndex = HashMap<Int, Song>()
        val unknownIndices = ArrayDeque<Int>()
        run {
            val knownTracks = known.map { it.first }
            var k = 0
            distinct.forEachIndexed { index, track ->
                if (k < knownTracks.size && knownTracks[k] === track) {
                    knownByIndex[index] = known[k].second
                    k++
                } else {
                    unknownIndices.addLast(index)
                }
            }
        }
        val resolvedByIndex = HashMap<Int, Song?>()
        resolved.forEach { (_, song) ->
            unknownIndices.removeFirstOrNull()?.let { resolvedByIndex[it] = song }
        }
        val songs = distinct.mapIndexed { index, track ->
            knownByIndex[index] ?: resolvedByIndex[index]?.let { song ->
                // Tag the source id so the next re-import recognises this
                // exact track without any title matching.
                track.sourceTrackId?.let { song.copy(setVideoId = "sp:$it") } ?: song
            } ?: placeholderSong(track, coverUrl)
        }.distinctBy { it.videoId }
        val missed = resolved.filter { it.second == null }.map { it.first }
        val knownVideoIds = known.mapTo(HashSet()) { it.second.videoId }
        return Preview(
            title = title,
            songs = songs,
            missed = missed,
            partial = partial,
            coverUrl = coverUrl,
            sourceKey = sourceKey,
            totalTracks = distinct.size,
            alreadyKnown = known.size,
            newlyMatched = songs.count { it.videoId !in knownVideoIds },
        )
    }

    /** Retries unmatched tracks with looser matching rules to help rescue missed songs. */
    suspend fun retryMissed(
        missed: List<SpotifyImportTrack>,
        language: String?,
        progress: (Int, Int) -> Unit,
    ): Pair<List<Song>, List<SpotifyImportTrack>> {
        if (missed.isEmpty()) return Pair(emptyList(), emptyList())
        return SpotifyImporter.resolveToSongs(
            tracks = missed,
            language = language,
            allowLooseMatches = true,
            onProgress = progress,
        )
    }

    internal fun isApplePlaylistUrl(url: HttpUrl): Boolean {
        if (url.host.lowercase() != "music.apple.com") return false
        val segments = url.pathSegments.filter { it.isNotBlank() }
        return segments.size >= 3 &&
            segments[1] == "playlist" &&
            segments.last().matches(Regex("pl\\.[A-Za-z0-9-]+"))
    }

    internal fun extractQobuzPlaylistId(url: HttpUrl): String? {
        if (url.host.lowercase() !in QOBUZ_HOSTS) return null
        val segments = url.pathSegments.filter { it.isNotBlank() }
        val idx = segments.indexOf("playlist")
        if (idx == -1 || idx + 1 >= segments.size) return null
        return segments[idx + 1].takeIf { it.matches(Regex("[0-9]{1,20}")) }
    }

    internal fun extractDeezerPlaylistId(url: HttpUrl): String? {
        if (url.host.lowercase() !in DEEZER_HOSTS) return null
        val segments = url.pathSegments.filter { it.isNotBlank() }
        val idx = segments.indexOf("playlist")
        if (idx == -1 || idx + 1 >= segments.size) return null
        return segments[idx + 1].takeIf { it.matches(Regex("[0-9]{1,20}")) }
    }

    private suspend fun resolveDeezerShortLink(url: HttpUrl): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).build()
        val finalUrl = Http.client.newCall(request).execute().use { response ->
            response.request.url
        }
        extractDeezerPlaylistId(finalUrl)
            ?: error("That Deezer link does not point to a playlist.")
    }

    private suspend fun fetchDeezerPlaylist(playlistId: String): ExternalPlaylistFetch = withContext(Dispatchers.IO) {
        val firstUrl = "https://api.deezer.com/playlist/$playlistId"
        val firstBody = Http.client.newCall(Request.Builder().url(firstUrl).build()).execute().use { response ->
            check(response.isSuccessful) { "Deezer playlist unavailable (HTTP ${response.code})." }
            response.body?.string().orEmpty()
        }
        val firstPage = parseDeezerPlaylist(firstBody)
        val tracks = firstPage.tracks.toMutableList()
        var nextUrl = firstPage.nextUrl
        var partial = false
        val seen = mutableSetOf<String>()
        while (nextUrl != null) {
            currentCoroutineContext().ensureActive()
            if (!seen.add(nextUrl) || seen.size > 100) {
                partial = true
                break
            }
            val pageBody = runCatching {
                Http.client.newCall(Request.Builder().url(nextUrl).build()).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    response.body?.string().orEmpty()
                }
            }.getOrNull()
            if (pageBody == null) {
                partial = true
                break
            }
            val parsed = runCatching { parseDeezerTracksPage(pageBody) }.getOrNull()
            if (parsed == null) {
                partial = true
                break
            }
            tracks.addAll(parsed.first)
            nextUrl = parsed.second
        }
        if (firstPage.expectedTotal != null && tracks.size < firstPage.expectedTotal) {
            partial = true
        }
        check(tracks.isNotEmpty()) { "No readable tracks in this Deezer playlist." }
        ExternalPlaylistFetch(
            title = firstPage.title,
            tracks = tracks,
            partial = partial,
            coverUrl = firstPage.coverUrl,
        )
    }

    internal data class DeezerPlaylistPage(
        val title: String,
        val coverUrl: String?,
        val tracks: List<SpotifyImportTrack>,
        val nextUrl: String?,
        val expectedTotal: Int?,
    )

    internal fun parseDeezerPlaylist(body: String): DeezerPlaylistPage {
        val root = json.parseToJsonElement(body) as? JsonObject
            ?: error("Deezer returned an unexpected response.")
        val err = root["error"] as? JsonObject
        if (err != null) {
            val code = (err["code"] as? JsonPrimitive)?.intOrNull
            if (code == 800) {
                error("This Deezer playlist is private or unavailable. Make it public to import by link.")
            }
            val msg = err.text("message") ?: "Deezer error"
            error(msg)
        }
        val title = root.text("title")?.takeIf(String::isNotBlank) ?: "Deezer"
        val coverUrl = root.text("picture_xl") ?: root.text("picture_big") ?: root.text("picture_medium")
        val expectedTotal = (root["nb_tracks"] as? JsonPrimitive)?.intOrNull
        val tracksObj = root["tracks"] as? JsonObject
        val items = (tracksObj?.get("data") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val tracks = items.mapNotNull(::parseDeezerTrack)
        val nextUrl = tracksObj?.text("next")?.takeIf(String::isNotBlank)
        return DeezerPlaylistPage(title, coverUrl, tracks, nextUrl, expectedTotal)
    }

    internal fun parseDeezerTracksPage(body: String): Pair<List<SpotifyImportTrack>, String?> {
        val root = json.parseToJsonElement(body) as? JsonObject
            ?: error("Deezer tracks page was invalid.")
        val items = (root["data"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val tracks = items.mapNotNull(::parseDeezerTrack)
        val nextUrl = root.text("next")?.takeIf(String::isNotBlank)
        return Pair(tracks, nextUrl)
    }

    private fun parseDeezerTrack(item: JsonObject): SpotifyImportTrack? {
        val title = item.text("title")?.takeIf(String::isNotBlank) ?: return null
        val artist = (item["artist"] as? JsonObject)?.text("name").orEmpty()
        val durationSec = (item["duration"] as? JsonPrimitive)?.longOrNull
        val album = item["album"] as? JsonObject
        return SpotifyImportTrack(
            title = title.trim(),
            artist = artist.trim(),
            durationMs = durationSec?.takeIf { it > 0 }?.times(1000L),
            // Deezer states all of these; keeping them is what lets the
            // matcher identify the exact recording and show its real cover
            // instead of guessing from title and artist alone.
            sourceTrackId = (item["id"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() },
            album = album?.text("title"),
            imageUrl = album?.text("cover_xl") ?: album?.text("cover_big")
                ?: album?.text("cover_medium"),
            isrc = item.text("isrc"),
        )
    }

    // Public-page parsing adapted from Mochy-Music, GPL-3.0.
    // https://github.com/realidkroo/Mochy-Music/blob/fb929ecf5b7f358efc2c82eeb0e8bd364e1a574c/app/src/main/kotlin/com/mochyy/mochymusic/importer/LinkImporter.kt
    internal fun parseApplePage(html: String): Triple<String, List<SpotifyImportTrack>, Boolean> {
        val script = Regex("""<script[^>]*id="serialized-server-data"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1) ?: error("Apple Music did not expose playlist data.")
        val root = Json.parseToJsonElement(script)
        val data = (root as? JsonArray) ?: ((root as? JsonObject)?.get("data") as? JsonArray)
        val page = (data?.firstOrNull() as? JsonObject)?.get("data") as? JsonObject
        val sections = (page?.get("sections") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val header = (sections.firstOrNull { it.text("itemKind") == "containerDetailHeaderLockup" }
            ?.get("items") as? JsonArray)?.firstOrNull() as? JsonObject
        val tracks = sections.filter { it.text("itemKind") == "trackLockup" }
            .flatMap { (it["items"] as? JsonArray).orEmpty() }
            .filterIsInstance<JsonObject>()
            .mapNotNull { item ->
                val title = item.text("title")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val artists = (item["subtitleLinks"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                    .mapNotNull { it.text("title") }
                SpotifyImportTrack(
                    title = title,
                    artist = item.text("artistName") ?: artists.joinToString(", "),
                    durationMs = item.text("duration")?.toLongOrNull(),
                    sourceTrackId = item.text("id") ?: item.text("adamId"),
                    album = item.text("albumName") ?: item.text("collectionName"),
                    imageUrl = item.text("artworkUrl") ?: item.text("imageUrl"),
                    isrc = item.text("isrc"),
                )
            }
        check(tracks.isNotEmpty()) { "No readable tracks in this Apple Music playlist." }
        return Triple(header?.text("title") ?: "Apple Music", tracks,
            (header?.text("trackCount")?.toIntOrNull() ?: tracks.size) > tracks.size)
    }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
}

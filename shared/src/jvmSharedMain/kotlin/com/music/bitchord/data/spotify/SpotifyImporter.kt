package com.music.bitchord.data.spotify

import com.music.bitchord.data.Http
import com.music.bitchord.data.PlaybackPriority
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sources.TrackMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Single track metadata extracted from a playlist link. */
data class SpotifyImportTrack(
    val title: String,
    val artist: String,
    val durationMs: Long? = null,
    val directFallbackSong: Song? = null,
    /** The source service's own track id, when it gave one; the exact dedupe key. */
    val sourceTrackId: String? = null,
    val album: String? = null,
    val imageUrl: String? = null,
    /** International Standard Recording Code, when the source service states one. */
    val isrc: String? = null,
)

/** The result of fetching a Spotify playlist's metadata and tracks. */
data class SpotifyFetchResult(
    val title: String,
    val tracks: List<SpotifyImportTrack>,
    val partial: Boolean = false,
    val coverUrl: String? = null,
)

/** The result of fetching and resolving a Spotify playlist's tracks. */
data class SpotifyImportResult(
    val title: String,
    val description: String,
    val thumbnailUrl: String?,
    val totalTracks: Int,
    val resolvedVideoIds: List<String>,
    val unmatchedTracks: List<SpotifyImportTrack>,
)

object SpotifyImporter {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /** A Spotify playlist id is 22 base-62 characters. */
    private val PLAYLIST_ID = Regex("""[A-Za-z0-9]{22}""")

    private fun isSpotifyHost(host: String) =
        host == "spotify.com" || host.endsWith(".spotify.com")

    /** Parses a raw user string or link into a Spotify playlist ID if valid. */
    fun extractPlaylistId(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("spotify:playlist:")) {
            val id = trimmed.removePrefix("spotify:playlist:").substringBefore("?").substringBefore("/")
            return id.takeIf { PLAYLIST_ID.matches(it) }
        }

        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
        if (!isSpotifyHost(uri.host?.lowercase().orEmpty())) return null
        val segments = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
        val playlistIdx = segments.indexOf("playlist")
        if (playlistIdx == -1 || playlistIdx + 1 >= segments.size) return null
        return segments[playlistIdx + 1].takeIf { PLAYLIST_ID.matches(it) }
    }

    /**
     * Fetches Spotify playlist details (title, tracks, partial flag, cover art).
     * Uses the signed-in [SpotifyLibrary] session when available (supporting both
     * private and public playlists), falling back to Spotify's public embed page.
     */
    suspend fun fetchPlaylistTracksDetailed(playlistId: String): SpotifyFetchResult =
        withContext(Dispatchers.IO) {
            if (SpotifyLibrary.auth != null) {
                val authed = try {
                    SpotifyLibrary.playlistDetails(playlistId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (authed != null && authed.tracks.isNotEmpty()) {
                    val mapped = authed.tracks.map { track ->
                        SpotifyImportTrack(
                            title = track.title,
                            artist = track.artist,
                            durationMs = track.durationMs.takeIf { it > 0 }?.toLong(),
                            sourceTrackId = track.id.takeIf { it.isNotBlank() },
                            album = track.album,
                            imageUrl = track.imageUrl,
                            isrc = track.isrc,
                        )
                    }
                    return@withContext SpotifyFetchResult(
                        title = authed.title,
                        tracks = mapped,
                        partial = false,
                        coverUrl = authed.coverUrl,
                    )
                }
            }

            val url = "https://open.spotify.com/embed/playlist/$playlistId"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .build()

            val html = Http.client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code == 404 || response.code == 401 || response.code == 403) {
                    error("This Spotify playlist is private or unavailable. Sign in to Spotify in Settings or make the playlist public.")
                }
                if (!response.isSuccessful || body.isBlank()) {
                    error("Failed to load Spotify playlist (HTTP ${response.code})")
                }
                body
            }

            // Extract <script id="__NEXT_DATA__" type="application/json">...</script>
            val scriptRegex = Regex("""<script id="__NEXT_DATA__" type="application/json">(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            val match = scriptRegex.find(html)
                ?: error("This Spotify playlist is private or unavailable. Sign in to Spotify in Settings or make the playlist public.")

            val jsonString = match.groupValues[1]
            val root = json.parseToJsonElement(jsonString).jsonObject

            val props = root["props"]?.jsonObject
                ?.get("pageProps")?.jsonObject
            val stateData = props?.get("state")?.jsonObject
                ?.get("data")?.jsonObject
                ?.get("entity")?.jsonObject
                ?: props?.get("entity")?.jsonObject
                ?: error("This Spotify playlist is private or unavailable. Sign in to Spotify in Settings or make the playlist public.")

            val playlistTitle = stateData["name"]?.jsonPrimitive?.contentOrNull
                ?: stateData["title"]?.jsonPrimitive?.contentOrNull
                ?: "Imported Spotify Playlist"

            val coverUrl = (stateData["coverArt"] as? JsonObject)
                ?.let { it["sources"] as? JsonArray }
                ?.lastOrNull()
                ?.let { (it as? JsonObject)?.get("url") as? JsonPrimitive }
                ?.contentOrNull

            val trackListJson = stateData["trackList"]?.jsonArray
                ?: stateData["tracks"]?.jsonArray
                ?: JsonArray(emptyList())

            val tracks = mutableListOf<SpotifyImportTrack>()
            for (element in trackListJson) {
                val obj = element.jsonObject
                val title = obj["title"]?.jsonPrimitive?.contentOrNull
                    ?: obj["name"]?.jsonPrimitive?.contentOrNull
                    ?: continue
                val subtitle = obj["subtitle"]?.jsonPrimitive?.contentOrNull
                    ?: obj["artists"]?.jsonArray?.joinToString(", ") {
                        it.jsonObject["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    }
                    ?: ""
                val durationMs = obj["duration"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0 }
                val sourceTrackId = (obj["uri"]?.jsonPrimitive?.contentOrNull
                    ?: obj["id"]?.jsonPrimitive?.contentOrNull)
                    ?.substringAfterLast(":")?.takeIf { it.isNotBlank() }
                if (title.isNotBlank()) {
                    tracks.add(
                        SpotifyImportTrack(
                            title = title.trim(),
                            artist = subtitle.trim(),
                            durationMs = durationMs,
                            sourceTrackId = sourceTrackId,
                            album = (obj["album"] as? JsonObject)
                                ?.get("name")?.jsonPrimitive?.contentOrNull
                                ?: obj["albumName"]?.jsonPrimitive?.contentOrNull,
                            // The track's own album cover; the embed's
                            // per-track imageUrl is not always the track's.
                            imageUrl = ((obj["album"] as? JsonObject)?.get("coverArt") as? JsonObject)
                                ?.let { it["sources"] as? JsonArray }
                                ?.lastOrNull()
                                ?.let { (it as? JsonObject)?.get("url") as? JsonPrimitive }
                                ?.contentOrNull
                                ?: obj["imageUrl"]?.jsonPrimitive?.contentOrNull,
                            isrc = (obj["externalIds"] as? JsonObject)
                                ?.get("isrc")?.jsonPrimitive?.contentOrNull,
                        ),
                    )
                }
            }

            if (tracks.isEmpty()) {
                error("No tracks found in this Spotify playlist.")
            }

            // The embed page stops at its first 100 tracks. The web player's
            // own query, with the anonymous token the embed hands out, pages
            // through the rest; if it refuses, the 100 already read stand.
            var partial = false
            if (tracks.size >= EMBED_TRACK_LIMIT) {
                val token = props?.get("state")?.jsonObject
                    ?.get("settings")?.jsonObject
                    ?.get("session")?.jsonObject
                    ?.get("accessToken")?.jsonPrimitive?.contentOrNull
                if (token == null) {
                    partial = true
                } else {
                    val remaining = runCatching { fetchRemainingTracks(playlistId, token, tracks.size) }.getOrNull()
                    if (remaining == null) {
                        partial = true
                    } else {
                        tracks.addAll(remaining.first)
                        partial = !remaining.second
                    }
                }
            }

            SpotifyFetchResult(
                title = playlistTitle,
                tracks = tracks,
                partial = partial,
                coverUrl = coverUrl,
            )
        }

    /**
     * Fetches public Spotify playlist details from Spotify's embed endpoint.
     */
    suspend fun fetchPlaylistTracks(playlistId: String): Pair<String, List<SpotifyImportTrack>> {
        val result = fetchPlaylistTracksDetailed(playlistId)
        return Pair(result.title, result.tracks)
    }

    /**
     * The YouTube Music song (or YouTube video fallback when no official song
     * exists) that is [track], or null if no candidate passes strict matching
     * by title, artist, length, and album.
     */
    suspend fun matchTrack(track: SpotifyTrack): Song? =
        matchTrackWith(
            track,
            webSearch = { query -> YtMusicRepository.searchWebVideos(query) },
        ) { query, filter -> YtMusicRepository.search(query, filter) }

    /**
     * Cached, singleflight-deduplicated variant of [matchTrack] for high-throughput
     * playlist syncs. Reuses [positiveMatchCache] across playlists and link imports
     * so duplicate tracks resolve instantly without redundant YouTube Music searches.
     *
     * Never caches misses or transient errors; pass [bypassCache] = true when the
     * user explicitly retries an unavailable track.
     */
    suspend fun matchTrackCached(track: SpotifyTrack, bypassCache: Boolean = false): Song? {
        val key = matchCacheKey(track)
        while (true) {
            if (!bypassCache) {
                positiveMatchCache[key]?.let { return it }
                sharedInFlight[key]?.let { existing ->
                    try {
                        return existing.await()
                    } catch (cancel: CancellationException) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        // Owner was cancelled while we are still active; retry cleanly.
                        continue
                    }
                }
            }
            val deferred = kotlinx.coroutines.CompletableDeferred<Song?>()
            val winner = if (bypassCache) {
                null
            } else {
                sharedInFlight.putIfAbsent(key, deferred)
            }
            if (winner != null) {
                try {
                    return winner.await()
                } catch (cancel: CancellationException) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    continue
                }
            }
            try {
                val match = matchTrack(track)
                if (match != null) {
                    positiveMatchCache[key] = match
                }
                if (!bypassCache) {
                    sharedInFlight.remove(key, deferred)
                }
                deferred.complete(match)
                return match
            } catch (t: Throwable) {
                if (!bypassCache) {
                    sharedInFlight.remove(key, deferred)
                }
                deferred.completeExceptionally(t)
                throw t
            }
        }
    }

    /** Songs from a search page, top result included: the parser dedupes
     *  the exact song into TopTrack and omits its normal row, so taking
     *  only Track rows threw away the best candidate. */
    internal fun songsFrom(results: List<SearchResult>): List<Song> =
        results.mapNotNull { result ->
            when (result) {
                is SearchResult.Track -> result.song
                is SearchResult.TopTrack -> result.song
                else -> null
            }
        }

    internal suspend fun matchTrackWith(
        track: SpotifyTrack,
        webSearch: suspend (String) -> Result<List<Song>> = { Result.success(emptyList()) },
        search: suspend (String, SearchFilter) -> Result<List<SearchResult>>,
    ): Song? {
        val target = TrackMatcher.Target(
            title = track.title,
            artist = track.artist,
            durationSec = track.durationMs.takeIf { it > 0 }?.div(1000),
            album = track.album,
        )
        val primaryQuery = searchQueryFor(target, track.title, track.artist)
        // Every candidate any pass returns, kept for the close rescue at the
        // end: a row the strict matcher refused in the first search is often
        // the right song with packaging the strict rules veto.
        val seen = LinkedHashMap<String, Song>()
        var searchesFailed = 0
        var firstFailure: Throwable? = null
        suspend fun runSearch(query: String, filter: SearchFilter): List<Song> {
            // Playback (the video picture) goes first: matching waits
            // between searches instead of starving it during an import.
            PlaybackPriority.awaitClear()
            val result = try {
                search(query, filter)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                Result.failure(failure)
            }
            return result.fold(
                onSuccess = { results ->
                    songsFrom(results)
                        .also { songs -> songs.forEach { seen.putIfAbsent(it.videoId, it) } }
                },
                onFailure = { failure ->
                    // One failed search must not abort the cascade: on a
                    // thousand-track import a single rate-limited query used
                    // to leave the track unmatched even though the next,
                    // broader query would have found it.
                    searchesFailed++
                    if (firstFailure == null) firstFailure = failure
                    emptyList()
                },
            )
        }

        val songCandidates = runSearch(primaryQuery, SearchFilter.SONGS)
        TrackMatcher.best(songCandidates, target)?.let { return it }
        // High-confidence rescue before spending more searches: an exact
        // title in the Songs shelf whose only strict veto was runtime drift
        // or credit packaging is the song, and finding it here keeps a
        // 5,000-track import from firing seven searches per track.
        TrackMatcher.bestClose(songCandidates.filterNot { it.isVideo }, target)?.let { return it }

        val videoCandidates = runSearch(primaryQuery, SearchFilter.VIDEOS)
        TrackMatcher.bestVideoFallback(videoCandidates, target)?.let { return it }

        // Multi-query fallback cascade for tracks where YTM indexes under a
        // secondary artist, album title, raw title, or different script.
        val fallbacks = fallbackQueriesFor(target, track, primaryQuery)
        for (fallbackQuery in fallbacks) {
            val fallbackSongs = runSearch(fallbackQuery, SearchFilter.SONGS)
            TrackMatcher.best(fallbackSongs, target)?.let { return it }
        }

        // Final broad search on ALL filter (catches top-result / shelf entries
        // that YTM omits from the strict SONGS tab). Keep video uploads on
        // bestVideoFallback so unrelated-artist uploads cannot bypass artist
        // checks via TrackMatcher.best's exact-duration override.
        val allCandidates = runSearch(primaryQuery, SearchFilter.ALL)
        TrackMatcher.best(allCandidates.filterNot { it.isVideo }, target)?.let { return it }
        TrackMatcher.bestVideoFallback(allCandidates, target)?.let { return it }

        // Flexible rescue over everything seen: title-only and
        // secondary-artist searches often surface the official row under a
        // label credit or with a longer video runtime. Accepting that close
        // official version is what makes an imported playlist actually play
        // instead of sitting as placeholders.
        TrackMatcher.bestClose(seen.values.toList(), target)?.let { return it }

        // Plain YouTube, last: some tracks exist only as a video upload
        // the Music catalogue never indexes — short/odd titles like
        // "TMBTLA" (The Weeknd) that other apps find and play. Only misses
        // pay for this search, and rows still pass the same video/close
        // validation, so a cover or karaoke upload cannot slip in.
        val webQueries = listOf(primaryQuery, "${track.title} ${track.artist}".trim())
            .map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        for (webQuery in webQueries) {
            PlaybackPriority.awaitClear()
            val webCandidates = try {
                webSearch(webQuery)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                Result.failure(failure)
            }.fold(
                onSuccess = { it },
                onFailure = { failure ->
                    searchesFailed++
                    if (firstFailure == null) firstFailure = failure
                    emptyList()
                },
            )
            if (webCandidates.isEmpty()) continue
            TrackMatcher.bestVideoFallback(webCandidates, target)?.let { return it }
            TrackMatcher.bestClose(webCandidates, target)?.let { return it }
        }

        // Offline is not "unmatched": a failed search anywhere in the
        // cascade may be the one that held the song, so with no match in
        // hand say so and let callers keep the track pending/retryable
        // instead of recording a miss. A match found despite an earlier
        // failure already returned above.
        val failure = firstFailure
        if (failure != null && searchesFailed > 0) {
            throw failure
        }
        return null
    }

    internal fun fallbackQueriesFor(
        target: TrackMatcher.Target,
        track: SpotifyTrack,
        primaryQuery: String,
    ): List<String> {
        val seen = LinkedHashSet<String>()
        seen.add(primaryQuery.trim().lowercase())
        val out = mutableListOf<String>()
        fun addIfNew(q: String) {
            val trimmed = q.trim()
            if (trimmed.isNotEmpty() && seen.add(trimmed.lowercase())) {
                out.add(trimmed)
            }
        }
        // An ISRC names the exact recording; catalogue search indexes it
        // often enough that it is worth one query before the guesswork.
        track.isrc?.trim()?.takeIf { it.isNotBlank() }?.let { addIfNew(it) }
        val cleanTitle = TrackMatcher.titleQuery(target)
        val primaryArtist = TrackMatcher.primaryArtist(track.artist)
        val secondaryArtist = track.artist
            .split(',', '&', ';')
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.equals(primaryArtist, ignoreCase = true) }
        if (cleanTitle.isNotBlank() && !secondaryArtist.isNullOrBlank()) {
            addIfNew("$cleanTitle $secondaryArtist")
        }
        val cleanAlbum = track.album?.trim().orEmpty()
        if (cleanTitle.isNotBlank() && cleanAlbum.isNotBlank() && !cleanAlbum.equals(cleanTitle, ignoreCase = true)) {
            addIfNew("$cleanTitle $cleanAlbum")
        }
        if (track.title.isNotBlank() && primaryArtist.isNotBlank()) {
            addIfNew("${track.title.trim()} $primaryArtist")
        }
        if (cleanTitle.isNotBlank()) {
            addIfNew(cleanTitle)
        }
        return out
    }

    private fun searchQueryFor(target: TrackMatcher.Target, rawTitle: String, rawArtist: String): String {
        val cleanTitle = TrackMatcher.titleQuery(target)
        val primaryArtist = TrackMatcher.primaryArtist(rawArtist)
        return listOf(cleanTitle, primaryArtist)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { listOf(rawTitle, rawArtist).filter { it.isNotBlank() }.joinToString(" ") }
    }

    /** Tracks the embed page lists before it cuts off. */
    private const val EMBED_TRACK_LIMIT = 100
    private const val PAGE_SIZE = 100
    private const val PATHFINDER_URL = "https://api-partner.spotify.com/pathfinder/v1/query"
    private const val FETCH_PLAYLIST_HASH = "19ff1327c29e99c208c86d7a9d8f1929cfdf3d3202a0ff4253c821f1901aa94d"

    /**
     * Tracks from [start] to the end of the playlist, a page at a time.
     * Returns `(tracks, completed)` where `completed` is true when every page
     * up to `totalCount` was read.
     */
    private fun fetchRemainingTracks(
        playlistId: String,
        token: String,
        start: Int,
    ): Pair<List<SpotifyImportTrack>, Boolean> {
        val out = mutableListOf<SpotifyImportTrack>()
        var offset = start
        var completed = false
        while (true) {
            val variables = """{"uri":"spotify:playlist:$playlistId","offset":$offset,"limit":$PAGE_SIZE,"enableWatchFeedEntrypoint":false}"""
            val extensions = """{"persistedQuery":{"version":1,"sha256Hash":"$FETCH_PLAYLIST_HASH"}}"""
            val url = PATHFINDER_URL.toHttpUrl().newBuilder()
                .addQueryParameter("operationName", "fetchPlaylist")
                .addQueryParameter("variables", variables)
                .addQueryParameter("extensions", extensions)
                .build()
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Authorization", "Bearer $token")
                .header("App-platform", "WebPlayer")
                .header("Accept", "application/json")
                .build()
            val body = Http.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                response.body?.string().orEmpty()
            }
            val content = json.parseToJsonElement(body).jsonObject["data"]?.jsonObject
                ?.get("playlistV2")?.jsonObject?.get("content")?.jsonObject
                ?: break
            val items = content["items"]?.jsonArray ?: break
            for (item in items) {
                val data = item.jsonObject["itemV2"]?.jsonObject?.get("data")?.jsonObject ?: continue
                val title = data["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (title.isEmpty()) continue
                val artist = data["artists"]?.jsonObject?.get("items")?.jsonArray
                    ?.mapNotNull { it.jsonObject["profile"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull }
                    ?.joinToString(", ")
                    .orEmpty()
                val durationMs = (data["duration"] as? JsonObject)
                    ?.let { it["totalMilliseconds"] as? JsonPrimitive }
                    ?.longOrNull
                    ?.takeIf { it > 0 }
                val sourceTrackId = (data["uri"]?.jsonPrimitive?.contentOrNull
                    ?: data["_uri"]?.jsonPrimitive?.contentOrNull)
                    ?.substringAfterLast(":")?.takeIf { it.isNotBlank() }
                val albumObj = data["albumOfTrack"]?.jsonObject
                val album = albumObj?.get("name")?.jsonPrimitive?.contentOrNull
                val imageUrl = (albumObj?.get("coverArt") as? JsonObject)
                    ?.let { it["sources"] as? JsonArray }
                    ?.lastOrNull()
                    ?.let { (it as? JsonObject)?.get("url") as? JsonPrimitive }
                    ?.contentOrNull
                out.add(
                    SpotifyImportTrack(
                        title = title,
                        artist = artist,
                        durationMs = durationMs,
                        sourceTrackId = sourceTrackId,
                        album = album,
                        imageUrl = imageUrl,
                        isrc = (data["externalIds"] as? JsonObject)
                            ?.get("isrc")?.jsonPrimitive?.contentOrNull,
                    ),
                )
            }
            val total = content["totalCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: break
            offset += items.size
            if (offset >= total) {
                completed = true
                break
            }
            if (items.isEmpty()) break
        }
        return Pair(out, completed)
    }

    private const val MATCH_CONCURRENCY = 8
    private const val MATCH_RETRY_BACKOFF_MS = 1_500L
    private const val MAX_MATCH_CACHE_ENTRIES = 5_000

    private val positiveMatchCache: MutableMap<String, Song> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Song>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Song>) =
                size > MAX_MATCH_CACHE_ENTRIES
        },
    )

    private val sharedInFlight = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Song?>>()

    /** Releases cached positive track matches under memory pressure. */
    fun trimMemory() {
        positiveMatchCache.clear()
    }

    private fun matchCacheKey(track: SpotifyImportTrack, cleanLang: String?): String =
        "${track.title.trim().lowercase()}|${track.artist.trim().lowercase()}|${track.durationMs?.div(1000) ?: -1}|${cleanLang?.lowercase().orEmpty()}"

    private fun matchCacheKey(track: SpotifyTrack): String =
        "${track.title.trim().lowercase()}|${track.artist.trim().lowercase()}|${track.durationMs.takeIf { it > 0 }?.div(1000) ?: -1}|"

    /**
     * One row per distinct source track, first occurrence kept. Playlists
     * routinely carry the same song twice (added again months later); importing
     * both rows is what made imported playlists repeat songs.
     */
    internal fun dedupeTracks(tracks: List<SpotifyImportTrack>): List<SpotifyImportTrack> {
        val seen = HashSet<String>()
        return tracks.filter { track ->
            val key = track.sourceTrackId?.takeIf { it.isNotBlank() }?.let { "id:$it" }
                ?: "meta:${track.title.trim().lowercase()}|${track.artist.trim().lowercase()}|${track.durationMs?.div(1000) ?: -1}"
            seen.add(key)
        }
    }

    /**
     * Resolves tracks to full Song objects using Innertube search, one result
     * per distinct track in source order (null = no match found).
     * Optionally filters or prioritizes matches by specified [language].
     * Uses the same multi-query cascade as the Spotify library sync
     * ([matchTrackWith]: Songs, Videos, secondary-artist/album/title
     * fallbacks, then All) — the old single-query pass left hundreds of
     * tracks unmatched on large playlists. Bounded concurrency (8),
     * per-run deduplication, and an in-memory positive match cache.
     * Reports real-time progress via [onProgress].
     */
    suspend fun resolveTracks(
        tracks: List<SpotifyImportTrack>,
        language: String? = null,
        allowLooseMatches: Boolean = false,
        onProgress: (completed: Int, total: Int) -> Unit,
    ): List<Pair<SpotifyImportTrack, Song?>> = coroutineScope {
        val distinctTracks = dedupeTracks(tracks)
        val total = distinctTracks.size
        val completedCount = AtomicInteger(0)
        val semaphore = Semaphore(MATCH_CONCURRENCY)

        val cleanLang = language?.trim()?.takeIf {
            !it.equals("No Preference", ignoreCase = true) &&
            !it.equals("Multilingual", ignoreCase = true) &&
            it.isNotBlank()
        }

        val knownLanguages = listOf(
            "Tamil", "Telugu", "Kannada", "Malayalam", "Hindi",
            "English", "Punjabi", "Marathi", "Bengali", "Bhojpuri", "Gujarati"
        )
        val conflictingLangs = if (cleanLang != null) {
            knownLanguages.filter { !it.equals(cleanLang, ignoreCase = true) }
        } else {
            emptyList()
        }

        val inFlight = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Song?>>()

        // Batches of 200: a 5,000-track playlist must not create 5,000
        // waiting coroutines at once or the app stutters and can be killed.
        distinctTracks.chunked(200).flatMap { batch ->
        val deferredResults = batch.map { track ->
            val key = matchCacheKey(track, cleanLang)
            async(Dispatchers.IO) {
                val cached = if (!allowLooseMatches) positiveMatchCache[key] else null
                val ytMatch = if (cached != null) {
                    cached
                } else {
                    val sharedSearch = inFlight.computeIfAbsent(key) {
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                val seenCandidates = mutableListOf<Song>()
                                val spotifyTrack = SpotifyTrack(
                                    id = track.sourceTrackId.orEmpty(),
                                    title = track.title,
                                    artist = track.artist,
                                    album = track.album,
                                    durationMs = track.durationMs?.toInt() ?: 0,
                                    imageUrl = track.imageUrl,
                                    isrc = track.isrc,
                                )
                                // One retry after a failed cascade: under
                                // an 8-wide import, transient rate-limit /
                                // parse-queue failures left even famous
                                // songs unmatched (Blinding Lights, Save
                                // Your Tears) while the same search a
                                // moment later answers fine. A clean miss
                                // is not retried, so true misses do not
                                // pay for a second cascade.
                                var strict: Song? = null
                                var cascadeFailed = false
                                for (attempt in 0..1) {
                                    if (attempt > 0) kotlinx.coroutines.delay(MATCH_RETRY_BACKOFF_MS)
                                    strict = try {
                                    matchTrackWith(
                                        spotifyTrack,
                                        webSearch = { query ->
                                            YtMusicRepository.searchWebVideos(
                                                if (cleanLang != null) "$query $cleanLang".trim() else query,
                                            )
                                        },
                                    ) { query, filter ->
                                        val effectiveQuery = if (cleanLang != null) "$query $cleanLang".trim() else query
                                        val result = YtMusicRepository.search(effectiveQuery, filter)
                                        result.map { results ->
                                            val filtered = if (conflictingLangs.isEmpty()) {
                                                results
                                            } else {
                                                results.filter { candidate ->
                                                    val song = songsFrom(listOf(candidate)).firstOrNull()
                                                        ?: return@filter true
                                                    val meta = "${song.title} ${song.artist} ${song.albumName.orEmpty()}".lowercase()
                                                    !conflictingLangs.any {
                                                        meta.contains("(${it.lowercase()})") ||
                                                        meta.contains("${it.lowercase()} version") ||
                                                        meta.contains("${it.lowercase()} song")
                                                    }
                                                }
                                            }
                                            seenCandidates += songsFrom(filtered)
                                            filtered
                                        }
                                    }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        cascadeFailed = true
                                        // A failed search leaves the track
                                        // unmatched (kept as a placeholder)
                                        // instead of failing the whole import.
                                        null
                                    }
                                    if (strict != null) break
                                    // Only a cascade that threw is worth a
                                    // second ask; matchTrackWith throws
                                    // exactly when a search failed and no
                                    // match was found, which the catch
                                    // above turned into null. seenCandidates
                                    // staying empty is the failure signal:
                                    // a clean miss saw candidates and
                                    // refused them all.
                                    if (!cascadeFailed && seenCandidates.isNotEmpty()) break
                                    cascadeFailed = false
                                }
                                // Loose retry still has to look like the
                                // song: the closest official row, never
                                // simply the first search result.
                                val resolved = strict
                                    ?: seenCandidates.takeIf { allowLooseMatches }?.let { candidates ->
                                        TrackMatcher.bestClose(
                                            candidates.distinctBy { it.videoId },
                                            TrackMatcher.Target(
                                                title = track.title,
                                                artist = track.artist,
                                                durationSec = track.durationMs?.div(1000)?.toInt(),
                                                album = track.album,
                                            ),
                                        )
                                    }
                                if (resolved != null && !allowLooseMatches) {
                                    positiveMatchCache[key] = resolved
                                }
                                resolved
                            }
                        }
                    }
                    sharedSearch.await()
                }

                val matchedSong = (ytMatch ?: track.directFallbackSong)?.let { song ->
                    if (song.thumbnailUrl == null && track.imageUrl != null) {
                        song.copy(thumbnailUrl = track.imageUrl)
                    } else {
                        song
                    }
                }
                val done = completedCount.incrementAndGet()
                onProgress(done, total)
                Pair(track, matchedSong)
            }
        }

        deferredResults.awaitAll()
        }
    }

    /**
     * Resolves a list of tracks to full Song objects using Innertube search.
     * Songs are deduplicated by videoId, first occurrence kept.
     */
    suspend fun resolveToSongs(
        tracks: List<SpotifyImportTrack>,
        language: String? = null,
        allowLooseMatches: Boolean = false,
        onProgress: (completed: Int, total: Int) -> Unit,
    ): Pair<List<Song>, List<SpotifyImportTrack>> {
        val results = resolveTracks(tracks, language, allowLooseMatches, onProgress)
        val songs = results.mapNotNull { it.second }.distinctBy { it.videoId }
        val unmatched = results.filter { it.second == null }.map { it.first }
        return Pair(songs, unmatched)
    }
}

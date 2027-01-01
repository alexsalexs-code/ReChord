package com.music.bitchord.data.spotify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Best-effort playlist reading for services without a dedicated importer
 * (Tidal, Amazon Music, SoundCloud, Napster, Bandcamp and friends): their
 * public pages carry the track list as JSON-LD or embedded JSON, which is
 * enough to match every track on YouTube Music like the other importers.
 */
internal object GenericPlaylistPage {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    data class Parsed(val title: String, val tracks: List<SpotifyImportTrack>, val coverUrl: String?)

    fun parse(html: String, fallbackTitle: String): Parsed? {
        val tracks = LinkedHashMap<String, SpotifyImportTrack>()
        for (block in jsonBlocks(html)) {
            val root = runCatching { json.parseToJsonElement(block) }.getOrNull() ?: continue
            collectTracks(root, tracks)
        }
        if (tracks.isEmpty()) return null
        return Parsed(
            title = metaContent(html, "og:title")?.cleanTitle() ?: fallbackTitle,
            tracks = tracks.values.toList(),
            coverUrl = metaContent(html, "og:image"),
        )
    }

    /** A pasted/shared plain-text track list, one "Title - Artist" per line. */
    fun parseTextList(raw: String): List<SpotifyImportTrack> {
        val separators = listOf(" - ", " – ", " — ", " by ", " | ")
        return raw.lines().mapNotNull { line ->
            val cleaned = line.trim().trimStart('-', '•', '*', ' ').trim()
            if (cleaned.length < 3 || cleaned.startsWith("http", ignoreCase = true)) return@mapNotNull null
            val separator = separators.firstOrNull { it in cleaned } ?: return@mapNotNull null
            val parts = cleaned.split(separator, limit = 2).map { it.trim() }
            if (parts.size != 2 || parts.any { it.isBlank() }) return@mapNotNull null
            // "Artist - Title" and "Title - Artist" both circulate; the
            // matcher tries both orders, so keep the line as written.
            SpotifyImportTrack(title = parts[1], artist = parts[0])
        }
    }

    private fun jsonBlocks(html: String): List<String> {
        val blocks = ArrayList<String>()
        val script = Regex(
            """<script[^>]*(?:type="application/ld\+json"|id="__NEXT_DATA__"|id="__NUXT_DATA__")[^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        script.findAll(html).forEach { blocks.add(it.groupValues[1]) }
        return blocks
    }

    private fun collectTracks(element: JsonElement, out: MutableMap<String, SpotifyImportTrack>) {
        when (element) {
            is JsonArray -> element.forEach { collectTracks(it, out) }
            is JsonObject -> {
                trackOf(element)?.let { track ->
                    out.putIfAbsent("${track.title.lowercase()}|${track.artist.lowercase()}", track)
                }
                element.values.forEach { collectTracks(it, out) }
            }
            else -> Unit
        }
    }

    private fun trackOf(obj: JsonObject): SpotifyImportTrack? {
        val type = obj.text("@type")?.lowercase().orEmpty()
        val title = obj.text("name") ?: obj.text("title") ?: return null
        if (title.isBlank() || title.length > 200) return null
        val artist = artistName(obj["byArtist"]) ?: artistName(obj["artist"])
            ?: obj.text("artistName") ?: obj.text("performer")
        val looksLikeTrack = type.contains("musicrecording") || type.contains("track") ||
            type.contains("song") || artist != null && (obj.containsKey("duration") || obj.containsKey("inAlbum"))
        if (!looksLikeTrack || artist.isNullOrBlank()) return null
        return SpotifyImportTrack(
            title = title.trim(),
            artist = artist.trim(),
            durationMs = parseDurationMs(obj.text("duration"))
                ?: obj.text("durationMs")?.toLongOrNull()
                ?: obj.text("duration_ms")?.toLongOrNull(),
            sourceTrackId = obj.text("id") ?: obj.text("trackId"),
            album = (obj["inAlbum"] as? JsonObject)?.text("name")
                ?: (obj["album"] as? JsonObject)?.text("name")
                ?: obj.text("albumName"),
            imageUrl = obj.text("image") ?: obj.text("imageUrl")
                ?: obj.text("artworkUrl") ?: obj.text("thumbnailUrl"),
            isrc = obj.text("isrc") ?: obj.text("ISRC"),
        )
    }

    private fun artistName(element: JsonElement?): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull
        is JsonObject -> element.text("name")
        is JsonArray -> element.filterIsInstance<JsonObject>()
            .mapNotNull { it.text("name") }
            .joinToString(", ")
            .takeIf { it.isNotBlank() }
        else -> null
    }

    /** ISO-8601 durations ("PT3M24S") as JSON-LD writes them. */
    private fun parseDurationMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val match = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?""").matchEntire(raw.trim()) ?: return null
        val (h, m, s) = match.destructured
        val total = (h.toLongOrNull() ?: 0) * 3600 + (m.toLongOrNull() ?: 0) * 60 + (s.toLongOrNull() ?: 0)
        return total.takeIf { it > 0 }?.times(1000L)
    }

    private fun metaContent(html: String, property: String): String? {
        val regex = Regex(
            """<meta[^>]*property="$property"[^>]*content="([^"]*)"""",
            RegexOption.IGNORE_CASE,
        )
        val reversed = Regex(
            """<meta[^>]*content="([^"]*)"[^>]*property="$property"""",
            RegexOption.IGNORE_CASE,
        )
        return (regex.find(html) ?: reversed.find(html))?.groupValues?.get(1)
            ?.replace("&amp;", "&")?.takeIf { it.isNotBlank() }
    }

    private fun String.cleanTitle(): String =
        substringBefore(" | ").substringBefore(" - playlist").trim().ifBlank { this }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
}

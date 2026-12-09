package com.aurora.music.data.siri

import com.aurora.music.data.AppContainer
import com.aurora.music.data.LibrarySource
import com.aurora.music.data.UNKNOWN_ALBUM_ID
import com.aurora.music.data.albumTrackComparator
import com.aurora.music.data.mergeEnabledFor
import com.aurora.music.model.Song
import com.aurora.titlemerge.MergeInput
import com.aurora.titlemerge.MergedRow
import com.aurora.titlemerge.mergeTracks
import com.google.gson.JsonObject
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.random.Random

internal class SiriLibrary(
    songs: List<Song>,
    fromFiles: Boolean,
    shouldMerge: (List<Song>) -> Boolean,
    noiseWords: Int,
    private val searchRandom: Random = Random.Default,
) {
    private class Entry(val title: String, val songs: List<Song>, val minors: List<String>? = null)
    private data class Album(val tracks: List<Entry>, val grouped: List<Entry>)
    private val byId = mutableMapOf<String, Entry>()
    private val aliases = mutableMapOf<Entry, String>()
    private val random = SecureRandom()
    private val searchShuffleSeeds = mutableMapOf<Pair<String, Boolean>, Long>()
    private val albumsByTrack = mutableMapOf<String, Album>()
    private val groupByTrack = mutableMapOf<String, Entry>()
    private val tracksById = mutableMapOf<String, Entry>()
    private val documents: List<Pair<Entry, List<String>>>

    init {
        val comparator = albumTrackComparator(fromFiles).thenBy { it.id }
        for ((key, members) in songs.groupBy { it.albumId }) {
            val ordered = members.sortedWith(comparator)
            val tracks = ordered.map { Entry(it.title, listOf(it)) }
            tracks.forEach { tracksById[it.songs.first().id] = it }
            if (key.isBlank() || key == UNKNOWN_ALBUM_ID) continue
            val grouped = if (ordered.size > 1 && shouldMerge(ordered)) {
                mergeTracks(ordered.map { MergeInput(it.id, it.title) }, noiseWords).map { row ->
                    when (row) {
                        is MergedRow.Single -> tracks[row.index]
                        is MergedRow.Group -> Entry(
                            row.major, row.items.map { ordered[it.index] }, row.items.map { it.minor },
                        ).also { group -> group.songs.forEach { groupByTrack[it.id] = group } }
                    }
                }
            } else tracks
            val album = Album(tracks, grouped)
            ordered.forEach { albumsByTrack[it.id] = album }
        }
        documents = tracksById.values.map { track ->
            val song = track.songs.single()
            val group = groupByTrack[song.id]
            val minor = group?.minors?.get(group.songs.indexOf(song)).orEmpty()
            track to listOf(song.title, song.artist, song.album, song.composer, song.genre, group?.title.orEmpty(), minor)
                .map(::normalize)
        }
    }

    private fun alias(entry: Entry): String = aliases.getOrPut(entry) {
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyz"
        var id: String
        do {
            id = buildString { repeat(6) { append(alphabet[random.nextInt(alphabet.length)]) } }
        } while (id in byId)
        byId[id] = entry
        id
    }

    private fun entry(id: String): Entry = requireNotNull(byId[id]) { "Use a six-character ID from a lookup." }

    private fun describe(entry: Entry, includeArtistAndAlbum: Boolean = true): Map<String, Any> {
        val song = entry.songs.first()
        val result = linkedMapOf<String, Any>(
            "id" to alias(entry), "type" to if (entry.minors == null) "track" else "composition",
            "title" to entry.title, "composer" to song.composer,
        )
        if (includeArtistAndAlbum) {
            result["artist"] = song.artist
            result["album"] = song.album
        }
        if (entry.minors != null) result["track_count"] = entry.songs.size
        else {
            result["disc_number"] = song.discNumber
            result["track_number"] = song.trackNumber
            val group = groupByTrack[song.id]
            group?.minors?.get(group.songs.indexOf(song))?.takeIf(String::isNotBlank)?.let {
                result["movement_title"] = it
            }
        }
        return result
    }

    private fun page(entries: List<Entry>, args: JsonObject, defaultLimit: Int): Pair<List<Entry>, Int?> {
        val limit = args.int("limit", defaultLimit)
        val offset = args.int("offset", 0)
        require(limit in 1..100 && offset >= 0) { "Use limit 1–100 and a nonnegative offset." }
        val start = offset.coerceAtMost(entries.size)
        val end = start + limit.coerceAtMost(entries.size - start)
        return entries.subList(start, end) to end.takeIf { it < entries.size }
    }

    private fun entryPage(entries: List<Entry>, args: JsonObject): Map<String, Any?> {
        val (items, nextOffset) = page(entries, args, defaultLimit = 50)
        return mapOf("entries" to items.map { describe(it) }, "next_offset" to nextOffset)
    }

    fun search(args: JsonObject): Map<String, Any?> {
        val query = args.get("query")?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
        require(query?.isString == true) { "query must be a string, for example Chopin&(Raindrop|Prelude No. 15)." }
        val randomize = args.get("random")?.asBoolean == true
        val searchQuery = query.asString
        val matches: SearchMatcher = if (randomize && searchQuery.isBlank()) {
            { true }
        } else {
            SearchExpression(searchQuery).parse()
        }
        val expand = args.get("expand")?.asBoolean ?: false
        val entries = documents.asSequence().filter { matches(it.second) }.map { (track, _) ->
            if (expand) track else groupByTrack[track.songs.first().id] ?: track
        }.distinct().toList()
        val ordered = if (randomize) {
            val key = searchQuery.trim() to expand
            // A new first page draws a new sample. Later pages reuse the same permutation.
            if (args.int("offset", 0) == 0) searchShuffleSeeds.remove(key)
            val seed = searchShuffleSeeds.getOrPut(key) { searchRandom.nextLong() }
            entries.shuffled(Random(seed))
        } else {
            entries
        }
        val (items, nextOffset) = page(ordered, args, defaultLimit = 25)
        val artists = items.groupBy { it.songs.first().artist }.map { (artist, artistEntries) ->
            val albums = artistEntries.groupBy { entry ->
                val song = entry.songs.first()
                song.albumId to song.album
            }.map { (albumKey, albumEntries) ->
                mapOf(
                    "album" to albumKey.second,
                    "entries" to albumEntries.map { describe(it, includeArtistAndAlbum = false) },
                )
            }
            mapOf("artist" to artist, "albums" to albums)
        }
        return mapOf("artists" to artists, "next_offset" to nextOffset)
    }

    fun albumName(args: JsonObject): String = entry(args.get("entry_id").asString).songs.first().album

    fun albumEntries(args: JsonObject): Map<String, Any?> {
        val anchor = entry(args.get("entry_id").asString)
        val firstSong = anchor.songs.first()
        val album = albumsByTrack[firstSong.id] ?: return entryPage(listOf(anchor), args)
        val expand = args.get("expand")?.asBoolean ?: false
        val entries = if (expand) album.tracks else album.grouped
        val first = if (expand) tracksById.getValue(firstSong.id) else groupByTrack[firstSong.id] ?: anchor
        val last = if (expand) tracksById.getValue(anchor.songs.last().id) else first
        val start = entries.indexOf(first)
        val end = entries.indexOf(last) + 1
        fun count(key: String, available: Int): Int {
            if (args.get(key)?.asString == "INF") return available
            val value = args.int(key, 2)
            require(value >= 0) { "$key must be nonnegative or INF." }
            return value.coerceAtMost(available)
        }
        return entryPage(entries.subList(start - count("before", start), end + count("after", entries.size - end)), args)
    }

    fun compositionTracks(args: JsonObject): Map<String, Any?> {
        val group = entry(args.get("composition_id").asString)
        require(group.minors != null) { "Use a composition ID." }
        return entryPage(group.songs.map { tracksById.getValue(it.id) }, args)
    }

    fun selection(args: JsonObject): List<Song> {
        val ids = requireNotNull(args.getAsJsonArray("track_ids")) { "track_ids is required." }
        require(ids.size() in 1..100) { "Select 1–100 entries." }
        val songs = ids.flatMap { entry(it.asString).songs }
        require(songs.distinctBy { it.id }.size == songs.size) { "Selection contains duplicate tracks." }
        return songs
    }

    fun selectionResult(songs: List<Song>) = songs.map { describe(tracksById.getValue(it.id)) }

    fun continuation(song: Song): List<Song> =
        albumsByTrack[song.id]?.tracks.orEmpty().map { it.songs.single() }.dropWhile { it.id != song.id }.drop(1)

    companion object {
        suspend fun load(container: AppContainer): SiriLibrary = withContext(Dispatchers.IO) {
            val files = container.librarySource.value == LibrarySource.FILE
            val songs = if (files) {
                container.musicRoots.ensureLoaded()
                container.musicRoots.allSongs()
            } else {
                container.localLibrary.ensureLoaded()
                container.localLibrary.songs
            }.filter { it.available }
            val roots = container.musicRoots.roots.value
            SiriLibrary(songs, files, { !files || mergeEnabledFor(roots, it) }, container.musicRoots.mergeNoiseMax.value)
        }
    }
}

private typealias SearchMatcher = (List<String>) -> Boolean
private val han = Regex("(\\p{IsHan})")
private val token = Regex("[\\p{L}\\p{N}]+")
private val accents = Regex("\\p{M}+")
private fun normalize(text: String): String {
    val value = Normalizer.normalize(text, Normalizer.Form.NFKD).lowercase(Locale.ROOT)
        .replace(accents, "").replace(han) { " ${it.value} " }
    return token.findAll(value).joinToString(" ", prefix = " ", postfix = " ") { it.value }
}

private class SearchExpression(query: String) {
    private val parts = Regex("[^()|&]+|[()|&]").findAll(query.also {
        require(it.length <= 2000) { "Search expression is too long." }
    }).map { it.value.trim() }.filter { it.isNotEmpty() }.toList()
    private var index = 0

    fun parse(): SearchMatcher {
        val expression = alternatives(0)
        require(index == parts.size) { "Expected an operator or a matching parenthesis." }
        return expression
    }

    private fun alternatives(depth: Int): SearchMatcher {
        val options = mutableListOf(conjunction(depth))
        while (consume("|")) options += conjunction(depth)
        return { fields -> options.any { it(fields) } }
    }

    private fun conjunction(depth: Int): SearchMatcher {
        val terms = mutableListOf(operand(depth))
        while (consume("&")) terms += operand(depth)
        return { fields -> terms.all { it(fields) } }
    }

    private fun operand(depth: Int): SearchMatcher {
        require(depth <= 12) { "Search expression is nested too deeply." }
        if (consume("(")) {
            val expression = alternatives(depth + 1)
            require(consume(")")) { "Missing closing parenthesis in query." }
            return expression
        }
        val part = parts.getOrNull(index)
        require(part != null && part !in listOf(")", "&", "|")) { "Expected a search phrase in query." }
        index++
        val phrase = normalize(part)
        require(phrase.isNotBlank() && phrase.length <= 202) { "Use a nonempty search phrase." }
        return { fields -> fields.any { phrase in it } }
    }

    private fun consume(symbol: String): Boolean {
        if (parts.getOrNull(index) != symbol) return false
        index++
        return true
    }
}

private fun JsonObject.int(key: String, default: Int): Int = get(key)?.asString?.toInt() ?: default

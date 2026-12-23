package com.aurora.music.data.siri

import com.aurora.music.data.encodeIntroRequest
import com.aurora.music.data.requestIndices
import com.aurora.music.data.resolveAlbumIntroGroup
import com.aurora.music.data.resolveIntroGroup
import com.aurora.music.data.SongIntroPrefs
import kotlinx.coroutines.runBlocking
import com.aurora.music.data.SavedStackEntry
import com.aurora.music.data.SavedUiState
import com.aurora.music.data.SiriToolHintMode
import com.aurora.music.data.cast.RemoteAlbumGroup
import com.aurora.music.data.cast.RemoteDeviceLibrary
import com.aurora.music.data.cast.RemoteUrls
import com.aurora.music.data.normalizeUiState
import com.aurora.music.model.Song
import com.aurora.music.navigation.Ios5Routes
import com.aurora.music.viewmodel.PlayerUiState
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.random.Random

class SiriTest {
    @Test
    fun nowPlayingReportsPausedTrackMetadataAndLivePositionWithoutTransportUrls() {
        assertEquals(mapOf("has_track" to false), siriNowPlayingResult("MUSIC", PlayerUiState()))
        val song = Song(
            "file:/private/library/track.flac", "Adagio", "Orchestra", "Symphony", "", 290,
            composer = "Mahler", bitDepth = 24, sampleRateHz = 96000,
            streamUrl = "https://example.org/stream?token=private",
        )
        val player = PlayerUiState(
            current = song, positionSec = 32.5f, likedIds = setOf(song.id), bpm = 70,
        )
        val result = Gson().toJsonTree(siriNowPlayingResult("MUSIC", player)).asJsonObject
        assertTrue(result.get("has_track").asBoolean)
        val track = result.getAsJsonObject("track")
        assertEquals("Mahler", track.get("composer").asString)
        assertEquals(24, track.get("bit_depth").asInt)
        assertTrue(track.get("liked").asBoolean)
        assertTrue(!result.toString().contains("token=private"))
        assertTrue(!result.toString().contains("/private/library"))
        val playback = result.getAsJsonObject("playback")
        assertEquals(false, playback.get("is_playing").asBoolean)
        assertEquals(32.5f, playback.get("position_sec").asFloat, 0f)
    }

    @Test
    fun microphoneMeterGoesFromDarkToFullAndIgnoresBackgroundNoise() {
        assertEquals(0f, siriMicrophoneLevel(0f, .005f), 0f)
        assertEquals(0f, siriMicrophoneLevel(.015f, .01f), 0f)
        assertEquals(.5f, siriMicrophoneLevel(.03f, .005f), .001f)
        assertEquals(1f, siriMicrophoneLevel(.09f, .005f), 0f)
        assertEquals(1f, siriMicrophoneLevel(.3f, .01f), 0f)
    }

    @Test
    fun queuedRecordingSuppliesTheContinuationAfterTheRequiredSelection() {
        val edit = planSiriQueueInsert(listOf("A1", "A2", "A3", "A4"), 0, 3, true, emptySet(),
            listOf("B2"), listOf("B3", "B4"))
        assertEquals(SiriQueueInsert(3, true, listOf("B2", "B3", "B4")), edit)
        val plan = listOf("A1", "A2", "A3") + edit.remainingIds
        assertEquals(SiriQueueInsert(4, true, listOf("C1", "C2")),
            planSiriQueueInsert(plan, 1, 4, true, emptySet(), listOf("C1"), listOf("C2")))
    }

    @Test
    fun ordinaryPlaybackQueuesAfterTheCurrentCompositionAndKeepsTheRest() {
        val current = listOf("A1", "A2", "A3", "D1")
        assertEquals(SiriQueueInsert(3, false, listOf("B1", "D1")),
            planSiriQueueInsert(current, 1, null, false, setOf("A1", "A2", "A3"),
                listOf("B1"), listOf("B2")))
    }

    @Test
    fun oldVideoTabResumesUnderMore() {
        val detail = SavedStackEntry("old-video-detail", "ios5_video_browse?device=test", "Video folder")
        val video = SavedStackEntry("old-videos", Ios5Routes.VIDEOS, "视频")
        val oldState = SavedUiState(activeTab = Ios5Routes.VIDEOS,
            tabStacks = mapOf(Ios5Routes.VIDEOS to listOf(video, detail)))
        val (state, migrated) = normalizeUiState(oldState)
        assertTrue(migrated)
        assertEquals(Ios5Routes.MORE, state.activeTab)
        assertEquals(listOf(Ios5Routes.MORE, video.route, detail.route),
            state.tabStacks?.get(Ios5Routes.MORE)?.map { it.route })
    }

    @Test
    fun toolHintModesDoNotChangeTheAnswerTool() {
        val template = "Tools:\n- display_or_speak(text, speak=true)\n{{VOICE_GUIDANCE}}"
        for (mode in SiriToolHintMode.entries) {
            val prompt = siriPrompt(template, mode)
            assertTrue(prompt.contains("- display_or_speak(text, speak=true)"))
            assertTrue(!prompt.contains("{{VOICE_GUIDANCE}}"))
        }
        val command = requireNotNull(parseSiriCommand("""{"announce":true,"done":true}""")).json
        assertTrue(SiriToolHintMode.AI.shouldAnnounce(command))
        assertTrue(!SiriToolHintMode.AI.shouldAnnounce(null))
        assertTrue(!SiriToolHintMode.OFF.shouldAnnounce(command))
        assertTrue(SiriToolHintMode.ON.shouldAnnounce(null))
    }

    @Test
    fun repliesSpeakByDefaultAndCanDisplaySilently() {
        fun reply(json: String) = parseSiriReply(JsonParser.parseString(json).asJsonObject)
        assertEquals(SiriReply("这是马勒的作品。", true), reply("""{"text":"这是马勒的作品。"}"""))
        assertEquals(SiriReply("请看曲目列表。", false), reply("""{"text":"请看曲目列表。","speak":false}"""))
        assertThrows(IllegalArgumentException::class.java) {
            reply("""{"text":"无效参数","speak":"false"}""")
        }
    }

    @Test
    fun acceptsPreambleAndOneToolCallWithoutSpeakingJson() {
        val response = """我来找肖邦那首雨滴前奏曲。

            ```json
            {"action":"search","args":{"query":"Chopin&(Raindrop|Prelude No. 15|Op. 28 No. 15)"}}
            ```
        """.trimIndent()
        val parsed = requireNotNull(parseSiriCommand(response))
        assertEquals("我来找肖邦那首雨滴前奏曲。", parsed.preamble)
        assertEquals("search", parsed.json.get("action").asString)
        assertEquals("Chopin&(Raindrop|Prelude No. 15|Op. 28 No. 15)",
            parsed.json.getAsJsonObject("args").get("query").asString)
        assertNull(parseSiriCommand(response + """{"action":"listen","args":{}}"""))
    }

    @Test
    fun parsesMixedToolBatchesInOrderAndResolvesHintOverrides() {
        val parsed = requireNotNull(parseSiriCommand(
            """{"show_hint":false,"calls":[
                {"action":"get_now_playing","args":{}},
                {"action":"search","args":{"query":"Mahler"},"show_hint":true},
                {"action":"display_or_speak","args":{"text":"找到这首曲子了。"}},
                {"action":"play_tracks","args":{"track_ids":["ab12cd"]}}
            ]}""",
        ))
        assertEquals(listOf("get_now_playing", "search", "display_or_speak", "play_tracks"),
            parsed.calls.map { it.action })
        assertEquals(listOf(false, true, false, false), parsed.calls.map { it.showHint })
        assertEquals("ab12cd", parsed.calls.last().args.getAsJsonArray("track_ids")[0].asString)
    }

    @Test
    fun rejectsMalformedBatchesAndCallsAfterATerminalTool() {
        assertNull(parseSiriCommand("""{"calls":[]}"""))
        assertNull(parseSiriCommand(
            """{"calls":[{"action":"listen","args":{}},{"action":"get_now_playing","args":{}}]}""",
        ))
        assertNull(parseSiriCommand("""{"calls":[{"action":"get_now_playing","args":null}]}"""))
        val calls = List(9) { """{"action":"get_now_playing","args":{}}""" }.joinToString(",")
        assertNull(parseSiriCommand("""{"calls":[$calls]}"""))
    }

    @Test
    fun searchExpressionsRespectPrecedenceAndRejectIncompleteSyntax() {
        val songs = listOf(
            Song("1", "Prelude No. 15", "Chopin", "Album", "", 240),
            Song("2", "Prelude No. 15", "Bach", "Album", "", 240),
            Song("3", "Raindrop", "Debussy", "Album", "", 240),
        )
        val library = SiriLibrary(songs, false, { true }, 0)
        fun titles(query: String): List<String> {
            val args = com.google.gson.JsonObject().apply { addProperty("query", query) }
            return searchEntries(library.search(args)).map { it.get("title").asString }
        }
        assertEquals(listOf("Prelude No. 15"), titles("Chopin&(Raindrop|Prelude No. 15|Op. 28 No. 15)"))
        assertEquals(listOf("Prelude No. 15", "Raindrop"), titles("Chopin&Prelude No. 15|Raindrop"))
        assertThrows(IllegalArgumentException::class.java) { titles("Chopin&(Raindrop|)") }
    }

    @Test
    fun alwaysOnIntroUsesTheFullSuiteWhenSiriStartsAtTheSecondMovement() = runBlocking {
        val tracks = listOf("Prélude", "Sarabande", "Toccata").mapIndexed { index, title ->
            Song("file:$index", "Pour le piano, suite: $title", "Haas", "Debussy", "", 240,
                albumId = "album", path = "/music/$index.flac")
        }
        val library = SiriLibrary(tracks, true, { true }, 2)
        val query = JsonParser.parseString("""{"query":"Sarabande","expand":true}""").asJsonObject
        val id = searchEntries(library.search(query)).single().get("id").asString
        val selected = library.selection(JsonParser.parseString("""{"track_ids":["$id"]}""").asJsonObject).single()
        val queue = listOf(selected) + library.continuation(selected)
        assertEquals(tracks.drop(1), queue)
        val album = tracks.reversed() + tracks.first().copy(id = "missing", path = "/music/1a.flac",
            title = "Unrelated", available = false)
        val groups = queue.map { song ->
            requireNotNull(resolveIntroGroup(song, SongIntroPrefs().briefMinorIntro) {
                resolveAlbumIntroGroup(it, album, true, 2) { true }
            })
        }
        assertEquals(listOf(1, 2), groups.map { it.currentIndex })
        assertEquals("Pour le piano, suite", groups.first().majorTitle.trimEnd(':'))
        assertEquals(tracks, groups.first().items.map { it.song })
        assertEquals(groups.first().copy(currentIndex = 2), groups.last())

        val group = groups.first()
        val request = group.encodeIntroRequest(emptyList(), true, group.requestIndices().toList())
        val json = JsonParser.parseString(request.userJson).asJsonObject
        assertEquals(group.majorTitle, json.getAsJsonObject("composition").get("title").asString)
        assertEquals(listOf("Prélude", "Sarabande", "Toccata"),
            json.getAsJsonArray("movements").map { it.asJsonObject.get("title").asString })
        assertEquals(listOf(0, 1, 2), request.idToMovementIndex.values.toList())
    }

    @Test
    fun groupedSearchUsesShortIdsAndResolvesTheWholeWorkInAlbumOrder() {
        val work = "Piano Concerto No. 3 in C minor, Op. 37"
        val songs = listOf("I. Allegro con brio", "II. Largo", "III. Rondo").mapIndexed { index, movement ->
            Song("/private/${index + 1}", "$work: $movement", "Soloist", "Concertos", "", 240,
                albumId = "album:concertos", composer = "Béethoven", trackNumber = index + 1, discNumber = 1)
        }
        val library = SiriLibrary(songs, false, { true }, 0)
        val query = JsonParser.parseString("""{"query":"Beethoven&(No. 3|Op. 37)"}""").asJsonObject
        val group = searchEntries(library.search(query)).single()
        val id = group.get("id").asString
        assertTrue(id.matches(Regex("[0-9a-z]{6}")))
        assertEquals("composition", group.get("type").asString)
        val selected = library.selection(JsonParser.parseString("""{"track_ids":["$id"]}""").asJsonObject)
        assertEquals(songs.map { it.id }, selected.map { it.id })
        query.addProperty("expand", true)
        assertEquals(3, searchEntries(library.search(query)).size)
        val window = JsonParser.parseString("""{"entry_id":"$id","before":"INF","after":"INF","expand":true,"limit":2}""").asJsonObject
        assertEquals(2, (library.albumEntries(window)["entries"] as List<*>).size)
        assertEquals(2, library.albumEntries(window)["next_offset"])
    }
    @Test
    fun searchGroupsAlbumsWithinArtistsAndPagesByEntry() {
        val songs = (1..27).map { index ->
            Song("track-$index", "Match $index", "Soloist", "Concertos", "", 240,
                albumId = "concertos", trackNumber = index)
        } + listOf(
            Song("encore", "Match encore", "Soloist", "Encores", "", 120, albumId = "encores"),
            Song("duet", "Match duet", "Duo", "Concertos", "", 120, albumId = "duo-concertos"),
        )
        val library = SiriLibrary(songs, false, { false }, 0)
        val args = JsonObject().apply { addProperty("query", "Match") }
        val first = library.search(args)
        val firstEntries = searchEntries(first)
        assertEquals(25, firstEntries.size)
        assertEquals(25, first["next_offset"])
        assertTrue(firstEntries.none { it.has("artist") || it.has("album") })

        args.addProperty("offset", 25)
        val second = library.search(args)
        assertEquals(listOf("Match 26", "Match 27", "Match encore", "Match duet"),
            searchEntries(second).map { it.get("title").asString })
        assertNull(second["next_offset"])
        val artists = Gson().toJsonTree(second).asJsonObject.getAsJsonArray("artists")
        assertEquals(listOf("Soloist", "Duo"), artists.map { it.asJsonObject.get("artist").asString })
        assertEquals(listOf("Concertos", "Encores"),
            artists[0].asJsonObject.getAsJsonArray("albums").map { it.asJsonObject.get("album").asString })

        args.addProperty("limit", 1)
        assertEquals(1, searchEntries(library.search(args)).size)
        assertEquals(26, library.search(args)["next_offset"])
    }

    @Test
    fun randomSearchShufflesAllMatchesBeforeTakingAPage() {
        val songs = (1..60).map { index ->
            Song("track-$index", "Track $index", "Soloist", "Concertos", "", 240,
                albumId = "concertos", trackNumber = index)
        }
        val library = SiriLibrary(songs, false, { false }, 0, searchRandom = Random(31))
        val args = JsonParser.parseString("""{"query":"","random":true}""").asJsonObject
        val seeds = Random(31)
        val expected = songs.shuffled(Random(seeds.nextLong())).map { it.title }
        val first = library.search(args)
        assertEquals(expected.take(25), searchEntries(first).map { it.get("title").asString })
        assertEquals(25, first["next_offset"])

        args.addProperty("offset", 25)
        assertEquals(expected.drop(25).take(25), searchEntries(library.search(args)).map { it.get("title").asString })

        args.addProperty("offset", 0)
        val refreshed = songs.shuffled(Random(seeds.nextLong())).take(25).map { it.title }
        assertEquals(refreshed, searchEntries(library.search(args)).map { it.get("title").asString })

        args.addProperty("query", "Track 60")
        assertEquals(listOf("Track 60"), searchEntries(library.search(args)).map { it.get("title").asString })
    }

    @Test
    fun remoteLookupsRefreshBeforeReturningResultsAndKeepPlayableAliases() {
        val local = Song("local", "Track Local", "Artist", "Album", "", 60, albumId = "same")
        val stream = local.copy(id = "remote:nas:1", title = "Track Stream", streamUrl = RemoteUrls.music("nas", "1"))
        val download = stream.copy(id = "remote:nas:2", title = "Track Download", streamUrl = "file:///music/2")
        val missing = download.copy(id = "remote:nas:3", available = false)
        val tracks = listOf(stream, missing, download)
        val album = RemoteAlbumGroup("remote-album:nas:same", "Album", "Artist", "", tracks, mergeTitles = false)
        val device = RemoteDeviceLibrary("nas", "NAS", "host", 80, true, 1L, songs = tracks, albums = listOf(album))
        var devices = listOf(device)
        val library = SiriLibrary(listOf(local), true, { false }, 0) { devices }
        val query = JsonParser.parseString("""{"query":"Track","expand":true}""").asJsonObject
        val entries = searchEntries(library.withPlayableMusic { search(query) })
        assertEquals(listOf(local.title, stream.title, download.title), entries.map { it["title"].asString })
        assertTrue(library.continuation(local).isEmpty())
        assertEquals(listOf(download), library.continuation(stream))
        val streamId = entries[1]["id"].asString
        val downloadId = entries[2]["id"].asString
        val result = library.withPlayableMusic {
            search(query).also { devices = listOf(device.copy(online = false)) }
        }
        assertEquals(listOf(local.title, download.title), searchEntries(result).map { it["title"].asString })
        val window = JsonParser.parseString("""{"entry_id":"$downloadId"}""").asJsonObject
        assertEquals(1, (library.withPlayableMusic { albumEntries(window) }["entries"] as List<*>).size)
        val play = JsonParser.parseString("""{"track_ids":["$streamId"]}""").asJsonObject
        assertThrows(IllegalArgumentException::class.java) { library.withPlayableMusic { selection(play) } }
        devices = listOf(device.copy(cacheOnly = true, relay = true))
        assertEquals(listOf(stream), library.withPlayableMusic { selection(play) })
        devices = emptyList()
        assertEquals(1, searchEntries(library.withPlayableMusic { search(query) }).size)
    }

    private fun searchEntries(result: Map<String, Any?>): List<JsonObject> =
        Gson().toJsonTree(result).asJsonObject.getAsJsonArray("artists").flatMap { artist ->
            artist.asJsonObject.getAsJsonArray("albums").flatMap { album ->
                album.asJsonObject.getAsJsonArray("entries").map { it.asJsonObject }
            }
        }

}

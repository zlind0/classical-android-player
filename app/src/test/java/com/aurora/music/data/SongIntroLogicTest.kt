package com.aurora.music.data

import com.aurora.music.data.remote.ChatMessage
import com.aurora.music.model.Song
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SongIntroLogicTest {

    @Test
    fun songIntroPrefs_briefMinorIntroEnabledByDefault() {
        assertTrue(SongIntroPrefs().briefMinorIntro)
    }

    @Test
    fun introLookupFailureDoesNotFallBackToStandaloneTitle() = kotlinx.coroutines.runBlocking {
        val song = Song("1", "Suite: II", "", "Album", "", 60)
        val failure = IllegalStateException("Library unavailable")
        val result = runCatching { resolveIntroGroup(song, true) { throw failure } }
        assertEquals(failure, result.exceptionOrNull())
        assertNull(resolveIntroGroup(song, false) { throw failure })
        assertNull(resolveIntroGroup(song, true) { null })
    }

    @Test
    fun lateMovementKeepsItsWorkAndAbsoluteIndex() {
        val items = (0..105).map { MinorEntry(Song("$it", "Suite: $it", "", "Album", "", 60), "$it") }
        val group = MajorGroup("album", "Suite", 102, items)
        assertEquals(100..105, group.requestIndices())
        assertEquals(0..99, group.copy(currentIndex = 99).requestIndices())
    }

    @Test
    fun nextModeOnClick_cyclesThreeStates() {
        assertEquals(SongIntroMode.ONCE, nextModeOnClick(SongIntroMode.OFF))
        assertEquals(SongIntroMode.ALWAYS_ON, nextModeOnClick(SongIntroMode.ONCE))
        assertEquals(SongIntroMode.OFF, nextModeOnClick(SongIntroMode.ALWAYS_ON))
    }

    @Test
    fun resolveMajorityTag_picksMostFrequent_breaksTiesByLexicographicalFilename() {
        val tracks = listOf(
            TrackId3("02_mov2.flac", "M2", "Artist B", "Album A", "Beethoven", ""),
            TrackId3("01_mov1.flac", "M1", "Artist A", "Album A", "", "Karajan"),
            TrackId3("03_mov3.flac", "M3", "Artist B", "Album A", "Ludwig van Beethoven", "Bernstein"),
            TrackId3("04_mov4.flac", "M4", "Artist A", "Album B", "Beethoven", "Karajan"),
        )
        // Artist A (2票) vs Artist B (2票) -> 按文件名字母序 01_mov1.flac 靠前，选 Artist A
        assertEquals("Artist A", resolveMajorityTag(tracks) { it.artist })
        // Album A (3票) vs Album B (1票) -> 多数胜出
        assertEquals("Album A", resolveMajorityTag(tracks) { it.album })
        // Beethoven (2票) vs Ludwig van Beethoven (1票) vs 空(忽略)
        assertEquals("Beethoven", resolveMajorityTag(tracks) { it.composer })
        // Karajan (2票) vs Bernstein (1票)
        assertEquals("Karajan", resolveMajorityTag(tracks) { it.albumArtist })

        val comp = resolveCompositionId3("Symphony No. 5", tracks)
        assertEquals("Symphony No. 5", comp.title)
        assertEquals("Artist A", comp.artist)
        assertEquals("Album A", comp.album)
        assertEquals("Beethoven", comp.composer)
        assertEquals("Karajan", comp.albumArtist)
    }

    @Test
    fun encodeIntroJsonRequest_singleTrackHasCompositionOnlyAndFiveFields() {
        val comp = CompositionId3(
            title = "Clair de lune",
            artist = "Michelangeli",
            album = "Debussy",
            composer = "Claude Debussy",
            albumArtist = "Arturo Benedetti Michelangeli",
        )
        val encoded = encodeIntroJsonRequest(
            composition = comp,
            needComposition = true,
            missingMovements = emptyList(),
            random = Random(42),
        )
        assertTrue(encoded.idToMovementIndex.isEmpty())
        val obj = JsonParser.parseString(encoded.userJson).asJsonObject
        assertTrue(obj.get("need_composition").asBoolean)
        assertFalse(obj.has("movements"))
        val cObj = obj.getAsJsonObject("composition")
        assertEquals("Clair de lune", cObj.get("title").asString)
        assertEquals("Michelangeli", cObj.get("artist").asString)
        assertEquals("Debussy", cObj.get("album").asString)
        assertEquals("Claude Debussy", cObj.get("composer").asString)
        assertEquals("Arturo Benedetti Michelangeli", cObj.get("albumartist").asString)
        assertFalse(cObj.has("duration_sec"))
        assertFalse(obj.has("major"))
        assertFalse(obj.has("minor"))
    }

    @Test
    fun encodeIntroJsonRequest_multiMovementUsesRandom4CharIdsAndCapsAt100() {
        val comp = CompositionId3("Goldberg Variations", "Glenn Gould", "Bach", "J.S. Bach", "Glenn Gould")
        val movements = (0 until 105).map { i -> i to "Variation ${i + 1}" }
        val encoded = encodeIntroJsonRequest(
            composition = comp,
            needComposition = true,
            missingMovements = movements,
            random = Random(123),
        )
        assertEquals(MAX_INTRO_MOVEMENTS, encoded.idToMovementIndex.size)
        val obj = JsonParser.parseString(encoded.userJson).asJsonObject
        val arr = obj.getAsJsonArray("movements")
        assertEquals(100, arr.size())
        val seenIds = HashSet<String>()
        arr.forEachIndexed { idx, el ->
            val id = el.asJsonObject.get("id").asString
            assertEquals(4, id.length)
            assertTrue(id.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' })
            assertTrue(seenIds.add(id))
            assertEquals(idx, encoded.idToMovementIndex[id])
        }
    }

    @Test
    fun parseIntroJsonResponse_supportsObjectArrayFenceAndTrailingComma() {
        val standard = parseIntroJsonResponse(
            """{"composition":"作品总览。","movements":{"aB3z":"第一乐章。","K9mQ":"第二乐章。"}}""",
        )
        assertEquals("作品总览。", standard.composition)
        assertEquals(mapOf("aB3z" to "第一乐章。", "K9mQ" to "第二乐章。"), standard.movements)

        val fencedWithNoise = parseIntroJsonResponse(
            """
            好的，以下是 JSON：
            ```json
            {
              "composition": "**贝多芬**第五交响曲。",
              "movements": [
                {"id": "aB3z", "intro": "命运敲门动机。"},
                {"id": "K9mQ", "text": "抒情变奏主题。"},
              ],
            }
            ```
            """.trimIndent(),
        )
        assertEquals("贝多芬第五交响曲。", fencedWithNoise.composition)
        assertEquals("命运敲门动机。", fencedWithNoise.movements["aB3z"])
        assertEquals("抒情变奏主题。", fencedWithNoise.movements["K9mQ"])

        val singleOnly = parseIntroJsonResponse("""{"composition":"月光曲导赏。"}""")
        assertEquals("月光曲导赏。", singleOnly.composition)
        assertTrue(singleOnly.movements.isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun parseIntroJsonResponse_emptyThrows() {
        parseIntroJsonResponse("""{"composition":"","movements":{}}""")
    }

    @Test
    fun compositionSectionsRoundTripAndDeduplicateAcrossWorks() {
        val parsed = parseIntroJsonResponse(
            """
            {
              "composition": [
                {"type":"era","keyword":" Germany, 1723 ","text":"时代背景。"},
                {"type":"composer","keyword":"Bach,38","text":"作曲家介绍。"},
                {"type":"work_series","keyword":"French Suites","text":"法国组曲介绍。"},
                {"type":"instrument","keyword":"harpsichord","text":"乐器介绍。"}
              ],
              "movements":{"abcd":"乐章介绍。"}
            }
            """.trimIndent(),
        )
        val sections = parsed.requireCompositionSections()
        val composer = sections.introComposer()
        assertEquals("bach", composer)
        assertEquals("germany,1720", sections[0].keyword)
        assertEquals("bach,30", sections[1].keyword)
        assertEquals("乐章介绍。", parsed.movements["abcd"])
        assertEquals(sections, decodeIntroSections(encodeIntroSections(sections)))
        assertTrue(decodeIntroSections("旧版作品介绍。").isEmpty())

        val heard = sections.map { it.topic(composer, "French Suite No.4") }.associateWith { 0L }
        assertTrue(sections.none { shouldPlayIntroSection(heard[it.topic(composer, "French Suite No.5")], 0L, 30) })
        assertTrue(shouldPlayIntroSection(heard[sections[2].copy(keyword = "goldberg variations").topic(composer, "BWV 988")], 0L, 30))
        assertTrue(shouldPlayIntroSection(heard[sections[1].copy(keyword = "bach,50").topic(composer, "BWV 988")], 0L, 30))
    }

    @Test
    fun repeatIntervalExpiresAtBoundaryAndZeroAllowsImmediateReplay() {
        val playedAt = 60_000L
        for (minutes in INTRO_REPEAT_INTERVAL_OPTIONS.filter { it > 0 }) {
            val eligibleAt = playedAt + minutes * 60_000L
            assertFalse(shouldPlayIntroSection(playedAt, eligibleAt - 1, minutes))
            assertTrue(shouldPlayIntroSection(playedAt, eligibleAt, minutes))
        }
        assertTrue(shouldPlayIntroSection(playedAt, playedAt, 0))
        assertTrue(shouldPlayIntroSection(null, playedAt, 1800))
    }

    @Test
    fun seriesTitlesAreScopedByComposerAndMissingKeywordsByWork() {
        val series = IntroSection("work_series", "symphony no.5", "作品介绍。")
        assertTrue(series.topic("beethoven", "one") != series.topic("mahler", "two"))
        val unknown = IntroSection("era", null, "时代介绍。")
        assertTrue(unknown.topic(null, "two") != unknown.topic(null, "one"))
    }

    @Test
    fun updateActiveCompositionOnManualSkip_preservesSameCompositionClearsOtherwise() {
        val s1 = Song("1", "Sym 5: I", "A", "Alb", "", 100, albumId = "alb1")
        val s2 = Song("2", "Sym 5: II", "A", "Alb", "", 100, albumId = "alb1")
        val s3 = Song("3", "Sym 7: I", "A", "Alb", "", 100, albumId = "alb1")
        val g1 = MajorGroup("alb1", "Sym 5", 0, listOf(MinorEntry(s1, "I"), MinorEntry(s2, "II")))
        val g2 = MajorGroup("alb1", "Sym 7", 0, listOf(MinorEntry(s3, "I")))

        val active = g1.majorKey
        assertNotNull(updateActiveCompositionOnManualSkip(g1.copy(currentIndex = 1), active))
        assertNull(updateActiveCompositionOnManualSkip(g2, active))
        assertNull(updateActiveCompositionOnManualSkip(null, active))
    }

    @Test
    fun majorKeyStoreEncoding_roundTripsAndRejectsBadInput() {
        val key = MajorKey("album-1", "Symphony No. 5")
        assertEquals(key, decodeMajorKeyForStore(key.encodeForStore()))
        assertNull(decodeMajorKeyForStore(null))
        assertNull(decodeMajorKeyForStore(""))
        assertNull(decodeMajorKeyForStore("no-separator"))
    }

    @Test
    fun shouldTriggerPrefetch_respectsLeadWindowAndGuards() {
        assertFalse(shouldTriggerPrefetch(false, false, false, false, true, 180_000, 150_000, 60))
        assertFalse(shouldTriggerPrefetch(true, true, false, false, true, 180_000, 150_000, 60))
        assertFalse(shouldTriggerPrefetch(true, false, true, false, true, 180_000, 150_000, 60))
        assertFalse(shouldTriggerPrefetch(true, false, false, true, true, 180_000, 150_000, 60))
        assertFalse(shouldTriggerPrefetch(true, false, false, false, false, 180_000, 150_000, 60))

        // 剩 90 秒 > 60 秒提前量：未进入窗口
        assertFalse(shouldTriggerPrefetch(true, false, false, false, true, 180_000, 90_000, 60))
        // 剩 60 秒 <= 60 秒：触发
        assertTrue(shouldTriggerPrefetch(true, false, false, false, true, 180_000, 120_000, 60))
        // 整曲短于 60 秒（30 秒）：起播即触发
        assertTrue(shouldTriggerPrefetch(true, false, false, false, true, 30_000, 0, 60))
        // 自定义 15 秒：剩 20 秒不触发，剩 15 秒触发
        assertFalse(shouldTriggerPrefetch(true, false, false, false, true, 180_000, 160_000, 15))
        assertTrue(shouldTriggerPrefetch(true, false, false, false, true, 180_000, 165_000, 15))
    }

    @Test
    fun formatLocalPrompt_singleAndMultiTurn() {
        val single = formatLocalPrompt(
            listOf(
                ChatMessage("system", "系统提示"),
                ChatMessage("user", "标题：Test"),
            ),
        )
        assertEquals("系统提示\n\n标题：Test", single)

        val multi = formatLocalPrompt(
            listOf(
                ChatMessage("system", "系统提示"),
                ChatMessage("user", "M1"),
                ChatMessage("assistant", "A1"),
                ChatMessage("user", "M2"),
            ),
        )
        assertTrue(multi.startsWith("系统提示\n\n【前序介绍对话】"))
        assertTrue(multi.contains("用户：M1"))
        assertTrue(multi.contains("助手：A1"))
        assertTrue(multi.endsWith("【当前请求】\nM2"))
    }

    @Test
    fun splitSentencesForTts_splitsCleanly() {
        val text = "第一句介绍。第二句继续！最后一句"
        val parts = splitSentencesForTts(text)
        assertEquals(listOf("第一句介绍。", "第二句继续！", "最后一句"), parts)
    }

    @Test
    fun findMajorGroup_resolvesOperaActWithLiveOrStoredRows() {
        val tracks = listOf(
            Song("1", "Orfeo ed Euridice: Atto primo. Pantomima", "Herbert von Karajan", "13-Opera", "", 137, albumId = "album::13-opera"),
            Song("2", "Orfeo ed Euridice: Atto primo. Aria: \"Chiamo il mio ben cosi\" (Orfeo)", "Herbert von Karajan", "13-Opera", "", 448, albumId = "album::13-opera"),
            Song("30", "Die lustige Witwe: Erster Akt. Introduktion", "Herbert von Karajan", "13-Opera", "", 200, albumId = "album::13-opera"),
            Song("66", "Die lustige Witwe: Dritter Akt. Duett: \"Lippen schweigen\" (Danilo, Hanna)", "Herbert von Karajan", "13-Opera", "", 151, albumId = "album::13-opera"),
            Song("69", "Ein Morgen, ein Mittag, ein Abend in Wien: Overture", "Herbert von Karajan", "13-Opera", "", 531, albumId = "album::13-opera"),
            Song("70", "Leichte Kavallerie: Ouvertüre", "Herbert von Karajan", "13-Opera", "", 459, albumId = "album::13-opera"),
            Song("72", "Die Schöne Galathée: Ouvertüre", "Herbert von Karajan", "13-Opera", "", 450, albumId = "album::13-opera"),
            Song("73", "Banditenstreiche: Ouvertüre", "Herbert von Karajan", "13-Opera", "", 429, albumId = "album::13-opera"),
            Song("74", "Dichter und Bauer: Ouvertüre", "Herbert von Karajan", "13-Opera", "", 589, albumId = "album::13-opera"),
            Song("75", "Die Fledermaus: Erster Akt. Ouvertüre", "Herbert von Karajan", "13-Opera", "", 481, albumId = "album::13-opera"),
            Song("76", "Die Fledermaus: Erster Akt. Nr. 1 Introduktion: \"Täubchen, das entflattert ist\" (Alfred)", "Herbert von Karajan", "13-Opera", "", 65, albumId = "album::13-opera"),
            Song("77", "Die Fledermaus: Erster Akt. \"Da schreibt meine Schwester Ida\" (Adele, Alfred, Rosalinde)", "Herbert von Karajan", "13-Opera", "", 340, albumId = "album::13-opera"),
            Song("78", "Die Fledermaus: Erster Akt. Nr. 2 Terzett: \"Nein, mit solchen Advokaten\" (Eisenstein, Rosalinde, Blind, Falke)", "Herbert von Karajan", "13-Opera", "", 298, albumId = "album::13-opera"),
            Song("79", "Die Fledermaus: Erster Akt. Nr. 3 Duett: \"Komm mit mir zum Souper\" (Falke, Eisenstein, Rosalinde, Adele)", "Herbert von Karajan", "13-Opera", "", 288, albumId = "album::13-opera"),
            Song("85", "Die Fledermaus: Zweiter Akt. Nr. 6 Introduktion: \"Ein Souper heut' uns winkt\" (Chor)", "Herbert von Karajan", "13-Opera", "", 247, albumId = "album::13-opera"),
            Song("86", "Die Fledermaus: Zweiter Akt. Nr. 7 Couplet: \"Ich lade gern mir Gäste ein\" (Orlofsky)", "Herbert von Karajan", "13-Opera", "", 254, albumId = "album::13-opera"),
            Song("104", "Die Fledermaus: Dritter Akt. Nr. 12 Entr' acte", "Herbert von Karajan", "13-Opera", "", 56, albumId = "album::13-opera"),
        )
        val ouverture = tracks[9]
        val terzett = tracks[12]

        val liveGroup = resolveAlbumIntroGroup(terzett, tracks, true, 2) { true }
        assertNotNull(liveGroup)
        assertEquals("Die Fledermaus: Erster Akt.", liveGroup!!.majorTitle)
        assertEquals(5, liveGroup.items.size)
        assertEquals(3, liveGroup.currentIndex)

        val liveOuverture = resolveAlbumIntroGroup(ouverture, tracks, true, 2) { true }
        assertNotNull(liveOuverture)
        assertEquals("Die Fledermaus: Erster Akt.", liveOuverture!!.majorTitle)
        assertEquals(0, liveOuverture.currentIndex)

        val precomputed = parseMergeJson(buildMergeJson(tracks))
        val fromTable = findMajorGroup(precomputed, tracks, terzett)
        assertEquals(liveGroup, fromTable)
    }

    @Test
    fun resolveIntroRingState_coversAllModesAndStates() {
        assertEquals(
            SongIntroRingState.SOLID,
            resolveIntroRingState(SongIntroState(mode = SongIntroMode.OFF)),
        )
        assertEquals(
            SongIntroRingState.SPINNING,
            resolveIntroRingState(
                SongIntroState(mode = SongIntroMode.ONCE, busy = true, requesting = true),
            ),
        )
        assertEquals(
            SongIntroRingState.SOLID,
            resolveIntroRingState(
                SongIntroState(mode = SongIntroMode.ONCE, busy = true, speaking = true, requesting = false),
            ),
        )
        assertEquals(
            SongIntroRingState.SPINNING,
            resolveIntroRingState(
                SongIntroState(
                    mode = SongIntroMode.ALWAYS_ON,
                    busy = true,
                    speaking = true,
                    requesting = true,
                ),
            ),
        )
        assertEquals(
            SongIntroRingState.SPINNING,
            resolveIntroRingState(
                SongIntroState(mode = SongIntroMode.ALWAYS_ON, nextRequesting = true),
            ),
        )
        assertEquals(
            SongIntroRingState.SOLID,
            resolveIntroRingState(
                SongIntroState(
                    mode = SongIntroMode.ALWAYS_ON,
                    busy = true,
                    speaking = true,
                    requesting = false,
                    nextCached = false,
                ),
            ),
        )
        assertEquals(
            SongIntroRingState.SOLID,
            resolveIntroRingState(
                SongIntroState(mode = SongIntroMode.ALWAYS_ON, busy = false, nextCached = true),
            ),
        )
        assertEquals(
            SongIntroRingState.NONE,
            resolveIntroRingState(
                SongIntroState(
                    mode = SongIntroMode.ALWAYS_ON,
                    busy = false,
                    requesting = false,
                    nextRequesting = false,
                    nextCached = false,
                ),
            ),
        )
        assertEquals(
            SongIntroRingState.SPINNING,
            resolveIntroRingState(
                SongIntroState(
                    mode = SongIntroMode.ALWAYS_ON,
                    nextRequesting = true,
                    nextCached = true,
                ),
            ),
        )
    }
}

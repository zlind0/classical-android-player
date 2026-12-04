package com.aurora.music.data

import com.aurora.music.model.Song
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioChapterReaderTest {

    private fun le32(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun be64(v: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()

    private fun flacBlock(type: Int, last: Boolean, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val header = ((if (last) 0x80 else 0x00) or (type and 0x7F)).toByte()
        val len = payload.size
        out.write(header.toInt())
        out.write((len ushr 16) and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    private fun vorbisCommentPayload(comments: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "pod-test".toByteArray(Charsets.UTF_8)
        out.write(le32(vendor.size))
        out.write(vendor)
        out.write(le32(comments.size))
        for (c in comments) {
            val bytes = c.toByteArray(Charsets.UTF_8)
            out.write(le32(bytes.size))
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun flacStreamInfo(sampleRate: Int = 44100): ByteArray {
        val info = ByteArray(34)
        // Bytes 10..12 carry sample_rate (20 bits) in bits [0..19]
        info[10] = ((sampleRate ushr 12) and 0xFF).toByte()
        info[11] = ((sampleRate ushr 4) and 0xFF).toByte()
        info[12] = ((sampleRate and 0x0F) shl 4).toByte()
        return info
    }

    private fun flacBinaryCuesheet(offsetsSamples: List<Long>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ByteArray(128)) // media catalog number
        out.write(be64(0L)) // lead-in
        out.write(1) // is_cd = true
        out.write(ByteArray(258)) // reserved
        out.write(offsetsSamples.size)
        for ((idx, samples) in offsetsSamples.withIndex()) {
            out.write(be64(samples))
            out.write(idx + 1)
            out.write(ByteArray(12)) // ISRC
            out.write(0) // audio track flags
            out.write(ByteArray(13)) // reserved
            out.write(1) // 1 index point
            out.write(be64(0L)) // index offset relative to track
            out.write(1) // index point number 1
            out.write(ByteArray(3))
        }
        return out.toByteArray()
    }

    private fun oggPage(serial: Int, seq: Int, bos: Boolean, packet: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray(Charsets.US_ASCII))
        out.write(0) // stream_structure_version
        out.write(if (bos) 0x02 else 0x00)
        out.write(ByteArray(8)) // granule_position
        out.write(le32(serial))
        out.write(le32(seq))
        out.write(ByteArray(4)) // crc placeholder
        val segs = mutableListOf<Int>()
        var rem = packet.size
        while (rem >= 255) {
            segs.add(255)
            rem -= 255
        }
        segs.add(rem)
        out.write(segs.size)
        for (s in segs) out.write(s)
        out.write(packet)
        return out.toByteArray()
    }

    @Test
    fun readsFlacVorbisChapterTags() {
        val file = File.createTempFile("flac_chap", ".flac")
        try {
            val out = ByteArrayOutputStream()
            out.write("fLaC".toByteArray(Charsets.US_ASCII))
            out.write(flacBlock(0, false, flacStreamInfo()))
            out.write(
                flacBlock(
                    4,
                    true,
                    vorbisCommentPayload(
                        listOf(
                            "CHAPTER001=00:00:00.000",
                            "CHAPTER001NAME=Prelude",
                            "CHAPTER002=00:01:30.500",
                            "CHAPTER002NAME=Fugue",
                        ),
                    ),
                ),
            )
            file.writeBytes(out.toByteArray())

            val set = AudioChapterReader.readEmbedded(file, 180_000L, "Album")
            assertNotNull(set)
            assertEquals(2, set!!.tracks.size)
            assertEquals(0L, set.tracks[0].startMs)
            assertEquals(90_500L, set.tracks[0].endMs)
            assertEquals("Prelude", set.tracks[0].title)
            assertEquals(90_500L, set.tracks[1].startMs)
            assertEquals(180_000L, set.tracks[1].endMs)
            assertEquals("Fugue", set.tracks[1].title)
        } finally {
            file.delete()
        }
    }

    @Test
    fun readsFlacVorbisCuesheetAndBinaryCuesheetFallback() {
        val cueFile = File.createTempFile("flac_vcue", ".flac")
        val binFile = File.createTempFile("flac_bcue", ".flac")
        try {
            val cueText = """
                TITLE "Suite"
                FILE "ignored.flac" WAVE
                  TRACK 01 AUDIO
                    TITLE "Overture"
                    INDEX 01 00:00:00
                  TRACK 02 AUDIO
                    TITLE "Aria"
                    INDEX 01 00:10:00
            """.trimIndent()
            val outCue = ByteArrayOutputStream().apply {
                write("fLaC".toByteArray(Charsets.US_ASCII))
                write(flacBlock(0, false, flacStreamInfo()))
                write(flacBlock(4, true, vorbisCommentPayload(listOf("CUESHEET=$cueText"))))
            }
            cueFile.writeBytes(outCue.toByteArray())
            val setCue = AudioChapterReader.readEmbedded(cueFile, 25_000L, "Suite")
            assertNotNull(setCue)
            assertEquals(listOf("Overture", "Aria"), setCue!!.tracks.map { it.title })
            assertEquals(listOf(0L, 10_000L), setCue.tracks.map { it.startMs })

            val outBin = ByteArrayOutputStream().apply {
                write("fLaC".toByteArray(Charsets.US_ASCII))
                write(flacBlock(0, false, flacStreamInfo(44100)))
                write(flacBlock(5, true, flacBinaryCuesheet(listOf(0L, 441_000L))))
            }
            binFile.writeBytes(outBin.toByteArray())
            val setBin = AudioChapterReader.readEmbedded(binFile, 20_000L, "Disc")
            assertNotNull(setBin)
            assertEquals(listOf(0L, 10_000L), setBin!!.tracks.map { it.startMs })
            assertEquals(listOf("Disc (1)", "Disc (2)"), setBin.tracks.map { it.title })
        } finally {
            cueFile.delete()
            binFile.delete()
        }
    }

    @Test
    fun readsOggOpusChapters() {
        val file = File.createTempFile("opus_chap", ".opus")
        try {
            val opusHead = "OpusHead".toByteArray(Charsets.US_ASCII) + ByteArray(11)
            val tags = "OpusTags".toByteArray(Charsets.US_ASCII) + vorbisCommentPayload(
                listOf(
                    "CHAPTER001=00:00:00.000",
                    "CHAPTER001NAME=Intro",
                    "CHAPTER002=00:00:45.250",
                    "CHAPTER002NAME=Main",
                ),
            )
            val out = ByteArrayOutputStream().apply {
                write(oggPage(1, 0, true, opusHead))
                write(oggPage(1, 1, false, tags))
            }
            file.writeBytes(out.toByteArray())
            val set = AudioChapterReader.readEmbedded(file, 90_000L, "Opus Album")
            assertNotNull(set)
            assertEquals(listOf("Intro", "Main"), set!!.tracks.map { it.title })
            assertEquals(listOf(0L, 45_250L), set.tracks.map { it.startMs })
        } finally {
            file.delete()
        }
    }

    @Test
    fun indexesExternalCueStemGb18030AndSkipsMultiFile() {
        val dir = kotlin.io.path.createTempDirectory("cue_test").toFile()
        try {
            val flac = File(dir, "Symphony.flac").apply { writeBytes(byteArrayOf(0)) }
            val cue = File(dir, "Symphony.cue")
            val gb = runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
            val gbContent = """
                PERFORMER "指挥家"
                TITLE "交响曲"
                FILE "WrongName.wav" WAVE
                  TRACK 01 AUDIO
                    TITLE "第一乐章"
                    INDEX 01 00:00:00
                  TRACK 02 AUDIO
                    TITLE "第二乐章"
                    INDEX 01 01:02:00
            """.trimIndent()
            cue.writeBytes(gbContent.toByteArray(gb))

            val indexed = CueParser.indexDirectory(dir, listOf(flac)) { 120_000L }
            val set = indexed[flac.absolutePath]
            assertNotNull(set)
            assertEquals("交响曲", set!!.albumMeta.title)
            assertEquals(listOf("第一乐章", "第二乐章"), set.tracks.map { it.title })
            assertEquals(listOf(0L, 62_000L), set.tracks.map { it.startMs })

            // Multi-FILE CUE with 1 track per FILE must not expand into fake chapters.
            val dir2 = kotlin.io.path.createTempDirectory("cue_multi").toFile()
            try {
                val f1 = File(dir2, "01.flac").apply { writeBytes(byteArrayOf(0)) }
                val f2 = File(dir2, "02.flac").apply { writeBytes(byteArrayOf(0)) }
                File(dir2, "disc.cue").writeText(
                    """
                    FILE "01.flac" WAVE
                      TRACK 01 AUDIO
                        TITLE "One"
                        INDEX 01 00:00:00
                    FILE "02.flac" WAVE
                      TRACK 02 AUDIO
                        TITLE "Two"
                        INDEX 01 00:00:00
                    """.trimIndent(),
                )
                val multi = CueParser.indexDirectory(dir2, listOf(f1, f2)) { 60_000L }
                assertTrue(multi.isEmpty())
            } finally {
                dir2.deleteRecursively()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun albumTrackComparatorTieBreaksByClipStartMs() {
        val ch2 = Song(
            id = "2", title = "Part B", artist = "A", album = "X", artworkUrl = "",
            durationSec = 10, path = "/music/disc.m4a", trackNumber = 2, discNumber = 1, clipStartMs = 5000L,
        )
        val ch1 = Song(
            id = "1", title = "Part A", artist = "A", album = "X", artworkUrl = "",
            durationSec = 5, path = "/music/disc.m4a", trackNumber = 1, discNumber = 1, clipStartMs = 0L,
        )
        val ch3 = Song(
            id = "3", title = "Part C", artist = "A", album = "X", artworkUrl = "",
            durationSec = 5, path = "/music/disc.m4a", trackNumber = 0, discNumber = 1, clipStartMs = 15000L,
        )
        val byPath = listOf(ch3, ch2, ch1).sortedWith(albumTrackComparator(pathFirst = true))
        assertEquals(listOf("1", "2", "3"), byPath.map { it.id })

        val byTag = listOf(ch3, ch2, ch1).sortedWith(albumTrackComparator(pathFirst = false))
        assertEquals(listOf("1", "2", "3"), byTag.map { it.id })
    }
}

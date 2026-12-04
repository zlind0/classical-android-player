package com.aurora.music.data

import com.aurora.music.data.audiobook.Mp4ChapterReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 统一读取音频文件中的分轨/章节信息：
 * 1. 同目录外置 `.cue`（支持 UTF-8 / UTF-16 / GB18030 / ISO-8859-1）
 * 2. MP4 / M4A / M4B 内嵌章节（QuickTime `tref/chap` 或 Nero `chpl` v0/v1）
 * 3. FLAC 内嵌章节（Vorbis Comment `CUESHEET` / `CHAPTERnnn` / 二进制 `CUESHEET` 元数据块）
 * 4. Ogg / Opus / Vorbis 内嵌章节（`OpusTags` / `\x03vorbis` 里的 `CUESHEET` / `CHAPTERnnn`）
 *
 * 只有有效章节数 >= 2 时才拆分；单个章节或无章节返回 null。
 */
data class ChapterTrack(
    val startMs: Long,
    val endMs: Long,
    val title: String,
    val artist: String = "",
    val trackNumber: Int = 0,
)

data class CueAlbumMeta(
    val title: String = "",
    val artist: String = "",
    val genre: String = "",
    val composer: String = "",
    val year: Int = 0,
    val discNumber: Int = 0,
)

data class ChapterSet(
    val tracks: List<ChapterTrack>,
    val albumMeta: CueAlbumMeta = CueAlbumMeta(),
    val cuePath: String = "",
    val cueMtime: Long = 0L,
    val cueSize: Long = 0L,
)

object AudioChapterReader {

    val EMBEDDED_CHAPTER_EXTENSIONS = setOf("m4a", "m4b", "mp4", "flac", "ogg", "oga", "opus")

    fun readEmbedded(file: File, fileDurationMs: Long, fallbackTitle: String): ChapterSet? {
        val ext = file.extension.lowercase()
        if (ext !in EMBEDDED_CHAPTER_EXTENSIONS) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                readEmbedded(raf.channel, ext, fileDurationMs, fallbackTitle)
            }
        }.getOrNull()
    }

    fun readEmbedded(
        channel: FileChannel,
        ext: String,
        fileDurationMs: Long,
        fallbackTitle: String,
    ): ChapterSet? {
        val lower = ext.lowercase()
        val raw: RawChapterResult? = when (lower) {
            "m4a", "m4b", "mp4" -> {
                val list = Mp4ChapterReader.read(channel)
                if (list.size >= 2) {
                    RawChapterResult(
                        tracks = list.mapIndexed { idx, ch ->
                            RawChapter(ch.startMs, ch.title, trackNumber = idx + 1)
                        },
                    )
                } else null
            }
            "flac" -> FlacChapterReader.read(channel)
            "ogg", "oga", "opus" -> OggChapterReader.read(channel)
            else -> null
        }
        return finalizeChapters(raw, fileDurationMs, fallbackTitle)
    }

    internal data class RawChapter(
        val startMs: Long,
        val title: String,
        val artist: String = "",
        val trackNumber: Int = 0,
    )

    internal data class RawChapterResult(
        val tracks: List<RawChapter>,
        val albumMeta: CueAlbumMeta = CueAlbumMeta(),
        val cuePath: String = "",
        val cueMtime: Long = 0L,
        val cueSize: Long = 0L,
    )

    internal fun finalizeChapters(
        raw: RawChapterResult?,
        fileDurationMs: Long,
        fallbackTitle: String,
    ): ChapterSet? {
        if (raw == null || raw.tracks.size < 2) return null
        val sorted = raw.tracks
            .filter { it.startMs >= 0L }
            .sortedBy { it.startMs }
            .distinctBy { it.startMs }
        if (sorted.size < 2) return null
        val baseTitle = fallbackTitle.ifBlank { "Track" }
        val finalized = ArrayList<ChapterTrack>(sorted.size)
        for (i in sorted.indices) {
            val ch = sorted[i]
            val start = ch.startMs.coerceAtLeast(0L)
            val nextStart = sorted.getOrNull(i + 1)?.startMs
            val end = when {
                nextStart != null -> nextStart
                fileDurationMs > start -> fileDurationMs
                else -> 0L
            }
            if (end > 0L && end <= start) continue
            val title = ch.title.trim().ifBlank { "$baseTitle (${i + 1})" }
            val trk = if (ch.trackNumber > 0) ch.trackNumber else i + 1
            finalized.add(
                ChapterTrack(
                    startMs = start,
                    endMs = end,
                    title = title,
                    artist = ch.artist.trim(),
                    trackNumber = trk,
                ),
            )
        }
        if (finalized.size < 2) return null
        return ChapterSet(
            tracks = finalized,
            albumMeta = raw.albumMeta,
            cuePath = raw.cuePath,
            cueMtime = raw.cueMtime,
            cueSize = raw.cueSize,
        )
    }
}

// ------------------------------------------------------------------ CUE parser

object CueParser {

    internal data class CueFileSection(
        val fileRef: String,
        val tracks: List<AudioChapterReader.RawChapter>,
    )

    internal data class ParsedCue(
        val albumMeta: CueAlbumMeta,
        val files: List<CueFileSection>,
    )

    /** 扫描目录下所有 `.cue`，并把含 >=2 音轨的 `FILE` 段匹配到同目录音频文件。 */
    fun indexDirectory(
        dir: File,
        audioFiles: List<File>,
        durationByPath: (File) -> Long = { 0L },
    ): Map<String, ChapterSet> {
        if (audioFiles.isEmpty()) return emptyMap()
        val cueFiles = runCatching {
            dir.listFiles { f ->
                runCatching { f.isFile && !f.isHidden && f.canRead() }.getOrDefault(false) &&
                    f.extension.equals("cue", ignoreCase = true)
            }?.sortedBy { it.name.lowercase() }.orEmpty()
        }.getOrDefault(emptyList())
        if (cueFiles.isEmpty()) return emptyMap()

        val byExactName = audioFiles.associateBy { it.name.lowercase() }
        val byStem = audioFiles.groupBy { it.nameWithoutExtension.lowercase() }
        val out = LinkedHashMap<String, ChapterSet>()

        for (cue in cueFiles) {
            val bytes = runCatching { cue.readBytes() }.getOrNull() ?: continue
            val parsed = parse(decodeBytes(bytes))
            if (parsed.files.isEmpty()) continue
            val cuePath = runCatching { cue.canonicalPath }.getOrDefault(cue.absolutePath)
            val cueMtime = runCatching { cue.lastModified() }.getOrDefault(0L)
            val cueSize = runCatching { cue.length() }.getOrDefault(0L)
            val multiFileCue = parsed.files.size > 1

            for (section in parsed.files) {
                if (section.tracks.size < 2) continue
                val target = resolveTarget(section.fileRef, cue, multiFileCue, audioFiles, byExactName, byStem)
                    ?: continue
                val targetKey = target.absolutePath
                if (out.containsKey(targetKey)) continue
                val durMs = durationByPath(target)
                val set = AudioChapterReader.finalizeChapters(
                    AudioChapterReader.RawChapterResult(
                        tracks = section.tracks,
                        albumMeta = parsed.albumMeta,
                        cuePath = cuePath,
                        cueMtime = cueMtime,
                        cueSize = cueSize,
                    ),
                    fileDurationMs = durMs,
                    fallbackTitle = target.nameWithoutExtension,
                )
                if (set != null) out[targetKey] = set
            }
        }
        return out
    }

    private fun resolveTarget(
        fileRef: String,
        cue: File,
        multiFileCue: Boolean,
        audioFiles: List<File>,
        byExactName: Map<String, File>,
        byStem: Map<String, List<File>>,
    ): File? {
        val refName = fileRef.replace('\\', '/').substringAfterLast('/').trim()
        if (refName.isNotEmpty()) {
            byExactName[refName.lowercase()]?.let { return it }
            val refStem = refName.substringBeforeLast('.').lowercase()
            if (refStem.isNotEmpty()) {
                val matches = byStem[refStem]
                if (matches != null && matches.size == 1) return matches.first()
            }
        }
        if (!multiFileCue) {
            val cueStem = cue.nameWithoutExtension.lowercase()
            val stemMatches = byStem[cueStem]
            if (stemMatches != null && stemMatches.size == 1) return stemMatches.first()
            if (audioFiles.size == 1) return audioFiles.first()
        }
        return null
    }

    fun parseSingleFileText(
        text: String,
        fileDurationMs: Long,
        fallbackTitle: String,
    ): ChapterSet? {
        val parsed = parse(text)
        val merged = parsed.files.flatMap { it.tracks }
        if (merged.size < 2) return null
        return AudioChapterReader.finalizeChapters(
            AudioChapterReader.RawChapterResult(
                tracks = merged,
                albumMeta = parsed.albumMeta,
            ),
            fileDurationMs = fileDurationMs,
            fallbackTitle = fallbackTitle,
        )
    }

    internal fun parse(text: String): ParsedCue {
        var albumTitle = ""
        var albumArtist = ""
        var genre = ""
        var composer = ""
        var year = 0
        var discNumber = 0

        val sections = ArrayList<CueFileSection>()
        var currentFile: String? = null
        var currentTracks = ArrayList<MutableTrack>()
        var curTrack: MutableTrack? = null

        fun flushTrack() {
            val t = curTrack ?: return
            curTrack = null
            if (t.isAudio) {
                val startMs = t.index01Ms ?: t.index00Ms
                if (startMs != null) {
                    currentTracks.add(t)
                }
            }
        }

        fun flushSection() {
            flushTrack()
            val f = currentFile
            if (f != null && currentTracks.isNotEmpty()) {
                val list = currentTracks.map { mt ->
                    AudioChapterReader.RawChapter(
                        startMs = (mt.index01Ms ?: mt.index00Ms)!!,
                        title = mt.title,
                        artist = mt.artist,
                        trackNumber = mt.number,
                    )
                }
                sections.add(CueFileSection(f, list))
            }
            currentTracks = ArrayList()
        }

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val sp = firstWordSplit(line)
            val cmd = sp.first.uppercase()
            val rest = sp.second

            when (cmd) {
                "REM" -> {
                    val sub = firstWordSplit(rest)
                    val remKey = sub.first.uppercase()
                    val remVal = unquote(sub.second).trim()
                    when (remKey) {
                        "GENRE" -> if (genre.isEmpty()) genre = remVal
                        "DATE" -> if (year == 0) {
                            year = Regex("\\d{4}").find(remVal)?.value?.toIntOrNull() ?: 0
                        }
                        "DISCNUMBER", "DISC" -> if (discNumber == 0) {
                            discNumber = remVal.substringBefore('/').trim().toIntOrNull() ?: 0
                        }
                        "COMPOSER" -> if (composer.isEmpty()) composer = remVal
                    }
                }
                "TITLE" -> {
                    val v = unquote(rest).trim()
                    val t = curTrack
                    if (t == null) {
                        if (albumTitle.isEmpty()) albumTitle = v
                    } else {
                        t.title = v
                    }
                }
                "PERFORMER" -> {
                    val v = unquote(rest).trim()
                    val t = curTrack
                    if (t == null) {
                        if (albumArtist.isEmpty()) albumArtist = v
                    } else {
                        t.artist = v
                    }
                }
                "FILE" -> {
                    flushSection()
                    currentFile = parseFileNameArg(rest)
                }
                "TRACK" -> {
                    flushTrack()
                    if (currentFile == null) currentFile = ""
                    val parts = rest.trim().split(Regex("\\s+"))
                    val num = parts.getOrNull(0)?.toIntOrNull() ?: 0
                    val kind = parts.getOrNull(1)?.uppercase().orEmpty()
                    curTrack = MutableTrack(number = num, isAudio = kind.isEmpty() || kind == "AUDIO")
                }
                "INDEX" -> {
                    val t = curTrack ?: continue
                    val parts = rest.trim().split(Regex("\\s+"), limit = 2)
                    val idxNo = parts.getOrNull(0)?.toIntOrNull() ?: continue
                    val ms = parseCueTime(parts.getOrNull(1).orEmpty()) ?: continue
                    if (idxNo == 1) t.index01Ms = ms
                    else if (idxNo == 0 && t.index00Ms == null) t.index00Ms = ms
                }
            }
        }
        flushSection()

        return ParsedCue(
            albumMeta = CueAlbumMeta(
                title = albumTitle,
                artist = albumArtist,
                genre = genre,
                composer = composer,
                year = year,
                discNumber = discNumber,
            ),
            files = sections,
        )
    }

    private class MutableTrack(
        val number: Int,
        val isAudio: Boolean,
        var title: String = "",
        var artist: String = "",
        var index01Ms: Long? = null,
        var index00Ms: Long? = null,
    )

    private fun firstWordSplit(line: String): Pair<String, String> {
        var i = 0
        while (i < line.length && !line[i].isWhitespace()) i++
        val head = line.substring(0, i)
        val tail = if (i < line.length) line.substring(i).trimStart() else ""
        return head to tail
    }

    private fun unquote(s: String): String {
        val t = s.trim()
        return if (t.length >= 2 && t.startsWith('"') && t.endsWith('"')) {
            t.substring(1, t.length - 1)
        } else {
            t
        }
    }

    private fun parseFileNameArg(rest: String): String {
        val t = rest.trim()
        if (t.startsWith('"')) {
            val end = t.indexOf('"', 1)
            if (end > 0) return t.substring(1, end)
        }
        val lastSpace = t.lastIndexOf(' ')
        return if (lastSpace > 0) t.substring(0, lastSpace).trim() else t
    }

    /** `MM:SS:FF`（75 frames/sec）或兼容 `HH:MM:SS.mmm`。 */
    internal fun parseCueTime(raw: String): Long? {
        val s = raw.trim()
        val parts = s.split(':')
        if (parts.size == 3 && '.' !in parts[2]) {
            val m = parts[0].toLongOrNull() ?: return null
            val sec = parts[1].toLongOrNull() ?: return null
            val ff = parts[2].toLongOrNull() ?: return null
            if (m < 0 || sec < 0 || ff < 0) return null
            return (m * 60L + sec) * 1000L + (ff * 1000L + 37L) / 75L
        }
        return parseTimestampMs(s)
    }

    fun decodeBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        try {
            return Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            val gb = runCatching { Charset.forName("GB18030") }.getOrNull()
            if (gb != null) {
                try {
                    return gb.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString()
                } catch (_: CharacterCodingException) {
                }
            }
            return String(bytes, Charsets.ISO_8859_1)
        }
    }
}

// ------------------------------------------------------------------ FLAC reader

internal object FlacChapterReader {

    private const val BLOCK_STREAMINFO = 0
    private const val BLOCK_VORBIS_COMMENT = 4
    private const val BLOCK_CUESHEET = 5
    private const val MAX_BLOCK_BYTES = 16 * 1024 * 1024

    fun read(channel: FileChannel): AudioChapterReader.RawChapterResult? = runCatching {
        val size = channel.size()
        if (size < 42) return@runCatching null
        val magic = ByteArray(4)
        if (!readAt(channel, 0L, magic)) return@runCatching null
        if (magic[0] != 'f'.code.toByte() || magic[1] != 'L'.code.toByte() ||
            magic[2] != 'a'.code.toByte() || magic[3] != 'C'.code.toByte()
        ) {
            return@runCatching null
        }

        var pos = 4L
        var sampleRate = 0L
        var vorbisComments: Map<String, List<String>>? = null
        var binaryCue: ByteArray? = null
        val hdr = ByteArray(4)

        while (pos + 4 <= size) {
            if (!readAt(channel, pos, hdr)) break
            pos += 4
            val isLast = (hdr[0].toInt() and 0x80) != 0
            val blockType = hdr[0].toInt() and 0x7F
            val len = ((hdr[1].toInt() and 0xFF) shl 16) or
                ((hdr[2].toInt() and 0xFF) shl 8) or
                (hdr[3].toInt() and 0xFF)
            if (len < 0 || len > MAX_BLOCK_BYTES || pos + len > size) break

            when (blockType) {
                BLOCK_STREAMINFO -> if (len >= 18) {
                    val info = ByteArray(18)
                    if (readAt(channel, pos, info)) {
                        sampleRate = (((info[10].toInt() and 0xFF) shl 12) or
                            ((info[11].toInt() and 0xFF) shl 4) or
                            ((info[12].toInt() and 0xF0) ushr 4)).toLong()
                    }
                }
                BLOCK_VORBIS_COMMENT -> {
                    val data = ByteArray(len)
                    if (readAt(channel, pos, data)) {
                        vorbisComments = parseVorbisCommentPayload(data)
                    }
                }
                BLOCK_CUESHEET -> {
                    val data = ByteArray(len)
                    if (readAt(channel, pos, data)) {
                        binaryCue = data
                    }
                }
            }
            pos += len
            if (isLast) break
        }

        vorbisComments?.let { comments ->
            fromVorbisComments(comments)?.let { return@runCatching it }
        }
        val cueBytes = binaryCue
        if (cueBytes != null && sampleRate > 0L) {
            fromBinaryCueSheet(cueBytes, sampleRate)?.let { return@runCatching it }
        }
        null
    }.getOrNull()

    private fun fromBinaryCueSheet(data: ByteArray, sampleRate: Long): AudioChapterReader.RawChapterResult? {
        // catalog[128] + leadin[8] + flags[1] + reserved[258] + numTracks[1] = 396 bytes header
        if (data.size < 396) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        buf.position(395)
        val numTracks = buf.get().toInt() and 0xFF
        val tracks = ArrayList<AudioChapterReader.RawChapter>(numTracks)
        for (i in 0 until numTracks) {
            if (buf.remaining() < 36) break
            val trackOffset = buf.long
            val trackNum = buf.get().toInt() and 0xFF
            buf.position(buf.position() + 12) // ISRC
            val flags = buf.get().toInt() and 0xFF
            buf.position(buf.position() + 13) // reserved
            val numIndexPoints = buf.get().toInt() and 0xFF
            var index01Offset: Long? = null
            var index00Offset: Long? = null
            for (j in 0 until numIndexPoints) {
                if (buf.remaining() < 12) break
                val idxOffset = buf.long
                val idxNum = buf.get().toInt() and 0xFF
                buf.position(buf.position() + 3) // reserved
                if (idxNum == 1) index01Offset = idxOffset
                else if (idxNum == 0 && index00Offset == null) index00Offset = idxOffset
            }
            val isAudio = (flags and 0x80) == 0
            if (!isAudio || trackNum == 170 || trackNum == 255) continue
            val rel = index01Offset ?: index00Offset ?: 0L
            val samples = (trackOffset + rel).coerceAtLeast(0L)
            val startMs = samples * 1000L / sampleRate
            tracks.add(AudioChapterReader.RawChapter(startMs = startMs, title = "", trackNumber = trackNum))
        }
        return if (tracks.size >= 2) AudioChapterReader.RawChapterResult(tracks = tracks) else null
    }

    private fun readAt(channel: FileChannel, offset: Long, dst: ByteArray): Boolean {
        val buf = ByteBuffer.wrap(dst)
        var pos = offset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n <= 0) return false
            pos += n
        }
        return true
    }
}

// ------------------------------------------------------------------ Ogg / Opus / Vorbis reader

internal object OggChapterReader {

    private const val MAX_SCAN_BYTES = 4 * 1024 * 1024
    private const val MAX_PAGES = 64

    fun read(channel: FileChannel): AudioChapterReader.RawChapterResult? = runCatching {
        val size = channel.size()
        if (size < 28) return@runCatching null
        val packets = readFirstTwoPackets(channel, size)
        val commentPacket = packets.getOrNull(1) ?: return@runCatching null

        val payload: ByteArray? = when {
            commentPacket.size >= 8 &&
                commentPacket.copyOfRange(0, 8).contentEquals("OpusTags".toByteArray(Charsets.US_ASCII)) -> {
                commentPacket.copyOfRange(8, commentPacket.size)
            }
            commentPacket.size >= 7 &&
                commentPacket[0] == 3.toByte() &&
                commentPacket.copyOfRange(1, 7).contentEquals("vorbis".toByteArray(Charsets.US_ASCII)) -> {
                commentPacket.copyOfRange(7, commentPacket.size)
            }
            // Ogg FLAC: packet 1 is a 4-byte metadata block header (type 4 = VORBIS_COMMENT) + payload
            commentPacket.size >= 4 && (commentPacket[0].toInt() and 0x7F) == 4 &&
                packets.firstOrNull()?.let { it.size >= 5 && it[0] == 0x7F.toByte() } == true -> {
                commentPacket.copyOfRange(4, commentPacket.size)
            }
            else -> null
        }
        payload?.let { parseVorbisCommentPayload(it) }?.let { fromVorbisComments(it) }
    }.getOrNull()

    private fun readFirstTwoPackets(channel: FileChannel, fileSize: Long): List<ByteArray> {
        val packets = ArrayList<ByteArray>(2)
        val current = ByteArrayOutputStream()
        var pos = 0L
        var pages = 0
        val header = ByteArray(27)
        while (pos + 27 <= fileSize && pos < MAX_SCAN_BYTES && pages < MAX_PAGES && packets.size < 2) {
            if (!readExact(channel, pos, header)) break
            if (header[0] != 'O'.code.toByte() || header[1] != 'g'.code.toByte() ||
                header[2] != 'g'.code.toByte() || header[3] != 'S'.code.toByte()
            ) {
                break
            }
            val segCount = header[26].toInt() and 0xFF
            pos += 27
            if (pos + segCount > fileSize) break
            val segs = ByteArray(segCount)
            if (segCount > 0 && !readExact(channel, pos, segs)) break
            pos += segCount

            val pageDataLen = segs.sumOf { it.toInt() and 0xFF }
            if (pos + pageDataLen > fileSize || current.size() + pageDataLen > MAX_SCAN_BYTES) break
            val pageData = ByteArray(pageDataLen)
            if (pageDataLen > 0 && !readExact(channel, pos, pageData)) break
            pos += pageDataLen
            pages++

            var dataOff = 0
            for (s in segs) {
                val segLen = s.toInt() and 0xFF
                if (segLen > 0) {
                    current.write(pageData, dataOff, segLen)
                    dataOff += segLen
                }
                if (segLen < 255) {
                    packets.add(current.toByteArray())
                    current.reset()
                    if (packets.size >= 2) break
                }
            }
        }
        return packets
    }

    private fun readExact(channel: FileChannel, offset: Long, dst: ByteArray): Boolean {
        val buf = ByteBuffer.wrap(dst)
        var pos = offset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n <= 0) return false
            pos += n
        }
        return true
    }
}

// ------------------------------------------------------------------ Shared Vorbis comment & timestamp helpers

internal fun parseVorbisCommentPayload(data: ByteArray): Map<String, List<String>> {
    if (data.size < 8) return emptyMap()
    val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val vendorLen = buf.int.toLong() and 0xFFFFFFFFL
    if (vendorLen > buf.remaining()) return emptyMap()
    buf.position(buf.position() + vendorLen.toInt())
    if (buf.remaining() < 4) return emptyMap()
    val count = (buf.int.toLong() and 0xFFFFFFFFL).coerceAtMost(10_000L).toInt()
    val out = LinkedHashMap<String, MutableList<String>>()
    repeat(count) {
        if (buf.remaining() < 4) return out
        val len = buf.int.toLong() and 0xFFFFFFFFL
        if (len > buf.remaining() || len > 4 * 1024 * 1024L) return out
        val bytes = ByteArray(len.toInt())
        buf.get(bytes)
        val entry = String(bytes, Charsets.UTF_8)
        val eq = entry.indexOf('=')
        if (eq > 0) {
            val key = entry.substring(0, eq).trim().uppercase()
            val value = entry.substring(eq + 1)
            out.getOrPut(key) { ArrayList(1) }.add(value)
        }
    }
    return out
}

internal fun fromVorbisComments(comments: Map<String, List<String>>): AudioChapterReader.RawChapterResult? {
    val cueSheet = comments["CUESHEET"]?.firstOrNull()?.takeIf { it.isNotBlank() }
    if (cueSheet != null) {
        val parsed = CueParser.parse(cueSheet)
        val merged = parsed.files.flatMap { it.tracks }
        if (merged.size >= 2) {
            return AudioChapterReader.RawChapterResult(
                tracks = merged,
                albumMeta = parsed.albumMeta,
            )
        }
    }

    // CHAPTER001=00:00:00.000 / CHAPTER001NAME=Title
    val times = LinkedHashMap<String, Long>()
    val names = LinkedHashMap<String, String>()
    val chapRegex = Regex("^CHAPTER(\\d+)$")
    val nameRegex = Regex("^CHAPTER(\\d+)NAME$")
    for ((k, values) in comments) {
        val v = values.firstOrNull().orEmpty()
        chapRegex.matchEntire(k)?.let { m ->
            parseTimestampMs(v)?.let { ms -> times[m.groupValues[1]] = ms }
        } ?: nameRegex.matchEntire(k)?.let { m ->
            names[m.groupValues[1]] = v.trim()
        }
    }
    if (times.size >= 2) {
        val tracks = times.entries
            .sortedBy { it.key.toIntOrNull() ?: Int.MAX_VALUE }
            .mapIndexed { idx, (numStr, startMs) ->
                AudioChapterReader.RawChapter(
                    startMs = startMs,
                    title = names[numStr].orEmpty(),
                    trackNumber = numStr.toIntOrNull() ?: (idx + 1),
                )
            }
        return AudioChapterReader.RawChapterResult(tracks = tracks)
    }
    return null
}

internal fun parseTimestampMs(raw: String): Long? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    val dotIdx = s.indexOf('.')
    val hms = if (dotIdx >= 0) s.substring(0, dotIdx) else s
    val frac = if (dotIdx >= 0) s.substring(dotIdx + 1).takeWhile { it.isDigit() } else ""
    val parts = hms.split(':')
    val totalSec: Long = when (parts.size) {
        3 -> {
            val h = parts[0].toLongOrNull() ?: return null
            val m = parts[1].toLongOrNull() ?: return null
            val sec = parts[2].toLongOrNull() ?: return null
            h * 3600L + m * 60L + sec
        }
        2 -> {
            val m = parts[0].toLongOrNull() ?: return null
            val sec = parts[1].toLongOrNull() ?: return null
            m * 60L + sec
        }
        else -> return null
    }
    if (totalSec < 0) return null
    val msPart = when {
        frac.isEmpty() -> 0L
        frac.length >= 3 -> frac.substring(0, 3).toLongOrNull() ?: 0L
        else -> (frac.padEnd(3, '0')).toLongOrNull() ?: 0L
    }
    return totalSec * 1000L + msPart
}

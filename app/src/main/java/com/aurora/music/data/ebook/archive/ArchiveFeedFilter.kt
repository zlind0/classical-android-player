package com.aurora.music.data.ebook.archive

import com.aurora.music.data.ebook.EbookBlock
import kotlin.random.Random

/**
 * Offline random-reading paragraph selector ported from `feed_rules.rs` `DEFAULT_RULES`.
 * Rejects boring chapters (TOC/copyright/appendix), serial footnote lists,
 * abnormal CJK+Latin mixes, short average sections, and URL-heavy windows.
 */
object ArchiveFeedFilter {

    private const val BEFORE = 5
    private const val URL_BEFORE = 10
    private const val MIN_AVG_LENGTH = 10.0
    private const val MIN_HEADING_PARAGRAPHS = 10
    private const val MAX_LATIN_RATIO = 0.10

    private val BANNED_TITLES = listOf(
        "目录", "版权信息", "封面", "读累了记得休息一会", "附录", "后记",
        "致谢", "序言", "出版说明", "关于本书", "参考文献",
    )

    private val SERIAL_RE = Regex(
        """^\s*(?:[\[(（【〔<《{｛〈]\s*(?:[0-9０-９]{1,4}|[①-⑳])\s*[\])）】〕>》}｝〉]|[①-⑳]|[0-9０-９]{1,4}[、.．:：)）])\s*\S""",
    )

    private val URL_RE = Regex("""(?:https?://|www\.)\S+""", RegexOption.IGNORE_CASE)

    fun headingParagraphs(blocks: List<EbookBlock>, blockIndex: Int): Pair<List<Pair<Int, String>>, Int> {
        if (blocks.isEmpty()) return emptyList<Pair<Int, String>>() to 0
        val idx = blockIndex.coerceIn(0, blocks.lastIndex)
        var headingStart = 0
        var headingLevel = 0
        for (i in idx downTo 0) {
            if (blocks[i].level > 0) {
                headingStart = i + 1
                headingLevel = blocks[i].level
                break
            }
        }
        var headingEnd = blocks.size
        for (i in headingStart until blocks.size) {
            val lv = blocks[i].level
            if (lv > 0 && (headingLevel == 0 || lv <= headingLevel)) {
                headingEnd = i
                break
            }
        }
        val paragraphs = ArrayList<Pair<Int, String>>()
        for (i in headingStart until headingEnd) {
            val b = blocks[i]
            if (b.level == 0 && b.text.isNotBlank()) {
                paragraphs.add(i to b.text)
            }
        }
        val picked = paragraphs.indexOfFirst { it.first == idx }.coerceAtLeast(0)
        return paragraphs to picked
    }

    fun accepts(chapterTitle: String, blocks: List<EbookBlock>, blockIndex: Int): Boolean {
        if (blockIndex !in blocks.indices || blocks[blockIndex].level != 0) return false
        if (BANNED_TITLES.any { chapterTitle.contains(it) }) return false

        val (paragraphs, picked) = headingParagraphs(blocks, blockIndex)
        if (paragraphs.size < MIN_HEADING_PARAGRAPHS) return false
        if (picked !in paragraphs.indices) return false

        if (SERIAL_RE.containsMatchIn(paragraphs[picked].second)) {
            var serialCount = 0
            val from = (picked - BEFORE).coerceAtLeast(0)
            val to = (picked + BEFORE + 1).coerceAtMost(paragraphs.size)
            for (s in from until to) {
                if (SERIAL_RE.containsMatchIn(paragraphs[s].second)) serialCount++
            }
            if (serialCount >= 3) return false
        }

        val from = (picked - BEFORE).coerceAtLeast(0)
        val to = (picked + BEFORE + 1).coerceAtMost(paragraphs.size)
        if (to <= from) return false

        var cjk = 0
        var latin = 0
        var totalLen = 0
        for (i in from until to) {
            val t = paragraphs[i].second
            totalLen += t.length
            for (ch in t) {
                if (ch in '\u4e00'..'\u9fff') cjk++
                else if (ch in 'A'..'Z' || ch in 'a'..'z') latin++
            }
        }
        if (cjk > 0 && latin.toDouble() / (cjk + latin) > MAX_LATIN_RATIO) return false
        if (totalLen.toDouble() / (to - from) < MIN_AVG_LENGTH) return false

        val wFrom = (picked - URL_BEFORE).coerceAtLeast(0)
        val wTo = (picked + URL_BEFORE + 1).coerceAtMost(paragraphs.size)
        for (i in wFrom until wTo) {
            if (URL_RE.containsMatchIn(paragraphs[i].second)) return false
        }
        return true
    }

    /** Picks a random accepted `(blockIndex, charOffset)` within [blocks], trying up to [maxAttempts] times. */
    fun pickBlock(
        chapterTitle: String,
        blocks: List<EbookBlock>,
        rng: Random,
        maxAttempts: Int = 5,
    ): Pair<Int, Int>? {
        val bodyIndices = blocks.indices.filter { blocks[it].level == 0 && blocks[it].text.isNotBlank() }
        if (bodyIndices.isEmpty()) return null
        repeat(maxAttempts) {
            val bi = bodyIndices[rng.nextInt(bodyIndices.size)]
            if (accepts(chapterTitle, blocks, bi)) {
                val len = blocks[bi].text.length
                val ch = if (len == 0) 0 else rng.nextInt(len)
                return bi to ch
            }
        }
        return null
    }
}

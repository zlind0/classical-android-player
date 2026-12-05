package com.aurora.music.ui.ebook

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import com.aurora.music.data.ebook.EbookBlock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

// 章节内分：整块只 layout 一次，再按真实行高把行切到页。
// 旧实现每页都 measure 整段 + 二分找断点（O(页数 × log 字数) 次 measure）。
// 每次 TextMeasurer.measure 都会新建 TextPaint；在 MIUI 上还会重新扫 TTF、
// 重建 minikin FontCollection（profile 里占 ~30% CPU），单章要 5s+。
// 现在 measure 次数降到 O(块数)，断点直接取 TextLayoutResult 的行首/行尾。
// 结果只含 (blockIndex, startChar, endChar)，可 JSON 落盘，下次同字号/字体/屏宽直接读。

data class PageSlice(val block: Int, val start: Int, val end: Int)

/** 缓存形态：每章 → 每页 → [block,start,end]* */
fun pagesToCache(all: Map<Int, List<List<PageSlice>>>): List<List<List<Int>>> {
    val max = (all.keys.maxOrNull() ?: -1) + 1
    return (0 until max).map { ci ->
        all[ci]?.map { page -> page.flatMap { listOf(it.block, it.start, it.end) } }.orEmpty()
    }
}

fun pagesFromCache(cached: List<List<List<Int>>>): Map<Int, List<List<PageSlice>>> {
    val out = mutableMapOf<Int, List<List<PageSlice>>>()
    cached.forEachIndexed { ci, pages ->
        out[ci] = pages.map { flat ->
            flat.chunked(3).filter { it.size == 3 }.map { PageSlice(it[0], it[1], it[2]) }
        }
    }
    return out
}

class ChapterPaginator(
    private val measurer: androidx.compose.ui.text.TextMeasurer,
    private val density: Density,
    private val widthPx: Int,
    private val maxHeightPx: Int,
    private val baseFontSp: Float,
    private val fontFamily: FontFamily,
) {
    // 同一章里同 level 的块非常多，样式只建一次；避免每个 block 都分配新 TextStyle。
    private val styles = HashMap<Int, TextStyle>()

    private fun styleFor(level: Int): TextStyle = styles.getOrPut(level) {
        val mult = when (level) {
            1 -> 1.45f
            2 -> 1.28f
            3 -> 1.16f
            4, 5, 6 -> 1.08f
            else -> 1f
        }
        TextStyle(
            fontSize = (baseFontSp * mult).sp,
            lineHeight = (baseFontSp * mult * 1.55f).sp,
            fontFamily = fontFamily,
            fontWeight = if (level in 1..6) FontWeight.Bold else FontWeight.Normal,
        )
    }

    private fun spacingBeforePx(level: Int): Int = with(density) {
        if (level in 1..6) (baseFontSp * 0.7f).sp.toPx().toInt() else 0
    }

    private fun spacingAfterPx(level: Int): Int = with(density) {
        (if (level in 1..6) baseFontSp * 0.45f else baseFontSp * 0.55f).sp.toPx().toInt()
    }

    /**
     * 把一章切成页。
     *
     * 每个 block 只做一次 measure（旧实现每页一次 + 二分十几次），
     * 然后按 [androidx.compose.ui.text.TextLayoutResult] 的 lineTop/lineBottom
     * 找出当前页能放下的行，断点取 getLineStart/getLineEnd。
     *
     * 每 8 个 block / 每个换页点检查一次协程取消：返回键/离开阅读页时可以立刻中断，
     * 不会再把一整章排完才响应。取消时抛 CancellationException，调用方不会落盘半章。
     */
    suspend fun paginate(blocks: List<EbookBlock>): List<List<PageSlice>> {
        val pages = mutableListOf<MutableList<PageSlice>>()
        var cur = mutableListOf<PageSlice>()
        var used = 0
        fun flush() {
            if (cur.isNotEmpty()) {
                pages.add(cur)
                cur = mutableListOf()
                used = 0
            }
        }

        blocks.forEachIndexed { bi, b ->
            currentCoroutineContext().ensureActive()
            val text = b.text
            if (text.isBlank()) return@forEachIndexed
            val layout = measurer.measure(
                text = AnnotatedString(text),
                style = styleFor(b.level),
                constraints = Constraints(maxWidth = widthPx),
                // 与 PageView 保持一致：Visible 在 API 29 上会触发整页文字不绘制。
                overflow = TextOverflow.Clip,
                maxLines = Int.MAX_VALUE,
            )
            val lineCount = layout.lineCount
            if (lineCount <= 0) return@forEachIndexed
            val fullH = (layout.getLineBottom(lineCount - 1) - layout.getLineTop(0)).toInt()

            // 标题孤儿控制：标题 + 至少两行正文都放不下就整块换页。
            if (b.level in 1..6 && cur.isNotEmpty()) {
                val twoLines = with(density) { (baseFontSp * 2 * 1.55f).sp.toPx().toInt() }
                if (spacingBeforePx(b.level) + fullH + twoLines > maxHeightPx - used && fullH < maxHeightPx) {
                    flush()
                }
            }
            val before = if (cur.isEmpty()) 0 else spacingBeforePx(b.level)

            var line = 0
            var first = true
            while (line < lineCount) {
                currentCoroutineContext().ensureActive()
                val lineTop = layout.getLineTop(line)
                val beforeThis = if (first) before else 0
                val avail = maxHeightPx - used - beforeThis
                if (avail <= 0) {
                    // 当前页放不下任何东西：换页重试。cur 为空也要把 used 清零，避免死循环。
                    flush()
                    used = 0
                    first = false
                    continue
                }
                // endLine = 第一条放不下的行（不含）；line..endLine 就是本页切片。
                var endLine = line
                while (endLine < lineCount &&
                    layout.getLineBottom(endLine) - lineTop <= avail.toFloat()
                ) {
                    endLine++
                }
                if (endLine == line) {
                    // 一行都放不下：当前页还有内容就先换页；空页强制放一行，避免死循环。
                    if (cur.isNotEmpty()) {
                        flush()
                        first = false
                        continue
                    }
                    endLine = line + 1
                }
                val sliceH = (layout.getLineBottom(endLine - 1) - lineTop).toInt()
                val startChar = layout.getLineStart(line)
                val endChar = layout.getLineEnd(endLine - 1)
                // 末尾的空行可能 start == end；PageView 会跳过空切片，这里也不落，
                // 避免出现只有零长度切片的“假页”。
                if (startChar < endChar) cur.add(PageSlice(bi, startChar, endChar))
                if (endLine >= lineCount) {
                    used += beforeThis + sliceH + spacingAfterPx(b.level)
                    break
                }
                used += beforeThis + sliceH
                flush()
                used = 0
                line = endLine
                first = false
            }
            if ((bi and 7) == 7) yield()
        }
        flush()
        return pages.filter { it.isNotEmpty() }
    }
}

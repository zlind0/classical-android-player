package com.aurora.music.data.ebook

import java.io.BufferedOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 纯 Kotlin/JVM 的 EPUB 3.0 + EPUB 2.0 混合合成器（零第三方依赖）。
 *
 * 生成结果同时兼容 Apple Books / Kindle / Calibre / 微信读书 / 多看 / 静读天下
 * 以及项目自带的 [EpubParser]：
 * - 第一个 ZIP 条目固定为 STORED 的 `mimetype`；
 * - 同时提供 `toc.ncx` 与 `nav.xhtml` 双导航；
 * - 正文按 [EbookBlock.level] 输出 h1..h6 / p，并精确锚定到 `#b<blockIndex>`；
 * - 原子写入：先写同目录 `.tmp`，成功后重命名。
 */
object EpubSynthesizer {

    private const val MIMETYPE = "application/epub+zip"
    private const val OPF_PATH = "OEBPS/content.opf"
    private const val NCX_PATH = "OEBPS/toc.ncx"
    private const val NAV_PATH = "OEBPS/nav.xhtml"
    private const val CSS_PATH = "OEBPS/styles/style.css"
    private const val COVER_PAGE = "OEBPS/text/cover.xhtml"

    data class Cover(val bytes: ByteArray, val extension: String = "jpg") {
        val mediaType: String get() = if (extension.equals("png", true)) "image/png" else "image/jpeg"
        val fileName: String get() = "cover." + extension.lowercase(Locale.US)
    }

    /**
     * 合成 EPUB 到 [outFile]。封面为 null 时不写封面页/封面图。
     * 写入失败不会留下半截目标文件。
     */
    fun synthesize(book: ParsedEbook, outFile: File, cover: Cover? = null) {
        outFile.parentFile?.mkdirs()
        val tmp = File(outFile.parentFile, outFile.name + ".tmp")
        runCatching { if (tmp.exists()) tmp.delete() }
        ZipOutputStream(BufferedOutputStream(tmp.outputStream())).use { zip ->
            writeStoredMimetype(zip)
            writeText(zip, "META-INF/container.xml", containerXml())
            writeText(zip, OPF_PATH, buildOpf(book, cover))
            writeText(zip, NCX_PATH, buildNcx(book))
            writeText(zip, NAV_PATH, buildNav(book))
            writeText(zip, CSS_PATH, buildCss())
            book.chapters.forEachIndexed { index, chapter ->
                writeText(zip, "OEBPS/${chapterPath(index)}", buildChapterXhtml(book, index, chapter))
            }
            if (cover != null) {
                writeText(zip, COVER_PAGE, buildCoverPage(cover))
                writeBytes(zip, "OEBPS/images/${cover.fileName}", cover.bytes)
            }
        }
        if (outFile.exists()) outFile.delete()
        if (!tmp.renameTo(outFile)) {
            tmp.copyTo(outFile, overwrite = true)
            tmp.delete()
        }
    }

    // ---- ZIP ----

    private fun writeStoredMimetype(zip: ZipOutputStream) {
        val bytes = MIMETYPE.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(bytes) }
        val entry = ZipEntry("mimetype").apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc.value
            time = 315_532_800_000L // 1980-01-01, avoids pre-1980 timestamp quirks
            extra = null
            comment = null
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun writeText(zip: ZipOutputStream, path: String, text: String) {
        writeBytes(zip, path, text.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytes(zip: ZipOutputStream, path: String, bytes: ByteArray) {
        val entry = ZipEntry(path).apply {
            method = ZipEntry.DEFLATED
            time = System.currentTimeMillis()
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    // ---- 元数据 / 包 ----

    private fun containerXml(): String =
        """<?xml version="1.0" encoding="utf-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="$OPF_PATH" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>
"""

    private fun buildOpf(book: ParsedEbook, cover: Cover?): String {
        val title = book.title.ifBlank { "未命名" }
        val identifier = "urn:nostalgiapod:" + sha256Hex("$title|${book.author}|${book.totalChars}").take(32)
        val language = detectLanguage(book)
        val modified = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

        val manifest = StringBuilder()
        manifest.append("""    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""").append('\n')
        manifest.append("""    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""").append('\n')
        manifest.append("""    <item id="style" href="styles/style.css" media-type="text/css"/>""").append('\n')
        if (cover != null) {
            manifest.append(
                """    <item id="cover-image" href="images/${cover.fileName}" media-type="${cover.mediaType}" properties="cover-image"/>""",
            ).append('\n')
            manifest.append(
                """    <item id="cover-page" href="text/cover.xhtml" media-type="application/xhtml+xml"/>""",
            ).append('\n')
        }
        book.chapters.indices.forEach { i ->
            manifest.append(
                """    <item id="ch${i + 1}" href="text/ch${pad4(i + 1)}.xhtml" media-type="application/xhtml+xml"/>""",
            ).append('\n')
        }

        val spine = StringBuilder()
        if (cover != null) spine.append("""    <itemref idref="cover-page"/>""").append('\n')
        book.chapters.indices.forEach { i ->
            spine.append("""    <itemref idref="ch${i + 1}"/>""").append('\n')
        }

        val guide = buildString {
            if (cover != null) append("""    <reference type="cover" title="封面" href="text/cover.xhtml"/>""").append('\n')
            append("""    <reference type="toc" title="目录" href="nav.xhtml"/>""").append('\n')
        }

        return """<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="book-id" xml:lang="$language">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="book-id">$identifier</dc:identifier>
    <dc:title>${escapeXml(title)}</dc:title>
    <dc:creator>${escapeXml(book.author.ifBlank { "未知作者" })}</dc:creator>
    <dc:language>$language</dc:language>
    <meta property="dcterms:modified">$modified</meta>
    ${if (cover != null) """<meta name="cover" content="cover-image"/>""" else ""}
  </metadata>
  <manifest>
$manifest  </manifest>
  <spine toc="ncx">
$spine  </spine>
  <guide>
$guide  </guide>
</package>
"""
    }

    // ---- 目录 ----

    private data class TocNode(val entry: EbookTocEntry, val children: MutableList<TocNode> = mutableListOf())

    private fun tocTree(book: ParsedEbook): List<TocNode> {
        val entries = book.toc.ifEmpty {
            book.chapters.mapIndexed { i, c -> EbookTocEntry(i, 0, c.title.ifBlank { "第 ${i + 1} 章" }, 1) }
        }
        val roots = mutableListOf<TocNode>()
        val stack = ArrayDeque<TocNode>()
        entries.forEach { raw ->
            val chapter = raw.chapterIndex.coerceIn(0, (book.chapters.size - 1).coerceAtLeast(0))
            val block = raw.blockIndex.coerceIn(0, (book.chapters.getOrNull(chapter)?.blocks?.size ?: 1).minus(1).coerceAtLeast(0))
            val entry = raw.copy(chapterIndex = chapter, blockIndex = block, level = raw.level.coerceIn(1, 6))
            val node = TocNode(entry)
            while (stack.size >= entry.level) stack.removeLast()
            if (stack.isEmpty()) roots.add(node) else stack.last().children.add(node)
            stack.addLast(node)
        }
        return roots
    }

    private fun buildNcx(book: ParsedEbook): String {
        val title = book.title.ifBlank { "未命名" }
        val uid = "urn:nostalgiapod:" + sha256Hex("$title|${book.author}").take(32)
        val out = StringBuilder()
        var playOrder = 1
        fun writeNode(node: TocNode, indent: String) {
            val e = node.entry
            out.append(indent)
                .append("""<navPoint id="np${playOrder}" playOrder="$playOrder">""").append('\n')
            out.append(indent).append("  <navLabel><text>")
                .append(escapeXml(e.title.ifBlank { "第 ${e.chapterIndex + 1} 章" }))
                .append("</text></navLabel>\n")
            out.append(indent).append("  <content src=\"")
                .append(chapterPath(e.chapterIndex)).append("#b").append(e.blockIndex)
                .append("\"/>\n")
            playOrder++
            node.children.forEach { writeNode(it, "$indent  ") }
            out.append(indent).append("</navPoint>\n")
        }
        val tree = tocTree(book)
        tree.forEach { writeNode(it, "    ") }
        val depth = maxTocDepth(tree).coerceAtLeast(1)
        return """<?xml version="1.0" encoding="utf-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1" xml:lang="${detectLanguage(book)}">
  <head>
    <meta name="dtb:uid" content="$uid"/>
    <meta name="dtb:depth" content="$depth"/>
    <meta name="dtb:totalPageCount" content="0"/>
    <meta name="dtb:maxPageNumber" content="0"/>
  </head>
  <docTitle><text>${escapeXml(title)}</text></docTitle>
  <navMap>
$out  </navMap>
</ncx>
"""
    }

    private fun maxTocDepth(nodes: List<TocNode>): Int =
        nodes.maxOfOrNull { 1 + maxTocDepth(it.children) } ?: 0

    private fun buildNav(book: ParsedEbook): String {
        val out = StringBuilder()
        fun writeList(nodes: List<TocNode>, indent: String) {
            out.append(indent).append("<ol>\n")
            nodes.forEach { node ->
                val e = node.entry
                out.append(indent).append("  <li><a href=\"")
                    .append(chapterPath(e.chapterIndex)).append("#b").append(e.blockIndex)
                    .append("\">")
                    .append(escapeXml(e.title.ifBlank { "第 ${e.chapterIndex + 1} 章" }))
                    .append("</a>")
                if (node.children.isEmpty()) {
                    out.append("</li>\n")
                } else {
                    out.append('\n')
                    writeList(node.children, "$indent    ")
                    out.append(indent).append("  </li>\n")
                }
            }
            out.append(indent).append("</ol>\n")
        }
        writeList(tocTree(book), "      ")
        return """<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="${detectLanguage(book)}">
  <head>
    <meta charset="utf-8"/>
    <title>目录</title>
    <link rel="stylesheet" type="text/css" href="styles/style.css"/>
  </head>
  <body>
    <nav epub:type="toc" id="toc">
      <h1>目录</h1>
$out    </nav>
  </body>
</html>
"""
    }

    // ---- 正文 ----

    private fun buildChapterXhtml(book: ParsedEbook, index: Int, chapter: EbookChapter): String {
        val body = StringBuilder()
        chapter.blocks.forEachIndexed { blockIndex, block ->
            val tag = if (block.level in 1..6) "h${block.level}" else "p"
            body.append("      <").append(tag).append(" id=\"b").append(blockIndex).append("\">")
            body.append(renderInline(block, book))
            body.append("</").append(tag).append(">\n")
        }
        return """<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="${detectLanguage(book)}">
  <head>
    <meta charset="utf-8"/>
    <title>${escapeXml(chapter.title.ifBlank { "第 ${index + 1} 章" })}</title>
    <link rel="stylesheet" type="text/css" href="../styles/style.css"/>
  </head>
  <body>
$body  </body>
</html>
"""
    }

    /** 按块内链接区间输出文本 + `<a>`；重叠/越界链接安全跳过。 */
    private fun renderInline(block: EbookBlock, book: ParsedEbook): String {
        val text = block.text
        if (block.links.isEmpty()) return escapeXml(text)
        val links = block.links
            .filter { it.start >= 0 && it.end > it.start && it.end <= text.length }
            .sortedBy { it.start }
        val out = StringBuilder()
        var pos = 0
        for (link in links) {
            if (link.start < pos) continue
            if (link.start > pos) out.append(escapeXml(text.substring(pos, link.start)))
            val href = when {
                link.chapter >= 0 -> chapterFileName(link.chapter.coerceIn(0, (book.chapters.size - 1).coerceAtLeast(0))) +
                    "#b" + link.block.coerceAtLeast(0)
                link.url.startsWith("http://") || link.url.startsWith("https://") -> link.url
                else -> null
            }
            val label = escapeXml(text.substring(link.start, link.end))
            if (href != null) {
                out.append("<a href=\"").append(escapeXml(href)).append("\">").append(label).append("</a>")
            } else {
                out.append(label)
            }
            pos = link.end
        }
        if (pos < text.length) out.append(escapeXml(text.substring(pos)))
        return out.toString()
    }

    private fun buildCoverPage(cover: Cover): String = """<?xml version="1.0" encoding="utf-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml">
  <head>
    <meta charset="utf-8"/>
    <title>封面</title>
    <link rel="stylesheet" type="text/css" href="../styles/style.css"/>
  </head>
  <body class="cover-page">
    <div class="cover"><img src="../images/${cover.fileName}" alt=""/></div>
  </body>
</html>
"""

    private fun buildCss(): String = """
body { margin: 1em; line-height: 1.65; font-family: serif; }
h1, h2, h3, h4, h5, h6 { line-height: 1.3; margin: 1.1em 0 0.55em; }
p { margin: 0.45em 0; text-indent: 2em; }
a { color: inherit; text-decoration: underline; }
.cover-page { margin: 0; padding: 0; text-align: center; }
.cover { margin: 0; padding: 0; text-align: center; }
.cover img { max-width: 100%; max-height: 100%; }
""".trimIndent()

    // ---- 工具 ----

    private fun chapterPath(chapterIndex: Int): String = "text/${chapterFileName(chapterIndex)}"

    private fun chapterFileName(chapterIndex: Int): String = "ch${pad4(chapterIndex + 1)}.xhtml"

    private fun pad4(n: Int): String = n.toString().padStart(4, '0')

    /** XML 1.0 合法字符清洗 + 五类实体转义。 */
    internal fun escapeXml(value: String): String {
        if (value.isEmpty()) return ""
        val clean = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            if (isValidXmlCodePoint(cp)) clean.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return clean.toString()
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    private fun isValidXmlCodePoint(cp: Int): Boolean =
        cp == 0x09 || cp == 0x0A || cp == 0x0D ||
            (cp in 0x20..0xD7FF) ||
            (cp in 0xE000..0xFFFD) ||
            (cp in 0x10000..0x10FFFF)

    private fun detectLanguage(book: ParsedEbook): String {
        val sample = buildString {
            append(book.title)
            book.chapters.firstOrNull()?.blocks?.take(4)?.forEach { append(it.text.take(200)) }
        }
        return if (sample.any { it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' }) "zh" else "en"
    }

    private fun sha256Hex(value: String): String = runCatching {
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }.getOrElse { UUID.nameUUIDFromBytes(value.toByteArray()).toString().replace("-", "") }
}

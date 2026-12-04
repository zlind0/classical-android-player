//! HTML cleaning & compact `blocks_v1` encoder for compressed ebook archives.
//!
//! Ported from `epub-archive.py` cleaning rules, outputting structured
//! `(level, text)` blocks directly (no Markdown artifacts) ready for Zstd
//! dictionary compression and zero-copy-friendly decoding on Android.

use regex::Regex;
use ego_tree::NodeRef;
use scraper::{ElementRef, Html, Node};
use std::sync::LazyLock;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CleanBlock {
    /// 0 = body paragraph, 1..=6 = h1..h6
    pub level: u8,
    pub text: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CleanChapter {
    pub title: Option<String>,
    pub blocks: Vec<CleanBlock>,
    pub char_count: usize,
    pub para_count: usize,
}

static FOOTNOTE_CLS_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)(?:^|[\s_-])(?:footnote|endnote|noteref|fn\d*|fnote)(?:$|[\s_-])").unwrap()
});

static EPUB_TYPE_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)(?:^|\s)(?:footnote|endnote|rearnote|noteref|note)(?:\s|$)").unwrap()
});

static FOOTNOTE_FRAG_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)(?:^|_)(?:fn|note|footnote|endnote|ref|n)\d*$").unwrap()
});

static FOOTNOTE_TEXT_ONLY_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^[\s\d.\-–—*†‡\[\]()（）【】{}]+$").unwrap()
});

/// Decodes raw HTML/XHTML bytes trying UTF-8 (with optional BOM), GB18030, and
/// finally lossy UTF-8.
pub fn decode_html(raw: &[u8]) -> String {
    let raw_no_bom = raw.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(raw);
    if let Ok(s) = std::str::from_utf8(raw_no_bom) {
        return s.to_string();
    }
    let (decoded, _, had_errors) = encoding_rs::GB18030.decode(raw);
    if !had_errors {
        return decoded.into_owned();
    }
    String::from_utf8_lossy(raw_no_bom).into_owned()
}

fn is_zero_width(ch: char) -> bool {
    matches!(
        ch,
        '\u{200b}' | '\u{200c}' | '\u{200d}' | '\u{2060}' | '\u{feff}'
    )
}

fn clean_text_inline(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut pending_space = false;
    for ch in raw.chars() {
        if is_zero_width(ch) {
            continue;
        }
        let ch = if ch == '\u{00a0}' { ' ' } else { ch };
        if ch.is_whitespace() || (ch as u32) < 0x20 {
            pending_space = true;
            continue;
        }
        if pending_space && !out.is_empty() {
            out.push(' ');
        }
        pending_space = false;
        out.push(ch);
    }
    out.trim().to_string()
}

/// Matches `epub-archive.py`'s `is_noise_line`: short lines (<=20 chars)
/// containing digits and no letters/CJK characters (typical page numbers).
pub fn is_noise_line(line: &str) -> bool {
    let s = line.trim();
    let char_len = s.chars().count();
    if char_len == 0 || char_len > 20 {
        return false;
    }
    if s.chars().any(|c| {
        c.is_ascii_alphabetic() || ('\u{4e00}'..='\u{9fff}').contains(&c) || c.is_alphabetic()
    }) {
        return false;
    }
    s.chars().any(|c| c.is_ascii_digit())
}

fn element_epub_type(el: ElementRef<'_>) -> &str {
    let val = el.value();
    if let Some(v) = val.attr("epub:type") {
        return v;
    }
    if let Some(v) = val.attr("type") {
        return v;
    }
    for (k, v) in val.attrs() {
        if k.ends_with(":type") {
            return v;
        }
    }
    ""
}

fn is_skipped_media_tag(name: &str) -> bool {
    matches!(
        name,
        "head"
            | "script"
            | "style"
            | "img"
            | "image"
            | "svg"
            | "video"
            | "audio"
            | "iframe"
            | "object"
            | "embed"
            | "canvas"
            | "map"
            | "noscript"
            | "picture"
            | "source"
    )
}

fn is_footnote_container(el: ElementRef<'_>) -> bool {
    let et = element_epub_type(el);
    if !et.is_empty() && EPUB_TYPE_RE.is_match(et) {
        return true;
    }
    let name = el.value().name();
    if matches!(
        name,
        "aside" | "div" | "section" | "ol" | "ul" | "li" | "blockquote" | "p"
    ) {
        if let Some(cls) = el.value().attr("class") {
            if !cls.is_empty() && FOOTNOTE_CLS_RE.is_match(cls) {
                return true;
            }
        }
    }
    false
}

fn is_footnote_link(el: ElementRef<'_>) -> bool {
    let et = element_epub_type(el);
    if et.to_ascii_lowercase().contains("noteref") {
        return true;
    }
    if let Some(cls) = el.value().attr("class") {
        if !cls.is_empty() && FOOTNOTE_CLS_RE.is_match(cls) {
            return true;
        }
    }
    if let Some(href) = el.value().attr("href") {
        if let Some((_, frag)) = href.rsplit_once('#') {
            if !frag.is_empty() && FOOTNOTE_FRAG_RE.is_match(frag) {
                return true;
            }
        }
    }
    false
}

fn heading_level(name: &str) -> Option<u8> {
    match name {
        "h1" => Some(1),
        "h2" => Some(2),
        "h3" => Some(3),
        "h4" => Some(4),
        "h5" => Some(5),
        "h6" => Some(6),
        _ => None,
    }
}

fn is_block_tag(name: &str) -> bool {
    matches!(
        name,
        "p" | "div"
            | "li"
            | "blockquote"
            | "pre"
            | "dt"
            | "dd"
            | "tr"
            | "td"
            | "th"
            | "figcaption"
            | "br"
            | "hr"
            | "section"
            | "article"
            | "aside"
            | "header"
            | "footer"
    )
}

fn collect_plain_text(el: ElementRef<'_>, out: &mut String) {
    for child in el.children() {
        match child.value() {
            Node::Text(t) => out.push_str(&t.text),
            Node::Element(_) => {
                if let Some(child_el) = ElementRef::wrap(child) {
                    if !is_skipped_media_tag(&child_el.value().name().to_ascii_lowercase()) {
                        collect_plain_text(child_el, out);
                    }
                }
            }
            _ => {}
        }
    }
}

struct Walker {
    blocks: Vec<CleanBlock>,
    buf: String,
    level: u8,
}

impl Walker {
    fn new() -> Self {
        Self {
            blocks: Vec::new(),
            buf: String::new(),
            level: 0,
        }
    }

    fn flush(&mut self) {
        if self.buf.is_empty() {
            return;
        }
        let text = clean_text_inline(&self.buf);
        self.buf.clear();
        if text.is_empty() {
            return;
        }
        if self.level == 0 && is_noise_line(&text) {
            return;
        }
        self.blocks.push(CleanBlock {
            level: self.level,
            text,
        });
    }

    fn walk(&mut self, node: NodeRef<'_, Node>) {
        match node.value() {
            Node::Text(t) => {
                self.buf.push_str(&t.text);
            }
            Node::Element(_) => {
                let Some(el) = ElementRef::wrap(node) else {
                    return;
                };
                let name = el.value().name().to_ascii_lowercase();
                if is_skipped_media_tag(&name) || is_footnote_container(el) {
                    return;
                }
                if name == "a" && is_footnote_link(el) {
                    let mut raw = String::new();
                    collect_plain_text(el, &mut raw);
                    let trimmed = clean_text_inline(&raw);
                    if trimmed.is_empty() || FOOTNOTE_TEXT_ONLY_RE.is_match(&trimmed) {
                        return;
                    }
                    // Keep anchor text unwrapped
                    self.buf.push_str(&raw);
                    return;
                }
                if let Some(h) = heading_level(&name) {
                    self.flush();
                    let prev = self.level;
                    self.level = h;
                    for child in node.children() {
                        self.walk(child);
                    }
                    self.flush();
                    self.level = prev;
                    return;
                }
                if name == "br" || name == "hr" {
                    self.flush();
                    return;
                }
                if is_block_tag(&name) {
                    self.flush();
                    for child in node.children() {
                        self.walk(child);
                    }
                    self.flush();
                    return;
                }
                for child in node.children() {
                    self.walk(child);
                }
            }
            Node::Document | Node::Fragment => {
                for child in node.children() {
                    self.walk(child);
                }
            }
            _ => {}
        }
    }
}

/// Cleans an HTML/XHTML document into structured blocks and extracts title.
/// Returns `None` if total readable text is shorter than 10 characters.
pub fn html_to_chapter(html: &str, toc_title: Option<&str>) -> Option<CleanChapter> {
    let doc = Html::parse_document(html);
    let mut walker = Walker::new();
    let root = doc
        .select(&scraper::Selector::parse("body").unwrap())
        .next()
        .map(|el| *el)
        .unwrap_or_else(|| *doc.root_element());
    walker.walk(root);
    walker.flush();

    let blocks = walker.blocks;
    if blocks.is_empty() {
        return None;
    }

    let char_count: usize = blocks.iter().map(|b| b.text.chars().count()).sum();
    if char_count < 10 {
        return None;
    }

    let para_count = blocks.iter().filter(|b| b.level == 0).count();

    let title = blocks
        .iter()
        .find(|b| (1..=3).contains(&b.level) && !b.text.is_empty())
        .or_else(|| blocks.iter().find(|b| b.level > 0 && !b.text.is_empty()))
        .map(|b| b.text.clone())
        .or_else(|| {
            toc_title
                .map(clean_text_inline)
                .filter(|s| !s.is_empty())
        });

    Some(CleanChapter {
        title,
        blocks,
        char_count,
        para_count,
    })
}

/// Encodes cleaned blocks in compact `blocks_v1` UTF-8 format:
/// - `level == 0`: `<text>\n`
/// - `level in 1..=6`: `<level_byte><text>\n`
pub fn encode_blocks_v1(blocks: &[CleanBlock]) -> Vec<u8> {
    let approx: usize = blocks.iter().map(|b| b.text.len() + 2).sum();
    let mut out = Vec::with_capacity(approx);
    for (idx, b) in blocks.iter().enumerate() {
        if idx > 0 {
            out.push(b'\n');
        }
        if (1..=6).contains(&b.level) {
            out.push(b.level);
        }
        for ch in b.text.chars() {
            if ch == '\n' || ch == '\r' || (ch as u32) <= 0x06 {
                out.push(b' ');
            } else {
                let mut buf = [0u8; 4];
                out.extend_from_slice(ch.encode_utf8(&mut buf).as_bytes());
            }
        }
    }
    out
}

/// Decodes `blocks_v1` bytes back to `Vec<CleanBlock>`.
pub fn decode_blocks_v1(bytes: &[u8]) -> Vec<CleanBlock> {
    let Ok(text) = std::str::from_utf8(bytes) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for line in text.split('\n') {
        if line.is_empty() {
            continue;
        }
        let first = line.as_bytes()[0];
        if (1..=6).contains(&first) {
            out.push(CleanBlock {
                level: first,
                text: line[1..].to_string(),
            });
        } else {
            out.push(CleanBlock {
                level: 0,
                text: line.to_string(),
            });
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strips_footnotes_media_and_noise_lines() {
        let html = r##"
        <html><head><title>Ignored</title><style>p{color:red}</style></head>
        <body>
          <h1>第一章 启程</h1>
          <p>这是正文第一段，包含一个脚注引用<a epub:type="noteref" href="#fn1">[1]</a>和普通链接<a class="footnote" href="#fn2">详情</a>。</p>
          <p>12</p>
          <p>- 45 -</p>
          <aside epub:type="footnote" id="fn1"><p>这是应该被删除的脚注内容。</p></aside>
          <div class="footnote-list"><p>尾注也要删掉。</p></div>
          <img src="cover.jpg" alt="cover"/>
          <script>alert("x")</script>
          <p>这是正文第二段，包含零宽字符&#x200b;和&nbsp;实体。</p>
        </body></html>"##;

        let ch = html_to_chapter(html, Some("Fallback")).expect("chapter");
        assert_eq!(ch.title.as_deref(), Some("第一章 启程"));
        assert_eq!(ch.blocks.len(), 3);
        assert_eq!(ch.blocks[0], CleanBlock { level: 1, text: "第一章 启程".into() });
        assert_eq!(
            ch.blocks[1],
            CleanBlock {
                level: 0,
                text: "这是正文第一段，包含一个脚注引用和普通链接详情。".into()
            }
        );
        assert_eq!(
            ch.blocks[2],
            CleanBlock {
                level: 0,
                text: "这是正文第二段，包含零宽字符和 实体。".into()
            }
        );
    }

    #[test]
    fn blocks_v1_round_trip() {
        let blocks = vec![
            CleanBlock { level: 1, text: "Chapter 1".into() },
            CleanBlock { level: 0, text: "# Not a heading".into() },
            CleanBlock { level: 3, text: "Section".into() },
        ];
        let encoded = encode_blocks_v1(&blocks);
        let decoded = decode_blocks_v1(&encoded);
        assert_eq!(decoded, blocks);
    }

    #[test]
    fn decodes_gb18030_html() {
        let (gb, _, _) = encoding_rs::GB18030.encode("<p>你好世界，这是一段测试文本。</p>");
        let s = decode_html(&gb);
        assert!(s.contains("你好世界"));
    }
}

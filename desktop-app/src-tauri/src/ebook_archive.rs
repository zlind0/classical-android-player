//! Ultra-compressed, sharded ebook archive builder (`.podbooks.db`).
//!
//! Converts an entire book root (EPUB / MOBI / AZW / AZW3) into self-contained,
//! read-only SQLite shards (~1 GB each by default):
//! - Books within a root are randomly shuffled across shards (different roots
//!   never mix and each gets its own `archive_group_id` and output folder).
//! - Chapters are stripped of non-body noise (HTML/CSS/scripts/footnotes/media/
//!   page numbers), encoded as compact `blocks_v1`, and compressed per-chapter
//!   using Zstd with a trained 112 KB shared dictionary (`zstd_dict`).
//! - Covers are resized to max 400px, encoded as AVIF, and deduplicated by
//!   content hash in `covers`.

use crate::cover_avif::encode_cover_avif;
use crate::APP_NAME;
use crate::html_clean::{decode_html, encode_blocks_v1, html_to_chapter, CleanChapter};
use crate::mobi_parse::{parse_mobi, MobiError};
use anyhow::{anyhow, Context, Result};
use ego_tree::NodeRef;
use rand::seq::SliceRandom;
use rayon::prelude::*;
use rusqlite::{params, Connection};
use scraper::{Html, Selector};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::File;
use std::io::Read;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Instant, UNIX_EPOCH};
use walkdir::WalkDir;

pub const DEFAULT_SHARD_SIZE_BYTES: u64 = 1024 * 1024 * 1024; // 1 GiB
pub const DEFAULT_AVIF_MAX_PX: u32 = 400;
pub const DEFAULT_AVIF_QUALITY: f32 = 62.0;
const DICT_SIZE_BYTES: usize = 112 * 1024;
const DICT_SAMPLE_BOOKS: usize = 400;
const DICT_SAMPLE_MAX_TOTAL: usize = 16 * 1024 * 1024;
const ZSTD_LEVEL: i32 = 12;
const BATCH_SIZE: usize = 48;

const BANNED_CHAPTER_TITLES: &[&str] = &[
    "目录",
    "版权信息",
    "封面",
    "读累了记得休息一会",
    "附录",
    "后记",
    "致谢",
    "序言",
    "出版说明",
    "关于本书",
    "参考文献",
];

#[derive(Debug, Clone)]
pub struct ArchiveBuildOptions {
    pub root_id: i64,
    pub library_name: String,
    pub root_path: PathBuf,
    pub output_dir: PathBuf,
    pub shard_size_bytes: u64,
    pub avif_max_px: u32,
    pub avif_quality: f32,
    /// When true, adopt finalized shards known to the database (and any
    /// `.building` file in `output_dir`), skip books they contain, and keep
    /// writing where the last run stopped. When false, wipe the output
    /// directory and start over.
    pub resume: bool,
    /// Rows already registered for this root. They are the source of truth for
    /// resume: a restore or a moved output directory leaves the files outside
    /// `output_dir`, so scanning the directory alone would silently rebuild
    /// everything.
    pub existing_shards: Vec<ArchiveShardRecord>,
}

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveBuildProgress {
    pub root_id: i64,
    pub root_name: String,
    pub phase: String,
    pub processed: usize,
    pub total: usize,
    pub ok: usize,
    pub skipped: usize,
    pub failed: usize,
    pub shard_index: usize,
    pub shard_bytes: u64,
    pub current_file: String,
}

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveShardRecord {
    pub id: String,
    pub root_id: i64,
    pub group_id: String,
    pub shard_index: i64,
    pub shard_total: i64,
    pub file_path: String,
    pub file_name: String,
    pub book_count: i64,
    pub readable_books: i64,
    pub size_bytes: i64,
    pub sha256: String,
    pub built_at: i64,
}

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveBookError {
    pub file_name: String,
    pub file_path: String,
    pub message: String,
}

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveBuildSummary {
    pub root_id: i64,
    pub root_name: String,
    pub group_id: String,
    pub cancelled: bool,
    /// True when the run adopted existing shards instead of starting over.
    pub resumed: bool,
    /// Books that already existed in adopted shards before this run.
    pub adopted_books: usize,
    pub shards: Vec<ArchiveShardRecord>,
    pub ok: usize,
    pub skipped: usize,
    pub failed: usize,
    /// One entry per book that could not be parsed/packed, for the "view
    /// errors" dialog. Kept in memory only.
    pub errors: Vec<ArchiveBookError>,
    pub duration_ms: i64,
}

#[derive(Default)]
pub struct ArchiveBuildManager {
    active: Mutex<HashMap<i64, Arc<AtomicBool>>>,
}

impl ArchiveBuildManager {
    pub fn try_start(&self, root_id: i64) -> Result<Arc<AtomicBool>> {
        let mut guard = self.active.lock().unwrap_or_else(|p| p.into_inner());
        if guard.contains_key(&root_id) {
            return Err(anyhow!("该书库正在构建压缩归档"));
        }
        let flag = Arc::new(AtomicBool::new(false));
        guard.insert(root_id, flag.clone());
        Ok(flag)
    }

    pub fn finish(&self, root_id: i64) {
        let mut guard = self.active.lock().unwrap_or_else(|p| p.into_inner());
        guard.remove(&root_id);
    }

    pub fn cancel(&self, root_id: i64) -> bool {
        let guard = self.active.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(flag) = guard.get(&root_id) {
            flag.store(true, Ordering::Relaxed);
            true
        } else {
            false
        }
    }

    pub fn is_running(&self, root_id: i64) -> bool {
        let guard = self.active.lock().unwrap_or_else(|p| p.into_inner());
        guard.contains_key(&root_id)
    }
}

// ---------------------------------------------------------------------------
// Extracted book / TOC structures
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
struct TocItem {
    chapter_idx: usize,
    block_idx: usize,
    level: u8,
    title: String,
}

struct ExtractedBook {
    title: String,
    author: String,
    language: String,
    format: String,
    cover_raw: Option<Vec<u8>>,
    chapters: Vec<CleanChapter>,
    toc: Vec<TocItem>,
}

struct PreparedChapter {
    idx: usize,
    title: String,
    char_count: usize,
    para_count: usize,
    flags: i64,
    compressed: Vec<u8>,
}

struct PreparedCover {
    hash: [u8; 16],
    width: u32,
    height: u32,
    data: Vec<u8>,
}

struct PreparedBook {
    content_hash: [u8; 32],
    title: String,
    author: String,
    language: String,
    format: String,
    rel_path: String,
    dir_path: String,
    cover: Option<PreparedCover>,
    chapters: Vec<PreparedChapter>,
    toc: Vec<TocItem>,
    readable_chapters: usize,
    total_chars: usize,
    source_size: i64,
    source_mtime: i64,
}

// ---------------------------------------------------------------------------
// Full EPUB parser (metadata + cover + spine + nav/ncx TOC + cleaned chapters)
// ---------------------------------------------------------------------------

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(h), Some(l)) = (
                (bytes[i + 1] as char).to_digit(16),
                (bytes[i + 2] as char).to_digit(16),
            ) {
                out.push(((h << 4) | l) as u8);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn normalize_zip_path(base_dir: &Path, href: &str) -> String {
    let clean_href = href.split('#').next().unwrap_or(href).trim();
    let decoded = percent_decode(clean_href);
    let trimmed = decoded.trim_start_matches('/');
    let joined = if decoded.starts_with('/') {
        PathBuf::from(trimmed)
    } else {
        base_dir.join(trimmed)
    };
    let mut parts: Vec<String> = Vec::new();
    for c in joined.components() {
        match c {
            Component::ParentDir => {
                parts.pop();
            }
            Component::Normal(v) => {
                let s = v.to_string_lossy().to_string();
                if !s.is_empty() {
                    parts.push(s);
                }
            }
            _ => {}
        }
    }
    parts.join("/")
}

fn read_zip_entry(archive: &mut zip::ZipArchive<File>, name: &str) -> Option<Vec<u8>> {
    if let Ok(mut f) = archive.by_name(name) {
        let mut buf = Vec::new();
        if f.read_to_end(&mut buf).is_ok() {
            return Some(buf);
        }
    }
    let decoded = percent_decode(name);
    if decoded != name {
        if let Ok(mut f) = archive.by_name(&decoded) {
            let mut buf = Vec::new();
            if f.read_to_end(&mut buf).is_ok() {
                return Some(buf);
            }
        }
    }
    None
}

fn attr_ci<'a>(el: scraper::ElementRef<'a>, name: &str) -> Option<&'a str> {
    if let Some(v) = el.value().attr(name) {
        return Some(v);
    }
    for (k, v) in el.value().attrs() {
        if k.eq_ignore_ascii_case(name) {
            return Some(v);
        }
    }
    None
}

struct NavLink {
    href: String,
    title: String,
    level: u8,
}

fn parse_nav_toc(html: &str) -> Vec<NavLink> {
    let doc = Html::parse_document(html);
    let mut out = Vec::new();

    fn walk_nav(node: NodeRef<'_, scraper::Node>, depth: u8, out: &mut Vec<NavLink>) {
        if let Some(el) = scraper::ElementRef::wrap(node) {
            let tag = el.value().name();
            if tag.eq_ignore_ascii_case("a") {
                if let Some(href) = attr_ci(el, "href") {
                    let text: String = el.text().collect::<Vec<_>>().join(" ");
                    let title = text.split_whitespace().collect::<Vec<_>>().join(" ");
                    if !title.is_empty() && !href.is_empty() {
                        out.push(NavLink {
                            href: href.to_string(),
                            title,
                            level: depth.clamp(1, 6),
                        });
                    }
                }
                return;
            }
            let next_depth = if tag.eq_ignore_ascii_case("ol") || tag.eq_ignore_ascii_case("ul") {
                depth.saturating_add(1)
            } else {
                depth
            };
            for ch in node.children() {
                walk_nav(ch, next_depth, out);
            }
            return;
        }
        for ch in node.children() {
            walk_nav(ch, depth, out);
        }
    }

    let nav_sel = Selector::parse("nav").unwrap();
    let mut found_toc_nav = false;
    for nav in doc.select(&nav_sel) {
        let et = attr_ci(nav, "epub:type")
            .or_else(|| attr_ci(nav, "type"))
            .unwrap_or("");
        if et.to_ascii_lowercase().contains("toc") {
            found_toc_nav = true;
            walk_nav(*nav, 0, &mut out);
            break;
        }
    }
    if !found_toc_nav {
        if let Some(nav) = doc.select(&nav_sel).next() {
            walk_nav(*nav, 0, &mut out);
        }
    }
    out
}

fn parse_ncx_toc(xml: &str) -> Vec<NavLink> {
    let doc = Html::parse_fragment(xml);
    let mut out = Vec::new();

    fn walk_ncx(node: NodeRef<'_, scraper::Node>, depth: u8, out: &mut Vec<NavLink>) {
        if let Some(el) = scraper::ElementRef::wrap(node) {
            let name = el.value().name();
            if name.eq_ignore_ascii_case("navpoint") {
                let next_depth = depth.saturating_add(1);
                let mut label = String::new();
                let mut src = String::new();
                for ch in node.children() {
                    if let Some(ch_el) = scraper::ElementRef::wrap(ch) {
                        let cname = ch_el.value().name();
                        if cname.eq_ignore_ascii_case("navlabel") {
                            let t: String = ch_el.text().collect::<Vec<_>>().join(" ");
                            label = t.split_whitespace().collect::<Vec<_>>().join(" ");
                        } else if cname.eq_ignore_ascii_case("content") {
                            if let Some(s) = attr_ci(ch_el, "src") {
                                src = s.to_string();
                            }
                        }
                    }
                }
                if !label.is_empty() && !src.is_empty() {
                    out.push(NavLink {
                        href: src,
                        title: label,
                        level: next_depth.clamp(1, 6),
                    });
                }
                for ch in node.children() {
                    if let Some(ch_el) = scraper::ElementRef::wrap(ch) {
                        if ch_el.value().name().eq_ignore_ascii_case("navpoint") {
                            walk_ncx(ch, next_depth, out);
                        }
                    }
                }
                return;
            }
        }
        for ch in node.children() {
            walk_ncx(ch, depth, out);
        }
    }

    walk_ncx(*doc.root_element(), 0, &mut out);
    out
}

fn first_cover_img_in_xhtml(html: &str) -> Option<String> {
    let doc = Html::parse_document(html);
    if let Ok(sel) = Selector::parse("img") {
        if let Some(img) = doc.select(&sel).next() {
            if let Some(src) = attr_ci(img, "src") {
                if !src.trim().is_empty() {
                    return Some(src.trim().to_string());
                }
            }
        }
    }
    if let Ok(sel) = Selector::parse("image") {
        if let Some(img) = doc.select(&sel).next() {
            for attr_name in ["xlink:href", "href"] {
                if let Some(src) = attr_ci(img, attr_name) {
                    if !src.trim().is_empty() {
                        return Some(src.trim().to_string());
                    }
                }
            }
        }
    }
    None
}

fn parse_epub_full(path: &Path) -> Result<ExtractedBook> {
    let file = File::open(path).with_context(|| format!("open {}", path.display()))?;
    let mut archive = zip::ZipArchive::new(file).context("read epub zip")?;

    let container_bytes = read_zip_entry(&mut archive, "META-INF/container.xml")
        .ok_or_else(|| anyhow!("missing META-INF/container.xml"))?;
    let container_str = decode_html(&container_bytes);
    let container_doc = Html::parse_fragment(&container_str);
    let opf_path = container_doc
        .select(&Selector::parse("rootfile").unwrap())
        .next()
        .and_then(|el| attr_ci(el, "full-path"))
        .map(|s| s.trim().to_string())
        .ok_or_else(|| anyhow!("container.xml missing rootfile full-path"))?;

    let opf_bytes =
        read_zip_entry(&mut archive, &opf_path).ok_or_else(|| anyhow!("missing opf {opf_path}"))?;
    let opf_str = decode_html(&opf_bytes);
    let opf_doc = Html::parse_fragment(&opf_str);
    let opf_dir = Path::new(&opf_path)
        .parent()
        .map(|p| p.to_path_buf())
        .unwrap_or_default();

    let meta_text = |tag: &str| -> Option<String> {
        let sel = Selector::parse(tag).ok()?;
        for el in opf_doc.select(&sel) {
            let t: String = el.text().collect::<Vec<_>>().join(" ");
            let clean = t.split_whitespace().collect::<Vec<_>>().join(" ");
            if !clean.is_empty() {
                return Some(clean);
            }
        }
        None
    };

    let title = meta_text("dc\\:title")
        .or_else(|| meta_text("title"))
        .unwrap_or_else(|| {
            path.file_stem()
                .map(|s| s.to_string_lossy().to_string())
                .unwrap_or_else(|| "Untitled".to_string())
        });
    let author = meta_text("dc\\:creator")
        .or_else(|| meta_text("creator"))
        .unwrap_or_default();
    let language = meta_text("dc\\:language")
        .or_else(|| meta_text("language"))
        .unwrap_or_else(|| "zh".to_string());

    // Manifest: id -> (href, media_type, properties)
    let mut manifest: HashMap<String, (String, String, String)> = HashMap::new();
    let item_sel = Selector::parse("item").unwrap();
    for el in opf_doc.select(&item_sel) {
        let Some(id) = attr_ci(el, "id") else {
            continue;
        };
        let Some(href) = attr_ci(el, "href") else {
            continue;
        };
        let mt = attr_ci(el, "media-type").unwrap_or("");
        let props = attr_ci(el, "properties").unwrap_or("");
        manifest.insert(
            id.to_string(),
            (href.to_string(), mt.to_string(), props.to_string()),
        );
    }

    // Cover href discovery
    let mut cover_img_href: Option<String> = manifest
        .values()
        .find(|(_, mt, props)| {
            mt.starts_with("image/") && props.split_whitespace().any(|p| p == "cover-image")
        })
        .map(|(h, _, _)| h.clone());

    if cover_img_href.is_none() {
        let meta_sel = Selector::parse("meta").unwrap();
        for el in opf_doc.select(&meta_sel) {
            if attr_ci(el, "name").is_some_and(|n| n.eq_ignore_ascii_case("cover")) {
                if let Some(cid) = attr_ci(el, "content") {
                    if let Some((href, mt, _)) = manifest.get(cid) {
                        if mt.starts_with("image/") || mt.is_empty() {
                            cover_img_href = Some(href.clone());
                            break;
                        }
                    }
                }
            }
        }
    }

    if cover_img_href.is_none() {
        cover_img_href = manifest
            .iter()
            .find(|(id, (_, mt, _))| {
                mt.starts_with("image/") && id.to_ascii_lowercase().contains("cover")
            })
            .map(|(_, (h, _, _))| h.clone());
    }

    // Guide cover pages (skipped from body, fallback for cover image)
    let mut cover_doc_paths: HashSet<String> = HashSet::new();
    let ref_sel = Selector::parse("reference").unwrap();
    for el in opf_doc.select(&ref_sel) {
        if attr_ci(el, "type").is_some_and(|t| t.eq_ignore_ascii_case("cover")) {
            if let Some(href) = attr_ci(el, "href") {
                let norm = normalize_zip_path(&opf_dir, href);
                if !norm.is_empty() {
                    if cover_img_href.is_none() {
                        if let Some(bytes) = read_zip_entry(&mut archive, &norm) {
                            let html = decode_html(&bytes);
                            if let Some(img_rel) = first_cover_img_in_xhtml(&html) {
                                let page_dir = Path::new(&norm)
                                    .parent()
                                    .map(|p| p.to_path_buf())
                                    .unwrap_or_default();
                                let resolved = normalize_zip_path(&page_dir, &img_rel);
                                cover_img_href = Some(resolved);
                            }
                        }
                    }
                    if let Some(bn) = Path::new(&norm).file_name().and_then(|s| s.to_str()) {
                        cover_doc_paths.insert(bn.to_string());
                    }
                    cover_doc_paths.insert(norm);
                }
            }
        }
    }

    let cover_raw = cover_img_href.and_then(|href| {
        let p = if href.contains('/') && read_zip_entry(&mut archive, &href).is_some() {
            href
        } else {
            normalize_zip_path(&opf_dir, &href)
        };
        read_zip_entry(&mut archive, &p)
    });

    // Spine
    let mut spine: Vec<(String, bool)> = Vec::new();
    let itemref_sel = Selector::parse("itemref").unwrap();
    for el in opf_doc.select(&itemref_sel) {
        let Some(idref) = attr_ci(el, "idref") else {
            continue;
        };
        let linear = !attr_ci(el, "linear").is_some_and(|v| v.eq_ignore_ascii_case("no"));
        if let Some((href, mt, _)) = manifest.get(idref) {
            if mt.is_empty() || mt.contains("html") || mt.contains("xml") {
                spine.push((normalize_zip_path(&opf_dir, href), linear));
            }
        }
    }
    if spine.is_empty() {
        return Err(anyhow!("epub spine is empty"));
    }

    // TOC links (EPUB3 nav first, then NCX)
    let mut nav_links: Vec<(String, String, u8)> = Vec::new();
    let nav_href = manifest
        .values()
        .find(|(_, _, props)| props.split_whitespace().any(|p| p == "nav"))
        .map(|(h, _, _)| h.clone());
    if let Some(href) = nav_href {
        let nav_path = normalize_zip_path(&opf_dir, &href);
        let nav_dir = Path::new(&nav_path)
            .parent()
            .map(|p| p.to_path_buf())
            .unwrap_or_default();
        if let Some(bytes) = read_zip_entry(&mut archive, &nav_path) {
            let html = decode_html(&bytes);
            for l in parse_nav_toc(&html) {
                nav_links.push((normalize_zip_path(&nav_dir, &l.href), l.title, l.level));
            }
        }
    }
    if nav_links.is_empty() {
        let spine_toc_id = opf_doc
            .select(&Selector::parse("spine").unwrap())
            .next()
            .and_then(|el| attr_ci(el, "toc"))
            .map(|s| s.to_string());
        let ncx_href = manifest
            .values()
            .find(|(_, mt, _)| mt == "application/x-dtbncx+xml")
            .map(|(h, _, _)| h.clone())
            .or_else(|| {
                spine_toc_id
                    .as_deref()
                    .and_then(|id| manifest.get(id))
                    .map(|(h, _, _)| h.clone())
            });
        if let Some(href) = ncx_href {
            let ncx_path = normalize_zip_path(&opf_dir, &href);
            let ncx_dir = Path::new(&ncx_path)
                .parent()
                .map(|p| p.to_path_buf())
                .unwrap_or_default();
            if let Some(bytes) = read_zip_entry(&mut archive, &ncx_path) {
                let xml = decode_html(&bytes);
                for l in parse_ncx_toc(&xml) {
                    nav_links.push((normalize_zip_path(&ncx_dir, &l.href), l.title, l.level));
                }
            }
        }
    }

    let mut toc_title_map: HashMap<String, String> = HashMap::new();
    for (resolved, t, _) in &nav_links {
        toc_title_map
            .entry(resolved.clone())
            .or_insert_with(|| t.clone());
        if let Some(bn) = Path::new(resolved).file_name().and_then(|s| s.to_str()) {
            toc_title_map
                .entry(bn.to_string())
                .or_insert_with(|| t.clone());
        }
    }

    // Parse chapters
    let mut chapters = Vec::new();
    let mut entry_to_chapter: HashMap<String, usize> = HashMap::new();
    for (entry_path, linear) in &spine {
        if !linear {
            continue;
        }
        let bn = Path::new(entry_path)
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("");
        if cover_doc_paths.contains(entry_path) || (!bn.is_empty() && cover_doc_paths.contains(bn))
        {
            continue;
        }
        let Some(bytes) = read_zip_entry(&mut archive, entry_path) else {
            continue;
        };
        let html = decode_html(&bytes);
        let toc_title = toc_title_map
            .get(entry_path)
            .or_else(|| toc_title_map.get(bn))
            .map(|s| s.as_str());
        if let Some(mut ch) = html_to_chapter(&html, toc_title) {
            let ci = chapters.len();
            if ch.title.is_none() {
                ch.title = Some(format!("第 {} 章", ci + 1));
            }
            entry_to_chapter.insert(entry_path.clone(), ci);
            chapters.push(ch);
        }
    }

    if chapters.is_empty() {
        return Err(anyhow!("epub has no readable chapters"));
    }

    // Build TOC mapped to final chapter indices
    let mut toc: Vec<TocItem> = Vec::new();
    for (resolved, t, level) in nav_links {
        if let Some(&ci) = entry_to_chapter.get(&resolved) {
            toc.push(TocItem {
                chapter_idx: ci,
                block_idx: 0,
                level,
                title: t,
            });
        }
    }
    if toc.is_empty() {
        for (ci, ch) in chapters.iter().enumerate() {
            if let Some(ref t) = ch.title {
                toc.push(TocItem {
                    chapter_idx: ci,
                    block_idx: 0,
                    level: 1,
                    title: t.clone(),
                });
            }
        }
    }

    Ok(ExtractedBook {
        title,
        author,
        language,
        format: "epub".to_string(),
        cover_raw,
        chapters,
        toc,
    })
}

fn extract_book(path: &Path) -> Result<ExtractedBook> {
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    match ext.as_str() {
        "epub" => parse_epub_full(path),
        "mobi" | "azw" | "azw3" => match parse_mobi(path) {
            Ok(m) => {
                let mut toc = Vec::new();
                for (ci, ch) in m.chapters.iter().enumerate() {
                    let mut added = false;
                    for (bi, b) in ch.blocks.iter().enumerate() {
                        if (1..=2).contains(&b.level) && !b.text.is_empty() {
                            toc.push(TocItem {
                                chapter_idx: ci,
                                block_idx: bi,
                                level: b.level,
                                title: b.text.clone(),
                            });
                            added = true;
                        }
                    }
                    if !added {
                        if let Some(ref t) = ch.title {
                            toc.push(TocItem {
                                chapter_idx: ci,
                                block_idx: 0,
                                level: 1,
                                title: t.clone(),
                            });
                        }
                    }
                }
                Ok(ExtractedBook {
                    title: m.title,
                    author: m.author,
                    language: m.language,
                    format: ext,
                    cover_raw: m.cover,
                    chapters: m.chapters,
                    toc,
                })
            }
            Err(MobiError::DrmProtected) => Err(anyhow!("DRM protected")),
            Err(e) => Err(anyhow!("{e}")),
        },
        _ => Err(anyhow!("unsupported format: {ext}")),
    }
}

/// Runs [`extract_book`] behind a panic guard. A single malformed book should
/// count as `failed` in the build summary instead of aborting the whole batch
/// (and surfacing a raw `task ... panicked` error in the UI).
fn extract_book_guarded(path: &Path) -> Result<ExtractedBook> {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| extract_book(path))) {
        Ok(result) => result,
        Err(payload) => {
            let msg = payload
                .downcast_ref::<&str>()
                .map(|s| (*s).to_string())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "unknown panic".to_string());
            Err(anyhow!("parser panicked: {msg}"))
        }
    }
}

// ---------------------------------------------------------------------------
// Helpers: hashing, random-reading chapter flag, compression
// ---------------------------------------------------------------------------

fn sha256_file(path: &Path) -> Result<[u8; 32]> {
    let mut f = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let digest = hasher.finalize();
    let mut out = [0u8; 32];
    out.copy_from_slice(&digest);
    Ok(out)
}

pub fn sha256_file_hex(path: &Path) -> Result<String> {
    let bytes = sha256_file(path)?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}

fn is_chapter_readable_for_feed(title: &str, ch: &CleanChapter) -> bool {
    if ch.char_count < 80 || ch.para_count < 10 {
        return false;
    }
    for banned in BANNED_CHAPTER_TITLES {
        if title.contains(banned) {
            return false;
        }
    }
    true
}

fn compress_payload(raw: &[u8], dict: Option<&[u8]>) -> Result<Vec<u8>> {
    match dict {
        Some(d) => {
            let mut comp = zstd::bulk::Compressor::with_dictionary(ZSTD_LEVEL, d)?;
            Ok(comp.compress(raw)?)
        }
        None => Ok(zstd::bulk::compress(raw, ZSTD_LEVEL)?),
    }
}

fn prepare_book(
    root_path: &Path,
    file_path: &Path,
    dict: Option<&[u8]>,
    avif_max_px: u32,
    avif_quality: f32,
    existing_hashes: &HashSet<[u8; 32]>,
) -> Result<Option<PreparedBook>> {
    let content_hash = sha256_file(file_path)?;
    if existing_hashes.contains(&content_hash) {
        return Ok(None);
    }

    let meta = std::fs::metadata(file_path)?;
    let source_size = meta.len() as i64;
    let source_mtime = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    let extracted = extract_book_guarded(file_path)?;
    let rel = relative_book_path(root_path, file_path);
    let dir_path = Path::new(&rel)
        .parent()
        .map(|p| p.to_string_lossy().replace('\\', "/"))
        .unwrap_or_default();

    let cover = extracted
        .cover_raw
        .as_deref()
        .and_then(|raw| encode_cover_avif(raw, avif_max_px, avif_quality).ok())
        .map(|c| PreparedCover {
            hash: c.hash,
            width: c.width,
            height: c.height,
            data: c.data,
        });

    let mut prepared_chapters = Vec::with_capacity(extracted.chapters.len());
    let mut readable_chapters = 0usize;
    let mut total_chars = 0usize;

    for (idx, ch) in extracted.chapters.iter().enumerate() {
        let title = ch.title.clone().unwrap_or_default();
        let readable = is_chapter_readable_for_feed(&title, ch);
        if readable {
            readable_chapters += 1;
        }
        total_chars += ch.char_count;
        let encoded = encode_blocks_v1(&ch.blocks);
        let compressed = compress_payload(&encoded, dict)?;
        prepared_chapters.push(PreparedChapter {
            idx,
            title,
            char_count: ch.char_count,
            para_count: ch.para_count,
            flags: if readable { 1 } else { 0 },
            compressed,
        });
    }

    Ok(Some(PreparedBook {
        content_hash,
        title: extracted.title,
        author: extracted.author,
        language: extracted.language,
        format: extracted.format,
        rel_path: rel,
        dir_path,
        cover,
        chapters: prepared_chapters,
        toc: extracted.toc,
        readable_chapters,
        total_chars,
        source_size,
        source_mtime,
    }))
}

// ---------------------------------------------------------------------------
// Shard SQLite schema & writer
// ---------------------------------------------------------------------------

const ARCHIVE_SCHEMA: &str = r#"
CREATE TABLE meta (
    key   TEXT PRIMARY KEY,
    value BLOB NOT NULL
);

CREATE TABLE covers (
    hash   BLOB PRIMARY KEY,
    width  INTEGER NOT NULL,
    height INTEGER NOT NULL,
    data   BLOB NOT NULL
);

CREATE TABLE books (
    id                INTEGER PRIMARY KEY,
    content_hash      BLOB NOT NULL UNIQUE,
    title             TEXT NOT NULL,
    author            TEXT NOT NULL DEFAULT '',
    language          TEXT NOT NULL DEFAULT 'zh',
    format            TEXT NOT NULL,
    rel_path          TEXT NOT NULL,
    dir_path          TEXT NOT NULL,
    cover_hash        BLOB REFERENCES covers(hash),
    chapter_count     INTEGER NOT NULL,
    readable_chapters INTEGER NOT NULL DEFAULT 0,
    total_chars       INTEGER NOT NULL DEFAULT 0,
    source_size       INTEGER NOT NULL DEFAULT 0,
    source_mtime      INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX idx_books_dir      ON books(dir_path, title COLLATE NOCASE);
CREATE INDEX idx_books_title    ON books(title COLLATE NOCASE);
CREATE INDEX idx_books_author   ON books(author COLLATE NOCASE);
CREATE INDEX idx_books_readable ON books(readable_chapters) WHERE readable_chapters > 0;

CREATE TABLE chapters (
    book_id    INTEGER NOT NULL REFERENCES books(id),
    idx        INTEGER NOT NULL,
    title      TEXT NOT NULL DEFAULT '',
    char_count INTEGER NOT NULL DEFAULT 0,
    para_count INTEGER NOT NULL DEFAULT 0,
    flags      INTEGER NOT NULL DEFAULT 0,
    content    BLOB NOT NULL,
    PRIMARY KEY (book_id, idx)
) WITHOUT ROWID;

CREATE TABLE toc (
    book_id     INTEGER NOT NULL REFERENCES books(id),
    ord         INTEGER NOT NULL,
    chapter_idx INTEGER NOT NULL,
    block_idx   INTEGER NOT NULL DEFAULT 0,
    level       INTEGER NOT NULL DEFAULT 1,
    title       TEXT NOT NULL,
    PRIMARY KEY (book_id, ord)
) WITHOUT ROWID;
"#;

struct ShardWriter {
    conn: Connection,
    building_path: PathBuf,
    final_path: PathBuf,
    file_name: String,
    shard_index: i64,
    group_id: String,
    root_id: i64,
    library_name: String,
    next_book_id: i64,
    book_count: i64,
    readable_books: i64,
    avif_max_px: u32,
    codec: String,
    dict: Option<Vec<u8>>,
}

fn sanitize_filename_prefix(name: &str) -> String {
    let cleaned: String = name
        .chars()
        .map(|c| {
            if c.is_control() || matches!(c, '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|') {
                '_'
            } else {
                c
            }
        })
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        "library".to_string()
    } else {
        trimmed.to_string()
    }
}

impl ShardWriter {
    fn open_new(
        output_dir: &Path,
        prefix: &str,
        shard_index: i64,
        group_id: &str,
        root_id: i64,
        root_path: &Path,
        library_name: &str,
        avif_max_px: u32,
        dict: Option<&[u8]>,
    ) -> Result<Self> {
        std::fs::create_dir_all(output_dir)?;
        let file_name = format!("{prefix}_{shard_index:03}.podbooks.db");
        let final_path = output_dir.join(&file_name);
        let building_path = output_dir.join(format!("{file_name}.building"));
        let _ = std::fs::remove_file(&building_path);

        let conn = Connection::open(&building_path)
            .with_context(|| format!("create archive shard {}", building_path.display()))?;
        conn.execute_batch(
            "PRAGMA page_size = 8192;
             PRAGMA journal_mode = MEMORY;
             PRAGMA synchronous = OFF;
             PRAGMA temp_store = MEMORY;",
        )?;
        conn.execute_batch(ARCHIVE_SCHEMA)?;

        let codec = if dict.is_some() {
            "zstd_dict".to_string()
        } else {
            "zstd".to_string()
        };

        {
            let mut stmt = conn.prepare("INSERT INTO meta(key, value) VALUES (?1, ?2)")?;
            stmt.execute(params!["magic", b"podbooks".as_slice()])?;
            stmt.execute(params!["schema_version", b"1".as_slice()])?;
            stmt.execute(params!["content_format", b"blocks_v1".as_slice()])?;
            stmt.execute(params!["codec", codec.as_bytes()])?;
            if let Some(d) = dict {
                stmt.execute(params!["zstd_dict", d])?;
            }
            stmt.execute(params!["archive_group_id", group_id.as_bytes()])?;
            stmt.execute(params!["root_key", root_id.to_string().as_bytes()])?;
            stmt.execute(params![
                "source_root_path",
                root_path.to_string_lossy().as_bytes()
            ])?;
            stmt.execute(params!["library_name", library_name.as_bytes()])?;
            stmt.execute(params!["shard_index", shard_index.to_string().as_bytes()])?;
            stmt.execute(params!["shard_total", b"1".as_slice()])?;
            stmt.execute(params!["cover_format", b"avif".as_slice()])?;
            stmt.execute(params!["cover_max_px", avif_max_px.to_string().as_bytes()])?;
        }

        Ok(Self {
            conn,
            building_path,
            final_path,
            file_name,
            shard_index,
            group_id: group_id.to_string(),
            root_id,
            library_name: library_name.to_string(),
            next_book_id: 1,
            book_count: 0,
            readable_books: 0,
            avif_max_px,
            codec,
            dict: dict.map(|d| d.to_vec()),
        })
    }

    /// Re-opens a `.podbooks.db.building` left behind by an interrupted run so
    /// the next batch continues appending instead of throwing that shard away.
    /// The existing meta (group, shard index, dictionary, codec) is trusted.
    fn open_existing(
        building_path: &Path,
        group_id: &str,
        root_id: i64,
        library_name: &str,
        avif_max_px: u32,
        dict: Option<Vec<u8>>,
    ) -> Result<Self> {
        let conn = Connection::open(building_path)
            .with_context(|| format!("reopen archive shard {}", building_path.display()))?;
        conn.execute_batch(
            "PRAGMA journal_mode = MEMORY;
             PRAGMA synchronous = OFF;
             PRAGMA temp_store = MEMORY;",
        )?;

        let meta_string = |key: &str| -> Option<String> {
            conn.query_row(
                "SELECT value FROM meta WHERE key = ?1",
                params![key],
                |row| row.get::<_, Vec<u8>>(0),
            )
            .ok()
            .map(|raw| String::from_utf8_lossy(&raw).to_string())
        };

        let shard_index = meta_string("shard_index")
            .and_then(|v| v.parse::<i64>().ok())
            .unwrap_or(1);
        let codec = meta_string("codec").unwrap_or_else(|| "zstd".to_string());
        let book_count: i64 = conn
            .query_row("SELECT COUNT(*) FROM books", [], |row| row.get(0))
            .unwrap_or(0);
        let readable_books: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM books WHERE readable_chapters > 0",
                [],
                |row| row.get(0),
            )
            .unwrap_or(0);
        let next_book_id: i64 = conn
            .query_row("SELECT COALESCE(MAX(id), 0) + 1 FROM books", [], |row| {
                row.get(0)
            })
            .unwrap_or(1);

        let file_name = {
            let raw = building_path
                .file_name()
                .and_then(|name| name.to_str())
                .unwrap_or_default();
            raw.strip_suffix(".building").unwrap_or(raw).to_string()
        };
        let final_path = building_path.with_file_name(&file_name);

        Ok(Self {
            conn,
            building_path: building_path.to_path_buf(),
            final_path,
            file_name,
            shard_index,
            group_id: group_id.to_string(),
            root_id,
            library_name: library_name.to_string(),
            next_book_id,
            book_count,
            readable_books,
            avif_max_px,
            codec,
            dict,
        })
    }

    fn write_batch(&mut self, books: &[PreparedBook]) -> Result<()> {
        let tx = self.conn.transaction()?;
        {
            let mut cover_stmt = tx.prepare_cached(
                "INSERT OR IGNORE INTO covers(hash, width, height, data) VALUES (?1, ?2, ?3, ?4)",
            )?;
            let mut book_stmt = tx.prepare_cached(
                "INSERT INTO books(
                    id, content_hash, title, author, language, format, rel_path, dir_path,
                    cover_hash, chapter_count, readable_chapters, total_chars, source_size, source_mtime
                 ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14)",
            )?;
            let mut ch_stmt = tx.prepare_cached(
                "INSERT INTO chapters(book_id, idx, title, char_count, para_count, flags, content)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
            )?;
            let mut toc_stmt = tx.prepare_cached(
                "INSERT INTO toc(book_id, ord, chapter_idx, block_idx, level, title)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
            )?;

            for book in books {
                let cover_hash_opt = if let Some(ref cov) = book.cover {
                    cover_stmt.execute(params![
                        cov.hash.as_slice(),
                        cov.width as i64,
                        cov.height as i64,
                        cov.data.as_slice(),
                    ])?;
                    Some(cov.hash.as_slice())
                } else {
                    None
                };

                let book_id = self.next_book_id;
                self.next_book_id += 1;

                book_stmt.execute(params![
                    book_id,
                    book.content_hash.as_slice(),
                    book.title,
                    book.author,
                    book.language,
                    book.format,
                    book.rel_path,
                    book.dir_path,
                    cover_hash_opt,
                    book.chapters.len() as i64,
                    book.readable_chapters as i64,
                    book.total_chars as i64,
                    book.source_size,
                    book.source_mtime,
                ])?;

                for ch in &book.chapters {
                    ch_stmt.execute(params![
                        book_id,
                        ch.idx as i64,
                        ch.title,
                        ch.char_count as i64,
                        ch.para_count as i64,
                        ch.flags,
                        ch.compressed.as_slice(),
                    ])?;
                }

                for (ord, t) in book.toc.iter().enumerate() {
                    toc_stmt.execute(params![
                        book_id,
                        ord as i64,
                        t.chapter_idx as i64,
                        t.block_idx as i64,
                        t.level as i64,
                        t.title,
                    ])?;
                }

                self.book_count += 1;
                if book.readable_chapters > 0 {
                    self.readable_books += 1;
                }
            }
        }
        tx.commit()?;
        Ok(())
    }

    fn current_size_bytes(&self) -> u64 {
        let page_count: i64 = self
            .conn
            .pragma_query_value(None, "page_count", |r| r.get(0))
            .unwrap_or(0);
        let page_size: i64 = self
            .conn
            .pragma_query_value(None, "page_size", |r| r.get(0))
            .unwrap_or(8192);
        (page_count.max(0) as u64) * (page_size.max(0) as u64)
    }

    fn finalize(self, built_at: i64) -> Result<ArchiveShardRecord> {
        let conn = self.conn;
        {
            let mut stmt = conn.prepare(
                "INSERT INTO meta(key, value) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            )?;
            stmt.execute(params![
                "book_count",
                self.book_count.to_string().as_bytes()
            ])?;
            stmt.execute(params![
                "readable_books",
                self.readable_books.to_string().as_bytes()
            ])?;
            stmt.execute(params!["built_at", built_at.to_string().as_bytes()])?;
            // Keep unused fields referenced cleanly
            let _ = (
                &self.library_name,
                self.avif_max_px,
                &self.codec,
                &self.dict,
            );
        }

        conn.execute_batch(
            "PRAGMA journal_mode = DELETE;
             VACUUM;
             ANALYZE;",
        )?;
        drop(conn);

        if self.final_path.exists() {
            let _ = std::fs::remove_file(&self.final_path);
        }
        std::fs::rename(&self.building_path, &self.final_path)?;

        // Ensure zero sqlite sidecar files remain alongside the archive
        for ext in ["-wal", "-shm", "-journal"] {
            let _ = std::fs::remove_file(format!("{}{ext}", self.final_path.display()));
            let _ = std::fs::remove_file(format!("{}{ext}", self.building_path.display()));
        }

        let size_bytes = std::fs::metadata(&self.final_path)?.len() as i64;
        let sha256 = sha256_file_hex(&self.final_path)?;

        Ok(ArchiveShardRecord {
            id: format!("{}:{}", self.group_id, self.shard_index),
            root_id: self.root_id,
            group_id: self.group_id,
            shard_index: self.shard_index,
            shard_total: 1,
            file_path: self.final_path.to_string_lossy().to_string(),
            file_name: self.file_name,
            book_count: self.book_count,
            readable_books: self.readable_books,
            size_bytes,
            sha256,
            built_at,
        })
    }

    fn abort(self) {
        drop(self.conn);
        let _ = std::fs::remove_file(&self.building_path);
    }
}

fn update_shard_total(record: &mut ArchiveShardRecord, total: i64) -> Result<()> {
    let path = Path::new(&record.file_path);
    {
        let conn = Connection::open(path)?;
        conn.execute_batch("PRAGMA journal_mode = DELETE;")?;
        conn.execute(
            "INSERT INTO meta(key, value) VALUES ('shard_total', ?1)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![total.to_string().as_bytes()],
        )?;
    }
    for ext in ["-wal", "-shm", "-journal"] {
        let _ = std::fs::remove_file(format!("{}{ext}", path.display()));
    }
    record.shard_total = total;
    record.size_bytes = std::fs::metadata(path)?.len() as i64;
    record.sha256 = sha256_file_hex(path)?;
    Ok(())
}

// ---------------------------------------------------------------------------
// Public entry point
// ---------------------------------------------------------------------------

fn is_supported_ebook(path: &Path) -> bool {
    path.extension()
        .and_then(|e| e.to_str())
        .map(|e| {
            matches!(
                e.to_ascii_lowercase().as_str(),
                "epub" | "mobi" | "azw" | "azw3"
            )
        })
        .unwrap_or(false)
}

fn discover_ebook_files(root_path: &Path) -> Vec<PathBuf> {
    let mut files = Vec::new();
    for entry in WalkDir::new(root_path)
        .follow_links(false)
        .into_iter()
        .flatten()
    {
        let path = entry.path();
        if path.is_file() && is_supported_ebook(path) {
            files.push(path.to_path_buf());
        }
    }
    files
}

fn train_dictionary(files: &[PathBuf], cancel: &AtomicBool) -> Option<Vec<u8>> {
    if files.is_empty() {
        return None;
    }
    let sample_paths: Vec<&PathBuf> = files.iter().take(DICT_SAMPLE_BOOKS).collect();
    let sampled_chunks: Vec<Vec<u8>> = sample_paths
        .par_iter()
        .flat_map_iter(|p| {
            if cancel.load(Ordering::Relaxed) {
                return Vec::new();
            }
            let Ok(book) = extract_book_guarded(p) else {
                return Vec::new();
            };
            book.chapters
                .into_iter()
                .take(3)
                .map(|c| encode_blocks_v1(&c.blocks))
                .filter(|b| b.len() >= 128 && b.len() <= 64 * 1024)
                .collect::<Vec<_>>()
        })
        .collect();

    let mut total = 0usize;
    let mut selected: Vec<Vec<u8>> = Vec::new();
    for chunk in sampled_chunks {
        if total + chunk.len() > DICT_SAMPLE_MAX_TOTAL {
            break;
        }
        total += chunk.len();
        selected.push(chunk);
    }

    if selected.len() < 20 || total < 256 * 1024 {
        return None;
    }
    zstd::dict::from_samples(&selected, DICT_SIZE_BYTES).ok()
}

fn relative_book_path(root_path: &Path, file_path: &Path) -> String {
    file_path
        .strip_prefix(root_path)
        .unwrap_or(file_path)
        .to_string_lossy()
        .replace('\\', "/")
}

/// Books already stored inside one shard, used to avoid re-packing them.
struct AdoptedShardBooks {
    rel_paths: Vec<String>,
    hashes: Vec<[u8; 32]>,
    book_count: i64,
    readable_books: i64,
}

fn read_adopted_shard_books(path: &Path) -> Result<AdoptedShardBooks> {
    let conn = Connection::open_with_flags(
        path,
        rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY | rusqlite::OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .with_context(|| format!("open archive shard {}", path.display()))?;

    let mut rel_paths = Vec::new();
    {
        let mut stmt = conn.prepare("SELECT rel_path FROM books")?;
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            rel_paths.push(row.get::<_, String>(0)?);
        }
    }

    let mut hashes = Vec::new();
    {
        let mut stmt = conn.prepare("SELECT content_hash FROM books")?;
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            let raw: Vec<u8> = row.get(0)?;
            if raw.len() == 32 {
                let mut hash = [0u8; 32];
                hash.copy_from_slice(&raw);
                hashes.push(hash);
            }
        }
    }

    let book_count: i64 = conn.query_row("SELECT COUNT(*) FROM books", [], |row| row.get(0))?;
    let readable_books: i64 = conn.query_row(
        "SELECT COUNT(*) FROM books WHERE readable_chapters > 0",
        [],
        |row| row.get(0),
    )?;

    Ok(AdoptedShardBooks {
        rel_paths,
        hashes,
        book_count,
        readable_books,
    })
}

fn read_archive_shard_dict(path: &Path) -> Result<Option<Vec<u8>>> {
    let conn = Connection::open_with_flags(
        path,
        rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY | rusqlite::OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .with_context(|| format!("open archive shard {}", path.display()))?;
    match conn.query_row(
        "SELECT value FROM meta WHERE key = 'zstd_dict'",
        [],
        |row| row.get::<_, Vec<u8>>(0),
    ) {
        Ok(dict) => Ok(Some(dict)),
        Err(rusqlite::Error::QueryReturnedNoRows) => Ok(None),
        Err(err) => Err(err.into()),
    }
}

fn shard_matches_root(meta: &ShardMeta, root_id: i64, root_path: &Path) -> bool {
    if meta.root_key == Some(root_id) {
        return true;
    }
    let Some(source) = meta.source_root_path.as_deref() else {
        return false;
    };
    let source = Path::new(source);
    if source == root_path {
        return true;
    }
    match (source.canonicalize(), root_path.canonicalize()) {
        (Ok(a), Ok(b)) => a == b,
        _ => false,
    }
}

struct AdoptedBuilding {
    path: PathBuf,
    shard_index: i64,
    dict: Option<Vec<u8>>,
    rel_paths: Vec<String>,
    hashes: Vec<[u8; 32]>,
    book_count: i64,
}

struct AdoptedArchive {
    group_id: String,
    shards: Vec<ArchiveShardRecord>,
    rel_paths: HashSet<String>,
    hashes: HashSet<[u8; 32]>,
    book_count: usize,
    dict: Option<Vec<u8>>,
    building: Option<AdoptedBuilding>,
}

/// Adopts the shards that the database already knows about.
///
/// Restore only registers rows and does not rewrite shard meta, and a resumed
/// build may write new shards to a different disk than the existing ones.
/// Therefore the rows, not `output_dir`, are the primary source for
/// "continue": otherwise a moved or restored archive is silently rebuilt from
/// scratch.
fn collect_adopted_from_records(
    records: &[ArchiveShardRecord],
    root_id: i64,
    output_dir: &Path,
) -> Result<Option<AdoptedArchive>> {
    if records.is_empty() {
        return Ok(None);
    }

    let mut groups: HashMap<String, Vec<ArchiveShardRecord>> = HashMap::new();
    for record in records {
        groups
            .entry(record.group_id.clone())
            .or_default()
            .push(record.clone());
    }

    let mut best: Option<(Vec<ArchiveShardRecord>, (usize, i64))> = None;
    let mut problems: Vec<String> = Vec::new();

    for (group_id, mut group) in groups {
        group.sort_by_key(|s| s.shard_index);
        group.dedup_by_key(|s| s.shard_index);

        let mut complete = true;
        for (position, shard) in group.iter().enumerate() {
            let expected = position as i64 + 1;
            if shard.shard_index != expected {
                problems.push(format!("{group_id} 缺少第 {expected} 片"));
                complete = false;
                break;
            }
            if !Path::new(&shard.file_path).is_file() {
                problems.push(format!(
                    "{group_id} 第 {} 片文件不存在: {}",
                    shard.shard_index, shard.file_path
                ));
                complete = false;
                break;
            }
        }
        if !complete {
            continue;
        }

        let built_at = group.iter().map(|s| s.built_at).max().unwrap_or(0);
        // Prefer the group that already holds the most shards; only break ties
        // by build time. A stray newer one-shard import must not shadow a
        // complete archive and cause the other shards to be rewritten.
        let score = (group.len(), built_at);
        if best
            .as_ref()
            .map_or(true, |(_, best_score)| score > *best_score)
        {
            best = Some((group, score));
        }
    }

    let Some((shard_records, _)) = best else {
        return Err(anyhow!(
            "数据库中有 {} 个分片记录，但找不到完整可用的分片文件：{}。请检查还原目录，或点「重新构建」从零开始。",
            records.len(),
            problems.join("；")
        ));
    };

    let mut shards: Vec<ArchiveShardRecord> = Vec::with_capacity(shard_records.len());
    let mut rel_paths: HashSet<String> = HashSet::new();
    let mut hashes: HashSet<[u8; 32]> = HashSet::new();
    let mut book_count = 0usize;
    let mut dict: Option<Vec<u8>> = None;
    let mut group_id = String::new();
    let mut last_index = 0i64;

    for record in &shard_records {
        let path = Path::new(&record.file_path);
        let meta = read_archive_shard_meta(path)
            .with_context(|| format!("读取压缩分片失败: {}", path.display()))?;
        if meta.shard_index != record.shard_index {
            return Err(anyhow!(
                "分片 {} 的序号与数据库记录不一致（文件第 {} 片，记录第 {} 片）",
                path.display(),
                meta.shard_index,
                record.shard_index
            ));
        }

        let books = read_adopted_shard_books(path)?;
        for rel_path in &books.rel_paths {
            rel_paths.insert(rel_path.clone());
        }
        for hash in &books.hashes {
            hashes.insert(*hash);
        }
        book_count += books.book_count as usize;
        group_id = record.group_id.clone();
        last_index = record.shard_index;

        let size_bytes = std::fs::metadata(path)
            .map(|m| m.len() as i64)
            .unwrap_or(record.size_bytes);
        let file_name = path
            .file_name()
            .and_then(|n| n.to_str())
            .map(str::to_string)
            .unwrap_or_else(|| record.file_name.clone());

        shards.push(ArchiveShardRecord {
            id: record.id.clone(),
            root_id,
            group_id: record.group_id.clone(),
            shard_index: record.shard_index,
            shard_total: meta.shard_total,
            file_path: record.file_path.clone(),
            file_name,
            book_count: books.book_count,
            readable_books: books.readable_books,
            size_bytes,
            sha256: record.sha256.clone(),
            built_at: record.built_at,
        });

        if dict.is_none() {
            dict = read_archive_shard_dict(path).ok().flatten();
        }
    }

    // An interrupted shard from the same group is not in the database yet, but
    // it may still sit in the new output directory.
    let mut building = None;
    if let Ok(entries) = std::fs::read_dir(output_dir) {
        for entry in entries.flatten() {
            let path = entry.path();
            if !path.is_file() {
                continue;
            }
            let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
                continue;
            };
            if !name.ends_with(".podbooks.db.building") {
                continue;
            }
            let Ok(meta) = read_archive_shard_meta(&path) else {
                continue;
            };
            if meta.group_id != group_id || meta.shard_index != last_index + 1 {
                continue;
            }
            match read_adopted_shard_books(&path) {
                Ok(books) => {
                    let building_dict = read_archive_shard_dict(&path).ok().flatten();
                    for rel_path in &books.rel_paths {
                        rel_paths.insert(rel_path.clone());
                    }
                    for hash in &books.hashes {
                        hashes.insert(*hash);
                    }
                    book_count += books.book_count as usize;
                    if dict.is_none() {
                        dict = building_dict.clone();
                    }
                    building = Some(AdoptedBuilding {
                        path,
                        shard_index: meta.shard_index,
                        dict: building_dict.or_else(|| dict.clone()),
                        rel_paths: books.rel_paths,
                        hashes: books.hashes,
                        book_count: books.book_count,
                    });
                }
                Err(err) => {
                    eprintln!(
                        "[{APP_NAME}] ignore unreadable archive building shard {}: {err}",
                        path.display()
                    );
                }
            }
            break;
        }
    }

    Ok(Some(AdoptedArchive {
        group_id,
        shards,
        rel_paths,
        hashes,
        book_count,
        dict,
        building,
    }))
}

/// Picks the best resume source: database rows first (works after a restore or
/// when the shards were moved to another disk), then the output directory
/// (works for shards left by a crash that were never registered).
fn collect_adopted_archive(
    output_dir: &Path,
    root_id: i64,
    root_path: &Path,
    existing: &[ArchiveShardRecord],
) -> Result<Option<AdoptedArchive>> {
    match collect_adopted_from_records(existing, root_id, output_dir) {
        Ok(Some(adopted)) => Ok(Some(adopted)),
        Ok(None) => collect_adopted_from_dir(output_dir, root_id, root_path),
        Err(db_err) => match collect_adopted_from_dir(output_dir, root_id, root_path) {
            Ok(Some(adopted)) => Ok(Some(adopted)),
            _ => Err(db_err),
        },
    }
}

/// Scans an existing output directory for shards belonging to this root.
/// Returns `None` when there is nothing to continue. Errors when the shard
/// indexes are not contiguous, because continuing across a hole would silently
/// lose books that lived in the missing shard.
fn collect_adopted_from_dir(
    output_dir: &Path,
    root_id: i64,
    root_path: &Path,
) -> Result<Option<AdoptedArchive>> {
    let entries = match std::fs::read_dir(output_dir) {
        Ok(entries) => entries,
        Err(_) => return Ok(None),
    };

    let mut finalized: HashMap<String, Vec<(PathBuf, ShardMeta)>> = HashMap::new();
    let mut buildings: Vec<(PathBuf, ShardMeta)> = Vec::new();

    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_file() {
            continue;
        }
        let Some(name) = path.file_name().and_then(|name| name.to_str()) else {
            continue;
        };
        let is_finalized = name.ends_with(".podbooks.db");
        let is_building = name.ends_with(".podbooks.db.building");
        if !is_finalized && !is_building {
            continue;
        }
        let Ok(meta) = read_archive_shard_meta(&path) else {
            continue;
        };
        if !shard_matches_root(&meta, root_id, root_path) {
            continue;
        }
        if is_finalized {
            finalized
                .entry(meta.group_id.clone())
                .or_default()
                .push((path, meta));
        } else {
            buildings.push((path, meta));
        }
    }

    // Pick the newest (and largest) matching group if several exist.
    finalized.retain(|_, shards| {
        shards
            .iter()
            .all(|(_, meta)| shard_matches_root(meta, root_id, root_path))
    });
    let mut groups: Vec<(String, Vec<(PathBuf, ShardMeta)>)> = finalized.into_iter().collect();
    groups.sort_by_key(|(_, shards)| {
        let built_at = shards
            .iter()
            .map(|(_, meta)| meta.built_at)
            .max()
            .unwrap_or(0);
        (shards.len(), built_at)
    });

    let chosen = groups.pop();
    let mut group_id = String::new();
    let mut shard_entries: Vec<(PathBuf, ShardMeta)> = Vec::new();
    let mut last_index = 0i64;

    if let Some((id, mut shards)) = chosen {
        shards.sort_by_key(|(_, meta)| meta.shard_index);
        shards.dedup_by_key(|(_, meta)| meta.shard_index);
        for (position, (_, meta)) in shards.iter().enumerate() {
            let expected = position as i64 + 1;
            if meta.shard_index != expected {
                return Err(anyhow!(
                    "现有压缩分片不连续（缺少第 {} 片），无法继续构建；请选择「重新构建」",
                    expected
                ));
            }
        }
        last_index = shards.last().map(|(_, meta)| meta.shard_index).unwrap_or(0);
        group_id = id;
        shard_entries = shards;
    }

    // A .building file is only useful when it is the shard right after the
    // last finalized one (or shard 1 when nothing was finalized yet).
    buildings.sort_by_key(|(_, meta)| meta.shard_index);
    let mut chosen_building: Option<(PathBuf, ShardMeta)> = None;
    for (path, meta) in buildings {
        if !group_id.is_empty() && meta.group_id != group_id {
            continue;
        }
        if meta.shard_index == last_index + 1 {
            chosen_building = Some((path, meta));
            break;
        }
        if group_id.is_empty() && meta.shard_index == 1 {
            chosen_building = Some((path, meta));
            break;
        }
    }

    if group_id.is_empty() && chosen_building.is_none() {
        return Ok(None);
    }

    let mut shards = Vec::with_capacity(shard_entries.len());
    let mut rel_paths: HashSet<String> = HashSet::new();
    let mut hashes: HashSet<[u8; 32]> = HashSet::new();
    let mut book_count = 0usize;
    let mut dict: Option<Vec<u8>> = None;

    for (path, meta) in &shard_entries {
        let Some(file_name) = path.file_name().and_then(|name| name.to_str()) else {
            continue;
        };
        let books = read_adopted_shard_books(path)?;
        for rel_path in &books.rel_paths {
            rel_paths.insert(rel_path.clone());
        }
        for hash in &books.hashes {
            hashes.insert(*hash);
        }
        book_count += books.book_count as usize;

        let size_bytes = std::fs::metadata(path).map(|m| m.len() as i64).unwrap_or(0);
        shards.push(ArchiveShardRecord {
            id: format!("{}:{}", meta.group_id, meta.shard_index),
            root_id,
            group_id: meta.group_id.clone(),
            shard_index: meta.shard_index,
            shard_total: meta.shard_total,
            file_path: path.to_string_lossy().to_string(),
            file_name: file_name.to_string(),
            book_count: books.book_count,
            readable_books: books.readable_books,
            size_bytes,
            sha256: String::new(),
            built_at: meta.built_at,
        });

        if dict.is_none() {
            dict = read_archive_shard_dict(path).ok().flatten();
        }
    }

    if group_id.is_empty() {
        if let Some((_, meta)) = chosen_building.as_ref() {
            group_id = meta.group_id.clone();
        }
    }

    let mut building = None;
    if let Some((path, meta)) = chosen_building {
        match read_adopted_shard_books(&path) {
            Ok(books) => {
                let building_dict = read_archive_shard_dict(&path).ok().flatten();
                for rel_path in &books.rel_paths {
                    rel_paths.insert(rel_path.clone());
                }
                for hash in &books.hashes {
                    hashes.insert(*hash);
                }
                book_count += books.book_count as usize;
                if dict.is_none() {
                    dict = building_dict.clone();
                }
                building = Some(AdoptedBuilding {
                    path,
                    shard_index: meta.shard_index,
                    dict: building_dict.or_else(|| dict.clone()),
                    rel_paths: books.rel_paths,
                    hashes: books.hashes,
                    book_count: books.book_count,
                });
            }
            Err(err) => {
                eprintln!(
                    "[{APP_NAME}] ignore unreadable archive building shard {}: {err}",
                    path.display()
                );
            }
        }
    }

    Ok(Some(AdoptedArchive {
        group_id,
        shards,
        rel_paths,
        hashes,
        book_count,
        dict,
        building,
    }))
}

/// Builds shuffled, ~1 GB `.podbooks.db` shards for a single ebook root.
///
/// When `options.resume` is true the builder adopts finalized shards and an
/// interrupted `.building` shard from `output_dir`, skips the books they
/// already contain, and keeps appending. Cancellation never deletes finished
/// shards, so "continue" always has something to work with.
pub fn build_root_archive<F, G>(
    options: &ArchiveBuildOptions,
    cancel: Arc<AtomicBool>,
    mut on_progress: F,
    mut on_shards: G,
) -> Result<ArchiveBuildSummary>
where
    F: FnMut(ArchiveBuildProgress),
    G: FnMut(&str, &[ArchiveShardRecord]) -> Result<()>,
{
    let started = Instant::now();
    let built_at = crate::models::now_ms();
    let prefix = sanitize_filename_prefix(&options.library_name);

    if !options.resume && options.output_dir.exists() {
        if let Ok(entries) = std::fs::read_dir(&options.output_dir) {
            let own_prefix = format!("{prefix}_");
            for ent in entries.flatten() {
                let p = ent.path();
                let Some(name) = p.file_name().and_then(|s| s.to_str()) else {
                    continue;
                };
                if !name.ends_with(".podbooks.db") && !name.ends_with(".podbooks.db.building") {
                    continue;
                }
                // Only remove shards that belong to this root. A custom output
                // directory may be shared with other libraries, and rebuilding
                // one root must not destroy the others.
                let own_root = read_archive_shard_meta(&p)
                    .map(|meta| shard_matches_root(&meta, options.root_id, &options.root_path))
                    .unwrap_or(false);
                let named_like_us = name.starts_with(&own_prefix);
                if own_root || named_like_us {
                    let _ = std::fs::remove_file(&p);
                }
            }
        }
    }

    let mut adopted = if options.resume {
        collect_adopted_archive(
            &options.output_dir,
            options.root_id,
            &options.root_path,
            &options.existing_shards,
        )?
    } else {
        None
    };
    let resumed = adopted.is_some();

    let mut group_id = uuid::Uuid::new_v4().to_string();
    let mut shards: Vec<ArchiveShardRecord> = Vec::new();
    let mut seen_rel_paths: HashSet<String> = HashSet::new();
    let mut seen_hashes: HashSet<[u8; 32]> = HashSet::new();
    let mut adopted_books = 0usize;
    let mut dict: Option<Vec<u8>> = None;
    let mut adopted_building: Option<AdoptedBuilding> = None;

    if let Some(state) = adopted.take() {
        group_id = state.group_id;
        shards = state.shards;
        seen_rel_paths = state.rel_paths;
        seen_hashes = state.hashes;
        adopted_books = state.book_count;
        dict = state.dict;
        adopted_building = state.building;
    }

    on_progress(ArchiveBuildProgress {
        root_id: options.root_id,
        root_name: options.library_name.clone(),
        phase: "discover".to_string(),
        processed: 0,
        total: 0,
        ok: adopted_books,
        skipped: 0,
        failed: 0,
        shard_index: shards.iter().map(|s| s.shard_index).max().unwrap_or(0) as usize + 1,
        shard_bytes: 0,
        current_file: if resumed {
            format!(
                "续建：已接管 {} 片 / {} 本归档，正在扫描剩余书籍…",
                shards.len(),
                adopted_books
            )
        } else {
            String::new()
        },
    });

    // Persist adopted rows immediately: if this run dies before finalizing a
    // new shard, the UI can still offer "继续构建".
    if !shards.is_empty() {
        on_shards(&group_id, &shards)?;
    }

    let mut files = discover_ebook_files(&options.root_path);
    if files.is_empty() && !resumed {
        return Err(anyhow!("该目录下没有找到 EPUB/MOBI/AZW3 电子书"));
    }

    if !seen_rel_paths.is_empty() {
        files
            .retain(|path| !seen_rel_paths.contains(&relative_book_path(&options.root_path, path)));
    }
    let total = files.len();

    // Randomly shuffle only the books that are not archived yet so resumed
    // runs still produce a representative mix in the new shards.
    if total > 0 {
        let mut rng = rand::thread_rng();
        files.shuffle(&mut rng);
    }

    let soft_limit = options
        .shard_size_bytes
        .saturating_sub(options.shard_size_bytes / 20) // ~5% margin for VACUUM/indexes
        .max(64 * 1024);

    // Reuse the dictionary stored in the existing shards. Training a fresh
    // one would still work, but matching the previous shards keeps decode
    // behavior consistent and saves a full sampling pass.
    if dict.is_none() && total > 0 {
        on_progress(ArchiveBuildProgress {
            root_id: options.root_id,
            root_name: options.library_name.clone(),
            phase: "dictionary".to_string(),
            processed: 0,
            total,
            ok: adopted_books,
            skipped: 0,
            failed: 0,
            shard_index: shards.iter().map(|s| s.shard_index).max().unwrap_or(0) as usize + 1,
            shard_bytes: 0,
            current_file: format!(
                "正在采样训练 Zstd 字典 ({} 本)…",
                total.min(DICT_SAMPLE_BOOKS)
            ),
        });
        dict = train_dictionary(&files, &cancel);
        if cancel.load(Ordering::Relaxed) {
            let _ = on_shards(&group_id, &shards);
            return Ok(ArchiveBuildSummary {
                root_id: options.root_id,
                root_name: options.library_name.clone(),
                group_id,
                cancelled: true,
                resumed,
                adopted_books,
                shards,
                ok: adopted_books,
                skipped: 0,
                failed: 0,
                errors: Vec::new(),
                duration_ms: started.elapsed().as_millis() as i64,
            });
        }
    }

    let mut shard_index: i64 = shards.iter().map(|s| s.shard_index).max().unwrap_or(0) + 1;
    let mut writer: Option<ShardWriter> = None;

    if let Some(building) = adopted_building.take() {
        shard_index = building.shard_index;
        match ShardWriter::open_existing(
            &building.path,
            &group_id,
            options.root_id,
            &options.library_name,
            options.avif_max_px,
            building.dict.clone(),
        ) {
            Ok(reopened) => {
                eprintln!(
                    "[{APP_NAME}] resuming archive shard {} ({} books)",
                    building.path.display(),
                    reopened.book_count
                );
                for rel_path in &building.rel_paths {
                    seen_rel_paths.insert(rel_path.clone());
                }
                for hash in &building.hashes {
                    seen_hashes.insert(*hash);
                }
                if dict.is_none() {
                    dict = building.dict.clone();
                }
                writer = Some(reopened);
            }
            Err(err) => {
                eprintln!(
                    "[{APP_NAME}] ignore unreadable archive building shard {}: {err}",
                    building.path.display()
                );
                // Do not skip those books if the partial shard cannot be
                // reopened; they must be packed again.
                for rel_path in &building.rel_paths {
                    seen_rel_paths.remove(rel_path);
                }
                for hash in &building.hashes {
                    seen_hashes.remove(hash);
                }
                adopted_books = adopted_books.saturating_sub(building.book_count as usize);
            }
        }
    }

    let mut processed = 0usize;
    let mut ok = adopted_books;
    let mut skipped = 0usize;
    let mut failed = 0usize;
    let mut errors: Vec<ArchiveBookError> = Vec::new();
    let mut last_emit = Instant::now();

    for chunk in files.chunks(BATCH_SIZE) {
        if cancel.load(Ordering::Relaxed) {
            if let Some(w) = writer.take() {
                if w.book_count == 0 {
                    w.abort();
                }
            }
            let _ = on_shards(&group_id, &shards);
            return Ok(ArchiveBuildSummary {
                root_id: options.root_id,
                root_name: options.library_name.clone(),
                group_id,
                cancelled: true,
                resumed,
                adopted_books,
                shards,
                ok,
                skipped,
                failed,
                errors,
                duration_ms: started.elapsed().as_millis() as i64,
            });
        }

        if writer.is_none() {
            writer = Some(ShardWriter::open_new(
                &options.output_dir,
                &prefix,
                shard_index,
                &group_id,
                options.root_id,
                &options.root_path,
                &options.library_name,
                options.avif_max_px,
                dict.as_deref(),
            )?);
        }

        let results: Vec<(String, String, Result<Option<PreparedBook>>)> = chunk
            .par_iter()
            .map(|p| {
                let name = p
                    .file_name()
                    .map(|s| s.to_string_lossy().to_string())
                    .unwrap_or_default();
                let path = p.to_string_lossy().to_string();
                let res = prepare_book(
                    &options.root_path,
                    p,
                    dict.as_deref(),
                    options.avif_max_px,
                    options.avif_quality,
                    &seen_hashes,
                );
                (name, path, res)
            })
            .collect();

        let mut batch_to_write = Vec::with_capacity(results.len());
        let mut last_name = String::new();
        for (name, path, res) in results {
            processed += 1;
            last_name = name;
            match res {
                Ok(Some(book)) => {
                    if seen_hashes.insert(book.content_hash) {
                        ok += 1;
                        batch_to_write.push(book);
                    } else {
                        skipped += 1;
                    }
                }
                Ok(None) => skipped += 1,
                Err(err) => {
                    failed += 1;
                    errors.push(ArchiveBookError {
                        file_name: last_name.clone(),
                        file_path: path,
                        message: err.to_string(),
                    });
                }
            }
        }

        if !batch_to_write.is_empty() {
            // Split batch if adding it exceeds shard limit and current shard already has books
            for book in batch_to_write {
                {
                    let current = writer.as_ref().unwrap();
                    if current.book_count > 0 && current.current_size_bytes() >= soft_limit {
                        let finalized = writer.take().unwrap().finalize(built_at)?;
                        shards.push(finalized);
                        on_shards(&group_id, &shards)?;
                        shard_index += 1;
                        writer = Some(ShardWriter::open_new(
                            &options.output_dir,
                            &prefix,
                            shard_index,
                            &group_id,
                            options.root_id,
                            &options.root_path,
                            &options.library_name,
                            options.avif_max_px,
                            dict.as_deref(),
                        )?);
                    }
                }
                writer.as_mut().unwrap().write_batch(&[book])?;
            }
        }

        if last_emit.elapsed().as_millis() >= 250 || processed == total {
            last_emit = Instant::now();
            on_progress(ArchiveBuildProgress {
                root_id: options.root_id,
                root_name: options.library_name.clone(),
                phase: "building".to_string(),
                processed,
                total,
                ok,
                skipped,
                failed,
                shard_index: writer
                    .as_ref()
                    .map(|w| w.shard_index as usize)
                    .unwrap_or(shard_index as usize),
                shard_bytes: writer.as_ref().map(|w| w.current_size_bytes()).unwrap_or(0),
                current_file: last_name,
            });
        }
    }

    on_progress(ArchiveBuildProgress {
        root_id: options.root_id,
        root_name: options.library_name.clone(),
        phase: "finalizing".to_string(),
        processed,
        total,
        ok,
        skipped,
        failed,
        shard_index: writer
            .as_ref()
            .map(|w| w.shard_index as usize)
            .unwrap_or(shard_index as usize),
        shard_bytes: writer.as_ref().map(|w| w.current_size_bytes()).unwrap_or(0),
        current_file: if total == 0 && resumed {
            "已跳过全部已归档书籍".to_string()
        } else {
            String::new()
        },
    });

    if let Some(w) = writer.take() {
        if w.book_count > 0 {
            let finalized = w.finalize(built_at)?;
            shards.push(finalized);
            on_shards(&group_id, &shards)?;
        } else {
            w.abort();
        }
    }

    let shard_total = shards.len() as i64;
    for shard in &mut shards {
        if shard.shard_total != shard_total {
            update_shard_total(shard, shard_total)?;
        }
    }
    if !shards.is_empty() {
        on_shards(&group_id, &shards)?;
    }

    Ok(ArchiveBuildSummary {
        root_id: options.root_id,
        root_name: options.library_name.clone(),
        group_id,
        cancelled: false,
        resumed,
        adopted_books,
        shards,
        ok,
        skipped,
        failed,
        errors,
        duration_ms: started.elapsed().as_millis() as i64,
    })
}

// ---------------------------------------------------------------------------
// Restoring existing archives from disk
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveShardPreview {
    pub file_path: String,
    pub file_name: String,
    pub shard_index: i64,
    pub shard_total: i64,
    pub book_count: i64,
    pub readable_books: i64,
    pub size_bytes: i64,
    pub built_at: i64,
}

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveLibraryPreview {
    pub group_id: String,
    pub library_name: String,
    pub dir: String,
    pub source_root_path: Option<String>,
    pub shard_count: usize,
    pub shard_total: i64,
    pub missing_shards: Vec<i64>,
    pub book_count: i64,
    pub readable_books: i64,
    pub size_bytes: i64,
    pub built_at: i64,
    pub shards: Vec<ArchiveShardPreview>,
}

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveImportRoot {
    pub root_id: i64,
    pub display_name: String,
    pub path: String,
    pub created: bool,
    pub shard_count: usize,
    pub book_count: i64,
    pub missing_shards: Vec<i64>,
}

#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveImportSummary {
    pub roots: Vec<ArchiveImportRoot>,
    pub imported_shards: usize,
}

struct ShardMeta {
    group_id: String,
    library_name: String,
    source_root_path: Option<String>,
    root_key: Option<i64>,
    shard_index: i64,
    shard_total: i64,
    book_count: i64,
    readable_books: i64,
    built_at: i64,
}

fn read_archive_shard_meta(path: &Path) -> Result<ShardMeta> {
    let conn = Connection::open_with_flags(
        path,
        rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY | rusqlite::OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .with_context(|| format!("打开压缩分片失败: {}", path.display()))?;

    let mut strings: HashMap<String, String> = HashMap::new();
    {
        let mut stmt = conn.prepare("SELECT key, value FROM meta")?;
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            let key: String = row.get(0)?;
            if key == "zstd_dict" {
                continue;
            }
            let raw: Vec<u8> = row.get(1)?;
            strings.insert(key, String::from_utf8_lossy(&raw).to_string());
        }
    }

    if strings.get("magic").map(String::as_str) != Some("podbooks") {
        return Err(anyhow!("不是 podbooks 压缩分片: {}", path.display()));
    }

    let count = |sql: &str| -> i64 { conn.query_row(sql, [], |row| row.get(0)).unwrap_or(0) };
    let book_count = strings
        .get("book_count")
        .and_then(|v| v.parse::<i64>().ok())
        .unwrap_or_else(|| count("SELECT COUNT(*) FROM books"));
    let readable_books = strings
        .get("readable_books")
        .and_then(|v| v.parse::<i64>().ok())
        .unwrap_or_else(|| count("SELECT COUNT(*) FROM books WHERE readable_chapters > 0"));
    let built_at = strings
        .get("built_at")
        .and_then(|v| v.parse::<i64>().ok())
        .unwrap_or_else(|| {
            std::fs::metadata(path)
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as i64)
                .unwrap_or(0)
        });

    let file_stem = path
        .file_stem()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_default();
    let parent_name = path
        .parent()
        .and_then(|p| p.file_name())
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_default();

    Ok(ShardMeta {
        group_id: strings
            .get("archive_group_id")
            .cloned()
            .filter(|s| !s.is_empty())
            .unwrap_or(file_stem),
        library_name: strings
            .get("library_name")
            .cloned()
            .filter(|s| !s.is_empty())
            .unwrap_or(parent_name),
        source_root_path: strings
            .get("source_root_path")
            .cloned()
            .filter(|s| !s.trim().is_empty()),
        root_key: strings.get("root_key").and_then(|v| v.parse::<i64>().ok()),
        shard_index: strings
            .get("shard_index")
            .and_then(|v| v.parse::<i64>().ok())
            .unwrap_or(1),
        shard_total: strings
            .get("shard_total")
            .and_then(|v| v.parse::<i64>().ok())
            .unwrap_or(1),
        book_count,
        readable_books,
        built_at,
    })
}

struct LibraryAccumulator {
    library_name: String,
    dir: String,
    source_root_path: Option<String>,
    shards: Vec<ArchiveShardPreview>,
}

/// Scans a directory (recursively, up to `max_depth`) for `.podbooks.db`
/// shards and reconstructs the library metadata stored inside each shard.
/// Shards are grouped by `(parent directory, archive_group_id)` so one
/// directory maps to one restorable library root.
pub fn scan_archive_dir(dir: &Path, max_depth: usize) -> Result<Vec<ArchiveLibraryPreview>> {
    if !dir.is_dir() {
        return Err(anyhow!("目录不存在或不可访问: {}", dir.display()));
    }

    let mut grouped: BTreeMap<(String, String), LibraryAccumulator> = BTreeMap::new();
    let mut skipped = 0usize;
    let mut last_error: Option<anyhow::Error> = None;

    for entry in WalkDir::new(dir)
        .max_depth(max_depth.max(1))
        .follow_links(false)
        .into_iter()
        .filter_map(|entry| entry.ok())
    {
        let path = entry.path();
        if !path.is_file() {
            continue;
        }
        let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
            continue;
        };
        if !name.ends_with(".podbooks.db") {
            continue;
        }
        let parent = path.parent().unwrap_or(dir);
        let size_bytes = entry.metadata().map(|m| m.len() as i64).unwrap_or(0);
        let meta = match read_archive_shard_meta(path) {
            Ok(meta) => meta,
            Err(err) => {
                skipped += 1;
                last_error = Some(err);
                continue;
            }
        };

        let key = (parent.to_string_lossy().to_string(), meta.group_id.clone());
        let acc = grouped.entry(key).or_insert_with(|| LibraryAccumulator {
            library_name: meta.library_name.clone(),
            dir: parent.to_string_lossy().to_string(),
            source_root_path: meta.source_root_path.clone(),
            shards: Vec::new(),
        });
        if acc.library_name.is_empty() {
            acc.library_name = meta.library_name.clone();
        }
        if acc.source_root_path.is_none() {
            acc.source_root_path = meta.source_root_path.clone();
        }
        acc.shards.push(ArchiveShardPreview {
            file_path: path.to_string_lossy().to_string(),
            file_name: name.to_string(),
            shard_index: meta.shard_index,
            shard_total: meta.shard_total,
            book_count: meta.book_count,
            readable_books: meta.readable_books,
            size_bytes,
            built_at: meta.built_at,
        });
    }

    if grouped.is_empty() {
        if let Some(err) = last_error {
            return Err(anyhow!("没有找到可还原的压缩书库：{err}"));
        }
        return Err(anyhow!("该目录下没有找到 .podbooks.db 压缩分片"));
    }
    if skipped > 0 {
        eprintln!("[{APP_NAME}] archive restore skipped {skipped} unreadable shard(s)");
    }

    let mut out = Vec::new();
    for ((_, group_id), mut acc) in grouped {
        acc.shards.sort_by_key(|s| s.shard_index);
        acc.shards.dedup_by_key(|s| s.shard_index);
        let shard_total = acc
            .shards
            .iter()
            .map(|s| s.shard_total)
            .max()
            .unwrap_or(1)
            .max(acc.shards.len() as i64);
        let present: HashSet<i64> = acc.shards.iter().map(|s| s.shard_index).collect();
        let missing_shards: Vec<i64> = (1..=shard_total)
            .filter(|idx| !present.contains(idx))
            .collect();
        let book_count = acc.shards.iter().map(|s| s.book_count).sum();
        let readable_books = acc.shards.iter().map(|s| s.readable_books).sum();
        let size_bytes = acc.shards.iter().map(|s| s.size_bytes).sum();
        let built_at = acc.shards.iter().map(|s| s.built_at).max().unwrap_or(0);
        let library_name = if acc.library_name.trim().is_empty() {
            Path::new(&acc.dir)
                .file_name()
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_else(|| "压缩书库".to_string())
        } else {
            acc.library_name.trim().to_string()
        };

        out.push(ArchiveLibraryPreview {
            group_id,
            library_name,
            dir: acc.dir,
            source_root_path: acc.source_root_path,
            shard_count: acc.shards.len(),
            shard_total,
            missing_shards,
            book_count,
            readable_books,
            size_bytes,
            built_at,
            shards: acc.shards,
        });
    }

    out.sort_by(|a, b| {
        a.library_name
            .cmp(&b.library_name)
            .then_with(|| a.dir.cmp(&b.dir))
    });
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::html_clean::decode_blocks_v1;
    use image::{ImageBuffer, ImageFormat, Rgba};
    use std::io::{Cursor, Write};
    use zip::write::SimpleFileOptions;

    fn make_cover_png(w: u32, h: u32, seed: u8) -> Vec<u8> {
        let img: ImageBuffer<Rgba<u8>, Vec<u8>> = ImageBuffer::from_fn(w, h, |x, y| {
            Rgba([
                ((x as u8).wrapping_add(seed)),
                ((y as u8).wrapping_add(seed)),
                100,
                255,
            ])
        });
        let mut out = Vec::new();
        img.write_to(&mut Cursor::new(&mut out), ImageFormat::Png)
            .unwrap();
        out
    }

    fn write_test_epub(path: &Path, title: &str, chapters: usize, seed: u8) {
        let file = File::create(path).unwrap();
        let mut zw = zip::ZipWriter::new(file);
        let opts = SimpleFileOptions::default();

        zw.start_file("META-INF/container.xml", opts).unwrap();
        zw.write_all(
            br#"<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"#,
        )
        .unwrap();

        let mut manifest = String::from(
            r#"<item id="cover-img" href="cover.png" media-type="image/png" properties="cover-image"/>"#,
        );
        let mut spine = String::new();
        for i in 0..chapters {
            manifest.push_str(&format!(
                r#"<item id="c{i}" href="c{i}.xhtml" media-type="application/xhtml+xml"/>"#
            ));
            spine.push_str(&format!(r#"<itemref idref="c{i}"/>"#));
        }

        let opf = format!(
            r#"<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>{title}</dc:title>
    <dc:creator>Author {seed}</dc:creator>
    <dc:language>zh</dc:language>
  </metadata>
  <manifest>{manifest}</manifest>
  <spine>{spine}</spine>
</package>"#
        );
        zw.start_file("OEBPS/content.opf", opts).unwrap();
        zw.write_all(opf.as_bytes()).unwrap();

        zw.start_file("OEBPS/cover.png", opts).unwrap();
        zw.write_all(&make_cover_png(600, 900, seed)).unwrap();

        for i in 0..chapters {
            let mut body = format!("<h1>第 {} 章 章节标题</h1>", i + 1);
            for p in 0..12 {
                body.push_str(&format!(
                    "<p>这是《{title}》第{}章第{}段测试正文内容，用于验证压缩、随机阅读过滤以及块解码是否完全一致。种子={seed}</p>",
                    i + 1,
                    p + 1
                ));
            }
            let xhtml = format!("<html><body>{body}</body></html>");
            zw.start_file(format!("OEBPS/c{i}.xhtml"), opts).unwrap();
            zw.write_all(xhtml.as_bytes()).unwrap();
        }
        zw.finish().unwrap();
    }

    #[test]
    fn builds_sharded_shuffled_archives_with_avif_covers_and_no_sidecars() {
        // Keep artifacts inside the project's gitignored tmp/ folder.
        let dir = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../tmp")
            .join(format!("{}_archive_test_{}", APP_NAME.to_lowercase(), uuid::Uuid::new_v4()));
        let src = dir.join("books");
        let out = dir.join("out");
        std::fs::create_dir_all(src.join("sub")).unwrap();

        for i in 0..8u8 {
            let target = if i % 2 == 0 {
                src.join(format!("book_{i}.epub"))
            } else {
                src.join("sub").join(format!("book_{i}.epub"))
            };
            write_test_epub(&target, &format!("测试书籍 {i}"), 4, i);
        }
        // One corrupt book must be reported in `summary.errors` without
        // aborting the rest of the build.
        std::fs::write(src.join("broken.epub"), b"this is not a zip file").unwrap();

        let summary = build_root_archive(
            &ArchiveBuildOptions {
                root_id: 7,
                library_name: "测试书库".into(),
                root_path: src.clone(),
                output_dir: out.clone(),
                // Force multiple shards (~90 KB each)
                shard_size_bytes: 90 * 1024,
                avif_max_px: 400,
                avif_quality: 60.0,
                resume: false,
                existing_shards: Vec::new(),
            },
            Arc::new(AtomicBool::new(false)),
            |_| {},
            |_, _| Ok(()),
        )
        .unwrap();

        assert!(!summary.cancelled);
        assert_eq!(summary.ok, 8);
        assert_eq!(summary.failed, 1);
        assert_eq!(summary.errors.len(), 1);
        assert_eq!(summary.errors[0].file_name, "broken.epub");
        assert!(summary.errors[0].file_path.ends_with("broken.epub"));
        assert!(!summary.errors[0].message.is_empty());
        assert!(
            summary.shards.len() >= 2,
            "expected >=2 shards, got {}",
            summary.shards.len()
        );

        let mut total_books = 0i64;
        let mut seen_hashes = HashSet::new();
        for (idx, shard) in summary.shards.iter().enumerate() {
            let p = Path::new(&shard.file_path);
            assert!(p.is_file());
            // Ensure no WAL/SHM/Journal sidecars remain
            for ext in ["-wal", "-shm", "-journal"] {
                assert!(!Path::new(&format!("{}{ext}", p.display())).exists());
            }

            let conn = Connection::open(p).unwrap();
            let magic: Vec<u8> = conn
                .query_row("SELECT value FROM meta WHERE key='magic'", [], |r| r.get(0))
                .unwrap();
            assert_eq!(magic, b"podbooks");

            let shard_idx: Vec<u8> = conn
                .query_row("SELECT value FROM meta WHERE key='shard_index'", [], |r| {
                    r.get(0)
                })
                .unwrap();
            assert_eq!(shard_idx, (idx + 1).to_string().as_bytes());

            let shard_tot: Vec<u8> = conn
                .query_row("SELECT value FROM meta WHERE key='shard_total'", [], |r| {
                    r.get(0)
                })
                .unwrap();
            assert_eq!(shard_tot, summary.shards.len().to_string().as_bytes());

            let codec: Vec<u8> = conn
                .query_row("SELECT value FROM meta WHERE key='codec'", [], |r| r.get(0))
                .unwrap();
            let dict: Option<Vec<u8>> = if codec == b"zstd_dict" {
                Some(
                    conn.query_row("SELECT value FROM meta WHERE key='zstd_dict'", [], |r| {
                        r.get(0)
                    })
                    .unwrap(),
                )
            } else {
                None
            };

            // Verify covers are <= 400px AVIF
            let mut cov_stmt = conn
                .prepare("SELECT width, height, data FROM covers")
                .unwrap();
            let mut cov_rows = cov_stmt.query([]).unwrap();
            while let Some(row) = cov_rows.next().unwrap() {
                let w: i64 = row.get(0).unwrap();
                let h: i64 = row.get(1).unwrap();
                let data: Vec<u8> = row.get(2).unwrap();
                assert!(w <= 400 && h <= 400);
                assert_eq!(&data[4..12], b"ftypavif");
            }

            // Verify books & decompress chapters
            let mut bk_stmt = conn
                .prepare("SELECT id, content_hash, readable_chapters FROM books")
                .unwrap();
            let mut bk_rows = bk_stmt.query([]).unwrap();
            while let Some(row) = bk_rows.next().unwrap() {
                let bid: i64 = row.get(0).unwrap();
                let chash: Vec<u8> = row.get(1).unwrap();
                let readable: i64 = row.get(2).unwrap();
                assert!(seen_hashes.insert(chash));
                assert_eq!(readable, 4);
                total_books += 1;

                let blob: Vec<u8> = conn
                    .query_row(
                        "SELECT content FROM chapters WHERE book_id=?1 AND idx=0",
                        params![bid],
                        |r| r.get(0),
                    )
                    .unwrap();
                let raw = match dict.as_deref() {
                    Some(d) => zstd::bulk::Decompressor::with_dictionary(d)
                        .unwrap()
                        .decompress(&blob, 1024 * 1024)
                        .unwrap(),
                    None => zstd::bulk::decompress(&blob, 1024 * 1024).unwrap(),
                };
                let blocks = decode_blocks_v1(&raw);
                assert_eq!(blocks.len(), 13);
                assert_eq!(blocks[0].level, 1);
                assert_eq!(blocks[1].level, 0);
            }
        }
        assert_eq!(total_books, 8);

        // Resuming in a *different* output directory must still adopt the
        // shards registered for this root, skip every archived book, and not
        // create an extra shard. The corrupt book is retried and reported
        // again.
        let out2 = dir.join("out2");
        let resumed = build_root_archive(
            &ArchiveBuildOptions {
                root_id: 7,
                library_name: "测试书库".into(),
                root_path: src.clone(),
                output_dir: out2.clone(),
                shard_size_bytes: 90 * 1024,
                avif_max_px: 400,
                avif_quality: 60.0,
                resume: true,
                existing_shards: summary.shards.clone(),
            },
            Arc::new(AtomicBool::new(false)),
            |_| {},
            |_, _| Ok(()),
        )
        .unwrap();
        assert!(resumed.resumed);
        assert!(!resumed.cancelled);
        assert_eq!(resumed.adopted_books, 8);
        assert_eq!(resumed.ok, 8);
        assert_eq!(resumed.shards.len(), summary.shards.len());
        assert!(
            std::fs::read_dir(&out2)
                .map(|entries| entries
                    .flatten()
                    .filter(|e| e.file_name().to_string_lossy().ends_with(".podbooks.db"))
                    .count())
                .unwrap_or(0)
                == 0,
            "resume must not write new shards when all books are archived"
        );
        assert_eq!(resumed.failed, 1);
        assert_eq!(resumed.errors[0].file_name, "broken.epub");
    }

    #[test]
    fn restores_archives_from_a_directory_into_a_fresh_db() {
        // Keep artifacts inside the project's gitignored tmp/ folder.
        let dir = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../tmp")
            .join(format!("{}_restore_test_{}", APP_NAME.to_lowercase(), uuid::Uuid::new_v4()));
        let src = dir.join("books");
        let out = dir.join("out");
        std::fs::create_dir_all(&src).unwrap();

        for i in 0..4u8 {
            write_test_epub(
                &src.join(format!("book_{i}.epub")),
                &format!("还原书籍 {i}"),
                3,
                i,
            );
        }

        let summary = build_root_archive(
            &ArchiveBuildOptions {
                root_id: 42,
                library_name: "还原书库".into(),
                root_path: src.clone(),
                output_dir: out.clone(),
                shard_size_bytes: 120 * 1024,
                avif_max_px: 400,
                avif_quality: 60.0,
                resume: false,
                existing_shards: Vec::new(),
            },
            Arc::new(AtomicBool::new(false)),
            |_| {},
            |_, _| Ok(()),
        )
        .unwrap();
        assert!(!summary.cancelled);
        assert_eq!(summary.ok, 4);

        let libraries = scan_archive_dir(&out, 5).unwrap();
        assert_eq!(libraries.len(), 1);
        let library = &libraries[0];
        assert_eq!(library.group_id, summary.group_id);
        assert_eq!(library.shard_count, summary.shards.len());
        assert_eq!(library.shard_total, summary.shards.len() as i64);
        assert!(library.missing_shards.is_empty());
        assert_eq!(library.book_count, 4);
        assert_eq!(
            library.source_root_path.as_deref(),
            Some(src.to_string_lossy().as_ref())
        );

        let db = crate::db::Db::open(&dir.join("library.db")).unwrap();
        {
            let conn = db.lock();
            let (root, created) =
                crate::db::ensure_book_root(&conn, &src.to_string_lossy(), "还原书库").unwrap();
            assert!(created);

            let records: Vec<ArchiveShardRecord> = library
                .shards
                .iter()
                .map(|shard| ArchiveShardRecord {
                    id: format!("{}:{}", library.group_id, shard.shard_index),
                    root_id: root.id,
                    group_id: library.group_id.clone(),
                    shard_index: shard.shard_index,
                    shard_total: library.shard_total,
                    file_path: shard.file_path.clone(),
                    file_name: shard.file_name.clone(),
                    book_count: shard.book_count,
                    readable_books: shard.readable_books,
                    size_bytes: shard.size_bytes,
                    sha256: String::new(),
                    built_at: shard.built_at,
                })
                .collect();

            crate::db::upsert_group_archives(&conn, root.id, &library.group_id, &records).unwrap();
            assert_eq!(
                crate::db::list_archives(&conn, Some(root.id))
                    .unwrap()
                    .len(),
                records.len()
            );

            // Restoring twice must not duplicate rows and must reuse the root.
            crate::db::upsert_group_archives(&conn, root.id, &library.group_id, &records).unwrap();
            let again = crate::db::list_archives(&conn, Some(root.id)).unwrap();
            assert_eq!(again.len(), records.len());
            assert!(again
                .iter()
                .all(|row| row.id == format!("{}:{}", library.group_id, row.shard_index)));

            let (same_root, created_again) =
                crate::db::ensure_book_root(&conn, &src.to_string_lossy(), "还原书库").unwrap();
            assert!(!created_again);
            assert_eq!(same_root.id, root.id);
        }

        // A missing shard is reported instead of silently ignored.
        if summary.shards.len() > 1 {
            std::fs::remove_file(&summary.shards[0].file_path).unwrap();
            let partial = scan_archive_dir(&out, 5).unwrap();
            assert_eq!(partial.len(), 1);
            assert!(!partial[0].missing_shards.is_empty());
        }
    }
}

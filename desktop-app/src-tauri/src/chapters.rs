use std::collections::{BTreeMap, HashMap};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};

const MAX_MP4_SAMPLES: usize = 100_000;
const MAX_TITLE_BYTES: usize = 4096;
const MAX_BLOCK_BYTES: usize = 16 * 1024 * 1024;
const MAX_OGG_SCAN_BYTES: usize = 4 * 1024 * 1024;
const MAX_OGG_PAGES: usize = 64;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChapterEntry {
    pub start_ms: i64,
    pub end_ms: i64,
    pub title: String,
    pub artist: Option<String>,
    pub track_no: i64,
}

#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct CueAlbumMeta {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub genre: Option<String>,
    pub composer: Option<String>,
    pub year: i64,
    pub disc_no: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChapterSet {
    pub tracks: Vec<ChapterEntry>,
    pub album_meta: CueAlbumMeta,
    pub cue_path: String,
    pub cue_mtime: i64,
}

#[derive(Debug, Clone)]
pub struct CueAudioCandidate {
    pub path: String,
    pub file_name: String,
    pub stem_lower: String,
}

#[derive(Debug, Clone)]
struct RawChapter {
    start_ms: i64,
    title: String,
    artist: Option<String>,
    track_no: i64,
}

struct RawChapterResult {
    tracks: Vec<RawChapter>,
    album_meta: CueAlbumMeta,
    cue_path: String,
    cue_mtime: i64,
}

pub fn is_chapter_container_ext(ext: &str) -> bool {
    matches!(
        ext.to_ascii_lowercase().as_str(),
        "m4a" | "m4b" | "mp4" | "flac" | "ogg" | "oga" | "opus"
    )
}

pub fn read_embedded(path: &Path, file_duration_ms: i64, fallback_title: &str) -> Option<ChapterSet> {
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    if !is_chapter_container_ext(&ext) {
        return None;
    }
    let mut file = File::open(path).ok()?;
    let raw = match ext.as_str() {
        "m4a" | "m4b" | "mp4" => {
            let list = read_mp4_chapters(&mut file);
            if list.len() < 2 {
                None
            } else {
                Some(RawChapterResult {
                    tracks: list
                        .into_iter()
                        .enumerate()
                        .map(|(i, (start_ms, title))| RawChapter {
                            start_ms,
                            title,
                            artist: None,
                            track_no: (i + 1) as i64,
                        })
                        .collect(),
                    album_meta: CueAlbumMeta::default(),
                    cue_path: String::new(),
                    cue_mtime: 0,
                })
            }
        }
        "flac" => read_flac_chapters(&mut file),
        "ogg" | "oga" | "opus" => read_ogg_chapters(&mut file),
        _ => None,
    }?;
    finalize_chapters(raw, file_duration_ms, fallback_title)
}

pub fn finalize_with_duration(mut set: ChapterSet, file_duration_ms: i64) -> ChapterSet {
    if file_duration_ms > 0 {
        if let Some(last) = set.tracks.last_mut() {
            if last.end_ms == 0 && file_duration_ms > last.start_ms {
                last.end_ms = file_duration_ms;
            }
        }
    }
    set
}

fn finalize_chapters(
    mut raw: RawChapterResult,
    file_duration_ms: i64,
    fallback_title: &str,
) -> Option<ChapterSet> {
    if raw.tracks.len() < 2 {
        return None;
    }
    raw.tracks.retain(|t| t.start_ms >= 0);
    raw.tracks.sort_by_key(|t| t.start_ms);
    let mut deduped: Vec<RawChapter> = Vec::with_capacity(raw.tracks.len());
    for item in raw.tracks {
        if deduped.last().map(|p| p.start_ms) != Some(item.start_ms) {
            deduped.push(item);
        }
    }
    if deduped.len() < 2 {
        return None;
    }

    let base = if fallback_title.trim().is_empty() {
        "Track"
    } else {
        fallback_title.trim()
    };
    let mut finalized = Vec::with_capacity(deduped.len());
    for (i, ch) in deduped.iter().enumerate() {
        let start = ch.start_ms.max(0);
        let next_start = deduped.get(i + 1).map(|n| n.start_ms);
        let end = match next_start {
            Some(ns) => ns,
            None if file_duration_ms > start => file_duration_ms,
            None => 0,
        };
        if end > 0 && end <= start {
            continue;
        }
        let title = if ch.title.trim().is_empty() {
            format!("{base} ({})", i + 1)
        } else {
            ch.title.trim().to_string()
        };
        let track_no = if ch.track_no > 0 {
            ch.track_no
        } else {
            (i + 1) as i64
        };
        finalized.push(ChapterEntry {
            start_ms: start,
            end_ms: end,
            title,
            artist: ch
                .artist
                .as_ref()
                .map(|a| a.trim().to_string())
                .filter(|a| !a.is_empty()),
            track_no,
        });
    }
    if finalized.len() < 2 {
        return None;
    }
    Some(ChapterSet {
        tracks: finalized,
        album_meta: raw.album_meta,
        cue_path: raw.cue_path,
        cue_mtime: raw.cue_mtime,
    })
}

// ------------------------------------------------------------------ CUE parser

pub fn index_cue_directory(
    dir: &Path,
    candidates: &[CueAudioCandidate],
) -> HashMap<String, ChapterSet> {
    let mut out = HashMap::new();
    if candidates.is_empty() {
        return out;
    }
    let Ok(rd) = std::fs::read_dir(dir) else {
        return out;
    };
    let mut cue_files: Vec<PathBuf> = rd
        .filter_map(|e| e.ok())
        .map(|e| e.path())
        .filter(|p| {
            p.is_file()
                && p.extension()
                    .and_then(|e| e.to_str())
                    .map(|e| e.eq_ignore_ascii_case("cue"))
                    .unwrap_or(false)
        })
        .collect();
    cue_files.sort();
    if cue_files.is_empty() {
        return out;
    }

    let mut by_exact: HashMap<String, &CueAudioCandidate> = HashMap::new();
    let mut by_stem: HashMap<String, Vec<&CueAudioCandidate>> = HashMap::new();
    for c in candidates {
        by_exact.insert(c.file_name.to_lowercase(), c);
        by_stem.entry(c.stem_lower.clone()).or_default().push(c);
    }

    for cue in cue_files {
        let Ok(bytes) = std::fs::read(&cue) else {
            continue;
        };
        let cue_mtime = std::fs::metadata(&cue)
            .ok()
            .and_then(|m| m.modified().ok())
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0);
        let cue_path = cue.to_string_lossy().to_string();
        let cue_stem = cue
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .to_lowercase();
        let parsed = parse_cue_text(&decode_cue_bytes(&bytes));
        let multi_file = parsed.files.len() > 1;

        for section in parsed.files {
            if section.tracks.len() < 2 {
                continue;
            }
            let Some(target) = resolve_cue_target(
                &section.file_ref,
                &cue_stem,
                multi_file,
                candidates,
                &by_exact,
                &by_stem,
            ) else {
                continue;
            };
            if out.contains_key(&target.path) {
                continue;
            }
            let fallback_title = Path::new(&target.file_name)
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or(&target.file_name);
            if let Some(set) = finalize_chapters(
                RawChapterResult {
                    tracks: section.tracks,
                    album_meta: parsed.album_meta.clone(),
                    cue_path: cue_path.clone(),
                    cue_mtime,
                },
                0,
                fallback_title,
            ) {
                out.insert(target.path.clone(), set);
            }
        }
    }

    out
}

fn resolve_cue_target<'a>(
    file_ref: &str,
    cue_stem: &str,
    multi_file: bool,
    candidates: &'a [CueAudioCandidate],
    by_exact: &HashMap<String, &'a CueAudioCandidate>,
    by_stem: &HashMap<String, Vec<&'a CueAudioCandidate>>,
) -> Option<&'a CueAudioCandidate> {
    let norm = file_ref.replace('\\', "/");
    let ref_name = norm.rsplit('/').next().unwrap_or("").trim();
    if !ref_name.is_empty() {
        if let Some(exact) = by_exact.get(&ref_name.to_lowercase()) {
            return Some(*exact);
        }
        let ref_stem = Path::new(ref_name)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .to_lowercase();
        if !ref_stem.is_empty() {
            if let Some(matches) = by_stem.get(&ref_stem) {
                if matches.len() == 1 {
                    return Some(matches[0]);
                }
            }
        }
    }
    if !multi_file {
        if let Some(matches) = by_stem.get(cue_stem) {
            if matches.len() == 1 {
                return Some(matches[0]);
            }
        }
        if candidates.len() == 1 {
            return Some(&candidates[0]);
        }
    }
    None
}

struct CueFileSection {
    file_ref: String,
    tracks: Vec<RawChapter>,
}

struct ParsedCue {
    album_meta: CueAlbumMeta,
    files: Vec<CueFileSection>,
}

#[derive(Default)]
struct MutableCueTrack {
    number: i64,
    is_audio: bool,
    title: String,
    artist: String,
    index01_ms: Option<i64>,
    index00_ms: Option<i64>,
}

fn parse_cue_text(text: &str) -> ParsedCue {
    let mut album_meta = CueAlbumMeta::default();
    let mut sections: Vec<CueFileSection> = Vec::new();
    let mut current_file: Option<String> = None;
    let mut current_tracks: Vec<RawChapter> = Vec::new();
    let mut cur_track: Option<MutableCueTrack> = None;

    let flush_track = |cur_track: &mut Option<MutableCueTrack>,
                       current_tracks: &mut Vec<RawChapter>| {
        let Some(t) = cur_track.take() else {
            return;
        };
        if t.is_audio {
            if let Some(start_ms) = t.index01_ms.or(t.index00_ms) {
                current_tracks.push(RawChapter {
                    start_ms,
                    title: t.title,
                    artist: if t.artist.trim().is_empty() {
                        None
                    } else {
                        Some(t.artist)
                    },
                    track_no: t.number,
                });
            }
        }
    };

    let flush_section = |cur_track: &mut Option<MutableCueTrack>,
                         current_file: &mut Option<String>,
                         current_tracks: &mut Vec<RawChapter>,
                         sections: &mut Vec<CueFileSection>| {
        flush_track(cur_track, current_tracks);
        if let Some(file_ref) = current_file.take() {
            if !current_tracks.is_empty() {
                sections.push(CueFileSection {
                    file_ref,
                    tracks: std::mem::take(current_tracks),
                });
            }
        }
        current_tracks.clear();
    };

    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        let (cmd, rest) = first_word_split(line);
        match cmd.to_ascii_uppercase().as_str() {
            "REM" => {
                let (rem_key, rem_rest) = first_word_split(rest);
                let val = unquote(rem_rest).trim().to_string();
                if val.is_empty() {
                    continue;
                }
                match rem_key.to_ascii_uppercase().as_str() {
                    "GENRE" if album_meta.genre.is_none() => album_meta.genre = Some(val),
                    "COMPOSER" if album_meta.composer.is_none() => {
                        album_meta.composer = Some(val)
                    }
                    "DATE" if album_meta.year == 0 => {
                        album_meta.year = extract_four_digit_year(&val);
                    }
                    "DISCNUMBER" | "DISC" if album_meta.disc_no == 0 => {
                        album_meta.disc_no = val
                            .split('/')
                            .next()
                            .and_then(|s| s.trim().parse::<i64>().ok())
                            .unwrap_or(0);
                    }
                    _ => {}
                }
            }
            "TITLE" => {
                let val = unquote(rest).trim().to_string();
                if let Some(t) = cur_track.as_mut() {
                    t.title = val;
                } else if album_meta.title.is_none() && !val.is_empty() {
                    album_meta.title = Some(val);
                }
            }
            "PERFORMER" => {
                let val = unquote(rest).trim().to_string();
                if let Some(t) = cur_track.as_mut() {
                    t.artist = val;
                } else if album_meta.artist.is_none() && !val.is_empty() {
                    album_meta.artist = Some(val);
                }
            }
            "FILE" => {
                flush_section(
                    &mut cur_track,
                    &mut current_file,
                    &mut current_tracks,
                    &mut sections,
                );
                current_file = Some(parse_cue_file_arg(rest));
            }
            "TRACK" => {
                flush_track(&mut cur_track, &mut current_tracks);
                if current_file.is_none() {
                    current_file = Some(String::new());
                }
                let mut parts = rest.split_whitespace();
                let num = parts
                    .next()
                    .and_then(|s| s.parse::<i64>().ok())
                    .unwrap_or(0);
                let kind = parts.next().unwrap_or("").to_ascii_uppercase();
                cur_track = Some(MutableCueTrack {
                    number: num,
                    is_audio: kind.is_empty() || kind == "AUDIO",
                    ..Default::default()
                });
            }
            "INDEX" => {
                let Some(t) = cur_track.as_mut() else {
                    continue;
                };
                let mut parts = rest.split_whitespace();
                let Some(idx_no) = parts.next().and_then(|s| s.parse::<i64>().ok()) else {
                    continue;
                };
                let Some(time_raw) = parts.next() else {
                    continue;
                };
                let Some(ms) = parse_cue_time_ms(time_raw) else {
                    continue;
                };
                if idx_no == 1 {
                    t.index01_ms = Some(ms);
                } else if idx_no == 0 && t.index00_ms.is_none() {
                    t.index00_ms = Some(ms);
                }
            }
            _ => {}
        }
    }

    flush_section(
        &mut cur_track,
        &mut current_file,
        &mut current_tracks,
        &mut sections,
    );

    ParsedCue {
        album_meta,
        files: sections,
    }
}

fn first_word_split(line: &str) -> (&str, &str) {
    match line.find(char::is_whitespace) {
        Some(idx) => (&line[..idx], line[idx..].trim_start()),
        None => (line, ""),
    }
}

fn unquote(s: &str) -> &str {
    let t = s.trim();
    if t.len() >= 2 && t.starts_with('"') && t.ends_with('"') {
        &t[1..t.len() - 1]
    } else {
        t
    }
}

fn parse_cue_file_arg(rest: &str) -> String {
    let t = rest.trim();
    if let Some(stripped) = t.strip_prefix('"') {
        if let Some(end) = stripped.find('"') {
            return stripped[..end].to_string();
        }
    }
    match t.rfind(' ') {
        Some(idx) => t[..idx].trim().to_string(),
        None => t.to_string(),
    }
}

fn extract_four_digit_year(s: &str) -> i64 {
    for win in s.as_bytes().windows(4) {
        if win.iter().all(|b| b.is_ascii_digit()) {
            if let Ok(text) = std::str::from_utf8(win) {
                if let Ok(year) = text.parse::<i64>() {
                    return year;
                }
            }
        }
    }
    0
}

fn parse_cue_time_ms(raw: &str) -> Option<i64> {
    let s = raw.trim();
    let parts: Vec<&str> = s.split(':').collect();
    if parts.len() == 3 && !parts[2].contains('.') {
        let m: i64 = parts[0].parse().ok()?;
        let sec: i64 = parts[1].parse().ok()?;
        let ff: i64 = parts[2].parse().ok()?;
        if m < 0 || sec < 0 || ff < 0 {
            return None;
        }
        return Some((m * 60 + sec) * 1000 + (ff * 1000 + 37) / 75);
    }
    parse_timestamp_ms(s)
}

fn decode_cue_bytes(bytes: &[u8]) -> String {
    if bytes.starts_with(&[0xEF, 0xBB, 0xBF]) {
        return String::from_utf8_lossy(&bytes[3..]).into_owned();
    }
    if bytes.starts_with(&[0xFF, 0xFE]) {
        let u16s: Vec<u16> = bytes[2..]
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        return String::from_utf16_lossy(&u16s);
    }
    if bytes.starts_with(&[0xFE, 0xFF]) {
        let u16s: Vec<u16> = bytes[2..]
            .chunks_exact(2)
            .map(|c| u16::from_be_bytes([c[0], c[1]]))
            .collect();
        return String::from_utf16_lossy(&u16s);
    }
    if let Ok(s) = std::str::from_utf8(bytes) {
        return s.to_string();
    }
    bytes.iter().map(|&b| b as char).collect()
}

// ------------------------------------------------------------------ MP4 parser

#[derive(Debug, Clone)]
struct Mp4Box {
    typ: [u8; 4],
    start: u64,
    end: u64,
}

struct Mp4Track {
    id: u32,
    start: u64,
    end: u64,
    chapter_track_id: Option<u32>,
}

fn read_mp4_chapters(file: &mut File) -> Vec<(i64, String)> {
    let Ok(file_end) = file.seek(SeekFrom::End(0)) else {
        return Vec::new();
    };
    let top = mp4_boxes(file, 0, file_end);
    let Some(moov) = top.into_iter().find(|b| &b.typ == b"moov") else {
        return Vec::new();
    };
    let moov_children = mp4_boxes(file, moov.start, moov.end);
    let tracks: Vec<Mp4Track> = moov_children
        .iter()
        .filter(|b| &b.typ == b"trak")
        .filter_map(|b| parse_mp4_track(file, b))
        .collect();
    let referenced: Vec<u32> = tracks.iter().filter_map(|t| t.chapter_track_id).collect();
    let chapter_track = tracks.iter().find(|t| referenced.contains(&t.id));
    let from_track = chapter_track
        .map(|t| read_qt_chapter_track(file, t))
        .unwrap_or_default();
    let mut raw = if !from_track.is_empty() {
        from_track
    } else {
        moov_children
            .iter()
            .filter(|b| &b.typ == b"udta")
            .flat_map(|u| read_nero_chapters(file, u))
            .collect()
    };
    raw.retain(|(ms, _)| *ms >= 0);
    raw.sort_by_key(|(ms, _)| *ms);
    let mut out: Vec<(i64, String)> = Vec::with_capacity(raw.len());
    for item in raw {
        if out.last().map(|p| p.0) != Some(item.0) {
            out.push(item);
        }
    }
    out
}

fn mp4_boxes(file: &mut File, start: u64, end: u64) -> Vec<Mp4Box> {
    let mut out = Vec::new();
    let mut pos = start;
    let mut hdr = [0u8; 8];
    while pos + 8 <= end {
        if file.seek(SeekFrom::Start(pos)).is_err() || file.read_exact(&mut hdr).is_err() {
            break;
        }
        let size32 = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]) as u64;
        let typ = [hdr[4], hdr[5], hdr[6], hdr[7]];
        let mut header_len = 8u64;
        let size = if size32 == 0 {
            end - pos
        } else if size32 == 1 {
            if pos + 16 > end {
                break;
            }
            let mut ext = [0u8; 8];
            if file.read_exact(&mut ext).is_err() {
                break;
            }
            header_len = 16;
            u64::from_be_bytes(ext)
        } else {
            size32
        };
        if size < header_len || pos + size > end {
            break;
        }
        out.push(Mp4Box {
            typ,
            start: pos + header_len,
            end: pos + size,
        });
        pos += size;
    }
    out
}

fn mp4_child(file: &mut File, box_ref: &Mp4Box, typ: &[u8; 4]) -> Option<Mp4Box> {
    mp4_boxes(file, box_ref.start, box_ref.end)
        .into_iter()
        .find(|b| &b.typ == typ)
}

fn read_u8_at(file: &mut File) -> Option<u8> {
    let mut b = [0u8; 1];
    file.read_exact(&mut b).ok()?;
    Some(b[0])
}

fn read_u32_be(file: &mut File) -> Option<u32> {
    let mut b = [0u8; 4];
    file.read_exact(&mut b).ok()?;
    Some(u32::from_be_bytes(b))
}

fn read_u64_be(file: &mut File) -> Option<u64> {
    let mut b = [0u8; 8];
    file.read_exact(&mut b).ok()?;
    Some(u64::from_be_bytes(b))
}

fn parse_mp4_track(file: &mut File, box_ref: &Mp4Box) -> Option<Mp4Track> {
    let tkhd = mp4_child(file, box_ref, b"tkhd")?;
    file.seek(SeekFrom::Start(tkhd.start)).ok()?;
    let version = read_u8_at(file)?;
    file.seek(SeekFrom::Current(3 + if version == 1 { 16 } else { 8 }))
        .ok()?;
    let id = read_u32_be(file)?;
    let chapter_track_id = mp4_child(file, box_ref, b"tref").and_then(|tref| {
        let chap = mp4_child(file, &tref, b"chap")?;
        file.seek(SeekFrom::Start(chap.start)).ok()?;
        read_u32_be(file)
    });
    Some(Mp4Track {
        id,
        start: box_ref.start,
        end: box_ref.end,
        chapter_track_id,
    })
}

fn read_qt_chapter_track(file: &mut File, track: &Mp4Track) -> Vec<(i64, String)> {
    let track_box = Mp4Box {
        typ: *b"trak",
        start: track.start,
        end: track.end,
    };
    let Some(mdia) = mp4_child(file, &track_box, b"mdia") else {
        return Vec::new();
    };
    let Some(minf) = mp4_child(file, &mdia, b"minf") else {
        return Vec::new();
    };
    let Some(stbl) = mp4_child(file, &minf, b"stbl") else {
        return Vec::new();
    };
    let Some(mdhd) = mp4_child(file, &mdia, b"mdhd") else {
        return Vec::new();
    };
    let Some(stts) = mp4_child(file, &stbl, b"stts") else {
        return Vec::new();
    };
    let Some(stsz) = mp4_child(file, &stbl, b"stsz") else {
        return Vec::new();
    };
    let Some(stsc) = mp4_child(file, &stbl, b"stsc") else {
        return Vec::new();
    };
    let Some(chunks) = read_mp4_chunk_offsets(file, &stbl) else {
        return Vec::new();
    };
    let Some(timescale) = read_mp4_timescale(file, &mdhd).filter(|&ts| ts > 0) else {
        return Vec::new();
    };

    if file.seek(SeekFrom::Start(stsz.start + 4)).is_err() {
        return Vec::new();
    }
    let Some(constant_size) = read_u32_be(file) else {
        return Vec::new();
    };
    let Some(sample_count) = read_u32_be(file).map(|v| v as usize) else {
        return Vec::new();
    };
    if sample_count == 0 || sample_count > MAX_MP4_SAMPLES {
        return Vec::new();
    }
    let mut sizes = vec![0u64; sample_count];
    if constant_size > 0 {
        sizes.fill(constant_size as u64);
    } else {
        for s in &mut sizes {
            let Some(v) = read_u32_be(file) else {
                return Vec::new();
            };
            *s = v as u64;
        }
    }

    if file.seek(SeekFrom::Start(stts.start + 4)).is_err() {
        return Vec::new();
    }
    let Some(stts_count) = read_u32_be(file).map(|v| (v as usize).min(MAX_MP4_SAMPLES)) else {
        return Vec::new();
    };
    let mut starts = vec![0u64; sample_count];
    let mut sample = 0usize;
    let mut time = 0u64;
    for _ in 0..stts_count {
        let Some(count) = read_u32_be(file).map(|v| v as usize) else {
            return Vec::new();
        };
        let Some(delta) = read_u32_be(file).map(|v| v as u64) else {
            return Vec::new();
        };
        if sample + count > sample_count {
            return Vec::new();
        }
        for _ in 0..count {
            starts[sample] = time;
            time = time.saturating_add(delta);
            sample += 1;
        }
    }
    if sample < sample_count {
        return Vec::new();
    }

    if file.seek(SeekFrom::Start(stsc.start + 4)).is_err() {
        return Vec::new();
    }
    let Some(stsc_count) = read_u32_be(file).map(|v| (v as usize).min(MAX_MP4_SAMPLES)) else {
        return Vec::new();
    };
    let mut stsc_entries = Vec::with_capacity(stsc_count);
    for _ in 0..stsc_count {
        let Some(first_chunk) = read_u32_be(file) else {
            return Vec::new();
        };
        let Some(per_chunk) = read_u32_be(file) else {
            return Vec::new();
        };
        let Some(_desc) = read_u32_be(file) else {
            return Vec::new();
        };
        stsc_entries.push((first_chunk as usize, per_chunk as usize));
    }
    if stsc_entries.is_empty() {
        return Vec::new();
    }

    let mut offsets = vec![0u64; sample_count];
    let mut chunk_idx = 0usize;
    let mut sample_idx = 0usize;
    while sample_idx < sample_count && chunk_idx < chunks.len() {
        let chunk_number = chunk_idx + 1;
        let mut per_chunk = 1usize;
        for &(first_c, per_c) in &stsc_entries {
            if first_c <= chunk_number {
                per_chunk = per_c;
            } else {
                break;
            }
        }
        per_chunk = per_chunk.clamp(1, 10_000);
        let mut offset = chunks[chunk_idx];
        for _ in 0..per_chunk {
            if sample_idx >= sample_count {
                break;
            }
            offsets[sample_idx] = offset;
            offset = offset.saturating_add(sizes[sample_idx]);
            sample_idx += 1;
        }
        chunk_idx += 1;
    }
    if sample_idx < sample_count {
        return Vec::new();
    }

    let mut out = Vec::with_capacity(sample_count);
    let mut buf = vec![0u8; MAX_TITLE_BYTES];
    for i in 0..sample_count {
        let size = (sizes[i] as usize).min(MAX_TITLE_BYTES);
        let start_ms = (starts[i] * 1000 / timescale as u64) as i64;
        if size < 2 || file.seek(SeekFrom::Start(offsets[i])).is_err() {
            out.push((start_ms, String::new()));
            continue;
        }
        let Ok(()) = file.read_exact(&mut buf[..size]) else {
            out.push((start_ms, String::new()));
            continue;
        };
        let title_len = (((buf[0] as usize) << 8) | (buf[1] as usize)).min(size - 2);
        let title = String::from_utf8_lossy(&buf[2..2 + title_len])
            .trim()
            .to_string();
        out.push((start_ms, title));
    }
    out
}

fn read_mp4_timescale(file: &mut File, mdhd: &Mp4Box) -> Option<u32> {
    file.seek(SeekFrom::Start(mdhd.start)).ok()?;
    let version = read_u8_at(file)?;
    file.seek(SeekFrom::Current(3 + if version == 1 { 16 } else { 8 }))
        .ok()?;
    read_u32_be(file)
}

fn read_mp4_chunk_offsets(file: &mut File, stbl: &Mp4Box) -> Option<Vec<u64>> {
    let (is_co64, box_ref) = if let Some(b) = mp4_child(file, stbl, b"stco") {
        (false, b)
    } else if let Some(b) = mp4_child(file, stbl, b"co64") {
        (true, b)
    } else {
        return None;
    };
    file.seek(SeekFrom::Start(box_ref.start + 4)).ok()?;
    let count = read_u32_be(file)? as usize;
    if count == 0 || count > MAX_MP4_SAMPLES {
        return None;
    }
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        let v = if is_co64 {
            read_u64_be(file)?
        } else {
            read_u32_be(file)? as u64
        };
        out.push(v);
    }
    Some(out)
}

fn read_nero_chapters(file: &mut File, udta: &Mp4Box) -> Vec<(i64, String)> {
    let Some(chpl) = mp4_child(file, udta, b"chpl") else {
        return Vec::new();
    };
    if chpl.end.saturating_sub(chpl.start) < 8 || file.seek(SeekFrom::Start(chpl.start)).is_err() {
        return Vec::new();
    }
    let Some(version) = read_u8_at(file) else {
        return Vec::new();
    };
    if version != 0 && version != 1 {
        return Vec::new();
    }
    if file.seek(SeekFrom::Current(3)).is_err() {
        return Vec::new();
    }
    let count = if version == 1 {
        if chpl.end.saturating_sub(chpl.start) < 9 || file.seek(SeekFrom::Current(4)).is_err() {
            return Vec::new();
        }
        read_u8_at(file).unwrap_or(0) as usize
    } else {
        (read_u32_be(file).unwrap_or(0) as usize).min(MAX_MP4_SAMPLES)
    };
    if count == 0 {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(count);
    for _ in 0..count {
        let Ok(pos) = file.stream_position() else {
            break;
        };
        if pos + 9 > chpl.end {
            break;
        }
        let Some(start_100ns) = read_u64_be(file) else {
            break;
        };
        let Some(len) = read_u8_at(file).map(|v| v as usize) else {
            break;
        };
        let Ok(pos_after) = file.stream_position() else {
            break;
        };
        if pos_after + len as u64 > chpl.end {
            break;
        }
        let mut bytes = vec![0u8; len];
        if file.read_exact(&mut bytes).is_err() {
            break;
        }
        let title = String::from_utf8_lossy(&bytes).trim().to_string();
        out.push(((start_100ns / 10_000) as i64, title));
    }
    out
}

// ------------------------------------------------------------------ FLAC parser

fn read_flac_chapters(file: &mut File) -> Option<RawChapterResult> {
    let file_len = file.seek(SeekFrom::End(0)).ok()?;
    if file_len < 42 {
        return None;
    }
    file.seek(SeekFrom::Start(0)).ok()?;
    let mut magic = [0u8; 4];
    file.read_exact(&mut magic).ok()?;
    if &magic != b"fLaC" {
        return None;
    }

    let mut pos = 4u64;
    let mut sample_rate = 0u64;
    let mut vorbis_comments: Option<HashMap<String, Vec<String>>> = None;
    let mut binary_cue: Option<Vec<u8>> = None;
    let mut hdr = [0u8; 4];

    while pos + 4 <= file_len {
        file.seek(SeekFrom::Start(pos)).ok()?;
        file.read_exact(&mut hdr).ok()?;
        pos += 4;
        let is_last = (hdr[0] & 0x80) != 0;
        let block_type = hdr[0] & 0x7F;
        let len = (((hdr[1] as usize) << 16) | ((hdr[2] as usize) << 8) | (hdr[3] as usize)) as u64;
        if len > MAX_BLOCK_BYTES as u64 || pos + len > file_len {
            break;
        }
        match block_type {
            0 if len >= 18 => {
                let mut info = [0u8; 18];
                if file.read_exact(&mut info).is_ok() {
                    sample_rate = (((info[10] as u64) << 12)
                        | ((info[11] as u64) << 4)
                        | ((info[12] as u64) >> 4)) as u64;
                }
            }
            4 => {
                let mut data = vec![0u8; len as usize];
                if file.read_exact(&mut data).is_ok() {
                    vorbis_comments = Some(parse_vorbis_comment_payload(&data));
                }
            }
            5 => {
                let mut data = vec![0u8; len as usize];
                if file.read_exact(&mut data).is_ok() {
                    binary_cue = Some(data);
                }
            }
            _ => {}
        }
        pos += len;
        if is_last {
            break;
        }
    }

    if let Some(comments) = vorbis_comments.as_ref() {
        if let Some(res) = from_vorbis_comments(comments) {
            return Some(res);
        }
    }
    if let Some(cue_bytes) = binary_cue.as_ref() {
        if sample_rate > 0 {
            return from_flac_binary_cuesheet(cue_bytes, sample_rate);
        }
    }
    None
}

fn from_flac_binary_cuesheet(data: &[u8], sample_rate: u64) -> Option<RawChapterResult> {
    if data.len() < 396 {
        return None;
    }
    let num_tracks = data[395] as usize;
    let mut pos = 396usize;
    let mut tracks = Vec::with_capacity(num_tracks);
    for _ in 0..num_tracks {
        if pos + 36 > data.len() {
            break;
        }
        let track_offset = u64::from_be_bytes(data[pos..pos + 8].try_into().ok()?);
        let track_num = data[pos + 8];
        let flags = data[pos + 21];
        let num_index_points = data[pos + 35] as usize;
        pos += 36;
        let mut index01: Option<u64> = None;
        let mut index00: Option<u64> = None;
        for _ in 0..num_index_points {
            if pos + 12 > data.len() {
                break;
            }
            let idx_offset = u64::from_be_bytes(data[pos..pos + 8].try_into().ok()?);
            let idx_num = data[pos + 8];
            pos += 12;
            if idx_num == 1 {
                index01 = Some(idx_offset);
            } else if idx_num == 0 && index00.is_none() {
                index00 = Some(idx_offset);
            }
        }
        let is_audio = (flags & 0x80) == 0;
        if !is_audio || track_num == 170 || track_num == 255 {
            continue;
        }
        let rel = index01.or(index00).unwrap_or(0);
        let samples = track_offset.saturating_add(rel);
        let start_ms = (samples * 1000 / sample_rate) as i64;
        tracks.push(RawChapter {
            start_ms,
            title: String::new(),
            artist: None,
            track_no: track_num as i64,
        });
    }
    if tracks.len() >= 2 {
        Some(RawChapterResult {
            tracks,
            album_meta: CueAlbumMeta::default(),
            cue_path: String::new(),
            cue_mtime: 0,
        })
    } else {
        None
    }
}

// ------------------------------------------------------------------ Ogg parser

fn read_ogg_chapters(file: &mut File) -> Option<RawChapterResult> {
    let file_len = file.seek(SeekFrom::End(0)).ok()?;
    if file_len < 28 {
        return None;
    }
    let packets = read_first_two_ogg_packets(file, file_len);
    let comment_packet = packets.get(1)?;
    let payload = if comment_packet.starts_with(b"OpusTags") {
        &comment_packet[8..]
    } else if comment_packet.len() >= 7 && comment_packet[0] == 3 && &comment_packet[1..7] == b"vorbis"
    {
        &comment_packet[7..]
    } else if comment_packet.len() >= 4
        && (comment_packet[0] & 0x7F) == 4
        && packets
            .first()
            .map(|p| p.len() >= 5 && p[0] == 0x7F)
            .unwrap_or(false)
    {
        &comment_packet[4..]
    } else {
        return None;
    };
    let comments = parse_vorbis_comment_payload(payload);
    from_vorbis_comments(&comments)
}

fn read_first_two_ogg_packets(file: &mut File, file_len: u64) -> Vec<Vec<u8>> {
    let mut packets = Vec::with_capacity(2);
    let mut current: Vec<u8> = Vec::new();
    let mut pos = 0u64;
    let mut pages = 0usize;
    let mut header = [0u8; 27];
    while pos + 27 <= file_len
        && pos < MAX_OGG_SCAN_BYTES as u64
        && pages < MAX_OGG_PAGES
        && packets.len() < 2
    {
        if file.seek(SeekFrom::Start(pos)).is_err() || file.read_exact(&mut header).is_err() {
            break;
        }
        if &header[0..4] != b"OggS" {
            break;
        }
        let seg_count = header[26] as usize;
        pos += 27;
        if pos + seg_count as u64 > file_len {
            break;
        }
        let mut segs = vec![0u8; seg_count];
        if seg_count > 0 && file.read_exact(&mut segs).is_err() {
            break;
        }
        pos += seg_count as u64;

        let page_data_len: usize = segs.iter().map(|&b| b as usize).sum();
        if pos + page_data_len as u64 > file_len
            || current.len() + page_data_len > MAX_OGG_SCAN_BYTES
        {
            break;
        }
        let mut page_data = vec![0u8; page_data_len];
        if page_data_len > 0 && file.read_exact(&mut page_data).is_err() {
            break;
        }
        pos += page_data_len as u64;
        pages += 1;

        let mut data_off = 0usize;
        for &seg_len_u8 in &segs {
            let seg_len = seg_len_u8 as usize;
            if seg_len > 0 {
                current.extend_from_slice(&page_data[data_off..data_off + seg_len]);
                data_off += seg_len;
            }
            if seg_len < 255 {
                packets.push(std::mem::take(&mut current));
                if packets.len() >= 2 {
                    break;
                }
            }
        }
    }
    packets
}

// ------------------------------------------------------------------ Shared Vorbis comments & timestamps

fn parse_vorbis_comment_payload(data: &[u8]) -> HashMap<String, Vec<String>> {
    let mut out: HashMap<String, Vec<String>> = HashMap::new();
    if data.len() < 8 {
        return out;
    }
    let vendor_len = u32::from_le_bytes([data[0], data[1], data[2], data[3]]) as usize;
    let mut pos = 4usize;
    if vendor_len > data.len().saturating_sub(pos) {
        return out;
    }
    pos += vendor_len;
    if pos + 4 > data.len() {
        return out;
    }
    let count = (u32::from_le_bytes([data[pos], data[pos + 1], data[pos + 2], data[pos + 3]])
        as usize)
        .min(10_000);
    pos += 4;
    for _ in 0..count {
        if pos + 4 > data.len() {
            break;
        }
        let len =
            u32::from_le_bytes([data[pos], data[pos + 1], data[pos + 2], data[pos + 3]]) as usize;
        pos += 4;
        if len > 4 * 1024 * 1024 || pos + len > data.len() {
            break;
        }
        let entry = String::from_utf8_lossy(&data[pos..pos + len]);
        pos += len;
        if let Some((k, v)) = entry.split_once('=') {
            out.entry(k.trim().to_ascii_uppercase())
                .or_default()
                .push(v.to_string());
        }
    }
    out
}

fn from_vorbis_comments(comments: &HashMap<String, Vec<String>>) -> Option<RawChapterResult> {
    if let Some(cue) = comments.get("CUESHEET").and_then(|v| v.first()) {
        if !cue.trim().is_empty() {
            let parsed = parse_cue_text(cue);
            let merged: Vec<RawChapter> = parsed.files.into_iter().flat_map(|s| s.tracks).collect();
            if merged.len() >= 2 {
                return Some(RawChapterResult {
                    tracks: merged,
                    album_meta: parsed.album_meta,
                    cue_path: String::new(),
                    cue_mtime: 0,
                });
            }
        }
    }

    let mut times: BTreeMap<usize, i64> = BTreeMap::new();
    let mut names: HashMap<usize, String> = HashMap::new();
    for (k, values) in comments {
        let val = values.first().map(|s| s.as_str()).unwrap_or("");
        if let Some(rest) = k.strip_prefix("CHAPTER") {
            if let Some(num_str) = rest.strip_suffix("NAME") {
                if !num_str.is_empty() && num_str.bytes().all(|b| b.is_ascii_digit()) {
                    if let Ok(num) = num_str.parse::<usize>() {
                        names.insert(num, val.trim().to_string());
                    }
                }
            } else if !rest.is_empty() && rest.bytes().all(|b| b.is_ascii_digit()) {
                if let (Ok(num), Some(ms)) = (rest.parse::<usize>(), parse_timestamp_ms(val)) {
                    times.insert(num, ms);
                }
            }
        }
    }
    if times.len() >= 2 {
        let tracks = times
            .into_iter()
            .enumerate()
            .map(|(idx, (num, start_ms))| RawChapter {
                start_ms,
                title: names.remove(&num).unwrap_or_default(),
                artist: None,
                track_no: if num > 0 {
                    num as i64
                } else {
                    (idx + 1) as i64
                },
            })
            .collect();
        return Some(RawChapterResult {
            tracks,
            album_meta: CueAlbumMeta::default(),
            cue_path: String::new(),
            cue_mtime: 0,
        });
    }
    None
}

fn parse_timestamp_ms(raw: &str) -> Option<i64> {
    let s = raw.trim();
    if s.is_empty() {
        return None;
    }
    let (hms, frac) = match s.split_once('.') {
        Some((a, b)) => (
            a,
            b.chars()
                .take_while(|c| c.is_ascii_digit())
                .collect::<String>(),
        ),
        None => (s, String::new()),
    };
    let parts: Vec<&str> = hms.split(':').collect();
    let total_sec: i64 = match parts.len() {
        3 => {
            let h: i64 = parts[0].parse().ok()?;
            let m: i64 = parts[1].parse().ok()?;
            let sec: i64 = parts[2].parse().ok()?;
            h * 3600 + m * 60 + sec
        }
        2 => {
            let m: i64 = parts[0].parse().ok()?;
            let sec: i64 = parts[1].parse().ok()?;
            m * 60 + sec
        }
        _ => return None,
    };
    if total_sec < 0 {
        return None;
    }
    let ms_part: i64 = if frac.is_empty() {
        0
    } else if frac.len() >= 3 {
        frac[..3].parse().ok()?
    } else {
        let mut padded = frac;
        while padded.len() < 3 {
            padded.push('0');
        }
        padded.parse().ok()?
    };
    Some(total_sec * 1000 + ms_part)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn mp4_box(typ: &[u8; 4], body: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(8 + body.len());
        out.extend_from_slice(&((8 + body.len()) as u32).to_be_bytes());
        out.extend_from_slice(typ);
        out.extend_from_slice(body);
        out
    }

    fn flac_block(block_type: u8, last: bool, payload: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(4 + payload.len());
        let first = block_type | if last { 0x80 } else { 0 };
        let len = payload.len();
        out.push(first);
        out.push(((len >> 16) & 0xFF) as u8);
        out.push(((len >> 8) & 0xFF) as u8);
        out.push((len & 0xFF) as u8);
        out.extend_from_slice(payload);
        out
    }

    fn vorbis_comments_payload(entries: &[&str]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&3u32.to_le_bytes());
        out.extend_from_slice(b"pod");
        out.extend_from_slice(&(entries.len() as u32).to_le_bytes());
        for e in entries {
            let bytes = e.as_bytes();
            out.extend_from_slice(&(bytes.len() as u32).to_le_bytes());
            out.extend_from_slice(bytes);
        }
        out
    }

    fn ogg_page(packet: &[u8]) -> Vec<u8> {
        let mut segs = Vec::new();
        let mut rem = packet.len();
        while rem >= 255 {
            segs.push(255u8);
            rem -= 255;
        }
        segs.push(rem as u8);
        let mut out = Vec::new();
        out.extend_from_slice(b"OggS");
        out.push(0); // version
        out.push(0); // flags
        out.extend_from_slice(&[0u8; 8]); // granule
        out.extend_from_slice(&1u32.to_le_bytes()); // serial
        out.extend_from_slice(&0u32.to_le_bytes()); // seq
        out.extend_from_slice(&0u32.to_le_bytes()); // crc (unchecked)
        out.push(segs.len() as u8);
        out.extend_from_slice(&segs);
        out.extend_from_slice(packet);
        out
    }

    fn temp_path(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "pod_chapters_test_{}_{}",
            std::process::id(),
            crate::models::now_ms()
        ));
        let _ = std::fs::create_dir_all(&dir);
        dir.join(name)
    }

    #[test]
    fn reads_mp4_nero_chpl_v1() {
        let p = temp_path("nero_v1.m4a");
        let mut chpl = vec![1, 0, 0, 0, 0, 0, 0, 0, 2]; // v1, flags, reserved, 2 chapters
        chpl.extend_from_slice(&0u64.to_be_bytes());
        chpl.push(7);
        chpl.extend_from_slice(b"Part I ");
        chpl.extend_from_slice(&(65_000u64 * 10_000).to_be_bytes());
        chpl.push(7);
        chpl.extend_from_slice(b"Part II");

        let udta = mp4_box(b"udta", &mp4_box(b"chpl", &chpl));
        let moov = mp4_box(b"moov", &udta);
        std::fs::write(&p, &moov).unwrap();

        let set = read_embedded(&p, 120_000, "Fallback").unwrap();
        let _ = std::fs::remove_dir_all(p.parent().unwrap());
        assert_eq!(set.tracks.len(), 2);
        assert_eq!(set.tracks[0].start_ms, 0);
        assert_eq!(set.tracks[0].end_ms, 65_000);
        assert_eq!(set.tracks[0].title, "Part I");
        assert_eq!(set.tracks[1].start_ms, 65_000);
        assert_eq!(set.tracks[1].end_ms, 120_000);
        assert_eq!(set.tracks[1].title, "Part II");
    }

    #[test]
    fn reads_flac_vorbis_chapters_and_binary_cuesheet() {
        let p = temp_path("album.flac");
        let mut streaminfo = vec![0u8; 34];
        // 44100 Hz = 0x0AC44
        streaminfo[10] = 0x0A;
        streaminfo[11] = 0xC4;
        streaminfo[12] = 0x40;
        let comments = vorbis_comments_payload(&[
            "CHAPTER001=00:00:00.000",
            "CHAPTER001NAME=Overture",
            "CHAPTER002=00:01:30.500",
            "CHAPTER002NAME=Aria",
        ]);
        let mut flac = Vec::new();
        flac.extend_from_slice(b"fLaC");
        flac.extend_from_slice(&flac_block(0, false, &streaminfo));
        flac.extend_from_slice(&flac_block(4, true, &comments));
        std::fs::write(&p, &flac).unwrap();

        let set = read_embedded(&p, 200_000, "Flac").unwrap();
        let _ = std::fs::remove_dir_all(p.parent().unwrap());
        assert_eq!(set.tracks.len(), 2);
        assert_eq!(set.tracks[0].title, "Overture");
        assert_eq!(set.tracks[1].start_ms, 90_500);
        assert_eq!(set.tracks[1].title, "Aria");

        // Binary CUESHEET fallback
        let p2 = temp_path("bincue.flac");
        let mut cue_blk = vec![0u8; 396];
        cue_blk[395] = 2;
        // Track 1 at sample 0
        let mut t1 = vec![0u8; 36];
        t1[8] = 1;
        cue_blk.extend_from_slice(&t1);
        // Track 2 at sample 44100 * 60 = 2_646_000
        let mut t2 = vec![0u8; 36];
        t2[0..8].copy_from_slice(&2_646_000u64.to_be_bytes());
        t2[8] = 2;
        cue_blk.extend_from_slice(&t2);
        let mut flac2 = Vec::new();
        flac2.extend_from_slice(b"fLaC");
        flac2.extend_from_slice(&flac_block(0, false, &streaminfo));
        flac2.extend_from_slice(&flac_block(5, true, &cue_blk));
        std::fs::write(&p2, &flac2).unwrap();

        let set2 = read_embedded(&p2, 120_000, "Symphony").unwrap();
        let _ = std::fs::remove_dir_all(p2.parent().unwrap());
        assert_eq!(set2.tracks.len(), 2);
        assert_eq!(set2.tracks[0].title, "Symphony (1)");
        assert_eq!(set2.tracks[1].start_ms, 60_000);
    }

    #[test]
    fn reads_ogg_opus_chapters() {
        let p = temp_path("book.opus");
        let head = b"OpusHead\x01\x02\x00\x00\x80\xBB\x00\x00\x00\x00\x00";
        let mut tags = Vec::from(&b"OpusTags"[..]);
        tags.extend_from_slice(&vorbis_comments_payload(&[
            "CHAPTER001=00:00:00.000",
            "CHAPTER001NAME=Intro",
            "CHAPTER002=00:00:08.250",
            "CHAPTER002NAME=Short Finale",
        ]));
        let mut f = File::create(&p).unwrap();
        f.write_all(&ogg_page(head)).unwrap();
        f.write_all(&ogg_page(&tags)).unwrap();
        drop(f);

        let set = read_embedded(&p, 20_000, "Opus").unwrap();
        let _ = std::fs::remove_dir_all(p.parent().unwrap());
        assert_eq!(set.tracks.len(), 2);
        assert_eq!(set.tracks[0].end_ms, 8250);
        assert_eq!(set.tracks[1].title, "Short Finale");
    }

    #[test]
    fn indexes_external_cue_stem_match_and_skips_multifile() {
        let dir = std::env::temp_dir().join(format!(
            "pod_cue_dir_{}_{}",
            std::process::id(),
            crate::models::now_ms()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let flac_path = dir.join("Concerto.flac");
        std::fs::write(&flac_path, b"dummy").unwrap();
        let cue = r#"
REM GENRE Classical
REM DATE 1998
PERFORMER "Glenn Gould"
TITLE "Goldberg Variations"
FILE "Concerto.wav" WAVE
  TRACK 01 AUDIO
    TITLE "Aria"
    INDEX 01 00:00:00
  TRACK 02 AUDIO
    TITLE "Variation 1"
    INDEX 01 01:52:37
"#;
        std::fs::write(dir.join("Concerto.cue"), cue).unwrap();

        let candidates = vec![CueAudioCandidate {
            path: flac_path.to_string_lossy().to_string(),
            file_name: "Concerto.flac".to_string(),
            stem_lower: "concerto".to_string(),
        }];
        let map = index_cue_directory(&dir, &candidates);
        assert_eq!(map.len(), 1);
        let set = map.get(&candidates[0].path).unwrap();
        assert_eq!(set.tracks.len(), 2);
        assert_eq!(set.album_meta.title.as_deref(), Some("Goldberg Variations"));
        assert_eq!(set.album_meta.year, 1998);
        assert_eq!(set.tracks[1].start_ms, (60 + 52) * 1000 + (37 * 1000 + 37) / 75);

        // Multi-file CUE with 1 track per FILE must NOT expand
        let t1 = dir.join("01.flac");
        let t2 = dir.join("02.flac");
        std::fs::write(&t1, b"1").unwrap();
        std::fs::write(&t2, b"2").unwrap();
        let multi_cue = r#"
FILE "01.flac" WAVE
  TRACK 01 AUDIO
    TITLE "One"
    INDEX 01 00:00:00
FILE "02.flac" WAVE
  TRACK 02 AUDIO
    TITLE "Two"
    INDEX 01 00:00:00
"#;
        std::fs::write(dir.join("split.cue"), multi_cue).unwrap();
        let split_candidates = vec![
            CueAudioCandidate {
                path: t1.to_string_lossy().to_string(),
                file_name: "01.flac".to_string(),
                stem_lower: "01".to_string(),
            },
            CueAudioCandidate {
                path: t2.to_string_lossy().to_string(),
                file_name: "02.flac".to_string(),
                stem_lower: "02".to_string(),
            },
        ];
        let map2 = index_cue_directory(&dir, &split_candidates);
        assert!(map2.is_empty());

        let _ = std::fs::remove_dir_all(&dir);
    }
}

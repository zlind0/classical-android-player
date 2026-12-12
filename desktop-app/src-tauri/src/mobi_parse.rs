//! MOBI / AZW / AZW3 parser ported from `MobiParser.kt` (foliate-js algorithm).
//!
//! Supports PalmDB containers, MOBI7 (KF7), KF8 (AZW3), and hybrid MOBI7+KF8
//! files, PalmDOC & HUFF/CDIC decompression, trailing entry stripping, DRM
//! detection, and cover extraction via EXTH 201/202 + `resourceStart`.

use crate::html_clean::{html_to_chapter, CleanChapter};
use anyhow::{anyhow, Result};
use encoding_rs::WINDOWS_1252;
use regex::Regex;
use std::collections::{HashMap, VecDeque};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;
use std::sync::LazyLock;

const MAX_CACHED_RECORDS: usize = 64;

static PAGEBREAK_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)<\s*(?:mbp:)?pagebreak[^>]*>").unwrap());

/// Byte-oriented twin of [`PAGEBREAK_RE`]. Scanning raw text records must use
/// byte offsets: building a `String` view with `b as char` re-encodes every
/// non-ASCII byte as two UTF-8 bytes and shifts all later offsets.
static PAGEBREAK_BYTES_RE: LazyLock<regex::bytes::Regex> = LazyLock::new(|| {
    regex::bytes::Regex::new(r"(?i)<\s*(?:mbp:)?pagebreak[^>]*>").unwrap()
});

static ENTITY_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"&(#x?[0-9a-fA-F]+|[a-zA-Z]+);").unwrap());

#[derive(Debug, Clone)]
pub struct ParsedMobi {
    pub title: String,
    pub author: String,
    pub language: String,
    pub cover: Option<Vec<u8>>,
    pub chapters: Vec<CleanChapter>,
}

#[derive(Debug)]
pub enum MobiError {
    DrmProtected,
    NotMobi,
    ParseFailed(String),
}

impl std::fmt::Display for MobiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            MobiError::DrmProtected => write!(f, "DRM protected ebook"),
            MobiError::NotMobi => write!(f, "not a MOBI/PDB file"),
            MobiError::ParseFailed(msg) => write!(f, "{msg}"),
        }
    }
}

impl std::error::Error for MobiError {}

trait ReadSeek: Read + Seek {}
impl<T: Read + Seek> ReadSeek for T {}

struct PdbReader {
    file: Box<dyn ReadSeek + Send>,
    file_len: u64,
    num_records: usize,
    offsets: Vec<u64>,
    cache: HashMap<usize, Vec<u8>>,
    order: VecDeque<usize>,
}

impl PdbReader {
    fn open(path: &Path) -> std::result::Result<Self, MobiError> {
        let file = File::open(path).map_err(|e| MobiError::ParseFailed(e.to_string()))?;
        let file_len = file
            .metadata()
            .map_err(|e| MobiError::ParseFailed(e.to_string()))?
            .len();
        Self::new(Box::new(file), file_len)
    }

    fn new(mut file: Box<dyn ReadSeek + Send>, file_len: u64) -> std::result::Result<Self, MobiError> {
        if file_len < 80 {
            return Err(MobiError::NotMobi);
        }
        let mut head = [0u8; 78];
        file.seek(SeekFrom::Start(0))
            .map_err(|_| MobiError::NotMobi)?;
        file.read_exact(&mut head).map_err(|_| MobiError::NotMobi)?;
        let num_records = u16(&head, 76) as usize;
        if num_records == 0 {
            return Err(MobiError::NotMobi);
        }
        let mut entries = vec![0u8; num_records * 8];
        file.read_exact(&mut entries)
            .map_err(|_| MobiError::NotMobi)?;
        let offsets = (0..num_records)
            .map(|i| u32(&entries, i * 8) as u64)
            .collect();
        Ok(Self {
            file,
            file_len,
            num_records,
            offsets,
            cache: HashMap::new(),
            order: VecDeque::new(),
        })
    }

    fn record(&mut self, index: usize) -> Result<Vec<u8>> {
        if let Some(cached) = self.cache.get(&index) {
            return Ok(cached.clone());
        }
        if index >= self.num_records {
            return Err(anyhow!("record out of bounds: {index}"));
        }
        let start = self.offsets[index];
        let end = if index + 1 < self.num_records {
            self.offsets[index + 1]
        } else {
            self.file_len
        };
        if end <= start || end > self.file_len {
            return Err(anyhow!("bad record bounds: {index} ({start}..{end})"));
        }
        let len = (end - start) as usize;
        if len > 64 * 1024 * 1024 {
            return Err(anyhow!("record too large: {len}"));
        }
        let mut buf = vec![0u8; len];
        self.file.seek(SeekFrom::Start(start))?;
        self.file.read_exact(&mut buf)?;
        self.cache.insert(index, buf.clone());
        self.order.push_back(index);
        while self.order.len() > MAX_CACHED_RECORDS {
            if let Some(old) = self.order.pop_front() {
                self.cache.remove(&old);
            }
        }
        Ok(buf)
    }
}

#[derive(Clone, Copy)]
enum MobiEncoding {
    Utf8,
    Windows1252,
}

impl MobiEncoding {
    fn from_code(code: u32) -> Self {
        if code == 1252 {
            Self::Windows1252
        } else {
            Self::Utf8
        }
    }

    fn decode(&self, bytes: &[u8]) -> String {
        match self {
            Self::Utf8 => String::from_utf8_lossy(bytes).into_owned(),
            Self::Windows1252 => WINDOWS_1252.decode(bytes).0.into_owned(),
        }
    }

    fn decode_slice(&self, bytes: &[u8], off: usize, len: usize) -> String {
        let start = off.min(bytes.len());
        let end = start.saturating_add(len).min(bytes.len());
        self.decode(&bytes[start..end])
    }
}

struct Kf8Fields {
    fdst: usize,
    frag: usize,
    skel: usize,
}

struct Exth {
    uints: HashMap<u32, u32>,
    texts: HashMap<u32, Vec<String>>,
}

impl Exth {
    fn uint(&self, ty: u32) -> Option<u32> {
        self.uints.get(&ty).copied()
    }
    fn text(&self, ty: u32) -> Option<&str> {
        self.texts.get(&ty).and_then(|v| v.first()).map(|s| s.as_str())
    }
    fn texts(&self, ty: u32) -> &[String] {
        self.texts.get(&ty).map(|v| v.as_slice()).unwrap_or(&[])
    }
}

struct PartHeaders {
    compression: u16,
    encryption: u16,
    num_text_records: usize,
    encoding: MobiEncoding,
    version: u32,
    title_bytes: Vec<u8>,
    resource_start: usize,
    huffcdic: usize,
    num_huffcdic: usize,
    trailing_flags: u32,
    exth: Option<Exth>,
    kf8: Option<Kf8Fields>,
}

impl PartHeaders {
    fn boundary(&self) -> Option<usize> {
        self.exth
            .as_ref()
            .and_then(|e| e.uint(121))
            .filter(|&v| v != 0xFFFF_FFFF)
            .map(|v| v as usize)
    }
}

fn u8_at(b: &[u8], off: usize) -> u8 {
    b.get(off).copied().unwrap_or(0)
}

fn u16(b: &[u8], off: usize) -> u16 {
    ((u8_at(b, off) as u16) << 8) | (u8_at(b, off + 1) as u16)
}

fn u32(b: &[u8], off: usize) -> u32 {
    ((u16(b, off) as u32) << 16) | (u16(b, off + 2) as u32)
}

fn magic_at(b: &[u8], off: usize, magic: &[u8]) -> bool {
    b.get(off..off + magic.len()) == Some(magic)
}

fn parse_exth(rec: &[u8], mobi_length: usize, enc: MobiEncoding) -> Option<Exth> {
    if 16usize.saturating_add(mobi_length).saturating_add(12) > rec.len() {
        return None;
    }
    let start = 16 + mobi_length;
    if !magic_at(rec, start, b"EXTH") {
        return None;
    }
    let count = u32(rec, start + 4) as usize;
    let mut offset = start + 12;
    let mut uints = HashMap::new();
    let mut texts: HashMap<u32, Vec<String>> = HashMap::new();
    for _ in 0..count.min(4096) {
        if offset + 8 > rec.len() {
            break;
        }
        let ty = u32(rec, offset);
        let length = u32(rec, offset + 4) as usize;
        if length < 8 || offset + length > rec.len() {
            break;
        }
        match ty {
            100 | 503 | 524 => {
                let s = enc.decode_slice(rec, offset + 8, length - 8);
                texts.entry(ty).or_default().push(s);
            }
            121 | 201 | 202 => {
                if length >= 12 {
                    uints.insert(ty, u32(rec, offset + 8));
                }
            }
            _ => {}
        }
        offset += length;
    }
    Some(Exth { uints, texts })
}

fn parse_headers(rec: &[u8]) -> Result<PartHeaders> {
    if !magic_at(rec, 16, b"MOBI") {
        return Err(anyhow!("Missing MOBI header"));
    }
    let mobi_length = u32(rec, 20) as usize;
    let version = u32(rec, 36);
    let encoding = MobiEncoding::from_code(u32(rec, 28));
    let title_offset = u32(rec, 84) as usize;
    let title_length = u32(rec, 88) as usize;
    let title_bytes = if title_length > 0 && title_offset < rec.len() {
        let end = title_offset.saturating_add(title_length).min(rec.len());
        rec[title_offset..end].to_vec()
    } else {
        Vec::new()
    };
    let exth = if (u32(rec, 128) & 0x40) != 0 {
        parse_exth(rec, mobi_length, encoding)
    } else {
        None
    };
    let kf8 = if version >= 8 {
        Some(Kf8Fields {
            fdst: u32(rec, 192) as usize,
            frag: u32(rec, 248) as usize,
            skel: u32(rec, 252) as usize,
        })
    } else {
        None
    };
    Ok(PartHeaders {
        compression: u16(rec, 0),
        encryption: u16(rec, 12),
        num_text_records: u16(rec, 8) as usize,
        encoding,
        version,
        title_bytes,
        resource_start: u32(rec, 108) as usize,
        huffcdic: u32(rec, 112) as usize,
        num_huffcdic: u32(rec, 116) as usize,
        trailing_flags: if mobi_length >= 228 {
            u32(rec, 240)
        } else {
            0
        },
        exth,
        kf8,
    })
}

fn check_drm(headers: &PartHeaders, rec: &[u8]) -> std::result::Result<(), MobiError> {
    let drm_offset = if u32(rec, 20) >= 156 {
        u32(rec, 168)
    } else {
        0xFFFF_FFFF
    };
    if headers.encryption != 0 || drm_offset != 0xFFFF_FFFF {
        return Err(MobiError::DrmProtected);
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// Decompressors (PalmDOC & HUFF/CDIC + trailing entries)
// ---------------------------------------------------------------------------

fn get_var_len(a: &[u8], i: usize) -> (usize, usize) {
    let mut value = 0usize;
    let mut length = 0usize;
    let mut pos = i;
    while length < 4 && pos < a.len() {
        let byte = a[pos] as usize;
        value = (value << 7) | (byte & 0x7F);
        length += 1;
        pos += 1;
        if (byte & 0x80) != 0 {
            break;
        }
    }
    (value, length)
}

fn get_var_len_from_end(a: &[u8]) -> usize {
    let mut value = 0usize;
    let start = a.len().saturating_sub(4);
    for &byte in &a[start..] {
        if (byte & 0x80) != 0 {
            value = 0;
        }
        value = (value << 7) | ((byte & 0x7F) as usize);
    }
    value
}

fn remove_trailing(mut arr: Vec<u8>, trailing_flags: u32) -> Vec<u8> {
    let multibyte = (trailing_flags & 1) != 0;
    let num_entries = (trailing_flags >> 1).count_ones();
    for _ in 0..num_entries {
        if arr.is_empty() {
            break;
        }
        let len = get_var_len_from_end(&arr);
        if len > 0 {
            if len >= arr.len() {
                arr.clear();
            } else {
                arr.truncate(arr.len() - len);
            }
        }
    }
    if multibyte && !arr.is_empty() {
        let n = ((arr[arr.len() - 1] & 0x03) as usize) + 1;
        if n >= arr.len() {
            arr.clear();
        } else {
            arr.truncate(arr.len() - n);
        }
    }
    arr
}

fn decompress_palmdoc(src: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(src.len() * 2 + 16);
    let mut i = 0usize;
    while i < src.len() {
        let b = src[i];
        if b == 0 {
            out.push(0);
        } else if b <= 8 {
            let end = (i + (b as usize) + 1).min(src.len());
            out.extend_from_slice(&src[i + 1..end]);
            i += b as usize;
        } else if b <= 0x7F {
            out.push(b);
        } else if b <= 0xBF {
            let next = src.get(i + 1).copied().unwrap_or(0);
            let pair = ((b as usize) << 8) | (next as usize);
            let distance = (pair & 0x3FFF) >> 3;
            let length = (pair & 7) + 3;
            for _ in 0..length {
                let byte = if distance >= 1 && distance <= out.len() {
                    out[out.len() - distance]
                } else {
                    0
                };
                out.push(byte);
            }
            i += 1;
        } else {
            out.push(b' ');
            out.push(b ^ 0x80);
        }
        i += 1;
    }
    out
}

#[derive(Clone)]
struct DictEntry {
    bytes: Vec<u8>,
    decompressed: bool,
}

struct HuffCdic {
    table1: Vec<[u32; 3]>,
    table2: Vec<[u32; 2]>,
    dictionary: Vec<DictEntry>,
}

impl HuffCdic {
    fn build(reader: &mut PdbReader, headers: &PartHeaders, start: usize) -> Result<Self> {
        let huff = reader.record(start + headers.huffcdic)?;
        if !magic_at(&huff, 0, b"HUFF") {
            return Err(anyhow!("Invalid HUFF record"));
        }
        let offset1 = u32(&huff, 8) as usize;
        let offset2 = u32(&huff, 12) as usize;
        let mut table1 = Vec::with_capacity(256);
        for i in 0..256 {
            let x = u32(&huff, offset1 + i * 4);
            table1.push([x & 0x80, x & 0x1F, x >> 8]);
        }
        let mut table2 = vec![[0u32; 2]; 33];
        for i in 1..=32 {
            let o = offset2 + (i - 1) * 8;
            table2[i][0] = u32(&huff, o);
            table2[i][1] = u32(&huff, o + 4);
        }
        let mut dictionary = Vec::new();
        for i in 1..headers.num_huffcdic {
            let record = reader.record(start + headers.huffcdic + i)?;
            if !magic_at(&record, 0, b"CDIC") {
                return Err(anyhow!("Invalid CDIC record"));
            }
            let length = u32(&record, 4) as usize;
            let num_entries = u32(&record, 8) as usize;
            let code_length = (u32(&record, 12) as usize).min(30);
            let remaining = num_entries.saturating_sub(dictionary.len());
            let n = (1usize << code_length).min(remaining);
            let buffer = if length <= record.len() {
                &record[length..]
            } else {
                &[]
            };
            for j in 0..n {
                if j * 2 + 1 >= buffer.len() {
                    break;
                }
                let entry_offset = u16(buffer, j * 2) as usize;
                if entry_offset + 1 >= buffer.len() {
                    break;
                }
                let x = u16(buffer, entry_offset);
                let entry_length = (x & 0x7FFF) as usize;
                let decompressed = (x & 0x8000) != 0;
                let vs = entry_offset + 2;
                let ve = vs.saturating_add(entry_length).min(buffer.len());
                let val = if vs <= ve {
                    buffer[vs..ve].to_vec()
                } else {
                    Vec::new()
                };
                dictionary.push(DictEntry {
                    bytes: val,
                    decompressed,
                });
            }
        }
        Ok(Self {
            table1,
            table2,
            dictionary,
        })
    }

    fn read32_bits(a: &[u8], from: usize) -> u32 {
        let start_byte = from >> 3;
        let end = from + 32;
        let end_byte = end >> 3;
        let mut bits = 0u64;
        for i in start_byte..=end_byte {
            bits = (bits << 8) | (u8_at(a, i) as u64);
        }
        ((bits >> (8 - (end & 7))) & 0xFFFF_FFFF) as u32
    }

    fn decompress(&mut self, src: &[u8], depth: usize) -> Vec<u8> {
        if depth > 64 {
            return Vec::new();
        }
        let mut out = Vec::with_capacity(src.len() * 2 + 16);
        let bit_length = src.len() * 8;
        let mut i = 0usize;
        while i < bit_length {
            let bits = Self::read32_bits(src, i);
            let entry = self.table1[(bits >> 24) as usize];
            let mut code_length = entry[1] as usize;
            let value = if entry[0] == 0 {
                while (1..=32).contains(&code_length)
                    && (bits >> (32 - code_length)) < self.table2[code_length][0]
                {
                    code_length += 1;
                }
                if !(1..=32).contains(&code_length) {
                    break;
                }
                self.table2[code_length][1]
            } else {
                if code_length == 0 {
                    break;
                }
                entry[2]
            };
            i += code_length;
            if i > bit_length {
                break;
            }
            let shifted = bits >> (32 - code_length);
            let Some(code_u32) = value.checked_sub(shifted) else {
                break;
            };
            let code = code_u32 as usize;
            if code >= self.dictionary.len() {
                break;
            }
            if !self.dictionary[code].decompressed {
                let raw = self.dictionary[code].bytes.clone();
                let dec = self.decompress(&raw, depth + 1);
                self.dictionary[code].bytes = dec;
                self.dictionary[code].decompressed = true;
            }
            out.extend_from_slice(&self.dictionary[code].bytes);
        }
        out
    }
}

struct TextContext<'a> {
    reader: &'a mut PdbReader,
    start: usize,
    compression: u16,
    trailing_flags: u32,
    huff: Option<HuffCdic>,
}

impl<'a> TextContext<'a> {
    fn new(reader: &'a mut PdbReader, headers: &PartHeaders, start: usize) -> Result<Self> {
        let huff = if headers.compression == 17480 {
            Some(HuffCdic::build(reader, headers, start)?)
        } else {
            None
        };
        Ok(Self {
            reader,
            start,
            compression: headers.compression,
            trailing_flags: headers.trailing_flags,
            huff,
        })
    }

    fn load_record(&mut self, index: usize) -> Result<Vec<u8>> {
        self.reader.record(self.start + index)
    }

    fn load_text(&mut self, index: usize) -> Result<Vec<u8>> {
        let raw = self.load_record(index + 1)?;
        let stripped = remove_trailing(raw, self.trailing_flags);
        match self.compression {
            1 => Ok(stripped),
            2 => Ok(decompress_palmdoc(&stripped)),
            17480 => Ok(self
                .huff
                .as_mut()
                .map(|h| h.decompress(&stripped, 0))
                .unwrap_or_default()),
            c => Err(anyhow!("Unknown MOBI compression type: {c}")),
        }
    }
}

// ---------------------------------------------------------------------------
// INDX / TAGX / CNCX & KF8 assembly
// ---------------------------------------------------------------------------

struct IndexEntry {
    name: String,
    tags: HashMap<usize, Vec<usize>>,
}

struct IndexData {
    table: Vec<IndexEntry>,
    cncx: HashMap<usize, String>,
}

struct TagVal {
    tag: usize,
    value_count: Option<usize>,
    value_bytes: Option<usize>,
    num_values: usize,
}

fn get_index_data(ctx: &mut TextContext<'_>, indx_index: usize) -> Result<IndexData> {
    let indx_record = ctx.load_record(indx_index)?;
    if !magic_at(&indx_record, 0, b"INDX") {
        return Err(anyhow!("Invalid INDX record"));
    }
    let enc = MobiEncoding::from_code(u32(&indx_record, 28));
    let header_length = u32(&indx_record, 4) as usize;
    let tagx_buffer = if header_length <= indx_record.len() {
        &indx_record[header_length..]
    } else {
        &[]
    };
    if !magic_at(tagx_buffer, 0, b"TAGX") {
        return Err(anyhow!("Invalid TAGX section"));
    }
    let tagx_length = u32(tagx_buffer, 4) as usize;
    let num_control_bytes = u32(tagx_buffer, 8) as usize;
    let num_tags = tagx_length.saturating_sub(12) / 4;
    let mut tag_words = Vec::with_capacity(num_tags);
    for i in 0..num_tags {
        tag_words.push([
            u8_at(tagx_buffer, 12 + i * 4) as usize,
            u8_at(tagx_buffer, 13 + i * 4) as usize,
            u8_at(tagx_buffer, 14 + i * 4) as usize,
            u8_at(tagx_buffer, 15 + i * 4) as usize,
        ]);
    }

    let num_indx_records = u32(&indx_record, 24) as usize;
    let num_cncx = u32(&indx_record, 52) as usize;

    let mut cncx = HashMap::new();
    let mut cncx_offset = 0usize;
    for i in 0..num_cncx {
        let record = ctx.load_record(indx_index + num_indx_records + i + 1)?;
        let mut pos = 0usize;
        while pos < record.len() {
            let idx = pos;
            let (value, length) = get_var_len(&record, pos);
            if length == 0 {
                break;
            }
            pos += length;
            let end = pos.saturating_add(value).min(record.len());
            cncx.insert(cncx_offset + idx, enc.decode(&record[pos..end]));
            pos = end;
        }
        cncx_offset += 0x10000;
    }

    let mut table = Vec::new();
    for i in 0..num_indx_records {
        let record = ctx.load_record(indx_index + 1 + i)?;
        if !magic_at(&record, 0, b"INDX") {
            return Err(anyhow!("Invalid INDX entry record"));
        }
        let entry_count = u32(&record, 24) as usize;
        let idxt = u32(&record, 20) as usize;
        for j in 0..entry_count {
            let offset = u16(&record, idxt + 4 + 2 * j) as usize;
            let name_len = u8_at(&record, offset) as usize;
            let name = enc.decode_slice(&record, offset + 1, name_len);
            let start_pos = offset + 1 + name_len;
            let mut control_byte_index = 0usize;
            let mut pos = start_pos + num_control_bytes;

            let mut tags = Vec::with_capacity(tag_words.len());
            for &[tag, num_values, mask, end] in &tag_words {
                if (end & 1) != 0 {
                    control_byte_index += 1;
                    continue;
                }
                let value = (u8_at(&record, start_pos + control_byte_index) as usize) & mask;
                if value == mask {
                    if mask.count_ones() > 1 {
                        let (v, l) = get_var_len(&record, pos);
                        tags.push(TagVal {
                            tag,
                            value_count: None,
                            value_bytes: Some(v),
                            num_values,
                        });
                        pos += l;
                    } else {
                        tags.push(TagVal {
                            tag,
                            value_count: Some(1),
                            value_bytes: None,
                            num_values,
                        });
                    }
                } else {
                    let shift = if mask == 0 { 0 } else { mask.trailing_zeros() };
                    tags.push(TagVal {
                        tag,
                        value_count: Some(value >> shift),
                        value_bytes: None,
                        num_values,
                    });
                }
            }

            let mut tag_map = HashMap::with_capacity(tags.len());
            for t in tags {
                let mut values = Vec::new();
                if let Some(vc) = t.value_count {
                    for _ in 0..(vc * t.num_values) {
                        let (v, l) = get_var_len(&record, pos);
                        if l == 0 {
                            break;
                        }
                        values.push(v);
                        pos += l;
                    }
                } else {
                    let target = t.value_bytes.unwrap_or(0);
                    let mut count = 0usize;
                    while count < target {
                        let (v, l) = get_var_len(&record, pos);
                        if l == 0 {
                            break;
                        }
                        values.push(v);
                        pos += l;
                        count += l;
                    }
                }
                tag_map.insert(t.tag, values);
            }
            table.push(IndexEntry { name, tags: tag_map });
        }
    }

    Ok(IndexData { table, cncx })
}

struct Skel {
    num_frag: usize,
    offset: usize,
    length: usize,
}

struct Frag {
    insert_offset: usize,
    offset: usize,
    length: usize,
}

fn kf8_sections(reader: &mut PdbReader, headers: &PartHeaders, start: usize) -> Result<Vec<String>> {
    let kf8 = headers
        .kf8
        .as_ref()
        .ok_or_else(|| anyhow!("Missing KF8 header"))?;
    let mut ctx = TextContext::new(reader, headers, start)?;

    let full_raw_length: Option<usize> = (|| -> Option<usize> {
        let fdst = ctx.load_record(kf8.fdst).ok()?;
        if !magic_at(&fdst, 0, b"FDST") {
            return None;
        }
        let n = u32(&fdst, 8) as usize;
        if (1..=65535).contains(&n) {
            Some(u32(&fdst, 12 + (n - 1) * 8 + 4) as usize)
        } else {
            None
        }
    })();

    let skel_data = get_index_data(&mut ctx, kf8.skel)?;
    let skel_table: Vec<Skel> = skel_data
        .table
        .into_iter()
        .map(|e| Skel {
            num_frag: e.tags.get(&1).and_then(|v| v.first()).copied().unwrap_or(0),
            offset: e.tags.get(&6).and_then(|v| v.first()).copied().unwrap_or(0),
            length: e.tags.get(&6).and_then(|v| v.get(1)).copied().unwrap_or(0),
        })
        .collect();

    let frag_data = get_index_data(&mut ctx, kf8.frag)?;
    let frag_table: Vec<Frag> = frag_data
        .table
        .into_iter()
        .map(|e| Frag {
            insert_offset: e.name.parse::<usize>().unwrap_or(0),
            offset: e.tags.get(&6).and_then(|v| v.first()).copied().unwrap_or(0),
            length: e.tags.get(&6).and_then(|v| v.get(1)).copied().unwrap_or(0),
        })
        .collect();

    let mut raw_head: Vec<u8> = Vec::new();
    let mut raw_tail: Vec<u8> = Vec::new();
    let mut last_head: isize = -1;
    let mut last_tail: isize = -1;
    let num_text = headers.num_text_records;

    let mut load_raw = |from: usize, to: usize| -> Result<Vec<u8>> {
        if to < from {
            return Err(anyhow!("bad text range {from}..{to}"));
        }
        let dist_head = (to as isize) - (raw_head.len() as isize);
        let dist_end = full_raw_length
            .map(|full| (full as isize - raw_tail.len() as isize) - (from as isize))
            .unwrap_or(isize::MAX);
        if dist_head < 0 || dist_head < dist_end {
            while raw_head.len() < to {
                last_head += 1;
                if last_head < 0 || (last_head as usize) >= num_text {
                    return Err(anyhow!("text records exhausted"));
                }
                raw_head.extend_from_slice(&ctx.load_text(last_head as usize)?);
            }
            let s = from.min(raw_head.len());
            let e = to.min(raw_head.len());
            return Ok(raw_head[s..e].to_vec());
        }
        let full = full_raw_length.ok_or_else(|| anyhow!("no FDST"))?;
        while full.saturating_sub(raw_tail.len()) > from {
            last_tail += 1;
            let idx = (num_text as isize) - 1 - last_tail;
            if idx < 0 || (idx as usize) >= num_text {
                return Err(anyhow!("text records exhausted"));
            }
            let mut chunk = ctx.load_text(idx as usize)?;
            chunk.extend_from_slice(&raw_tail);
            raw_tail = chunk;
        }
        let tail_start = full.saturating_sub(raw_tail.len());
        let s = from.saturating_sub(tail_start).min(raw_tail.len());
        let e = to.saturating_sub(tail_start).min(raw_tail.len());
        Ok(raw_tail[s..e].to_vec())
    };

    let mut out = Vec::with_capacity(skel_table.len());
    let mut frag_start = 0usize;
    for skel in skel_table {
        let frag_end = frag_start.saturating_add(skel.num_frag);
        let frags = if frag_start <= frag_table.len() {
            &frag_table[frag_start..frag_end.min(frag_table.len())]
        } else {
            &[]
        };
        frag_start = frag_end;
        if frags.is_empty() {
            continue;
        }
        let total_frag_len: usize = frags.iter().map(|f| f.length).sum();
        let length = skel.length.saturating_add(total_frag_len);
        let raw = load_raw(skel.offset, skel.offset.saturating_add(length))?;
        let mut skeleton = raw[..skel.length.min(raw.len())].to_vec();
        for frag in frags {
            let ins = frag
                .insert_offset
                .saturating_sub(skel.offset)
                .min(skeleton.len());
            let rel = skel.length.saturating_add(frag.offset);
            let from = rel.min(raw.len());
            let to = rel.saturating_add(frag.length).min(raw.len());
            let mut next = Vec::with_capacity(skeleton.len() + (to - from));
            next.extend_from_slice(&skeleton[..ins]);
            next.extend_from_slice(&raw[from..to]);
            next.extend_from_slice(&skeleton[ins..]);
            skeleton = next;
        }
        out.push(headers.encoding.decode(&skeleton));
    }
    Ok(out)
}

/// Returns the byte offsets of every pagebreak marker in `all`, always starting
/// with 0 so consecutive entries delimit sections.
fn pagebreak_starts(all: &[u8]) -> Vec<usize> {
    let mut starts = vec![0usize];
    for m in PAGEBREAK_BYTES_RE.find_iter(all) {
        starts.push(m.start());
    }
    starts
}

fn mobi6_sections(reader: &mut PdbReader, headers: &PartHeaders, start: usize) -> Result<Vec<String>> {
    let mut ctx = TextContext::new(reader, headers, start)?;
    let mut all = Vec::new();
    for i in 0..headers.num_text_records {
        all.extend_from_slice(&ctx.load_text(i)?);
    }
    if all.is_empty() {
        return Ok(Vec::new());
    }
    let starts = pagebreak_starts(&all);
    let mut out = Vec::with_capacity(starts.len());
    for k in 0..starts.len() {
        let from = starts[k].min(all.len());
        let to = if k + 1 < starts.len() {
            starts[k + 1]
        } else {
            all.len()
        }
        .min(all.len());
        if to <= from {
            continue;
        }
        let html = headers.encoding.decode(&all[from..to]);
        let cleaned = PAGEBREAK_RE.replace_all(&html, "").into_owned();
        out.push(cleaned);
    }
    Ok(out)
}

fn unescape_entities(s: &str) -> String {
    if !s.contains('&') {
        return s.to_string();
    }
    ENTITY_RE
        .replace_all(s, |caps: &regex::Captures<'_>| {
            let body = &caps[1];
            let ch = if let Some(hex) = body.strip_prefix("#x").or_else(|| body.strip_prefix("#X")) {
                u32::from_str_radix(hex, 16).ok().and_then(char::from_u32)
            } else if let Some(dec) = body.strip_prefix('#') {
                dec.parse::<u32>().ok().and_then(char::from_u32)
            } else {
                match body.to_ascii_lowercase().as_str() {
                    "amp" => Some('&'),
                    "lt" => Some('<'),
                    "gt" => Some('>'),
                    "quot" => Some('"'),
                    "apos" => Some('\''),
                    "nbsp" => Some(' '),
                    _ => None,
                }
            };
            ch.map(|c| c.to_string())
                .unwrap_or_else(|| caps[0].to_string())
        })
        .into_owned()
}

fn looks_like_image(data: &[u8]) -> bool {
    data.starts_with(&[0xFF, 0xD8])
        || data.starts_with(&[0x89, b'P', b'N', b'G'])
        || (data.len() > 12 && &data[0..4] == b"RIFF" && &data[8..12] == b"WEBP")
        || data.starts_with(b"GIF87a")
        || data.starts_with(b"GIF89a")
}

fn extract_cover(reader: &mut PdbReader, headers: &PartHeaders, start: usize) -> Option<Vec<u8>> {
    let res_start = headers.resource_start;
    if res_start == 0 || res_start == 0xFFFF_FFFF {
        return None;
    }
    let exth = headers.exth.as_ref()?;
    for ty in [201u32, 202u32] {
        if let Some(off) = exth.uint(ty) {
            if off != 0xFFFF_FFFF {
                let rec_idx = start + res_start + (off as usize);
                if let Ok(bytes) = reader.record(rec_idx) {
                    if looks_like_image(&bytes) {
                        return Some(bytes);
                    }
                }
            }
        }
    }
    None
}

fn title_of(headers: &PartHeaders) -> String {
    let from_exth = headers
        .exth
        .as_ref()
        .and_then(|e| e.text(503))
        .map(|s| unescape_entities(s).trim().to_string())
        .filter(|s| !s.is_empty());
    from_exth.unwrap_or_else(|| {
        let raw = headers.encoding.decode(&headers.title_bytes);
        unescape_entities(&raw).trim().to_string()
    })
}

fn author_of(headers: &PartHeaders) -> String {
    let Some(exth) = headers.exth.as_ref() else {
        return String::new();
    };
    exth.texts(100)
        .iter()
        .map(|s| unescape_entities(s).trim().to_string())
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join(", ")
}

fn language_of(headers: &PartHeaders) -> String {
    headers
        .exth
        .as_ref()
        .and_then(|e| e.text(524))
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "zh".to_string())
}

/// Read only the header and image records when browsing the shelf.
pub fn read_cover(path: &Path) -> Option<Vec<u8>> {
    let mut reader = PdbReader::open(path).ok()?;
    let header = parse_headers(&reader.record(0).ok()?).ok()?;
    extract_cover(&mut reader, &header, 0).or_else(|| {
        let boundary = header.boundary()?;
        let kf8 = parse_headers(&reader.record(boundary).ok()?).ok()?;
        extract_cover(&mut reader, &kf8, boundary)
    })
}

/// Parses a MOBI / AZW / AZW3 file into cleaned chapters and optional cover image.
pub fn parse_mobi(path: &Path) -> std::result::Result<ParsedMobi, MobiError> {
    parse_reader(PdbReader::open(path)?, path)
}

pub fn parse_bytes(bytes: impl AsRef<[u8]> + Send + 'static, path: &Path) -> std::result::Result<ParsedMobi, MobiError> {
    let len = bytes.as_ref().len() as u64;
    parse_reader(PdbReader::new(Box::new(std::io::Cursor::new(bytes)), len)?, path)
}

fn parse_reader(mut reader: PdbReader, path: &Path) -> std::result::Result<ParsedMobi, MobiError> {
    let rec0 = reader
        .record(0)
        .map_err(|e| MobiError::ParseFailed(e.to_string()))?;
    if !magic_at(&rec0, 16, b"MOBI") {
        return Err(MobiError::NotMobi);
    }
    let rec0_headers = parse_headers(&rec0).map_err(|e| MobiError::ParseFailed(e.to_string()))?;
    check_drm(&rec0_headers, &rec0)?;

    let mut headers = rec0_headers;
    let mut start = 0usize;
    let mut is_kf8 = headers.version >= 8;

    // Hybrid file: MOBI7 followed by KF8 at EXTH 121 boundary.
    let mut rec0_fallback: Option<PartHeaders> = None;
    if !is_kf8 {
        if let Some(boundary) = headers.boundary() {
            if boundary < reader.num_records {
                if let Ok(rec_b) = reader.record(boundary) {
                    if let Ok(h) = parse_headers(&rec_b) {
                        if check_drm(&h, &rec_b).is_ok() {
                            rec0_fallback = Some(headers);
                            headers = h;
                            start = boundary;
                            is_kf8 = headers.version >= 8;
                        }
                    }
                }
            }
        }
    }

    let title = {
        let t = title_of(&headers);
        if !t.is_empty() {
            t
        } else if let Some(ref fb) = rec0_fallback {
            let t2 = title_of(fb);
            if !t2.is_empty() {
                t2
            } else {
                path.file_stem()
                    .map(|s| s.to_string_lossy().to_string())
                    .unwrap_or_default()
            }
        } else {
            path.file_stem()
                .map(|s| s.to_string_lossy().to_string())
                .unwrap_or_default()
        }
    };

    let author = {
        let a = author_of(&headers);
        if !a.is_empty() {
            a
        } else if let Some(ref fb) = rec0_fallback {
            author_of(fb)
        } else {
            String::new()
        }
    };

    let language = language_of(&headers);

    let cover = extract_cover(&mut reader, &headers, start).or_else(|| {
        rec0_fallback
            .as_ref()
            .and_then(|fb| extract_cover(&mut reader, fb, 0))
    });

    let raws = if is_kf8 {
        kf8_sections(&mut reader, &headers, start)
            .ok()
            .filter(|v| !v.is_empty())
            .or_else(|| {
                mobi6_sections(&mut reader, &headers, start)
                    .ok()
                    .filter(|v| !v.is_empty())
            })
            .or_else(|| {
                rec0_fallback
                    .as_ref()
                    .and_then(|fb| mobi6_sections(&mut reader, fb, 0).ok())
                    .filter(|v| !v.is_empty())
            })
            .unwrap_or_default()
    } else {
        mobi6_sections(&mut reader, &headers, 0).unwrap_or_default()
    };

    if raws.is_empty() {
        return Err(MobiError::ParseFailed("no readable text sections".into()));
    }

    let mut chapters = Vec::new();
    for (idx, html) in raws.iter().enumerate() {
        let fallback_title = if idx == 0 {
            Some(title.as_str())
        } else {
            None
        };
        if let Some(mut ch) = html_to_chapter(html, fallback_title) {
            if ch.title.is_none() {
                ch.title = Some(if idx == 0 {
                    title.clone()
                } else {
                    format!("第 {} 章", chapters.len() + 1)
                });
            }
            chapters.push(ch);
        }
    }

    if chapters.is_empty() {
        return Err(MobiError::ParseFailed("no readable chapters after cleaning".into()));
    }

    Ok(ParsedMobi {
        title,
        author,
        language,
        cover,
        chapters,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn palmdoc_decompresses_literals_and_backrefs() {
        // Literal 3 bytes 'abc', then backref distance=3 length=3 -> 'abcabc'
        // backref pair: distance=3 (3<<3=24=0x18), length=3 (len-3=0) => 0x8018
        let compressed = [3u8, b'a', b'b', b'c', 0x80, 0x18];
        let out = decompress_palmdoc(&compressed);
        assert_eq!(out, b"abcabc");
    }

    #[test]
    fn detects_drm_protected_header() {
        let mut rec = vec![0u8; 256];
        rec[16..20].copy_from_slice(b"MOBI");
        // mobi length = 232
        rec[20..24].copy_from_slice(&232u32.to_be_bytes());
        // encryption = 2 (Mobipocket DRM)
        rec[12..14].copy_from_slice(&2u16.to_be_bytes());
        let h = parse_headers(&rec).unwrap();
        assert!(matches!(check_drm(&h, &rec), Err(MobiError::DrmProtected)));
    }

    #[test]
    fn parses_synthetic_mobi6_with_cover() {
        // Build a minimal valid PalmDB + MOBI6 + EXTH + 1 text record + 1 PNG cover record
        let html = b"<html><body><h1>First Chapter</h1><p>Hello MOBI world with enough content to pass length check.</p></body></html>";
        let mut png = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
        png.extend_from_slice(&[0u8; 16]);

        // Record 0: MOBI header + EXTH
        let mut rec0 = vec![0u8; 16 + 232];
        rec0[0..2].copy_from_slice(&1u16.to_be_bytes()); // compression = 1 (none)
        rec0[8..10].copy_from_slice(&1u16.to_be_bytes()); // num_text_records = 1
        rec0[16..20].copy_from_slice(b"MOBI");
        rec0[20..24].copy_from_slice(&232u32.to_be_bytes());
        rec0[28..32].copy_from_slice(&65001u32.to_be_bytes()); // UTF-8
        rec0[36..40].copy_from_slice(&6u32.to_be_bytes()); // version 6
        rec0[108..112].copy_from_slice(&2u32.to_be_bytes()); // resourceStart = 2
        rec0[128..132].copy_from_slice(&0x40u32.to_be_bytes()); // EXTH flag
        rec0[168..172].copy_from_slice(&0xFFFF_FFFFu32.to_be_bytes()); // no DRM

        // EXTH with title(503), author(100), cover_offset(201=0)
        let title_b = b"Test MOBI";
        let author_b = b"Alice";
        let mut exth = Vec::new();
        exth.extend_from_slice(b"EXTH");
        exth.extend_from_slice(&0u32.to_be_bytes()); // len placeholder
        exth.extend_from_slice(&3u32.to_be_bytes()); // count = 3
        // 503
        exth.extend_from_slice(&503u32.to_be_bytes());
        exth.extend_from_slice(&((8 + title_b.len()) as u32).to_be_bytes());
        exth.extend_from_slice(title_b);
        // 100
        exth.extend_from_slice(&100u32.to_be_bytes());
        exth.extend_from_slice(&((8 + author_b.len()) as u32).to_be_bytes());
        exth.extend_from_slice(author_b);
        // 201 = 0
        exth.extend_from_slice(&201u32.to_be_bytes());
        exth.extend_from_slice(&12u32.to_be_bytes());
        exth.extend_from_slice(&0u32.to_be_bytes());
        let exth_len = exth.len() as u32;
        exth[4..8].copy_from_slice(&exth_len.to_be_bytes());
        rec0.extend_from_slice(&exth);

        let num_records = 3usize;
        let rec_table_end = 78 + num_records * 8;
        let off0 = rec_table_end;
        let off1 = off0 + rec0.len();
        let off2 = off1 + html.len();

        let mut pdb = vec![0u8; 78];
        pdb[76..78].copy_from_slice(&(num_records as u16).to_be_bytes());
        for off in [off0, off1, off2] {
            pdb.extend_from_slice(&(off as u32).to_be_bytes());
            pdb.extend_from_slice(&[0u8; 4]);
        }
        pdb.extend_from_slice(&rec0);
        pdb.extend_from_slice(html);
        pdb.extend_from_slice(&png);

        let dir = std::env::temp_dir().join(format!(
            "{}_mobi_test",
            crate::APP_NAME.to_lowercase()
        ));
        let _ = std::fs::create_dir_all(&dir);
        let path = dir.join("sample.mobi");
        std::fs::write(&path, &pdb).unwrap();

        let parsed = parse_mobi(&path).unwrap();
        assert_eq!(read_cover(&path), parsed.cover);
        assert_eq!(parsed.title, "Test MOBI");
        assert_eq!(parsed.author, "Alice");
        assert_eq!(parsed.chapters.len(), 1);
        assert_eq!(parsed.chapters[0].title.as_deref(), Some("First Chapter"));
        assert!(parsed.cover.as_ref().unwrap().starts_with(&[0x89, b'P', b'N', b'G']));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn pagebreak_offsets_are_byte_offsets_for_non_ascii_text() {
        // Non-ASCII bytes used to inflate a `b as char` view, pushing offsets
        // past the end of the raw buffer and panicking on `&all[from..to]`.
        let mut data = "café — “引号” ".as_bytes().to_vec();
        let first_tag = data.len();
        data.extend_from_slice(b"<mbp:pagebreak/>");
        data.extend_from_slice("尾巴".as_bytes());
        let second_tag = data.len();
        data.extend_from_slice(b"<mbp:pagebreak/>");
        data.extend_from_slice("end".as_bytes());

        let starts = pagebreak_starts(&data);
        assert_eq!(starts, vec![0, first_tag, second_tag]);
        assert!(starts.iter().all(|&s| s <= data.len()));

        let sections: Vec<&[u8]> = starts
            .iter()
            .enumerate()
            .map(|(k, &from)| {
                let to = starts.get(k + 1).copied().unwrap_or(data.len());
                &data[from..to]
            })
            .collect();
        assert_eq!(sections.len(), 3);
        assert!(sections[1].starts_with(b"<mbp:pagebreak/>"));
    }
}

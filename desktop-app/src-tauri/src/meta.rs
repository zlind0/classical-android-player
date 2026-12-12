use lofty::file::{AudioFile, TaggedFileExt};
use lofty::prelude::Accessor;
use lofty::tag::ItemKey;
use std::io::Read;
use std::path::Path;

#[derive(Debug, Default, Clone)]
pub struct AudioMeta {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub album_artist: Option<String>,
    pub genre: Option<String>,
    pub year: i64,
    pub track_no: i64,
    pub disc_no: i64,
    pub duration_sec: i64,
    pub duration_ms: i64,
    pub picture: Option<(String, Vec<u8>)>,
}

fn clean(value: Option<std::borrow::Cow<'_, str>>) -> Option<String> {
    value
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
}

fn sniff_image_mime(data: &[u8]) -> &'static str {
    if data.starts_with(&[0x89, b'P', b'N', b'G']) {
        "image/png"
    } else if data.starts_with(&[0xff, 0xd8]) {
        "image/jpeg"
    } else if data.len() > 12 && &data[0..4] == b"RIFF" && &data[8..12] == b"WEBP" {
        "image/webp"
    } else {
        "image/jpeg"
    }
}

/// Reads ID3 / Vorbis / MP4 tags. Returns `None` when the file is not readable
/// as audio by lofty (e.g. most video containers).
pub fn read_audio(path: &Path) -> Option<AudioMeta> {
    let tagged = lofty::read_from_path(path).ok()?;
    let dur = tagged.properties().duration();
    let duration_sec = dur.as_secs() as i64;
    let duration_ms = dur.as_millis() as i64;

    let mut meta = AudioMeta {
        duration_sec,
        duration_ms,
        ..Default::default()
    };
    let tag = tagged.primary_tag().or_else(|| tagged.first_tag());
    if let Some(tag) = tag {
        meta.title = clean(tag.title());
        meta.artist = clean(tag.artist());
        meta.album = clean(tag.album());
        meta.album_artist = clean(
            tag.get_string(ItemKey::AlbumArtist)
                .map(|s| s.to_string().into()),
        );
        meta.genre = clean(tag.genre());
        meta.year = tag
            .get_string(ItemKey::Year)
            .and_then(|value| value.trim().parse::<i64>().ok())
            .unwrap_or(0);
        meta.track_no = tag.track().map(|t| t as i64).unwrap_or(0);
        meta.disc_no = tag.disk().map(|d| d as i64).unwrap_or(0);
        if let Some(picture) = tag.pictures().first() {
            let data = picture.data();
            if !data.is_empty() && data.len() <= 12 * 1024 * 1024 {
                meta.picture = Some((sniff_image_mime(data).to_string(), data.to_vec()));
            }
        }
    }
    Some(meta)
}

#[derive(Debug, Default, Clone)]
pub struct BookMeta {
    pub title: Option<String>,
    pub author: Option<String>,
    pub cover: Option<(String, Vec<u8>)>,
}

fn decode_entities(input: &str) -> String {
    input
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
}

fn tag_text(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}");
    let start = xml.find(&open)?;
    let after_open = xml[start..].find('>')? + start + 1;
    let close = format!("</{tag}>");
    let end = xml[after_open..].find(&close)? + after_open;
    let text = decode_entities(xml[after_open..end].trim());
    if text.is_empty() {
        None
    } else {
        Some(text)
    }
}

fn elements(xml: &str) -> impl Iterator<Item = quick_xml::events::BytesStart<'_>> {
    use quick_xml::events::Event;
    let mut reader = quick_xml::Reader::from_str(xml);
    std::iter::from_fn(move || loop {
        match reader.read_event() {
            Ok(Event::Start(tag) | Event::Empty(tag)) => return Some(tag),
            Err(_) | Ok(Event::Eof) => return None,
            _ => {}
        }
    })
}

fn attr(tag: &quick_xml::events::BytesStart<'_>, key: &str) -> Option<String> {
    let value = tag.try_get_attribute(key).ok()??;
    Some(decode_entities(&value.value))
}

fn entry_path(base: &str, href: &str) -> Option<String> {
    let href = href.split(['?', '#']).next()?;
    let decoded = percent_encoding::percent_decode_str(href)
        .decode_utf8()
        .ok()?;
    let mut parts = Vec::new();
    if !decoded.starts_with('/') {
        parts.extend(base.split('/'));
        parts.pop();
    }
    for part in decoded.split('/') {
        match part {
            "" | "." => continue,
            ".." => {
                parts.pop()?;
            }
            _ => parts.push(part),
        }
    }
    Some(parts.join("/"))
}

pub fn book_image(data: Vec<u8>) -> Option<(String, Vec<u8>)> {
    let format = image::guess_format(&data).ok()?;
    Some((format.to_mime_type().to_string(), data))
}

fn read_zip_entry(
    archive: &mut zip::ZipArchive<impl Read + std::io::Seek>,
    name: &str,
) -> Option<Vec<u8>> {
    let mut file = archive.by_name(name).ok()?;
    if file.size() > 12 * 1024 * 1024 {
        return None;
    }
    let mut buf = Vec::new();
    file.read_to_end(&mut buf).ok()?;
    Some(buf)
}

/// Minimal EPUB parser: title, author and cover image from the OPF package.
pub fn read_epub(path: &Path) -> BookMeta {
    std::fs::File::open(path)
        .map(read_epub_source)
        .unwrap_or_default()
}

pub fn read_epub_source(file: impl Read + std::io::Seek) -> BookMeta {
    let mut meta = BookMeta::default();
    let mut archive = match zip::ZipArchive::new(file) {
        Ok(a) => a,
        Err(_) => return meta,
    };

    let container = match read_zip_entry(&mut archive, "META-INF/container.xml") {
        Some(c) => String::from_utf8_lossy(&c).to_string(),
        None => return meta,
    };
    let opf_path = match elements(&container).find_map(|tag| attr(&tag, "full-path")) {
        Some(p) => p,
        None => return meta,
    };
    let opf = match read_zip_entry(&mut archive, &opf_path) {
        Some(o) => String::from_utf8_lossy(&o).to_string(),
        None => return meta,
    };

    meta.title = tag_text(&opf, "dc:title").or_else(|| tag_text(&opf, "title"));
    meta.author = tag_text(&opf, "dc:creator").or_else(|| tag_text(&opf, "creator"));

    let mut declared = None;
    let mut cover_id = None;
    let mut guide = None;
    let mut first_page = None;
    let mut items = Vec::new();
    for tag in elements(&opf) {
        match tag.local_name().as_ref() {
            "meta" if attr(&tag, "name").as_deref() == Some("cover") => {
                cover_id = attr(&tag, "content");
            }
            "reference" if attr(&tag, "type").as_deref() == Some("cover") => {
                guide = attr(&tag, "href");
            }
            "itemref" if first_page.is_none() => first_page = attr(&tag, "idref"),
            "item" => {
                let Some(href) = attr(&tag, "href") else {
                    continue;
                };
                if attr(&tag, "properties")
                    .is_some_and(|s| s.split_whitespace().any(|p| p == "cover-image"))
                {
                    declared = Some(href.clone());
                }
                items.push((attr(&tag, "id").unwrap_or_default(), href));
            }
            _ => {}
        }
    }
    let legacy = items
        .iter()
        .find(|(id, _)| Some(id) == cover_id.as_ref())
        .map(|(_, href)| href.clone());
    let named = items
        .iter()
        .filter(|(id, href)| {
            id.to_lowercase().contains("cover")
                || href
                    .rsplit('/')
                    .next()
                    .unwrap_or("")
                    .to_lowercase()
                    .starts_with("cover.")
        })
        .map(|(_, href)| href.clone());
    let front = items.iter().find(|(id, _)| Some(id) == first_page.as_ref());
    let candidates = [declared, legacy, guide]
        .into_iter()
        .flatten()
        .chain(named)
        .take(8)
        .map(|href| (href, false))
        .chain(front.map(|(_, href)| (href.clone(), true)));
    meta.cover = candidates.into_iter().find_map(|(href, require_label)| {
        let entry = entry_path(&opf_path, &href)?;
        let data = read_zip_entry(&mut archive, &entry)?;
        if image::guess_format(&data).is_ok() {
            return book_image(data);
        }
        // EPUB 2 guide references often lead to XHTML containing an SVG image.
        let page = std::str::from_utf8(&data).ok()?;
        // Some converted books only identify the cover in the first spine
        // document. Do not mistake an unlabelled illustration for a cover.
        let src = elements(page)
            .filter(|tag| {
                !require_label
                    || attr(tag, "alt").is_some_and(|alt| {
                        alt.trim().eq_ignore_ascii_case("cover") || alt.trim() == "封面"
                    })
            })
            .find_map(|tag| match tag.local_name().as_ref() {
                "img" => attr(&tag, "src"),
                "image" => attr(&tag, "xlink:href").or_else(|| attr(&tag, "href")),
                _ => None,
            })?;
        book_image(read_zip_entry(&mut archive, &entry_path(&entry, &src)?)?)
    });
    meta
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    #[test]
    fn resolves_epub_cover_declarations_and_wrapped_images() {
        for declaration in [
            "<item id='front' href='pages/front.xhtml'/><itemref idref='front'/>",
            "<item properties='cover-image' href='images/a%20b.png'/>",
            "<meta name='cover' content='i'/><item id='i' href='images/a%20b.png'/>",
            "<reference type='cover' href='pages/front.xhtml#start'/>",
        ] {
            let path = std::env::temp_dir().join(format!("{}.epub", uuid::Uuid::new_v4()));
            let mut zip = zip::ZipWriter::new(std::fs::File::create(&path).unwrap());
            let opf =
                format!("<package><item id='cover' href='wrong.xhtml'/>{declaration}</package>");
            let png = b"\x89PNG\r\n\x1a\n";
            for (name, bytes) in [
                (
                    "META-INF/container.xml",
                    b"<rootfile full-path='OPS/book.opf'/>".as_slice(),
                ),
                ("OPS/book.opf", opf.as_bytes()),
                (
                    "OPS/pages/front.xhtml",
                    b"<svg><image alt='cover' xlink:href='../images/a%20b.png'/></svg>",
                ),
                ("OPS/images/a b.png", png),
            ] {
                zip.start_file(name, zip::write::SimpleFileOptions::default())
                    .unwrap();
                zip.write_all(bytes).unwrap();
            }
            drop(zip.finish().unwrap());
            let book = read_epub(&path);
            std::fs::remove_file(path).unwrap();
            assert_eq!(book.cover, Some(("image/png".into(), png.to_vec())));
        }
    }
}

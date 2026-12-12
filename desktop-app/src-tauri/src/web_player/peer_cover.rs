//! Older hosts expose /media/cover and may cache XHTML instead of the JPEG
//! referenced by the cover page. Verify image bytes before serving them.
use super::client;
use crate::meta;
use reqwest::{header, Response, StatusCode};
use std::io::{self, Read, Seek, SeekFrom};
use std::net::SocketAddrV4;
use tokio::sync::Semaphore;

static LOADS: Semaphore = Semaphore::const_new(4);
const LIMIT: usize = 12 * 1024 * 1024;

async fn bounded(mut response: Response, limit: usize) -> Option<Vec<u8>> {
    if !response.status().is_success()
        || response.content_length().is_some_and(|n| n > limit as u64)
    {
        return None;
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.ok()? {
        if bytes.len() + chunk.len() > limit {
            return None;
        }
        bytes.extend_from_slice(&chunk);
    }
    Some(bytes)
}

async fn image(response: Response) -> Option<(String, Vec<u8>)> {
    let bytes = bounded(response, LIMIT).await?;
    if bytes == crate::media::DEFAULT_COVER {
        return None;
    }
    meta::book_image(bytes)
}

pub(super) async fn load(address: SocketAddrV4, path: &str) -> Option<(String, Vec<u8>)> {
    let permit = LOADS.acquire().await.ok()?;
    let base = format!("http://{address}");
    let params = [("path", path)];
    let direct = client()
        .get(format!("{base}/media/book-cover"))
        .query(&params)
        .send()
        .await
        .ok()?;
    if let Some(cover) = image(direct).await {
        return Some(cover);
    }

    // Fast-scan libraries defer metadata extraction until the first request.
    let scan = client()
        .get(format!("{base}/library/ebook/scan"))
        .query(&params)
        .send()
        .await
        .ok()?;
    let has_cover = bounded(scan, 64 * 1024)
        .await
        .and_then(|b| serde_json::from_slice::<serde_json::Value>(&b).ok())
        .and_then(|book| book["hasCover"].as_bool());
    if has_cover != Some(false) {
        let old = client()
            .get(format!("{base}/media/cover"))
            .query(&[("kind", "ebook"), ("key", path)])
            .send()
            .await
            .ok()?;
        if let Some(cover) = image(old).await {
            return Some(cover);
        }
    }
    if !path.to_ascii_lowercase().ends_with(".epub") {
        return None;
    }
    let url = client()
        .get(format!("{base}/media/ebook"))
        .query(&params)
        .build()
        .ok()?
        .url()
        .clone();
    let source = RemoteZip::open(url).await?;
    tokio::task::spawn_blocking(move || {
        let _permit = permit;
        meta::read_epub_source(source).cover
    })
    .await
    .ok()?
}

// Keep ZIP offsets in the original file. Fetch the directory at the end first,
// then only the blocks containing the package, cover page and image.
struct RemoteZip {
    url: reqwest::Url,
    size: u64,
    pos: u64,
    blocks: Vec<(u64, Vec<u8>)>,
    budget: usize,
}

const BLOCK: usize = 128 * 1024;

impl RemoteZip {
    async fn open(url: reqwest::Url) -> Option<Self> {
        let response = client()
            .get(url.clone())
            .header(header::RANGE, format!("bytes=-{BLOCK}"))
            .send()
            .await
            .ok()?;
        let (start, size) = match response.status() {
            StatusCode::PARTIAL_CONTENT => {
                let range = response
                    .headers()
                    .get(header::CONTENT_RANGE)?
                    .to_str()
                    .ok()?;
                let (span, size) = range.strip_prefix("bytes ")?.split_once('/')?;
                (
                    span.split_once('-')?.0.parse::<u64>().ok()?,
                    size.parse::<u64>().ok()?,
                )
            }
            StatusCode::OK => (0, response.content_length()?),
            _ => return None,
        };
        let bytes = bounded(response, LIMIT).await?;
        if start.checked_add(bytes.len() as u64)? != size {
            return None;
        }
        Some(Self {
            url,
            size,
            pos: 0,
            blocks: vec![(start, bytes)],
            budget: LIMIT + 8 * BLOCK,
        })
    }

    async fn fetch(&self, len: usize) -> Option<Vec<u8>> {
        let end = self.pos + len as u64 - 1;
        let response = client()
            .get(self.url.clone())
            .header(header::RANGE, format!("bytes={}-{end}", self.pos))
            .send()
            .await
            .ok()?;
        let expected = format!("bytes {}-{end}/{}", self.pos, self.size);
        if response.status() != StatusCode::PARTIAL_CONTENT
            || response.headers().get(header::CONTENT_RANGE)? != expected.as_str()
        {
            return None;
        }
        bounded(response, len)
            .await
            .filter(|bytes| bytes.len() == len)
    }
}

impl Read for RemoteZip {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if self.pos >= self.size || out.is_empty() {
            return Ok(0);
        }
        for (start, block) in &self.blocks {
            if self.pos >= *start && self.pos - start < block.len() as u64 {
                let mut data = &block[(self.pos - start) as usize..];
                let n = data.read(out)?;
                self.pos += n as u64;
                return Ok(n);
            }
        }
        let len = BLOCK.min((self.size - self.pos) as usize);
        self.budget = self
            .budget
            .checked_sub(len)
            .ok_or_else(|| io::Error::other("cover read limit"))?;
        let data = tokio::runtime::Handle::current()
            .block_on(self.fetch(len))
            .ok_or_else(|| io::Error::other("missing EPUB byte range"))?;
        self.blocks.push((self.pos, data));
        self.read(out)
    }
}

impl Seek for RemoteZip {
    fn seek(&mut self, offset: SeekFrom) -> io::Result<u64> {
        self.pos = match offset {
            SeekFrom::Start(n) => Some(n),
            SeekFrom::End(n) => self.size.checked_add_signed(n),
            SeekFrom::Current(n) => self.pos.checked_add_signed(n),
        }
        .ok_or(io::ErrorKind::InvalidInput)?;
        Ok(self.pos)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{http::HeaderMap, routing::get, Router};
    use std::io::{Cursor, Write};

    #[tokio::test]
    async fn legacy_host_with_html_cover_uses_epub_ranges() {
        let mut zip = zip::ZipWriter::new(Cursor::new(Vec::new()));
        let options = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored);
        let png = b"\x89PNG\r\n\x1a\n";
        for (path, bytes) in [
            (
                "META-INF/container.xml",
                b"<rootfile full-path='book.opf'/>".as_slice(),
            ),
            (
                "book.opf",
                b"<package><item id='front' href='front.html'/><itemref idref='front'/></package>",
            ),
            ("front.html", b"<img alt='cover' src='pic.png'/>"),
            ("pic.png", png),
        ] {
            zip.start_file(path, options).unwrap();
            zip.write_all(bytes).unwrap();
        }
        zip.start_file("unused", options).unwrap();
        zip.write_all(&vec![0; BLOCK * 3]).unwrap();
        let bytes = zip.finish().unwrap().into_inner();
        let router = Router::new()
            .route(
                "/library/ebook/scan",
                get(|| async { r#"{"hasCover":true}"# }),
            )
            .route(
                "/media/cover",
                get(|| async { ([(header::CONTENT_TYPE, "image/jpeg")], "<html/>") }),
            )
            .route(
                "/media/ebook",
                get(move |headers: HeaderMap| async move {
                    let size = bytes.len();
                    let start = match headers[header::RANGE].to_str().unwrap() {
                        "bytes=-131072" => size - BLOCK,
                        "bytes=0-131071" => 0,
                        other => panic!("unexpected range {other}"),
                    };
                    let end = start + BLOCK;
                    (
                        StatusCode::PARTIAL_CONTENT,
                        [(
                            header::CONTENT_RANGE,
                            format!("bytes {start}-{}/{size}", end - 1),
                        )],
                        bytes[start..end].to_vec(),
                    )
                }),
            );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap().to_string().parse().unwrap();
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let cover = load(address, "中文 & test.epub").await;
        server.abort();
        assert_eq!(cover, Some(("image/png".into(), png.to_vec())));
    }
}

use crate::db::{self, Db};
use crate::APP_NAME;
use crate::ebook_feed::{FeedChapterView, FeedResume, FeedService};
use crate::media;
use crate::meta;
use crate::models::{now_ms, ServerInfo};
use crate::util;
use axum::body::Body;
use axum::extract::{Query, State};
use axum::http::{header, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::Json;
use axum::Router;
use rusqlite::Connection;
use serde_json::json;
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio_util::io::ReaderStream;
use tower_http::cors::{Any, CorsLayer};

#[derive(Clone)]
pub struct HttpState {
    pub db: Arc<Db>,
    pub info: Arc<ServerInfo>,
    pub cache_dir: PathBuf,
    pub pairing: Arc<crate::relay_pairing::PairingState>,
    pub feed: Arc<FeedService>,
}

pub fn build_router(state: HttpState) -> Router {
    Router::new()
        .route("/library/version", get(library_version))
        .route("/library/all", get(library_all))
        .route(
            "/library/ebook/scan",
            get(library_ebook_scan).post(library_ebook_scan_batch),
        )
        .route("/library/ebook/random", get(library_ebook_random))
        .route("/library/ebook/search", get(library_ebook_search))
        .route("/library/ebook/feed/start", post(library_ebook_feed_start))
        .route("/library/ebook/feed/batch", post(library_ebook_feed_batch))
        .route("/library/ebook/feed/turn", post(library_ebook_feed_turn))
        .route("/library/ebook/feed/chapter", get(library_ebook_feed_chapter))
        .route("/library/ebook/feed/close", post(library_ebook_feed_close))
        .route("/media/music", get(media_music))
        .route("/media/audiobook", get(media_audiobook))
        .route("/media/ebook", get(media_ebook))
        .route("/media/ebook-archive", get(media_ebook_archive))
        .route("/media/video", get(media_video))
        .route("/library/video/list", get(library_video_list))
        .route("/library/video/random", get(library_video_random))
        .route("/media/songart", get(media_songart))
        .route("/media/cover", get(media_cover))
        .route("/media/book-cover", get(book_cover))
        .route("/relay/pair", post(relay_pair))
        .fallback(not_found)
        .layer(
            CorsLayer::new()
                .allow_origin(Any)
                .allow_methods(Any)
                .allow_headers(Any),
        )
        .merge(crate::web_player::routes())
        .with_state(state)
}

fn text_response(status: StatusCode, body: String, mime: &str) -> Response {
    (status, [(header::CONTENT_TYPE, mime.to_string())], body).into_response()
}

fn json_response(value: serde_json::Value) -> Response {
    match serde_json::to_vec(&value) {
        Ok(bytes) => {
            let mut response = Response::new(Body::from(bytes));
            let headers = response.headers_mut();
            headers.insert(
                header::CONTENT_TYPE,
                HeaderValue::from_static("application/json; charset=utf-8"),
            );
            headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
            response
        }
        Err(err) => text_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("serialize error: {err}"),
            "text/plain; charset=utf-8",
        ),
    }
}

/// LAN pairing endpoint: hands the freshly generated phone credentials and the
/// relay configuration to a phone that presents a valid pairing token.
async fn relay_pair(
    State(state): State<HttpState>,
    Json(request): Json<crate::relay_pairing::PairRequest>,
) -> Response {
    match state.pairing.fulfill(&request) {
        Ok(response) => Json(response).into_response(),
        Err(err) => text_response(
            StatusCode::BAD_REQUEST,
            err.to_string(),
            "text/plain; charset=utf-8",
        ),
    }
}

async fn not_found() -> Response {
    text_response(
        StatusCode::NOT_FOUND,
        "not found".to_string(),
        "text/plain; charset=utf-8",
    )
}

async fn run_db<T, F>(state: &HttpState, f: F) -> Result<T, anyhow::Error>
where
    T: Send + 'static,
    F: FnOnce(&Connection) -> anyhow::Result<T> + Send + 'static,
{
    let db = state.db.clone();
    tokio::task::spawn_blocking(move || {
        let conn = db.lock();
        f(&conn)
    })
    .await
    .map_err(|err| anyhow::anyhow!("database task failed: {err}"))?
}

async fn library_version(State(state): State<HttpState>) -> Response {
    match run_db(&state, db::library_version).await {
        Ok(version) => json_response(json!({ "version": version })),
        Err(err) => text_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            err.to_string(),
            "text/plain; charset=utf-8",
        ),
    }
}

/// Lazily parses and caches metadata for one fast-scanned book.
/// Clients call this only for books that were actually randomly selected.
async fn library_ebook_scan(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let Some(path) = query.get("path").cloned() else {
        return text_response(
            StatusCode::BAD_REQUEST,
            "missing path".into(),
            "text/plain; charset=utf-8",
        );
    };
    let lookup_path = path.clone();
    let info = match run_db(&state, move |conn| db::book_scan_info(conn, &lookup_path)).await {
        Ok(Some(info)) => info,
        Ok(None) => {
            return text_response(
                StatusCode::NOT_FOUND,
                "unknown book".into(),
                "text/plain; charset=utf-8",
            )
        }
        Err(err) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
    };

    // Already parsed once: serve the cached result directly.
    if info.meta_scanned {
        return json_response(json!({
            "path": path,
            "title": info.title,
            "author": info.author,
            "size": info.size,
            "rootKey": info.root_key,
            "hasCover": info.has_cover,
        }));
    }

    let source_path = info.path;
    let ext = info.format;
    let parsed = tokio::task::spawn_blocking(move || {
        if ext == "epub" {
            meta::read_epub(&source_path)
        } else {
            meta::BookMeta::default()
        }
    })
    .await;
    let parsed = match parsed {
        Ok(meta) => meta,
        Err(err) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
    };

    let apply_path = path.clone();
    let updated = run_db(&state, move |conn| {
        db::apply_book_meta(conn, &apply_path, &parsed)
    })
    .await;
    match updated {
        Ok((title, author, has_cover)) => json_response(json!({
            "path": path,
            "title": title,
            "author": author,
            "size": info.size,
            "rootKey": info.root_key,
            "hasCover": has_cover,
        })),
        Err(err) => text_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            err.to_string(),
            "text/plain; charset=utf-8",
        ),
    }
}

#[derive(serde::Deserialize)]
struct EbookScanBatchRequest {
    paths: Vec<String>,
}

/// Batch version of the lazy scan endpoint. One HTTP round trip per random batch,
/// and deliberately no library-version bump: metadata is cached in the DB, while
/// the requesting client already receives it in this response.
async fn library_ebook_scan_batch(
    State(state): State<HttpState>,
    Json(request): Json<EbookScanBatchRequest>,
) -> Response {
    let mut books = Vec::new();
    for path in request.paths.into_iter().take(200) {
        let lookup_path = path.clone();
        let info = match run_db(&state, move |conn| db::book_scan_info(conn, &lookup_path)).await {
            Ok(Some(info)) => info,
            _ => continue,
        };
        if info.meta_scanned {
            books.push(json!({
                "path": path,
                "title": info.title,
                "author": info.author,
                "size": info.size,
                "rootKey": info.root_key,
                "hasCover": info.has_cover,
            }));
            continue;
        }
        let source_path = info.path;
        let ext = info.format;
        let size = info.size;
        let root_key = info.root_key;
        let parsed = tokio::task::spawn_blocking(move || {
            if ext == "epub" {
                meta::read_epub(&source_path)
            } else {
                meta::BookMeta::default()
            }
        })
        .await;
        let parsed = match parsed {
            Ok(meta) => meta,
            Err(_) => continue,
        };
        let apply_path = path.clone();
        let updated = run_db(&state, move |conn| {
            db::apply_book_meta(conn, &apply_path, &parsed)
        })
        .await;
        if let Ok((title, author, has_cover)) = updated {
            books.push(json!({
                "path": path,
                "title": title,
                "author": author,
                "size": size,
                "rootKey": root_key,
                "hasCover": has_cover,
            }));
        }
    }
    json_response(json!({ "books": books }))
}

/// Random books from one fast-scan root. Replaces the old behaviour where the
/// phone mirrored the entire 100k-book catalogue just to draw 20 titles.
async fn library_ebook_random(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let root_key = query.get("rootKey").cloned().unwrap_or_default();
    let count = query
        .get("count")
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or(20)
        .clamp(1, 100);
    let result = run_db(&state, move |conn| {
        db::root_ebooks_random(conn, &root_key, count)
    })
    .await;
    match result {
        Ok(books) => json_response(json!({ "books": books })),
        Err(err) => text_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            err.to_string(),
            "text/plain; charset=utf-8",
        ),
    }
}

/// Server-side title/author search for a root. Fast-scan roots are not part of
/// `/library/all`, so the phone presses this endpoint instead of scanning a
/// local copy of the whole catalogue.
async fn library_ebook_search(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let root_key = query.get("rootKey").cloned().unwrap_or_default();
    let q = query.get("q").cloned().unwrap_or_default();
    let limit = query
        .get("limit")
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or(100)
        .clamp(1, 200);
    let result = run_db(&state, move |conn| {
        db::root_ebooks_search(conn, &root_key, &q, limit)
    })
    .await;
    match result {
        Ok(books) => json_response(json!({ "books": books })),
        Err(err) => text_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            err.to_string(),
            "text/plain; charset=utf-8",
        ),
    }
}

// ------------------------------------------------------------ random reading feed

fn feed_error(status: StatusCode, message: impl Into<String>) -> Response {
    let mut response = json_response(json!({ "error": message.into() }));
    *response.status_mut() = status;
    response
}

#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct FeedStartRequest {
    #[serde(default)]
    root_key: String,
    #[serde(default)]
    paths: Vec<String>,
    #[serde(default)]
    include_images: bool,
    #[serde(default)]
    resume: Option<FeedResume>,
}

async fn library_ebook_feed_start(
    State(state): State<HttpState>,
    Json(request): Json<FeedStartRequest>,
) -> Response {
    let _ = request.include_images;
    let root_key = request.root_key.clone();
    let wanted = request.paths.clone();
    // The host already owns the library index: resolve the whole root locally
    // instead of asking the phone to upload every path. `paths` stays as a
    // fallback for older clients and for roots without a numeric key.
    let valid = match run_db(&state, move |conn| {
        let mut paths = db::root_book_paths_all(conn, &root_key)?;
        if paths.is_empty() {
            paths = db::root_book_paths(conn, &root_key, &wanted)?;
        }
        Ok(paths)
    })
    .await
    {
        Ok(paths) => paths,
        Err(err) => return feed_error(StatusCode::INTERNAL_SERVER_ERROR, err.to_string()),
    };
    if valid.is_empty() {
        return feed_error(
            StatusCode::BAD_REQUEST,
            "该随机书库暂无可解析的 EPUB",
        );
    }
    let feed = state.feed.clone();
    let root = request.root_key;
    let resume = request.resume;
    let result = tokio::task::spawn_blocking(move || feed.start(&root, &valid, resume)).await;
    match result {
        Ok(Ok(snapshot)) => json_response(json!(snapshot)),
        Ok(Err(err)) => feed_error(StatusCode::UNPROCESSABLE_ENTITY, err.to_string()),
        Err(err) => feed_error(StatusCode::INTERNAL_SERVER_ERROR, err.to_string()),
    }
}

#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct FeedBatchRequest {
    #[serde(default)]
    root_key: String,
    #[serde(default)]
    count: usize,
}

/// LAN random-reading prefetch: parse a batch of books for the phone's local
/// cache. The relay path uses the NAS agent's per-client queue instead.
async fn library_ebook_feed_batch(
    State(state): State<HttpState>,
    Json(request): Json<FeedBatchRequest>,
) -> Response {
    let root_key = request.root_key;
    let count = request.count.clamp(1, 50);
    let lookup_root = root_key.clone();
    let valid = match run_db(&state, move |conn| {
        db::root_book_paths_all(conn, &lookup_root)
    })
    .await
    {
        Ok(paths) => paths,
        Err(err) => return feed_error(StatusCode::INTERNAL_SERVER_ERROR, err.to_string()),
    };
    if valid.is_empty() {
        return feed_error(StatusCode::BAD_REQUEST, "该随机书库暂无可解析的 EPUB");
    }
    let feed = state.feed.clone();
    let result = tokio::task::spawn_blocking(move || {
        feed.batch(&root_key, &valid, count, None)
    })
    .await;
    match result {
        Ok(Ok(snapshot)) => json_response(json!(snapshot)),
        Ok(Err(err)) => feed_error(StatusCode::UNPROCESSABLE_ENTITY, err.to_string()),
        Err(err) => feed_error(StatusCode::INTERNAL_SERVER_ERROR, err.to_string()),
    }
}

#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct FeedTurnRequest {
    #[serde(default)]
    session_id: String,
    #[serde(default)]
    direction: i32,
}

async fn library_ebook_feed_turn(
    State(state): State<HttpState>,
    Json(request): Json<FeedTurnRequest>,
) -> Response {
    if request.session_id.is_empty() {
        return feed_error(StatusCode::BAD_REQUEST, "missing sessionId");
    }
    let feed = state.feed.clone();
    let id = request.session_id;
    let direction = request.direction;
    let result = tokio::task::spawn_blocking(move || feed.turn(&id, direction)).await;
    match result {
        Ok(Ok(snapshot)) => json_response(json!(snapshot)),
        Ok(Err(err)) => feed_error(StatusCode::GONE, err.to_string()),
        Err(err) => feed_error(StatusCode::INTERNAL_SERVER_ERROR, err.to_string()),
    }
}

async fn library_ebook_feed_chapter(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let Some(session_id) = query.get("sessionId").cloned() else {
        return feed_error(StatusCode::BAD_REQUEST, "missing sessionId");
    };
    let Some(path) = query.get("path").cloned() else {
        return feed_error(StatusCode::BAD_REQUEST, "missing path");
    };
    let chapter = query
        .get("chapter")
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or(0);
    let feed = state.feed.clone();
    let result =
        tokio::task::spawn_blocking(move || feed.chapter(&session_id, &path, chapter)).await;
    match result {
        Ok(Ok(view)) => json_response(json!(FeedChapterViewJson::from(view))),
        Ok(Err(err)) => feed_error(StatusCode::GONE, err.to_string()),
        Err(err) => feed_error(StatusCode::INTERNAL_SERVER_ERROR, err.to_string()),
    }
}

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct FeedChapterViewJson {
    path: String,
    chapter_index: usize,
    chapter: crate::ebook_parse::FeedChapter,
}

impl From<FeedChapterView> for FeedChapterViewJson {
    fn from(value: FeedChapterView) -> Self {
        FeedChapterViewJson {
            path: value.path,
            chapter_index: value.chapter_index,
            chapter: value.chapter,
        }
    }
}

#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct FeedCloseRequest {
    #[serde(default)]
    session_id: String,
}

async fn library_ebook_feed_close(
    State(state): State<HttpState>,
    Json(request): Json<FeedCloseRequest>,
) -> Response {
    if !request.session_id.is_empty() {
        state.feed.close(&request.session_id);
    }
    json_response(json!({ "closed": true }))
}

async fn library_all(State(state): State<HttpState>) -> Response {
    let device_id = state.info.device_id.clone();
    let device_name = state.info.device_name.clone();
    let result = run_db(&state, move |conn| {
        db::wire_snapshot(conn, &device_id, &device_name)
    })
    .await;

    match result {
        Ok(snapshot) => match serde_json::to_vec(&snapshot) {
            Ok(bytes) => {
                let mut response = Response::new(Body::from(bytes));
                response.headers_mut().insert(
                    header::CONTENT_TYPE,
                    HeaderValue::from_static("application/json; charset=utf-8"),
                );
                response
                    .headers_mut()
                    .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
                response
            }
            Err(err) => text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            ),
        },
        Err(err) => text_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            err.to_string(),
            "text/plain; charset=utf-8",
        ),
    }
}

fn mime_for_path(path: &Path) -> String {
    path.extension()
        .and_then(|e| e.to_str())
        .map(|e| util::audio_mime(&e.to_ascii_lowercase()).to_string())
        .unwrap_or_else(|| "application/octet-stream".to_string())
}

async fn media_music(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
    headers: axum::http::HeaderMap,
) -> Response {
    let Some(id) = query.get("id") else {
        return text_response(
            StatusCode::BAD_REQUEST,
            "missing id".into(),
            "text/plain; charset=utf-8",
        );
    };
    let id = id.clone();
    let source = match run_db(&state, move |conn| db::track_source(conn, &id)).await {
        Ok(Some(source)) => source,
        Ok(None) => {
            return text_response(
                StatusCode::NOT_FOUND,
                "unknown track".into(),
                "text/plain; charset=utf-8",
            )
        }
        Err(err) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
    };
    serve_media_source(&state, source, headers).await
}

async fn media_audiobook(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
    headers: axum::http::HeaderMap,
) -> Response {
    let Some(path) = query.get("path") else {
        return text_response(
            StatusCode::BAD_REQUEST,
            "missing path".into(),
            "text/plain; charset=utf-8",
        );
    };
    let path = path.clone();
    let source = match run_db(&state, move |conn| db::chapter_source(conn, &path)).await {
        Ok(Some(source)) => source,
        Ok(None) => {
            return text_response(
                StatusCode::NOT_FOUND,
                "unknown chapter".into(),
                "text/plain; charset=utf-8",
            )
        }
        Err(err) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
    };
    serve_media_source(&state, source, headers).await
}

async fn serve_media_source(
    state: &HttpState,
    source: db::MediaSource,
    headers: axum::http::HeaderMap,
) -> Response {
    let cache_dir = state.cache_dir.clone();
    let path = source.path.clone();
    let from_video = source.from_video;
    let mtime = std::fs::metadata(&path)
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    let resolved = tokio::task::spawn_blocking(move || {
        media::ensure_audio_source(&path, from_video, &cache_dir, mtime)
    })
    .await;

    let resolved = match resolved {
        Ok(Ok(path)) => path,
        Ok(Err(err)) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
        Err(err) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
    };

    let mime = mime_for_path(&resolved);
    let range = headers
        .get(header::RANGE)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    serve_file(&resolved, &mime, range).await
}

pub(crate) async fn mobi_response(
    parse: impl FnOnce() -> Result<crate::mobi_parse::ParsedMobi, crate::mobi_parse::MobiError> + Send + 'static,
) -> Response {
    match tokio::task::spawn_blocking(parse).await {
        Ok(Ok(book)) => {
            let chapters: Vec<_> = book
                .chapters
                .into_iter()
                .map(|chapter| {
                    let lines: Vec<_> = chapter.blocks.into_iter().map(|b| b.text).collect();
                    json!({ "title": chapter.title, "text": lines.join("\n") })
                })
                .collect();
            json_response(json!(chapters))
        }
        _ => StatusCode::UNPROCESSABLE_ENTITY.into_response(),
    }
}

async fn media_ebook(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
    headers: axum::http::HeaderMap,
) -> Response {
    let Some(path) = query.get("path") else {
        return text_response(
            StatusCode::BAD_REQUEST,
            "missing path".into(),
            "text/plain; charset=utf-8",
        );
    };
    let path = path.clone();
    let found = match run_db(&state, move |conn| db::book_source(conn, &path)).await {
        Ok(Some(found)) => found,
        Ok(None) => {
            return text_response(
                StatusCode::NOT_FOUND,
                "unknown book".into(),
                "text/plain; charset=utf-8",
            )
        }
        Err(err) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
    };
    if query.contains_key("reader") && matches!(found.1.as_str(), "mobi" | "azw" | "azw3") {
        return mobi_response(move || crate::mobi_parse::parse_mobi(&found.0)).await;
    }
    let mime = util::ebook_mime(&found.1).to_string();
    let range = headers
        .get(header::RANGE)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    serve_file(&found.0, &mime, range).await
}

async fn media_ebook_archive(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
    headers: axum::http::HeaderMap,
) -> Response {
    let Some(id) = query.get("id") else {
        return text_response(
            StatusCode::BAD_REQUEST,
            "missing id".into(),
            "text/plain; charset=utf-8",
        );
    };
    let id = id.clone();
    let found = match run_db(&state, move |conn| db::archive_by_id(conn, &id)).await {
        Ok(Some(row)) => row,
        Ok(None) => {
            return text_response(
                StatusCode::NOT_FOUND,
                "unknown archive".into(),
                "text/plain; charset=utf-8",
            )
        }
        Err(err) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
    };
    let range = headers
        .get(header::RANGE)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    serve_file(Path::new(&found.file_path), "application/vnd.sqlite3", range).await
}

// ------------------------------------------------------------------- videos

/// Transcode profiles the relay/host can serve for `/media/video`.
///
/// Reserved hook: the raw file is streamed as-is today, and the ffmpeg
/// pipeline (see `docs/` short-video notes) will fill this table with
/// e.g. `"h264-720p"`, `"h264-480p"`. Until then every `transcode=` request is
/// rejected with 501 instead of silently serving the original bytes.
const TRANSCODE_PROFILES: &[&str] = &[];

fn find_transcode_profile(name: &str) -> Option<&'static str> {
    TRANSCODE_PROFILES.iter().copied().find(|p| *p == name)
}

async fn library_video_list(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let root_key = query.get("rootKey").cloned().unwrap_or_default();
    let dir = query.get("dir").cloned().unwrap_or_default();
    let result = run_db(&state, move |conn| {
        db::video_listing(conn, &root_key, &dir)
    })
    .await;
    match result {
        Ok(listing) => json_response(json!(listing)),
        Err(err) => text_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            err.to_string(),
            "text/plain; charset=utf-8",
        ),
    }
}

async fn library_video_random(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let root_key = query.get("rootKey").cloned().unwrap_or_default();
    let dir = query.get("dir").cloned().unwrap_or_default();
    let count = query
        .get("count")
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or(20)
        .clamp(1, 100);
    let result = run_db(&state, move |conn| {
        db::video_random(conn, &root_key, &dir, count)
    })
    .await;
    match result {
        Ok(videos) => json_response(json!({ "videos": videos })),
        Err(err) => text_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            err.to_string(),
            "text/plain; charset=utf-8",
        ),
    }
}

async fn media_video(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
    headers: axum::http::HeaderMap,
) -> Response {
    let Some(path) = query.get("path") else {
        return text_response(
            StatusCode::BAD_REQUEST,
            "missing path".into(),
            "text/plain; charset=utf-8",
        );
    };
    let path = path.clone();
    if let Some(profile) = query.get("transcode").filter(|p| !p.is_empty()) {
        if find_transcode_profile(profile).is_none() {
            return text_response(
                StatusCode::NOT_IMPLEMENTED,
                format!("transcode profile not available: {profile}"),
                "text/plain; charset=utf-8",
            );
        }
    }
    let found = match run_db(&state, move |conn| db::video_source(conn, &path)).await {
        Ok(Some(found)) => found,
        Ok(None) => {
            return text_response(
                StatusCode::NOT_FOUND,
                "unknown video".into(),
                "text/plain; charset=utf-8",
            )
        }
        Err(err) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
    };
    let mime = util::video_mime(
        found
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("")
            .to_ascii_lowercase()
            .as_str(),
    )
    .to_string();
    let range = headers
        .get(header::RANGE)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    serve_file(&found, &mime, range).await
}

async fn media_songart(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let Some(id) = query.get("id") else {
        return text_response(
            StatusCode::BAD_REQUEST,
            "missing id".into(),
            "text/plain; charset=utf-8",
        );
    };
    let id = id.clone();
    let art = run_db(&state, move |conn| db::track_art(conn, &id)).await;
    match art {
        Ok(Some((mime, data))) => bytes_response(&mime, data),
        _ => bytes_response(media::DEFAULT_COVER_MIME, media::DEFAULT_COVER.to_vec()),
    }
}

// A missing shelf cover must not be replaced with the music placeholder.
async fn book_cover(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let Some(path) = query.get("path").cloned() else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let lookup = path.clone();
    let result = run_db(&state, move |conn| {
        let info = db::book_scan_info(conn, &lookup)?;
        let cached = match &info {
            Some(book) if book.has_cover => db::book_art(conn, &lookup)?,
            _ => None,
        };
        Ok((info, cached))
    })
    .await;
    let Ok((Some(info), cached)) = result else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if let Some((mime, data)) = cached {
        if image::guess_format(&data).is_ok() {
            return bytes_response(&mime, data);
        }
    }
    let parsed = tokio::task::spawn_blocking(move || match info.format.as_str() {
        "epub" => meta::read_epub(&info.path),
        "mobi" | "azw" | "azw3" => meta::BookMeta {
            cover: crate::mobi_parse::read_cover(&info.path).and_then(meta::book_image),
            ..Default::default()
        },
        _ => meta::BookMeta::default(),
    })
    .await;
    let Ok(book) = parsed else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };
    if book.cover.is_none() {
        return StatusCode::NOT_FOUND.into_response();
    }
    let cover = run_db(&state, move |conn| {
        db::apply_book_meta(conn, &path, &book)?;
        Ok(book.cover)
    })
    .await;
    match cover {
        Ok(Some((mime, data))) => bytes_response(&mime, data),
        _ => StatusCode::NOT_FOUND.into_response(),
    }
}

async fn media_cover(
    State(state): State<HttpState>,
    Query(query): Query<HashMap<String, String>>,
) -> Response {
    let kind = query.get("kind").cloned().unwrap_or_default();
    let key = query.get("key").cloned().unwrap_or_default();
    if key.is_empty() {
        return bytes_response(media::DEFAULT_COVER_MIME, media::DEFAULT_COVER.to_vec());
    }
    let art = run_db(&state, move |conn| match kind.as_str() {
        "ebook" => db::book_art(conn, &key),
        "audiobook" => db::audiobook_art(conn, &key),
        _ => Ok(None),
    })
    .await;
    match art {
        Ok(Some((mime, data))) => bytes_response(&mime, data),
        _ => bytes_response(media::DEFAULT_COVER_MIME, media::DEFAULT_COVER.to_vec()),
    }
}

fn bytes_response(mime: &str, data: Vec<u8>) -> Response {
    let len = data.len();
    let mut response = Response::new(Body::from(data));
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_str(mime).unwrap_or(HeaderValue::from_static("application/octet-stream")),
    );
    headers.insert(
        header::CONTENT_LENGTH,
        HeaderValue::from_str(&len.to_string()).unwrap(),
    );
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response
}

pub(crate) enum RangeSpec {
    Full,
    Partial(u64, u64),
    Invalid,
}

pub(crate) fn parse_range(header_value: Option<&str>, total: u64) -> RangeSpec {
    let Some(value) = header_value else {
        return RangeSpec::Full;
    };
    let Some(spec) = value.trim().strip_prefix("bytes=") else {
        return RangeSpec::Invalid;
    };
    let first = spec.split(',').next().unwrap_or("").trim();
    let Some((raw_start, raw_end)) = first.split_once('-') else {
        return RangeSpec::Invalid;
    };
    if total == 0 {
        return RangeSpec::Invalid;
    }

    if raw_start.is_empty() {
        let Ok(suffix) = raw_end.trim().parse::<u64>() else {
            return RangeSpec::Invalid;
        };
        if suffix == 0 {
            return RangeSpec::Invalid;
        }
        let start = total.saturating_sub(suffix);
        return RangeSpec::Partial(start, total - 1);
    }

    let Ok(start) = raw_start.trim().parse::<u64>() else {
        return RangeSpec::Invalid;
    };
    if start >= total {
        return RangeSpec::Invalid;
    }
    let end = if raw_end.trim().is_empty() {
        total - 1
    } else {
        match raw_end.trim().parse::<u64>() {
            Ok(end) => end.min(total - 1),
            Err(_) => return RangeSpec::Invalid,
        }
    };
    if end < start {
        return RangeSpec::Invalid;
    }
    RangeSpec::Partial(start, end)
}

async fn serve_file(path: &Path, mime: &str, range: Option<String>) -> Response {
    let mut file = match tokio::fs::File::open(path).await {
        Ok(file) => file,
        Err(err) => {
            return text_response(
                StatusCode::NOT_FOUND,
                format!("file unavailable: {err}"),
                "text/plain; charset=utf-8",
            )
        }
    };
    let total = match file.metadata().await {
        Ok(meta) => meta.len(),
        Err(err) => {
            return text_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                err.to_string(),
                "text/plain; charset=utf-8",
            )
        }
    };

    let spec = parse_range(range.as_deref(), total);
    match spec {
        RangeSpec::Invalid => {
            let mut response = text_response(
                StatusCode::RANGE_NOT_SATISFIABLE,
                "range not satisfiable".to_string(),
                "text/plain; charset=utf-8",
            );
            response.headers_mut().insert(
                header::CONTENT_RANGE,
                HeaderValue::from_str(&format!("bytes */{total}"))
                    .unwrap_or(HeaderValue::from_static("bytes */0")),
            );
            response
        }
        RangeSpec::Full => {
            let stream = ReaderStream::new(file);
            let mut response = Response::new(Body::from_stream(stream));
            let headers = response.headers_mut();
            headers.insert(
                header::CONTENT_TYPE,
                HeaderValue::from_str(mime)
                    .unwrap_or(HeaderValue::from_static("application/octet-stream")),
            );
            headers.insert(
                header::CONTENT_LENGTH,
                HeaderValue::from_str(&total.to_string()).unwrap(),
            );
            headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
            headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
            response
        }
        RangeSpec::Partial(start, end) => {
            if let Err(err) = file.seek(std::io::SeekFrom::Start(start)).await {
                return text_response(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    err.to_string(),
                    "text/plain; charset=utf-8",
                );
            }
            let length = end - start + 1;
            let stream = ReaderStream::new(file.take(length));
            let mut response = Response::new(Body::from_stream(stream));
            let response_headers = response.headers_mut();
            response_headers.insert(
                header::CONTENT_TYPE,
                HeaderValue::from_str(mime)
                    .unwrap_or(HeaderValue::from_static("application/octet-stream")),
            );
            response_headers.insert(
                header::CONTENT_LENGTH,
                HeaderValue::from_str(&length.to_string()).unwrap(),
            );
            response_headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
            response_headers.insert(
                header::CONTENT_RANGE,
                HeaderValue::from_str(&format!("bytes {start}-{end}/{total}"))
                    .unwrap_or_else(|_| HeaderValue::from_static("bytes */0")),
            );
            response_headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
            *response.status_mut() = StatusCode::PARTIAL_CONTENT;
            response
        }
    }
}

pub fn pick_port_and_listener() -> std::io::Result<(std::net::TcpListener, u16)> {
    for port in 8080u16..=8099 {
        if let Ok(listener) = std::net::TcpListener::bind(("0.0.0.0", port)) {
            listener.set_nonblocking(true)?;
            return Ok((listener, port));
        }
    }
    let listener = std::net::TcpListener::bind(("0.0.0.0", 0))?;
    let port = listener.local_addr()?.port();
    listener.set_nonblocking(true)?;
    Ok((listener, port))
}

pub async fn serve(
    listener: std::net::TcpListener,
    state: HttpState,
    receiver: Arc<crate::relay_receiver::Receiver>,
) {
    let listener = match tokio::net::TcpListener::from_std(listener) {
        Ok(listener) => listener,
        Err(err) => {
            eprintln!("[{APP_NAME}] failed to start HTTP listener: {err}");
            return;
        }
    };
    // Never expose the receiving side through the in-process host backend.
    let routes = crate::relay_receiver::routes(receiver, state.info.port);
    let app = build_router(state).merge(routes);
    if let Err(err) = axum::serve(listener, app.into_make_service_with_connect_info::<std::net::SocketAddr>()).await {
        eprintln!("[{APP_NAME}] HTTP server stopped: {err}");
    }
}

#[allow(dead_code)]
pub fn generated_at() -> i64 {
    now_ms()
}

#[cfg(test)]
mod tests {
    use super::{parse_range, RangeSpec, APP_NAME};

    fn partial(spec: RangeSpec) -> Option<(u64, u64)> {
        match spec {
            RangeSpec::Partial(start, end) => Some((start, end)),
            _ => None,
        }
    }

    #[test]
    fn no_header_means_full() {
        assert!(matches!(parse_range(None, 100), RangeSpec::Full));
    }

    #[test]
    fn open_ended_and_suffix_ranges() {
        assert_eq!(partial(parse_range(Some("bytes=10-"), 100)), Some((10, 99)));
        assert_eq!(partial(parse_range(Some("bytes=0-9"), 100)), Some((0, 9)));
        assert_eq!(partial(parse_range(Some("bytes=-20"), 100)), Some((80, 99)));
        assert_eq!(
            partial(parse_range(Some("bytes=50-1000"), 100)),
            Some((50, 99))
        );
    }

    #[test]
    fn invalid_ranges_are_rejected() {
        assert!(matches!(
            parse_range(Some("bytes=200-"), 100),
            RangeSpec::Invalid
        ));
        assert!(matches!(
            parse_range(Some("bytes=10-5"), 100),
            RangeSpec::Invalid
        ));
        assert!(matches!(
            parse_range(Some("items=0-1"), 100),
            RangeSpec::Invalid
        ));
        assert!(matches!(
            parse_range(Some("bytes=-0"), 100),
            RangeSpec::Invalid
        ));
    }

    #[tokio::test]
    async fn media_ebook_archive_serves_200_206_and_404() {
        use axum::body::to_bytes;
        use axum::http::{header, Request, StatusCode};
        use std::sync::Arc;
        use tower::ServiceExt;

        let dir = std::env::temp_dir().join(format!("{}_http_arch_{}", APP_NAME.to_lowercase(), uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let db = Arc::new(crate::db::Db::open(&dir.join("library.db")).unwrap());
        let archive_path = dir.join("test_001.podbooks.db");
        let payload = b"SQLite format 3\x00test-archive-payload-bytes-0123456789";
        std::fs::write(&archive_path, payload).unwrap();

        {
            let conn = db.lock();
            conn.execute(
                "INSERT INTO roots(id, path, kind, display_name, created_at)
                 VALUES (1, '/books', 'book', 'Books', 0)",
                [],
            )
            .unwrap();
            crate::db::replace_root_archives(
                &conn,
                1,
                &[crate::ebook_archive::ArchiveShardRecord {
                    id: "grp1:1".into(),
                    root_id: 1,
                    group_id: "grp1".into(),
                    shard_index: 1,
                    shard_total: 1,
                    file_path: archive_path.to_string_lossy().to_string(),
                    file_name: "test_001.podbooks.db".into(),
                    book_count: 1,
                    readable_books: 1,
                    size_bytes: payload.len() as i64,
                    sha256: "abc".into(),
                    built_at: 100,
                }],
            )
            .unwrap();
        }

        let (pair_tx, _) = tokio::sync::mpsc::unbounded_channel();
        let state = super::HttpState {
            db,
            info: Arc::new(crate::models::ServerInfo {
                device_id: "dev1".into(),
                device_name: "Dev".into(),
                port: 8080,
                started_at: 0,
            }),
            cache_dir: dir.clone(),
            pairing: Arc::new(crate::relay_pairing::PairingState::new(pair_tx)),
            feed: Arc::new(crate::ebook_feed::FeedService::new(dir.clone(), &dir)),
        };
        let app = super::build_router(state);

        // 404 unknown
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/media/ebook-archive?id=missing")
                    .body(axum::body::Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::NOT_FOUND);

        // 200 full
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/media/ebook-archive?id=grp1:1")
                    .body(axum::body::Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let body = to_bytes(res.into_body(), 1024 * 1024).await.unwrap();
        assert_eq!(&body[..], payload);

        // 206 partial Range
        let res = app
            .oneshot(
                Request::builder()
                    .uri("/media/ebook-archive?id=grp1:1")
                    .header(header::RANGE, "bytes=16-25")
                    .body(axum::body::Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(
            res.headers().get(header::CONTENT_RANGE).unwrap(),
            &format!("bytes 16-25/{}", payload.len())
        );
        let body = to_bytes(res.into_body(), 1024 * 1024).await.unwrap();
        assert_eq!(&body[..], &payload[16..=25]);

        let _ = std::fs::remove_dir_all(&dir);
    }
}

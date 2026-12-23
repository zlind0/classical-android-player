use crate::http_server::HttpState;
use crate::APP_NAME;
use axum::{
    body::Body,
    extract::{Path, Query, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use mdns_sd::{ServiceDaemon, ServiceEvent};
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, HashMap},
    net::{SocketAddr, SocketAddrV4, UdpSocket},
    path::PathBuf,
    process::Stdio,
    sync::{
        atomic::{AtomicU64, Ordering},
        Mutex, OnceLock,
    },
    time::{Duration, Instant},
};
use tauri::{ipc::CapabilityBuilder, Manager};
use tokio::{io::AsyncWriteExt, process::Command};

mod work;

pub(crate) fn settings_changed() {
    RESOURCE_REVISION.fetch_add(1, Ordering::Relaxed);
}

const DEFAULT_LANGUAGE: &str = "简体中文";
static RESOURCE_REVISION: AtomicU64 = AtomicU64::new(0);
static ACTIVE_LANGUAGES: Mutex<Vec<(String, Instant)>> = Mutex::new(Vec::new());

const SERVICE: &str = "_aurora-cast._tcp.local.";
const VOICE: &str = "zh-CN-XiaoxiaoNeural";
static VOICE_DIR: OnceLock<PathBuf> = OnceLock::new();
static GENERATION: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(2);
static SPEECH: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(1);

pub fn configure_voice(resources: PathBuf) {
    let bundled = resources.join("voice").join(VOICE);
    let source = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../app/src/main/assets/msvoice")
        .join(VOICE);
    let _ = VOICE_DIR.set(if bundled.is_dir() { bundled } else { source });
}

const PLAYER_WINDOW: &str = "web-player";

pub fn configure_window_controls(app: &tauri::AppHandle, port: u16) -> tauri::Result<()> {
    app.add_capability(
        CapabilityBuilder::new("web-player-window-controls")
            .local(false)
            .remote(format!("http://127.0.0.1:{port}/"))
            .window(PLAYER_WINDOW)
            .permission("player-settings:allow-open-settings")
            .permission("core:window:allow-close")
            .permission("core:window:allow-minimize")
            .permission("core:window:allow-toggle-maximize")
            .permission("core:window:allow-start-dragging")
            .permission("core:window:allow-internal-toggle-maximize"),
    )
}

pub fn settings_plugin() -> tauri::plugin::TauriPlugin<tauri::Wry> {
    tauri::plugin::Builder::new("player-settings")
        .invoke_handler(tauri::generate_handler![open_settings])
        .build()
}

#[tauri::command]
async fn open_settings(app: tauri::AppHandle) -> Result<(), String> {
    let (tx, rx) = tokio::sync::oneshot::channel();
    let handle = app.clone();
    app.run_on_main_thread(move || {
        let _ = tx.send(show_settings(&handle));
    })
    .map_err(|err| err.to_string())?;
    rx.await
        .map_err(|err| err.to_string())?
        .map_err(|err| err.to_string())
}

fn show_settings(app: &tauri::AppHandle) -> tauri::Result<()> {
    if let Some(window) = app.get_webview_window("main") {
        window.show()?;
        window.unminimize()?;
        return window.set_focus();
    }
    let config = &app.config().app.windows[0];
    tauri::WebviewWindowBuilder::from_config(app, config)?.build()?;
    Ok(())
}

#[tauri::command]
pub async fn open_web_player(
    app: tauri::AppHandle,
    state: tauri::State<'_, crate::AppState>,
) -> Result<(), String> {
    show_player(&app, state.info.port).map_err(|err| err.to_string())
}

pub fn show_player(app: &tauri::AppHandle, port: u16) -> tauri::Result<()> {
    if let Some(window) = app.get_webview_window(PLAYER_WINDOW) {
        window.show()?;
        window.unminimize()?;
        return window.set_focus();
    }
    let url = format!("http://127.0.0.1:{port}/")
        .parse()
        .map_err(tauri::Error::InvalidUrl)?;
    tauri::WebviewWindowBuilder::new(
        app,
        PLAYER_WINDOW,
        tauri::WebviewUrl::External(url),
    )
    .title(APP_NAME)
    .decorations(false)
    .inner_size(1220., 790.)
    .min_inner_size(670., 440.)
    .build()?;
    Ok(())
}

pub fn routes() -> Router<HttpState> {
    Router::new()
        .route(
            "/",
            get(|| async {
                asset(
                    "text/html; charset=utf-8",
                    include_str!("../web/index.html"),
                )
            }),
        )
        .route(
            "/aqua.css",
            get(|| async { asset("text/css; charset=utf-8", include_str!("../web/aqua.css")) }),
        )
        .route(
            "/player.css",
            get(|| async { asset("text/css; charset=utf-8", include_str!("../web/player.css")) }),
        )
        .route(
            "/fonts/geist-latin.woff2",
            get(|| async {
                asset("font/woff2", &include_bytes!("../web/fonts/geist-latin.woff2")[..])
            }),
        )
        .route(
            "/fonts/geist-mono-latin.woff2",
            get(|| async {
                asset("font/woff2", &include_bytes!("../web/fonts/geist-mono-latin.woff2")[..])
            }),
        )
        .route(
            "/default-cover.webp",
            get(|| async {
                asset(
                    "image/webp",
                    &include_bytes!("../../../app/src/main/res/drawable/default_cover.webp")[..],
                )
            }),
        )
        .route(
            "/fflate.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_str!("../web/fflate.js"),
                )
            }),
        )
        .route(
            "/reader.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_str!("../web/reader.js"),
                )
            }),
        )
        .route(
            "/player.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_str!("../web/player.js"),
                )
            }),
        )
        .route(
            "/works.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_str!("../web/works.js"),
                )
            }),
        )
        .route(
            "/player-state.js",
            get(|| async {
                asset(
                    "text/javascript; charset=utf-8",
                    include_str!("../web/player-state.js"),
                )
            }),
        )
        .route("/player/peers", get(peers))
        .route("/player/peer/{resource}", get(peer_resource))
        .route("/translation/stats", get(translation_stats))
        .route("/translation/all", get(translation_all))
        .route("/intro/stats", get(intro_stats))
        .route("/intro/all", get(intro_all))
        .route("/player/sync", post(sync_resources))
        .route("/player/resource-version", get(resource_version))
        .route("/player/resource-lookup", post(resource_lookup))
        .route("/player/generate", post(generate))
        .route("/player/speech", post(speech))
}

fn asset(mime: &'static str, body: impl Into<Body>) -> Response {
    ([
        (header::CONTENT_TYPE, mime),
        (header::CONTENT_SECURITY_POLICY, "default-src 'self'; connect-src 'self' ipc: http://ipc.localhost; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; media-src 'self' blob:; img-src 'self' blob:"),
        (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
    ], body.into()).into_response()
}

type Failure = (StatusCode, &'static str);

fn internal(_: impl std::fmt::Display) -> Failure {
    (StatusCode::INTERNAL_SERVER_ERROR, "无法读取或保存资源")
}

#[derive(Clone, Serialize)]
struct Peer {
    id: String,
    name: String,
    address: String,
}

pub(crate) fn lan_address(address: &str) -> Option<SocketAddrV4> {
    let address: SocketAddrV4 = address.parse().ok()?;
    let ip = address.ip();
    (address.port() != 0 && (ip.is_private() || ip.is_link_local())).then_some(address)
}

type PeerMap = std::sync::Arc<Mutex<BTreeMap<String, (String, Peer)>>>;

fn discovered() -> &'static PeerMap {
    static PEERS: OnceLock<PeerMap> = OnceLock::new();
    PEERS.get_or_init(|| {
        let peers = PeerMap::default();
        let output = peers.clone();
        std::thread::spawn(move || {
            let Ok(daemon) = ServiceDaemon::new() else {
                return;
            };
            let Ok(events) = daemon.browse(SERVICE) else {
                return;
            };
            while let Ok(event) = events.recv() {
                let mut found = output.lock().unwrap_or_else(|err| err.into_inner());
                match event {
                    ServiceEvent::ServiceResolved(info) => {
                        let Some(id) = info.get_property_val_str("id") else {
                            continue;
                        };
                        let address = info
                            .get_addresses_v4()
                            .into_iter()
                            .map(|ip| SocketAddrV4::new(ip, info.get_port()).to_string())
                            .find(|address| lan_address(address).is_some());
                        if let Some(address) = address {
                            let name = info.get_property_val_str("name").unwrap_or(id).to_owned();
                            found.insert(
                                info.fullname.clone(),
                                (
                                    id.to_owned(),
                                    Peer {
                                        id: id.to_owned(),
                                        name,
                                        address,
                                    },
                                ),
                            );
                        }
                    }
                    ServiceEvent::ServiceRemoved(_, name) => {
                        found.remove(&name);
                    }
                    _ => {}
                }
            }
        });
        peers
    })
}

fn udp_peers(device_id: &str) -> Vec<(String, Peer)> {
    let Ok(socket) = UdpSocket::bind("0.0.0.0:0") else {
        return Vec::new();
    };
    if socket.set_broadcast(true).is_err()
        || socket
            .set_read_timeout(Some(Duration::from_millis(250)))
            .is_err()
    {
        return Vec::new();
    }
    let probe = json!({"v": 1, "t": "probe", "id": device_id}).to_string();
    let _ = socket.send_to(probe.as_bytes(), ("255.255.255.255", 47823));
    let mut peers = Vec::new();
    let mut buffer = [0; 4096];
    let deadline = Instant::now() + Duration::from_millis(350);
    while Instant::now() < deadline {
        let Ok((size, SocketAddr::V4(source))) = socket.recv_from(&mut buffer) else {
            break;
        };
        let Ok(offer) = serde_json::from_slice::<Value>(&buffer[..size]) else {
            continue;
        };
        if offer["v"] != 1 || offer["t"] != "offer" {
            continue;
        }
        let Some(id) = offer["id"]
            .as_str()
            .filter(|id| !id.is_empty() && *id != device_id)
        else {
            continue;
        };
        let Some(port) = offer["port"]
            .as_u64()
            .and_then(|port| u16::try_from(port).ok())
        else {
            continue;
        };
        let address = SocketAddrV4::new(*source.ip(), port).to_string();
        if lan_address(&address).is_some() {
            peers.push((
                id.to_owned(),
                Peer {
                    id: id.to_owned(),
                    address,
                    name: offer["name"].as_str().unwrap_or(id).to_owned(),
                },
            ));
        }
    }
    peers
}

async fn peers(State(state): State<HttpState>) -> Json<Vec<Peer>> {
    Json(find_peers(&state.info.device_id).await)
}

async fn find_peers(device_id: &str) -> Vec<Peer> {
    let mut result: BTreeMap<String, Peer> = discovered()
        .lock()
        .unwrap_or_else(|err| err.into_inner())
        .values()
        .filter(|(id, _)| id != device_id)
        .cloned()
        .collect();
    let id = device_id.to_owned();
    for (id, peer) in tokio::task::spawn_blocking(move || udp_peers(&id))
        .await
        .unwrap_or_default()
    {
        result.entry(id).or_insert(peer);
    }
    result.into_values().collect()
}

fn client() -> &'static reqwest::Client {
    static CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(4))
            .read_timeout(Duration::from_secs(25))
            .build()
            .expect("HTTP client")
    })
}

mod peer_cover;

const BAD_PEER: Failure = (StatusCode::BAD_GATEWAY, "无法连接媒体库，或对方返回了错误");

async fn peer_resource(
    State(state): State<HttpState>,
    Path(resource): Path<String>,
    Query(mut query): Query<HashMap<String, String>>,
    headers: HeaderMap,
) -> Result<Response, Failure> {
    let address = query
        .remove("peer")
        .and_then(|peer| lan_address(&peer))
        .ok_or((StatusCode::BAD_REQUEST, "请输入局域网 IPv4 地址和端口"))?;
    if resource == "library" {
        return peer_library(
            state,
            address,
            query.remove("device"),
            query.contains_key("refresh"),
            query.contains_key("cached"),
        )
        .await;
    }
    if resource == "book-cover" {
        let path = query.get("path").ok_or((StatusCode::BAD_REQUEST, "缺少图书路径"))?;
        return match peer_cover::load(address, path).await {
            Some((mime, data)) => Ok(([(header::CONTENT_TYPE, mime)], data).into_response()),
            None => Err((StatusCode::NOT_FOUND, "没有可用的图书封面")),
        };
    }
    let (path, parameters): (&str, &[&str]) = match resource.as_str() {
        "music" => ("/media/music", &["id"]),
        "audiobook" => ("/media/audiobook", &["path"]),
        "art" => ("/media/songart", &["id"]),
        "ebook" => ("/media/ebook", &["path", "reader"]),
        "book-search" => ("/library/ebook/search", &["rootKey", "q", "limit"]),
        "book-random" => ("/library/ebook/random", &["rootKey", "count"]),
        _ => return Err((StatusCode::NOT_FOUND, "未知媒体资源")),
    };
    let mut request = client().get(format!("http://{address}{path}"));
    for key in parameters {
        if let Some(value) = query.get(*key) {
            request = request.query(&[(key, value)]);
        }
    }
    if let Some(range) = headers.get(header::RANGE) {
        request = request.header(header::RANGE, range);
    }
    let upstream_error = || {
        if resource == "art" {
            Ok((
                BAD_PEER.0,
                [(header::CACHE_CONTROL, "no-store")],
                BAD_PEER.1,
            )
                .into_response())
        } else {
            Err(BAD_PEER)
        }
    };
    let Ok(upstream) = request.send().await else {
        return upstream_error();
    };
    let status = upstream.status();
    if !status.is_success() && status != StatusCode::RANGE_NOT_SATISFIABLE {
        return upstream_error();
    }
    let upstream_headers = upstream.headers().clone();
    let mut response = Response::new(Body::from_stream(upstream.bytes_stream()));
    *response.status_mut() = status;
    let mime = match resource.as_str() {
        "library" | "book-search" | "book-random" => "application/json",
        "art" => "image/jpeg",
        _ => "application/octet-stream",
    };
    response
        .headers_mut()
        .insert(header::CONTENT_TYPE, header::HeaderValue::from_static(mime));
    // Accept only passive media types from peers on the player origin.
    if let Some(value) = upstream_headers.get(header::CONTENT_TYPE) {
        let passive = value.to_str().is_ok_and(|mime| {
            mime.starts_with("audio/")
                || matches!(
                    mime,
                    "image/jpeg" | "image/png" | "image/webp" | "image/avif" | "image/gif"
                )
        });
        if matches!(resource.as_str(), "art" | "music" | "audiobook") && passive {
            response
                .headers_mut()
                .insert(header::CONTENT_TYPE, value.clone());
        }
    }
    if resource == "art" {
        response.headers_mut().insert(
            header::CACHE_CONTROL,
            header::HeaderValue::from_static("no-store"),
        );
    }
    if resource == "ebook" {
        response.headers_mut().insert(
            header::CONTENT_DISPOSITION,
            header::HeaderValue::from_static("attachment"),
        );
    }
    for key in [
        header::ACCEPT_RANGES,
        header::CONTENT_RANGE,
        header::CONTENT_LENGTH,
    ] {
        if let Some(value) = upstream_headers.get(&key) {
            response.headers_mut().insert(key, value.clone());
        }
    }
    response.headers_mut().insert(
        header::X_CONTENT_TYPE_OPTIONS,
        header::HeaderValue::from_static("nosniff"),
    );
    Ok(response)
}

async fn peer_library(
    state: HttpState,
    address: SocketAddrV4,
    expected: Option<String>,
    refresh: bool,
    prefer_cache: bool,
) -> Result<Response, Failure> {
    let discovered_id = discovered()
        .lock()
        .unwrap_or_else(|err| err.into_inner())
        .values()
        .find(|(_, peer)| peer.address == address.to_string())
        .map(|(id, _)| id.clone());
    let device = expected.clone().or(discovered_id.clone());
    let directory = state.cache_dir.clone();
    let key = device.clone();
    let cached = tokio::task::spawn_blocking(move || {
        crate::peer_catalog::read(&directory, address, key.as_deref())
    })
    .await
    .ok()
    .and_then(Result::ok)
    .flatten();
    let library_response = |snapshot, status| {
        (
            [
                (header::CACHE_CONTROL, "no-store"),
                (header::HeaderName::from_static("x-pod-catalog"), status),
            ],
            Json(snapshot),
        )
            .into_response()
    };

    if prefer_cache && !refresh {
        if let Some(catalog) = &cached {
            return Ok(library_response(catalog.snapshot.clone(), "cached"));
        }
    }
    if !refresh && discovered_id.as_ref() == cached.as_ref().map(|catalog| &catalog.id) {
        if let Some(catalog) = &cached {
            let version_request = async {
                let mut response = client()
                    .get(format!("http://{address}/library/version"))
                    .timeout(Duration::from_secs(2))
                    .send()
                    .await
                    .ok()?
                    .error_for_status()
                    .ok()?;
                let mut bytes = Vec::new();
                while let Some(chunk) = response.chunk().await.ok()? {
                    if bytes.len() + chunk.len() > 16 * 1024 {
                        return None;
                    }
                    bytes.extend_from_slice(&chunk);
                }
                serde_json::from_slice::<Value>(&bytes).ok()?["version"].as_i64()
            };
            if let Some(version) = version_request.await {
                if catalog.version == Some(version) {
                    return Ok(library_response(cached.unwrap().snapshot, "current"));
                }
            }
        }
    }
    let fetch = async {
        let mut response = client()
            .get(format!("http://{address}/library/all"))
            .timeout(Duration::from_secs(25))
            .send()
            .await
            .ok()?
            .error_for_status()
            .ok()?;
        let mut bytes = Vec::new();
        while let Some(chunk) = response.chunk().await.ok()? {
            if bytes.len() + chunk.len() > 128 * 1024 * 1024 {
                return None;
            }
            bytes.extend_from_slice(&chunk);
        }
        let snapshot: Value = serde_json::from_slice(&bytes).ok()?;
        let id = snapshot["deviceId"].as_str().filter(|id| !id.is_empty());
        (snapshot["music"].is_array()
            && expected.as_deref().is_none_or(|wanted| id == Some(wanted)))
        .then_some(snapshot)
    };
    if let Some(snapshot) = fetch.await {
        let directory = state.cache_dir;
        let copy = snapshot.clone();
        let _ = tokio::task::spawn_blocking(move || {
            crate::peer_catalog::replace(&directory, address, expected.as_deref(), &copy)
        })
        .await;
        return Ok(library_response(snapshot, "updated"));
    }
    cached
        .map(|catalog| library_response(catalog.snapshot, "offline"))
        .ok_or(BAD_PEER)
}

#[derive(Deserialize)]
struct Language {
    lang: String,
}

const TRANSLATION: &str = "translation";
const INTRO: &str = "intro";

fn read_entries(state: &HttpState, kind: &str, lang: &str) -> Result<Vec<Value>, Failure> {
    let conn = state.db.lock();
    let mut stmt = conn
        .prepare("SELECT entry FROM player_resources WHERE kind=?1 AND lang=?2 ORDER BY identity")
        .map_err(internal)?;
    let rows = stmt
        .query_map(params![kind, lang], |row| row.get::<_, String>(0))
        .map_err(internal)?;
    rows.map(|row| serde_json::from_str(&row.map_err(internal)?).map_err(internal))
        .collect()
}

fn payload(state: &HttpState, kind: &str, lang: &str, all: bool) -> Result<Json<Value>, Failure> {
    let mut body = json!({"v": 1, "deviceId": state.info.device_id});
    if kind == TRANSLATION {
        body["lang"] = json!(lang);
    }
    if all {
        let entries = read_entries(state, kind, lang)?;
        body["count"] = json!(entries.len());
        body["entries"] = json!(entries);
    } else {
        let conn = state.db.lock();
        let (count, detailed): (i64, i64) = conn.query_row(
            "SELECT count(*), count(CASE WHEN kind='intro' AND json_extract(entry, '$.k')='detailed' THEN 1 END)
             FROM player_resources WHERE kind=?1 AND lang=?2",
            params![kind, lang], |row| Ok((row.get(0)?, row.get(1)?)),
        ).map_err(internal)?;
        body["count"] = json!(count);
        if kind == TRANSLATION {
            body["total"] = json!(count);
        } else {
            body["detailed"] = json!(detailed);
            body["brief"] = json!(count - detailed);
        }
    }
    Ok(Json(body))
}

async fn translation_stats(
    State(state): State<HttpState>,
    Query(query): Query<Language>,
) -> Result<Json<Value>, Failure> {
    payload(&state, TRANSLATION, &query.lang, false)
}
async fn translation_all(
    State(state): State<HttpState>,
    Query(query): Query<Language>,
) -> Result<Json<Value>, Failure> {
    payload(&state, TRANSLATION, &query.lang, true)
}
async fn intro_stats(State(state): State<HttpState>) -> Result<Json<Value>, Failure> {
    payload(&state, INTRO, "", false)
}
async fn intro_all(State(state): State<HttpState>) -> Result<Json<Value>, Failure> {
    payload(&state, INTRO, "", true)
}

fn entry_key(kind: &str, entry: &Value) -> Option<String> {
    let text = |key: &str| {
        entry
            .get(key)?
            .as_str()
            .filter(|text| !text.trim().is_empty())
    };
    let title = text("t")?;
    if kind == TRANSLATION {
        text("s").map(str::to_owned)
    } else {
        let kind = text("k").filter(|kind| matches!(*kind, "brief" | "detailed"))?;
        text("c")?;
        Some(json!([kind, text("i").unwrap_or(title)]).to_string())
    }
}

fn store_entries(
    state: &HttpState,
    kind: &str,
    lang: &str,
    entries: &[Value],
) -> Result<usize, Failure> {
    let mut conn = state.db.lock();
    let transaction = conn.transaction().map_err(internal)?;
    let mut added = 0;
    {
        let mut insert = transaction.prepare(
            "INSERT OR IGNORE INTO player_resources(kind, lang, identity, entry) VALUES(?1, ?2, ?3, ?4)"
        ).map_err(internal)?;
        for entry in entries {
            if let Some(key) = entry_key(kind, entry) {
                added += insert
                    .execute(params![kind, lang, key, entry.to_string()])
                    .map_err(internal)?;
            }
        }
    }
    transaction.commit().map_err(internal)?;
    if added != 0 {
        RESOURCE_REVISION.fetch_add(1, Ordering::Relaxed);
    }
    Ok(added)
}

// Browser UI mutations are limited to requests from the served player origin.
fn player_origin(headers: &HeaderMap) -> Result<(), Failure> {
    let origin = headers
        .get(header::ORIGIN)
        .and_then(|value| value.to_str().ok());
    let host = headers
        .get(header::HOST)
        .and_then(|value| value.to_str().ok());
    if origin
        .zip(host)
        .is_some_and(|(origin, host)| origin == format!("http://{host}"))
    {
        Ok(())
    } else {
        Err((StatusCode::FORBIDDEN, "请从播放器页面执行此操作"))
    }
}

#[derive(Deserialize)]
struct SyncRequest {
    peer: String,
    lang: String,
}

async fn pull(
    address: SocketAddrV4,
    kind: &str,
    lang: &str,
) -> Result<Option<Vec<Value>>, Failure> {
    let response = client()
        .get(format!("http://{address}/{kind}/all"))
        .query(&[("lang", lang)])
        .send()
        .await
        .map_err(|_| BAD_PEER)?;
    if matches!(
        response.status(),
        StatusCode::NOT_FOUND | StatusCode::NOT_IMPLEMENTED
    ) {
        return Ok(None);
    }
    let mut response = response.error_for_status().map_err(|_| BAD_PEER)?;
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| BAD_PEER)? {
        if bytes.len() + chunk.len() > 64 * 1024 * 1024 {
            return Err(BAD_PEER);
        }
        bytes.extend_from_slice(&chunk);
    }
    let mut body: Value = serde_json::from_slice(&bytes).map_err(|_| BAD_PEER)?;
    let other_lang = body["lang"].as_str().unwrap_or_default();
    if body["v"] != 1 || (kind == TRANSLATION && !other_lang.is_empty() && other_lang != lang) {
        return Err(BAD_PEER);
    }
    match body["entries"].take() {
        Value::Array(entries) => Ok(Some(entries)),
        _ => Err(BAD_PEER),
    }
}

async fn peer_resource_count(address: SocketAddrV4, kind: &str, lang: &str) -> Option<u64> {
    let response = client()
        .get(format!("http://{address}/{kind}/stats"))
        .query(&[("lang", lang)])
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .ok()?;
    let mut response = response.error_for_status().ok()?;
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.ok()? {
        if bytes.len() + chunk.len() > 16 * 1024 {
            return None;
        }
        bytes.extend_from_slice(&chunk);
    }
    let body: Value = serde_json::from_slice(&bytes).ok()?;
    let remote_lang = body["lang"].as_str().unwrap_or_default();
    if body["v"] != 1 || (kind == TRANSLATION && !remote_lang.is_empty() && remote_lang != lang) {
        return None;
    }
    body["count"].as_u64()
}

async fn sync_from_peer(
    state: &HttpState,
    address: SocketAddrV4,
    kind: &str,
    lang: &str,
    last: Option<u64>,
) -> Option<u64> {
    let count = peer_resource_count(address, kind, lang).await?;
    if count == 0 || last.is_some_and(|previous| previous == count) {
        return Some(count);
    }
    let entries = tokio::time::timeout(Duration::from_secs(35), pull(address, kind, lang))
        .await
        .ok()?
        .ok()??;
    let state = state.clone();
    let lang = lang.to_owned();
    let kind = kind.to_owned();
    tokio::task::spawn_blocking(move || store_entries(&state, &kind, &lang, &entries))
        .await
        .ok()?
        .ok()?;
    Some(count)
}

pub async fn sync_lan_resources(state: HttpState) {
    let mut timer = tokio::time::interval(Duration::from_secs(30));
    timer.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut pulled = HashMap::new();
    loop {
        timer.tick().await;
        let peers = find_peers(&state.info.device_id).await;
        let languages = {
            let mut active = ACTIVE_LANGUAGES
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            active.retain(|(_, active_at)| active_at.elapsed() < Duration::from_secs(600));
            let mut languages = vec![DEFAULT_LANGUAGE.to_owned()];
            languages.extend(active.iter().map(|(lang, _)| lang.clone()));
            languages
        };
        pulled.retain(|(id, lang): &(String, String), _| {
            peers.iter().any(|peer| peer.id == *id) && (lang.is_empty() || languages.contains(lang))
        });
        for peer in peers {
            let Some(address) = lan_address(&peer.address) else {
                continue;
            };
            for (kind, lang) in std::iter::once((INTRO, ""))
                .chain(languages.iter().map(|lang| (TRANSLATION, lang.as_str())))
            {
                let key = (peer.id.clone(), lang.to_owned());
                if let Some(count) =
                    sync_from_peer(&state, address, kind, lang, pulled.get(&key).copied()).await
                {
                    pulled.insert(key, count);
                }
            }
        }
    }
}

async fn resource_version() -> Json<u64> {
    Json(RESOURCE_REVISION.load(Ordering::Relaxed))
}

#[derive(Deserialize)]
struct ResourceLookup {
    lang: String,
    #[serde(default)]
    texts: Vec<String>,
    intro: Option<String>,
    #[serde(default)]
    composed: Vec<[String; 3]>,
    work: Option<work::Work>,
}

fn cached_intro(
    conn: &rusqlite::Connection,
    title: &str,
    kind: Option<&str>,
) -> rusqlite::Result<Option<String>> {
    conn.query_row(
        "SELECT entry FROM player_resources WHERE kind='intro' AND lang=''
         AND (?2 IS NULL OR json_extract(entry, '$.k')=?2)
         AND (json_extract(entry, '$.t')=?1 OR json_extract(entry, '$.rt')=?1)
         ORDER BY json_extract(entry, '$.t')=?1 DESC, json_extract(entry, '$.k')='detailed' DESC, identity LIMIT 1",
        params![title, kind], |row| row.get(0),
    ).optional()
}

// Like SongTranslationController.resolveComposed, keep the two reusable
// translations and publish the joined title for clients without album context.
fn compose_translations(
    state: &HttpState,
    lang: &str,
    titles: &[[String; 3]],
) -> Result<(), Failure> {
    if titles.is_empty() {
        return Ok(());
    }
    let mut conn = state.db.lock();
    let tx = conn.transaction().map_err(internal)?;
    let mut added = 0;
    {
        let mut insert = tx
            .prepare(
                "INSERT OR IGNORE INTO player_resources(kind,lang,identity,entry)
             SELECT 'translation',?1,?2,json_object('s',?2,'t',
               trim(json_extract(a.entry,'$.t')) || ' ' || trim(json_extract(b.entry,'$.t')))
             FROM player_resources a JOIN player_resources b ON a.kind=b.kind AND a.lang=b.lang
             WHERE a.kind='translation' AND a.lang=?1 AND a.identity=?3 AND b.identity=?4",
            )
            .map_err(internal)?;
        for [full, major, minor] in titles.iter().take(1024) {
            if [full, major, minor]
                .iter()
                .any(|s| s.trim().is_empty() || s.encode_utf16().count() > 300)
            {
                continue;
            }
            added += insert
                .execute(params![lang, full.trim(), major.trim(), minor.trim()])
                .map_err(internal)?;
        }
    }
    tx.commit().map_err(internal)?;
    if added > 0 {
        RESOURCE_REVISION.fetch_add(1, Ordering::Relaxed);
    }
    Ok(())
}

async fn resource_lookup(
    State(state): State<HttpState>,
    headers: HeaderMap,
    Json(input): Json<ResourceLookup>,
) -> Result<Json<Value>, Failure> {
    player_origin(&headers)?;
    let settings = crate::llm::llm_settings().ok();
    let lang = settings
        .as_ref()
        .map(|config| config.language.trim())
        .filter(|language| !language.is_empty())
        .unwrap_or(input.lang.trim());
    if !input.texts.is_empty()
        && !lang.is_empty()
        && lang != DEFAULT_LANGUAGE
        && lang.chars().count() <= 35
    {
        let mut active = ACTIVE_LANGUAGES
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        active.retain(|(existing, _)| existing != lang);
        if active.len() == 8 {
            active.remove(0);
        }
        active.push((lang.to_owned(), Instant::now()));
    }
    compose_translations(&state, lang, &input.composed)?;
    let conn = state.db.lock();
    let mut translations = BTreeMap::new();
    let mut stmt = conn.prepare(
        "SELECT json_extract(entry, '$.t') FROM player_resources WHERE kind='translation' AND lang=?1 AND identity=?2"
    ).map_err(internal)?;
    for text in input.texts.iter().take(1024) {
        let text = text.trim();
        if text.is_empty() || text.chars().count() > 4000 {
            continue;
        }
        let result: Option<String> = stmt
            .query_row(params![lang, text], |row| row.get(0))
            .optional()
            .map_err(internal)?;
        if let Some(value) = result {
            translations.insert(text, value);
        }
    }
    let intro = if let Some(work) = input.work {
        Some(work.lookup(&conn)?.combined())
    } else {
        input
            .intro
            .as_deref()
            .filter(|title| !title.trim().is_empty())
            .map(|title| cached_intro(&conn, title.trim(), None))
            .transpose()
            .map_err(internal)?
            .flatten()
            .map(|entry| serde_json::from_str::<Value>(&entry))
            .transpose()
            .map_err(internal)?
    };
    Ok(Json(json!({
        "translations": translations, "intro": intro,
        "revision": RESOURCE_REVISION.load(Ordering::Relaxed),
        "language": lang,
        "canGenerate": settings.clone().and_then(crate::llm::active).is_some(),
    })))
}

async fn sync_resources(
    State(state): State<HttpState>,
    headers: HeaderMap,
    Json(input): Json<SyncRequest>,
) -> Result<Json<Value>, Failure> {
    player_origin(&headers)?;
    let address = lan_address(&input.peer).ok_or((StatusCode::BAD_REQUEST, "无效的局域网地址"))?;
    let (translation, intro) = tokio::join!(
        pull(address, TRANSLATION, &input.lang),
        pull(address, INTRO, "")
    );
    let summarize = |result: Result<Option<Vec<Value>>, Failure>, kind, lang| match result {
        Ok(Some(entries)) => match store_entries(&state, kind, lang, &entries) {
            Ok(added) => json!({"added": added}),
            Err(_) => json!({"error": "无法保存资源"}),
        },
        Ok(None) => json!({"error": "对端未共享"}),
        Err(_) => json!({"error": "同步失败"}),
    };
    Ok(Json(json!({
        "translation": summarize(translation, TRANSLATION, &input.lang),
        "intro": summarize(intro, INTRO, ""),
    })))
}

#[derive(Deserialize)]
struct GenerateRequest {
    kind: String,
    lang: String,
    text: String,
    composed: Option<[String; 3]>,
    work: Option<work::Work>,
}

async fn generate(
    State(state): State<HttpState>,
    headers: HeaderMap,
    Json(input): Json<GenerateRequest>,
) -> Result<Json<Value>, Failure> {
    player_origin(&headers)?;
    let text = input.text.trim();
    if text.is_empty()
        || text.chars().count() > 4000
        || !matches!(input.kind.as_str(), TRANSLATION | INTRO)
    {
        return Err((StatusCode::BAD_REQUEST, "请输入 1–4000 字"));
    }
    let lang = input.lang.trim();
    if input.kind == TRANSLATION {
        let cached: Option<String> = state.db.lock().query_row(
            "SELECT entry FROM player_resources WHERE kind='translation' AND lang=?1 AND identity=?2",
            params![lang, text], |row| row.get(0),
        ).optional().map_err(internal)?;
        if let Some(entry) = cached {
            return Ok(Json(serde_json::from_str(&entry).map_err(internal)?));
        }
    }
    let config = crate::llm::llm_settings()
        .ok()
        .and_then(crate::llm::active)
        .ok_or((StatusCode::SERVICE_UNAVAILABLE, "请在设置中配置 LLM"))?;
    let _permit = GENERATION
        .try_acquire()
        .map_err(|_| (StatusCode::TOO_MANY_REQUESTS, "正在生成资源，请稍后再试"))?;
    if input.kind == INTRO {
        let work = input
            .work
            .ok_or((StatusCode::BAD_REQUEST, "缺少作品信息"))?;
        return Ok(Json(work.generate(&state, &config).await?));
    }
    let request = json!({"kind": TRANSLATION, "lang": lang, "text": text, "config":config});
    let output = run_worker("generate", request).await?;
    let content = String::from_utf8(output).map_err(internal)?;
    let entry = json!({"s":text,"t":content});
    store_entries(&state, &input.kind, lang, std::slice::from_ref(&entry))?;
    compose_translations(&state, lang, input.composed.as_slice())?;
    Ok(Json(entry))
}

#[derive(Deserialize)]
struct SpeechRequest {
    text: String,
}

async fn speech(headers: HeaderMap, Json(input): Json<SpeechRequest>) -> Result<Response, Failure> {
    player_origin(&headers)?;
    if input.text.trim().is_empty() || input.text.chars().count() > 8000 {
        return Err((StatusCode::BAD_REQUEST, "请输入 1–8000 字"));
    }
    if std::env::var_os("POD_XIAOXIAO_LICENSE").is_none() {
        return Err((
            StatusCode::SERVICE_UNAVAILABLE,
            "请为桌面服务配置晓晓离线语音的 POD_XIAOXIAO_LICENSE",
        ));
    }
    let _permit = SPEECH
        .try_acquire()
        .map_err(|_| (StatusCode::TOO_MANY_REQUESTS, "晓晓正在合成，请稍后再试"))?;
    let output = run_worker(
        "speech",
        json!({"text": input.text, "voiceDir": VOICE_DIR.get()}),
    )
    .await?;
    Ok(([(header::CONTENT_TYPE, "audio/wav")], output).into_response())
}

#[tauri::command]
pub async fn test_llm(config: crate::llm::Config) -> Result<(), String> {
    config.validate()?;
    if config.url.is_empty() {
        return Err("请先填写服务地址和模型".into());
    }
    run_worker("generate", json!({"kind":"test","config":config}))
        .await
        .map(|_| ())
        .map_err(|(_, message)| message.to_owned())
}

async fn run_worker(mode: &'static str, request: Value) -> Result<Vec<u8>, Failure> {
    let python = std::env::var_os("POD_PYTHON")
        .unwrap_or_else(|| if cfg!(windows) { "python" } else { "python3" }.into());
    let mut command = Command::new(python);
    #[cfg(windows)]
    command.creation_flags(0x08000000); // CREATE_NO_WINDOW
    let mut child = command
        .args(["-c", include_str!("../web/worker.py"), mode])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::inherit())
        .kill_on_drop(true)
        .spawn()
        .map_err(|_| {
            (
                StatusCode::SERVICE_UNAVAILABLE,
                "无法启动桌面 Python 运行时",
            )
        })?;
    let mut stdin = child.stdin.take().expect("piped stdin");
    let result = tokio::time::timeout(Duration::from_secs(90), async move {
        let data = request.to_string();
        let (write, output) = tokio::join!(
            async move { stdin.write_all(data.as_bytes()).await },
            child.wait_with_output()
        );
        write?;
        output
    })
    .await
    .map_err(|_| (StatusCode::GATEWAY_TIMEOUT, "桌面服务处理超时"))?
    .map_err(internal)?;
    if !result.status.success() || result.stdout.is_empty() {
        return Err((
            StatusCode::BAD_GATEWAY,
            "桌面服务处理失败，请检查运行日志和配置",
        ));
    }
    Ok(result.stdout)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::http::Request;
    use std::sync::Arc;
    use tower::ServiceExt;

    fn test_state() -> HttpState {
        let dir = std::env::temp_dir().join(format!("pod-player-{}", uuid::Uuid::new_v4()));
        let (sender, _) = tokio::sync::mpsc::unbounded_channel();
        HttpState {
            db: Arc::new(crate::db::Db::open(&dir.join("library.db")).unwrap()),
            info: Arc::new(crate::models::ServerInfo {
                device_id: "desktop".into(),
                device_name: "Desktop Test".into(),
                port: 8080,
                started_at: 0,
            }),
            cache_dir: dir.clone(),
            pairing: Arc::new(crate::relay_pairing::PairingState::new(sender)),
            feed: Arc::new(crate::ebook_feed::FeedService::new(dir.clone(), &dir)),
        }
    }

    #[test]
    fn compose_and_export_translations() {
        let state = test_state();
        let titles = [["Suite - II".to_owned(), "Suite".to_owned(), "II".to_owned()]];
        store_entries(
            &state,
            TRANSLATION,
            "简体中文",
            &[
                json!({"s":"Suite","t":"组曲"}),
                json!({"s":"II","t":"第二乐章"}),
            ],
        )
        .unwrap();
        for lang in ["English", "简体中文", "简体中文"] {
            compose_translations(&state, lang, &titles).unwrap();
        }
        let Json(sync) = payload(&state, TRANSLATION, "简体中文", true).unwrap();
        assert_eq!(sync["count"], 3);
        assert!(sync["entries"]
            .as_array()
            .unwrap()
            .contains(&json!({"s":"Suite - II","t":"组曲 第二乐章"})));
        assert!(read_entries(&state, TRANSLATION, "English")
            .unwrap()
            .is_empty());
        let dir = state.cache_dir.clone();
        drop(state);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn generate_work_and_sync_android_entries() {
        let state = test_state();
        let mock = Router::new().route("/chat/completions", post(|Json(body):Json<Value>| async move {
            let input: Value = serde_json::from_str(body["messages"][1]["content"].as_str().unwrap()).unwrap();
            assert_eq!(input["composition"]["title"], "Suite No. 1");
            assert_eq!(input["need_composition"], true);
            let moves = input["movements"].as_array().unwrap();
            assert_eq!(moves.len(),2);
            let mut result = json!({"composition":[{"type":"era","text":"背景"},{"type":"composer","text":"作曲家"},{"type":"work_series","text":"组曲"}],"movements":{}});
            for item in moves {
                result["movements"][item["id"].as_str().unwrap()] = item["title"].clone();
            }
            Json(json!({"choices":[{"message":{"content":result.to_string()}}]}))
        }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let config = crate::llm::Config {
            url: format!("http://{}/chat/completions", listener.local_addr().unwrap()),
            model: "mock".into(),
            ..Default::default()
        };
        let server = tokio::spawn(async move { axum::serve(listener, mock).await.unwrap() });
        let mut input = json!({"device":"desktop","major":"Suite No. 1","index":1,"tracks":[
            {"title":"Suite No. 1 I","minor":"I","artist":"A & B","album":"Album","id":"1"},
            {"title":"Suite No. 1 II","minor":"II","artist":"A & B","album":"Album","id":"2"}
        ]});
        let work: work::Work = serde_json::from_value(input.clone()).unwrap();
        let result = work.generate(&state, &config).await.unwrap();
        server.abort();
        assert_eq!(result["c"], "背景\n作曲家\n组曲\nII");
        assert_eq!(
            result["work"],
            "ff03a3eaa097f093de5be71d5102417f5b5d79b9c14245f15a44288a0c1e1116"
        );
        let Json(sync) = payload(&state, INTRO, "", true).unwrap();
        assert_eq!(sync["count"], 3);
        let entries = sync["entries"].as_array().unwrap();
        let second = entries.iter().find(|e| e["mi"] == 1).unwrap();
        assert_eq!(
            second["i"],
            "68a49ce3e0eb56b48a06c606de4f4434bff564add4f31030732e5d4916c61bb2"
        );
        assert_eq!(second["mt"], "II");
        assert_eq!(second["rt"], "Suite No. 1");
        let other = test_state();
        store_entries(&other, INTRO, "", entries).unwrap();
        input["index"] = json!(0);
        let first: work::Work = serde_json::from_value(input.clone()).unwrap();
        assert_eq!(
            first.generate(&other, &config).await.unwrap()["movement"],
            "I"
        );
        input["tracks"][0]["artist"] = json!("Another artist");
        let different: work::Work = serde_json::from_value(input).unwrap();
        assert!(different
            .lookup(&other.db.lock())
            .unwrap()
            .combined()
            .is_null());
        for db in [state, other] {
            let dir = db.cache_dir.clone();
            drop(db);
            std::fs::remove_dir_all(dir).unwrap();
        }
    }

    #[tokio::test]
    async fn android_resources_merge_and_round_trip() {
        let state = test_state();
        let dir = state.cache_dir.clone();
        let downloads = Arc::new(AtomicU64::new(0));
        let translation_downloads = downloads.clone();
        let android = Router::new()
            .route("/translation/stats", get(|| async {
                Json(json!({"v": 1, "lang": "简体中文", "count": 2}))
            }))
            .route("/intro/stats", get(|| async { Json(json!({"v": 1, "count": 1})) }))
            .route("/translation/all", get(move || async move {
                translation_downloads.fetch_add(1, Ordering::Relaxed);
                Json(json!({"v": 1, "deviceId": "android", "lang": "简体中文", "count": 2,
                    "entries": [{"s": "Bonjour", "t": "对端译文"}, {"s": "Bonsoir", "t": "晚上好"}]}))
            }))
            .route("/intro/all", get(|| async {
                Json(json!({"v": 1, "deviceId": "android", "count": 1, "entries": [
                    {"t": "奏鸣曲", "k": "detailed", "c": "第一乐章", "m": "model",
                     "s": "[{\"text\":\"第一乐章\"}]", "i": "work-1"}
                ]}))
            }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let SocketAddr::V4(address) = listener.local_addr().unwrap() else {
            unreachable!()
        };
        let server = tokio::spawn(async move { axum::serve(listener, android).await.unwrap() });

        store_entries(
            &state,
            TRANSLATION,
            "简体中文",
            &[json!({"s": "Bonjour", "t": "本机译文"})],
        )
        .unwrap();
        for (kind, lang, count) in [(TRANSLATION, "简体中文", 2), (INTRO, "", 1)] {
            let last = sync_from_peer(&state, address, kind, lang, None).await;
            assert_eq!(last, Some(count));
            assert_eq!(
                sync_from_peer(&state, address, kind, lang, last).await,
                last
            );
            let Json(full) = payload(&state, kind, lang, true).unwrap();
            assert_eq!(full["v"], 1);
            assert_eq!(full["count"], count);
        }

        assert_eq!(downloads.load(Ordering::Relaxed), 1);
        let app = routes().with_state(state.clone());
        let response = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/translation/all?lang=%E7%AE%80%E4%BD%93%E4%B8%AD%E6%96%87")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let bytes = axum::body::to_bytes(response.into_body(), 4096)
            .await
            .unwrap();
        let wire: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(wire["entries"][0]["t"], "本机译文");
        assert_eq!(wire["entries"][1]["t"], "晚上好");
        let response = app
            .oneshot(
                Request::post("/player/resource-lookup")
                    .header(header::HOST, "localhost")
                    .header(header::ORIGIN, "http://localhost")
                    .header(header::CONTENT_TYPE, "application/json")
                    .body(Body::from(
                        json!({"lang": "简体中文", "texts": ["Bonsoir"], "intro": "奏鸣曲"})
                            .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        let bytes = axum::body::to_bytes(response.into_body(), 4096)
            .await
            .unwrap();
        let lookup: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(lookup["translations"]["Bonsoir"], "晚上好");
        assert_eq!(lookup["intro"]["c"], "第一乐章");
        let Json(intros) = payload(&state, INTRO, "", false).unwrap();
        assert_eq!(intros["detailed"], 1);
        assert_eq!(intros["brief"], 0);
        assert_eq!(read_entries(&state, INTRO, "").unwrap()[0]["i"], "work-1");

        server.abort();
        drop(state);
        std::fs::remove_dir_all(dir).unwrap();
    }
}

//! Receiving credentials are independent of the local host identity and grants.
mod content;
mod link;
use crate::{models::now_ms, relay_pairing::PairResponse};
use anyhow::{anyhow, ensure, Result};
use axum::{
    extract::{ConnectInfo, Path, Query, State},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use pod_relay_protocol::{crypto, msg::Msg};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    fs,
    io::{Read, Write},
    net::SocketAddr,
    path::{Path as FilePath, PathBuf},
    sync::Arc,
    time::Duration,
};
use tauri_plugin_dialog::DialogExt;
use tokio::sync::Mutex;

struct Client {
    pair: PairResponse,
    master: [u8; 32],
    link: link::Link,
    snapshot: Mutex<Option<([u8; 8], i64, axum::body::Bytes)>>,
    stopped: tokio_util::sync::CancellationToken,
}

impl Client {
    fn new(pair: PairResponse) -> Result<Self> {
        ensure!(
            pair.version == 2
                && !pair.device_id.is_empty()
                && !pair.relay.addr.is_empty()
                && !pair.relay.fingerprint.is_empty(),
            "配对信息不完整或版本不兼容"
        );
        let master = crate::relay_host::decode_key(&pair.media_key_b64)?;
        let id = crypto::key_id(&master);
        ensure!(pair.key_id == 0 || id == pair.key_id, "媒体密钥不匹配");
        let link = link::Link::new(&pair, id)?;
        Ok(Self {
            pair,
            master,
            link,
            snapshot: Mutex::new(None),
            stopped: Default::default(),
        })
    }
    fn source(&self) -> Value {
        json!({
            "name": format!("{} · 公网中继", self.pair.device_name),
            "address": format!("relay:{}", self.pair.device_id),
        })
    }
    async fn call(&self, msg: Msg) -> Result<Msg> {
        tokio::select! {
            biased;
            _ = self.stopped.cancelled() => Err(anyhow!("已解除配对")),
            result = self.link.call(msg) => result
        }
    }
}

fn remote_pair(code: &str) -> Result<PairResponse> {
    #[derive(Deserialize)]
    struct Bundle {
        #[serde(rename = "expiresAt")]
        expires: i64,
        #[serde(flatten)]
        pair: PairResponse,
    }
    let data = code
        .strip_prefix("podrelay://remote?v=1&d=")
        .ok_or_else(|| anyhow!("请粘贴提供端生成的远程配对字符串"))?;
    ensure!(data.len() < 65536, "配对字符串过长");
    let bytes = URL_SAFE_NO_PAD.decode(data)?;
    let reader = flate2::read::GzDecoder::new(bytes.as_slice()).take(65536);
    let bundle: Bundle =
        serde_json::from_reader(reader).map_err(|_| anyhow!("配对字符串损坏或不完整"))?;
    ensure!(bundle.expires > now_ms(), "配对字符串已过期，请重新生成");
    Ok(bundle.pair)
}

async fn lan_pair(code: &str, name: &str) -> Result<PairResponse> {
    let uri = reqwest::Url::parse(code)?;
    let params: HashMap<_, _> = uri.query_pairs().into_owned().collect();
    let get = |k: &str| params.get(k).map(String::as_str).unwrap_or("");
    ensure!(
        get("v") == "2" && !get("t").is_empty(),
        "无效的局域网配对码"
    );
    let addr = crate::web_player::lan_address(&format!("{}:{}", get("h"), get("p")))
        .ok_or_else(|| anyhow!("无效的局域网地址"))?;
    let mut response = reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(10))
        .build()?
        .post(format!("http://{addr}/relay/pair"))
        .header(header::CONTENT_TYPE, "application/json")
        .body(json!({"token":get("t"),"deviceName":name,"platform":"desktop"}).to_string())
        .send()
        .await?
        .error_for_status()?;
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await? {
        ensure!(bytes.len() + chunk.len() < 65536, "配对响应过大");
        bytes.extend_from_slice(&chunk);
    }
    let pair: PairResponse = serde_json::from_slice(&bytes)?;
    ensure!(pair.device_id == get("id"), "配对设备不匹配");
    Ok(pair)
}

// Only established device credentials are saved. The one-time invitation
// and its import deadline are never reused at startup or during restore.
#[derive(Serialize, Deserialize)]
struct Backup<T> {
    version: u8,
    receiver: T,
}

fn read(path: &FilePath) -> Result<Option<Client>> {
    let file = fs::File::open(path)?;
    ensure!(file.metadata()?.len() < 65536, "备份文件过大");
    let backup: Backup<Value> = serde_json::from_reader(file)?;
    ensure!(backup.version == 1, "不支持的接收端备份版本");
    serde_json::from_value::<Option<PairResponse>>(backup.receiver)?
        .map(Client::new)
        .transpose()
}

fn write(path: &FilePath, client: Option<&Client>) -> Result<()> {
    write_private(path, &Backup { version: 1, receiver: client.map(|c| &c.pair) })
}

pub(crate) fn write_private(path: &FilePath, value: &impl serde::Serialize) -> Result<()> {
    let temp = path.with_file_name(format!(".{}.tmp", uuid::Uuid::new_v4()));
    let mut opts = fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::mode(&mut opts, 0o600);
    let mut file = opts.open(&temp)?;
    let result = (|| {
        file.write_all(&serde_json::to_vec(value)?)?;
        file.sync_all()?;
        drop(file);
        fs::rename(&temp, path)?;
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(temp);
    }
    result
}

pub struct Receiver {
    path: PathBuf,
    current: Mutex<Result<Option<Arc<Client>>, String>>,
}
impl Receiver {
    pub fn load(dir: &FilePath) -> Self {
        let path = dir.join("relay-receiver.json");
        let current = match path.try_exists() {
            Ok(false) => Ok(None),
            Ok(true) => read(&path)
                .map(|c| c.map(Arc::new))
                .map_err(|e| e.to_string()),
            Err(e) => Err(e.to_string()),
        };
        Self {
            path,
            current: Mutex::new(current),
        }
    }
    async fn replace(&self, next: Option<Client>) -> Result<(), String> {
        let mut current = self.current.lock().await;
        write(&self.path, next.as_ref()).map_err(|e| e.to_string())?;
        if let Ok(Some(old)) = &*current {
            old.stopped.cancel();
        }
        *current = Ok(next.map(Arc::new));
        Ok(())
    }
}
type Managed<'a> = tauri::State<'a, Arc<Receiver>>;

#[tauri::command]
pub async fn receiver_status(receiver: Managed<'_>) -> Result<Option<Value>, String> {
    receiver
        .current
        .lock()
        .await
        .clone()
        .map(|c| c.map(|c| c.source()))
}

#[tauri::command]
pub async fn receiver_pair(
    receiver: Managed<'_>,
    state: tauri::State<'_, crate::AppState>,
    code: String,
) -> Result<(), String> {
    let code = code.trim();
    let client = async {
        let pair = if code.starts_with("podrelay://pair?") {
            lan_pair(code, &state.info.device_name).await?
        } else {
            remote_pair(code)?
        };
        Client::new(pair)
    }
    .await
    .map_err(|e| e.to_string())?;
    // The LAN token has been consumed. Persist its credentials before
    // attempting a separate connection to the public relay.
    receiver.replace(Some(client)).await
}

#[tauri::command]
pub async fn receiver_connect(receiver: Managed<'_>) -> Result<(), String> {
    let client = receiver.current.lock().await.clone()?.ok_or("尚未配对")?;
    async {
        // A LAN invitation is single-use. Give the host time to publish the
        // new certificate before treating an authorization failure as final.
        for delay in [400, 1000, 0] {
            match client.call(Msg::LibVersionReq).await {
                Ok(Msg::LibVersionOk { key_id, .. }) => {
                    ensure!(
                        key_id == 0 || key_id == crypto::key_id(&client.master),
                        "媒体密钥已改变，请重新配对"
                    );
                    break;
                }
                Ok(_) => return Err(anyhow!("中继未返回资料库版本")),
                Err(e) if delay > 0 && e.is::<link::Unauthorized>() => {
                    tokio::time::sleep(Duration::from_millis(delay)).await;
                }
                Err(e) => return Err(e),
            }
        }
        Ok::<_, anyhow::Error>(())
    }
    .await
    .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn receiver_forget(receiver: Managed<'_>) -> Result<(), String> {
    receiver.replace(None).await
}

#[tauri::command]
pub async fn receiver_backup(
    receiver: Managed<'_>,
    app: tauri::AppHandle,
    restore: bool,
) -> Result<bool, String> {
    let dialog = app
        .dialog()
        .file()
        .add_filter("公网中继接收端备份", &["json"]);
    let selected = if restore {
        dialog.blocking_pick_file()
    } else {
        dialog
            .set_file_name("relay-receiver-backup.json")
            .blocking_save_file()
    };
    let Some(selected) = selected else {
        return Ok(false);
    };
    let path = selected.into_path().map_err(|e| e.to_string())?;
    if restore {
        receiver
            .replace(read(&path).map_err(|e| e.to_string())?)
            .await?;
    } else {
        let current = receiver.current.lock().await.clone()?;
        write(&path, current.as_deref()).map_err(|e| e.to_string())?;
    }
    Ok(true)
}

pub fn routes(receiver: Arc<Receiver>, port: u16) -> Router {
    Router::new()
        .route("/player/receiver/{resource}", get(resource))
        .with_state((receiver, port))
}
async fn resource(
    State((receiver, port)): State<(Arc<Receiver>, u16)>,
    ConnectInfo(remote): ConnectInfo<SocketAddr>,
    Path(kind): Path<String>,
    Query(params): Query<HashMap<String, String>>,
    headers: HeaderMap,
) -> Response {
    if !remote.ip().is_loopback()
        || headers
            .get("sec-fetch-site")
            .is_some_and(|site| site != "same-origin" && site != "none")
        || headers.get(header::HOST).and_then(|v| v.to_str().ok())
            != Some(&format!("127.0.0.1:{port}"))
    {
        return StatusCode::FORBIDDEN.into_response();
    }
    let current = receiver.current.lock().await.clone().ok().flatten();
    if kind == "source" {
        return Json(current.map(|c| c.source())).into_response();
    }
    let Some(client) = current else {
        return (StatusCode::NOT_FOUND, "请先在设置中配对公网中继").into_response();
    };
    if params.get("peer") != Some(&format!("relay:{}", client.pair.device_id)) {
        return (StatusCode::NOT_FOUND, "中继设备已变更").into_response();
    }
    let mut response = client
        .content(&kind, &params, &headers)
        .await
        .unwrap_or_else(|e| (StatusCode::BAD_GATEWAY, e.to_string()).into_response());
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, "no-store".parse().unwrap());
    response
        .headers_mut()
        .insert(header::X_CONTENT_TYPE_OPTIONS, "nosniff".parse().unwrap());
    response
}

#[cfg(test)]
mod tests;

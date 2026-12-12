use super::Client;
use crate::http_server::{parse_range, RangeSpec};
use anyhow::{anyhow, bail, ensure, Result};
use axum::{
    body::{Body, Bytes},
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
};
use base64::{engine::general_purpose::STANDARD, Engine};
use futures_util::{stream, StreamExt};
use pod_relay_protocol::{
    crypto::{self, FRAGMENT_BYTES},
    file_id::{encode_query, file_id},
    msg::Msg,
    snapshot::{self, SnapshotHeader},
};
use serde_json::{json, Value};
use std::{collections::HashMap, sync::Arc, time::Duration};
use tokio::time::{sleep, timeout};

impl Client {
    pub(super) async fn library(&self) -> Result<Bytes> {
        let mut cache = self.snapshot.lock().await;
        let Msg::LibVersionOk {
            version,
            key_id,
            plain_len,
            gz_len,
            chunks,
            salt,
            ..
        } = self.call(Msg::LibVersionReq).await?
        else {
            bail!("读取中继资料库失败")
        };
        ensure!(version > 0, "暂无资料库，请在提供端授权文件夹并等待同步");
        ensure!(
            key_id == crypto::key_id(&self.master),
            "媒体密钥已改变，请重新配对"
        );
        if let Some((s, v, bytes)) = &*cache {
            if *s == salt && *v == version {
                return Ok(bytes.clone());
            }
        }
        ensure!(
            gz_len <= 256 * 1024 * 1024
                && chunks as u64 == gz_len.div_ceil(snapshot::SNAPSHOT_CHUNK as u64),
            "无效的资料库大小"
        );
        let mut data = Vec::new();
        for chunk_index in 0..chunks {
            match self
                .call(Msg::LibSnapshotReq {
                    version,
                    chunk_index,
                })
                .await?
            {
                Msg::LibSnapshotChunk {
                    version: v,
                    chunk_index: i,
                    data: chunk,
                    ..
                } if v == version
                    && i == chunk_index
                    && chunk.len() <= snapshot::SNAPSHOT_CHUNK + crypto::TAG_BYTES =>
                {
                    data.push(chunk)
                }
                _ => bail!("资料库分片已变更，请刷新"),
            }
        }
        let key = crypto::meta_key(&self.master);
        let header = SnapshotHeader {
            version,
            key_id,
            plain_len,
            gz_len,
            chunks,
            salt,
        };
        let device = self.pair.device_id.clone();
        let bytes = tokio::task::spawn_blocking(move || -> Result<Bytes> {
            let bytes = snapshot::unpack(&key, &header, &data)?;
            #[derive(serde::Deserialize)]
            struct Identity {
                #[serde(rename = "deviceId")]
                id: String,
            }
            ensure!(
                serde_json::from_slice::<Identity>(&bytes)?.id == device,
                "资料库设备不匹配"
            );
            Ok(bytes.into())
        })
        .await??;
        *cache = Some((salt, version, bytes.clone()));
        Ok(bytes)
    }

    async fn books(&self, kind: &str, params: &HashMap<String, String>) -> Result<Response> {
        let (endpoint, keys) = if kind == "book-search" {
            ("search", &["rootKey", "q", "limit"][..])
        } else {
            ("random", &["rootKey", "count"][..])
        };
        let query = keys
            .iter()
            .filter_map(|&k| params.get(k).map(|v| format!("{k}={}", encode_query(v))))
            .collect::<Vec<_>>()
            .join("&");
        let payload =
            json!({"method":"GET","path":format!("/library/ebook/{endpoint}?{query}"),"body":""});
        let seq = rand::random();
        let key = crypto::live_key(&self.master);
        let ct = crypto::live_seal(&key, seq, 1, &serde_json::to_vec(&payload)?)?;
        let Msg::LiveResp {
            seq: reply,
            status,
            ct,
        } = self.call(Msg::LiveReq { seq, ct }).await?
        else {
            bail!("无法查询远程书库")
        };
        ensure!(seq == reply && !ct.is_empty(), "提供端离线，无法查询书库");
        let result: Value = serde_json::from_slice(&crypto::live_open(&key, seq, 2, &ct)?)?;
        let bytes = STANDARD.decode(
            result["body"]
                .as_str()
                .ok_or_else(|| anyhow!("无效的书库响应"))?,
        )?;
        Ok((
            StatusCode::from_u16(status)?,
            [(header::CONTENT_TYPE, "application/json")],
            bytes,
        )
            .into_response())
    }

    async fn fragment(&self, file_id: [u8; 16], index: u32) -> Result<Bytes> {
        loop {
            match self.call(Msg::FragReq { file_id, index }).await? {
                Msg::FragData {
                    file_id: id,
                    index: i,
                    nonce,
                    ct,
                } if id == file_id && i == index => {
                    return Ok(crypto::decrypt_fragment(
                        &crypto::media_key(&self.master),
                        &file_id,
                        index,
                        &nonce,
                        &ct,
                    )?
                    .into())
                }
                Msg::Pending {
                    retry_ms,
                    host_online: true,
                    ..
                } => sleep(Duration::from_millis(retry_ms.clamp(80, 1000) as u64)).await,
                _ => bail!("提供端离线或无权读取此分片"),
            }
        }
    }

    pub(super) async fn content(
        self: Arc<Self>,
        kind: &str,
        params: &HashMap<String, String>,
        headers: &HeaderMap,
    ) -> Result<Response> {
        let param = |key: &str| {
            params
                .get(key)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| anyhow!("缺少媒体标识"))
        };
        let id = match kind {
            "library" => {
                return Ok((
                    [(header::CONTENT_TYPE, "application/json")],
                    self.library().await?,
                )
                    .into_response())
            }
            "book-search" | "book-random" => return self.books(kind, params).await,
            "music" => file_id("music", param("id")?),
            "art" => file_id("songart", param("id")?),
            "audiobook" | "ebook" => file_id(kind, param("path")?),
            "book-cover" => file_id("cover", &format!("ebook\x1f{}", param("path")?)),
            _ => return Ok(StatusCode::NOT_FOUND.into_response()),
        };
        let Msg::StatOk {
            file_id,
            total,
            frag,
            mime,
            key_id,
            ..
        } = self.call(Msg::StatReq { file_id: id }).await?
        else {
            return Ok((
                StatusCode::NOT_FOUND,
                "媒体不可用，请检查提供端是否在线及文件夹授权",
            )
                .into_response());
        };
        ensure!(
            file_id == id
                && frag as usize == FRAGMENT_BYTES
                && total <= frag as u64 * u32::MAX as u64
                && (key_id == 0 || key_id == crypto::key_id(&self.master)),
            "中继媒体信息不匹配"
        );
        let range = headers.get(header::RANGE).and_then(|v| v.to_str().ok());
        let mut builder = Response::builder().header(header::ACCEPT_RANGES, "bytes");
        let (start, end) = match parse_range(range, total) {
            RangeSpec::Invalid => {
                return Ok(builder
                    .status(StatusCode::RANGE_NOT_SATISFIABLE)
                    .header(header::CONTENT_RANGE, format!("bytes */{total}"))
                    .body(Body::empty())?)
            }
            RangeSpec::Full if total == 0 => return Ok(Body::empty().into_response()),
            RangeSpec::Full => (0, total - 1),
            RangeSpec::Partial(a, b) => {
                builder = builder
                    .status(StatusCode::PARTIAL_CONTENT)
                    .header(header::CONTENT_RANGE, format!("bytes {a}-{b}/{total}"));
                (a, b)
            }
        };
        let mime = match kind {
            "music" | "audiobook" if mime.starts_with("audio/") => mime.as_str(),
            "art" | "book-cover"
                if matches!(
                    mime.as_str(),
                    "image/png" | "image/webp" | "image/avif" | "image/gif" | "image/jpeg"
                ) =>
            {
                mime.as_str()
            }
            _ => "application/octet-stream",
        };
        let size = frag as u64;
        let first = (start / size) as u32;
        let last = (end / size) as u32;
        let stream = stream::iter(first..=last)
            .map(move |index| {
                let client = self.clone();
                async move {
                    let bytes =
                        timeout(Duration::from_secs(35), client.fragment(id, index)).await??;
                    let offset = index as u64 * size;
                    let from = start.saturating_sub(offset) as usize;
                    let to = (end + 1 - offset).min(size) as usize;
                    ensure!(bytes.len() >= to, "中继分片不完整");
                    Ok::<_, anyhow::Error>(bytes.slice(from..to))
                }
            })
            .buffered(4);
        let body = Body::from_stream(stream);
        if kind == "ebook" && params.contains_key("reader") {
            let bytes = axum::body::to_bytes(body, 128 * 1024 * 1024).await?;
            let path = param("path")?.clone();
            return Ok(crate::http_server::mobi_response(move || {
                crate::mobi_parse::parse_bytes(bytes, path.as_ref())
            })
            .await);
        }
        Ok(builder
            .header(header::CONTENT_LENGTH, end - start + 1)
            .header(header::CONTENT_TYPE, mime)
            .body(body)?)
    }
}

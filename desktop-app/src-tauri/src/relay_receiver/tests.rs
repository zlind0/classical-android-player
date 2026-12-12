use super::*;
use crate::relay_pairing::{PairContext, PairingState};
use pod_relay_agent::{
    config::{AgentConfig, MediaConfig, RelayEndpoint},
    LibraryBackend, LiveRequest, LiveResponse, Stat,
};
use pod_relay_protocol::access::AuthorizedDevice;
use pod_relay_server::{cert, Config, Relay};
use tokio::time::{sleep, timeout};

struct Library;
#[async_trait::async_trait]
impl LibraryBackend for Library {
    async fn library_version(&self) -> Result<i64> {
        Ok(42)
    }
    async fn snapshot_json(&self) -> Result<Vec<u8>> {
        Ok(serde_json::to_vec(&json!({
            "deviceId":"host","deviceName":"Host",
            "music":[{"id":"7","rootKey":"1"},{"id":"8","rootKey":"2"}]
        }))?)
    }
    async fn stat(&self, path: &str) -> Result<Stat> {
        ensure!(path == "/media/music?id=7", "unexpected path");
        Ok(Stat {
            total: 300000,
            mime: "audio/flac".into(),
        })
    }
    async fn fetch_range(&self, _: &str, start: u64, end: u64) -> Result<Vec<u8>> {
        Ok(payload(start, end))
    }
    async fn live(&self, req: LiveRequest) -> Result<LiveResponse> {
        ensure!(
            req.path == "/library/ebook/search?rootKey=1&q=a%26b",
            "unexpected search"
        );
        Ok(LiveResponse {
            status: 200,
            body: br#"{"books":[]}"#.to_vec(),
        })
    }
}
fn payload(a: u64, b: u64) -> Vec<u8> {
    (a..=b).map(|i| (i % 251) as u8).collect()
}

#[tokio::test]
async fn receive_scoped_library_stream_and_restore() -> Result<()> {
    let dir = std::env::temp_dir().join(uuid::Uuid::new_v4().to_string());
    fs::create_dir(&dir)?;
    let result = timeout(Duration::from_secs(20), exercise(&dir)).await;
    let _ = fs::remove_dir_all(dir);
    result?
}

async fn exercise(dir: &FilePath) -> Result<()> {
    let relay = Relay::bind(Config {
        listen: "127.0.0.1:0".into(),
        public_addr: None,
        tls: None,
        store: pod_relay_server::config::StoreConfig {
            dir: dir.into(),
            capacity_bytes: 64 * 1024 * 1024,
            file_ttl_days: 1,
        },
        limits: Default::default(),
        watermark: Default::default(),
    })
    .await?;
    let addr = relay.local_addr()?.to_string();
    let fp = cert::fingerprint_file(&dir.join("certs/relay.crt"))?;
    let auth: Value = serde_json::from_slice(&fs::read(dir.join("auth.json"))?)?;
    let server = tokio::spawn(relay.serve());
    cert::generate("host", "host", &[], &dir.join("host"))?;
    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
    let pairing = PairingState::new(tx);
    let (key_b64, key_id) = pod_relay_agent::config::generate_media_key();
    pairing.set_context(PairContext {
        relay_addr: addr.clone(),
        relay_fingerprint: fp.clone(),
        media_key_b64: key_b64.clone(),
        key_id,
        device_id: "host".into(),
        device_name: "Host".into(),
        ..Default::default()
    });
    let invitation = pairing.start_remote("desktop", 600)?;
    let device = rx.recv().await.unwrap();
    let agent = pod_relay_agent::spawn(
        Arc::new(Library),
        AgentConfig {
            relay: RelayEndpoint {
                addr,
                server_fingerprint: fp,
                client_cert: dir.join("host.crt"),
                client_key: dir.join("host.key"),
                host_token: auth["hostToken"].as_str().unwrap().into(),
            },
            media: MediaConfig { key_b64 },
            push: Default::default(),
            snapshot: Default::default(),
            devices: vec![AuthorizedDevice {
                id: device.client_id,
                label: device.label,
                fingerprint: device.fingerprint,
                roots: vec![1],
                all: false,
            }],
            scopes: vec![],
        },
    );
    while !agent.status().connected {
        sleep(Duration::from_millis(50)).await
    }
    sleep(Duration::from_millis(200)).await;
    let receiver = Arc::new(Receiver::load(dir));
    let backup = dir.join("explicit.json");
    let default = dir.join("default.json");
    write(&default, None)?;
    let client = Client::new(remote_pair(&invitation.code)?)?;
    write(&backup, Some(&client))?;
    receiver.replace(Some(client)).await.unwrap();
    receiver.replace(read(&default)?).await.unwrap();
    assert!(Receiver::load(dir)
        .current
        .lock()
        .await
        .as_ref()
        .unwrap()
        .is_none());
    receiver.replace(read(&backup)?).await.unwrap();
    let client = receiver.current.lock().await.clone().unwrap().unwrap();
    let app = routes(receiver.clone(), 8123);
    let request = |address: &str, host: &str| {
        use tower::ServiceExt;
        app.clone().oneshot(
            axum::http::Request::builder()
                .uri("/player/receiver/library?peer=relay%3Ahost")
                .extension(ConnectInfo(address.parse::<SocketAddr>().unwrap()))
                .header(header::HOST, host)
                .body(axum::body::Body::empty())
                .unwrap(),
        )
    };
    assert_eq!(
        request("192.168.1.1:80", "127.0.0.1:8123").await?.status(),
        403
    );
    assert_eq!(request("127.0.0.1:80", "other:8123").await?.status(), 403);
    let response = request("127.0.0.1:80", "127.0.0.1:8123").await?;
    assert_eq!(response.status(), 200);
    let snapshot: Value =
        serde_json::from_slice(&axum::body::to_bytes(response.into_body(), 4096).await?)?;
    assert_eq!(snapshot["music"], json!([{"id":"7","rootKey":"1"}]));
    let mut headers = HeaderMap::new();
    headers.insert(header::RANGE, "bytes=262130-262190".parse()?);
    let params = HashMap::from([("id".into(), "7".into())]);
    let response = client.clone().content("music", &params, &headers).await?;
    assert_eq!(response.status(), 206);
    assert_eq!(
        response.headers()[header::CONTENT_RANGE],
        "bytes 262130-262190/300000"
    );
    let bytes = axum::body::to_bytes(response.into_body(), 100).await?;
    assert_eq!(bytes, payload(262130, 262190));
    let params = HashMap::from([("rootKey".into(), "1".into()), ("q".into(), "a&b".into())]);
    let response = client
        .clone()
        .content("book-search", &params, &HeaderMap::new())
        .await?;
    assert_eq!(
        axum::body::to_bytes(response.into_body(), 100)
            .await?
            .as_ref(),
        br#"{"books":[]}"#
    );
    agent.revoke_client(device.client_id);
    timeout(Duration::from_secs(5), async {
        while client.library().await.is_ok() {
            sleep(Duration::from_millis(100)).await;
        }
    })
    .await?;
    receiver.replace(None).await.unwrap();
    assert!(client.library().await.is_err());
    agent.stop();
    server.abort();
    Ok(())
}

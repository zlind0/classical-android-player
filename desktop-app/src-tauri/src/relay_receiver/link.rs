//! One authenticated, multiplexed connection per pairing. Reconnect on demand.
use anyhow::{bail, ensure, Result};
use pod_relay_protocol::{
    frame::{encode, FrameDecoder},
    from_frame,
    msg::{Msg, PROTOCOL_VERSION, ROLE_CLIENT},
    to_frame,
};
use std::{collections::HashMap, sync::Arc, time::Duration};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpStream,
    sync::{mpsc, oneshot, Mutex},
    time::{timeout, Instant},
};
use tokio_rustls::{
    rustls::{
        self,
        pki_types::{pem::PemObject, CertificateDer, PrivateKeyDer},
    },
    TlsConnector,
};

#[derive(Debug)]
pub(super) struct Unauthorized;
impl std::fmt::Display for Unauthorized {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("中继拒绝认证，请检查设备授权或重新配对")
    }
}
impl std::error::Error for Unauthorized {}

type Request = (Msg, oneshot::Sender<Msg>);
pub struct Link {
    address: String,
    connector: TlsConnector,
    key_id: u64,
    sender: Mutex<Option<mpsc::Sender<Request>>>,
}

impl Link {
    pub fn new(pair: &crate::relay_pairing::PairResponse, key_id: u64) -> Result<Self> {
        let verifier = pod_relay_server::tls::PinnedServerVerifier::new(&pair.relay.fingerprint);
        let tls = rustls::ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()?
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(verifier))
        .with_client_auth_cert(
            vec![CertificateDer::from_pem_slice(pair.cert_pem.as_bytes())?],
            PrivateKeyDer::from_pem_slice(pair.key_pem.as_bytes())?,
        )?;
        Ok(Self {
            address: pair.relay.addr.clone(),
            connector: TlsConnector::from(Arc::new(tls)),
            key_id,
            sender: Mutex::new(None),
        })
    }

    async fn connect(&self) -> Result<mpsc::Sender<Request>> {
        let tcp = TcpStream::connect(&self.address).await?;
        tcp.set_nodelay(true)?;
        let mut socket = self
            .connector
            .connect("pod-relay.local".try_into()?, tcp)
            .await?;
        let hello = Msg::Hello {
            role: ROLE_CLIENT,
            ver: PROTOCOL_VERSION,
            key_id: self.key_id,
            caps: 0,
            auth: vec![],
        };
        socket.write_all(&encode(&to_frame(&hello, 1))).await?;
        let mut decoder = FrameDecoder::new();
        let mut buf = vec![0; 65536];
        loop {
            if let Some(frame) = decoder.next()? {
                if !matches!(from_frame(&frame)?, Msg::HelloOk { .. }) {
                    return Err(Unauthorized.into());
                }
                break;
            }
            let n = socket.read(&mut buf).await?;
            ensure!(n > 0, "中继已断开");
            decoder.push(&buf[..n])?;
        }
        let (tx, mut rx) = mpsc::channel::<Request>(64);
        tokio::spawn(async move {
            let mut pending = HashMap::<u32, oneshot::Sender<Msg>>::new();
            let mut seq = 1u32;
            let mut heartbeat = tokio::time::interval(Duration::from_secs(5));
            let mut last = Instant::now();
            loop {
                while let Some(frame) = decoder.next()? {
                    last = Instant::now();
                    if let Some(reply) = pending.remove(&frame.req) {
                        let _ = reply.send(from_frame(&frame)?);
                    }
                }
                let msg = tokio::select! {
                    n = socket.read(&mut buf) => {
                        let n = n?;
                        if n == 0 { break; }
                        decoder.push(&buf[..n])?;
                        continue
                    }
                    _ = heartbeat.tick() => {
                        if last.elapsed() > Duration::from_secs(12) { break; }
                        pending.retain(|_, reply| !reply.is_closed());
                        Msg::Ping { nonce: seq as u64 }
                    }
                    item = rx.recv() => {
                        let Some((msg, reply)) = item else { break; };
                        if reply.is_closed() { continue; }
                        pending.insert(seq.wrapping_add(1), reply);
                        msg
                    }
                };
                seq = seq.wrapping_add(1);
                timeout(
                    Duration::from_secs(10),
                    socket.write_all(&encode(&to_frame(&msg, seq))),
                )
                .await??;
            }
            Ok::<_, anyhow::Error>(())
        });
        Ok(tx)
    }

    pub async fn call(&self, msg: Msg) -> Result<Msg> {
        for _ in 0..2 {
            let tx = {
                let mut guard = self.sender.lock().await;
                if guard.as_ref().is_none_or(|s| s.is_closed()) {
                    *guard = Some(timeout(Duration::from_secs(10), self.connect()).await??);
                }
                guard.as_ref().unwrap().clone()
            };
            let (reply, rx) = oneshot::channel();
            if tx.send((msg.clone(), reply)).await.is_err() {
                continue;
            }
            if let Ok(response) = timeout(Duration::from_secs(30), rx).await? {
                return Ok(response);
            }
        }
        bail!("中继连接已断开")
    }
}

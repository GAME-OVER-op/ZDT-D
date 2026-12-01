//! Upstream proxy abstraction for TCP forwarding.
//!
//! The CLI/backend decide which proxy protocol a backend speaks; this module
//! turns that decision plus a target address into a single stream that the
//! existing relay code can treat like a plain TCP connection. SOCKS5 keeps the
//! established direct path; the other protocols either hand back the raw TCP
//! socket after their handshake or bridge an HTTP/2 / HTTP/3 CONNECT stream
//! into a `DuplexStream`.
//!
//! No module here performs DNS resolution or any request to the public
//! internet: all I/O goes to the configured backend address.

use anyhow::{anyhow, Context, Result};
use base64::Engine;
use bytes::Buf;
use futures::{future, StreamExt};
use serde::{Deserialize, Serialize};
use std::{
    future::Future,
    io,
    net::{IpAddr, SocketAddr},
    pin::Pin,
    sync::Arc,
    task::{Context as TaskContext, Poll},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, DuplexStream, ReadBuf},
    net::TcpStream,
    task::JoinHandle,
};

pub use crate::socks5::TargetAddr;

use crate::coord::DialPurpose;

/// Maximum accepted HTTP/1.x response head before we give up.
const MAX_HTTP_HEAD_BYTES: usize = 16 * 1024;
/// Capacity of the in-process bridge used by HTTP/2 and HTTP/3 tunnels, and
/// the size of each read buffer feeding it.
const TUNNEL_BUFFER_BYTES: usize = 64 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ProxyProtocol {
    Socks5,
    Socks4,
    HttpConnect,
    Http2Connect,
    Http3Connect,
}

/// Old configurations have no protocol field. Defaulting to SOCKS5 keeps them
/// on exactly the same code path as before this module existed.
impl Default for ProxyProtocol {
    fn default() -> Self {
        Self::Socks5
    }
}

impl ProxyProtocol {
    /// Parse a user-facing protocol name. Aliases are accepted so existing
    /// configuration values keep working.
    pub fn parse(raw: &str) -> Result<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "socks5" | "socks" => Ok(Self::Socks5),
            "socks4" | "socks4a" => Ok(Self::Socks4),
            "http" | "http1" | "connect" | "http_connect" => Ok(Self::HttpConnect),
            "h2" | "http2" | "h2c" | "http2_connect" => Ok(Self::Http2Connect),
            "h3" | "http3" | "quic" | "http3_connect" => Ok(Self::Http3Connect),
            _ => Err(anyhow!("unknown upstream proxy protocol: {}", raw)),
        }
    }

    /// Canonical name used when serializing configuration back to the caller.
    #[allow(dead_code)]
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Socks5 => "socks5",
            Self::Socks4 => "socks4",
            Self::HttpConnect => "http",
            Self::Http2Connect => "h2",
            Self::Http3Connect => "h3",
        }
    }

    /// Only SOCKS5 can carry UDP datagrams through an upstream proxy.
    #[allow(dead_code)]
    pub fn supports_udp(&self) -> bool {
        matches!(self, Self::Socks5)
    }

    /// Whether an upstream connection is TLS protected.
    ///
    /// H3 is always TLS (QUIC). H2 may be plaintext h2c or TLS depending on
    /// `UpstreamConfig::tls_server_name`, which is not available here; callers
    /// that need the exact answer must inspect that field themselves. The
    /// conservative `false` means "not necessarily TLS".
    #[allow(dead_code)]
    pub fn is_tls(&self) -> bool {
        matches!(self, Self::Http3Connect)
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct UpstreamConfig {
    #[serde(default, deserialize_with = "deserialize_protocol_lenient")]
    pub protocol: ProxyProtocol,
    #[serde(default)]
    pub username: Option<String>,
    #[serde(default)]
    pub password: Option<String>,
    /// Present value selects TLS for HTTP/2 (even when empty, in which case
    /// the backend IP is used as SNI fallback). HTTP/3 always uses TLS.
    #[serde(default)]
    pub tls_server_name: Option<String>,
}

/// Legacy configs never carried a protocol. Keep deserialization lenient so a
/// missing, null or unrecognised value still selects the original SOCKS5 path
/// instead of rejecting the whole config.
fn deserialize_protocol_lenient<'de, D>(
    deserializer: D,
) -> std::result::Result<ProxyProtocol, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let value = serde_json::Value::deserialize(deserializer).unwrap_or(serde_json::Value::Null);
    let parsed = match value {
        serde_json::Value::String(raw) => ProxyProtocol::parse(&raw).ok(),
        _ => None,
    };
    Ok(parsed.unwrap_or_default())
}

/// The stream handed to the relay loop. `Tcp` is the raw socket after a
/// SOCKS4 / HTTP/1.1 CONNECT handshake; `Tunneled` is an in-process bridge to
/// an HTTP/2 or HTTP/3 CONNECT stream.
pub enum UpstreamStream {
    Tcp(TcpStream),
    Tunneled(DuplexStream),
}

impl UpstreamStream {
    /// Peer address is only meaningful for a real TCP connection. Tunneled
    /// streams are backed by an in-memory pipe and report `Unsupported`.
    #[allow(dead_code)]
    pub fn peer_addr(&self) -> io::Result<SocketAddr> {
        match self {
            Self::Tcp(stream) => stream.peer_addr(),
            Self::Tunneled(_) => Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "tunneled upstream stream has no peer address",
            )),
        }
    }
}

impl AsyncRead for UpstreamStream {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut TaskContext<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        match self.get_mut() {
            Self::Tcp(stream) => Pin::new(stream).poll_read(cx, buf),
            Self::Tunneled(stream) => Pin::new(stream).poll_read(cx, buf),
        }
    }
}

impl AsyncWrite for UpstreamStream {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut TaskContext<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        match self.get_mut() {
            Self::Tcp(stream) => Pin::new(stream).poll_write(cx, buf),
            Self::Tunneled(stream) => Pin::new(stream).poll_write(cx, buf),
        }
    }

    fn poll_flush(self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        match self.get_mut() {
            Self::Tcp(stream) => Pin::new(stream).poll_flush(cx),
            Self::Tunneled(stream) => Pin::new(stream).poll_flush(cx),
        }
    }

    fn poll_shutdown(self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        match self.get_mut() {
            Self::Tcp(stream) => Pin::new(stream).poll_shutdown(cx),
            Self::Tunneled(stream) => Pin::new(stream).poll_shutdown(cx),
        }
    }
}

/// Establish a TCP stream to `target` through the configured upstream proxy.
/// Every handshake is serialized against other dials to the same backend, just
/// like the existing SOCKS5 path.
pub async fn connect_upstream(
    backend: SocketAddr,
    target: TargetAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
    purpose: DialPurpose,
) -> Result<UpstreamStream> {
    match cfg.protocol {
        ProxyProtocol::Socks5 => {
            let stream = crate::socks5::connect_via_socks5_with_purpose(
                backend,
                target,
                socks_auth(cfg),
                timeout,
                purpose,
            )
            .await?;
            Ok(UpstreamStream::Tcp(stream))
        }
        ProxyProtocol::Socks4 => {
            let stream = serialized(backend, purpose, connect_socks4(backend, target, cfg, timeout)).await?;
            Ok(UpstreamStream::Tcp(stream))
        }
        ProxyProtocol::HttpConnect => {
            let stream = serialized(backend, purpose, connect_http_connect(backend, target, cfg, timeout)).await?;
            Ok(UpstreamStream::Tcp(stream))
        }
        ProxyProtocol::Http2Connect => {
            serialized(backend, purpose, connect_h2(backend, target, cfg, timeout)).await
        }
        ProxyProtocol::Http3Connect => {
            serialized(backend, purpose, connect_h3(backend, target, cfg, timeout)).await
        }
    }
}

/// Verify that a backend speaks the configured proxy protocol without opening
/// any user traffic tunnel. This only talks to `backend`: SOCKS5 greeting,
/// TCP connect for SOCKS4 / HTTP/1.1, or TLS + HTTP handshake for H2 / H3.
pub async fn probe_upstream(
    backend: SocketAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
    purpose: DialPurpose,
) -> Result<()> {
    match cfg.protocol {
        ProxyProtocol::Socks5 => {
            crate::socks5::connect_to_socks5_server_with_purpose(
                backend,
                socks_auth(cfg),
                timeout,
                purpose,
            )
            .await?;
            Ok(())
        }
        // SOCKS4 has no server greeting; a successful TCP connect is the
        // strongest protocol-level signal available without a target.
        ProxyProtocol::Socks4 | ProxyProtocol::HttpConnect => {
            serialized(backend, purpose, async { connect_tcp(backend, timeout).await.map(|_| ()) }).await
        }
        ProxyProtocol::Http2Connect => {
            serialized(backend, purpose, probe_h2(backend, cfg, timeout)).await
        }
        ProxyProtocol::Http3Connect => {
            serialized(backend, purpose, probe_h3(backend, cfg, timeout)).await
        }
    }
}

// ---------------------------------------------------------------------------
// Shared helpers
// ---------------------------------------------------------------------------

/// Hold the cross-process dial lock for the whole connect + handshake phase.
/// The future is lazy, so it is not polled until the lock has been acquired.
async fn serialized<T, F>(
    backend: SocketAddr,
    purpose: DialPurpose,
    fut: F,
) -> Result<T>
where
    F: Future<Output = Result<T>>,
{
    let dial_lock = crate::coord::acquire_dial_lock(backend, purpose).await;
    let result = fut.await;
    crate::coord::release_dial_lock(dial_lock).await;
    result
}

fn handshake_timeout(total: Duration) -> Duration {
    total.min(Duration::from_secs(3)).max(Duration::from_millis(800))
}

async fn connect_tcp(backend: SocketAddr, timeout: Duration) -> Result<TcpStream> {
    tokio::time::timeout(timeout, TcpStream::connect(backend))
        .await
        .context("upstream tcp connect timeout")?
        .context("upstream tcp connect failed")
}

/// Match the previous CLI behaviour exactly: the old path only offered
/// username/password auth when BOTH values were present, so a half-filled
/// legacy config must still use the unauthenticated SOCKS5 greeting.
fn socks_auth(cfg: &UpstreamConfig) -> Option<(String, String)> {
    match (&cfg.username, &cfg.password) {
        (Some(user), Some(password)) => Some((user.clone(), password.clone())),
        _ => None,
    }
}

/// `Some("")` still selects TLS for h2; the empty name falls back to the
/// backend IP below. `None` means plaintext h2c.
fn h2_uses_tls(cfg: &UpstreamConfig) -> bool {
    cfg.tls_server_name.is_some()
}

fn tls_server_name(cfg: &UpstreamConfig, backend: SocketAddr) -> Result<String> {
    let name = cfg.tls_server_name.as_deref().unwrap_or("").trim();
    if name.is_empty() {
        Ok(backend.ip().to_string())
    } else {
        Ok(name.to_owned())
    }
}

/// RFC 3986 authority form of a target: domains with colons get bracketed,
/// IPv6 `SocketAddr` already renders as `[addr]:port` via `Display`.
fn target_authority(target: &TargetAddr) -> String {
    match target {
        TargetAddr::Ip(addr) => addr.to_string(),
        TargetAddr::Domain(host, port) => {
            if host.contains(':') {
                format!("[{}]:{}", host, port)
            } else {
                format!("{}:{}", host, port)
            }
        }
    }
}

fn basic_auth_value(cfg: &UpstreamConfig) -> Result<Option<String>> {
    let Some(user) = cfg.username.as_deref() else {
        return Ok(None);
    };
    let password = cfg.password.as_deref().unwrap_or("");
    let credentials = format!("{}:{}", user, password);
    let encoded = base64::engine::general_purpose::STANDARD.encode(credentials.as_bytes());
    Ok(Some(format!("Basic {}", encoded)))
}

/// Explicit provider avoids the rustls "two features installed" panic when
/// both `ring` (pulled in by quinn) and `aws-lc-rs` are enabled together.
fn rustls_client_config(alpn: &[u8]) -> Result<rustls::ClientConfig> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let roots = rustls::RootCertStore {
        roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
    };
    let config = rustls::ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .context("rustls protocol versions")?
        .with_root_certificates(roots)
        .with_no_client_auth();
    let mut config = config;
    config.alpn_protocols = vec![alpn.to_vec()];
    Ok(config)
}

// ---------------------------------------------------------------------------
// SOCKS4 / SOCKS4a
// ---------------------------------------------------------------------------

/// Build VN, CD, port, address, user ID and (for SOCKS4a) the domain suffix.
/// SOCKS4 has no IPv6 address type, so IPv6 targets are rejected outright.
pub(crate) fn build_socks4_request(target: &TargetAddr, user_id: &str) -> Result<Vec<u8>> {
    let user = user_id.as_bytes();
    if user.contains(&0) {
        return Err(anyhow!("SOCKS4 user ID must not contain NUL"));
    }

    let (address, port, domain_suffix) = match target {
        TargetAddr::Ip(addr) => match addr.ip() {
            IpAddr::V4(v4) => (v4.octets().to_vec(), addr.port(), Vec::new()),
            IpAddr::V6(_) => return Err(anyhow!("SOCKS4 cannot address IPv6 targets")),
        },
        TargetAddr::Domain(host, port) => {
            let host_bytes = host.as_bytes();
            if host_bytes.is_empty() || host_bytes.len() > 255 || host_bytes.contains(&0) {
                return Err(anyhow!("invalid SOCKS4a domain"));
            }
            let mut suffix = host_bytes.to_vec();
            suffix.push(0);
            // 0.0.0.1 is the SOCKS4a magic prefix: the real host follows.
            (vec![0, 0, 0, 1], *port, suffix)
        }
    };

    let mut out = Vec::with_capacity(8 + user.len() + 1 + domain_suffix.len());
    out.extend_from_slice(&[0x04, 0x01]);
    out.extend_from_slice(&port.to_be_bytes());
    out.extend_from_slice(&address);
    out.extend_from_slice(user);
    out.push(0);
    out.extend_from_slice(&domain_suffix);
    Ok(out)
}

/// An 8-byte SOCKS4 reply; `0x5a` means the connect was granted.
pub(crate) fn parse_socks4_reply(reply: &[u8]) -> Result<()> {
    if reply.len() < 8 {
        return Err(anyhow!("short SOCKS4 reply: {} bytes", reply.len()));
    }
    if reply[0] != 0x00 {
        return Err(anyhow!("invalid SOCKS4 reply version {:#x}", reply[0]));
    }
    match reply[1] {
        0x5a => Ok(()),
        code => Err(anyhow!("SOCKS4 CONNECT rejected, code {:#x}", code)),
    }
}

async fn connect_socks4(
    backend: SocketAddr,
    target: TargetAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<TcpStream> {
    let user_id = cfg.username.clone().unwrap_or_default();
    let request = build_socks4_request(&target, &user_id)?;
    let mut stream = connect_tcp(backend, timeout).await?;
    let hs_timeout = handshake_timeout(timeout);
    tokio::time::timeout(hs_timeout, stream.write_all(&request))
        .await
        .context("socks4 request write timeout")?
        .context("socks4 request write failed")?;
    let mut reply = [0u8; 8];
    tokio::time::timeout(hs_timeout, stream.read_exact(&mut reply))
        .await
        .context("socks4 reply read timeout")?
        .context("socks4 reply read failed")?;
    parse_socks4_reply(&reply).context("socks4 CONNECT failed")?;
    Ok(stream)
}

// ---------------------------------------------------------------------------
// HTTP/1.1 CONNECT
// ---------------------------------------------------------------------------

pub(crate) fn build_http_connect_request(
    authority: &str,
    cfg: &UpstreamConfig,
) -> Result<Vec<u8>> {
    let mut out = Vec::with_capacity(256 + authority.len() * 2);
    out.extend_from_slice(format!("CONNECT {} HTTP/1.1\r\n", authority).as_bytes());
    out.extend_from_slice(format!("Host: {}\r\n", authority).as_bytes());
    out.extend_from_slice(b"Proxy-Connection: Keep-Alive\r\n");
    if let Some(auth) = basic_auth_value(cfg)? {
        out.extend_from_slice(format!("Proxy-Authorization: {}\r\n", auth).as_bytes());
    }
    out.extend_from_slice(b"\r\n");
    Ok(out)
}

/// Byte offset just after the terminal CRLFCRLF, if the head is complete.
pub(crate) fn find_http_head_end(head: &[u8]) -> Option<usize> {
    head.windows(4).position(|w| w == b"\r\n\r\n").map(|i| i + 4)
}

pub(crate) fn parse_http_status(head: &[u8]) -> Result<u16> {
    let end = head
        .iter()
        .position(|&b| b == b'\r' || b == b'\n')
        .unwrap_or(head.len());
    let line = std::str::from_utf8(&head[..end]).context("http status line is not UTF-8")?;
    let mut parts = line.split_whitespace();
    let version = parts.next().ok_or_else(|| anyhow!("empty http status line"))?;
    if !version.starts_with("HTTP/") {
        return Err(anyhow!("invalid http status line: {}", line));
    }
    let code = parts
        .next()
        .ok_or_else(|| anyhow!("missing http status code: {}", line))?;
    if code.len() != 3 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return Err(anyhow!("invalid http status code: {}", code));
    }
    code.parse::<u16>()
        .with_context(|| format!("invalid http status code: {}", code))
}

pub(crate) fn parse_http_connect_head(head: &[u8]) -> Result<u16> {
    if find_http_head_end(head).is_none() {
        return Err(anyhow!("incomplete http proxy response head"));
    }
    let status = parse_http_status(head)?;
    if !(200..300).contains(&status) {
        return Err(anyhow!("http proxy CONNECT rejected with status {}", status));
    }
    Ok(status)
}

/// Read the response head one byte at a time. A chunked read could swallow the
/// first tunneled bytes in the same TCP segment and silently lose them; there
/// is no buffered reader to give those bytes back here.
async fn read_http_head(stream: &mut TcpStream, timeout: Duration) -> Result<Vec<u8>> {
    let mut head = Vec::with_capacity(512);
    let mut byte = [0u8; 1];
    let read = async {
        loop {
            if head.len() >= MAX_HTTP_HEAD_BYTES {
                return Err(anyhow!("http proxy response head too large"));
            }
            let n = stream.read(&mut byte).await.context("read http proxy response")?;
            if n == 0 {
                return Err(anyhow!("http proxy closed before response head"));
            }
            head.push(byte[0]);
            if head.ends_with(b"\r\n\r\n") {
                return Ok(head);
            }
        }
    };
    tokio::time::timeout(handshake_timeout(timeout), read)
        .await
        .context("http proxy response head timeout")?
}

async fn connect_http_connect(
    backend: SocketAddr,
    target: TargetAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<TcpStream> {
    let authority = target_authority(&target);
    let request = build_http_connect_request(&authority, cfg)?;
    let mut stream = connect_tcp(backend, timeout).await?;
    tokio::time::timeout(handshake_timeout(timeout), stream.write_all(&request))
        .await
        .context("http CONNECT write timeout")?
        .context("http CONNECT write failed")?;
    let head = read_http_head(&mut stream, timeout).await?;
    // Content-Length / Transfer-Encoding are intentionally ignored: after the
    // head this is a raw tunnel and any remaining bytes are relayed verbatim.
    parse_http_connect_head(&head).context("http CONNECT failed")?;
    Ok(stream)
}

// ---------------------------------------------------------------------------
// HTTP/2 CONNECT (h2c or h2 over TLS)
// ---------------------------------------------------------------------------

fn build_h2_connect_request(authority: &str, cfg: &UpstreamConfig) -> Result<http::Request<()>> {
    let uri: http::Uri = authority
        .parse()
        .with_context(|| format!("invalid HTTP/2 CONNECT authority: {}", authority))?;
    let mut builder = http::Request::builder()
        .method(http::Method::CONNECT)
        .uri(uri)
        .version(http::Version::HTTP_2);
    if let Some(auth) = basic_auth_value(cfg)? {
        builder = builder.header("proxy-authorization", auth);
    }
    builder.body(()).context("build HTTP/2 CONNECT request")
}

async fn open_h2<S>(
    stream: S,
    timeout: Duration,
) -> Result<(h2::client::SendRequest<bytes::Bytes>, JoinHandle<()>)>
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    let (client, connection) = tokio::time::timeout(timeout, h2::client::handshake(stream))
        .await
        .context("h2 handshake timeout")?
        .context("h2 handshake failed")?;
    let driver = tokio::spawn(async move {
        let _ = connection.await;
    });
    Ok((client, driver))
}

async fn h2_handshake(
    backend: SocketAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<(h2::client::SendRequest<bytes::Bytes>, JoinHandle<()>)> {
    let tcp = connect_tcp(backend, timeout).await?;
    if h2_uses_tls(cfg) {
        let name = tls_server_name(cfg, backend)?;
        let server_name = rustls::pki_types::ServerName::try_from(name.clone())
            .map_err(|_| anyhow!("invalid TLS server name: {}", name))?;
        let connector = tokio_rustls::TlsConnector::from(Arc::new(rustls_client_config(b"h2")?));
        let tls = tokio::time::timeout(timeout, connector.connect(server_name, tcp))
            .await
            .context("h2 TLS handshake timeout")?
            .context("h2 TLS handshake failed")?;
        open_h2(tls, timeout).await
    } else {
        open_h2(tcp, timeout).await
    }
}

async fn connect_h2(
    backend: SocketAddr,
    target: TargetAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<UpstreamStream> {
    let (mut client, driver) = h2_handshake(backend, cfg, timeout).await?;
    let request = build_h2_connect_request(&target_authority(&target), cfg)?;
    let (response, send) = client
        .send_request(request, false)
        .context("send HTTP/2 CONNECT request")?;
    let response = tokio::time::timeout(timeout, response)
        .await
        .context("h2 CONNECT response timeout")?
        .context("h2 CONNECT failed")?;
    if !response.status().is_success() {
        return Err(anyhow!(
            "http/2 proxy CONNECT rejected with status {}",
            response.status()
        ));
    }
    let body = response.into_body();
    let _driver = driver;

    let (client_io, proxy_io) = tokio::io::duplex(TUNNEL_BUFFER_BYTES);
    // The proxy-side endpoint is used by two tasks at once: one reads the
    // caller's bytes, the other writes the proxy's bytes. Split it so neither
    // task needs a mutable borrow of the endpoint returned to the caller.
    let (mut proxy_read, mut proxy_write) = tokio::io::split(proxy_io);

    // Local reader -> HTTP/2 request stream. `client` is kept alive here so the
    // connection driver does not tear down the H2 connection mid-tunnel.
    tokio::spawn(async move {
        let _client = client;
        let mut send = send;
        let mut buf = vec![0u8; TUNNEL_BUFFER_BYTES];
        loop {
            match proxy_read.read(&mut buf).await {
                Ok(0) | Err(_) => {
                    let _ = send.send_data(bytes::Bytes::new(), true);
                    break;
                }
                Ok(n) => {
                    let chunk = bytes::Bytes::copy_from_slice(&buf[..n]);
                    if send.send_data(chunk, false).is_err() {
                        break;
                    }
                }
            }
        }
    });

    // HTTP/2 response stream -> proxy-side writer. Wrapping the body with
    // `unfold` keeps this independent of h2's optional `stream` Cargo feature;
    // Box::pin makes the resulting stream Unpin for `StreamExt::next`.
    tokio::spawn(async move {
        let mut chunks = Box::pin(futures::stream::unfold(body, |mut body| async move {
            body.data().await.map(|item| (item, body))
        }));
        while let Some(chunk) = chunks.next().await {
            match chunk {
                Ok(data) => {
                    if proxy_write.write_all(&data).await.is_err() {
                        break;
                    }
                }
                Err(_) => break,
            }
        }
        let _ = proxy_write.shutdown().await;
    });

    Ok(UpstreamStream::Tunneled(client_io))
}

async fn probe_h2(
    backend: SocketAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<()> {
    let (_client, driver) = h2_handshake(backend, cfg, timeout).await?;
    // No request is sent: the handshake itself proves the backend speaks H2
    // (and TLS, when configured). Drop the driver instead of leaking it.
    driver.abort();
    Ok(())
}

// ---------------------------------------------------------------------------
// HTTP/3 CONNECT (QUIC)
// ---------------------------------------------------------------------------

fn build_h3_connect_request(authority: &str, cfg: &UpstreamConfig) -> Result<http::Request<()>> {
    let uri: http::Uri = format!("https://{}", authority)
        .parse()
        .with_context(|| format!("invalid HTTP/3 CONNECT authority: {}", authority))?;
    let mut builder = http::Request::builder()
        .method(http::Method::CONNECT)
        .uri(uri)
        .version(http::Version::HTTP_3);
    if let Some(auth) = basic_auth_value(cfg)? {
        builder = builder.header("proxy-authorization", auth);
    }
    builder.body(()).context("build HTTP/3 CONNECT request")
}

/// H3 client handshake. The QUIC endpoint lives inside the driver task so it
/// stays alive for the whole connection and is released when the driver ends.
#[allow(clippy::type_complexity)]
async fn h3_handshake(
    backend: SocketAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<(
    h3::client::SendRequest<h3_quinn::OpenStreams, bytes::Bytes>,
    JoinHandle<()>,
)> {
    let name = tls_server_name(cfg, backend)?;
    let crypto = quinn::crypto::rustls::QuicClientConfig::try_from(rustls_client_config(b"h3")?)
        .map_err(|err| anyhow!("QUIC TLS config failed: {}", err))?;
    let mut client_config = quinn::ClientConfig::new(Arc::new(crypto));
    let mut transport = quinn::TransportConfig::default();
    transport.max_idle_timeout(Some(
        quinn::VarInt::from_u64(30_000)
            .map_err(|_| anyhow!("invalid QUIC idle timeout"))?
            .into(),
    ));
    client_config.transport_config(Arc::new(transport));

    let bind: SocketAddr = if backend.is_ipv4() {
        "0.0.0.0:0".parse().context("parse QUIC bind address")?
    } else {
        "[::]:0".parse().context("parse QUIC bind address")?
    };
    let mut endpoint = quinn::Endpoint::client(bind).context("create QUIC endpoint")?;
    endpoint.set_default_client_config(client_config);

    let connecting = endpoint.connect(backend, &name).context("QUIC connect")?;
    let connection = tokio::time::timeout(timeout, connecting)
        .await
        .context("QUIC connect timeout")?
        .context("QUIC connect failed")?;
    let quic = h3_quinn::Connection::new(connection);
    let (mut driver, sender) = tokio::time::timeout(timeout, h3::client::new(quic))
        .await
        .context("h3 handshake timeout")?
        .context("h3 handshake failed")?;
    let driver_task = tokio::spawn(async move {
        let _endpoint = endpoint;
        let _ = future::poll_fn(|cx| driver.poll_close(cx)).await;
    });
    Ok((sender, driver_task))
}

async fn connect_h3(
    backend: SocketAddr,
    target: TargetAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<UpstreamStream> {
    let (mut sender, driver) = h3_handshake(backend, cfg, timeout).await?;
    let request = build_h3_connect_request(&target_authority(&target), cfg)?;
    let mut stream = tokio::time::timeout(timeout, sender.send_request(request))
        .await
        .context("h3 CONNECT request timeout")?
        .context("h3 CONNECT request failed")?;
    // Do not finish the request here: for a classic CONNECT tunnel the same
    // stream carries user data in both directions after the response headers.
    // The bridge task finishes it when the local side reaches EOF.
    let response = tokio::time::timeout(timeout, stream.recv_response())
        .await
        .context("h3 CONNECT response timeout")?
        .context("h3 CONNECT response failed")?;
    if !response.status().is_success() {
        return Err(anyhow!(
            "http/3 proxy CONNECT rejected with status {}",
            response.status()
        ));
    }

    let (mut send, mut recv) = stream.split();
    let (client_io, proxy_io) = tokio::io::duplex(TUNNEL_BUFFER_BYTES);
    // One task reads caller bytes, another writes proxy bytes: split the
    // proxy-side endpoint so `client_io` can be returned to the caller.
    let (mut proxy_read, mut proxy_write) = tokio::io::split(proxy_io);

    // Keep the H3 sender and driver handle alive for the tunnel's lifetime.
    // Dropping `sender` closes the H3 connection, which ends the driver task
    // and releases the QUIC endpoint held there.
    tokio::spawn(async move {
        let _keepalive = (sender, driver);
        let mut buf = vec![0u8; TUNNEL_BUFFER_BYTES];
        loop {
            match proxy_read.read(&mut buf).await {
                Ok(0) | Err(_) => {
                    let _ = send.finish().await;
                    break;
                }
                Ok(n) => {
                    let chunk = bytes::Bytes::copy_from_slice(&buf[..n]);
                    if send.send_data(chunk).await.is_err() {
                        break;
                    }
                }
            }
        }
    });

    tokio::spawn(async move {
        loop {
            match recv.recv_data().await {
                Ok(Some(mut chunk)) => {
                    let data = chunk.copy_to_bytes(chunk.remaining());
                    if proxy_write.write_all(&data).await.is_err() {
                        break;
                    }
                }
                Ok(None) | Err(_) => break,
            }
        }
        let _ = proxy_write.shutdown().await;
    });

    Ok(UpstreamStream::Tunneled(client_io))
}

async fn probe_h3(
    backend: SocketAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<()> {
    let (_sender, driver) = h3_handshake(backend, cfg, timeout).await?;
    // No request is issued: a completed QUIC + H3 handshake is enough.
    driver.abort();
    Ok(())
}

// ---------------------------------------------------------------------------
// Tests (no network required)
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, Ipv6Addr};

    #[test]
    fn protocol_parse_accepts_documented_aliases() {
        for raw in ["socks5", "SOCKS", " SoCkS5 "] {
            assert_eq!(ProxyProtocol::parse(raw).unwrap(), ProxyProtocol::Socks5);
        }
        for raw in ["socks4", "SOCKS4a"] {
            assert_eq!(ProxyProtocol::parse(raw).unwrap(), ProxyProtocol::Socks4);
        }
        for raw in ["http", "HTTP1", "connect"] {
            assert_eq!(ProxyProtocol::parse(raw).unwrap(), ProxyProtocol::HttpConnect);
        }
        for raw in ["h2", "Http2", "H2C"] {
            assert_eq!(ProxyProtocol::parse(raw).unwrap(), ProxyProtocol::Http2Connect);
        }
        for raw in ["h3", "HTTP3", "quic"] {
            assert_eq!(ProxyProtocol::parse(raw).unwrap(), ProxyProtocol::Http3Connect);
        }
        assert!(ProxyProtocol::parse("socks6").is_err());
        assert!(ProxyProtocol::parse("").is_err());
    }

    #[test]
    fn legacy_config_without_protocol_stays_socks5() {
        let default: UpstreamConfig = serde_json::from_str("{}").unwrap();
        assert_eq!(default.protocol, ProxyProtocol::Socks5);
        assert_eq!(default, UpstreamConfig::default());

        for raw in [
            r#"{"username":"u"}"#,
            r#"{"protocol":null}"#,
            r#"{"protocol":"something_old"}"#,
        ] {
            let cfg: UpstreamConfig = serde_json::from_str(raw).unwrap();
            assert_eq!(cfg.protocol, ProxyProtocol::Socks5);
        }
    }

    #[test]
    fn protocol_properties_match_capabilities() {
        assert_eq!(ProxyProtocol::Socks5.as_str(), "socks5");
        assert_eq!(ProxyProtocol::Socks4.as_str(), "socks4");
        assert_eq!(ProxyProtocol::HttpConnect.as_str(), "http");
        assert_eq!(ProxyProtocol::Http2Connect.as_str(), "h2");
        assert_eq!(ProxyProtocol::Http3Connect.as_str(), "h3");

        assert!(ProxyProtocol::Socks5.supports_udp());
        assert!(!ProxyProtocol::Socks4.supports_udp());
        assert!(!ProxyProtocol::Http2Connect.supports_udp());
        assert!(ProxyProtocol::Http3Connect.is_tls());
        // H2 TLS depends on config, which this accessor cannot see.
        assert!(!ProxyProtocol::Http2Connect.is_tls());
    }

    #[test]
    fn socks4_request_encodes_ipv4_and_user_id() {
        let target = TargetAddr::Ip(SocketAddr::new(
            IpAddr::V4(Ipv4Addr::new(93, 184, 216, 34)),
            8080,
        ));
        let request = build_socks4_request(&target, "user").unwrap();
        assert_eq!(
            request,
            vec![0x04, 0x01, 0x1f, 0x90, 93, 184, 216, 34, b'u', b's', b'e', b'r', 0]
        );
    }

    #[test]
    fn socks4_request_encodes_domain_as_socks4a() {
        let target = TargetAddr::Domain("example.com".to_owned(), 443);
        let request = build_socks4_request(&target, "").unwrap();
        let mut expected = vec![0x04, 0x01, 0x01, 0xbb, 0, 0, 0, 1, 0];
        expected.extend_from_slice(b"example.com");
        expected.push(0);
        assert_eq!(request, expected);
    }

    #[test]
    fn socks4_request_rejects_ipv6_and_invalid_domain() {
        let target = TargetAddr::Ip(SocketAddr::new(
            IpAddr::V6(Ipv6Addr::LOCALHOST),
            443,
        ));
        assert!(build_socks4_request(&target, "").is_err());
        assert!(build_socks4_request(&TargetAddr::Domain("a\0b".to_owned(), 80), "").is_err());
        assert!(build_socks4_request(&TargetAddr::Domain("x".repeat(256), 80), "").is_err());
    }

    #[test]
    fn socks4_reply_parsing() {
        assert!(parse_socks4_reply(&[0, 0x5a, 0, 0, 0, 0, 0, 0]).is_ok());
        assert!(parse_socks4_reply(&[0, 0x5b, 0, 0, 0, 0, 0, 0]).is_err());
        assert!(parse_socks4_reply(&[0, 0x5a, 0, 0]).is_err());
    }

    #[test]
    fn http_connect_request_and_basic_auth() {
        let cfg = UpstreamConfig {
            username: Some("alice".to_owned()),
            password: Some("s3cret".to_owned()),
            ..UpstreamConfig::default()
        };
        let request = build_http_connect_request("example.com:443", &cfg).unwrap();
        let text = String::from_utf8(request).unwrap();
        // "alice:s3cret" base64 is "YWxpY2U6czNjcmV0".
        assert!(text.starts_with("CONNECT example.com:443 HTTP/1.1\r\n"));
        assert!(text.contains("Host: example.com:443\r\n"));
        assert!(text.contains("Proxy-Connection: Keep-Alive\r\n"));
        assert!(text.contains("Proxy-Authorization: Basic YWxpY2U6czNjcmV0\r\n"));
        assert!(text.ends_with("\r\n\r\n"));

        let anonymous = build_http_connect_request("127.0.0.1:80", &UpstreamConfig::default()).unwrap();
        let anonymous = String::from_utf8(anonymous).unwrap();
        assert!(!anonymous.contains("Proxy-Authorization"));
    }

    #[test]
    fn http_head_delimiter_and_status_parsing() {
        let head = b"HTTP/1.1 200 Connection established\r\nProxy-Agent: test\r\n\r\n";
        assert_eq!(find_http_head_end(head), Some(head.len()));
        assert_eq!(parse_http_status(head).unwrap(), 200);
        assert_eq!(parse_http_connect_head(head).unwrap(), 200);

        let rejected = b"HTTP/1.1 407 Proxy Authentication Required\r\n\r\n";
        assert!(parse_http_connect_head(rejected).is_err());
        assert!(parse_http_connect_head(b"HTTP/1.1 200 OK\r\n").is_err());
        assert!(parse_http_status(b"garbage").is_err());
        assert!(parse_http_status(b"HTTP/1.1 20 OK\r\n\r\n").is_err());
    }

    #[test]
    fn h2_and_h3_connect_requests_carry_authority_and_auth() {
        let cfg = UpstreamConfig {
            username: Some("user".to_owned()),
            password: None,
            ..UpstreamConfig::default()
        };
        let h2 = build_h2_connect_request("[::1]:443", &cfg).unwrap();
        assert_eq!(h2.method(), http::Method::CONNECT);
        assert_eq!(h2.version(), http::Version::HTTP_2);
        assert_eq!(h2.uri().authority().unwrap().as_str(), "[::1]:443");
        assert!(h2.headers().contains_key("proxy-authorization"));

        let h3 = build_h3_connect_request("example.com:443", &cfg).unwrap();
        assert_eq!(h3.method(), http::Method::CONNECT);
        assert_eq!(h3.version(), http::Version::HTTP_3);
        assert_eq!(h3.uri().authority().unwrap().as_str(), "example.com:443");
    }
}

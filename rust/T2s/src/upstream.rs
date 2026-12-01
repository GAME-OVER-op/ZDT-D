//! Upstream proxy abstraction for TCP forwarding.
//!
//! The CLI/backend decide which proxy protocol a backend speaks; this module
//! turns that decision plus a target address into a single stream that the
//! existing relay code can treat like a plain TCP connection. SOCKS5 keeps the
//! established direct path; the other protocols adapt their TCP/TLS socket
//! or CONNECT stream to the same I/O interface.
//!
//! No module here performs DNS resolution or any request to the public
//! internet: all I/O goes to the configured backend address.

use anyhow::{anyhow, Context, Result};
use base64::Engine;
use bytes::{Buf, Bytes};
use h3::ConnectionState;
use http::{uri::Authority, StatusCode, Version};
use serde::{Deserialize, Serialize};
use std::{
    borrow::Cow,
    future::{poll_fn, Future},
    io,
    net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr},
    pin::Pin,
    sync::Arc,
    task::{ready, Context as TaskContext, Poll},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader, DuplexStream, ReadBuf},
    net::TcpStream,
    sync::oneshot,
    task::JoinHandle,
    time::{timeout_at, Instant},
};

pub use crate::socks5::TargetAddr;

use crate::coord::DialPurpose;

mod h3_quic;

/// Maximum accepted HTTP/1.x response head before we give up.
const MAX_HTTP_HEAD_BYTES: usize = 16 * 1024;
/// Bound the amount of data read or queued in a single tunnel write.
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
            "http" | "http1" | "connect" | "http-connect" | "http_connect" => Ok(Self::HttpConnect),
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
    pub fn supports_udp(&self) -> bool {
        matches!(self, Self::Socks5)
    }

    pub fn supports_tls_name(&self) -> bool {
        matches!(self, Self::HttpConnect | Self::Http2Connect | Self::Http3Connect)
    }

    /// Whether the protocol always uses TLS, even without a TLS name.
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
    /// Selects TLS for HTTP/1.1 or H2. With an explicitly empty name the
    /// certificate must match the backend IP. HTTP/3 always uses TLS.
    #[serde(default)]
    pub tls_server_name: Option<String>,
}

impl UpstreamConfig {
    fn uses_tls(&self) -> bool {
        self.protocol.is_tls() || (self.protocol.supports_tls_name() && self.tls_server_name.is_some())
    }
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

pub trait ProxyIo: AsyncRead + AsyncWrite + Send + Unpin {}
impl<T: AsyncRead + AsyncWrite + Send + Unpin> ProxyIo for T {}

/// The stream handed to the relay loop. Keep the existing raw TCP path for
/// direct and SOCKS connections; adapt HTTP transports behind the same API.
pub enum UpstreamStream {
    Tcp(TcpStream),
    Http(Box<dyn ProxyIo>),
    Quic {
        stream: DuplexStream,
        relay: JoinHandle<()>,
        send_finished: Option<oneshot::Receiver<()>>,
        relay_error: Arc<parking_lot::Mutex<Option<String>>>,
    },
}

impl Drop for UpstreamStream {
    fn drop(&mut self) {
        if let Self::Quic { relay, .. } = self {
            relay.abort();
        }
    }
}

impl UpstreamStream {
    /// Peer address is only meaningful for a real TCP connection. Tunneled
    /// streams are backed by an in-memory pipe and report `Unsupported`.
    #[allow(dead_code)]
    pub fn peer_addr(&self) -> io::Result<SocketAddr> {
        match self {
            Self::Tcp(stream) => stream.peer_addr(),
            Self::Http(_) | Self::Quic { .. } => Err(io::Error::new(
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
            Self::Http(stream) => Pin::new(stream).poll_read(cx, buf),
            Self::Quic { stream, relay_error, .. } => {
                if buf.remaining() == 0 {
                    return Poll::Ready(Ok(()));
                }
                let before = buf.filled().len();
                ready!(Pin::new(stream).poll_read(cx, buf))?;
                if buf.filled().len() == before {
                    if let Some(error) = relay_error.lock().as_ref() {
                        return Poll::Ready(Err(io::Error::new(io::ErrorKind::ConnectionReset, error.clone())));
                    }
                }
                Poll::Ready(Ok(()))
            }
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
            Self::Http(stream) => Pin::new(stream).poll_write(cx, buf),
            Self::Quic { stream, .. } => Pin::new(stream).poll_write(cx, buf),
        }
    }

    fn poll_flush(self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        match self.get_mut() {
            Self::Tcp(stream) => Pin::new(stream).poll_flush(cx),
            Self::Http(stream) => Pin::new(stream).poll_flush(cx),
            Self::Quic { stream, .. } => Pin::new(stream).poll_flush(cx),
        }
    }

    fn poll_shutdown(self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        match self.get_mut() {
            Self::Tcp(stream) => Pin::new(stream).poll_shutdown(cx),
            Self::Http(stream) => Pin::new(stream).poll_shutdown(cx),
            Self::Quic { stream, send_finished, relay_error, .. } => {
                ready!(Pin::new(stream).poll_shutdown(cx))?;
                // DuplexStream shutdown only signals the relay. Do not let the
                // caller discard its last buffered upload before we send FIN.
                if let Some(finished) = send_finished {
                    let sent = ready!(Pin::new(finished).poll(cx));
                    *send_finished = None;
                    sent.map_err(|_| io::Error::new(
                        io::ErrorKind::BrokenPipe,
                        relay_error.lock().clone().unwrap_or_else(|| "HTTP/3 send stream closed before FIN was confirmed".to_owned()),
                    ))?;
                }
                Poll::Ready(Ok(()))
            }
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
            serialized(backend, purpose, connect_http_connect(backend, target, cfg, timeout)).await
        }
        ProxyProtocol::Http2Connect => {
            serialized(backend, purpose, connect_h2(backend, target, cfg, timeout)).await
        }
        ProxyProtocol::Http3Connect => {
            serialized(backend, purpose, connect_h3(backend, target, cfg, timeout)).await
        }
    }
}

/// Probe only `backend`, without sending a CONNECT to a destination. SOCKS4
/// and HTTP/1.1 lack a protocol-level handshake, so probe the TCP/TLS layer.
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
        ProxyProtocol::Socks4 => {
            serialized(backend, purpose, async { connect_tcp(backend, Instant::now() + timeout).await.map(|_| ()) }).await
        }
        ProxyProtocol::HttpConnect => {
            serialized(backend, purpose, async {
                open_http_transport(backend, cfg, b"http/1.1", Instant::now() + timeout).await.map(|_| ())
            }).await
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

fn handshake_deadline(deadline: Instant) -> Instant {
    deadline.min(Instant::now() + Duration::from_secs(3))
}

/// A failure in the connection to the proxy itself, not to the target.
/// CONNECT refusals and timeouts must not demote a backend by themselves.
#[derive(Debug)]
pub(crate) struct BackendFailure(&'static str);

impl std::fmt::Display for BackendFailure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.0)
    }
}

impl std::error::Error for BackendFailure {}

async fn connect_tcp(backend: SocketAddr, deadline: Instant) -> Result<TcpStream> {
    timeout_at(deadline, TcpStream::connect(backend))
        .await
        .context(BackendFailure("upstream TCP connect timeout"))?
        .context(BackendFailure("upstream TCP connect failed"))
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

fn tls_server_name(cfg: &UpstreamConfig, backend: SocketAddr) -> String {
    let name = cfg.tls_server_name.as_deref().unwrap_or("").trim();
    if name.is_empty() {
        backend.ip().to_string()
    } else {
        name.to_owned()
    }
}

/// Build RFC authority form from the original target, not a Host/SNI hint.
/// Require a bare hostname or IP before putting untrusted input on the wire.
fn target_authority(target: &TargetAddr) -> Result<Authority> {
    let (authority, port) = match target {
        TargetAddr::Ip(SocketAddr::V6(addr)) if addr.scope_id() != 0 => {
            anyhow::bail!("scoped IPv6 is not a valid HTTP CONNECT target");
        }
        TargetAddr::Ip(addr) => (addr.to_string(), addr.port()),
        TargetAddr::Domain(host, port) => match host.parse::<IpAddr>() {
            Ok(ip) => (SocketAddr::new(ip, *port).to_string(), *port),
            Err(_) => {
                rustls::pki_types::DnsName::try_from(host.as_str())
                    .map_err(|_| anyhow!("invalid HTTP CONNECT hostname"))?;
                (format!("{host}:{port}"), *port)
            }
        },
    };
    if port == 0 {
        anyhow::bail!("HTTP CONNECT requires a nonzero target port");
    }
    authority.parse().context("invalid HTTP CONNECT authority")
}

fn basic_auth_value(cfg: &UpstreamConfig) -> Result<Option<String>> {
    let Some(user) = cfg.username.as_deref() else {
        return Ok(None);
    };
    let password = cfg.password.as_deref().unwrap_or("");
    validate_basic_auth(user, password)?;
    let credentials = format!("{}:{}", user, password);
    let encoded = base64::engine::general_purpose::STANDARD.encode(credentials.as_bytes());
    Ok(Some(format!("Basic {}", encoded)))
}

pub(crate) fn validate_basic_auth(user: &str, password: &str) -> Result<()> {
    if user.contains(':') || user.chars().chain(password.chars()).any(char::is_control) {
        anyhow::bail!("invalid HTTP proxy Basic credentials");
    }
    Ok(())
}

/// Explicit provider avoids the rustls "two features installed" panic when
/// both `ring` (pulled in by quinn) and `aws-lc-rs` are enabled together.
fn rustls_client_config(alpn: &[u8]) -> Result<rustls::ClientConfig> {
    let roots = rustls::RootCertStore {
        roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
    };
    client_config_with_roots(alpn, roots)
}

fn client_config_with_roots(alpn: &[u8], roots: rustls::RootCertStore) -> Result<rustls::ClientConfig> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let mut config = rustls::ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .context("rustls protocol versions")?
        .with_root_certificates(roots)
        .with_no_client_auth();
    config.alpn_protocols = vec![alpn.to_vec()];
    Ok(config)
}

async fn open_http_transport(
    backend: SocketAddr,
    cfg: &UpstreamConfig,
    alpn: &[u8],
    deadline: Instant,
) -> Result<UpstreamStream> {
    let tcp = connect_tcp(backend, deadline).await?;
    if cfg.uses_tls() {
        let tls = open_tls(tcp, tls_server_name(cfg, backend), rustls_client_config(alpn)?, alpn, deadline).await?;
        Ok(UpstreamStream::Http(Box::new(tls)))
    } else {
        Ok(UpstreamStream::Tcp(tcp))
    }
}

async fn open_tls(
    tcp: TcpStream,
    name: String,
    config: rustls::ClientConfig,
    alpn: &[u8],
    deadline: Instant,
) -> Result<tokio_rustls::client::TlsStream<TcpStream>> {
    let server_name = rustls::pki_types::ServerName::try_from(name)
        .map_err(|_| anyhow!(BackendFailure("invalid upstream TLS server name")))?;
    let connector = tokio_rustls::TlsConnector::from(Arc::new(config));
    let tls = timeout_at(deadline, connector.connect(server_name, tcp))
        .await
        .context(BackendFailure("upstream TLS handshake timeout"))?
        .context(BackendFailure("upstream TLS handshake failed"))?;
    match tls.get_ref().1.alpn_protocol() {
        Some(protocol) if protocol == alpn => Ok(tls),
        // Older HTTPS proxies may not implement ALPN; HTTP/1.1 is the default.
        None if alpn == b"http/1.1" => Ok(tls),
        _ => Err(anyhow!(BackendFailure("upstream TLS ALPN mismatch"))),
    }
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
        return Err(anyhow!(BackendFailure("invalid SOCKS4 reply version")));
    }
    match reply[1] {
        0x5a => Ok(()),
        0x5b => Err(anyhow!("SOCKS4 CONNECT rejected")),
        0x5c | 0x5d => Err(anyhow!(BackendFailure("SOCKS4 user ID authentication rejected"))),
        _ => Err(anyhow!(BackendFailure("invalid SOCKS4 reply status"))),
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
    let deadline = Instant::now() + timeout;
    let mut stream = connect_tcp(backend, deadline).await?;
    let hs_deadline = handshake_deadline(deadline);
    timeout_at(hs_deadline, stream.write_all(&request))
        .await
        .context("socks4 request write timeout")?
        .context("socks4 request write failed")?;
    let mut reply = [0u8; 8];
    timeout_at(hs_deadline, stream.read_exact(&mut reply))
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
    authority: &Authority,
    cfg: &UpstreamConfig,
) -> Result<Vec<u8>> {
    let mut out = Vec::with_capacity(256 + authority.as_str().len() * 2);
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
    if !matches!(version, "HTTP/1.0" | "HTTP/1.1") {
        return Err(anyhow!("invalid HTTP/1.x proxy status line"));
    }
    let code = parts
        .next()
        .ok_or_else(|| anyhow!("missing HTTP proxy status code"))?;
    if code.len() != 3 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return Err(anyhow!("invalid HTTP proxy status code"));
    }
    code.parse::<u16>()
        .with_context(|| format!("invalid http status code: {}", code))
}

pub(crate) fn parse_http_connect_head(head: &[u8]) -> Result<StatusCode> {
    if find_http_head_end(head).is_none() {
        return Err(anyhow!("incomplete http proxy response head"));
    }
    StatusCode::from_u16(parse_http_status(head)?).context("invalid HTTP proxy status code")
}

fn ensure_connect_success(status: StatusCode) -> Result<()> {
    if status == StatusCode::PROXY_AUTHENTICATION_REQUIRED {
        anyhow::bail!(BackendFailure("upstream proxy authentication rejected (HTTP 407)"));
    }
    if !status.is_success() {
        anyhow::bail!("HTTP proxy CONNECT rejected with status {status}");
    }
    Ok(())
}

/// Leave the BufReader in the tunnel so a response and the first payload in
/// the same TCP segment or TLS record are both delivered to the caller.
async fn exchange_http_connect<S: ProxyIo>(stream: S, request: &[u8], deadline: Instant) -> Result<BufReader<S>> {
    let mut stream = BufReader::new(stream);
    let exchange = async {
        stream.write_all(request).await.context("write HTTP CONNECT request")?;
        stream.flush().await.context("flush HTTP CONNECT request")?;
        let mut head = Vec::with_capacity(512);
        for _ in 0..MAX_HTTP_HEAD_BYTES {
            head.push(stream.read_u8().await.context("read HTTP proxy response")?);
            if head.ends_with(b"\r\n\r\n") {
                let status = parse_http_connect_head(&head).context(BackendFailure("invalid HTTP proxy response"))?;
                if status.is_informational() && status != StatusCode::SWITCHING_PROTOCOLS {
                    head.clear();
                    continue;
                }
                return ensure_connect_success(status);
            }
        }
        Err(anyhow!(BackendFailure("HTTP proxy response headers too large")))
    };
    timeout_at(handshake_deadline(deadline), exchange)
        .await
        .context("HTTP CONNECT handshake timeout")??;
    Ok(stream)
}

async fn connect_http_connect(
    backend: SocketAddr,
    target: TargetAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<UpstreamStream> {
    let authority = target_authority(&target)?;
    let request = build_http_connect_request(&authority, cfg)?;
    let deadline = Instant::now() + timeout;
    let stream = open_http_transport(backend, cfg, b"http/1.1", deadline).await?;
    let stream = exchange_http_connect(stream, &request, deadline).await?;
    Ok(UpstreamStream::Http(Box::new(stream)))
}

// ---------------------------------------------------------------------------
// HTTP/2 CONNECT (h2c or h2 over TLS)
// ---------------------------------------------------------------------------

fn build_multiplexed_connect_request(
    target: &TargetAddr,
    cfg: &UpstreamConfig,
    version: Version,
) -> Result<http::Request<()>> {
    let uri = http::Uri::builder()
        .authority(target_authority(target)?)
        .build()
        .context("build HTTP CONNECT URI")?;
    let mut builder = http::Request::builder()
        .method(http::Method::CONNECT)
        .uri(uri)
        .version(version);
    if let Some(auth) = basic_auth_value(cfg)? {
        let mut auth = http::HeaderValue::from_str(&auth).context("build proxy authorization header")?;
        auth.set_sensitive(true);
        builder = builder.header(http::header::PROXY_AUTHORIZATION, auth);
    }
    builder.body(()).context("build HTTP CONNECT request")
}

async fn h2_handshake(
    backend: SocketAddr,
    cfg: &UpstreamConfig,
    deadline: Instant,
) -> Result<(h2::client::SendRequest<Bytes>, h2::client::Connection<UpstreamStream>)> {
    let stream = open_http_transport(backend, cfg, b"h2", deadline).await?;
    timeout_at(deadline, h2::client::Builder::new().max_header_list_size(MAX_HTTP_HEAD_BYTES as u32).handshake(stream))
        .await
        .context(BackendFailure("HTTP/2 handshake timeout"))?
        .context(BackendFailure("HTTP/2 handshake failed"))
}

async fn connect_h2(
    backend: SocketAddr,
    target: TargetAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<UpstreamStream> {
    let request = build_multiplexed_connect_request(&target, cfg, Version::HTTP_2)?;
    let deadline = Instant::now() + timeout;
    let (client, connection) = h2_handshake(backend, cfg, deadline).await?;
    exchange_h2_connect(client, connection, request, deadline).await
}

async fn exchange_h2_connect<S: ProxyIo + 'static>(
    client: h2::client::SendRequest<Bytes>,
    connection: h2::client::Connection<S>,
    request: http::Request<()>,
    deadline: Instant,
) -> Result<UpstreamStream> {
    // h2 closes its driver after every request/stream handle has been dropped.
    tokio::spawn(connection);
    let (response, send) = timeout_at(deadline, async {
        let mut client = client.ready().await.context(BackendFailure("HTTP/2 proxy not ready"))?;
        let (response, send) = client.send_request(request, false).context("send HTTP/2 CONNECT request")?;
        let response = response.await.map_err(|err| {
            if err.is_go_away() && err.reason() != Some(h2::Reason::NO_ERROR) {
                anyhow!(err).context(BackendFailure("HTTP/2 proxy connection error"))
            } else {
                anyhow!(err).context("HTTP/2 CONNECT response failed")
            }
        })?;
        Ok::<_, anyhow::Error>((response, send))
    })
    .await
    .context("HTTP/2 CONNECT response timeout")??;
    ensure_connect_success(response.status())?;
    Ok(UpstreamStream::Http(Box::new(H2Tunnel {
        send,
        recv: response.into_body(),
        pending: Bytes::new(),
        send_closed: false,
    })))
}

struct H2Tunnel {
    send: h2::SendStream<Bytes>,
    recv: h2::RecvStream,
    pending: Bytes,
    send_closed: bool,
}

impl AsyncRead for H2Tunnel {
    fn poll_read(self: Pin<&mut Self>, cx: &mut TaskContext<'_>, dst: &mut ReadBuf<'_>) -> Poll<io::Result<()>> {
        let this = self.get_mut();
        if dst.remaining() == 0 {
            return Poll::Ready(Ok(()));
        }
        while this.pending.is_empty() {
            match ready!(this.recv.poll_data(cx)) {
                Some(data) => this.pending = data.map_err(io::Error::other)?,
                None => return Poll::Ready(Ok(())),
            }
        }
        let n = dst.remaining().min(this.pending.len());
        // Return window credit for bytes actually consumed, not whole frames.
        this.recv.flow_control().release_capacity(n).map_err(io::Error::other)?;
        dst.put_slice(&this.pending.split_to(n));
        Poll::Ready(Ok(()))
    }
}

impl AsyncWrite for H2Tunnel {
    fn poll_write(self: Pin<&mut Self>, cx: &mut TaskContext<'_>, src: &[u8]) -> Poll<io::Result<usize>> {
        let this = self.get_mut();
        if src.is_empty() {
            return Poll::Ready(Ok(0));
        }
        if this.send_closed {
            return Poll::Ready(Err(io::ErrorKind::BrokenPipe.into()));
        }
        let requested = src.len().min(TUNNEL_BUFFER_BYTES);
        this.send.reserve_capacity(requested);
        let mut capacity = this.send.capacity();
        while capacity == 0 {
            capacity = match ready!(this.send.poll_capacity(cx)) {
                Some(result) => result.map_err(io::Error::other)?,
                None => return Poll::Ready(Err(io::ErrorKind::BrokenPipe.into())),
            };
        }
        let n = capacity.min(requested);
        this.send.send_data(Bytes::copy_from_slice(&src[..n]), false).map_err(io::Error::other)?;
        Poll::Ready(Ok(n))
    }

    fn poll_flush(self: Pin<&mut Self>, _cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        // Writes pass directly to the h2 driver; there is no local write buffer.
        Poll::Ready(Ok(()))
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, _cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        if !self.send_closed {
            self.send.send_data(Bytes::new(), true).map_err(io::Error::other)?;
            self.send_closed = true;
        }
        Poll::Ready(Ok(()))
    }
}

async fn probe_h2(
    backend: SocketAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<()> {
    let deadline = Instant::now() + timeout;
    let (_client, mut connection) = h2_handshake(backend, cfg, deadline).await?;
    let mut pings = connection.ping_pong().context("HTTP/2 PING unavailable")?;
    // h2::client::handshake can finish after writing the client preface alone.
    // Drive the connection until the peer actually replies, without a target.
    timeout_at(deadline, async {
        tokio::select! {
            pong = pings.ping(h2::Ping::opaque()) => pong.map(|_| ()).context("HTTP/2 PING failed"),
            closed = &mut connection => {
                closed.context("HTTP/2 connection closed during probe")?;
                Err(anyhow!("HTTP/2 connection closed before PING ACK"))
            }
        }
    }).await.context("HTTP/2 PING timeout")?
}

// ---------------------------------------------------------------------------
// HTTP/3 CONNECT (QUIC)
// ---------------------------------------------------------------------------

struct H3Session {
    endpoint: quinn::Endpoint,
    driver: h3::client::Connection<h3_quic::Connection, Bytes>,
    sender: h3::client::SendRequest<h3_quic::RequestOpener, Bytes>,
}

async fn open_h3(
    backend: SocketAddr,
    name: &str,
    config: rustls::ClientConfig,
    deadline: Instant,
) -> Result<H3Session> {
    let crypto = quinn::crypto::rustls::QuicClientConfig::try_from(config)
        .map_err(|err| anyhow!("QUIC TLS config failed: {}", err))?;
    let mut client_config = quinn::ClientConfig::new(Arc::new(crypto));
    let mut transport = quinn::TransportConfig::default();
    transport.max_idle_timeout(Some(
        quinn::VarInt::from_u32(30_000).into(),
    ));
    client_config.transport_config(Arc::new(transport));

    let bind_ip = if backend.is_ipv4() {
        IpAddr::V4(Ipv4Addr::UNSPECIFIED)
    } else {
        IpAddr::V6(Ipv6Addr::UNSPECIFIED)
    };
    let mut endpoint = quinn::Endpoint::client(SocketAddr::new(bind_ip, 0)).context("create QUIC endpoint")?;
    endpoint.set_default_client_config(client_config);

    let connecting = endpoint.connect(backend, name).context(BackendFailure("QUIC connect failed"))?;
    let connection = timeout_at(deadline, connecting)
        .await
        .context(BackendFailure("QUIC connect timeout"))?
        .context(BackendFailure("QUIC connect failed"))?;
    let quic = h3_quic::Connection::new(connection);
    let mut builder = h3::client::builder();
    builder.max_field_section_size(MAX_HTTP_HEAD_BYTES as u64);
    let (mut driver, sender) = timeout_at(deadline, builder.build(quic))
        .await
        .context(BackendFailure("HTTP/3 handshake timeout"))?
        .context(BackendFailure("HTTP/3 handshake failed"))?;
    // h3's builder writes local SETTINGS, but does not await the peer. The
    // pinned h3's ConnectionState borrows settings only after receiving them.
    timeout_at(deadline, poll_fn(|cx| {
        if let Poll::Ready(error) = driver.poll_close(cx) {
            return Poll::Ready(Err(error));
        }
        if matches!(driver.settings(), Cow::Borrowed(_)) {
            Poll::Ready(Ok(()))
        } else {
            Poll::Pending
        }
    }))
    .await
    .context(BackendFailure("HTTP/3 peer SETTINGS timeout"))?
    .context(BackendFailure("HTTP/3 peer SETTINGS failed"))?;
    Ok(H3Session { endpoint, driver, sender })
}

async fn connect_h3(
    backend: SocketAddr,
    target: TargetAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<UpstreamStream> {
    let request = build_multiplexed_connect_request(&target, cfg, Version::HTTP_3)?;
    let deadline = Instant::now() + timeout;
    let session = open_h3(backend, &tls_server_name(cfg, backend), rustls_client_config(b"h3")?, deadline).await?;
    exchange_h3_connect(session, request, deadline).await
}

async fn exchange_h3_connect(
    session: H3Session,
    request: http::Request<()>,
    deadline: Instant,
) -> Result<UpstreamStream> {
    let H3Session { endpoint, mut driver, mut sender } = session;
    let exchange = async {
        let mut stream = sender.send_request(request).await.context("send HTTP/3 CONNECT request")?;
        loop {
            let response = stream.recv_response().await.context("receive HTTP/3 CONNECT response")?;
            if !response.status().is_informational() {
                ensure_connect_success(response.status())?;
                return Ok(stream);
            }
        }
    };
    let stream = timeout_at(deadline, async {
        tokio::select! {
            result = exchange => result,
            error = driver.wait_idle() => Err(anyhow!(error).context("HTTP/3 connection closed during CONNECT")),
        }
    }).await.context("HTTP/3 CONNECT response timeout")??;

    let (mut send, mut recv) = stream.split();
    let (client_io, proxy_io) = tokio::io::duplex(TUNNEL_BUFFER_BYTES);
    let (mut proxy_read, mut proxy_write) = tokio::io::split(proxy_io);
    let (finished, send_finished) = oneshot::channel();
    let relay_error = Arc::new(parking_lot::Mutex::new(None));
    let report_error = Arc::clone(&relay_error);

    let relay = tokio::spawn(async move {
        // Dropping the last SendRequest closes H3. Keep it and the endpoint
        // alive for both halves, not just until the upload sends FIN.
        let _keepalive = (endpoint, sender);
        let mut finished = Some(finished);
        let upload = async {
            let mut buf = vec![0u8; TUNNEL_BUFFER_BYTES];
            loop {
                let n = proxy_read.read(&mut buf).await?;
                if n == 0 {
                    send.finish().await.context("finish HTTP/3 request stream")?;
                    if let Some(finished) = finished.take() {
                        let _ = finished.send(());
                    }
                    return Ok::<(), anyhow::Error>(());
                }
                send.send_data(Bytes::copy_from_slice(&buf[..n])).await.context("send HTTP/3 tunnel data")?;
            }
        };
        let download = async {
            while let Some(mut chunk) = recv.recv_data().await.context("receive HTTP/3 tunnel data")? {
                while chunk.has_remaining() {
                    let n = proxy_write.write(chunk.chunk()).await?;
                    if n == 0 {
                        return Err(io::Error::from(io::ErrorKind::WriteZero).into());
                    }
                    chunk.advance(n);
                }
            }
            proxy_write.shutdown().await?;
            Ok(())
        };
        let result = tokio::select! {
            result = async { tokio::try_join!(upload, download) } => result,
            error = driver.wait_idle() => Err(anyhow!(error)),
        };
        if let Err(error) = result {
            // Publish the error before closing the duplex halves. The caller
            // must see an I/O error, not a successful EOF, after a proxy reset.
            *report_error.lock() = Some(format!("{error:#}"));
            tracing::debug!("HTTP/3 tunnel closed: {error:#}");
        }
    });

    Ok(UpstreamStream::Quic { stream: client_io, relay, send_finished: Some(send_finished), relay_error })
}

async fn probe_h3(
    backend: SocketAddr,
    cfg: &UpstreamConfig,
    timeout: Duration,
) -> Result<()> {
    open_h3(backend, &tls_server_name(cfg, backend), rustls_client_config(b"h3")?, Instant::now() + timeout).await?;
    Ok(())
}

// ---------------------------------------------------------------------------
// Parser and loopback regression tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod loopback_tests;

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
        let request = build_http_connect_request(&"example.com:443".parse().unwrap(), &cfg).unwrap();
        let text = String::from_utf8(request).unwrap();
        // "alice:s3cret" base64 is "YWxpY2U6czNjcmV0".
        assert!(text.starts_with("CONNECT example.com:443 HTTP/1.1\r\n"));
        assert!(text.contains("Host: example.com:443\r\n"));
        assert!(text.contains("Proxy-Connection: Keep-Alive\r\n"));
        assert!(text.contains("Proxy-Authorization: Basic YWxpY2U6czNjcmV0\r\n"));
        assert!(text.ends_with("\r\n\r\n"));

        let anonymous = build_http_connect_request(&"127.0.0.1:80".parse().unwrap(), &UpstreamConfig::default()).unwrap();
        let anonymous = String::from_utf8(anonymous).unwrap();
        assert!(!anonymous.contains("Proxy-Authorization"));
    }

    #[test]
    fn http_head_delimiter_and_status_parsing() {
        let head = b"HTTP/1.1 200 Connection established\r\nProxy-Agent: test\r\n\r\n";
        assert_eq!(find_http_head_end(head), Some(head.len()));
        assert_eq!(parse_http_status(head).unwrap(), 200);
        assert_eq!(parse_http_connect_head(head).unwrap(), StatusCode::OK);

        let rejected = b"HTTP/1.1 407 Proxy Authentication Required\r\n\r\n";
        let failure = ensure_connect_success(parse_http_connect_head(rejected).unwrap()).unwrap_err();
        assert!(failure.is::<BackendFailure>());
        assert!(!ensure_connect_success(StatusCode::BAD_GATEWAY).unwrap_err().is::<BackendFailure>());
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
        let h2 = build_multiplexed_connect_request(&TargetAddr::Ip("[::1]:443".parse().unwrap()), &cfg, Version::HTTP_2).unwrap();
        assert_eq!(h2.method(), http::Method::CONNECT);
        assert_eq!(h2.version(), http::Version::HTTP_2);
        assert_eq!(h2.uri().authority().unwrap().as_str(), "[::1]:443");
        assert!(h2.headers().contains_key("proxy-authorization"));

        let h3 = build_multiplexed_connect_request(&TargetAddr::Domain("example.com".to_owned(), 443), &cfg, Version::HTTP_3).unwrap();
        assert_eq!(h3.method(), http::Method::CONNECT);
        assert_eq!(h3.version(), http::Version::HTTP_3);
        assert_eq!(h3.uri().authority().unwrap().as_str(), "example.com:443");
        assert!(h3.uri().scheme().is_none());
        assert!(h3.uri().path_and_query().is_none());
    }

    #[test]
    fn connect_authority_requires_a_bare_host_and_port() {
        for host in ["", "bad host.test", "host.test:80", "host.test/abc", "host.test@other.test", "a\nb.test"] {
            assert!(target_authority(&TargetAddr::Domain(host.to_owned(), 443)).is_err());
        }
        assert!(target_authority(&TargetAddr::Domain("host.test".to_owned(), 0)).is_err());
        assert_eq!(target_authority(&TargetAddr::Domain("::1".to_owned(), 443)).unwrap().as_str(), "[::1]:443");
        assert_eq!(target_authority(&TargetAddr::Domain("host.test.".to_owned(), 80)).unwrap().as_str(), "host.test.:80");
    }
}

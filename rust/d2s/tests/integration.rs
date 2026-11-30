use d2s::{backend::BackendState, start, Config};
use std::{
    net::{IpAddr, SocketAddr},
    sync::{Arc, atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering}},
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, copy_bidirectional},
    net::{TcpListener, TcpStream},
    sync::watch,
    task::JoinHandle,
};

struct EchoServer {
    addr: SocketAddr,
    shutdown: watch::Sender<bool>,
    task: JoinHandle<()>,
}

impl EchoServer {
    async fn start() -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let (shutdown, mut rx) = watch::channel(false);
        let task = tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = rx.changed() => break,
                    accepted = listener.accept() => {
                        let Ok((mut stream, _)) = accepted else { continue; };
                        tokio::spawn(async move {
                            let mut buf = [0u8; 2048];
                            loop {
                                match stream.read(&mut buf).await {
                                    Ok(0) | Err(_) => break,
                                    Ok(n) => {
                                        if stream.write_all(&buf[..n]).await.is_err() { break; }
                                    }
                                }
                            }
                        });
                    }
                }
            }
        });
        Self { addr, shutdown, task }
    }

    async fn stop(self) {
        let _ = self.shutdown.send(true);
        let _ = self.task.await;
    }
}

struct MockSocks {
    addr: SocketAddr,
    fail: Arc<AtomicBool>,
    fail_once: Arc<AtomicBool>,
    blackhole: Arc<AtomicBool>,
    stall_reply_ms: Arc<AtomicU64>,
    accepts: Arc<AtomicUsize>,
    connects: Arc<AtomicUsize>,
    shutdown: watch::Sender<bool>,
    task: JoinHandle<()>,
}

impl MockSocks {
    async fn start(initially_failing: bool) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let fail = Arc::new(AtomicBool::new(initially_failing));
        let fail_once = Arc::new(AtomicBool::new(false));
        let blackhole = Arc::new(AtomicBool::new(false));
        let stall_reply_ms = Arc::new(AtomicU64::new(0));
        let accepts = Arc::new(AtomicUsize::new(0));
        let connects = Arc::new(AtomicUsize::new(0));
        let (shutdown, mut rx) = watch::channel(false);
        let fail_task = fail.clone();
        let fail_once_task = fail_once.clone();
        let blackhole_task = blackhole.clone();
        let stall_task = stall_reply_ms.clone();
        let accepts_task = accepts.clone();
        let connects_task = connects.clone();
        let task = tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = rx.changed() => break,
                    accepted = listener.accept() => {
                        let Ok((stream, _)) = accepted else { continue; };
                        accepts_task.fetch_add(1, Ordering::Relaxed);
                        let fail = fail_task.clone();
                        let fail_once = fail_once_task.clone();
                        let blackhole = blackhole_task.clone();
                        let stall = stall_task.clone();
                        let connects = connects_task.clone();
                        tokio::spawn(async move {
                            let _ = handle_mock_socks(stream, fail, fail_once, blackhole, stall, connects).await;
                        });
                    }
                }
            }
        });
        Self { addr, fail, fail_once, blackhole, stall_reply_ms, accepts, connects, shutdown, task }
    }

    fn set_failing(&self, value: bool) {
        self.fail.store(value, Ordering::Relaxed);
    }

    fn fail_next(&self) {
        self.fail_once.store(true, Ordering::Relaxed);
    }

    fn set_blackhole(&self, value: bool) {
        self.blackhole.store(value, Ordering::Relaxed);
    }

    fn set_stall_reply_ms(&self, ms: u64) {
        self.stall_reply_ms.store(ms, Ordering::Relaxed);
    }

    fn reset_count(&self) {
        self.connects.store(0, Ordering::Relaxed);
    }

    fn count(&self) -> usize {
        self.connects.load(Ordering::Relaxed)
    }

    fn reset_accept_count(&self) {
        self.accepts.store(0, Ordering::Relaxed);
    }

    fn accept_count(&self) -> usize {
        self.accepts.load(Ordering::Relaxed)
    }

    async fn stop(self) {
        let _ = self.shutdown.send(true);
        let _ = self.task.await;
    }
}

async fn handle_mock_socks(
    mut client: TcpStream,
    fail: Arc<AtomicBool>,
    fail_once: Arc<AtomicBool>,
    blackhole: Arc<AtomicBool>,
    stall_reply_ms: Arc<AtomicU64>,
    connects: Arc<AtomicUsize>,
) -> std::io::Result<()> {
    let mut greeting = [0u8; 2];
    client.read_exact(&mut greeting).await?;
    let mut methods = vec![0u8; greeting[1] as usize];
    client.read_exact(&mut methods).await?;
    client.write_all(&[0x05, 0x00]).await?;

    let mut request = [0u8; 4];
    client.read_exact(&mut request).await?;
    let target = read_target(&mut client, request[3]).await?;
    connects.fetch_add(1, Ordering::Relaxed);

    let stall = stall_reply_ms.load(Ordering::Relaxed);
    if stall > 0 {
        tokio::time::sleep(Duration::from_millis(stall)).await;
    }

    if fail.load(Ordering::Relaxed) || fail_once.swap(false, Ordering::Relaxed) {
        client.write_all(&[0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
        return Ok(());
    }

    if blackhole.load(Ordering::Relaxed) {
        client.write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
        tokio::time::sleep(Duration::from_secs(2)).await;
        return Ok(());
    }

    let mut upstream = TcpStream::connect(target).await?;
    client.write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
    let _ = copy_bidirectional(&mut client, &mut upstream).await?;
    Ok(())
}

async fn read_target(stream: &mut TcpStream, atyp: u8) -> std::io::Result<SocketAddr> {
    match atyp {
        0x01 => {
            let mut ip = [0u8; 4];
            stream.read_exact(&mut ip).await?;
            let port = read_port(stream).await?;
            Ok(SocketAddr::new(IpAddr::V4(ip.into()), port))
        }
        0x04 => {
            let mut ip = [0u8; 16];
            stream.read_exact(&mut ip).await?;
            let port = read_port(stream).await?;
            Ok(SocketAddr::new(IpAddr::V6(ip.into()), port))
        }
        0x03 => {
            let mut len = [0u8; 1];
            stream.read_exact(&mut len).await?;
            let mut host = vec![0u8; len[0] as usize];
            stream.read_exact(&mut host).await?;
            let port = read_port(stream).await?;
            let host = String::from_utf8(host)
                .map_err(|error| std::io::Error::new(std::io::ErrorKind::InvalidData, error))?;
            let mut addresses = tokio::net::lookup_host((host.as_str(), port)).await?;
            addresses.next()
                .ok_or_else(|| std::io::Error::new(std::io::ErrorKind::NotFound, "domain resolved to no addresses"))
        }
        _ => Err(std::io::Error::new(std::io::ErrorKind::InvalidData, "unsupported test ATYP")),
    }
}

async fn read_port(stream: &mut TcpStream) -> std::io::Result<u16> {
    let mut port = [0u8; 2];
    stream.read_exact(&mut port).await?;
    Ok(u16::from_be_bytes(port))
}

fn config(backends: Vec<SocketAddr>, probe_target: SocketAddr) -> Config {
    Config {
        listen: "127.0.0.1:0".parse().unwrap(),
        dnscrypt_timeout_ms: 5_000,
        backends,
        direct_fallback: true,
        connect_timeout_ms: 500,
        upstream_handshake_timeout_ms: 500,
        backend_attempt_timeout_ms: 700,
        direct_connect_timeout_ms: 700,
        route_timeout_ms: None,
        max_backend_attempts: None,
        max_connecting: None,
        client_handshake_timeout_ms: 500,
        probe_timeout_ms: 500,
        healthy_probe_interval_secs: 60,
        recovery_probe_interval_secs: 1,
        failure_threshold: 1,
        runtime_cooldown_ms: 100,
        hedge_stagger_ms: 150,
        warm_tunnels: false,
        warm_tunnel_ttl_secs: 60,
        idle_after_secs: None,
        probe_targets: vec![probe_target.to_string()],
        max_connections: 64,
        tcp_nodelay: true,
        log_level: "error".to_string(),
        status_file: None,
        status_interval_secs: 1,
        shutdown_grace_period_ms: 1000,
    }
}

#[tokio::test]
async fn shutdown_releases_router_state_even_if_the_pool_is_retained() {
    let server = start(config(vec![], "127.0.0.1:1".parse().unwrap()))
        .await
        .unwrap();
    let stats = Arc::downgrade(&server.stats);
    let pool = server.pool.clone();

    server.shutdown().await.unwrap();

    assert!(pool.snapshots().await.is_empty());
    assert!(stats.upgrade().is_none(), "the pool still retains the router");
}

async fn wait_for_green(server: &d2s::RunningServer, expected: usize) {
    for _ in 0..50 {
        let green = server
            .pool
            .snapshots()
            .await
            .into_iter()
            .filter(|entry| entry.state == BackendState::Green)
            .count();
        if green >= expected {
            return;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    panic!("timed out waiting for {expected} GREEN backend(s)");
}

async fn wait_for_state(server: &d2s::RunningServer, addr: SocketAddr, expected: BackendState) {
    for _ in 0..80 {
        let state = server
            .pool
            .snapshots()
            .await
            .into_iter()
            .find(|entry| entry.address == addr.to_string())
            .map(|entry| entry.state);
        if state == Some(expected) {
            return;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    panic!("timed out waiting for {addr} to become {expected:?}");
}

async fn roundtrip(proxy: SocketAddr, target: SocketAddr, payload: &[u8]) {
    let mut stream = TcpStream::connect(proxy).await.unwrap();
    stream.write_all(&[0x05, 0x01, 0x00]).await.unwrap();
    let mut greeting = [0u8; 2];
    stream.read_exact(&mut greeting).await.unwrap();
    assert_eq!(greeting, [0x05, 0x00]);

    let mut request = vec![0x05, 0x01, 0x00, 0x01];
    let IpAddr::V4(ip) = target.ip() else { panic!("test target must be IPv4") };
    request.extend_from_slice(&ip.octets());
    request.extend_from_slice(&target.port().to_be_bytes());
    stream.write_all(&request).await.unwrap();

    let mut reply = [0u8; 10];
    stream.read_exact(&mut reply).await.unwrap();
    assert_eq!(reply[1], 0x00);

    stream.write_all(payload).await.unwrap();
    let mut echoed = vec![0u8; payload.len()];
    stream.read_exact(&mut echoed).await.unwrap();
    assert_eq!(echoed, payload);
}


async fn roundtrip_domain(proxy: SocketAddr, host: &str, port: u16, payload: &[u8]) {
    let mut stream = TcpStream::connect(proxy).await.unwrap();
    stream.write_all(&[0x05, 0x01, 0x00]).await.unwrap();
    let mut greeting = [0u8; 2];
    stream.read_exact(&mut greeting).await.unwrap();
    assert_eq!(greeting, [0x05, 0x00]);

    let host_bytes = host.as_bytes();
    assert!(host_bytes.len() <= 255);
    let mut request = vec![0x05, 0x01, 0x00, 0x03, host_bytes.len() as u8];
    request.extend_from_slice(host_bytes);
    request.extend_from_slice(&port.to_be_bytes());
    stream.write_all(&request).await.unwrap();

    let mut reply = [0u8; 10];
    stream.read_exact(&mut reply).await.unwrap();
    assert_eq!(reply[1], 0x00);

    stream.write_all(payload).await.unwrap();
    let mut echoed = vec![0u8; payload.len()];
    stream.read_exact(&mut echoed).await.unwrap();
    assert_eq!(echoed, payload);
}

async fn open_tunnel(proxy: SocketAddr, target: SocketAddr) -> TcpStream {
    let mut stream = TcpStream::connect(proxy).await.unwrap();
    stream.write_all(&[0x05, 0x01, 0x00]).await.unwrap();
    let mut greeting = [0u8; 2];
    stream.read_exact(&mut greeting).await.unwrap();
    assert_eq!(greeting, [0x05, 0x00]);

    let mut request = vec![0x05, 0x01, 0x00, 0x01];
    let IpAddr::V4(ip) = target.ip() else { panic!("test target must be IPv4") };
    request.extend_from_slice(&ip.octets());
    request.extend_from_slice(&target.port().to_be_bytes());
    stream.write_all(&request).await.unwrap();

    let mut reply = [0u8; 10];
    stream.read_exact(&mut reply).await.unwrap();
    assert_eq!(reply[1], 0x00);
    stream
}

async fn wait_for_active_connections(server: &d2s::RunningServer, expected: u64) {
    for _ in 0..80 {
        if server.stats.active_connections.load(Ordering::Relaxed) == expected {
            return;
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
    panic!(
        "timed out waiting for active_connections={expected}; got {}",
        server.stats.active_connections.load(Ordering::Relaxed)
    );
}

#[tokio::test]
async fn weighted_selection_keeps_both_green_backends_in_use() {
    let echo = EchoServer::start().await;
    let first = MockSocks::start(false).await;
    let second = MockSocks::start(false).await;
    let server = start(config(vec![first.addr, second.addr], echo.addr)).await.unwrap();
    wait_for_green(&server, 2).await;
    first.reset_count();
    second.reset_count();

    // Latency-weighted selection is not an exact 50/50 split over four requests.
    for n in 0..64u8 {
        roundtrip(server.listen_addr, echo.addr, &[n, 1, 2, 3]).await;
    }

    assert!(first.count() > 0);
    assert!(second.count() > 0);
    assert_eq!(server.stats.direct_connections.load(Ordering::Relaxed), 0);
    server.shutdown().await.unwrap();
    first.stop().await;
    second.stop().await;
    echo.stop().await;
}


#[tokio::test]
async fn preserves_domain_targets_through_upstream_socks5() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let server = start(config(vec![backend.addr], echo.addr)).await.unwrap();
    wait_for_green(&server, 1).await;

    roundtrip_domain(server.listen_addr, "127.0.0.1", echo.addr.port(), b"domain").await;

    assert_eq!(server.stats.upstream_connections.load(Ordering::Relaxed), 1);
    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn failed_backend_is_skipped_within_the_same_request() {
    let echo = EchoServer::start().await;
    let first = MockSocks::start(false).await;
    let second = MockSocks::start(false).await;
    let server = start(config(vec![first.addr, second.addr], echo.addr)).await.unwrap();
    wait_for_green(&server, 2).await;
    // Make the first backend preferred without depending on loopback probe timing.
    server.pool.mark_runtime_success(first.addr, Duration::from_millis(1)).await;
    server.pool.mark_runtime_success(second.addr, Duration::from_secs(4)).await;
    first.reset_count();
    second.reset_count();
    first.set_failing(true);

    roundtrip(server.listen_addr, echo.addr, b"failover").await;

    assert!(first.count() >= 1);
    assert!(second.count() >= 1);
    assert_eq!(server.stats.direct_connections.load(Ordering::Relaxed), 0);
    // Runtime failure only marks the backend suspect; the forced Full probe
    // is the authority that confirms Internet loss and moves it to YELLOW.
    wait_for_state(&server, first.addr, BackendState::Yellow).await;

    server.shutdown().await.unwrap();
    first.stop().await;
    second.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn all_backends_down_uses_direct_fallback() {
    let echo = EchoServer::start().await;
    let first = MockSocks::start(true).await;
    let second = MockSocks::start(true).await;
    let server = start(config(vec![first.addr, second.addr], echo.addr)).await.unwrap();

    roundtrip(server.listen_addr, echo.addr, b"direct").await;

    assert_eq!(server.stats.direct_connections.load(Ordering::Relaxed), 1);
    assert_eq!(server.stats.upstream_connections.load(Ordering::Relaxed), 0);

    server.shutdown().await.unwrap();
    first.stop().await;
    second.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn recovered_backend_returns_to_green_pool() {
    let echo = EchoServer::start().await;
    let first = MockSocks::start(true).await;
    let second = MockSocks::start(false).await;
    let server = start(config(vec![first.addr, second.addr], echo.addr)).await.unwrap();
    wait_for_green(&server, 1).await;

    first.set_failing(false);
    // A failed Full Internet probe uses T2S-style backoff while another GREEN
    // backend is available. A forced suspect/recovery event deliberately bypasses
    // that background backoff and must be able to restore the backend immediately.
    server.pool.request_full_probe(first.addr, "integration recovery").await;
    wait_for_state(&server, first.addr, BackendState::Green).await;

    let states = server.pool.snapshots().await;
    assert_eq!(states[0].state, BackendState::Green);

    server.shutdown().await.unwrap();
    first.stop().await;
    second.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn empty_backend_pool_uses_direct_fallback() {
    let echo = EchoServer::start().await;
    let server = start(config(Vec::new(), echo.addr)).await.unwrap();

    roundtrip(server.listen_addr, echo.addr, b"direct-empty").await;

    assert_eq!(server.stats.direct_connections.load(Ordering::Relaxed), 1);
    assert_eq!(server.stats.upstream_connections.load(Ordering::Relaxed), 0);

    server.shutdown().await.unwrap();
    echo.stop().await;
}

#[tokio::test]
async fn single_backend_retries_one_transient_network_reply() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.failure_threshold = 3;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;
    backend.reset_count();
    backend.fail_next();

    roundtrip(server.listen_addr, echo.addr, b"retry-once").await;

    assert_eq!(backend.count(), 2);
    assert_eq!(server.stats.direct_connections.load(Ordering::Relaxed), 0);
    let state = server.pool.snapshots().await.into_iter().next().unwrap();
    assert_eq!(state.state, BackendState::Green);
    assert_eq!(state.consecutive_failures, 0);

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn target_failure_triggers_full_recheck_and_recovery() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.failure_threshold = 3;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;

    backend.set_failing(true);
    roundtrip(server.listen_addr, echo.addr, b"target-failure-direct").await;
    wait_for_state(&server, backend.addr, BackendState::Yellow).await;

    backend.set_failing(false);
    wait_for_green(&server, 1).await;
    roundtrip(server.listen_addr, echo.addr, b"target-failure-recovered").await;
    assert!(server.stats.upstream_connections.load(Ordering::Relaxed) >= 1);

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn socks_connect_success_without_data_plane_never_becomes_green() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    backend.set_blackhole(true);
    let server = start(config(vec![backend.addr], echo.addr)).await.unwrap();

    wait_for_state(&server, backend.addr, BackendState::Yellow).await;
    let snapshot = server.pool.snapshots().await.into_iter().next().unwrap();
    assert_eq!(snapshot.state, BackendState::Yellow);
    assert!(snapshot.internet_latency_ms.is_none());

    backend.set_blackhole(false);
    wait_for_green(&server, 1).await;

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}


#[tokio::test]
async fn legacy_idle_setting_does_not_suspend_backend_health_checks() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.idle_after_secs = Some(1);
    cfg.healthy_probe_interval_secs = 1;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;

    // Once GREEN, no DNS client is connected. Older builds stopped the health
    // scheduler after one idle second, so no later Light SOCKS handshake could
    // reach the backend. The compatibility field must no longer suspend probes.
    backend.reset_accept_count();
    tokio::time::sleep(Duration::from_millis(3_200)).await;
    assert!(
        backend.accept_count() > 0,
        "backend health checks stopped after the legacy idle_after_secs threshold"
    );

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn established_blackhole_is_forced_closed_and_releases_connection_slot() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.dnscrypt_timeout_ms = 1_000;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;

    backend.set_blackhole(true);
    let mut stream = open_tunnel(server.listen_addr, echo.addr).await;
    wait_for_active_connections(&server, 1).await;
    stream.write_all(b"will-stall").await.unwrap();

    let mut byte = [0u8; 1];
    let closed = tokio::time::timeout(Duration::from_millis(1_500), stream.read(&mut byte)).await;
    assert!(closed.is_ok(), "stalled relay was not closed within its response deadline");
    wait_for_active_connections(&server, 0).await;

    assert_eq!(server.stats.relay_stalled.load(Ordering::Relaxed), 1);
    assert_eq!(server.stats.relay_forced_closes.load(Ordering::Relaxed), 1);

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn idle_keepalive_is_not_closed_before_or_after_first_response() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.dnscrypt_timeout_ms = 600;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;

    let mut stream = open_tunnel(server.listen_addr, echo.addr).await;
    tokio::time::sleep(Duration::from_millis(800)).await;
    assert_eq!(server.stats.active_connections.load(Ordering::Relaxed), 1);

    stream.write_all(b"first").await.unwrap();
    let mut first = [0u8; 5];
    stream.read_exact(&mut first).await.unwrap();
    assert_eq!(&first, b"first");

    tokio::time::sleep(Duration::from_millis(800)).await;
    assert_eq!(server.stats.active_connections.load(Ordering::Relaxed), 1);

    stream.write_all(b"second").await.unwrap();
    let mut second = [0u8; 6];
    stream.read_exact(&mut second).await.unwrap();
    assert_eq!(&second, b"second");
    drop(stream);
    wait_for_active_connections(&server, 0).await;

    assert_eq!(server.stats.relay_stalled.load(Ordering::Relaxed), 0);

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn half_closed_client_cannot_leave_a_relay_task_stuck_forever() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.dnscrypt_timeout_ms = 700;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;

    backend.set_blackhole(true);
    let mut stream = open_tunnel(server.listen_addr, echo.addr).await;
    wait_for_active_connections(&server, 1).await;
    stream.shutdown().await.unwrap();

    let mut byte = [0u8; 1];
    let closed = tokio::time::timeout(Duration::from_millis(1_700), stream.read(&mut byte)).await;
    assert!(closed.is_ok(), "half-closed relay did not finish within the bounded drain window");
    wait_for_active_connections(&server, 0).await;

    assert_eq!(
        server.stats.relay_half_close_timeouts.load(Ordering::Relaxed),
        1
    );
    assert_eq!(server.stats.relay_stalled.load(Ordering::Relaxed), 0);

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn shutdown_abort_releases_active_connection_accounting() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.shutdown_grace_period_ms = 100;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;

    let stream = open_tunnel(server.listen_addr, echo.addr).await;
    wait_for_active_connections(&server, 1).await;
    let stats = server.stats.clone();

    server.shutdown().await.unwrap();
    assert_eq!(stats.active_connections.load(Ordering::Relaxed), 0);
    assert_eq!(stats.peak_active_connections.load(Ordering::Relaxed), 1);

    drop(stream);
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn hedged_dial_races_a_stalled_backend_instead_of_waiting_it_out() {
    let echo = EchoServer::start().await;
    let stalled = MockSocks::start(false).await;
    let fast = MockSocks::start(false).await;
    let mut cfg = config(vec![stalled.addr, fast.addr], echo.addr);
    cfg.hedge_stagger_ms = 150;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 2).await;
    // Longer than the attempt window: without hedging, a request whose weighted
    // pick lands on the stalled backend would burn the full sequential timeout
    // before failing over.
    stalled.set_stall_reply_ms(1_500);

    for n in 0..10u8 {
        let started = std::time::Instant::now();
        roundtrip(server.listen_addr, echo.addr, &[n, b'h']).await;
        let elapsed = started.elapsed();
        assert!(
            elapsed < Duration::from_millis(500),
            "request {n} waited {elapsed:?}; hedged failover did not engage"
        );
    }

    server.shutdown().await.unwrap();
    stalled.stop().await;
    fast.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn warm_tunnel_cache_serves_repeat_targets_without_new_upstream_connects() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.warm_tunnels = true;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;
    backend.reset_count();

    roundtrip(server.listen_addr, echo.addr, b"warm-first").await;
    // The replacement tunnel is established in the background; give it a
    // moment to land in the cache before asserting on connect counts.
    tokio::time::sleep(Duration::from_millis(300)).await;
    let connects_after_first = backend.count();
    assert!(
        connects_after_first >= 2,
        "first request must dial plus refill one warm tunnel, got {connects_after_first}"
    );

    roundtrip(server.listen_addr, echo.addr, b"warm-second").await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert_eq!(
        server.stats.warm_tunnel_hits.load(Ordering::Relaxed),
        1,
        "second request to the same target must be served from the warm cache"
    );
    assert_eq!(
        backend.count(),
        connects_after_first + 1,
        "warm hit must trigger exactly one background refill and no fresh request dial"
    );
    assert_eq!(server.stats.direct_connections.load(Ordering::Relaxed), 0);

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn expired_warm_tunnels_are_never_served() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.warm_tunnels = true;
    cfg.warm_tunnel_ttl_secs = 1;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;

    roundtrip(server.listen_addr, echo.addr, b"warm-ttl").await;
    // Proactive maintenance now refreshes recently-used targets before their
    // one-second test TTL expires and stops after three TTL windows. Wait past
    // both the recent-activity window and the lifetime of its final refresh so
    // this still verifies that genuinely expired cached sockets are never used.
    tokio::time::sleep(Duration::from_millis(4_500)).await;
    backend.reset_count();

    roundtrip(server.listen_addr, echo.addr, b"warm-ttl-expired").await;
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert!(
        backend.count() >= 1,
        "an expired tunnel must force a fresh upstream dial"
    );
    assert_eq!(
        server.stats.warm_tunnel_hits.load(Ordering::Relaxed),
        0,
        "an expired tunnel must not be served from the cache"
    );

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

#[tokio::test]
async fn green_transition_preconnects_warm_tunnel_for_the_hot_target() {
    let echo = EchoServer::start().await;
    let backend = MockSocks::start(false).await;
    let mut cfg = config(vec![backend.addr], echo.addr);
    cfg.warm_tunnels = true;
    let server = start(cfg).await.unwrap();
    wait_for_green(&server, 1).await;

    // Teach D2S the hot DNS target with one real request.
    roundtrip(server.listen_addr, echo.addr, b"warmup").await;
    let accepts_before = backend.accept_count();

    // Force the backend out of GREEN and recover it: the transition must
    // pre-connect one tunnel to the hot target without any client traffic.
    backend.set_failing(true);
    server
        .pool
        .request_full_probe(backend.addr, "test demotion")
        .await;
    wait_for_state(&server, backend.addr, BackendState::Yellow).await;
    backend.set_failing(false);
    server
        .pool
        .request_full_probe(backend.addr, "test recovery")
        .await;
    wait_for_green(&server, 1).await;

    let mut preconnected = false;
    for _ in 0..100 {
        if backend.accept_count() > accepts_before {
            preconnected = true;
            break;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    assert!(
        preconnected,
        "GREEN transition did not pre-connect a warm tunnel to the hot target"
    );

    // The pre-connected tunnel must actually work end to end.
    roundtrip(server.listen_addr, echo.addr, b"after-warmup").await;

    server.shutdown().await.unwrap();
    backend.stop().await;
    echo.stop().await;
}

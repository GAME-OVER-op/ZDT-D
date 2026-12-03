use super::*;
use clap::Parser;
use std::{fs, path::PathBuf, sync::atomic::{AtomicU64, Ordering}};

pub(crate) struct TestState {
    pub state: AppState,
    dir: PathBuf,
}

impl TestState {
    pub async fn new(extra_args: &[&str], rules: &str) -> Result<Self> {
        static NEXT_DIR: AtomicU64 = AtomicU64::new(0);
        let nonce = NEXT_DIR.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("t2s-test-{}-{nonce}", std::process::id()));
        fs::create_dir(&dir)?;
        let token_file = dir.join("token");
        let args = Args::try_parse_from([
            "t2s", "--listen-port", "0", "--socks-host", "127.0.0.1",
            "--api-dir", dir.to_str().context("test dir is not UTF-8")?,
            "--token-file", token_file.to_str().context("token path is not UTF-8")?,
        ].into_iter().chain(extra_args.iter().copied()))?.validate()?;
        if args.non_root {
            fs::write(token_file, "loopback-test-token")?;
        }
        let backends = stats::SocksBackends::new(&args).await?;
        let api = api_runtime::ApiRuntime::new(&args, stats::now_ts(), false)?;
        Ok(Self {
            dir,
            state: AppState {
                args,
                stats: Arc::new(stats::Stats::default()),
                runtime: Arc::new(stats::RuntimeConfig::default()),
                conns: Arc::new(stats::ConnRegistry::new(false)),
                rules: Arc::new(rules::Rules::from_json(rules)),
                backends: Arc::new(Mutex::new(backends)),
                events: broadcast::channel(16).0,
                semaphore: Arc::new(Semaphore::new(16)),
                api: Arc::new(api),
                tproxy_enabled: false,
                wrapped_socks_addr: None,
            },
        })
    }
}

impl Drop for TestState {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.dir);
    }
}

#[tokio::test]
async fn connect_refusal_does_not_demote_healthy_backend() -> Result<()> {
    use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::TcpListener};

    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
    let addr = listener.local_addr()?;
    let fixture = TestState::new(&["--socks-port", &addr.port().to_string(), "--proxy-protocol", "http"], "[]").await?;
    let state = &fixture.state;
    state.backends.lock().update(0, true, None, Some(1.0), Some(2.0), None, true, false);
    assert_eq!(state.backends.lock().raw_state_for_addr(addr), Some(stats::BackendState::Green));

    let server = async {
        let (mut stream, _) = listener.accept().await?;
        let mut head = Vec::new();
        while !head.ends_with(b"\r\n\r\n") {
            head.push(stream.read_u8().await?);
        }
        assert!(head.starts_with(b"CONNECT target.test:443 HTTP/1.1\r\n"));
        stream.write_all(b"HTTP/1.1 502 Bad Gateway\r\n\r\n").await?;
        Ok::<_, anyhow::Error>(())
    };
    let client = async {
        let target = stats::Target::HostPort("target.test".to_owned(), 443);
        assert!(connect_socks(&target, None, state.clone(), 0).await.is_err());
        assert_eq!(state.stats.snapshot().socks_fail, 1);
        assert_eq!(state.backends.lock().raw_state_for_addr(addr), Some(stats::BackendState::Green));
        Ok(())
    };
    tokio::time::timeout(Duration::from_secs(5), async { tokio::try_join!(server, client) }).await??;
    Ok(())
}

#[tokio::test]
async fn non_root_socks5_listener_relays_through_http_connect() -> Result<()> {
    use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::TcpListener};

    let proxy = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
    let proxy_addr = proxy.local_addr()?;
    let ingress = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
    let ingress_addr = ingress.local_addr()?;
    let fixture = TestState::new(&[
        "--non-root", "--proxy-protocol", "http", "--socks-port", &proxy_addr.port().to_string(), "--connect-timeout", "2",
    ], "[]").await?;
    let state = &fixture.state;
    state.backends.lock().update(0, true, None, Some(1.0), Some(2.0), None, true, false);
    let client_auth = Some((api_runtime::NON_ROOT_SOCKS_USERNAME.to_owned(), state.api.token.clone().context("fixture token missing")?));
    let backend = async {
        let (mut stream, _) = proxy.accept().await?;
        let mut head = Vec::new();
        while !head.ends_with(b"\r\n\r\n") {
            head.push(stream.read_u8().await?);
        }
        assert!(head.starts_with(b"CONNECT target.test:443 HTTP/1.1\r\n"));
        stream.write_all(b"HTTP/1.1 200 OK\r\n\r\n").await?;
        let mut data = Vec::new();
        stream.read_to_end(&mut data).await?;
        assert_eq!(data, b"ping");
        stream.write_all(b"pong").await?;
        stream.shutdown().await?;
        Ok::<(), anyhow::Error>(())
    };
    let router = async {
        let (conn, peer) = ingress.accept().await?;
        proxy_tcp(conn, peer, 0, state.clone(), tokio_util::sync::CancellationToken::new(), stats::Ingress::Internal).await
    };
    let client = async {
        let mut stream = socks5::connect_via_socks5(
            ingress_addr, socks5::TargetAddr::Domain("target.test".to_owned(), 443), client_auth, Duration::from_secs(2),
        ).await?;
        stream.write_all(b"ping").await?;
        stream.shutdown().await?;
        let mut reply = Vec::new();
        stream.read_to_end(&mut reply).await?;
        assert_eq!(reply, b"pong");
        Ok(())
    };
    tokio::time::timeout(Duration::from_secs(5), async { tokio::try_join!(backend, router, client) }).await??;
    assert_eq!(state.stats.snapshot().socks_ok, 1);
    Ok(())
}

#[tokio::test]
async fn legacy_root_tcp_uses_socks5_auth_and_preserves_half_close() -> Result<()> {
    use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::TcpListener};

    let proxy = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
    let proxy_addr = proxy.local_addr()?;
    let ingress = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
    let ingress_addr = ingress.local_addr()?;
    let fixture = TestState::new(&[
        "--program", "wireproxy", "--enable-http2", "--socks-port", &proxy_addr.port().to_string(),
        "--socks-user", "test-user", "--socks-pass", "test-pass", "--connect-timeout", "2",
    ], "[]").await?;
    let state = &fixture.state;
    assert_eq!(state.api.instance.proxy_protocol, "socks5");
    state.backends.lock().update(0, true, None, Some(1.0), Some(2.0), None, true, false);

    let backend = async {
        let (mut stream, _) = proxy.accept().await?;
        let mut greeting = [0; 4];
        stream.read_exact(&mut greeting).await?;
        assert_eq!(greeting, [5, 2, 0, 2]);
        stream.write_all(&[5, 2]).await?;
        let expected_auth = b"\x01\x09test-user\x09test-pass";
        let mut auth = [0; 21];
        stream.read_exact(&mut auth).await?;
        assert_eq!(&auth, expected_auth);
        stream.write_all(&[1, 0]).await?;

        let expected_connect = b"\x05\x01\x00\x03\x0btarget.test\x01\xbb";
        let mut request = [0; 18];
        stream.read_exact(&mut request).await?;
        assert_eq!(&request, expected_connect);
        stream.write_all(&[5, 0, 0, 1, 0, 0, 0, 0, 0, 0]).await?;
        let mut data = Vec::new();
        stream.read_to_end(&mut data).await?;
        assert_eq!(data, b"ping");
        stream.write_all(b"pong").await?;
        stream.shutdown().await?;
        Ok::<(), anyhow::Error>(())
    };
    let router = async {
        let (conn, peer) = ingress.accept().await?;
        proxy_tcp(conn, peer, 0, state.clone(), tokio_util::sync::CancellationToken::new(), stats::Ingress::Internal).await
    };
    let client = async {
        let mut stream = socks5::connect_via_socks5(
            ingress_addr, socks5::TargetAddr::Domain("target.test".to_owned(), 443), None, Duration::from_secs(2),
        ).await?;
        stream.write_all(b"ping").await?;
        stream.shutdown().await?;
        let mut reply = Vec::new();
        stream.read_to_end(&mut reply).await?;
        assert_eq!(reply, b"pong");
        Ok(())
    };
    tokio::time::timeout(Duration::from_secs(5), async { tokio::try_join!(backend, router, client) }).await??;
    assert_eq!(state.stats.snapshot().socks_ok, 1);
    Ok(())
}

#[tokio::test]
async fn explicit_proxy_rule_does_not_open_a_direct_tcp_socket() -> Result<()> {
    use tokio::{io::AsyncReadExt, net::TcpListener};

    // Reserve the port without listening, so the backend is definitely down.
    let unavailable = socket2::Socket::new(socket2::Domain::IPV4, socket2::Type::STREAM, None)?;
    unavailable.bind(&SocketAddr::from((Ipv4Addr::LOCALHOST, 0)).into())?;
    let port = unavailable.local_addr()?.as_socket().context("backend address missing")?.port();
    let target = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
    let target_addr = target.local_addr()?;
    let ingress = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
    let ingress_addr = ingress.local_addr()?;
    let fixture = TestState::new(&[
        "--non-root", "--proxy-protocol", "http", "--socks-port", &port.to_string(), "--connect-timeout", "2",
    ], r#"[{"when":{"is_udp":false},"action":"socks"}]"#).await?;
    let state = &fixture.state;
    let client_auth = Some((api_runtime::NON_ROOT_SOCKS_USERNAME.to_owned(), state.api.token.clone().context("fixture token missing")?));
    let router = async {
        let (conn, peer) = ingress.accept().await?;
        let error = proxy_tcp(conn, peer, 0, state.clone(), tokio_util::sync::CancellationToken::new(), stats::Ingress::Internal).await.unwrap_err();
        assert!(error.to_string().contains("direct fallback is disabled"));
        Ok::<(), anyhow::Error>(())
    };
    let client = async {
        let mut stream = socks5::connect_via_socks5(ingress_addr, socks5::TargetAddr::Ip(target_addr), client_auth, Duration::from_secs(2)).await?;
        assert_eq!(stream.read(&mut [0; 1]).await?, 0);
        Ok(())
    };
    tokio::time::timeout(Duration::from_secs(5), async { tokio::try_join!(router, client) }).await??;
    assert!(tokio::time::timeout(Duration::from_millis(100), target.accept()).await.is_err());
    assert_eq!(state.stats.snapshot().policy_drop, 1);
    Ok(())
}

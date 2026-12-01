use super::*;
use tokio::net::TcpListener;

const TIMEOUT: Duration = Duration::from_secs(8);
const PROXY_NAME: &str = "proxy.test";
const TARGET_NAME: &str = "target.test";

async fn within(f: impl Future<Output = Result<()>>) -> Result<()> {
    tokio::time::timeout(TIMEOUT, f).await.context("loopback test deadline")?
}

fn target() -> TargetAddr {
    TargetAddr::Domain(TARGET_NAME.to_owned(), 443)
}

fn tls_configs(alpn: &[u8]) -> Result<(rustls::ServerConfig, rustls::ClientConfig)> {
    tls_configs_with_names(alpn, vec![PROXY_NAME.to_owned()])
}

fn tls_configs_with_names(alpn: &[u8], names: Vec<String>) -> Result<(rustls::ServerConfig, rustls::ClientConfig)> {
    // Generate an ephemeral identity and add it only to this test's trust store.
    let rcgen::CertifiedKey { cert, key_pair } = rcgen::generate_simple_self_signed(names)?;
    let mut roots = rustls::RootCertStore::empty();
    roots.add(cert.der().clone())?;
    let client = client_config_with_roots(alpn, roots)?;
    let mut server = rustls::ServerConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
        .with_safe_default_protocol_versions()?
        .with_no_client_auth()
        .with_single_cert(vec![cert.der().clone()], rustls::pki_types::PrivatePkcs8KeyDer::from(key_pair.serialize_der()).into())?;
    server.alpn_protocols = vec![alpn.to_vec()];
    Ok((server, client))
}

#[tokio::test]
async fn socks4a_tunnel_passes_data_and_uses_user_id() -> Result<()> {
    within(async {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
        let addr = listener.local_addr()?;
        let proxy = async {
            let (mut socket, _) = listener.accept().await?;
            let expected = b"\x04\x01\x01\xbb\x00\x00\x00\x01operator\x00target.test\x00";
            let mut request = vec![0; expected.len()];
            socket.read_exact(&mut request).await?;
            assert_eq!(&request, expected);
            socket.write_all(b"\x00\x5a\x00\x00\x00\x00\x00\x00ping").await?;
            let mut answer = [0; 4];
            socket.read_exact(&mut answer).await?;
            assert_eq!(&answer, b"pong");
            Ok::<(), anyhow::Error>(())
        };
        let client = async {
            let cfg = UpstreamConfig {
                protocol: ProxyProtocol::Socks4,
                username: Some("operator".to_owned()),
                ..Default::default()
            };
            let mut tunnel = connect_upstream(addr, target(), &cfg, TIMEOUT, DialPurpose::ForegroundTraffic).await?;
            let mut greeting = [0; 4];
            tunnel.read_exact(&mut greeting).await?;
            assert_eq!(&greeting, b"ping");
            tunnel.write_all(b"pong").await?;
            Ok(())
        };
        tokio::try_join!(proxy, client)?;
        Ok(())
    }).await
}

async fn serve_http(mut stream: impl ProxyIo) -> Result<()> {
    let expected = b"CONNECT target.test:443 HTTP/1.1\r\nHost: target.test:443\r\nProxy-Connection: Keep-Alive\r\nProxy-Authorization: Basic dXNlcjpwYXNz\r\n\r\n";
    let mut request = vec![0; expected.len()];
    stream.read_exact(&mut request).await?;
    assert_eq!(&request, expected);
    // Interim status, final status and tunnel payload may all arrive together.
    stream.write_all(b"HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\n\r\nping").await?;
    stream.flush().await?;
    let mut answer = [0; 4];
    stream.read_exact(&mut answer).await?;
    assert_eq!(&answer, b"pong");
    Ok(())
}

async fn exchange_ping_pong(mut stream: impl ProxyIo) -> Result<()> {
    let mut greeting = [0; 4];
    stream.read_exact(&mut greeting).await?;
    assert_eq!(&greeting, b"ping");
    stream.write_all(b"pong").await?;
    stream.flush().await?;
    Ok(())
}

fn http_config(protocol: ProxyProtocol) -> UpstreamConfig {
    UpstreamConfig {
        protocol,
        username: Some("user".to_owned()),
        password: Some("pass".to_owned()),
        ..Default::default()
    }
}

#[tokio::test]
async fn http_connect_preserves_prefetched_tunnel_bytes() -> Result<()> {
    within(async {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
        let addr = listener.local_addr()?;
        let proxy = async { serve_http(listener.accept().await?.0).await };
        let client = async {
            let stream = connect_http_connect(addr, target(), &http_config(ProxyProtocol::HttpConnect), TIMEOUT).await?;
            exchange_ping_pong(stream).await
        };
        tokio::try_join!(proxy, client)?;
        Ok(())
    }).await
}

#[tokio::test]
async fn https_connect_verifies_proxy_name_and_delivers_tunnel_bytes() -> Result<()> {
    within(async {
        let (server, client_config) = tls_configs(b"http/1.1")?;
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(server));
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
        let addr = listener.local_addr()?;
        let proxy = async {
            let stream = acceptor.accept(listener.accept().await?.0).await?;
            assert_eq!(stream.get_ref().1.server_name(), Some(PROXY_NAME));
            serve_http(stream).await
        };
        let client = async {
            let deadline = Instant::now() + TIMEOUT;
            let stream = open_tls(TcpStream::connect(addr).await?, PROXY_NAME.to_owned(), client_config, b"http/1.1", deadline).await?;
            let request = build_http_connect_request(&target_authority(&target())?, &http_config(ProxyProtocol::HttpConnect))?;
            exchange_ping_pong(exchange_http_connect(stream, &request, deadline).await?).await
        };
        tokio::try_join!(proxy, client)?;
        Ok(())
    }).await
}

#[tokio::test]
async fn h2_health_requires_peer_ping_ack() -> Result<()> {
    within(async {
        let cfg = http_config(ProxyProtocol::Http2Connect);
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
        let addr = listener.local_addr()?;
        let (probe, socket) = tokio::join!(probe_h2(addr, &cfg, Duration::from_millis(200)), listener.accept());
        assert!(probe.unwrap_err().to_string().contains("PING timeout"));
        drop(socket?);

        let server = async {
            let mut conn = h2::server::handshake(listener.accept().await?.0).await?;
            assert!(conn.accept().await.is_none(), "health probe must not open a request");
            Ok(())
        };
        tokio::try_join!(server, probe_h2(addr, &cfg, TIMEOUT))?;
        Ok(())
    }).await
}

fn assert_classic_connect(request: &http::Request<impl Sized>) {
    assert_eq!(request.method(), http::Method::CONNECT);
    assert_eq!(request.uri().authority().unwrap().as_str(), "target.test:443");
    assert!(request.uri().scheme().is_none(), "unexpected :scheme in CONNECT");
    assert!(request.uri().path_and_query().is_none(), "unexpected :path in CONNECT");
    assert_eq!(request.headers()[http::header::PROXY_AUTHORIZATION], "Basic dXNlcjpwYXNz");
}

#[tokio::test]
async fn h2_tunnel_applies_backpressure_and_crosses_both_flow_control_windows() -> Result<()> {
    within(async {
        const WINDOW: usize = 4096;
        const PAYLOAD: usize = 256 * 1024;
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
        let addr = listener.local_addr()?;
        let (unblock, blocked) = oneshot::channel();
        let (drained, drain) = oneshot::channel();
        let server = async {
            let mut conn = h2::server::Builder::new()
                .initial_window_size(WINDOW as u32)
                .handshake::<_, Bytes>(listener.accept().await?.0).await?;
            let (request, mut respond) = conn.accept().await.context("H2 request missing")??;
            assert_classic_connect(&request);
            let mut body = request.into_body();
            let mut send = respond.send_response(http::Response::new(()), false)?;
            let forward = async {
                blocked.await?;
                let mut upload = Vec::new();
                while let Some(chunk) = body.data().await {
                    let chunk = chunk?;
                    upload.extend_from_slice(&chunk);
                    body.flow_control().release_capacity(chunk.len())?;
                }
                assert_eq!(upload, vec![0x41; PAYLOAD]);

                let mut left = PAYLOAD;
                while left > 0 {
                    send.reserve_capacity(left.min(8192));
                    let capacity = poll_fn(|cx| send.poll_capacity(cx)).await.context("H2 send closed")??;
                    let n = capacity.min(left);
                    if n > 0 {
                        left -= n;
                        send.send_data(Bytes::from(vec![0x42; n]), left == 0)?;
                    }
                }
                drain.await?;
                Ok(())
            };
            tokio::select! {
                biased;
                result = forward => result,
                second = conn.accept() => Err(anyhow!("unexpected H2 connection state: {:?}", second.map(|r| r.err()))),
            }
        };
        let client = async {
            let mut stream = connect_h2(addr, target(), &http_config(ProxyProtocol::Http2Connect), TIMEOUT).await?;
            let upload = vec![0x41; PAYLOAD];
            stream.write_all(&upload[..WINDOW]).await?;
            assert!(tokio::time::timeout(Duration::from_millis(150), stream.write(&upload[WINDOW..WINDOW+1])).await.is_err());
            unblock.send(()).unwrap();
            stream.write_all(&upload[WINDOW..]).await?;
            stream.shutdown().await?;
            let mut total = 0;
            let mut buf = [0; 777]; // read partial h2 frames
            loop {
                let size = stream.read(&mut buf).await?;
                if size == 0 { break; }
                assert!(buf[..size].iter().all(|&byte| byte == 0x42));
                total += size;
            }
            assert_eq!(total, PAYLOAD);
            drained.send(()).unwrap();
            Ok(())
        };
        tokio::try_join!(server, client)?;
        Ok(())
    }).await
}

#[tokio::test]
async fn h2_tls_connect_obeys_proxy_identity_and_delivers_data_after_proxy_fin() -> Result<()> {
    within(async {
        let (server, client_conf) = tls_configs(b"h2")?;
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(server));
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await?;
        let addr = listener.local_addr()?;
        let deadline = Instant::now() + TIMEOUT;
        let server = async {
            assert!(acceptor.accept(listener.accept().await?.0).await.is_err());
            let tls = acceptor.accept(listener.accept().await?.0).await?;
            assert_eq!(tls.get_ref().1.alpn_protocol(), Some(b"h2".as_slice()));
            let mut conn = h2::server::handshake(tls).await?;
            let (request, mut respond) = conn.accept().await.context("H2 request missing")??;
            assert_classic_connect(&request);
            let mut read = request.into_body();
            let mut send = respond.send_response(http::Response::new(()), false)?;
            send.send_data(Bytes::from_static(b"ping"), true)?;
            let receive = async {
                let mut upload = Vec::new();
                while let Some(chunk) = read.data().await {
                    upload.extend_from_slice(&chunk?);
                }
                assert_eq!(upload, b"pong");
                Ok::<(), anyhow::Error>(())
            };
            tokio::pin!(receive);
            tokio::select! {
                biased;
                result = &mut receive => result,
                extra_request = conn.accept() => {
                    // Driving the connection may fill the body and observe
                    // EOF in the same poll; still collect queued tunnel data.
                    if let Some(Ok(_)) = extra_request {
                        anyhow::bail!("unexpected request on the H2 tunnel connection");
                    }
                    receive.await.context("H2 did not deliver the final upload")
                },
            }
        };
        let client = async {
            let wrong_name = open_tls(TcpStream::connect(addr).await?, TARGET_NAME.to_owned(), client_conf.clone(), b"h2", deadline).await;
            assert!(wrong_name.err().context("incorrect proxy identity was accepted")?.is::<BackendFailure>());
            let tls = open_tls(TcpStream::connect(addr).await?, PROXY_NAME.to_owned(), client_conf, b"h2", deadline).await?;
            let (client, connection) = h2::client::handshake(tls).await?;
            let request = build_multiplexed_connect_request(&target(), &http_config(ProxyProtocol::Http2Connect), Version::HTTP_2)?;
            let mut tunnel = exchange_h2_connect(client, connection, request, deadline).await?;
            let mut reply = Vec::new();
            tunnel.read_to_end(&mut reply).await?;
            assert_eq!(reply, b"ping");
            tunnel.write_all(b"pong").await?;
            tunnel.shutdown().await?;
            Ok(())
        };
        tokio::try_join!(server, client)?;
        Ok(())
    }).await
}

fn quic_endpoint(server: rustls::ServerConfig) -> Result<quinn::Endpoint> {
    let crypto = quinn::crypto::rustls::QuicServerConfig::try_from(server)?;
    let config = quinn::ServerConfig::with_crypto(Arc::new(crypto));
    Ok(quinn::Endpoint::server(config, (Ipv4Addr::LOCALHOST, 0).into())?)
}

#[tokio::test]
async fn h3_requires_http_settings_after_quic_connect() -> Result<()> {
    within(async {
        let (server, client) = tls_configs(b"h3")?;
        let endpoint = quic_endpoint(server)?;
        let accept = async { endpoint.accept().await.context("QUIC connection missing")?.await.context("QUIC accept") };
        let (probe, connection) = tokio::join!(open_h3(endpoint.local_addr()?, PROXY_NAME, client, Instant::now() + Duration::from_millis(400)), accept);
        let error = probe.err().context("QUIC alone accepted as H3")?;
        assert!(error.to_string().contains("peer SETTINGS timeout"));
        drop(connection?);
        Ok(())
    }).await
}

#[tokio::test]
async fn h3_classic_connect_keeps_download_alive_after_client_fin() -> Result<()> {
    within(async {
        const PAYLOAD: usize = 256 * 1024;
        let (server, client_config) = tls_configs(b"h3")?;
        let endpoint = quic_endpoint(server)?;
        let addr = endpoint.local_addr()?;
        let (drained, drain) = oneshot::channel();
        let server = async {
            let connecting = endpoint.accept().await.context("QUIC connection missing")?;
            let connection = connecting.await?;
            let mut h3: h3::server::Connection<_, Bytes> = h3::server::Connection::new(h3_quinn::Connection::new(connection)).await?;
            let resolver = h3.accept().await?.context("H3 request missing")?;
            let (request, mut stream) = resolver.resolve_request().await?;
            assert_classic_connect(&request);
            let forward = async {
                stream.send_response(http::Response::new(())).await?;
                let mut total = 0;
                while let Some(mut chunk) = stream.recv_data().await? {
                    while chunk.has_remaining() {
                        let n = chunk.chunk().len();
                        assert!(chunk.chunk().iter().all(|&byte| byte == 0x41));
                        chunk.advance(n);
                        total += n;
                    }
                }
                assert_eq!(total, PAYLOAD);
                for _ in 0..(PAYLOAD / 4096) {
                    stream.send_data(Bytes::from_static(&[0x42; 4096])).await?;
                }
                stream.finish().await?;
                drain.await?;
                Ok(())
            };
            tokio::select! {
                biased;
                result = forward => result,
                _ = h3.accept() => Err(anyhow!("H3 connection ended during relay")),
            }
        };
        let client = async {
            let deadline = Instant::now() + TIMEOUT;
            let session = open_h3(addr, PROXY_NAME, client_config, deadline).await?;
            let request = build_multiplexed_connect_request(&target(), &http_config(ProxyProtocol::Http3Connect), Version::HTTP_3)?;
            let mut stream = exchange_h3_connect(session, request, deadline).await?;
            stream.write_all(&vec![0x41; PAYLOAD]).await?;
            stream.shutdown().await?;
            let mut buf = Vec::new();
            stream.read_to_end(&mut buf).await?;
            assert_eq!(buf, vec![0x42; PAYLOAD]);
            drained.send(()).unwrap();
            Ok(())
        };
        tokio::try_join!(server, client)?;
        Ok(())
    }).await
}

#[tokio::test]
async fn h3_tunnel_delivers_upload_after_proxy_fin() -> Result<()> {
    within(async {
        const PAYLOAD: &[u8] = &[0x41; 4096];
        let (server, client_config) = tls_configs_with_names(b"h3", vec![Ipv4Addr::LOCALHOST.to_string()])?;
        let endpoint = quic_endpoint(server)?;
        let addr = endpoint.local_addr()?;
        let server = async {
            let connection = endpoint.accept().await.context("QUIC connection missing")?.await?;
            let mut h3 = h3::server::Connection::<_, Bytes>::new(h3_quinn::Connection::new(connection)).await?;
            let resolver = h3.accept().await?.context("H3 request missing")?;
            let (_, mut stream) = resolver.resolve_request().await?;
            stream.send_response(http::Response::new(())).await?;
            stream.finish().await?;
            let mut upload = Vec::new();
            while let Some(mut chunk) = stream.recv_data().await? {
                let remaining = chunk.remaining();
                upload.extend_from_slice(&chunk.copy_to_bytes(remaining));
            }
            assert_eq!(upload, PAYLOAD);
            Ok::<(), anyhow::Error>(())
        };
        let client = async {
            let cfg = http_config(ProxyProtocol::Http3Connect);
            let deadline = Instant::now() + TIMEOUT;
            let session = open_h3(addr, &tls_server_name(&cfg, addr), client_config, deadline).await?;
            let request = build_multiplexed_connect_request(&target(), &cfg, Version::HTTP_3)?;
            let mut tunnel = exchange_h3_connect(session, request, deadline).await?;
            assert_eq!(tunnel.read(&mut [0; 1]).await?, 0);
            tunnel.write_all(PAYLOAD).await?;
            tunnel.shutdown().await?;
            Ok(())
        };
        tokio::try_join!(server, client)?;
        Ok(())
    }).await
}

#[tokio::test]
async fn h3_stream_reset_is_reported_as_an_io_error() -> Result<()> {
    within(async {
        let (server, client_config) = tls_configs(b"h3")?;
        let endpoint = quic_endpoint(server)?;
        let addr = endpoint.local_addr()?;
        let (request_ready, wait_ready) = oneshot::channel();
        let (checked, wait_checked) = oneshot::channel();
        let server = async {
            let connection = endpoint.accept().await.context("QUIC connection missing")?.await?;
            let mut h3 = h3::server::Connection::<_, Bytes>::new(h3_quinn::Connection::new(connection)).await?;
            let (_, mut stream) = h3.accept().await?.context("H3 request missing")?.resolve_request().await?;
            stream.send_response(http::Response::new(())).await?;
            wait_ready.await?;
            stream.stop_stream(h3::error::Code::H3_CONNECT_ERROR);
            wait_checked.await?;
            Ok::<(), anyhow::Error>(())
        };
        let client = async {
            let deadline = Instant::now() + TIMEOUT;
            let session = open_h3(addr, PROXY_NAME, client_config, deadline).await?;
            let request = build_multiplexed_connect_request(&target(), &http_config(ProxyProtocol::Http3Connect), Version::HTTP_3)?;
            let mut tunnel = exchange_h3_connect(session, request, deadline).await?;
            request_ready.send(()).ok().context("proxy went away")?;
            let error = tunnel.read(&mut [0; 1]).await.unwrap_err();
            assert_eq!(error.kind(), io::ErrorKind::ConnectionReset);
            checked.send(()).ok().context("proxy went away")?;
            Ok(())
        };
        tokio::try_join!(server, client)?;
        Ok(())
    }).await
}

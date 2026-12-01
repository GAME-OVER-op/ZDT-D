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
        let args = Args::try_parse_from([
            "t2s", "--listen-port", "0", "--socks-host", "127.0.0.1",
            "--api-dir", dir.to_str().context("test dir is not UTF-8")?,
            "--token-file", dir.join("token").to_str().context("token path is not UTF-8")?,
        ].into_iter().chain(extra_args.iter().copied()))?;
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

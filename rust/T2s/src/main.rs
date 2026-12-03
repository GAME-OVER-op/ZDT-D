mod cli;
mod coord;
mod upstream;
mod peer;
mod socks5;
mod transparent;
mod udp;
mod rules;
mod stats;
mod web;
mod sniff;
mod api_runtime;
mod net_utils;
#[cfg(test)]
mod test_support;

use anyhow::{anyhow, Context, Result};
use cli::{Args, PriorityZeroMode};
use parking_lot::Mutex;
use std::{net::{IpAddr, Ipv4Addr, SocketAddr}, os::unix::io::AsRawFd, sync::Arc, time::Duration};
use tokio::{signal, sync::{broadcast, Semaphore}};
use tracing::{error, info, warn};

#[derive(Clone)]
pub struct AppState {
    pub args: Args,
    pub stats: Arc<stats::Stats>,
    pub runtime: Arc<stats::RuntimeConfig>,
    pub conns: Arc<stats::ConnRegistry>,
    pub rules: Arc<rules::Rules>,
    pub backends: Arc<Mutex<stats::SocksBackends>>,
    pub events: broadcast::Sender<stats::Event>,
    pub semaphore: Arc<Semaphore>,
    pub api: Arc<api_runtime::ApiRuntime>,
    pub tproxy_enabled: bool,
    pub wrapped_socks_addr: Option<SocketAddr>,
}


#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum SniffMode {
    Progressive,
    Quick80,
    Skip,
}

fn sniff_thresholds(max_conns: u32) -> (usize, usize) {
    let max_conns = usize::max(max_conns as usize, 1);
    let busy = (max_conns / 3).clamp(24, 64);
    let overload = ((max_conns * 2) / 3).clamp(48, 128).max(busy + 1);
    (busy, overload)
}

fn sniff_mode_for(state: &AppState) -> SniffMode {
    // Sniffing is policy/observability metadata only: it feeds host rules and
    // the UI domain column. With no host rules and no UI clients it cannot
    // affect any decision, so skip it entirely — server-first protocols
    // (SSH, SMTP, IMAP...) then pay no peek budget at all.
    if !state.rules.has_host_rules()
        && state.runtime.ui_clients.load(std::sync::atomic::Ordering::Relaxed) == 0
    {
        return SniffMode::Skip;
    }

    let active = state.conns.len();
    let (busy_threshold, overload_threshold) = sniff_thresholds(state.args.max_conns);

    if active >= overload_threshold {
        if state.rules.has_host_rules() {
            SniffMode::Quick80
        } else {
            SniffMode::Skip
        }
    } else if active >= busy_threshold {
        SniffMode::Quick80
    } else {
        SniffMode::Progressive
    }
}


fn accept_error_backoff(err: &std::io::Error) -> Duration {
    match err.raw_os_error() {
        Some(11) | Some(12) | Some(23) | Some(24) => Duration::from_millis(250),
        _ => Duration::from_millis(50),
    }
}

fn is_transient_accept_error(err: &std::io::Error) -> bool {
    use std::io::ErrorKind;
    matches!(
        err.kind(),
        ErrorKind::ConnectionAborted
            | ErrorKind::ConnectionReset
            | ErrorKind::Interrupted
            | ErrorKind::WouldBlock
            | ErrorKind::TimedOut
    ) || matches!(err.raw_os_error(), Some(11) | Some(12) | Some(23) | Some(24))
}

fn should_log_policy_drop(drop_count: u64) -> bool {
    drop_count <= 4 || drop_count.is_power_of_two() || drop_count % 256 == 0
}

fn conn_stats_flush_threshold() -> u64 {
    64 * 1024
}

fn conn_stats_flush_interval() -> Duration {
    Duration::from_millis(250)
}

fn reset_tcp_stream(stream: &tokio::net::TcpStream) {
    let linger = libc::linger { l_onoff: 1, l_linger: 0 };
    let rc = unsafe {
        libc::setsockopt(
            stream.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_LINGER,
            &linger as *const _ as *const libc::c_void,
            std::mem::size_of_val(&linger) as libc::socklen_t,
        )
    };
    if rc != 0 {
        tracing::debug!("failed to arm TCP RST via SO_LINGER: {}", std::io::Error::last_os_error());
    }
}

fn is_proxy_zero_down_suspect(info: &stats::ConnInfo) -> bool {
    info.mode.as_deref() == Some("socks")
        && info.backend.is_some()
        && info.bytes_up >= 1024
        && info.bytes_down == 0
        && stats::now_ts().saturating_sub(info.started_ts) >= 3
}

/// Many distinct backends failing within a few seconds is the signature of a
/// network change, not of one dead proxy. Feed every runtime failure signal
/// into the detector and, on a mass-failure signature, start one accelerated
/// parallel full sweep (throttled to once per 10s) so traffic moves to the
/// still-working backends immediately instead of waiting for the normal
/// 45-60s health cadence.
fn maybe_start_network_change_sweep(state: &AppState, backend: SocketAddr) {
    if state.runtime.note_backend_failure_signal(backend) {
        start_network_change_sweep(state);
    }
}

/// Start one accelerated parallel full sweep unless the burst recovery ladder
/// is already sweeping the pool at its own cadence. Called both from the
/// mass-failure detector and directly on a deterministic egress-IP change.
fn start_network_change_sweep(state: &AppState) {
    if state
        .runtime
        .burst_recovery_ladder_active
        .load(std::sync::atomic::Ordering::Relaxed)
        != 0
    {
        return;
    }
    if state.runtime.try_begin_network_sweep(10_000) {
        stats::spawn_network_change_sweep(state.clone());
    }
}

/// Deterministic network-change detection: the kernel's chosen source IP for
/// outbound traffic. A UDP connect only picks the route (no packet is sent),
/// so this costs a couple of syscalls and catches Wi-Fi <-> mobile switches
/// instantly, including the case where the local proxy engines keep answering
/// and no failure signature would ever assemble.
async fn check_egress_ip_change(state: &AppState) {
    let current = net_utils::local_outbound_ip().await;
    if state.runtime.note_egress_ip(current) {
        tracing::info!(
            "outbound local IP changed to {:?}; network change detected, re-verifying the whole backend pool",
            current
        );
        start_network_change_sweep(state);
        state.runtime.backend_wake();
    }
}

async fn sniff_client_host(client: &tokio::net::TcpStream, mode: SniffMode) -> Option<crate::sniff::SniffResult> {
    use crate::sniff::SniffProgress;
    use tokio::time::{Duration, Instant};

    let max_budget = match mode {
        SniffMode::Progressive => Duration::from_millis(200),
        SniffMode::Quick80 => Duration::from_millis(80),
        SniffMode::Skip => return None,
    };

    // Start small and only grow when a recognized fragmented prefix fills the
    // current peek buffer. This keeps the normal hot path cheap while allowing
    // larger/fragmented ClientHello records to finish within the sniff budget.
    let mut buf = vec![0u8; 4096];
    let started = Instant::now();

    loop {
        let elapsed = started.elapsed();
        if elapsed >= max_budget {
            return None;
        }
        let remaining = max_budget - elapsed;

        let sz = match tokio::time::timeout(remaining, client.peek(&mut buf)).await {
            Ok(Ok(sz)) if sz > 0 => sz,
            Ok(Ok(_)) | Ok(Err(_)) | Err(_) => return None,
        };

        match crate::sniff::sniff_host_progressive(&buf[..sz]) {
            SniffProgress::Found(result) => return Some(result),
            SniffProgress::NotRecognized | SniffProgress::Invalid => return None,
            SniffProgress::NeedMoreData => {
                if sz == buf.len() && buf.len() < 16 * 1024 {
                    buf.resize((buf.len() * 2).min(16 * 1024), 0);
                }

                // peek() remains immediately readable while the same prefix is
                // buffered, so yield briefly instead of spinning on identical
                // bytes. Only recognized incomplete HTTP/TLS prefixes pay this.
                let left = max_budget.saturating_sub(started.elapsed());
                if left.is_zero() {
                    return None;
                }
                tokio::time::sleep(Duration::from_millis(10).min(left)).await;
            }
        }
    }
}

fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(std::env::var("RUST_LOG").unwrap_or_else(|_| "info".to_string()))
        .init();

    let workers = std::thread::available_parallelism()
        .map(|n| n.get().min(3))
        .unwrap_or(1);

    let rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(workers)
        .enable_all()
        .build()
        .context("build tokio runtime")?;

    rt.block_on(async_main(workers))
}

async fn async_main(workers: usize) -> Result<()> {
    let args = Args::parse_and_normalize().context("parse args")?;
    let tproxy_enabled = if args.non_root {
        false
    } else {
        transparent::tproxy_enabled_from_settings()
    };
    // Cross-instance backend handshake serialization must be configured before
    // any listener or health loop can dial a backend.
    coord::init_dial_coordination(
        &args.api_dir,
        !args.no_serialize_backend_connects,
        args.connect_stagger_ms,
    );
    let started_at = stats::now_ts();
    let api = Arc::new(api_runtime::ApiRuntime::new(&args, started_at, tproxy_enabled).context("init t2s api runtime")?);
    let wrapped_socks_addr = if args.wrapped_socks_host.trim().is_empty() || args.wrapped_socks_port == 0 {
        None
    } else {
        Some(
            net_utils::resolve_prefer_ipv4(&args.wrapped_socks_host, args.wrapped_socks_port)
                .await
                .context("resolve wrapped SOCKS5")?,
        )
    };
    if tproxy_enabled {
        info!("ZDT-D tproxy_enabled=true: enabling TCP TPROXY listener and UDP TPROXY receiver");
    } else if args.non_root {
        info!(
            "Non-root mode: authenticated SOCKS5 CONNECT + UDP ASSOCIATE enabled on loopback; TPROXY, SO_ORIGINAL_DST, and root settings are disabled"
        );
    }

    let rules = rules::Rules::load_from_env();
    let stats = Arc::new(stats::Stats::default());
    let runtime = Arc::new(stats::RuntimeConfig::default());
    // initialize download limit from CLI
    if args.download_limit_mbit > 0.0 {
        let bps = (args.download_limit_mbit * 1024.0 * 1024.0 / 8.0) as u64;
        runtime.download_limit_bps.store(bps, std::sync::atomic::Ordering::Relaxed);
    }
    let conns = Arc::new(stats::ConnRegistry::new(args.priority_speed_aware));
    let (events, _rx) = broadcast::channel(1024);

    let backends = Arc::new(Mutex::new(stats::SocksBackends::new(&args).await?));
    let semaphore = Arc::new(Semaphore::new(args.max_conns as usize));

    let state = AppState {
        args: args.clone(),
        stats,
        runtime,
        conns,
        rules: Arc::new(rules),
        backends,
        events,
        semaphore,
        api,
        tproxy_enabled,
        wrapped_socks_addr,
    };

    // Background: periodic backend checks + stats tick
    {
        let st = state.clone();
        tokio::spawn(async move {
            stats::backend_health_loop(st).await;
        });
    }

    // Background: t2s-to-t2s coordination. Instances forwarding to the same
    // backend set elect one health leader; followers import its backend
    // snapshot instead of probing the same proxies themselves.
    peer::spawn_peer_loop(state.clone());

    // Seed the egress-IP baseline so the first background check does not
    // mistake startup for a network change.
    state
        .runtime
        .note_egress_ip(net_utils::local_outbound_ip().await);

    // Background: enforce "no bypass while GREEN backends exist" and auto-kill stale connections after recovery
    {
        let st = state.clone();
        tokio::spawn(async move {
            stats::proxy_enforce_loop(st).await;
        });
    }



    // Keep per-instance metadata fresh for Android-side discovery.
    {
        let api = state.api.clone();
        tokio::spawn(async move {
            let mut tick = tokio::time::interval(Duration::from_secs(10));
            tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                tick.tick().await;
                let api = api.clone();
                match tokio::task::spawn_blocking(move || api.refresh_metadata()).await {
                    Ok(Ok(())) => {}
                    Ok(Err(e)) => tracing::warn!("failed to refresh t2s API metadata: {:#}", e),
                    Err(e) => tracing::warn!("t2s API metadata refresh task failed: {}", e),
                }
            }
        });
    }

    // Web server (optional)
    if args.web_socket {
        let st = state.clone();
        tokio::spawn(async move {
            if let Err(e) = web::serve(st).await {
                error!("web server error: {:#}", e);
            }
        });
    }

    // TCP listener; UDP TPROXY is started separately only in root mode when enabled.
    {
        let st = state.clone();
        tokio::spawn(async move {
            if let Err(e) = run_tcp(st).await {
                error!("tcp server error: {:#}", e);
            }
        });

        if state.tproxy_enabled {
            let st = state.clone();
            tokio::spawn(async move {
                if let Err(e) = udp::run_udp_tproxy(st).await {
                    error!("udp tproxy server error: {:#}", e);
                }
            });
        }

        // Optional external listener on 0.0.0.0:<external_port>
        if args.external_port != 0 {
            let st = state.clone();
            let ext_port = args.external_port;
            tokio::spawn(async move {
                if let Err(e) = run_tcp_on(
                    st,
                    format!("0.0.0.0:{}", ext_port).parse().unwrap(),
                    stats::Ingress::External,
                )
                .await
                {
                    error!("external tcp server error: {:#}", e);
                }
            });
        }
    }

    info!("Started with {} Tokio worker thread(s). Press Ctrl+C to stop.", workers);
    signal::ctrl_c().await?;
    info!("Shutting down.");
    state.api.cleanup_metadata();
    Ok(())
}

async fn run_tcp(state: AppState) -> Result<()> {
    let addr: SocketAddr = format!("{}:{}", state.args.listen_addr, state.args.listen_port)
        .parse()
        .context("listen addr parse")?;
    run_tcp_on(state, addr, stats::Ingress::Internal).await
}

async fn run_tcp_on(state: AppState, addr: SocketAddr, ingress: stats::Ingress) -> Result<()> {
    // Prevent obvious self-conflicts (e.g. internal listen_addr already 0.0.0.0 and same port).
    if ingress == stats::Ingress::External {
        if state.args.listen_port == addr.port() {
            tracing::warn!("External listener port {} matches internal listen_port; skipping external listener.", addr.port());
            return Ok(());
        }
    }

    let listener = transparent::bind_tcp_listener(addr, state.tproxy_enabled && ingress == stats::Ingress::Internal).await.context("bind tcp listener")?;
    info!("TCP ({:?}) listening on {}", ingress, addr);

    loop {
        let (sock, peer) = match listener.accept().await {
            Ok(v) => {
                // Cheapest deterministic network-change probe point: new
                // connections are exactly when a stale pool hurts.
                check_egress_ip_change(&state).await;
                v
            }
            Err(e) => {
                if is_transient_accept_error(&e) {
                    let backoff = accept_error_backoff(&e);
                    warn!("TCP ({:?}) accept temporary error on {}: {} (backoff {:?})", ingress, addr, e, backoff);
                    tokio::time::sleep(backoff).await;
                    continue;
                }
                return Err(e).context("accept");
            }
        };
        let permit = match state.semaphore.clone().try_acquire_owned() {
            Ok(p) => p,
            Err(_) => {
                let drop_count = state.stats.inc_policy_drop();
                if should_log_policy_drop(drop_count) {
                    warn!("dropping new connection from {}: connection storm protection (max_conns reached, drops={})", peer, drop_count);
                }
                drop(sock);
                continue;
            }
        };

        if ingress == stats::Ingress::External {
            let (_, ext_active) = state.conns.ingress_counts();
            let ext_limit = external_ingress_limit(&state);
            if ext_active >= ext_limit {
                let drop_count = state.stats.inc_policy_drop();
                if should_log_policy_drop(drop_count) {
                    warn!(
                        "dropping new external connection from {}: external fairness cap reached ({}/{}, drops={})",
                        peer,
                        ext_active,
                        ext_limit,
                        drop_count,
                    );
                }
                drop(sock);
                drop(permit);
                continue;
            }
        }

        let source_limit = if ingress == stats::Ingress::External {
            Some(external_per_source_limit(&state))
        } else {
            None
        };
        let cid = match state.conns.try_new_conn(peer, ingress, source_limit) {
            Some(cid) => cid,
            None => {
                let drop_count = state.stats.inc_policy_drop();
                if should_log_policy_drop(drop_count) {
                    warn!(
                        "dropping new connection from {}: per-source fairness cap reached (limit={}, drops={})",
                        peer,
                        source_limit.unwrap_or(0),
                        drop_count,
                    );
                }
                drop(sock);
                drop(permit);
                continue;
            }
        };
        let token = state.conns.set_cancel_token(cid);
        if state.conns.len() == 1 {
            state.runtime.backend_wake_throttled(250);
        }

        // If a small burst of new connections arrives while no backend has a
        // confirmed Internet route, temporarily accelerate full rechecks of all
        // non-GREEN backends until one backend turns green again.
        if state.runtime.note_new_connection_spike(2, Duration::from_secs(5)) {
            let should_start_recovery_ladder = {
                let b = state.backends.lock();
                !b.any_green() && b.len() > 0
            };
            if should_start_recovery_ladder && state.runtime.try_enter_burst_recovery_ladder() {
                let st_burst = state.clone();
                stats::spawn_burst_recovery_ladder(st_burst);
            }
        }

        if state.runtime.ui_clients.load(std::sync::atomic::Ordering::Relaxed) > 0 {
            let _ = state.events.send(stats::Event::conn_open(cid, peer));
        }

        let st = state.clone();
        tokio::spawn(async move {
            let res = proxy_tcp(sock, peer, cid, st.clone(), token, ingress).await;

            drop(permit);

            match res {
                Ok(()) => {}
                Err(e) => {
                    st.stats.inc_error();
                    warn!("[cid={}] connection ended with error: {:#}", cid, e);
                }
            }
            st.conns.finish_conn(cid);
            if st.runtime.ui_clients.load(std::sync::atomic::Ordering::Relaxed) > 0 {
                let _ = st.events.send(stats::Event::conn_close(cid));
            }
        });
    }
}

async fn proxy_tcp(
    mut client: tokio::net::TcpStream,
    _peer: SocketAddr,
    cid: u64,
    state: AppState,
    cancel: tokio_util::sync::CancellationToken,
    ingress: stats::Ingress,
) -> Result<()> {
    state.conns.set_mode(cid, "pending");

    // Determine target. Non-root mode is deliberately strict: the listener is
    // SOCKS5-only and requires the app token via RFC1929 username/password
    // authentication. Root mode keeps the existing mixed SOCKS/transparent
    // behavior for backwards compatibility.
    let target = if state.args.non_root {
        let token = state
            .api
            .token
            .as_deref()
            .ok_or_else(|| anyhow!("non-root SOCKS5 authentication token is unavailable"))?;
        let timeout = Duration::from_secs((state.args.connect_timeout as u64).clamp(2, 15));
        let request = tokio::time::timeout(
            timeout,
            accept_socks5_inbound(
                &mut client,
                Some((api_runtime::NON_ROOT_SOCKS_USERNAME, token)),
                true,
            ),
        )
        .await
        .context("non-root SOCKS5 inbound handshake timeout")??;
        match request {
            Socks5InboundRequest::Connect(target) => {
                state.conns.set_mode(cid, "socks_inbound");
                target
            }
            Socks5InboundRequest::UdpAssociate => {
                state.conns.set_mode(cid, "udp_associate");
                return udp::run_non_root_udp_associate(
                    state,
                    &mut client,
                    _peer,
                    cid,
                    cancel,
                )
                .await;
            }
        }
    } else if let Some(socks_target) = try_accept_socks5_inbound(&mut client).await? {
        state.conns.set_mode(cid, "socks_inbound");
        socks_target
    } else if let (Some(h), Some(p)) = (state.args.target_host.clone(), state.args.target_port) {
        stats::Target::HostPort(h, p)
    } else {
        let dst = transparent::get_transparent_dst(&client, &state.args.listen_addr, state.args.listen_port, state.tproxy_enabled)
            .context("transparent destination lookup failed")?;
        stats::Target::SockAddr(dst)
    };

    let (target_host, target_port) = target.to_host_port_string();

    // Best-effort sniffing: domain from HTTP Host / CONNECT / TLS SNI.
    // Under load we shrink or skip sniffing to avoid adding avoidable latency on new connections.
    let sniffed = sniff_client_host(&client, sniff_mode_for(&state)).await;
    let sniff_host = match &sniffed {
        Some(crate::sniff::SniffResult::HttpHost(h)) => Some(h.clone()),
        Some(crate::sniff::SniffResult::ConnectHost(h)) => Some(h.clone()),
        Some(crate::sniff::SniffResult::TlsSni(h)) => Some(h.clone()),
        None => None,
    };

    // Expose best-effort domain to the UI (SNI/Host/CONNECT). If absent -> UI will show fallback.
    state.conns.set_domain(cid, sniff_host.clone());

    // Destination IP is transport metadata, not a prerequisite for routing.
    // Transparent traffic already has the authoritative kernel destination.
    // HostPort DNS enrichment is intentionally deferred to Web/API access so a
    // UI-only lookup can never add up to 250 ms to the connection hot path.
    let dst_ip_hint = match &target {
        stats::Target::SockAddr(sa) => Some(sa.ip().to_string()),
        stats::Target::HostPort(host, _) => host.parse::<std::net::IpAddr>().ok().map(|ip| ip.to_string()),
    };
    state.conns.set_dst_ip(cid, dst_ip_hint);

    // Sniffed host is policy/observability metadata only. It may select a host
    // rule when structurally valid, but it never replaces the transport target.
    let host_for_rules = sniff_host.clone().unwrap_or_else(|| target_host.clone());

    let proto = rules::classify_protocol(target_port);
    let socks_available = state.backends.lock().any_green();
    let action = state.rules.decide(&proto, &host_for_rules, target_port, socks_available, false);

    // Resolve mode: socks vs direct
    let mut use_direct = false;
    match action {
        Some(rules::Action::Direct) => use_direct = true,
        Some(rules::Action::Drop) => {
            state.stats.inc_policy_drop();
            return Ok(());
        }
        Some(rules::Action::Reset) => {
            state.stats.inc_policy_drop();
            reset_tcp_stream(&client);
            return Ok(());
        }
        Some(rules::Action::Wait) => {
            // Avoid turning WAIT into a permit-holding queue under overload.
            let overload_cutoff = ((state.args.max_conns as usize) * 8 / 10).max(1);
            let waiting_now = state.conns.count_modes(&["wait_backend"]);
            let setup_now = state.conns.count_modes(&["pending", "wait_backend", "socks_connecting"]);
            if state.conns.len() >= overload_cutoff
                || state.semaphore.available_permits() <= 1
                || waiting_now >= wait_phase_limit(&state)
                || setup_now >= setup_phase_limit(&state)
            {
                let drop_count = state.stats.inc_policy_drop();
                if should_log_policy_drop(drop_count) {
                    tracing::warn!(
                        "[cid={}] dropping WAIT action under overload (active={}, permits_left={}, waiting={}, setup={}, drops={})",
                        cid,
                        state.conns.len(),
                        state.semaphore.available_permits(),
                        waiting_now,
                        setup_now,
                        drop_count,
                    );
                }
                return Ok(());
            }
            state.conns.set_mode(cid, "wait_backend");
            let ok = stats::wait_for_backend_recovery(state.clone(), Duration::from_secs(5)).await;
            state.conns.set_mode(cid, "pending");
            if !ok {
                state.stats.inc_policy_drop();
                return Ok(());
            }
        }
        None | Some(rules::Action::Socks) => {}
    }

    
    // An explicit proxy rule must not become a direct TCP connection just
    // because a new upstream protocol failed its CONNECT or health check.
    let priority_zero_mode = if !state.args.upstream_supports_udp()
        && matches!(action, Some(rules::Action::Socks | rules::Action::Wait))
    {
        PriorityZeroMode::BlockDirectFallback
    } else {
        state.args.priority_zero_mode()
    };

    // Enforce: when there is at least one GREEN backend, do NOT allow direct connections.
    // Only bypass the proxy when no GREEN backends are available.
    // Priority mode can explicitly put `0` at the beginning of --socks-port to make
    // direct access the first priority before SOCKS backends.
    if socks_available && priority_zero_mode != PriorityZeroMode::DirectFirst {
        use_direct = false;
    }
    let mut chosen_mode = "socks";
    let mut chosen_backend: Option<SocketAddr> = None;
    let upstream = if priority_zero_mode == PriorityZeroMode::DirectOnly {
        chosen_mode = "direct";
        if !ensure_direct_path_ready(&state, Duration::from_millis(1200)).await {
            return Err(anyhow::anyhow!("direct-only priority mode has no confirmed direct Internet route"));
        }
        match connect_direct(&target, state.args.connect_timeout).await {
            Ok(s) => s,
            Err(e) => {
                state.runtime.note_direct_failure(20);
                return Err(e);
            }
        }
    } else if priority_zero_mode == PriorityZeroMode::DirectFirst {
        // Sniffed SNI/Host is observational/policy metadata only. For an
        // authoritative transparent SockAddr it must not influence transport
        // validation either; explicit HostPort targets already carry their real
        // hostname in `target`.
        let direct_probe_host = match &target {
            stats::Target::HostPort(host, _) if host.parse::<std::net::IpAddr>().is_err() => Some(host.as_str()),
            _ => None,
        };
        if ensure_direct_path_ready(&state, Duration::from_millis(1200)).await
            && ensure_direct_target_ready(&state, &target, direct_probe_host).await
        {
            match connect_direct(&target, state.args.connect_timeout).await {
                Ok(s) => {
                    chosen_mode = "direct";
                    s
                }
                Err(direct_err) => {
                    state.runtime.note_direct_failure(20);
                    tracing::debug!("[cid={}] direct priority failed, trying SOCKS priority: {:#}", cid, direct_err);

                    if state.backends.lock().any_green()
                        || stats::wait_for_backend_recovery(state.clone(), Duration::from_millis(1200)).await
                    {
                        let (s, be) = connect_socks(&target, sniff_host.as_deref(), state.clone(), cid).await?;
                        chosen_backend = Some(be);
                        s
                    } else {
                        return Err(direct_err);
                    }
                }
            }
        } else if state.backends.lock().any_green()
            || stats::wait_for_backend_recovery(state.clone(), Duration::from_millis(1200)).await
        {
            let (s, be) = connect_socks(&target, sniff_host.as_deref(), state.clone(), cid).await?;
            chosen_backend = Some(be);
            s
        } else {
            return Err(anyhow::anyhow!("direct priority has no confirmed direct Internet route and no GREEN SOCKS5 backends are available"));
        }
    } else if priority_zero_mode == PriorityZeroMode::BlockDirectFallback {
        if state.backends.lock().any_green()
            || stats::wait_for_backend_recovery(state.clone(), Duration::from_millis(1200)).await
        {
            let (s, be) = connect_socks(&target, sniff_host.as_deref(), state.clone(), cid).await?;
            chosen_backend = Some(be);
            s
        } else {
            state.stats.inc_policy_drop();
            return Err(anyhow::anyhow!("no GREEN proxy backends are available and direct fallback is disabled"));
        }
    } else if use_direct || !socks_available {
        let refreshed = stats::wait_for_backend_recovery(state.clone(), Duration::from_millis(1200)).await;
        if refreshed {
            let (s, be) = connect_socks(&target, sniff_host.as_deref(), state.clone(), cid).await?;
            chosen_backend = Some(be);
            s
        } else {
            if !state.runtime.direct_allowed() {
                return Err(anyhow::anyhow!("direct fallback is cooling down after recent failures"));
            }
            chosen_mode = "direct";
            match connect_direct(&target, state.args.connect_timeout).await {
                Ok(s) => s,
                Err(e) => {
                    state.runtime.note_direct_failure(20);
                    return Err(e);
                }
            }
        }
    } else {
        match connect_socks(&target, sniff_host.as_deref(), state.clone(), cid).await {
            Ok((s, be)) => {
                chosen_backend = Some(be);
                s
            }
            Err(e) => {
                tracing::debug!("[cid={}] socks connect failed: {:#}", cid, e);

                if state.backends.lock().any_green() {
                    return Err(e);
                }

                let refreshed = stats::wait_for_backend_recovery(state.clone(), Duration::from_millis(1200)).await;
                if refreshed {
                    let (s, be) = connect_socks(&target, sniff_host.as_deref(), state.clone(), cid).await?;
                    chosen_backend = Some(be);
                    s
                } else {
                    if !state.runtime.direct_allowed() {
                        return Err(anyhow::anyhow!("direct fallback is cooling down after recent failures"));
                    }
                    chosen_mode = "direct";
                    match connect_direct(&target, state.args.connect_timeout).await {
                        Ok(s) => s,
                        Err(err) => {
                            state.runtime.note_direct_failure(20);
                            return Err(err);
                        }
                    }
                }
            }
        }
    };

    // Expose chosen backend (if any) to the UI.
    state.conns.set_backend(cid, chosen_backend);

    state.conns.set_target(cid, &format!("{}:{}", target_host, target_port), chosen_mode);
    if state.runtime.ui_clients.load(std::sync::atomic::Ordering::Relaxed) > 0 {
        let _ = state.events.send(stats::Event::conn_target(cid, target_host.clone(), target_port, chosen_mode.to_string()));
    }

    match upstream {
        upstream::UpstreamStream::Tcp(stream) => {
            let (ur, uw) = stream.into_split();
            relay_tcp(client, ur, uw, cid, state, cancel, ingress, chosen_backend, chosen_mode, false).await
        }
        tunnel => {
            let (ur, uw) = tokio::io::split(tunnel);
            relay_tcp(client, ur, uw, cid, state, cancel, ingress, chosen_backend, chosen_mode, true).await
        }
    }
}

async fn relay_tcp<R, W>(
    client: tokio::net::TcpStream,
    mut ur: R,
    mut uw: W,
    cid: u64,
    state: AppState,
    cancel: tokio_util::sync::CancellationToken,
    ingress: stats::Ingress,
    chosen_backend: Option<SocketAddr>,
    chosen_mode: &str,
    tunneled: bool,
) -> Result<()>
where
    R: tokio::io::AsyncRead + Unpin,
    W: tokio::io::AsyncWrite + Unpin,
{
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::time::Instant;

    // Keep native owned halves for SOCKS5 and DIRECT. HTTP wrappers need
    // their own flush, shutdown and cancellation behavior.
    let (mut cr, mut cw) = client.into_split();
    let buf_sz = state.args.buffer_size as usize;

    // download limit is runtime-adjustable via web UI (0 = unlimited)

    let idle = if state.args.idle_timeout == 0 {
        None
    } else {
        Some(Duration::from_secs(state.args.idle_timeout as u64))
    };

    let st1 = state.clone();
    let be1 = chosen_backend;
    // On a relay error wake the other direction even if it is blocked in read
    // and idle timeout is disabled. A normal FIN is only a half-close.
    let relay_cancel = if tunneled { cancel.child_token() } else { cancel };
    let c1 = relay_cancel.clone();
    let upload = async move {
        // client -> upstream (upload)
        let mut buf = vec![0u8; buf_sz];
        let mut be_acc: u64 = 0;
        let mut conn_acc: u64 = 0;
        let conn_flush_threshold = conn_stats_flush_threshold();
        let conn_flush_interval = conn_stats_flush_interval();
        let mut conn_last_flush = Instant::now();
        let mut idle_sleep = idle.map(|d| Box::pin(tokio::time::sleep(d)));
        let client_finished = loop {
            let n = if idle.is_some() {
                let sleep = idle_sleep.as_mut().expect("idle sleep present");
                tokio::select! {
                    _ = c1.cancelled() => break false,
                    _ = sleep.as_mut() => break false,
                    res = cr.read(&mut buf) => res.context("proxy client read failed")?,
                }
            } else {
                tokio::select! {
                    _ = c1.cancelled() => break false,
                    res = cr.read(&mut buf) => res.context("proxy client read failed")?,
                }
            };
            if n == 0 { break true; }

            let write = async {
                uw.write_all(&buf[..n]).await?;
                // HTTPS can buffer encrypted bytes until flushed; the target
                // may be waiting for this chunk before sending its response.
                if tunneled { uw.flush().await?; }
                Ok::<_, std::io::Error>(())
            };
            if let Some(idle_d) = idle {
                let sleep = idle_sleep.as_mut().expect("idle sleep present");
                tokio::select! {
                    _ = c1.cancelled() => break false,
                    _ = sleep.as_mut() => break false,
                    res = write => res.context("proxy upstream write failed")?,
                }
                sleep.as_mut().reset(tokio::time::Instant::now() + idle_d);
            } else {
                tokio::select! {
                    _ = c1.cancelled() => break false,
                    res = write => res.context("proxy upstream write failed")?,
                }
            }

            st1.stats.add_up(n as u64);
            st1.stats.add_up_ingress(ingress, n as u64);
            conn_acc = conn_acc.saturating_add(n as u64);
            if conn_acc >= conn_flush_threshold || conn_last_flush.elapsed() >= conn_flush_interval {
                st1.conns.add_bytes_up(cid, conn_acc);
                conn_acc = 0;
                conn_last_flush = Instant::now();
            }
            if let Some(b) = be1 {
                be_acc = be_acc.saturating_add(n as u64);
                if be_acc >= 65536 {
                    st1.backends.lock().add_bytes(b, be_acc);
                    be_acc = 0;
                }
            }
        };
        if conn_acc > 0 {
            st1.conns.add_bytes_up(cid, conn_acc);
        }
        if let Some(b) = be1 {
            if be_acc > 0 {
                st1.backends.lock().add_bytes(b, be_acc);
            }
        }
        if !tunneled {
            let _ = uw.shutdown().await;
        } else {
            // HTTP/3 shutdown waits for the final bytes and FIN. A cancelled
            // or idle tunnel must not keep holding the connection slot.
            let shutdown = if let Some(sleep) = idle_sleep.as_mut() {
                tokio::select! {
                    biased;
                    result = uw.shutdown() => result,
                    _ = c1.cancelled() => Ok(()),
                    _ = sleep.as_mut() => Ok(()),
                }
            } else {
                tokio::select! {
                    biased;
                    result = uw.shutdown() => result,
                    _ = c1.cancelled() => Ok(()),
                }
            };
            if client_finished {
                shutdown.context("proxy upstream shutdown failed")?;
            }
        }
        anyhow::Ok(())
    };

    let st2 = state.clone();
    let be2 = chosen_backend;
    let c2 = relay_cancel.clone();
    let download = async move {
        // upstream -> client (download)
        let mut buf = vec![0u8; buf_sz];
        let mut be_acc: u64 = 0;
        let mut conn_acc: u64 = 0;
        let conn_flush_threshold = conn_stats_flush_threshold();
        let conn_flush_interval = conn_stats_flush_interval();
        let mut conn_last_flush = Instant::now();
        let mut window_start = Instant::now();
        let mut window_bytes: u64 = 0;
        let mut idle_sleep = idle.map(|d| Box::pin(tokio::time::sleep(d)));

        loop {
            let n = if idle.is_some() {
                let sleep = idle_sleep.as_mut().expect("idle sleep present");
                tokio::select! {
                    _ = c2.cancelled() => break,
                    _ = sleep.as_mut() => break,
                    res = ur.read(&mut buf) => res.context("proxy upstream read failed")?,
                }
            } else {
                tokio::select! {
                    _ = c2.cancelled() => break,
                    res = ur.read(&mut buf) => res.context("proxy upstream read failed")?,
                }
            };
            if n == 0 { break; }

            let bps = st2.runtime.download_limit_bps.load(std::sync::atomic::Ordering::Relaxed);
            if bps > 0 {
                window_bytes += n as u64;
                let elapsed = window_start.elapsed().as_secs_f64();
                if elapsed > 0.0 {
                    let cur_bps = (window_bytes as f64) / elapsed;
                    if cur_bps > (bps as f64) {
                        let target_elapsed = (window_bytes as f64) / (bps as f64);
                        let sleep_s = target_elapsed - elapsed;
                        if sleep_s > 0.0 {
                            tokio::select! {
                                _ = c2.cancelled() => break,
                                _ = tokio::time::sleep(Duration::from_secs_f64(sleep_s.min(0.5))) => {}
                            }
                        }
                    }
                }
                if window_start.elapsed() > Duration::from_secs(1) {
                    window_start = Instant::now();
                    window_bytes = 0;
                }
            }

            if let Some(idle_d) = idle {
                let sleep = idle_sleep.as_mut().expect("idle sleep present");
                tokio::select! {
                    _ = c2.cancelled() => break,
                    _ = sleep.as_mut() => break,
                    res = cw.write_all(&buf[..n]) => res.context("proxy client write failed")?,
                }
                sleep.as_mut().reset(tokio::time::Instant::now() + idle_d);
            } else {
                tokio::select! {
                    _ = c2.cancelled() => break,
                    res = cw.write_all(&buf[..n]) => res.context("proxy client write failed")?,
                }
            }
            st2.stats.add_down(n as u64);
            st2.stats.add_down_ingress(ingress, n as u64);
            conn_acc = conn_acc.saturating_add(n as u64);
            if conn_acc >= conn_flush_threshold || conn_last_flush.elapsed() >= conn_flush_interval {
                st2.conns.add_bytes_down(cid, conn_acc);
                conn_acc = 0;
                conn_last_flush = Instant::now();
            }
            if let Some(b) = be2 {
                be_acc = be_acc.saturating_add(n as u64);
                if be_acc >= 65536 {
                    st2.backends.lock().add_bytes(b, be_acc);
                    be_acc = 0;
                }
            }
        }
        if conn_acc > 0 {
            st2.conns.add_bytes_down(cid, conn_acc);
        }
        if let Some(b) = be2 {
            if be_acc > 0 {
                st2.backends.lock().add_bytes(b, be_acc);
            }
        }
        let _ = cw.shutdown().await;
        anyhow::Ok(())
    };

    let (upload_res, download_res) = if tunneled {
        tokio::join!(
            cancel_relay_on_error(upload, &relay_cancel),
            cancel_relay_on_error(download, &relay_cancel),
        )
    } else {
        tokio::join!(upload, download)
    };
    let mut first_error: Option<anyhow::Error> = None;
    let mut suspect_reason: Option<String> = None;

    for res in [upload_res, download_res] {
        if let Err(e) = res {
            let err_text = format!("{:#}", e);
            if suspect_reason.is_none() && is_proxy_backend_suspect_error(&err_text) {
                suspect_reason = Some(err_text.clone());
            }
            if first_error.is_none() {
                first_error = Some(e);
            }
        }
    }

    if suspect_reason.is_none() && chosen_mode == "socks" && chosen_backend.is_some() {
        if let Some(info) = state.conns.get(cid) {
            if is_proxy_zero_down_suspect(&info) {
                suspect_reason = Some(format!(
                    "proxy completed with zero downstream: cid={}, up={}, down={}, age={}s",
                    cid,
                    info.bytes_up,
                    info.bytes_down,
                    stats::now_ts().saturating_sub(info.started_ts)
                ));
            }
        }
    }

    if let (Some(backend), Some(reason)) = (chosen_backend, suspect_reason) {
        if chosen_mode == "socks" {
            stats::spawn_suspect_backend_recheck(state.clone(), backend, reason);
            maybe_start_network_change_sweep(&state, backend);
        }
    }

    if let Some(e) = first_error {
        return Err(e);
    }

    Ok(())
}

async fn cancel_relay_on_error(
    direction: impl std::future::Future<Output = Result<()>>,
    cancel: &tokio_util::sync::CancellationToken,
) -> Result<()> {
    let result = direction.await;
    if result.is_err() {
        cancel.cancel();
    }
    result
}

#[derive(Clone, Debug)]
enum Socks5InboundRequest {
    Connect(stats::Target),
    UdpAssociate,
}

async fn try_accept_socks5_inbound(client: &mut tokio::net::TcpStream) -> Result<Option<stats::Target>> {
    let mut peek = [0u8; 2];
    let Ok(Ok(n)) = tokio::time::timeout(Duration::from_millis(35), client.peek(&mut peek)).await else {
        return Ok(None);
    };
    if n < 2 || peek[0] != 0x05 {
        return Ok(None);
    }

    let nmethods = peek[1] as usize;
    if nmethods == 0 || nmethods > 16 {
        return Ok(None);
    }

    match accept_socks5_inbound(client, None, false).await? {
        Socks5InboundRequest::Connect(target) => Ok(Some(target)),
        Socks5InboundRequest::UdpAssociate => unreachable!("root SOCKS listener does not enable UDP ASSOCIATE"),
    }
}

async fn accept_socks5_inbound(
    client: &mut tokio::net::TcpStream,
    required_auth: Option<(&str, &str)>,
    allow_udp_associate: bool,
) -> Result<Socks5InboundRequest> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let mut greeting_header = [0u8; 2];
    client
        .read_exact(&mut greeting_header)
        .await
        .context("read SOCKS5 inbound greeting header")?;
    if greeting_header[0] != 0x05 {
        return Err(anyhow!("SOCKS5 inbound: invalid greeting version {}", greeting_header[0]));
    }
    let nmethods = greeting_header[1] as usize;
    if nmethods == 0 || nmethods > 16 {
        let _ = client.write_all(&[0x05, 0xFF]).await;
        return Err(anyhow!("SOCKS5 inbound: invalid method count {}", nmethods));
    }
    let mut methods = vec![0u8; nmethods];
    client
        .read_exact(&mut methods)
        .await
        .context("read SOCKS5 inbound methods")?;

    let selected_method = if required_auth.is_some() { 0x02 } else { 0x00 };
    if !methods.contains(&selected_method) {
        let _ = client.write_all(&[0x05, 0xFF]).await;
        return Err(anyhow!(
            "SOCKS5 inbound: required authentication method {:#x} was not offered",
            selected_method
        ));
    }
    client
        .write_all(&[0x05, selected_method])
        .await
        .context("write SOCKS5 inbound greeting reply")?;

    if let Some((expected_user, expected_password)) = required_auth {
        authenticate_socks5_inbound(client, expected_user, expected_password).await?;
    }

    let mut hdr = [0u8; 4];
    client.read_exact(&mut hdr).await.context("read SOCKS5 inbound request header")?;
    if hdr[0] != 0x05 {
        return Err(anyhow!("SOCKS5 inbound: invalid request version {}", hdr[0]));
    }
    if hdr[2] != 0x00 {
        let _ = write_socks5_inbound_reply(client, 0x01).await;
        return Err(anyhow!("SOCKS5 inbound: invalid reserved byte"));
    }

    let command = hdr[1];
    if command != 0x01 && !(command == 0x03 && allow_udp_associate) {
        let _ = write_socks5_inbound_reply(client, 0x07).await;
        return Err(anyhow!(
            "SOCKS5 inbound: command {:#x} is not supported in this mode",
            command
        ));
    }

    let target = match hdr[3] {
        0x01 => {
            let mut buf = [0u8; 6];
            client.read_exact(&mut buf).await.context("read SOCKS5 inbound IPv4 target")?;
            let ip = IpAddr::V4(Ipv4Addr::new(buf[0], buf[1], buf[2], buf[3]));
            let port = u16::from_be_bytes([buf[4], buf[5]]);
            stats::Target::SockAddr(SocketAddr::new(ip, port))
        }
        0x03 => {
            let mut len = [0u8; 1];
            client.read_exact(&mut len).await.context("read SOCKS5 inbound domain length")?;
            let l = len[0] as usize;
            if l == 0 {
                let _ = write_socks5_inbound_reply(client, 0x08).await;
                return Err(anyhow!("SOCKS5 inbound: empty domain"));
            }
            let mut host = vec![0u8; l];
            client.read_exact(&mut host).await.context("read SOCKS5 inbound domain")?;
            let mut port_b = [0u8; 2];
            client.read_exact(&mut port_b).await.context("read SOCKS5 inbound domain port")?;
            let host = String::from_utf8(host).context("SOCKS5 inbound domain is not UTF-8")?;
            let port = u16::from_be_bytes(port_b);
            stats::Target::HostPort(host, port)
        }
        0x04 => {
            let mut buf = [0u8; 18];
            client.read_exact(&mut buf).await.context("read SOCKS5 inbound IPv6 target")?;
            let ip = IpAddr::V6(std::net::Ipv6Addr::from(<[u8; 16]>::try_from(&buf[..16]).unwrap()));
            let port = u16::from_be_bytes([buf[16], buf[17]]);
            stats::Target::SockAddr(SocketAddr::new(ip, port))
        }
        atyp => {
            let _ = write_socks5_inbound_reply(client, 0x08).await;
            return Err(anyhow!("SOCKS5 inbound: unsupported ATYP {}", atyp));
        }
    };

    match command {
        0x01 => {
            write_socks5_inbound_reply(client, 0x00).await?;
            Ok(Socks5InboundRequest::Connect(target))
        }
        0x03 => Ok(Socks5InboundRequest::UdpAssociate),
        _ => unreachable!("SOCKS5 command was validated above"),
    }
}

async fn authenticate_socks5_inbound(
    client: &mut tokio::net::TcpStream,
    expected_user: &str,
    expected_password: &str,
) -> Result<()> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let mut header = [0u8; 2];
    client
        .read_exact(&mut header)
        .await
        .context("read SOCKS5 inbound auth header")?;
    if header[0] != 0x01 || header[1] == 0 {
        let _ = client.write_all(&[0x01, 0x01]).await;
        return Err(anyhow!("SOCKS5 inbound: invalid username/password auth request"));
    }

    let mut username = vec![0u8; header[1] as usize];
    client
        .read_exact(&mut username)
        .await
        .context("read SOCKS5 inbound username")?;

    let mut password_len = [0u8; 1];
    client
        .read_exact(&mut password_len)
        .await
        .context("read SOCKS5 inbound password length")?;
    if password_len[0] == 0 {
        let _ = client.write_all(&[0x01, 0x01]).await;
        return Err(anyhow!("SOCKS5 inbound: empty password is not allowed"));
    }
    let mut password = vec![0u8; password_len[0] as usize];
    client
        .read_exact(&mut password)
        .await
        .context("read SOCKS5 inbound password")?;

    let valid = constant_time_eq(&username, expected_user.as_bytes())
        & constant_time_eq(&password, expected_password.as_bytes());
    client
        .write_all(&[0x01, if valid { 0x00 } else { 0x01 }])
        .await
        .context("write SOCKS5 inbound auth reply")?;
    if !valid {
        return Err(anyhow!("SOCKS5 inbound: authentication failed"));
    }
    Ok(())
}

fn constant_time_eq(left: &[u8], right: &[u8]) -> bool {
    let mut diff = left.len() ^ right.len();
    let max_len = left.len().max(right.len());
    for idx in 0..max_len {
        let l = left.get(idx).copied().unwrap_or(0);
        let r = right.get(idx).copied().unwrap_or(0);
        diff |= (l ^ r) as usize;
    }
    diff == 0
}

async fn write_socks5_inbound_reply(client: &mut tokio::net::TcpStream, rep: u8) -> Result<()> {
    write_socks5_inbound_bound_reply(
        client,
        rep,
        SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0),
    )
    .await
}

pub(crate) async fn write_socks5_inbound_bound_reply(
    client: &mut tokio::net::TcpStream,
    rep: u8,
    bound: SocketAddr,
) -> Result<()> {
    use tokio::io::AsyncWriteExt;

    let mut reply = vec![0x05, rep, 0x00];
    match bound.ip() {
        IpAddr::V4(ip) => {
            reply.push(0x01);
            reply.extend_from_slice(&ip.octets());
        }
        IpAddr::V6(ip) => {
            reply.push(0x04);
            reply.extend_from_slice(&ip.octets());
        }
    }
    reply.extend_from_slice(&bound.port().to_be_bytes());
    client
        .write_all(&reply)
        .await
        .context("write SOCKS5 inbound reply")
}

async fn connect_direct(target: &stats::Target, timeout_s: u32) -> Result<upstream::UpstreamStream> {
    let timeout = Duration::from_secs(timeout_s as u64);
    let addr = target.resolve_socket_addr().await?;
    let s = tokio::time::timeout(timeout, tokio::net::TcpStream::connect(addr))
        .await
        .context("direct connect timeout")?
        .context("direct connect failed")?;
    Ok(upstream::UpstreamStream::Tcp(s))
}

/// Only an explicitly selected alternative needs a transport configuration.
/// The default (and explicit SOCKS5) uses the original SOCKS5 runtime.
fn upstream_config(args: &Args, auth: Option<&(String, String)>) -> Option<upstream::UpstreamConfig> {
    let protocol = args.upstream_protocol();
    if protocol == upstream::ProxyProtocol::Socks5 {
        return None;
    }
    Some(upstream::UpstreamConfig {
        protocol,
        username: auth.map(|(u, _)| u.clone()),
        password: auth.map(|(_, p)| p.clone()),
        tls_server_name: args.proxy_tls_name.clone(),
    })
}

async fn ensure_direct_path_ready(state: &AppState, wait: Duration) -> bool {
    if !state.runtime.direct_allowed() {
        return false;
    }
    // 30s freshness: a 5s window forced a fresh direct TLS probe after every
    // short idle gap, adding a full probe round trip to each new connection in
    // DirectFirst mode. Successful direct connections keep refreshing the
    // health loop's view in the background; 30s only bounds how stale the
    // accepted evidence may be.
    if state.runtime.direct_internet_fresh_healthy(30) {
        return true;
    }

    let timeout = stats::health_timeout(state);
    let _ = stats::refresh_direct_internet_once(state.clone(), timeout).await;
    if state.runtime.direct_path_available() {
        return true;
    }

    if wait.is_zero() {
        return false;
    }
    let deadline = tokio::time::Instant::now() + wait;
    while tokio::time::Instant::now() < deadline {
        let now = tokio::time::Instant::now();
        let sleep_for = (deadline - now).min(Duration::from_millis(300));
        tokio::select! {
            _ = tokio::time::sleep(sleep_for) => {},
            _ = state.runtime.backend_wakeup.notified() => {},
        }
        if state.runtime.direct_path_available() {
            return true;
        }
    }
    false
}

async fn ensure_direct_target_ready(
    state: &AppState,
    target: &stats::Target,
    domain_hint: Option<&str>,
) -> bool {
    let (_, port) = target.to_host_port_string();
    if !matches!(port, 443 | 8443) {
        return true;
    }

    let timeout = stats::health_timeout(state);
    stats::check_direct_target_data_plane(target, domain_hint, timeout).await
}

fn per_backend_connect_limit(state: &AppState) -> u32 {
    let max_conns = state.args.max_conns.max(1);
    let backend_count = {
        let b = state.backends.lock();
        b.connect_capacity_backend_count().max(1) as u32
    };

    ((max_conns + backend_count - 1) / backend_count).max(1)
}

fn setup_phase_limit(state: &AppState) -> usize {
    (state.args.max_conns as usize).max(1)
}

fn wait_phase_limit(state: &AppState) -> usize {
    ((state.args.max_conns as usize) / 8).clamp(2, 16)
}

fn internal_reserve_slots(state: &AppState) -> usize {
    let maxc = (state.args.max_conns as usize).max(1);
    if maxc <= 8 {
        1
    } else {
        ((maxc / 4).clamp(4, 32)).min(maxc.saturating_sub(1))
    }
}

fn external_ingress_limit(state: &AppState) -> usize {
    let maxc = (state.args.max_conns as usize).max(1);
    maxc.saturating_sub(internal_reserve_slots(state)).max(1)
}

fn external_per_source_limit(state: &AppState) -> u32 {
    let ingress_cap = external_ingress_limit(state);
    let base = ((state.args.max_conns as usize) / 4).clamp(8, 64);
    let limit = base.min((ingress_cap / 2).max(2));
    limit.max(2) as u32
}

fn is_soft_backend_failure(err: &str) -> bool {
    let e = err.to_ascii_lowercase();
    e.contains("socks handshake timeout")
        || e.contains("connect queue saturated")
        || e.contains("too many in-flight")
        || e.contains("timed out")
}

fn is_backend_runtime_failure(err: &str) -> bool {
    let e = err.to_ascii_lowercase();
    // Only failures that prove the SOCKS/backend itself is unusable may change
    // backend health.  Destination-level failures (SOCKS CONNECT REP, connect
    // reply timeouts/resets caused by blockers, DNS/target refusal, etc.) must
    // only fail the current client connection; health probes remain the source of
    // truth for Internet availability.
    e.contains("socks tcp connect timeout")
        || e.contains("socks tcp connect failed")
        || e.contains("socks handshake timeout: greeting")
        || e.contains("socks handshake failed: greeting")
        || e.contains("socks handshake timeout: userpass auth")
        || e.contains("socks handshake failed: userpass auth")
        || e.contains("invalid socks version")
        || e.contains("no acceptable auth methods")
        || e.contains("server requires auth")
        || e.contains("unsupported auth method")
}

fn is_proxy_backend_suspect_error(err: &str) -> bool {
    let e = err.to_ascii_lowercase();
    // Established SOCKS data-plane errors are only a signal to force a full
    // backend recheck. They do not directly change backend state; the full
    // probe remains the source of truth for Green/Yellow/Red.
    e.contains("proxy upstream read failed")
        || e.contains("proxy upstream write failed")
        || e.contains("proxy upstream shutdown failed")
}

async fn connect_socks(
    target: &stats::Target,
    _observed_domain: Option<&str>,
    state: AppState,
    cid: u64,
) -> Result<(upstream::UpstreamStream, SocketAddr)> {
    let timeout = Duration::from_secs(state.args.connect_timeout as u64);

    let setup_now = state.conns.count_modes(&["pending", "wait_backend", "socks_connecting"]);
    let setup_limit = setup_phase_limit(&state);
    if setup_now > setup_limit {
        return Err(anyhow::anyhow!("local socks setup saturated ({}/{})", setup_now, setup_limit));
    }

    let global_auth = state.args.backend_auth();

    // Transport target is authoritative. In transparent mode SockAddr comes
    // from SO_ORIGINAL_DST/TPROXY and must never be replaced by sniffed SNI/Host:
    // DPI/desync tools may deliberately fragment or forge those bytes. The
    // observed domain remains available to policy/UI code but is not a SOCKS target.
    let taddr = target.to_socks_target().await?;

    // Try multiple GREEN backends before giving up.
    let max_tries = state.backends.lock().len().max(1);
    let mut tried = std::collections::HashSet::<SocketAddr>::new();
    let inflight_limit = per_backend_connect_limit(&state);

    for _ in 0..max_tries {
        let (backend, auth) = {
            let mut b = state.backends.lock();
            let (idx, backend, auth) = b.select_rr_with_auth(global_auth.as_ref()).context("no GREEN proxy backends")?;
            if !tried.insert(backend) || !b.try_acquire_connect_slot(idx, inflight_limit) {
                continue;
            }
            (backend, auth)
        };

        state.conns.set_mode(cid, "socks_connecting");
        state.conns.set_backend(cid, Some(backend));

        let cfg = upstream_config(&state.args, auth.as_ref());
        let attempt = if let Some(cfg) = cfg.as_ref() {
            upstream::connect_upstream(
                backend,
                taddr.clone(),
                cfg,
                timeout,
                crate::coord::DialPurpose::ForegroundTraffic,
            )
            .await
        } else if let Some(wrapper) = state.wrapped_socks_addr {
            socks5::connect_via_socks5_wrapped(wrapper, backend, taddr.clone(), state.args.wrapped_socks_auth(), auth, timeout)
                .await
                .map(upstream::UpstreamStream::Tcp)
        } else {
            socks5::connect_via_socks5(backend, taddr.clone(), auth, timeout)
                .await
                .map(upstream::UpstreamStream::Tcp)
        };
        {
            let mut b = state.backends.lock();
            if let Some(idx) = b.index_for_addr(backend) {
                b.release_connect_slot(idx);
            }
        }

        match attempt {
            Ok(s) => {
                state.stats.inc_socks_ok();
                state.backends.lock().note_backend_selected(backend);
                return Ok((s, backend));
            }
            Err(e) => {
                state.stats.inc_socks_fail();
                let err_text = format!("{:#}", e);
                let backend_failure = if cfg.is_some() {
                    e.is::<upstream::BackendFailure>()
                } else {
                    is_backend_runtime_failure(&err_text)
                };
                if backend_failure {
                    let mut b = state.backends.lock();
                    let before_state = b.raw_state_for_addr(backend);
                    if before_state == Some(stats::BackendState::Green) {
                        stats::spawn_suspect_backend_recheck(state.clone(), backend, err_text.clone());
                    }
                    let wake_backend = if let Some(inflight) = b.inflight_connects(backend) {
                        let prefix = if is_soft_backend_failure(&err_text) { "soft backend runtime failure" } else { "backend runtime failure" };
                        b.mark_backend_failed(backend, format!("{}: {} (inflight={})", prefix, err_text, inflight))
                    } else {
                        b.mark_backend_failed(backend, format!("backend runtime failure: {}", err_text))
                    };
                    let after_state = b.raw_state_for_addr(backend);
                    let kill_unhealthy_backend = before_state == Some(stats::BackendState::Green)
                        && after_state != Some(stats::BackendState::Green);
                    drop(b);
                    if kill_unhealthy_backend {
                        let killed = state.conns.kill_backend(backend);
                        if killed > 0 {
                            tracing::info!(
                                "backend {} failed at runtime ({:?} -> {:?}); cancelled {} pinned SOCKS connections: {}",
                                backend,
                                before_state,
                                after_state,
                                killed,
                                err_text
                            );
                        }
                    }
                    if wake_backend {
                        state.runtime.backend_wake_throttled(2500);
                    }
                } else {
                    tracing::debug!(
                        "backend {} target-level proxy failure for cid {} ignored for health: {}",
                        backend,
                        cid,
                        err_text
                    );
                }
                // A network change fails every backend through every failure
                // class (a local engine stays reachable and answers with
                // target-level SOCKS replies or stalls), so feed ALL attempt
                // failures into the mass-failure detector; the health
                // classification above stays untouched.
                maybe_start_network_change_sweep(&state, backend);
                state.conns.set_mode(cid, "pending");
                // try next backend
            }
        }
    }

    // If every currently GREEN backend failed before an established proxy loop,
    // the data-plane stall detectors cannot see it. Treat repeated aggregate
    // failures as a signal to force full probes of the GREEN set, but never mutate
    // status directly here: the full backend probe remains the source of truth.
    if state.backends.lock().any_green()
        && state.runtime.note_all_green_connect_failure(3, Duration::from_secs(8))
    {
        stats::spawn_all_green_failure_recheck(
            state.clone(),
            format!(
                "all GREEN backends failed before proxy loop: cid={}, tried={} backend(s)",
                cid,
                tried.len()
            ),
        );
    }

    Err(anyhow::anyhow!("all GREEN backends failed"))
}

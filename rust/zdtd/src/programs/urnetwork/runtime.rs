use anyhow::{Context, Result};
use log::{info, warn};
use std::fs::{self, OpenOptions};
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::Stdio;
use std::thread;
use std::time::Duration;

use crate::common::apps::{count_valid_uid_pairs, file_has_launch_marker};
use crate::common::components::find_module_binary;
use crate::common::network::{
    configure_tun_addr, is_forbidden_tun_name, is_valid_ifname, wait_tun_link, NETID_URNETWORK,
};
use crate::common::process::{filter_live_pids, pgrep_full_regex, ps_ef_pids_where};
use crate::iptables::{
    hotspot,
    iptables_port::{DpiTunnelOptions, ProtoChoice},
};
use crate::network::t2s::{
    apply_t2s_routing, build_tun2socks_command, spawn_t2s_proxy, tun2socks_process_running, T2sSpawnConfig,
};
use crate::network::vpn::{netd::VpnNetdProfile, VpnNetdProfileSpec, VpnProfileCore};
use crate::platform::android::pkg_uid::{self, Mode as UidMode, Sha256Tracker};
use crate::programs::registry::ProgramId;
use crate::settings;

use super::auth;
use super::model::*;
use super::process::*;
use super::settings::*;
use super::storage::*;

const PROXY_SOCKS_BIN: &str = "/data/adb/modules/ZDT-D/bin/proxy-socks";
const PROVIDER_BIN: &str = "/data/adb/modules/ZDT-D/bin/urnetwork-provider";

fn log_dir() -> std::path::PathBuf {
    Path::new(URNETWORK_ROOT).join("log")
}

/// Normalize the tool directory the same way the other ZDT-D tools do:
/// settings/account/profile/app/log each have their own place. The canonical
/// files stay at the root for compatibility with earlier builds.
pub(crate) fn ensure_layout() -> Result<()> {
    let root = Path::new(URNETWORK_ROOT);
    ensure_dir(root)?;
    ensure_dir(&root.join("config"))?;
    ensure_dir(&root.join("account"))?;
    ensure_dir(&root.join("profile/main"))?;
    ensure_dir(&root.join("app/uid"))?;
    ensure_dir(&root.join("app/out"))?;
    ensure_dir(&log_dir())?;
    for path in [APP_UID_USER, APP_UID_MOBILE, APP_UID_WIFI, APP_OUT_USER, APP_OUT_MOBILE, APP_OUT_WIFI] {
        ensure_file_empty(Path::new(path))?;
    }
    // Runs the one-time migration from state/jwt into account/jwt.
    let _ = auth::network_token();
    Ok(())
}

pub fn is_installed() -> bool {
    Path::new(PROXY_SOCKS_BIN).is_file()
}

pub fn proxy_socks_pids() -> Vec<i32> {
    let pattern = format!("^{}( |$)", PROXY_SOCKS_BIN);
    let mut pids = pgrep_full_regex(&pattern);
    if pids.is_empty() {
        pids = ps_ef_pids_where(|line| line.contains(PROXY_SOCKS_BIN));
    }
    reap_zombie_children(&pids);
    filter_live_pids(&mut pids);
    pids
}

pub fn provider_pids() -> Vec<i32> {
    let pattern = format!("^{}( |$)", PROVIDER_BIN);
    let mut pids = pgrep_full_regex(&pattern);
    if pids.is_empty() {
        pids = ps_ef_pids_where(|line| line.contains(PROVIDER_BIN));
    }
    reap_zombie_children(&pids);
    filter_live_pids(&mut pids);
    pids
}

/// Service children are spawned without a waiter, so a crashed proxy-socks
/// stays behind as a zombie until it is reaped here. Only URnetwork-owned
/// children are targeted: waitpid on a foreign pid simply fails.
fn reap_zombie_children(pids: &[i32]) {
    for pid in pids {
        if crate::common::process::process_state(*pid) == Some('Z') {
            crate::common::process::reap_child(*pid);
        }
    }
}

/// Read the actual listener selected at launch, even after daemon adoption or a settings edit.
pub(crate) fn protected_status_port() -> Option<u16> {
    provider_pids().into_iter().find_map(|pid| {
        let cmdline = std::fs::read(format!("/proc/{pid}/cmdline")).ok()?;
        let mut args = cmdline.split(|b| *b == 0);
        if args.next()? != PROVIDER_BIN.as_bytes() || args.next()? != b"start" {
            return None;
        }
        args.find_map(|arg| {
            std::str::from_utf8(arg.strip_prefix(b"--port=")?).ok()?.parse::<u16>().ok()
        }).filter(|port| *port >= 1024)
    })
}

pub fn is_running() -> bool {
    !proxy_socks_pids().is_empty()
}

/// Validate the requested exit against the cached location list (the stock
/// provider-locations listing carries only countries; search results also
/// carry regions and cities). Unknown selections are dropped in memory so the
/// patched proxy-socks falls back to best-available instead of exiting.
fn normalized_locations(setting: &UrnetworkSetting) -> (String, String, String) {
    let known_locations = crate::programs::urnetwork::locations::cached_locations();
    let location_known = |value: &str| {
        let value = value.trim();
        !value.is_empty() && known_locations.iter().any(|location| {
            location.name.eq_ignore_ascii_case(value) || location.country_code.eq_ignore_ascii_case(value)
        })
    };
    let mut country = setting.country.trim().to_string();
    let mut region = setting.region.trim().to_string();
    let mut city = setting.city.trim().to_string();
    for (label, value) in [("country", &mut country), ("region", &mut region), ("city", &mut city)] {
        if !value.is_empty() && !location_known(value) {
            info!("urnetwork: unknown {} {:?}; using best-available exit", label, value);
            value.clear();
        }
    }
    (country, region, city)
}

/// Restart only proxy-socks with the updated exit selection. Routing (t2s or
/// netd) is left untouched: the listener port is unchanged, so iptables rules
/// keep working. Returns false when there is nothing live to restart (the
/// next regular start picks the new selection up anyway).
pub fn restart_for_location_change(setting: &UrnetworkSetting) -> Result<bool> {
    if !load_enabled() || !is_installed() {
        return Ok(false);
    }
    let jwt = auth::network_token().context("URnetwork sign-in is required")?;
    let ports = load_ports();
    if ports.proxy_port == 0 {
        anyhow::bail!("urnetwork: invalid proxy port");
    }
    let old = proxy_socks_pids();
    if old.is_empty() {
        return Ok(false);
    }
    crate::common::process::kill_pids_with_escalation("urnetwork proxy-socks", &old)?;
    for _ in 0..10 {
        if proxy_socks_pids().is_empty() {
            break;
        }
        thread::sleep(Duration::from_millis(150));
    }
    let bin = find_module_binary("proxy-socks")?;
    let (country, region, city) = normalized_locations(setting);
    spawn_proxy_socks(
        &bin,
        ports.proxy_port,
        &jwt,
        &country,
        &region,
        &city,
        &setting.provider_id,
        &log_dir().join("proxy-socks.log"),
    )?;
    info!("urnetwork: exit change applied, proxy-socks restarted");
    Ok(true)
}

fn load_enabled() -> bool {
    let p = Path::new(ACTIVE_JSON);
    if !p.is_file() {
        return false;
    }
    read_json::<ActiveJson>(p).map(|v| v.enabled).unwrap_or(false)
}

pub fn start_if_enabled() -> Result<()> {
    let api_settings = settings::load_api_settings().unwrap_or_default();
    start_if_enabled_with_settings(&api_settings)
}

pub(crate) fn start_if_enabled_with_settings(api_settings: &settings::ApiSettings) -> Result<()> {
    ensure_layout()?;
    if !load_enabled() {
        info!("urnetwork disabled (active.json enabled=false) -> skip");
        return Ok(());
    }
    let Some(jwt) = auth::network_token() else {
        warn!("urnetwork: no valid authorization -> skip");
        crate::logging::user_warn("URnetwork: нужен вход в аккаунт");
        return Ok(());
    };

    ensure_dir(URNETWORK_ROOT)?;
    ensure_dir(Path::new(URNETWORK_ROOT).join("app/uid"))?;
    ensure_dir(Path::new(URNETWORK_ROOT).join("app/out"))?;
    ensure_dir(log_dir())?;
    ensure_file_empty(Path::new(APP_UID_USER))?;
    ensure_file_empty(Path::new(APP_UID_MOBILE))?;
    ensure_file_empty(Path::new(APP_UID_WIFI))?;
    ensure_file_empty(Path::new(APP_OUT_USER))?;
    ensure_file_empty(Path::new(APP_OUT_MOBILE))?;
    ensure_file_empty(Path::new(APP_OUT_WIFI))?;

    let proxy_bin = find_module_binary("proxy-socks")?;
    let setting = load_setting();
    let ports = load_ports();
    let vpn_mode = setting.route_mode.trim() == "tun2socks";

    // proxy-socks prints a location list and refuses to start when a requested
    // country/region/city is no longer known to the API. Clear stale selections
    // so the network picks an available exit instead of a headless prompt.
    // The check is served from the on-disk cache: the API itself may be
    // unreachable and must never stall service startup.
    let (country, region, city) = normalized_locations(&setting);
    if ports.proxy_port == 0 || (!vpn_mode && (ports.t2s_port == 0
        || ports.t2s_web_port == 0
        || ports.proxy_port == ports.t2s_port
        || ports.proxy_port == ports.t2s_web_port
        || ports.t2s_port == ports.t2s_web_port))
    {
        anyhow::bail!("urnetwork: invalid ports");
    }

    // Resolve selected apps -> uid_out (sha256-gated, shared flag file).
    let tracker = Sha256Tracker::new(settings::SHARED_SHA_FLAG_FILE);
    for (uid, out) in [
        (APP_UID_USER, APP_OUT_USER),
        (APP_UID_MOBILE, APP_OUT_MOBILE),
        (APP_UID_WIFI, APP_OUT_WIFI),
    ] {
        let _ = pkg_uid::unified_processing(UidMode::Default, &tracker, Path::new(out), Path::new(uid))
            .with_context(|| format!("urnetwork resolve uid {}", uid))?;
    }
    let resolved_total: usize = [APP_OUT_USER, APP_OUT_MOBILE, APP_OUT_WIFI]
        .iter()
        .map(|p| count_valid_uid_pairs(Path::new(p)).unwrap_or(0))
        .sum();
    let has_launch_marker = [APP_UID_USER, APP_UID_MOBILE, APP_UID_WIFI]
        .iter()
        .any(|p| crate::common::apps::file_has_launch_marker(Path::new(p)).unwrap_or(false));
    let hotspot_t2s = api_settings.hotspot_t2s_for_urnetwork();
    let needs_t2s = !vpn_mode && (resolved_total > 0 || hotspot_t2s);

    if resolved_total == 0 && !has_launch_marker && !hotspot_t2s && !setting.share_enabled {
        warn!("urnetwork: no apps, no hotspot, no share -> skip start");
        return Ok(());
    }

    // Port conflicts against other programs.
    let external_used = crate::programs::ports::collect_used_ports_for_conflict_check_excluding_urnetwork()
    .unwrap_or_default();
    let mut check = vec![ports.proxy_port];
    if needs_t2s {
        check.push(ports.t2s_port);
        check.push(ports.t2s_web_port);
    }
    let provider_status_port = if setting.share_enabled { ports.status_port() } else { None };
    if let Some(port) = provider_status_port {
        if port == ports.proxy_port || port == ports.t2s_port || port == ports.t2s_web_port {
            anyhow::bail!("urnetwork: provider status port conflicts with another URnetwork port");
        }
        check.push(port);
    }
    for p in check {
        if external_used.contains(&p) {
            anyhow::bail!("port conflict detected: {}", p);
        }
    }

    crate::logging::user_info("URnetwork: запуск");

    spawn_proxy_socks(
        &proxy_bin,
        ports.proxy_port,
        &jwt,
        &country,
        &region,
        &city,
        &setting.provider_id,
        &log_dir().join("proxy-socks.log"),
    )?;

    if setting.share_enabled {
        match find_module_binary("urnetwork-provider") {
            Ok(bin) => {
                spawn_provider(
                    &bin,
                    provider_status_port,
                    &setting,
                    &log_dir().join("provider.log"),
                )?;
            }
            Err(e) => warn!("urnetwork: provider binary missing: {:#}", e),
        }
    }

    if needs_t2s {
        truncate_file(&log_dir().join("t2s.log"))?;
        let t2s_bin = find_module_binary("t2s")?;
        let listen_addr = if hotspot_t2s { "0.0.0.0" } else { "127.0.0.1" };
        let socks_csv = ports.proxy_port.to_string();
        let t2s_log = log_dir().join("t2s.log");
        spawn_t2s_proxy(T2sSpawnConfig {
            bin: &t2s_bin,
            listen_addr,
            listen_port: ports.t2s_port,
            socks_host: "127.0.0.1",
            socks_ports_csv: &socks_csv,
            web_port: Some(ports.t2s_web_port),
            program: "urnetwork",
            profile: "main",
            scope: "program/urnetwork",
            log_path: &t2s_log,
            ..Default::default()
        })?;
        if hotspot_t2s {
            hotspot::ensure_prerouting_redirect(hotspot::HotspotRedirectConfig {
                owner: "urnetwork",
                listen_port: ports.t2s_port,
                capture_all: api_settings.hotspot_t2s_capture_all,
                bypass_ports: hotspot::DEFAULT_HOTSPOT_BYPASS_PORTS,
            })?;
        }

        let opt = DpiTunnelOptions { port_preference: 1, ..DpiTunnelOptions::default() };
        apply_t2s_routing(Path::new(APP_OUT_USER), ports.t2s_port, ProtoChoice::Tcp, None, opt.clone())
            .with_context(|| "iptables urnetwork user")?;
        apply_t2s_routing(
            Path::new(APP_OUT_MOBILE),
            ports.t2s_port,
            ProtoChoice::Tcp,
            Some(ports.iface_mobile.as_str()),
            opt.clone(),
        )
        .with_context(|| "iptables urnetwork mobile")?;
        apply_t2s_routing(
            Path::new(APP_OUT_WIFI),
            ports.t2s_port,
            ProtoChoice::Tcp,
            Some(ports.iface_wifi.as_str()),
            opt,
        )
        .with_context(|| "iptables urnetwork wifi")?;
    }

    info!(
        "urnetwork: started apps={} proxy_port={} route={} t2s={} share={}",
        resolved_total, ports.proxy_port, setting.route_mode, needs_t2s, setting.share_enabled
    );
    start_proxy_socks_watchdog();
    Ok(())
}

static WATCHDOG_RUNNING: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

/// proxy-socks exits on a failed api bootstrap, and on a blocked network that
/// happens whenever the outbound was not reachable at spawn time (boot order,
/// outbound restart) or when the outbound dies later. The service start probes
/// a few rounds and then either spawns or leaves the process absent; this
/// thread keeps retrying for as long as the service stays enabled, so a
/// not-yet-up or restarted outbound brings proxy-socks back by itself. Every
/// attempt probes fresh, so the process never comes back without the
/// --api-proxy the setting promises.
fn start_proxy_socks_watchdog() {
    use std::sync::atomic::Ordering;
    if WATCHDOG_RUNNING.swap(true, Ordering::SeqCst) {
        return;
    }
    let started = std::thread::Builder::new()
        .name("urnetwork-ps-watchdog".into())
        .spawn(move || {
            // Park on the daemon's idle slot: while nothing touches the API
            // the watchdog does not wake at all, and any API request wakes it
            // instantly for a fresh check. The client limit hold stretches
            // the park to the end of the official 15 min hold.
            let mut seen = crate::runtime::idle::wake_epoch();
            let mut limit_hold_until: Option<std::time::Instant> = None;
            let mut limit_hold_reported = false;
            loop {
                let now = std::time::Instant::now();
                let park_until = match limit_hold_until {
                    Some(until) if until > now => until,
                    _ => now + Duration::from_secs(10),
                };
                crate::runtime::idle::sleep_until(park_until, &mut seen);
                if !load_enabled() {
                    WATCHDOG_RUNNING.store(false, Ordering::SeqCst);
                    clear_client_limit_flag();
                    break;
                }
                if !proxy_socks_pids().is_empty() {
                    // Running: the device holds its client, the limit notice
                    // (if it was set) is stale.
                    clear_client_limit_flag();
                    limit_hold_until = None;
                    limit_hold_reported = false;
                    continue;
                }
                if let Some(until) = limit_hold_until {
                    if std::time::Instant::now() < until {
                        continue;
                    }
                    limit_hold_until = None;
                }
                if last_failure_was_client_limit() && !limit_hold_reported {
                    // The last run died on the network's client limit: hold
                    // like the official device does, and tell the UI.
                    set_client_limit_flag();
                    limit_hold_until = Some(std::time::Instant::now() + CLIENT_LIMIT_HOLD);
                    limit_hold_reported = true;
                    warn!("urnetwork: client limit exceeded -> hold 15 min (free a device in the UI or wait)");
                    continue;
                }
                let Some(jwt) = auth::network_token() else {
                    continue;
                };
                let ports = load_ports();
                if ports.proxy_port == 0 {
                    continue;
                }
                let Ok(bin) = find_module_binary("proxy-socks") else {
                    continue;
                };
                let setting = load_setting();
                let (country, region, city) = normalized_locations(&setting);
                match spawn_proxy_socks(
                    &bin,
                    ports.proxy_port,
                    &jwt,
                    &country,
                    &region,
                    &city,
                    &setting.provider_id,
                    &log_dir().join("proxy-socks.log"),
                ) {
                    Ok(pid) if pid > 0 => {
                        info!("urnetwork: watchdog spawned proxy-socks pid={pid}");
                        limit_hold_reported = false;
                    }
                    Ok(_) => {
                        info!("urnetwork: watchdog: outbound not reachable yet, keep waiting");
                    }
                    Err(e) => {
                        warn!("urnetwork: watchdog spawn failed: {e:#}");
                    }
                }
            }
        });
    if started.is_err() {
        WATCHDOG_RUNNING.store(false, std::sync::atomic::Ordering::SeqCst);
    }
}

/// The died-before-auth marker of the network's client limit, as the patched
/// client prints it right before exiting.
const CLIENT_LIMIT_MARKER: &str = "Client limit exceeded";

/// How long the watchdog backs off after a client limit failure, matching the
/// official device hold (the platform holds the client for at least 15 min).
const CLIENT_LIMIT_HOLD: Duration = Duration::from_secs(15 * 60);

fn client_limit_flag_path() -> std::path::PathBuf {
    Path::new(URNETWORK_ROOT).join("state/client_limit.json")
}

pub fn client_limit_flag() -> bool {
    client_limit_flag_path().is_file()
}

fn set_client_limit_flag() {
    let path = client_limit_flag_path();
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let _ = fs::write(
        &path,
        format!(
            "{{\"client_limit\":true,\"since\":{now}}}"
        ),
    );
}

fn clear_client_limit_flag() {
    let _ = fs::remove_file(client_limit_flag_path());
}

/// True when the tail of the client's own log ends with the client limit
/// failure (a dying run's last words before the process exits).
fn last_failure_was_client_limit() -> bool {
    let path = log_dir().join("proxy-socks.log");
    let Ok(file) = fs::File::open(&path) else {
        return false;
    };
    use std::io::{Read, Seek, SeekFrom};
    let mut file = file;
    let len = file.metadata().map(|m| m.len()).unwrap_or(0);
    let start = len.saturating_sub(8 * 1024);
    if file.seek(SeekFrom::Start(start)).is_err() {
        return false;
    }
    let mut tail = Vec::new();
    if file.read_to_end(&mut tail).is_err() {
        return false;
    }
    String::from_utf8_lossy(&tail).contains(CLIENT_LIMIT_MARKER)
}

const URNETWORK_NET_BASE: u32 = 0xC612_6600; // 198.18.102.0/30 pool
const URNETWORK_TUN_WAIT: Duration = Duration::from_secs(20);
const VPN_CORE: VpnProfileCore = VpnProfileCore::new(ProgramId::Urnetwork, NETID_URNETWORK);

/// Build the VPN/netd profile for URnetwork's tun2socks routing mode.
///
/// proxy-socks is started by the regular URnetwork startup path; tun2socks is
/// spawned here so the TUN interface exists before netd installs uid routes.
pub fn start_netd_profile_for_tun2socks() -> Result<Vec<VpnNetdProfile>> {
    let active: ActiveJson = match read_json(Path::new(ACTIVE_JSON)) {
        Ok(value) => value,
        Err(_) => return Ok(Vec::new()),
    };
    if !active.enabled || !is_installed() {
        return Ok(Vec::new());
    }
    let setting = load_setting();
    if setting.route_mode.trim() != "tun2socks" {
        return Ok(Vec::new());
    }
    if auth::network_token().is_none() {
        warn!("urnetwork: tun2socks route skipped, sign-in is required");
        return Ok(Vec::new());
    }
    let tun = setting.tun.trim();
    if !is_valid_ifname(tun) || is_forbidden_tun_name(tun) {
        anyhow::bail!("urnetwork: invalid tun name");
    }
    let ports = load_ports();
    if ports.proxy_port == 0 {
        anyhow::bail!("urnetwork: invalid proxy port");
    }

    // The app lists are edited through three slots. netd manages one uid range
    // set, so merge them into a single owned input/output pair.
    let uid_in = Path::new(URNETWORK_ROOT).join("app/uid/netd_program");
    let uid_out = Path::new(URNETWORK_ROOT).join("app/out/netd_program");
    let mut merged = String::new();
    for path in [APP_UID_USER, APP_UID_MOBILE, APP_UID_WIFI] {
        if let Ok(text) = fs::read_to_string(path) {
            merged.push_str(&text);
            if !merged.ends_with('\n') {
                merged.push('\n');
            }
        }
    }
    fs::write(&uid_in, merged.as_bytes()).with_context(|| "urnetwork merge uid inputs")?;
    let tracker = Sha256Tracker::new(settings::SHARED_SHA_FLAG_FILE);
    pkg_uid::unified_processing(UidMode::Default, &tracker, &uid_out, &uid_in)
        .with_context(|| "urnetwork resolve netd uid")?;
    let app_count = count_valid_uid_pairs(&uid_out).unwrap_or(0);
    let has_marker = file_has_launch_marker(&uid_in).unwrap_or(false);
    if app_count == 0 && !has_marker {
        return Ok(Vec::new());
    }

    let netid = NETID_URNETWORK.0;
    let (tun_address, cidr) = VPN_CORE.generated_tun_addr_and_cidr(URNETWORK_NET_BASE, netid)?;

    let bin = find_module_binary("tun2socks")?;
    let proxy = format!("socks5://127.0.0.1:{}", ports.proxy_port);
    let log_path = log_dir().join("tun2socks.log");
    if !tun2socks_process_running(&bin.to_string_lossy(), tun, &proxy) {
        truncate_file(&log_path)?;
        let logf = OpenOptions::new().create(true).write(true).truncate(true).open(&log_path)?;
        let logf_err = logf.try_clone()?;
        let mut cmd = build_tun2socks_command(&bin, tun, &proxy, "info", None, Path::new(URNETWORK_ROOT));
        cmd.stdin(Stdio::null()).stdout(Stdio::from(logf)).stderr(Stdio::from(logf_err));
        unsafe {
            cmd.pre_exec(|| {
                let _ = libc::setsid();
                Ok(())
            });
        }
        cmd.spawn().with_context(|| "spawn tun2socks for urnetwork")?;
        thread::sleep(Duration::from_millis(150));
    }
    wait_tun_link(tun, URNETWORK_TUN_WAIT)?;
    configure_tun_addr(tun, &tun_address)?;

    crate::logging::user_info("URnetwork VPN: запуск");
    Ok(vec![VPN_CORE.netd_profile(VpnNetdProfileSpec {
        profile: "main".to_string(),
        netid,
        tun: tun.to_string(),
        cidr,
        gateway: None,
        dns: setting.effective_dns(),
        app_list_path: uid_in,
        app_out_path: uid_out,
        endpoint_escape_ips: Vec::new(),
    })])
}

/// PIDs of the tun2socks instance owned by URnetwork's tun2socks mode.
pub fn tun2socks_pids_exact() -> Vec<i32> {
    let setting = load_setting();
    if setting.route_mode.trim() != "tun2socks" {
        return Vec::new();
    }
    let tun = format!("tun://{}", setting.tun.trim());
    let proxy = format!("socks5://127.0.0.1:{}", load_ports().proxy_port);
    let mut pids = crate::common::process::pidof("tun2socks");
    crate::common::process::filter_live_pids(&mut pids);
    pids.into_iter()
        .filter(|pid| {
            let cmdline = crate::common::process::read_process_cmdline(*pid);
            let args: Vec<&str> = cmdline.split_whitespace().collect();
            let device = args.windows(2).find_map(|pair| (pair[0] == "--device").then_some(pair[1]));
            let actual_proxy = args.windows(2).find_map(|pair| (pair[0] == "--proxy").then_some(pair[1]));
            device == Some(tun.as_str()) && actual_proxy == Some(proxy.as_str())
        })
        .collect()
}

/// TUN claims of the tun2socks routing mode for cross-engine validation.
pub fn enabled_tun_claims() -> Vec<(String, String)> {
    let mut out = Vec::new();
    if !load_enabled() || !is_installed() {
        return out;
    }
    let setting = load_setting();
    if setting.route_mode.trim() != "tun2socks" {
        return out;
    }
    let tun = setting.tun.trim();
    if is_valid_ifname(tun) && !is_forbidden_tun_name(tun) {
        out.push(VPN_CORE.claim("main", tun));
    }
    out
}

/// CIDR claims of the tun2socks routing mode for cross-engine validation.
pub fn enabled_cidr_claims() -> Vec<(String, String)> {
    let mut out = Vec::new();
    if !load_enabled() || !is_installed() {
        return out;
    }
    let setting = load_setting();
    if setting.route_mode.trim() != "tun2socks" {
        return out;
    }
    if let Ok((_, cidr)) = VPN_CORE.generated_tun_addr_and_cidr(URNETWORK_NET_BASE, NETID_URNETWORK.0) {
        out.push(VPN_CORE.claim("main", cidr));
    }
    out
}

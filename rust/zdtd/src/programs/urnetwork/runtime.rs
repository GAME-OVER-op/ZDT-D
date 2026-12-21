use anyhow::{Context, Result};
use log::{info, warn};
use std::path::Path;

use crate::common::apps::count_valid_uid_pairs;
use crate::common::components::find_module_binary;
use crate::common::process::{filter_live_pids, pgrep_full_regex, ps_ef_pids_where};
use crate::iptables::{
    hotspot,
    iptables_port::{DpiTunnelOptions, ProtoChoice},
};
use crate::network::t2s::{apply_t2s_routing, spawn_t2s_proxy, T2sSpawnConfig};
use crate::platform::android::pkg_uid::{self, Mode as UidMode, Sha256Tracker};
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
    filter_live_pids(&mut pids);
    pids
}

pub fn provider_pids() -> Vec<i32> {
    let pattern = format!("^{}( |$)", PROVIDER_BIN);
    let mut pids = pgrep_full_regex(&pattern);
    if pids.is_empty() {
        pids = ps_ef_pids_where(|line| line.contains(PROVIDER_BIN));
    }
    filter_live_pids(&mut pids);
    pids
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

    // proxy-socks prints a location list and refuses to start when a requested
    // country/region/city is no longer known to the API. Clear stale selections
    // so the network picks an available exit instead of a headless prompt.
    let known_locations = crate::programs::urnetwork::locations::list_locations().unwrap_or_default();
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
    if ports.proxy_port == 0 || ports.t2s_port == 0 || ports.proxy_port == ports.t2s_port {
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
    let needs_t2s = resolved_total > 0 || hotspot_t2s;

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
    }
    let provider_status_port = if setting.share_enabled { ports.status_port() } else { None };
    if let Some(port) = provider_status_port {
        if port == ports.proxy_port || port == ports.t2s_port {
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
            web_port: None,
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
        "urnetwork: started apps={} proxy_port={} t2s={} share={}",
        resolved_total, ports.proxy_port, needs_t2s, setting.share_enabled
    );
    Ok(())
}

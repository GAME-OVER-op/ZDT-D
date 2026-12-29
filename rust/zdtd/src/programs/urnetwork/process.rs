use anyhow::{Result};
use log::info;
use std::path::Path;
use std::process::Command;

use crate::common::process::{LogMode, spawn_detached_logged};

use super::auth::state_dir;
use super::model::UrnetworkSetting;
use super::runtime::{provider_pids, proxy_socks_pids};

pub(super) fn spawn_proxy_socks(
    bin: &Path,
    port: u16,
    jwt: &str,
    country: &str,
    region: &str,
    city: &str,
    provider_id: &str,
    log_path: &Path,
) -> Result<u32> {
    // Never spawn a second instance over a live one: the new process would
    // lose the port bind race and provider state must stay single-instance.
    let existing = proxy_socks_pids();
    if !existing.is_empty() {
        info!("urnetwork: proxy-socks already running pid={}, keep it", existing[0]);
        return Ok(existing[0] as u32);
    }
    let mut cmd = Command::new(bin);
    cmd.env("JWT", jwt);
    cmd.arg("--addr").arg(format!("127.0.0.1:{}", port));
    // proxy-socks dials the bringyour api itself; on a blocked network its
    // bootstrap must leave through the same outbound the daemon uses. Only
    // socks5 is supported by the patched client strategy. A spawn probes
    // fresh: a memoized failure may only mean the outbound was not up yet.
    // The client jwt path is passed so a previous run's registration is
    // reused instead of minting a fresh client every start.
    cmd.env(
        "CLIENT_JWT_PATH",
        crate::programs::urnetwork::auth::state_dir().join("client_jwt"),
    );
    if let Some(outbound) = super::api_outbound::resolve_api_proxy_fresh() {
        let outbound = outbound.trim();
        if outbound.starts_with("socks5://") || outbound.starts_with("socks5h://") {
            info!("urnetwork: api bootstrap via {}", outbound);
            cmd.arg("--api-proxy").arg(outbound);
        }
    } else if !super::api_outbound::api_proxy_configured() {
        // No outbound configured: spawn as usual and let the patched client
        // reach the api directly or through the alt carriers.
    } else {
        // The outbound is configured but no candidate answered: on a blocked
        // network a spawn without --api-proxy is fatal for the process. Leave
        // the process absent; the watchdog retries until the outbound is up.
        info!("urnetwork: api_proxy configured but no working outbound yet -> waiting for it (watchdog will spawn)");
        return Ok(0);
    }
    if !country.trim().is_empty() {
        cmd.arg("--country").arg(country.trim());
    }
    if !region.trim().is_empty() {
        cmd.arg("--region").arg(region.trim());
    }
    if !city.trim().is_empty() {
        cmd.arg("--city").arg(city.trim());
    }
    if !provider_id.trim().is_empty() {
        cmd.arg("--provider-id").arg(provider_id.trim());
    }

    let child = spawn_detached_logged(
        &mut cmd,
        log_path,
        LogMode::Truncate,
        || format!("spawn {}", bin.display()),
    )?;
    let pid = child.id();
    info!("urnetwork: spawned proxy-socks port={} pid={}", port, pid);

    std::thread::sleep(std::time::Duration::from_millis(150));
    if !std::path::PathBuf::from("/proc").join(pid.to_string()).is_dir() {
        log::warn!("urnetwork: proxy-socks pid={} exited quickly; check log {}", pid, log_path.display());
    }
    Ok(pid)
}

pub(super) fn spawn_provider(
    bin: &Path,
    status_port: Option<u16>,
    setting: &UrnetworkSetting,
    log_path: &Path,
) -> Result<u32> {
    let existing = provider_pids();
    if !existing.is_empty() {
        info!("urnetwork: provider already running pid={}, keep it", existing[0]);
        return Ok(existing[0] as u32);
    }
    let state = state_dir();
    let mut cmd = Command::new(bin);
    cmd.env("HOME", &state)
        .env("URNETWORK_STATE_DIR", &state)
        .current_dir(&state)
        .arg("start");

    let memory = setting.max_memory.trim().to_ascii_lowercase();
    let memory_ok = !memory.is_empty()
        && memory.bytes().take_while(|b| b.is_ascii_digit()).count() > 0
        && memory.bytes().all(|b| b.is_ascii_digit() || matches!(b, b'b' | b'k' | b'i' | b'm' | b'g'));
    cmd.arg(format!("--max-memory={}", if memory_ok { memory.as_str() } else { "512mib" }));
    if setting.allow_client_registration {
        cmd.arg("--allow-client-registration");
    }
    if setting.no_port_mapping {
        cmd.env("URNETWORK_PORT_MAPPING", "0");
    }
    if let Some(port) = status_port {
        cmd.arg(format!("--port={port}"));
    }

    let child = spawn_detached_logged(
        &mut cmd,
        log_path,
        LogMode::Truncate,
        || format!("spawn {}", bin.display()),
    )?;
    let pid = child.id();
    info!("urnetwork: spawned provider pid={}", pid);

    std::thread::sleep(std::time::Duration::from_millis(150));
    if !std::path::PathBuf::from("/proc").join(pid.to_string()).is_dir() {
        log::warn!("urnetwork: provider pid={} exited quickly; check log {}", pid, log_path.display());
    }
    Ok(pid)
}

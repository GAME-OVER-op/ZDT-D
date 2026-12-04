use anyhow::{Context, Result};
use log::info;
use std::path::Path;
use std::process::Command;

use crate::common::process::{LogMode, spawn_detached_logged};

use super::auth::state_dir;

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
    let mut cmd = Command::new(bin);
    cmd.env("JWT", jwt);
    cmd.arg("--addr").arg(format!("127.0.0.1:{}", port));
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
    log_path: &Path,
) -> Result<u32> {
    let state = state_dir();
    let mut cmd = Command::new(bin);
    cmd.env("HOME", &state)
        .env("URNETWORK_STATE_DIR", &state)
        .current_dir(&state)
        .arg("start")
        .arg("--max-memory=512mib")
        .arg("--allow-client-registration");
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

use anyhow::{Context, Result};
use log::{info, warn};
use serde_json::Value;
use std::{
    collections::BTreeSet,
    fs,
    path::{Path, PathBuf},
};

use crate::{
    programs::registry::{self as program, ProgramId, PROGRAMS},
    programs::dnscrypt,
};
const API_PORT: u16 = 1006;

#[derive(Debug, Clone)]
struct PortEntry {
    program: &'static str,
    profile: String,
    port_path: PathBuf,
    port: u16,
    base: u16,
}

fn program_base(program: &str) -> Option<u16> {
    ProgramId::parse(program).and_then(|id| id.descriptor().adjustable_port_base)
}



fn read_json_value(p: &Path) -> Result<Value> {
    let txt = fs::read_to_string(p).map_err(|e| anyhow::anyhow!("read failed {}: {e}", p.display()))?;
    serde_json::from_str(&txt).map_err(|e| anyhow::anyhow!("bad JSON {}: {e}", p.display()))
}



fn collect_reserved_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();

    // Daemon API server.
    used.insert(API_PORT);

    // dnscrypt listen port (if parseable).
    if let Ok(Some(p)) = dnscrypt::active_listen_port() {
        if p != 0 {
            used.insert(p);
        }
    }

    // D2S listener declared by the active dnscrypt proxy entry.
    if let Ok(Some(p)) = dnscrypt::active_d2s_listen_port() {
        if p != 0 {
            used.insert(p);
        }
    }

    // operaproxy pipeline ports (t2s, byedpi, and the opera socks pool).
    let op = program::working_program_root(ProgramId::OperaProxy).join("port.json");
    if let Ok(v) = read_json_value(&op) {
        let t2s = v.get("t2s_port").and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok());
        let byedpi = v
            .get("byedpi_port")
            .and_then(|x| x.as_u64())
            .and_then(|x| u16::try_from(x).ok());
        let start = v
            .get("opera_start_port")
            .and_then(|x| x.as_u64())
            .and_then(|x| u16::try_from(x).ok());
        let max = v.get("max_services").and_then(|x| x.as_u64()).unwrap_or(1);

        if let Some(p) = t2s {
            if p != 0 {
                used.insert(p);
            }
        }
        if let Some(p) = byedpi {
            if p != 0 {
                used.insert(p);
            }
        }
        if let Some(start) = start {
            let max = max.min(16) as u16; // safety cap
            for i in 0..max {
                used.insert(start.saturating_add(i));
            }
        }
    }

    used
}

/// Collect all ports currently used by other programs/services.
///
/// This is intended for *conflict checks* by programs that manage their own ports
/// outside of the standard `*/port.json` profile layout (e.g. sing-box).
pub fn collect_used_ports_for_conflict_check() -> Result<BTreeSet<u16>> {
    collect_used_ports_for_conflict_check_excluding_programs(false, false, false, false, false, false, false, false)
}

pub fn collect_used_ports_for_conflict_check_excluding(
    exclude_singbox: bool,
    exclude_wireproxy: bool,
) -> Result<BTreeSet<u16>> {
    collect_used_ports_for_conflict_check_excluding_programs(exclude_singbox, exclude_wireproxy, false, false, false, false, false, false)
}

pub fn collect_used_ports_for_conflict_check_excluding_mihomo() -> Result<BTreeSet<u16>> {
    collect_used_ports_for_conflict_check_excluding_programs(false, false, false, false, true, false, false, false)
}

pub fn collect_used_ports_for_conflict_check_excluding_mieru() -> Result<BTreeSet<u16>> {
    collect_used_ports_for_conflict_check_excluding_programs(false, false, false, false, false, true, false, false)
}

pub fn collect_used_ports_for_conflict_check_excluding_hysteria2() -> Result<BTreeSet<u16>> {
    collect_used_ports_for_conflict_check_excluding_programs(false, false, false, false, false, false, true, false)
}

/// Same global conflict scan, but excludes only sing-box-lx's own profile ports.
/// The regular sing-box remains included so both cores can safely run together.
pub fn collect_used_ports_for_conflict_check_excluding_singbox_lx() -> Result<BTreeSet<u16>> {
    collect_used_ports_for_conflict_check_excluding_programs(false, false, false, false, false, false, false, true)
}

/// Conflict scan for URnetwork's own start: everything except URnetwork's ports.
pub fn collect_used_ports_for_conflict_check_excluding_urnetwork() -> Result<BTreeSet<u16>> {
    collect_used_ports_inner(false, false, false, false, false, false, false, false, true)
}

pub fn collect_used_ports_for_conflict_check_excluding_programs(
    exclude_singbox: bool,
    exclude_wireproxy: bool,
    exclude_tor: bool,
    exclude_myproxy: bool,
    exclude_mihomo: bool,
    exclude_mieru: bool,
    exclude_hysteria2: bool,
    exclude_singbox_lx: bool,
) -> Result<BTreeSet<u16>> {
    collect_used_ports_inner(
        exclude_singbox, exclude_wireproxy, exclude_tor, exclude_myproxy,
        exclude_mihomo, exclude_mieru, exclude_hysteria2, exclude_singbox_lx, false,
    )
}

fn collect_used_ports_inner(
    exclude_singbox: bool,
    exclude_wireproxy: bool,
    exclude_tor: bool,
    exclude_myproxy: bool,
    exclude_mihomo: bool,
    exclude_mieru: bool,
    exclude_hysteria2: bool,
    exclude_singbox_lx: bool,
    exclude_urnetwork: bool,
) -> Result<BTreeSet<u16>> {
    let mut used = collect_reserved_ports();

    // Add current ports from editable profile-based programs.
    for e in collect_adjustable_ports()? {
        if e.port != 0 {
            used.insert(e.port);
        }
    }
    if !exclude_singbox {
        used.extend(collect_defined_singbox_ports());
    }
    if !exclude_singbox_lx {
        used.extend(collect_defined_singbox_lx_ports());
    }
    if !exclude_wireproxy {
        used.extend(collect_defined_wireproxy_ports());
    }
    if !exclude_hysteria2 {
        used.extend(collect_defined_hysteria2_ports());
    }
    if !exclude_tor {
        used.extend(collect_defined_tor_ports());
    }
    if !exclude_myproxy {
        used.extend(collect_defined_myproxy_ports());
    }
    used.extend(collect_defined_myprogram_ports());
    if !exclude_mihomo {
        used.extend(collect_defined_mihomo_ports());
    }
    if !exclude_mieru {
        used.extend(collect_defined_mieru_ports());
    }
    used.extend(collect_defined_tgwsproxy_ports());
    if !exclude_urnetwork {
        used.extend(collect_defined_urnetwork_ports());
    }
    Ok(used)
}

fn collect_adjustable_ports() -> Result<Vec<PortEntry>> {
    let mut out = Vec::new();

    for descriptor in PROGRAMS.iter().filter(|descriptor| descriptor.adjustable_port_base.is_some()) {
        let program = descriptor.canonical_id;
        let base = descriptor.adjustable_port_base.expect("filtered adjustable port base");
        let root = program::working_program_root(descriptor.id);
        if let Ok(rd) = fs::read_dir(&root) {
            for ent in rd.flatten() {
                let path = ent.path();
                if !path.is_dir() {
                    continue;
                }
                let profile = match path.file_name().and_then(|s| s.to_str()) {
                    Some(s) => s.to_string(),
                    None => continue,
                };
                let port_path = path.join("port.json");
                if !port_path.is_file() {
                    continue;
                }
                let v = match read_json_value(&port_path) {
                    Ok(v) => v,
                    Err(_) => continue,
                };
                let port = v
                    .get("port")
                    .and_then(|x| x.as_u64())
                    .and_then(|x| u16::try_from(x).ok())
                    .unwrap_or(0);

                out.push(PortEntry {
                    program,
                    profile,
                    port_path,
                    port,
                    base,
                });
            }
        }
    }

    out.sort_by(|a, b| (a.program, &a.profile).cmp(&(b.program, &b.profile)));
    Ok(out)
}



fn singbox_mode_is_vpn(mode: &str) -> bool {
    matches!(
        mode.trim().to_ascii_lowercase().as_str(),
        "vpn" | "tun2socks" | "t2s-vpn" | "t2s_vpn"
    )
}

fn collect_defined_singbox_ports_from(id: ProgramId) -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    let root = program::working_program_root(id).join("profile");
    if let Ok(rd) = fs::read_dir(&root) {
        for ent in rd.flatten() {
            let profile_dir = ent.path();
            if !profile_dir.is_dir() {
                continue;
            }
            if profile_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) {
                continue;
            }
            let setting_path = profile_dir.join("setting.json");
            if let Ok(v) = read_json_value(&setting_path) {
                let mode = v.get("mode").and_then(|x| x.as_str()).unwrap_or("t2s").trim().to_ascii_lowercase();
                if !singbox_mode_is_vpn(&mode) {
                    for key in ["t2s_port", "t2s_web_port"] {
                        if let Some(port) = v.get(key).and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                            if port != 0 {
                                used.insert(port);
                            }
                        }
                    }
                }
            }

            let server_root = profile_dir.join("server");
            if let Ok(server_rd) = fs::read_dir(&server_root) {
                for server_ent in server_rd.flatten() {
                    let server_dir = server_ent.path();
                    if !server_dir.is_dir() {
                        continue;
                    }
                    if server_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) {
                        continue;
                    }
                    let setting_path = server_dir.join("setting.json");
                    if let Ok(v) = read_json_value(&setting_path) {
                        if let Some(port) = v.get("port").and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                            if port != 0 {
                                used.insert(port);
                            }
                        }
                    }
                }
            }
        }
    }
    used
}


fn collect_defined_singbox_ports() -> BTreeSet<u16> {
    collect_defined_singbox_ports_from(ProgramId::SingBox)
}

fn collect_defined_singbox_lx_ports() -> BTreeSet<u16> {
    collect_defined_singbox_ports_from(ProgramId::SingBoxLx)
}



fn collect_defined_hysteria2_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    let root = program::working_program_root(ProgramId::Hysteria2).join("profile");
    if let Ok(rd) = fs::read_dir(&root) {
        for ent in rd.flatten() {
            let profile_dir = ent.path();
            if !profile_dir.is_dir() { continue; }
            if profile_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) { continue; }
            let setting_path = profile_dir.join("setting.json");
            if let Ok(v) = read_json_value(&setting_path) {
                let mode = v.get("mode").and_then(|x| x.as_str()).unwrap_or("t2s").trim().to_ascii_lowercase();
                if !singbox_mode_is_vpn(&mode) {
                    for key in ["t2s_port", "t2s_web_port"] {
                        if let Some(port) = v.get(key).and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                            if port != 0 { used.insert(port); }
                        }
                    }
                }
            }
            let server_root = profile_dir.join("server");
            if let Ok(server_rd) = fs::read_dir(&server_root) {
                for server_ent in server_rd.flatten() {
                    let server_dir = server_ent.path();
                    if !server_dir.is_dir() { continue; }
                    if server_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) { continue; }
                    let setting_path = server_dir.join("setting.json");
                    if let Ok(v) = read_json_value(&setting_path) {
                        if let Some(port) = v.get("socks5_port").and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                            if port != 0 { used.insert(port); }
                        }
                    }
                }
            }
        }
    }
    used
}

fn collect_defined_tor_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    let root = program::working_program_root(ProgramId::Tor);
    let setting_path = root.join("setting.json");
    if let Ok(v) = read_json_value(&setting_path) {
        for key in ["t2s_port", "t2s_web_port"] {
            if let Some(port) = v.get(key).and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                if port != 0 {
                    used.insert(port);
                }
            }
        }
    }
    let torrc_path = root.join("torrc");
    if let Ok(raw) = fs::read_to_string(&torrc_path) {
        if let Ok(port) = crate::programs::tor::parse_socks_port_from_str(&raw) {
            if port != 0 {
                used.insert(port);
            }
        }
    }
    used
}

fn next_free_port(mut start: u16, base: u16, used: &BTreeSet<u16>) -> Result<u16> {
    // Keep within u16 range.
    if start == 0 {
        start = base;
    }
    if start < base {
        start = base;
    }

    let mut p = start as u32;
    while p <= u16::MAX as u32 {
        let pu = p as u16;
        if !used.contains(&pu) {
            return Ok(pu);
        }
        p += 1;
    }

    anyhow::bail!("no free port available starting from {start}");
}

/// Ensure that *all* ports/queue numbers used by editable profile-based programs are unique
/// and do not collide with fixed ports (dnscrypt, operaproxy, daemon API).
///
/// We only rewrite ports for: nfqws, nfqws2, byedpi, dpitunnel.
///
/// If a collision is found, we bump the conflicting entry to the next free number.
pub fn normalize_ports() -> Result<()> {
    let reserved = collect_reserved_ports();
    let mut used = reserved.clone();
    used.extend(collect_defined_singbox_ports());
    used.extend(collect_defined_singbox_lx_ports());
    used.extend(collect_defined_hysteria2_ports());
    used.extend(collect_defined_wireproxy_ports());
    used.extend(collect_defined_tor_ports());
    used.extend(collect_defined_myproxy_ports());
    used.extend(collect_defined_myprogram_ports());
    used.extend(collect_defined_mihomo_ports());
    used.extend(collect_defined_mieru_ports());

    used.extend(collect_defined_tgwsproxy_ports());
    used.extend(collect_defined_urnetwork_ports());

    let entries = collect_adjustable_ports().context("collect adjustable ports")?;
    let mut changed = 0usize;

    for e in entries {
        // Treat port=0 as "uninitialized".
        let mut desired = if e.port == 0 { e.base } else { e.port };

        if used.contains(&desired) {
            // Collision: move forward (prefer minimal change).
            let start = desired.saturating_add(1);
            let new_port = next_free_port(start, e.base, &used)?;

            // Rewrite port.json preserving other fields.
            let mut v = match read_json_value(&e.port_path) {
                Ok(v) => v,
                Err(_) => serde_json::json!({"port": e.port}),
            };
            if let Value::Object(ref mut map) = v {
                map.insert("port".to_string(), Value::Number(serde_json::Number::from(new_port as u64)));
            } else {
                // If port.json isn't an object, replace with minimal schema.
                v = serde_json::json!({"port": new_port});
            }

            crate::common::fs::write_json_pretty_best_effort(&e.port_path, &v)
                .with_context(|| format!("write {}", e.port_path.display()))?;

            warn!(
                "port collision: {}:{} {} -> {}",
                e.program, e.profile, desired, new_port
            );
            desired = new_port;
            changed += 1;
        }

        used.insert(desired);
    }

    if changed > 0 {
        info!("normalized ports: {changed} change(s)");
    }

    Ok(())
}

/// Allocate a port for a *new* profile (best-effort).
///
/// We try to pick the next port based on existing ports in the same program,
/// then resolve collisions globally via `normalize_ports()`.
pub fn suggest_port_for_new_profile(program: &str) -> Result<u16> {
    let base = program_base(program).context("unknown program")?;

    // Build a global used-set: fixed/reserved ports + all existing adjustable profile ports.
    let mut used = collect_reserved_ports();

    used.extend(collect_defined_singbox_ports());
    used.extend(collect_defined_singbox_lx_ports());
    used.extend(collect_defined_hysteria2_ports());
    used.extend(collect_defined_wireproxy_ports());
    used.extend(collect_defined_tor_ports());
    used.extend(collect_defined_myproxy_ports());
    used.extend(collect_defined_myprogram_ports());
    used.extend(collect_defined_mihomo_ports());
    used.extend(collect_defined_mieru_ports());

    used.extend(collect_defined_tgwsproxy_ports());
    used.extend(collect_defined_urnetwork_ports());

    let entries = collect_adjustable_ports().unwrap_or_default();
    let mut max_self: Option<u16> = None;

    for e in entries {
        let port = if e.port == 0 { e.base } else { e.port };
        used.insert(port);
        if e.program == program {
            max_self = Some(max_self.map(|m| m.max(port)).unwrap_or(port));
        }
    }

    // Default start is next-after-max within the same program, otherwise base.
    let start = match max_self {
        Some(p) => p.saturating_add(1),
        None => base,
    };

    next_free_port(start, base, &used)
}



fn collect_defined_myproxy_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    let root = program::working_program_root(ProgramId::MyProxy).join("profile");
    if let Ok(rd) = fs::read_dir(&root) {
        for ent in rd.flatten() {
            let profile_dir = ent.path();
            if !profile_dir.is_dir() { continue; }
            if profile_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) { continue; }
            let setting_path = profile_dir.join("setting.json");
            if let Ok(v) = read_json_value(&setting_path) {
                for key in ["t2s_port", "t2s_web_port"] {
                    if let Some(port) = v.get(key).and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                        if port != 0 { used.insert(port); }
                    }
                }
            }
        }
    }
    used
}

fn collect_defined_myprogram_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    let root = program::working_program_root(ProgramId::MyProgram).join("profile");
    if let Ok(rd) = fs::read_dir(&root) {
        for ent in rd.flatten() {
            let profile_dir = ent.path();
            if !profile_dir.is_dir() { continue; }
            if profile_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) { continue; }
            let setting_path = profile_dir.join("setting.json");
            if let Ok(v) = read_json_value(&setting_path) {
                let apps_mode = v.get("apps_mode").and_then(|x| x.as_bool()).unwrap_or(false);
                if apps_mode {
                    for key in ["t2s_port", "t2s_web_port"] {
                        if let Some(port) = v.get(key).and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                            if port != 0 { used.insert(port); }
                        }
                    }
                    let t2s_ports_path = profile_dir.join("t2s_ports.txt");
                    if let Ok(raw) = fs::read_to_string(&t2s_ports_path) {
                        if let Ok(ports) = crate::programs::myprogram::parse_port_list_str(&raw) { used.extend(ports); }
                    }
                }
                let protect_ports_path = profile_dir.join("protect_ports.txt");
                if let Ok(raw) = fs::read_to_string(&protect_ports_path) {
                    if let Ok(ports) = crate::programs::myprogram::parse_port_list_str(&raw) { used.extend(ports); }
                }
            }
        }
    }
    used
}

fn collect_defined_mihomo_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    let root = program::working_program_root(ProgramId::Mihomo).join("profile");
    if let Ok(rd) = fs::read_dir(&root) {
        for ent in rd.flatten() {
            let profile_dir = ent.path();
            if !profile_dir.is_dir() { continue; }
            if profile_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) { continue; }
            let setting_path = profile_dir.join("setting.json");
            if let Ok(v) = read_json_value(&setting_path) {
                for key in ["mixed_port"] {
                    if let Some(port) = v.get(key).and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                        if port != 0 { used.insert(port); }
                    }
                }
            }
            collect_mihomo_yaml_ports_from_dir(&profile_dir, &mut used);
        }
    }
    used
}

fn collect_defined_mieru_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    let root = program::working_program_root(ProgramId::Mieru).join("profile");
    if let Ok(rd) = fs::read_dir(&root) {
        for ent in rd.flatten() {
            let profile_dir = ent.path();
            if !profile_dir.is_dir() { continue; }
            if profile_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) { continue; }
            let setting_path = profile_dir.join("setting.json");
            if let Ok(v) = read_json_value(&setting_path) {
                for key in ["socks5_port", "rpc_port"] {
                    if let Some(port) = v.get(key).and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                        if port != 0 { used.insert(port); }
                    }
                }
            }
        }
    }
    used
}

fn collect_defined_urnetwork_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    if !crate::programs::urnetwork::is_installed() {
        return used;
    }
    let ports = crate::programs::urnetwork::load_ports();
    for p in [ports.proxy_port, ports.t2s_port, ports.t2s_web_port] {
        if p > 0 {
            used.insert(p);
        }
    }
    if let Some(port) = crate::programs::urnetwork::protected_status_port()
        .or_else(|| crate::programs::urnetwork::load_setting().share_enabled.then(|| ports.status_port()).flatten())
    {
        used.insert(port);
    }
    used
}

fn collect_defined_tgwsproxy_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    if !crate::programs::tgwsproxy::is_installed() {
        return used;
    }
    if let Ok(setting) = crate::programs::tgwsproxy::read_setting() {
        if setting.port > 0 {
            used.insert(setting.port);
        }
    }
    used
}

fn collect_mihomo_yaml_ports_from_dir(profile_dir: &Path, used: &mut BTreeSet<u16>) {
    for name in ["config.yaml", "config.runtime.yaml"] {
        let path = profile_dir.join(name);
        if let Ok(raw) = fs::read_to_string(&path) {
            if let Some(port) = crate::common::config::mihomo::external_controller_port(&raw) {
                used.insert(port);
            }
        }
    }
}






fn collect_defined_wireproxy_ports() -> BTreeSet<u16> {
    let mut used = BTreeSet::new();
    let root = program::working_program_root(ProgramId::WireProxy).join("profile");
    if let Ok(rd) = fs::read_dir(&root) {
        for ent in rd.flatten() {
            let profile_dir = ent.path();
            if !profile_dir.is_dir() {
                continue;
            }
            if profile_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) {
                continue;
            }
            let setting_path = profile_dir.join("setting.json");
            if let Ok(v) = read_json_value(&setting_path) {
                for key in ["t2s_port", "t2s_web_port"] {
                    if let Some(port) = v.get(key).and_then(|x| x.as_u64()).and_then(|x| u16::try_from(x).ok()) {
                        if port != 0 {
                            used.insert(port);
                        }
                    }
                }
            }

            let server_root = profile_dir.join("server");
            if let Ok(server_rd) = fs::read_dir(&server_root) {
                for server_ent in server_rd.flatten() {
                    let server_dir = server_ent.path();
                    if !server_dir.is_dir() {
                        continue;
                    }
                    if server_dir.file_name().and_then(|s| s.to_str()).map(|s| s.starts_with('.')).unwrap_or(false) {
                        continue;
                    }
                    let config_path = server_dir.join("config.conf");
                    let Ok(raw) = fs::read_to_string(&config_path) else { continue; };
                    if let Ok(addr) = crate::programs::wireproxy::parse_socks5_bind_address_str(&raw) {
                        if addr.port != 0 {
                            used.insert(addr.port);
                        }
                    }
                }
            }
        }
    }
    used
}

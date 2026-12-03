use anyhow::{Context, Result};
use crate::common::apps::{count_valid_uid_pairs};
use crate::common::components::{find_module_binary};
use crate::common::fs::{ensure_parent_dir};
use crate::network::t2s::{T2sProfileRouting, launch_profile_t2s, profile_scope, T2sSpawnConfig, T2sUpstream};
use crate::common::fs::truncate_file;
pub use crate::common::profile::{ActiveProfiles, ProfileState};
use log::{info, warn};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::{
    collections::BTreeSet,
    fs,
    path::{Path, PathBuf},
};

use crate::platform::android::pkg_uid::{self, Mode as UidMode, Sha256Tracker};
use crate::iptables::iptables_port::ProtoChoice;
use crate::settings;

const MODULE_DIR: &str = "/data/adb/modules/ZDT-D";
const WORKING_DIR: &str = "/data/adb/modules/ZDT-D/working_folder";
const MYPROXY_ROOT: &str = "/data/adb/modules/ZDT-D/working_folder/myproxy";
const MYPROXY_PROFILE_ROOT: &str = "/data/adb/modules/ZDT-D/working_folder/myproxy/profile";
const ACTIVE_JSON: &str = "/data/adb/modules/ZDT-D/working_folder/myproxy/active.json";
const SHA_FLAG_FILE: &str = settings::SHARED_SHA_FLAG_FILE;

#[derive(Debug, Clone, Deserialize, Serialize)]
pub struct ProfileSetting {
    #[serde(default = "default_t2s_port")]
    pub t2s_port: u16,
    #[serde(default = "default_t2s_web_port")]
    pub t2s_web_port: u16,
}

impl Default for ProfileSetting {
    fn default() -> Self {
        Self { t2s_port: default_t2s_port(), t2s_web_port: default_t2s_web_port() }
    }
}

#[derive(Debug, Clone, Deserialize, Serialize, Default)]
pub struct WrappedSocksConfig {
    #[serde(default)]
    pub host: String,
    #[serde(default)]
    pub port: u16,
    #[serde(default)]
    pub user: String,
    #[serde(default)]
    pub pass: String,
}

impl WrappedSocksConfig {
    pub fn enabled(&self) -> bool {
        !self.host.trim().is_empty() && self.port != 0
    }
}

#[derive(Debug, Clone, Deserialize, Serialize)]
pub struct ProxyConfig {
    #[serde(default)]
    pub host: String,
    /// Upstream proxy port definition.
    ///
    /// Backward compatible formats accepted by the API/runtime:
    /// - number: 1080
    /// - string: "1080" or "1080,1081,1082"
    /// - array: [1080, 1081, 1082]
    #[serde(default = "default_proxy_port_value")]
    pub port: Value,
    /// Optional explicit multi-port list. If non-empty, it has priority over `port`.
    #[serde(default)]
    pub ports: Vec<u16>,
    /// Backend selection mode for t2s upstream proxy servers.
    ///
    /// - balance: old round-robin behaviour between alive backends.
    /// - priority: use priority groups, falling back to the next group and then direct.
    #[serde(default = "default_backend_mode")]
    pub backend_mode: String,
    /// Optional priority groups for backend_mode=priority.
    ///
    /// Format: "1145,1146;1147".
    /// If empty in priority mode, t2s builds priorities from --socks-port order.
    #[serde(default)]
    pub backend_priority: String,
    /// Enable t2s priority speed-aware soft fallback.
    ///
    /// When true and backend_mode=priority, myproxy passes --priority-speed-aware to t2s.
    /// Missing/false keeps the old strict priority behaviour.
    #[serde(default)]
    pub priority_speed_aware: bool,
    #[serde(default)]
    pub user: String,
    #[serde(default)]
    pub pass: String,
    /// Upstream proxy protocol passed to t2s (socks5/socks4/http/h2/h3).
    ///
    /// Legacy aliases are accepted and normalized by `normalize_defaults`:
    /// socks -> socks5, socks4a -> socks4, http-connect -> http,
    /// http2/h2c -> h2, http3/quic -> h3.
    #[serde(default = "default_proxy_protocol")]
    pub proxy_protocol: String,
    /// Proxy certificate name. A nonempty name enables TLS for HTTP/1.1 and H2;
    /// H3 always uses TLS and defaults to verification against the proxy IP.
    #[serde(default)]
    pub tls_server_name: String,
    #[serde(default)]
    pub wrapped_socks: WrappedSocksConfig,
    /// Transparent routing protocol selection for the TPROXY path (myproxy only).
    ///
    /// Only affects routing when global TPROXY is enabled and supported:
    /// - "tcp_udp" (default): TPROXY covers TCP and UDP.
    /// - "tcp": TPROXY covers TCP only.
    /// When TPROXY is unavailable the DNAT fallback is always TCP and this value
    /// is ignored. Applied on service stop/start only.
    #[serde(default)]
    pub proto_mode: String,
}

impl Default for ProxyConfig {
    fn default() -> Self {
        Self {
            host: "127.0.0.1".to_string(),
            port: default_proxy_port_value(),
            ports: Vec::new(),
            backend_mode: default_backend_mode(),
            backend_priority: String::new(),
            priority_speed_aware: false,
            user: String::new(),
            pass: String::new(),
            proxy_protocol: default_proxy_protocol(),
            tls_server_name: String::new(),
            wrapped_socks: WrappedSocksConfig::default(),
            proto_mode: "tcp_udp".to_string(),
        }
    }
}

fn default_proxy_port_value() -> Value { Value::from(1080u16) }
fn default_backend_mode() -> String { "balance".to_string() }
fn default_proxy_protocol() -> String { "socks5".to_string() }

/// Map legacy upstream protocol names to the canonical t2s values.
/// Unknown values are returned lowercased so `validate_proxy_config` can reject them.
pub(crate) fn normalize_proxy_protocol(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "" | "socks" | "socks5" => "socks5".to_string(),
        "socks4" | "socks4a" => "socks4".to_string(),
        "http" | "http1" | "connect" | "http-connect" | "http_connect" => "http".to_string(),
        "h2" | "http2" | "h2c" | "http2_connect" => "h2".to_string(),
        "h3" | "http3" | "quic" | "http3_connect" => "h3".to_string(),
        other => other.to_string(),
    }
}

impl ProxyConfig {
    fn t2s_upstream(&self) -> Result<Option<T2sUpstream<'_>>> {
        let tls_name = self.tls_server_name.as_str();
        Ok(match normalize_proxy_protocol(&self.proxy_protocol).as_str() {
            "socks5" => None,
            "socks4" => Some(T2sUpstream::Socks4),
            "http" => Some(T2sUpstream::Http1 { tls_name }),
            "h2" => Some(T2sUpstream::Http2 { tls_name }),
            "h3" => Some(T2sUpstream::Http3 { tls_name }),
            _ => anyhow::bail!("invalid proxy_protocol: expected socks5, socks4, http, h2 or h3"),
        })
    }

    pub fn effective_ports(&self) -> Result<Vec<u16>> {
        let mut out = Vec::<u16>::new();
        if !self.ports.is_empty() {
            out.extend(self.ports.iter().copied());
        } else {
            collect_ports_from_value(&self.port, &mut out)?;
        }
        normalize_ports(out)
    }

    pub fn effective_ports_csv(&self) -> Result<String> {
        Ok(self.effective_ports()?.iter().map(|p| p.to_string()).collect::<Vec<_>>().join(","))
    }

    pub fn effective_backend_mode(&self) -> Result<&'static str> {
        match self.backend_mode.trim().to_ascii_lowercase().as_str() {
            "" | "balance" => Ok("balance"),
            "priority" => Ok("priority"),
            other => anyhow::bail!("invalid backend_mode: {other}; expected balance or priority"),
        }
    }

    pub fn backend_priority_trimmed(&self) -> &str {
        self.backend_priority.trim()
    }

    pub fn is_priority_direct_only(&self) -> Result<bool> {
        Ok(self.effective_backend_mode()? == "priority" && self.effective_ports()? == vec![0])
    }

    /// Normalize fields that may be absent from older/minimal proxy.json files.
    pub fn normalize_defaults(&mut self) -> Result<()> {
        self.proto_mode = match self.proto_mode.trim().to_ascii_lowercase().as_str() {
            "" | "tcp_udp" => "tcp_udp".to_string(),
            "tcp" => "tcp".to_string(),
            other => anyhow::bail!("invalid proto_mode: {other}; expected tcp or tcp_udp"),
        };
        self.proxy_protocol = normalize_proxy_protocol(&self.proxy_protocol);
        self.tls_server_name = self.tls_server_name.trim().to_string();
        Ok(())
    }

    /// TPROXY protocol coverage for this profile: "tcp" -> TCP only, anything
    /// else (default "tcp_udp") -> TCP + UDP. Only consulted on the TPROXY path.
    pub fn proto_choice(&self) -> ProtoChoice {
        match self.proto_mode.trim().to_ascii_lowercase().as_str() {
            "tcp" => ProtoChoice::Tcp,
            _ => ProtoChoice::TcpUdp,
        }
    }
}

pub fn normalize_proxy_config_defaults(mut proxy: ProxyConfig) -> Result<ProxyConfig> {
    proxy.normalize_defaults()?;
    Ok(proxy)
}

fn collect_ports_from_value(v: &Value, out: &mut Vec<u16>) -> Result<()> {
    match v {
        Value::Number(n) => {
            let Some(raw) = n.as_u64() else { anyhow::bail!("proxy port must be a valid number"); };
            let port = u16::try_from(raw).map_err(|_| anyhow::anyhow!("proxy port out of range: {raw}"))?;
            out.push(port);
        }
        Value::String(s) => {
            for part in s.split(',') {
                let part = part.trim();
                if part.is_empty() { continue; }
                let raw: u16 = part.parse().map_err(|_| anyhow::anyhow!("invalid proxy port: {part}"))?;
                out.push(raw);
            }
        }
        Value::Array(items) => {
            for item in items {
                collect_ports_from_value(item, out)?;
            }
        }
        Value::Null => {}
        _ => anyhow::bail!("proxy port must be a number, comma-separated string, or array"),
    }
    Ok(())
}

fn normalize_ports(ports: Vec<u16>) -> Result<Vec<u16>> {
    let mut seen = BTreeSet::<u16>::new();
    let mut out = Vec::<u16>::new();
    let mut zero_count = 0usize;
    for port in ports {
        if port == 0 {
            zero_count += 1;
            if zero_count > 1 {
                anyhow::bail!("proxy port 0 may appear only once");
            }
        }
        if seen.insert(port) {
            out.push(port);
        }
    }
    if out.is_empty() { anyhow::bail!("proxy port is required"); }
    Ok(out)
}

#[derive(Debug, Clone)]
struct ProfilePlan {
    name: String,
    setting: ProfileSetting,
    proxy: ProxyConfig,
    uid_out: PathBuf,
    uid_count: usize,
    t2s_log: PathBuf,
}

fn default_t2s_port() -> u16 { 12348 }
fn default_t2s_web_port() -> u16 { 8004 }

pub fn start_if_enabled() -> Result<()> {
    crate::common::fs::create_dir_all_context_str(MODULE_DIR)?;
    crate::common::fs::create_dir_all_context_str(WORKING_DIR)?;
    fs::create_dir_all(MYPROXY_ROOT).ok();
    fs::create_dir_all(MYPROXY_PROFILE_ROOT).ok();

    let active_path = Path::new(ACTIVE_JSON);
    let active: ActiveProfiles = match read_json(active_path) {
        Ok(v) => v,
        Err(e) => {
            warn!("myproxy: failed to read active.json (skip): {e:#}");
            return Ok(());
        }
    };

    let enabled_names: Vec<String> = active
        .profiles
        .iter()
        .filter(|(_, st)| st.enabled)
        .map(|(name, _)| name.clone())
        .collect();

    if enabled_names.is_empty() {
        info!("myproxy: no enabled profiles in active.json");
        return Ok(());
    }

    let external_used = crate::programs::ports::collect_used_ports_for_conflict_check_excluding_programs(false, false, false, true, false, false, false, false)
        .unwrap_or_else(|_| BTreeSet::new());
    let mut own_used = BTreeSet::<u16>::new();
    let mut plans = Vec::<ProfilePlan>::new();

    for name in enabled_names {
        match build_profile_plan(&name, &external_used, &own_used) {
            Ok(Some(plan)) => {
                own_used.insert(plan.setting.t2s_port);
                own_used.insert(plan.setting.t2s_web_port);
                plans.push(plan);
            }
            Ok(None) => {}
            Err(e) => warn!("myproxy: profile '{}' skip: {e:#}", name),
        }
    }

    if plans.is_empty() {
        warn!("myproxy: no runnable profiles after validation");
        return Ok(());
    }

    let t2s_bin = find_module_binary("t2s")?;
    crate::logging::user_info("myproxy: proxy profiles");

    for plan in &plans {
        truncate_file(&plan.t2s_log)?;
        let t2s_socks_ports_csv = plan.proxy.effective_ports_csv()?;
        let t2s_backend_mode = plan.proxy.effective_backend_mode()?;
        let t2s_backend_priority = plan.proxy.backend_priority_trimmed();
        let scope = profile_scope("myproxy", &plan.name);
        launch_profile_t2s(
            T2sSpawnConfig {
                bin: &t2s_bin,
                listen_addr: "127.0.0.1",
                listen_port: plan.setting.t2s_port,
                socks_host: plan.proxy.host.trim(),
                socks_ports_csv: &t2s_socks_ports_csv,
                web_port: Some(plan.setting.t2s_web_port),
                program: "myproxy",
                profile: &plan.name,
                scope: &scope,
                log_path: &plan.t2s_log,
                backend_mode: Some(t2s_backend_mode),
                backend_priority: if t2s_backend_mode == "priority" && !t2s_backend_priority.is_empty() { Some(t2s_backend_priority) } else { None },
                priority_speed_aware: t2s_backend_mode == "priority" && plan.proxy.priority_speed_aware,
                socks_user: Some(plan.proxy.user.as_str()),
                socks_pass: Some(plan.proxy.pass.as_str()),
                upstream: plan.proxy.t2s_upstream()?,
                wrapped_socks_host: if plan.proxy.wrapped_socks.enabled() { Some(plan.proxy.wrapped_socks.host.as_str()) } else { None },
                wrapped_socks_port: if plan.proxy.wrapped_socks.enabled() { Some(plan.proxy.wrapped_socks.port) } else { None },
                wrapped_socks_user: Some(plan.proxy.wrapped_socks.user.as_str()),
                wrapped_socks_pass: Some(plan.proxy.wrapped_socks.pass.as_str()),
                ..Default::default()
            },
            T2sProfileRouting::exact(&plan.uid_out, plan.proxy.proto_choice()),
            None,
        )?;

        info!(
            "myproxy: profile={} apps={} t2s_port={} t2s_web_port={} upstream={}:{} auth={} ",
            plan.name,
            plan.uid_count,
            plan.setting.t2s_port,
            plan.setting.t2s_web_port,
            plan.proxy.host,
            plan.proxy.effective_ports_csv().unwrap_or_else(|_| "?".to_string()),
            (!plan.proxy.user.is_empty() || !plan.proxy.pass.is_empty())
        );
    }

    Ok(())
}

fn build_profile_plan(profile: &str, external_used: &BTreeSet<u16>, own_used: &BTreeSet<u16>) -> Result<Option<ProfilePlan>> {
    ensure_valid_profile_name(profile)?;
    let profile_dir = profile_root(profile);
    if !profile_dir.is_dir() {
        anyhow::bail!("profile directory missing: {}", profile_dir.display());
    }

    let setting_path = profile_dir.join("setting.json");
    let setting: ProfileSetting = read_json(&setting_path)
        .with_context(|| format!("read {}", setting_path.display()))?;

    let proxy_path = profile_dir.join("proxy.json");
    let proxy: ProxyConfig = read_json(&proxy_path)
        .with_context(|| format!("read {}", proxy_path.display()))?;
    let proxy = normalize_proxy_config_defaults(proxy)?;

    let tracker = Sha256Tracker::new(SHA_FLAG_FILE);
    let uid_in = profile_dir.join("app/uid/user_program");
    let uid_out = profile_dir.join("app/out/user_program");
    crate::common::fs::ensure_empty_file_write_context(&uid_in)?;
    ensure_parent_dir(&uid_out)?;
    let _ = pkg_uid::unified_processing(UidMode::Default, &tracker, &uid_out, &uid_in)
        .with_context(|| format!("pkg_uid processing profile={profile}"))?;
    let resolved = count_valid_uid_pairs(&uid_out).unwrap_or(0);
    let has_launch_marker = crate::common::apps::file_has_launch_marker(&uid_in).unwrap_or(false);
    if resolved == 0 && !has_launch_marker {
        warn!("myproxy: profile '{}' has no resolved apps", profile);
        return Ok(None);
    }
    if resolved == 0 && has_launch_marker {
        info!("myproxy: profile '{}' uses launch marker; starting without routing app UIDs", profile);
    }

    validate_profile_setting(profile, &setting, &proxy, external_used, own_used)?;
    let t2s_log = profile_t2s_log_path(profile);
    ensure_parent_dir(&t2s_log)?;

    Ok(Some(ProfilePlan { name: profile.to_string(), setting, proxy, uid_out, uid_count: resolved, t2s_log }))
}

fn validate_profile_setting(
    profile: &str,
    setting: &ProfileSetting,
    proxy: &ProxyConfig,
    external_used: &BTreeSet<u16>,
    own_used: &BTreeSet<u16>,
) -> Result<()> {
    if setting.t2s_port == 0 || setting.t2s_web_port == 0 || setting.t2s_port == setting.t2s_web_port {
        anyhow::bail!("invalid profile ports");
    }
    validate_proxy_config(proxy)?;
    let upstream_ports = proxy.effective_ports()?;
    if upstream_ports.iter().any(|p| *p == setting.t2s_port || *p == setting.t2s_web_port) {
        anyhow::bail!("t2s ports must not match upstream port");
    }
    for port in [setting.t2s_port, setting.t2s_web_port] {
        if external_used.contains(&port) || own_used.contains(&port) {
            anyhow::bail!("port conflict detected: {}", port);
        }
    }
    let uid_out = profile_root(profile).join("app/out/user_program");
    if !uid_out.is_file() {
        anyhow::bail!("uid out file missing: {}", uid_out.display());
    }
    Ok(())
}

pub fn validate_proxy_config(proxy: &ProxyConfig) -> Result<()> {
    let ports = proxy.effective_ports()?;
    let backend_mode = proxy.effective_backend_mode()?;
    validate_priority_zero_marker(&ports, backend_mode)?;
    let direct_only = backend_mode == "priority" && ports == vec![0];
    if proxy.host.trim().is_empty() && !direct_only {
        anyhow::bail!("proxy host is required");
    }
    let real_ports: Vec<u16> = ports.iter().copied().filter(|p| *p != 0).collect();
    validate_backend_priority(proxy.backend_priority_trimmed(), backend_mode, &real_ports)?;
    if proxy.priority_speed_aware && (backend_mode != "priority" || direct_only) {
        anyhow::bail!("priority_speed_aware can be used only when backend_mode is priority with proxy backends");
    }
    let protocol = normalize_proxy_protocol(&proxy.proxy_protocol);
    let http = matches!(protocol.as_str(), "http" | "h2" | "h3");
    if !http && !matches!(protocol.as_str(), "socks5" | "socks4") {
        anyhow::bail!("invalid proxy_protocol: expected socks5, socks4, http, h2 or h3");
    }
    let user_empty = proxy.user.trim().is_empty();
    let pass_empty = if http { proxy.pass.is_empty() } else { proxy.pass.trim().is_empty() };
    if protocol == "socks4" {
        if !proxy.pass.is_empty() || proxy.user.contains('\0') {
            anyhow::bail!("SOCKS4 uses a user ID without NUL and does not support a password");
        }
    } else if user_empty ^ pass_empty {
        anyhow::bail!("proxy user and pass must both be set or both be empty");
    }
    if http && (proxy.user.contains(':') || proxy.user.chars().chain(proxy.pass.chars()).any(char::is_control)) {
        anyhow::bail!("invalid HTTP proxy Basic credentials");
    }
    let wh = proxy.wrapped_socks.host.trim();
    let wp = proxy.wrapped_socks.port;
    if wh.is_empty() ^ (wp == 0) {
        anyhow::bail!("wrapped_socks host and port must both be set or both empty");
    }
    let wu_empty = proxy.wrapped_socks.user.trim().is_empty();
    let wpass_empty = proxy.wrapped_socks.pass.is_empty();
    if wu_empty ^ wpass_empty {
        anyhow::bail!("wrapped_socks user and pass must both be set or both be empty");
    }
    if protocol != "socks5" && (!wh.is_empty() || wp != 0 || !wu_empty || !wpass_empty) {
        anyhow::bail!("wrapped_socks requires proxy_protocol socks5");
    }
    let tls_name = proxy.tls_server_name.trim();
    if !tls_name.is_empty() {
        if !http {
            anyhow::bail!("tls_server_name requires proxy_protocol http, h2 or h3");
        }
        if rustls_pki_types::ServerName::try_from(tls_name).is_err() {
            anyhow::bail!("invalid tls_server_name: expected a bare hostname or IP address");
        }
    }
    match proxy.proto_mode.trim().to_ascii_lowercase().as_str() {
        "tcp" | "tcp_udp" => {}
        other => anyhow::bail!("invalid proto_mode: {other}; expected tcp or tcp_udp"),
    }
    Ok(())
}

fn validate_priority_zero_marker(ports: &[u16], backend_mode: &str) -> Result<()> {
    let zero_positions: Vec<usize> = ports
        .iter()
        .enumerate()
        .filter_map(|(idx, port)| if *port == 0 { Some(idx) } else { None })
        .collect();
    if zero_positions.is_empty() {
        return Ok(());
    }
    if backend_mode != "priority" {
        anyhow::bail!("proxy port 0 is allowed only when backend_mode is priority");
    }
    if zero_positions.len() > 1 {
        anyhow::bail!("proxy port 0 may appear only once");
    }
    let zero_idx = zero_positions[0];
    let last_idx = ports.len().saturating_sub(1);
    if zero_idx != 0 && zero_idx != last_idx {
        anyhow::bail!("proxy port 0 is allowed only at the beginning or at the end of the ports list");
    }
    Ok(())
}

fn validate_backend_priority(raw: &str, backend_mode: &str, effective_ports: &[u16]) -> Result<()> {
    if raw.trim().is_empty() {
        return Ok(());
    }
    if backend_mode != "priority" {
        anyhow::bail!("backend_priority can be used only when backend_mode is priority");
    }

    let allowed = effective_ports.iter().copied().collect::<BTreeSet<_>>();
    let mut seen = BTreeSet::<u16>::new();
    for group in raw.split(';') {
        let group = group.trim();
        if group.is_empty() {
            anyhow::bail!("backend_priority contains an empty group");
        }
        let mut group_has_port = false;
        for part in group.split(',') {
            let part = part.trim();
            if part.is_empty() {
                anyhow::bail!("backend_priority contains an empty port");
            }
            let port: u16 = part.parse().map_err(|_| anyhow::anyhow!("invalid backend_priority port: {part}"))?;
            if port == 0 {
                anyhow::bail!("backend_priority port must be > 0");
            }
            if !allowed.contains(&port) {
                anyhow::bail!("backend_priority port {} is not listed in socks ports", port);
            }
            if !seen.insert(port) {
                anyhow::bail!("backend_priority contains duplicate port: {}", port);
            }
            group_has_port = true;
        }
        if !group_has_port {
            anyhow::bail!("backend_priority contains an empty group");
        }
    }
    Ok(())
}

fn read_json<T: for<'de> Deserialize<'de>>(p: &Path) -> Result<T> {
    crate::common::fs::json::read_json_short_ctx(p)
}



fn profile_root(profile: &str) -> PathBuf {
    Path::new(MYPROXY_PROFILE_ROOT).join(profile)
}

fn profile_t2s_log_path(profile: &str) -> PathBuf {
    profile_root(profile).join("log/t2s.log")
}

pub fn ensure_valid_profile_name(name: &str) -> Result<()> {
    if name.is_empty() { anyhow::bail!("profile name is empty"); }
    if name.len() > 64 { anyhow::bail!("profile name too long"); }
    if !name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-') {
        anyhow::bail!("profile name must contain only English letters/digits/_/-");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn legacy_config_json() -> serde_json::Value {
        serde_json::json!({
            "host": "127.0.0.1",
            "port": 1080,
            "backend_mode": "balance",
            "user": "",
            "pass": "",
            "wrapped_socks": {"host": "", "port": 0, "user": "", "pass": ""},
            "proto_mode": "tcp_udp"
        })
    }

    #[test]
    fn legacy_proxy_config_without_protocol_stays_socks5() {
        let mut cfg: ProxyConfig = serde_json::from_value(legacy_config_json()).expect("legacy config parses");
        assert_eq!(cfg.proxy_protocol, "socks5");
        assert_eq!(cfg.tls_server_name, "");
        cfg.normalize_defaults().expect("legacy config normalizes");
        assert_eq!(cfg.proxy_protocol, "socks5");
        validate_proxy_config(&cfg).expect("legacy config validates");
        assert!(cfg.t2s_upstream().unwrap().is_none());
    }

    #[test]
    fn legacy_protocol_aliases_normalize_to_canonical_values() {
        for (raw, expected) in [
            ("", "socks5"),
            ("socks", "socks5"),
            ("socks4a", "socks4"),
            ("http-connect", "http"),
            ("h2c", "h2"),
            ("http3", "h3"),
        ] {
            assert_eq!(normalize_proxy_protocol(raw), expected);
        }
    }

    #[test]
    fn new_protocol_fields_round_trip() {
        let mut cfg: ProxyConfig = serde_json::from_value(legacy_config_json()).expect("legacy config parses");
        cfg.proxy_protocol = "http".to_string();
        cfg.tls_server_name = "proxy.example.com".to_string();
        cfg.normalize_defaults().expect("config normalizes");
        validate_proxy_config(&cfg).expect("config validates");
        assert!(matches!(cfg.t2s_upstream().unwrap(), Some(T2sUpstream::Http1 { tls_name: "proxy.example.com" })));
        let value = serde_json::to_value(&cfg).expect("config serializes");
        assert_eq!(value["proxy_protocol"], "http");
        assert_eq!(value["tls_server_name"], "proxy.example.com");
    }

    #[test]
    fn wrapped_socks_requires_socks5_and_sock4_uses_only_a_user_id() {
        let mut cfg = ProxyConfig::default();
        cfg.wrapped_socks.host = "localhost".to_owned();
        cfg.wrapped_socks.port = 1081;
        validate_proxy_config(&cfg).unwrap();
        for protocol in ["socks4", "http", "h2", "h3"] {
            cfg.proxy_protocol = protocol.to_owned();
            assert!(validate_proxy_config(&cfg).unwrap_err().to_string().contains("wrapped_socks"));
        }
        cfg.proxy_protocol = "socks4a".to_owned();
        cfg.wrapped_socks = WrappedSocksConfig::default();
        cfg.user = "operator".to_owned();
        validate_proxy_config(&cfg).unwrap();
        cfg.pass = "unused".to_owned();
        assert!(validate_proxy_config(&cfg).is_err());
    }

    #[test]
    fn tls_identity_is_validated_and_not_ignored() {
        let mut cfg = ProxyConfig {
            proxy_protocol: "http".to_owned(),
            tls_server_name: "proxy.test:443".to_owned(),
            ..ProxyConfig::default()
        };
        assert!(validate_proxy_config(&cfg).is_err());
        cfg.tls_server_name = "proxy.test".to_owned();
        validate_proxy_config(&cfg).unwrap();
        cfg.proxy_protocol = "socks5".to_owned();
        assert!(validate_proxy_config(&cfg).is_err());
    }
}

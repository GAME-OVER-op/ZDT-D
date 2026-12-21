use serde::{Deserialize, Serialize};
use std::time::Duration;

pub(super) const MODULE_DIR: &str = "/data/adb/modules/ZDT-D";
pub(super) const WORKING_DIR: &str = "/data/adb/modules/ZDT-D/working_folder";
pub(super) const BIN_DIR: &str = "/data/adb/modules/ZDT-D/bin";

pub(super) const URNETWORK_ROOT: &str = "/data/adb/modules/ZDT-D/working_folder/urnetwork";
pub(super) const ACTIVE_JSON: &str = "/data/adb/modules/ZDT-D/working_folder/urnetwork/active.json";
pub(super) const PORT_JSON: &str = "/data/adb/modules/ZDT-D/working_folder/urnetwork/port.json";
pub(super) const SETTING_JSON: &str = "/data/adb/modules/ZDT-D/working_folder/urnetwork/setting.json";

// Outbound probing for daemon API requests (same scheme as Opera's -api-proxy).
pub(crate) const API_PROXY_CHECK_TARGET_HOST: &str = "api.bringyour.com";
pub(crate) const API_PROXY_CHECK_TARGET_PORT: u16 = 443;
pub(crate) const API_PROXY_CHECK_PARALLEL: usize = 5;
pub(crate) const API_PROXY_CHECK_TIMEOUT: Duration = Duration::from_secs(4);
pub(crate) const API_PROXY_LIST_TXT: &str =
    "/data/adb/modules/ZDT-D/working_folder/urnetwork/config/api_proxy_list.txt";
pub(crate) const API_PROXY_LIST_DOWNLOAD_TIMEOUT: Duration = Duration::from_secs(15);
pub(crate) const API_PROXY_LIST_MAX_BYTES: usize = 1024 * 1024;

pub(super) const APP_UID_USER: &str =
    "/data/adb/modules/ZDT-D/working_folder/urnetwork/app/uid/user_program";
pub(super) const APP_OUT_USER: &str =
    "/data/adb/modules/ZDT-D/working_folder/urnetwork/app/out/user_program";
pub(super) const APP_UID_MOBILE: &str =
    "/data/adb/modules/ZDT-D/working_folder/urnetwork/app/uid/mobile_program";
pub(super) const APP_OUT_MOBILE: &str =
    "/data/adb/modules/ZDT-D/working_folder/urnetwork/app/out/mobile_program";
pub(super) const APP_UID_WIFI: &str =
    "/data/adb/modules/ZDT-D/working_folder/urnetwork/app/uid/wifi_program";
pub(super) const APP_OUT_WIFI: &str =
    "/data/adb/modules/ZDT-D/working_folder/urnetwork/app/out/wifi_program";

fn default_iface() -> String {
    "auto".to_string()
}

fn default_proxy_port() -> u16 {
    1945
}
fn default_provider_port() -> u16 {
    1946
}
fn default_t2s_port() -> u16 {
    1947
}
fn default_t2s_web_port() -> u16 {
    1948
}

fn default_max_memory() -> String {
    "512mib".to_string()
}

fn default_route_mode() -> String {
    "t2s".to_string()
}

fn default_tun() -> String {
    "urtun0".to_string()
}

fn default_dns() -> Vec<String> {
    vec!["8.8.8.8".to_string()]
}

fn split_dns(value: &str) -> Vec<String> {
    value
        .split(|c: char| c == ',' || c == ';' || c.is_ascii_whitespace())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned)
        .collect()
}

fn deserialize_dns<'de, D>(deserializer: D) -> std::result::Result<Vec<String>, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let value = serde_json::Value::deserialize(deserializer)?;
    let mut out = Vec::new();
    match value {
        serde_json::Value::Array(items) => {
            for item in items {
                if let Some(text) = item.as_str() {
                    out.extend(split_dns(text));
                }
            }
        }
        serde_json::Value::String(text) => out.extend(split_dns(&text)),
        _ => return Err(serde::de::Error::custom("dns must be an array or a string")),
    }
    Ok(out)
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Deserialize)]
pub(super) struct ActiveJson {
    pub(super) enabled: bool,
}

/// Ports and interfaces. Edited from the app like operaproxy/mihomo ports.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PortJson {
    /// Local SOCKS5 port where proxy-socks listens.
    #[serde(default = "default_proxy_port")]
    pub proxy_port: u16,
    /// Local HTTP status port of the provider when explicitly enabled.
    #[serde(default = "default_provider_port")]
    pub provider_port: u16,
    #[serde(default)]
    pub provider_status_enabled: bool,
    /// Port where t2s listens (transparent redirect for selected apps).
    #[serde(default = "default_t2s_port")]
    pub t2s_port: u16,
    /// Web UI port of the t2s instance (only used in t2s mode).
    #[serde(default = "default_t2s_web_port")]
    pub t2s_web_port: u16,
    #[serde(default = "default_iface")]
    pub iface_mobile: String,
    #[serde(default = "default_iface")]
    pub iface_wifi: String,
}

impl Default for PortJson {
    fn default() -> Self {
        Self {
            proxy_port: default_proxy_port(),
            provider_port: default_provider_port(),
            provider_status_enabled: false,
            t2s_port: default_t2s_port(),
            t2s_web_port: default_t2s_web_port(),
            iface_mobile: default_iface(),
            iface_wifi: default_iface(),
        }
    }
}

impl PortJson {
    pub(crate) fn status_port(&self) -> Option<u16> {
        self.provider_status_enabled.then_some(self.provider_port).filter(|p| *p >= 1024)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UrnetworkSetting {
    #[serde(default)]
    pub country: String,
    #[serde(default)]
    pub region: String,
    #[serde(default)]
    pub city: String,
    #[serde(default)]
    pub provider_id: String,
    /// Run the official provider binary too (share bandwidth).
    #[serde(default)]
    pub share_enabled: bool,
    /// Legacy configuration key; the provider status listener is local only.
    #[serde(default)]
    pub provider_addr: String,
    /// Soft memory limit passed to the provider binary.
    #[serde(default = "default_max_memory")]
    pub max_memory: String,
    /// Let other members register through this provider.
    #[serde(default = "default_true")]
    pub allow_client_registration: bool,
    /// Disable the provider's port mapping.
    #[serde(default)]
    pub no_port_mapping: bool,
    /// Routing backend: t2s (transparent proxy) or tun2socks (VPN interface).
    #[serde(default = "default_route_mode")]
    pub route_mode: String,
    /// TUN interface name used in tun2socks mode.
    #[serde(default = "default_tun")]
    pub tun: String,
    /// DNS servers for the netd profile in tun2socks mode.
    #[serde(default = "default_dns", deserialize_with = "deserialize_dns")]
    pub dns: Vec<String>,
    /// Optional outbound for daemon API requests (auth/locations/account),
    /// e.g. "socks5://127.0.0.1:2080". Empty means direct connection.
    #[serde(default)]
    pub api_proxy: String,
}

impl Default for UrnetworkSetting {
    fn default() -> Self {
        Self {
            country: String::new(),
            region: String::new(),
            city: String::new(),
            provider_id: String::new(),
            share_enabled: false,
            provider_addr: String::new(),
            max_memory: default_max_memory(),
            allow_client_registration: true,
            no_port_mapping: false,
            route_mode: default_route_mode(),
            tun: default_tun(),
            dns: default_dns(),
            api_proxy: String::new(),
        }
    }
}

impl UrnetworkSetting {
    /// DNS servers for the netd profile; keeps at least one valid IPv4 entry.
    pub(crate) fn effective_dns(&self) -> Vec<String> {
        let mut dns: Vec<String> = self
            .dns
            .iter()
            .map(|s| s.trim())
            .filter(|s| crate::common::network::is_ipv4(s))
            .map(|s| s.to_string())
            .collect();
        dns.sort();
        dns.dedup();
        if dns.is_empty() {
            dns = default_dns();
        }
        dns
    }
}

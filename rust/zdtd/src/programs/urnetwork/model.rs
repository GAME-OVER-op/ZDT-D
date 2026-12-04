use serde::{Deserialize, Serialize};

pub(super) const MODULE_DIR: &str = "/data/adb/modules/ZDT-D";
pub(super) const WORKING_DIR: &str = "/data/adb/modules/ZDT-D/working_folder";
pub(super) const BIN_DIR: &str = "/data/adb/modules/ZDT-D/bin";

pub(super) const URNETWORK_ROOT: &str = "/data/adb/modules/ZDT-D/working_folder/urnetwork";
pub(super) const ACTIVE_JSON: &str = "/data/adb/modules/ZDT-D/working_folder/urnetwork/active.json";
pub(super) const PORT_JSON: &str = "/data/adb/modules/ZDT-D/working_folder/urnetwork/port.json";
pub(super) const SETTING_JSON: &str = "/data/adb/modules/ZDT-D/working_folder/urnetwork/setting.json";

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
    19090
}
fn default_provider_port() -> u16 {
    19091
}
fn default_t2s_port() -> u16 {
    19092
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

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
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
}

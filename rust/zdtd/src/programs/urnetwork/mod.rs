pub const PROCESS_NAMES: &[&str] = &["proxy-socks", "urnetwork-provider"];

mod api_proxy;
pub(crate) mod api_outbound;
pub(crate) mod auth;
pub(crate) mod devices;
pub(crate) mod http;
pub(crate) mod locations;
mod model;
pub(crate) mod stats;
mod process;
mod runtime;
mod settings;
mod storage;

pub use api_proxy::start_if_enabled as start_if_enabled_with_api;
pub use model::{PortJson, UrnetworkSetting};
pub use runtime::{
    enabled_cidr_claims, enabled_tun_claims, is_installed, is_running, client_limit_flag,
    proxy_socks_pids, provider_pids, restart_for_location_change, start_if_enabled,
    start_netd_profile_for_tun2socks, tun2socks_pids_exact,
};
pub(crate) use runtime::protected_status_port;
pub(crate) use runtime::start_if_enabled_with_settings;
pub use settings::{load_ports, load_setting, save_ports, save_setting};

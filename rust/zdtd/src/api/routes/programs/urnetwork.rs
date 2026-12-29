use anyhow::Result;
use serde::Deserialize;
use serde_json::json;
use std::collections::HashMap;
use std::net::TcpStream;

use super::super::super::{ContentReq, EnabledReq};
use super::shared::{active_json_path, program_root, refresh_apps_after_save_if_running};
use super::super::super::http::{write_empty_404, write_err, write_json, write_ok};
use super::super::super::cache::invalidate_assignment_cache;
use super::super::super::support::apps::validate_program_apps_content;
use super::super::super::support::fs::{
    read_json, read_text_or_empty, write_json_pretty, write_text_atomic,
};
use super::super::super::support::model::EnabledActive;

use crate::programs::urnetwork::{auth, load_setting, save_setting, load_ports, save_ports, UrnetworkSetting, PortJson};

#[derive(Deserialize)]
struct AuthRequest {
    email: String,
    #[serde(default)]
    code: String,
}

#[derive(Deserialize)]
struct LocationSearchRequest {
    query: String,
}

#[derive(Deserialize)]
struct DeviceRemoveRequest {
    client_id: String,
}

fn default_provider_count() -> u16 {
    20
}

#[derive(Deserialize)]
struct DiscoverProvidersRequest {
    #[serde(default)]
    location_id: String,
    #[serde(default = "default_provider_count")]
    count: u16,
    #[serde(default)]
    force_minimum: bool,
}

pub(in crate::api) fn handle(
    stream: TcpStream,
    method: &str,
    seg: &[&str],
    _headers: &HashMap<String, String>,
    body: &[u8],
    services_running: bool,
) -> Result<()> {
    match (method, seg) {
        // --- urnetwork enabled
        ("GET", ["api", "programs", "urnetwork"]) => {
            let p = active_json_path("urnetwork");
            let active: EnabledActive = read_json(&p).unwrap_or_default();
            write_json(stream, 200, json!({"ok": true, "enabled": active.enabled}))
        }
        ("GET", ["api", "programs", "urnetwork", "enabled"]) => {
            let p = active_json_path("urnetwork");
            let active: EnabledActive = read_json(&p).unwrap_or_default();
            write_json(stream, 200, json!({"ok": true, "enabled": active.enabled}))
        }
        ("PUT", ["api", "programs", "urnetwork", "enabled"]) => {
            let res = (|| -> Result<()> {
                let req: EnabledReq = serde_json::from_slice(body)
                    .map_err(|e| anyhow::anyhow!("bad JSON body: {e}"))?;
                let p = active_json_path("urnetwork");
                let mut active: EnabledActive = read_json(&p).unwrap_or_default();
                active.enabled = req.enabled;
                write_json_pretty(&p, &active)?;
                Ok(())
            })();
            match res {
                Ok(_) => write_ok(stream),
                Err(e) => write_err(stream, e),
            }
        }

        ("POST", ["api", "programs", "urnetwork", "auth", action @ ("send-code" | "verify-code")]) => {
            let res = (|| -> Result<()> {
                let req: AuthRequest = serde_json::from_slice(body)
                    .map_err(|_| anyhow::anyhow!("invalid URnetwork authentication request"))?;
                if *action == "send-code" {
                    auth::send_code(&req.email)
                } else {
                    auth::verify_code(&req.email, &req.code)
                }
            })();
            match res {
                Ok(_) => write_ok(stream),
                Err(e) => write_err(stream, e),
            }
        }

        ("POST", ["api", "programs", "urnetwork", "auth", "sign-out"]) => {
            match auth::sign_out() {
                Ok(_) => write_ok(stream),
                Err(e) => write_err(stream, e),
            }
        }

        // --- urnetwork setting.json
        ("GET", ["api", "programs", "urnetwork", "setting"]) => {
            let setting = load_setting();
            write_json(stream, 200, json!({
                "ok": true,
                "authorized": auth::is_authorized(),
                "country": setting.country,
                "region": setting.region,
                "city": setting.city,
                "provider_id": setting.provider_id,
                "share_enabled": setting.share_enabled,
                "provider_addr": setting.provider_addr,
                "max_memory": setting.max_memory,
                "allow_client_registration": setting.allow_client_registration,
                "no_port_mapping": setting.no_port_mapping,
                "route_mode": setting.route_mode,
                "tun": setting.tun,
                "dns": setting.dns,
                "api_proxy": setting.api_proxy,
            }))
        }
        ("PUT", ["api", "programs", "urnetwork", "setting"]) => {
            let res = (|| -> Result<serde_json::Value> {
                let req: UrnetworkSetting = serde_json::from_slice(body)
                    .map_err(|e| anyhow::anyhow!("bad JSON body: {e}"))?;
                match req.route_mode.trim() {
                    "t2s" | "tun2socks" => {}
                    other => anyhow::bail!("invalid URnetwork route_mode: {other}"),
                }
                if req.route_mode == "tun2socks" {
                    let tun = req.tun.trim();
                    if !crate::common::network::is_valid_ifname(tun)
                        || crate::common::network::is_forbidden_tun_name(tun)
                    {
                        anyhow::bail!("invalid URnetwork tun name");
                    }
                }
                let dns = req.effective_dns();
                if dns.iter().any(|d| !crate::common::network::is_ipv4(d)) {
                    anyhow::bail!("invalid URnetwork dns list");
                }
                let proxy_raw = req.api_proxy.trim();
                if !proxy_raw.is_empty() {
                    // Same input contract as Opera's -api-proxy: proxy URLs
                    // with a scheme, or absolute paths to local list files.
                    for token in proxy_raw.split(|c: char| c == ',' || c.is_whitespace()) {
                        let token = token.trim();
                        if token.is_empty() {
                            continue;
                        }
                        let with_scheme = ["http://", "https://", "socks5://", "socks5h://"]
                            .iter()
                            .any(|prefix| token.starts_with(prefix));
                        if !with_scheme && !token.starts_with('/') {
                            anyhow::bail!("invalid URnetwork api proxy: {token}");
                        }
                    }
                }
                let old = load_setting();
                let location_changed = old.country.trim() != req.country.trim()
                    || old.region.trim() != req.region.trim()
                    || old.city.trim() != req.city.trim()
                    || old.provider_id.trim() != req.provider_id.trim();
                save_setting(&req)?;
                // A live exit change restarts only proxy-socks; routing and the
                // listener port are untouched, so the change is immediate.
                let mut restarted = false;
                if location_changed && services_running {
                    restarted = crate::programs::urnetwork::restart_for_location_change(&req)?;
                }
                Ok(json!({"ok": true, "restarted": restarted}))
            })();
            match res {
                Ok(value) => write_json(stream, 200, value),
                Err(e) => write_err(stream, e),
            }
        }

        // --- urnetwork port.json
        ("GET", ["api", "programs", "urnetwork", "ports"]) => {
            let ports = load_ports();
            write_json(stream, 200, json!({
                "ok": true,
                "proxy_port": ports.proxy_port,
                "provider_port": ports.provider_port,
                "provider_status_enabled": ports.provider_status_enabled,
                "t2s_port": ports.t2s_port,
                "t2s_web_port": ports.t2s_web_port,
                "iface_mobile": ports.iface_mobile,
                "iface_wifi": ports.iface_wifi,
            }))
        }
        ("PUT", ["api", "programs", "urnetwork", "ports"]) => {
            let res = (|| -> Result<()> {
                let req: PortJson = serde_json::from_slice(body)
                    .map_err(|e| anyhow::anyhow!("bad JSON body: {e}"))?;
                if req.proxy_port == 0 || req.t2s_port == 0 || req.t2s_web_port == 0
                    || req.proxy_port == req.t2s_port || req.proxy_port == req.t2s_web_port
                    || req.t2s_port == req.t2s_web_port
                {
                    anyhow::bail!("invalid or conflicting URnetwork ports");
                }
                if req.provider_status_enabled && (req.status_port().is_none()
                    || req.provider_port == req.proxy_port || req.provider_port == req.t2s_port
                    || req.provider_port == req.t2s_web_port)
                {
                    anyhow::bail!("invalid or conflicting URnetwork provider status port");
                }
                // Reject ports already owned by another tool before they are saved.
                // Otherwise the next start would fail with the same conflict.
                let external = crate::programs::ports::collect_used_ports_for_conflict_check_excluding_urnetwork()
                    .unwrap_or_default();
                for port in [req.proxy_port, req.t2s_port, req.t2s_web_port] {
                    if external.contains(&port) {
                        anyhow::bail!("port conflict detected: {port}");
                    }
                }
                if req.provider_status_enabled && external.contains(&req.provider_port) {
                    anyhow::bail!("port conflict detected: {}", req.provider_port);
                }
                save_ports(&req)?;
                Ok(())
            })();
            match res {
                Ok(_) => write_ok(stream),
                Err(e) => write_err(stream, e),
            }
        }

        // --- urnetwork apps lists
        ("GET", ["api", "programs", "urnetwork", "apps", "user"]) => {
            let p = program_root("urnetwork").join("app/uid/user_program");
            let res = read_text_or_empty(&p);
            match res {
                Ok(content) => write_json(stream, 200, json!({"ok": true, "content": content})),
                Err(e) => write_err(stream, e),
            }
        }
        ("PUT", ["api", "programs", "urnetwork", "apps", "user"]) => {
            let res = (|| -> Result<()> {
                let req: ContentReq = serde_json::from_slice(body)
                    .map_err(|e| anyhow::anyhow!("bad JSON body: {e}"))?;
                validate_program_apps_content(&req.content, "/api/programs/urnetwork/apps/user", "urnetwork", "common")?;
                let p = program_root("urnetwork").join("app/uid/user_program");
                write_text_atomic(&p, &req.content)?;
                invalidate_assignment_cache();
                refresh_apps_after_save_if_running(services_running, "urnetwork", None, "common")?;
                Ok(())
            })();
            match res {
                Ok(_) => write_ok(stream),
                Err(e) => write_err(stream, e),
            }
        }

        ("GET", ["api", "programs", "urnetwork", "apps", "mobile"]) => {
            let p = program_root("urnetwork").join("app/uid/mobile_program");
            let res = read_text_or_empty(&p);
            match res {
                Ok(content) => write_json(stream, 200, json!({"ok": true, "content": content})),
                Err(e) => write_err(stream, e),
            }
        }
        ("PUT", ["api", "programs", "urnetwork", "apps", "mobile"]) => {
            let res = (|| -> Result<()> {
                let req: ContentReq = serde_json::from_slice(body)
                    .map_err(|e| anyhow::anyhow!("bad JSON body: {e}"))?;
                validate_program_apps_content(&req.content, "/api/programs/urnetwork/apps/mobile", "urnetwork", "mobile")?;
                let p = program_root("urnetwork").join("app/uid/mobile_program");
                write_text_atomic(&p, &req.content)?;
                invalidate_assignment_cache();
                refresh_apps_after_save_if_running(services_running, "urnetwork", None, "mobile")?;
                Ok(())
            })();
            match res {
                Ok(_) => write_ok(stream),
                Err(e) => write_err(stream, e),
            }
        }

        ("GET", ["api", "programs", "urnetwork", "apps", "wifi"]) => {
            let p = program_root("urnetwork").join("app/uid/wifi_program");
            let res = read_text_or_empty(&p);
            match res {
                Ok(content) => write_json(stream, 200, json!({"ok": true, "content": content})),
                Err(e) => write_err(stream, e),
            }
        }
        ("PUT", ["api", "programs", "urnetwork", "apps", "wifi"]) => {
            let res = (|| -> Result<()> {
                let req: ContentReq = serde_json::from_slice(body)
                    .map_err(|e| anyhow::anyhow!("bad JSON body: {e}"))?;
                validate_program_apps_content(&req.content, "/api/programs/urnetwork/apps/wifi", "urnetwork", "wifi")?;
                let p = program_root("urnetwork").join("app/uid/wifi_program");
                write_text_atomic(&p, &req.content)?;
                invalidate_assignment_cache();
                refresh_apps_after_save_if_running(services_running, "urnetwork", None, "wifi")?;
                Ok(())
            })();
            match res {
                Ok(_) => write_ok(stream),
                Err(e) => write_err(stream, e),
            }
        }

        // --- urnetwork exit location discovery
        ("GET", ["api", "programs", "urnetwork", "locations"]) => {
            match crate::programs::urnetwork::locations::list_locations() {
                Ok(locations) => write_json(stream, 200, json!({"ok": true, "locations": locations})),
                Err(e) => write_err(stream, e),
            }
        }
        ("POST", ["api", "programs", "urnetwork", "locations", "search"]) => {
            let result = (|| -> Result<serde_json::Value> {
                let req: LocationSearchRequest = serde_json::from_slice(body)
                    .map_err(|e| anyhow::anyhow!("bad JSON body: {e}"))?;
                let locations = crate::programs::urnetwork::locations::search_locations(&req.query)?;
                Ok(json!({"ok": true, "locations": locations}))
            })();
            match result {
                Ok(value) => write_json(stream, 200, value),
                Err(e) => write_err(stream, e),
            }
        }
        ("GET", ["api", "programs", "urnetwork", "devices"]) => {
            match crate::programs::urnetwork::devices::list_devices() {
                Ok(devices) => write_json(stream, 200, json!({"ok": true, "devices": devices})),
                Err(e) => write_err(stream, e),
            }
        }
        ("POST", ["api", "programs", "urnetwork", "devices", "remove"]) => {
            let result = (|| -> Result<serde_json::Value> {
                let req: DeviceRemoveRequest =
                    serde_json::from_slice(body).map_err(|e| anyhow::anyhow!("bad JSON body: {e}"))?;
                crate::programs::urnetwork::devices::remove_device(&req.client_id)?;
                Ok(json!({"ok": true}))
            })();
            match result {
                Ok(value) => write_json(stream, 200, value),
                Err(e) => write_err(stream, e),
            }
        }
        ("POST", ["api", "programs", "urnetwork", "providers", "search"]) => {            let result = (|| -> Result<serde_json::Value> {
                let req: DiscoverProvidersRequest = serde_json::from_slice(body)
                    .map_err(|e| anyhow::anyhow!("bad JSON body: {e}"))?;
                let location = req.location_id.trim();
                let providers = crate::programs::urnetwork::locations::find_providers2(
                    if location.is_empty() { None } else { Some(location) },
                    req.count,
                    req.force_minimum,
                )?;
                Ok(json!({"ok": true, "providers": providers}))
            })();
            match result {
                Ok(value) => write_json(stream, 200, value),
                Err(e) => write_err(stream, e),
            }
        }
        ("GET", ["api", "programs", "urnetwork", "account"]) => {
            match crate::programs::urnetwork::stats::account_snapshot() {
                Ok(value) => write_json(stream, 200, value),
                Err(e) => write_err(stream, e),
            }
        }

        // --- urnetwork save (deprecated, kept for backward compat)
        ("POST", ["api", "programs", "urnetwork", "save"]) => {
            write_ok(stream)
        }

        _ => write_empty_404(stream),
    }
}

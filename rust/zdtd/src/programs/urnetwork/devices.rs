// Devices of the account's network: the registered connect clients the
// platform lists at /network/clients. The URnetwork settings screen shows
// them (active = authorized recently), and a stale one can be removed to
// free a slot under the network's client limit.

use anyhow::{bail, Context, Result};
use serde::Serialize;
use serde_json::{json, Value};

use super::locations::authorized_request;

#[derive(Debug, Clone, Serialize)]
pub(crate) struct DeviceUi {
    pub client_id: String,
    pub description: String,
    pub device_spec: String,
    pub create_time: String,
    pub auth_time: String,
    pub active: bool,
}

/// A device is active while its most recent authorization is this fresh.
const DEVICE_ACTIVE_WINDOW_DAYS: u64 = 14;

pub(crate) fn list_devices() -> Result<Vec<DeviceUi>> {
    let value = authorized_request("GET", "/network/clients", None)?;
    let clients = value
        .get("clients")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let now = now_unix();
    let mut out = Vec::new();
    for row in &clients {
        let client_id = row
            .get("client_id")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .trim()
            .to_string();
        if client_id.is_empty() {
            continue;
        }
        let auth_time = row
            .get("auth_time")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string();
        let create_time = row
            .get("create_time")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string();
        let last_seen = [auth_time.as_str(), create_time.as_str()]
            .iter()
            .rev()
            .filter_map(|s| rfc3339_epoch(s))
            .max()
            .unwrap_or(0);
        out.push(DeviceUi {
            active: last_seen > 0 && now.saturating_sub(last_seen) < DEVICE_ACTIVE_WINDOW_DAYS * 86400,
            client_id,
            description: row
                .get("description")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .trim()
                .to_string(),
            device_spec: row
                .get("device_spec")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .trim()
                .to_string(),
            create_time,
            auth_time,
        });
    }
    out.sort_by(|a, b| b.auth_time.cmp(&a.auth_time));
    Ok(out)
}

pub(crate) fn remove_device(client_id: &str) -> Result<()> {
    let client_id = client_id.trim();
    if client_id.len() < 8 || client_id.len() > 64 || !client_id.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-') {
        bail!("invalid device id");
    }
    authorized_request(
        "POST",
        "/network/remove-client",
        Some(json!({"client_id": client_id})),
    )
    .context("URnetwork remove device failed")?;
    Ok(())
}

fn now_unix() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Minimal RFC3339 UTC read ("2026-12-21T05:41:24.935637Z") to seconds. The
/// daemon has no date crate and the field is only compared against now.
fn rfc3339_epoch(s: &str) -> Option<u64> {
    let year: i64 = s.get(0..4)?.parse().ok()?;
    let month: u64 = s.get(5..7)?.parse().ok()?;
    let day: u64 = s.get(8..10)?.parse().ok()?;
    let hour: u64 = s.get(11..13)?.parse().ok()?;
    let minute: u64 = s.get(14..16)?.parse().ok()?;
    let second: u64 = s.get(17..19)?.parse().ok()?;
    if !(1..=12).contains(&month) || !(1..=31).contains(&day) {
        return None;
    }
    // Days from civil (Howard Hinnant's algorithm), to unix days.
    let years = if month <= 2 { year - 1 } else { year };
    let era = if years >= 0 { years } else { years - 399 } / 400;
    let year_of_era = years - era * 400;
    let month_index: i64 = if month > 2 { month as i64 - 3 } else { month as i64 + 9 };
    let day_of_year: i64 = (153 * month_index + 2) / 5 + day as i64 - 1;
    let day_of_era = year_of_era * 365 + year_of_era / 4 - year_of_era / 100 + day_of_year;
    let days = era * 146097 + day_of_era - 719468;
    Some(days as u64 * 86400 + hour * 3600 + minute * 60 + second)
}

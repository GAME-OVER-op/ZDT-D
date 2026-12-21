//! Authenticated URnetwork location and provider discovery.
//!
//! The JWT stays in the root-owned module state directory. It is used only as
//! a request header here; neither the token nor the raw upstream response is
//! exposed to the Android app.

use anyhow::{Context, Result, bail};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::time::Duration;

use super::auth::{AUTH_ORIGIN, network_token};
use super::model::URNETWORK_ROOT;

const MAX_RESPONSE_BYTES: u64 = 256 * 1024;
const MAX_QUERY_CHARS: usize = 128;
const MAX_LOCATION_ID_CHARS: usize = 64;
const MAX_PROVIDERS: u16 = 50;
const REQUEST_TIMEOUT: Duration = Duration::from_secs(12);

#[derive(Debug, Clone, Serialize, Deserialize)]
pub(crate) struct LocationUi {
    #[serde(rename = "location_id")]
    pub id: String,
    pub name: String,
    #[serde(rename = "country_code")]
    pub country_code: String,
    #[serde(rename = "provider_count")]
    pub provider_count: u32,
    #[serde(rename = "location_type")]
    pub location_type: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub(crate) struct ProviderUi {
    pub id: String,
    #[serde(default)]
    pub speed: i64,
    #[serde(default)]
    pub tier: i32,
    #[serde(default)]
    pub country: String,
}

fn clean(value: Option<&str>, limit: usize) -> String {
    value.unwrap_or_default().split_whitespace().collect::<Vec<_>>().join(" ")
        .replace('|', " ").chars().take(limit).collect()
}

pub(super) fn authorized_request(method: &str, path: &str, payload: Option<Value>) -> Result<Value> {
    let token = network_token().context("URnetwork sign-in is required")?;
    let client = super::http::api_client(REQUEST_TIMEOUT)?;

    let url = format!("{AUTH_ORIGIN}{path}");
    let mut request = if method == "POST" {
        client.post(&url)
    } else {
        client.get(&url)
    };
    request = request
        .bearer_auth(token)
        .header(reqwest::header::CONTENT_TYPE, "application/json");
    if let Some(body) = payload {
        request = request.body(body.to_string());
    }

    let response = request.send()
        .map_err(|_| anyhow::anyhow!("URnetwork location service is unavailable"))?;
    if !response.status().is_success() {
        bail!("URnetwork location service returned HTTP {}", response.status());
    }

    let mut bytes = Vec::new();
    response.take(MAX_RESPONSE_BYTES + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > MAX_RESPONSE_BYTES {
        bail!("URnetwork location response is too large");
    }
    if bytes.iter().all(u8::is_ascii_whitespace) {
        return Ok(json!({}));
    }
    let value: Value = serde_json::from_slice(&bytes)
        .map_err(|_| anyhow::anyhow!("invalid URnetwork location response"))?;
    if !value.is_object()
        || value.get("error").is_some_and(|v| !v.is_null() && v.as_bool() != Some(false))
    {
        bail!("URnetwork location service rejected the request");
    }
    Ok(value)
}

fn parse_locations(value: &Value) -> Result<Vec<LocationUi>> {
    let rows = value.get("locations").and_then(Value::as_array)
        .context("unexpected URnetwork location response")?;
    let mut out = Vec::new();
    for row in rows {
        let Some(row) = row.as_object() else { continue };
        let id = clean(row.get("location_id").and_then(Value::as_str), MAX_LOCATION_ID_CHARS);
        if id.is_empty() {
            continue;
        }
        out.push(LocationUi {
            id,
            name: clean(row.get("name").and_then(Value::as_str), 128),
            country_code: clean(row.get("country_code").and_then(Value::as_str), 16),
            provider_count: row.get("provider_count").and_then(Value::as_u64)
                .unwrap_or(0).min(u32::MAX as u64) as u32,
            location_type: clean(row.get("location_type").and_then(Value::as_str), 32),
        });
    }
    Ok(out)
}

pub(crate) fn list_locations() -> Result<Vec<LocationUi>> {
    let locations = parse_locations(&authorized_request("GET", "/network/provider-locations", None)?)?;
    record_seen_locations(&locations);
    Ok(locations)
}

/// Last known locations, from the on-disk cache. Startups use this instead of
/// the network so a blocked/unreachable API cannot stall service start.
pub(crate) fn cached_locations() -> Vec<LocationUi> {
    read_location_cache().unwrap_or_default()
}

const CACHE_MAX_ENTRIES: usize = 4000;

fn location_cache_path() -> PathBuf {
    Path::new(URNETWORK_ROOT).join("state").join("locations.json")
}

fn read_location_cache() -> Option<Vec<LocationUi>> {
    let path = location_cache_path();
    let bytes = fs::read(&path).ok()?;
    if bytes.len() > 2 * 1024 * 1024 {
        return None;
    }
    serde_json::from_slice(&bytes).ok()
}

/// Merge freshly fetched locations into the on-disk cache. The stock
/// provider-locations listing only contains countries; search results also
/// carry regions and cities, and keeping the union lets offline startups
/// validate a previously seen city/region selection.
pub(super) fn record_seen_locations(locations: &[LocationUi]) {
    if locations.is_empty() {
        return;
    }
    let mut merged: Vec<LocationUi> = read_location_cache().unwrap_or_default();
    merged.extend(locations.iter().cloned());
    merged.sort_by(|a, b| a.id.cmp(&b.id));
    merged.dedup_by(|a, b| a.id == b.id);
    if merged.len() > CACHE_MAX_ENTRIES {
        merged.truncate(CACHE_MAX_ENTRIES);
    }
    let path = location_cache_path();
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(bytes) = serde_json::to_vec(&merged) {
        let _ = fs::write(&path, bytes);
    }
}

fn validate_query(query: &str) -> Result<&str> {
    let query = query.trim();
    if query.is_empty() || query.chars().count() > MAX_QUERY_CHARS
        || query.chars().any(char::is_control)
    {
        bail!("invalid location search query");
    }
    Ok(query)
}

pub(crate) fn search_locations(query: &str) -> Result<Vec<LocationUi>> {
    let query = validate_query(query)?;
    let value = authorized_request(
        "POST",
        "/network/find-provider-locations",
        Some(json!({"query": query})),
    )?;
    let locations = parse_locations(&value)?;
    record_seen_locations(&locations);
    Ok(locations)
}

fn validate_location_id(location_id: &str) -> Result<&str> {
    let location_id = location_id.trim();
    let bytes = location_id.as_bytes();
    if bytes.is_empty() || bytes.len() > MAX_LOCATION_ID_CHARS
        || !bytes[0].is_ascii_alphanumeric()
        || !bytes.iter().all(|b| b.is_ascii_alphanumeric() || *b == b'-')
    {
        bail!("invalid location identifier");
    }
    Ok(location_id)
}

/// Provider discovery used when the network is restricted: ask the server for
/// a minimum block of providers, ranked by quality, including fallbacks from a
/// city to its region and country. An empty location means "best available".
pub(crate) fn find_providers2(
    location_id: Option<&str>,
    count: u16,
    force_minimum: bool,
) -> Result<Vec<ProviderUi>> {
    let spec = match location_id.and_then(|id| validate_location_id(id).ok()) {
        Some(id) => json!({"location_id": id}),
        None => json!({"best_available": true}),
    };
    let payload = json!({
        // The server takes a flat spec array here (FindProviders2Args.Specs);
        // a nested {"specs": {...}} object is rejected as an invalid body.
        "specs": [spec],
        "count": count.clamp(1, MAX_PROVIDERS),
        "force_count": false,
        "force_minimum": force_minimum,
        "rank_mode": "quality",
    });
    let value = authorized_request("POST", "/network/find-providers2", Some(payload))?;
    let rows = value.get("providers").and_then(Value::as_array)
        .context("unexpected URnetwork provider discovery response")?;
    let mut out = Vec::new();
    for row in rows {
        let Some(row) = row.as_object() else { continue };
        let id = clean(row.get("client_id").and_then(Value::as_str), 128);
        if id.is_empty() {
            continue;
        }
        let location = row.get("location").and_then(Value::as_object);
        out.push(ProviderUi {
            id,
            speed: row.get("estimated_bytes_per_second").and_then(Value::as_i64).unwrap_or(0),
            tier: row.get("tier").and_then(Value::as_i64).unwrap_or(0) as i32,
            country: location
                .and_then(|l| l.get("country").and_then(Value::as_str))
                .map(|v| clean(Some(v), 64))
                .unwrap_or_default(),
        });
    }
    Ok(out)
}

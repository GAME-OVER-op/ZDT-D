//! Authenticated URnetwork location and provider discovery.
//!
//! The JWT stays in the root-owned module state directory. It is used only as
//! a request header here; neither the token nor the raw upstream response is
//! exposed to the Android app.

use anyhow::{Context, Result, bail};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::io::Read;
use std::time::Duration;

use super::auth::{AUTH_ORIGIN, network_token};

const MAX_RESPONSE_BYTES: u64 = 256 * 1024;
const MAX_QUERY_CHARS: usize = 128;
const MAX_LOCATION_ID_CHARS: usize = 64;
const MAX_PROVIDERS: u16 = 50;
const REQUEST_TIMEOUT: Duration = Duration::from_secs(12);

#[derive(Debug, Clone, Serialize, Deserialize)]
pub(crate) struct LocationUi {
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
    #[serde(default)]
    pub lat: f64,
    #[serde(default)]
    pub lon: f64,
}

fn clean(value: Option<&str>, limit: usize) -> String {
    value.unwrap_or_default().split_whitespace().collect::<Vec<_>>().join(" ")
        .replace('|', " ").chars().take(limit).collect()
}

pub(super) fn authorized_request(method: &str, path: &str, payload: Option<Value>) -> Result<Value> {
    let token = network_token().context("URnetwork sign-in is required")?;
    let client = reqwest::blocking::Client::builder()
        .timeout(REQUEST_TIMEOUT)
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .build()?;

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
    let value = authorized_request("GET", "/network/provider-locations", None)?;
    parse_locations(&value)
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
    parse_locations(&value)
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

pub(crate) fn find_providers(location_id: &str, count: u16) -> Result<Vec<ProviderUi>> {
    let location_id = validate_location_id(location_id)?;
    let count = count.clamp(1, MAX_PROVIDERS);
    let value = authorized_request(
        "POST",
        "/network/find-providers",
        Some(json!({"location_id": location_id, "count": count})),
    )?;
    let ids = value.get("client_ids").and_then(Value::as_array)
        .context("unexpected URnetwork provider response")?;
    let mut out = Vec::new();
    for id in ids {
        let id = clean(id.as_str(), 128);
        if !id.is_empty() {
            out.push(ProviderUi {
                id,
                speed: 0,
                tier: 0,
                country: String::new(),
                lat: 0.0,
                lon: 0.0,
            });
        }
    }
    Ok(out)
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
        "specs": {"specs": [spec]},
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
        let coordinates = location.and_then(|l| {
            l.get("city_coordinates").or_else(|| l.get("region_coordinates"))
        }).and_then(Value::as_object);
        out.push(ProviderUi {
            id,
            speed: row.get("estimated_bytes_per_second").and_then(Value::as_i64).unwrap_or(0),
            tier: row.get("tier").and_then(Value::as_i64).unwrap_or(0) as i32,
            country: location
                .and_then(|l| l.get("country").and_then(Value::as_str))
                .map(|v| clean(Some(v), 64))
                .unwrap_or_default(),
            lat: coordinates.and_then(|c| c.get("lat").and_then(Value::as_f64)).unwrap_or(0.0),
            lon: coordinates.and_then(|c| c.get("lon").and_then(Value::as_f64)).unwrap_or(0.0),
        });
    }
    Ok(out)
}

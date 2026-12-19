//! Read-only account statistics for the in-module URnetwork screen.
//!
//! These are the same authenticated endpoints the official client uses for
//! its account view. Only display fields are returned; tokens and e-mail
//! addresses stay in the daemon's root-owned state directory.

use anyhow::Result;
use serde_json::{Value, json};

use super::locations::authorized_request;

fn string_at(value: &Value, pointer: &str) -> String {
    value.pointer(pointer).and_then(Value::as_str).unwrap_or("").trim().to_string()
}

fn number_at(value: &Value, pointer: &str) -> f64 {
    value.pointer(pointer).and_then(Value::as_f64).unwrap_or(0.0)
}

fn int_at(value: &Value, pointer: &str) -> i64 {
    value.pointer(pointer).and_then(Value::as_i64).unwrap_or(0)
}

pub(crate) fn account_snapshot() -> Result<Value> {
    let user = authorized_request("GET", "/network/user", None)?;
    let ranking = authorized_request("GET", "/network/ranking", None)?;
    let reliability = authorized_request("GET", "/network/reliability", None)?;
    let provider_status = authorized_request("GET", "/network/provider-status", None)?;

    let providers = provider_status.get("providers").and_then(Value::as_array)
        .map(|rows| {
            rows.iter().take(10).map(|row| {
                json!({
                    "reason": string_at(row, "/reason"),
                    "reason_text": string_at(row, "/reason_text"),
                    "country": string_at(row, "/country/country"),
                })
            })
            .collect::<Vec<_>>()
        })
        .unwrap_or_default();

    Ok(json!({
        "ok": true,
        "user_name": string_at(&user, "/network_user/user_name"),
        "network_name": string_at(&user, "/network_user/network_name"),
        "verified": user.pointer("/network_user/verified").and_then(Value::as_bool).unwrap_or(false),
        "ranking": {
            "net_mib_count": number_at(&ranking, "/network_ranking/net_mib_count"),
            "leaderboard_rank": int_at(&ranking, "/network_ranking/leaderboard_rank"),
            "rank_points": int_at(&ranking, "/network_ranking/rank_points"),
            "rank_blocks": int_at(&ranking, "/network_ranking/rank_blocks"),
            "rank_streak": int_at(&ranking, "/network_ranking/rank_streak"),
        },
        "reliability": {
            "mean": number_at(&reliability, "/reliability_window/mean_reliability_weight"),
            "max_client_count": int_at(&reliability, "/reliability_window/max_client_count"),
        },
        "providers": providers,
    }))
}

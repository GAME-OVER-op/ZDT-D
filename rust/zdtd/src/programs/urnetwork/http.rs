//! Shared HTTP client for URnetwork API requests.
//!
//! Requests go out directly by default. When the user configures an outbound
//! (`api_proxy` in setting.json), every API call is sent through it instead —
//! this keeps sign-in, locations and account stats usable on networks where
//! api.bringyour.com is blocked at TCP level.

use anyhow::{Context, Result};
use std::time::Duration;

use super::settings::load_setting;

pub(super) fn api_client(timeout: Duration) -> Result<reqwest::blocking::Client> {
    let mut builder = reqwest::blocking::Client::builder()
        .timeout(timeout)
        .redirect(reqwest::redirect::Policy::none());
    let proxy = load_setting().api_proxy.trim().to_string();
    if proxy.is_empty() {
        // Never inherit environment proxies: the daemon must reach the API
        // either directly or through the explicit outbound above.
        builder = builder.no_proxy();
    } else {
        builder = builder
            .proxy(reqwest::Proxy::all(&proxy).with_context(|| format!("invalid URnetwork api proxy: {proxy}"))?);
    }
    Ok(builder.build()?)
}

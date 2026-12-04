use anyhow::Result;

use crate::settings;

use super::runtime;

/// Start urnetwork if enabled, with API settings context.
pub fn start_if_enabled(api_settings: &settings::ApiSettings) -> Result<()> {
    runtime::start_if_enabled_with_settings(api_settings)
}

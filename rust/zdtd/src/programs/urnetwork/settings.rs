use anyhow::{Context, Result};
use log::warn;
use std::{fs, path::Path};

use super::model::*;

pub fn load_ports() -> PortJson {
    let path = Path::new(PORT_JSON);
    if !path.is_file() {
        return PortJson::default();
    }
    match fs::read_to_string(path) {
        Ok(s) => serde_json::from_str::<PortJson>(&s).unwrap_or_else(|e| {
            warn!("urnetwork: failed to parse port.json: {} -> using defaults", e);
            PortJson::default()
        }),
        Err(e) => {
            warn!("urnetwork: failed to read port.json: {} -> using defaults", e);
            PortJson::default()
        }
    }
}

pub fn save_ports(ports: &PortJson) -> Result<()> {
    write_json(Path::new(PORT_JSON), ports)
}

pub fn load_setting() -> UrnetworkSetting {
    let path = Path::new(SETTING_JSON);
    if !path.is_file() {
        return UrnetworkSetting::default();
    }
    match fs::read_to_string(path) {
        Ok(s) => serde_json::from_str::<UrnetworkSetting>(&s).unwrap_or_else(|e| {
            warn!("urnetwork: failed to parse setting.json: {} -> using defaults", e);
            UrnetworkSetting::default()
        }),
        Err(e) => {
            warn!("urnetwork: failed to read setting.json: {} -> using defaults", e);
            UrnetworkSetting::default()
        }
    }
}

pub fn save_setting(setting: &UrnetworkSetting) -> Result<()> {
    write_json(Path::new(SETTING_JSON), setting)
}

fn write_json<T: serde::Serialize>(path: &Path, value: &T) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).with_context(|| format!("mkdir {}", parent.display()))?;
    }
    let json = serde_json::to_string_pretty(value).context("serialize json")?;
    let tmp = path.with_extension("json.tmp");
    fs::write(&tmp, json.as_bytes()).with_context(|| format!("write {}", tmp.display()))?;
    fs::rename(&tmp, path).with_context(|| format!("rename {}", path.display()))?;
    Ok(())
}

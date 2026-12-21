use anyhow::{Context, Result, bail};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde_json::{Value, json};
use std::{
    fs::{self, DirBuilder, OpenOptions},
    io::{Read, Write},
    os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use super::model::URNETWORK_ROOT;

pub(super) const AUTH_ORIGIN: &str = "https://api.bringyour.com";
const MAX_RESPONSE_BYTES: u64 = 64 * 1024;
static TEMP_ID: AtomicU64 = AtomicU64::new(0);

pub(super) fn state_dir() -> PathBuf {
    Path::new(URNETWORK_ROOT).join("account")
}

fn legacy_state_dir() -> PathBuf {
    Path::new(URNETWORK_ROOT).join("state")
}

/// Move the account file from the old `state/` layout into `account/`.
/// The legacy file is removed only after the private copy is in place.
fn migrate_legacy_token(dir: &Path) {
    let legacy = legacy_state_dir().join("jwt");
    let target = dir.join("jwt");
    if target.exists() || !legacy.is_file() {
        return;
    }
    let Ok(meta) = fs::symlink_metadata(&legacy) else { return };
    if meta.uid() != 0 || meta.mode() & 0o077 != 0 || meta.len() > MAX_RESPONSE_BYTES {
        return;
    }
    DirBuilder::new().recursive(true).mode(0o700).create(dir).ok();
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700)).ok();
    if fs::copy(&legacy, &target).is_ok() {
        fs::set_permissions(&target, fs::Permissions::from_mode(0o600)).ok();
        let _ = fs::remove_file(&legacy);
    } else {
        let _ = fs::remove_file(&target);
    }
}

pub(super) fn network_token() -> Option<String> {
    let dir = state_dir();
    migrate_legacy_token(&dir);
    let path = dir.join("jwt");
    let dir_meta = fs::symlink_metadata(dir).ok()?;
    let token_meta = fs::symlink_metadata(&path).ok()?;
    if !dir_meta.is_dir() || dir_meta.uid() != 0 || dir_meta.mode() & 0o077 != 0
        || !token_meta.is_file() || token_meta.uid() != 0 || token_meta.mode() & 0o077 != 0
        || token_meta.len() > MAX_RESPONSE_BYTES
    {
        return None;
    }
    let token = fs::read_to_string(path).ok()?;
    let token = token.trim();
    let now = SystemTime::now().duration_since(UNIX_EPOCH).ok()?.as_secs();
    valid_token(token, now).then(|| token.to_owned())
}

pub(crate) fn is_authorized() -> bool {
    network_token().is_some()
}

/// Remove the stored token (current and legacy layouts). The official client
/// also signs the session out server-side; the CLI stack has no such endpoint,
/// so dropping the local token is the supported path here.
pub(crate) fn sign_out() -> Result<()> {
    let current = state_dir().join("jwt");
    let legacy = legacy_state_dir().join("jwt");
    let mut removed = false;
    if current.is_file() {
        fs::remove_file(&current).context("remove URnetwork token")?;
        removed = true;
    }
    if legacy.is_file() {
        let _ = fs::remove_file(&legacy);
        removed = true;
    }
    if !removed {
        bail!("URnetwork is not signed in");
    }
    Ok(())
}

fn valid_token(token: &str, now: u64) -> bool {
    // This is an expiry/format check, not signature verification. Only a token
    // returned by the HTTPS verification endpoint is persisted by zdtd.
    let mut parts = token.split('.');
    let (Some(header), Some(payload), Some(signature), None) =
        (parts.next(), parts.next(), parts.next(), parts.next()) else { return false; };
    if ![header, payload, signature].iter().all(|part| {
        !part.is_empty() && part.bytes().all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-'))
    }) {
        return false;
    }
    let Ok(payload) = URL_SAFE_NO_PAD.decode(payload) else { return false; };
    let Ok(Value::Object(claims)) = serde_json::from_slice(&payload) else { return false; };
    claims.get("exp").is_none_or(|exp| exp.as_u64().is_some_and(|exp| exp > now))
}

pub(crate) fn send_code(email: &str) -> Result<()> {
    request("verify-send", json!({"user_auth": validate_email(email)?, "use_numeric": true}))?;
    Ok(())
}

pub(crate) fn verify_code(email: &str, code: &str) -> Result<()> {
    let email = validate_email(email)?;
    let code = code.trim();
    if code.is_empty() || code.len() > 64 || code.chars().any(char::is_control) {
        bail!("invalid URnetwork verification code");
    }
    let response = request("verify", json!({"user_auth": email, "verify_code": code}))?;
    let token = response.pointer("/network/by_jwt").and_then(Value::as_str)
        .filter(|token| !token.trim().is_empty())
        .or_else(|| response.get("by_jwt").and_then(Value::as_str))
        .map(str::trim)
        .context("URnetwork did not return an authentication token")?;
    let now = SystemTime::now().duration_since(UNIX_EPOCH)?.as_secs();
    if !valid_token(token, now) {
        bail!("URnetwork returned an invalid or expired authentication token");
    }
    save_token(&state_dir(), token)
}

fn validate_email(email: &str) -> Result<&str> {
    let email = email.trim();
    if email.is_empty() || email.len() > 320 || email.chars().any(char::is_whitespace) {
        bail!("invalid URnetwork email");
    }
    Ok(email)
}

fn request(action: &str, payload: Value) -> Result<Value> {
    let response = super::http::api_client(Duration::from_secs(12))?
        .post(format!("{AUTH_ORIGIN}/auth/{action}"))
        .header(reqwest::header::CONTENT_TYPE, "application/json")
        .body(payload.to_string())
        .send()
        .map_err(|_| anyhow::anyhow!("URnetwork authentication service is unavailable"))?;
    if !response.status().is_success() {
        bail!("URnetwork authentication rejected (HTTP {})", response.status());
    }
    let mut bytes = Vec::new();
    response.take(MAX_RESPONSE_BYTES + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > MAX_RESPONSE_BYTES {
        bail!("URnetwork authentication response is too large");
    }
    if bytes.iter().all(u8::is_ascii_whitespace) && action == "verify-send" {
        return Ok(json!({}));
    }
    let value: Value = serde_json::from_slice(&bytes)
        .map_err(|_| anyhow::anyhow!("invalid URnetwork authentication response"))?;
    if !value.is_object()
        || value.get("error").is_some_and(|v| !v.is_null() && v.as_bool() != Some(false))
        || value.get("message").and_then(Value::as_str).is_some_and(|v| !v.trim().is_empty())
    {
        bail!("URnetwork authentication rejected");
    }
    Ok(value)
}

fn save_token(dir: &Path, token: &str) -> Result<()> {
    DirBuilder::new().recursive(true).mode(0o700).create(dir)
        .context("create URnetwork private state")?;
    let meta = fs::symlink_metadata(dir)?;
    if !meta.is_dir() || meta.uid() != 0 {
        bail!("URnetwork state path is not a root-owned directory");
    }
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
    let id = TEMP_ID.fetch_add(1, Ordering::Relaxed);
    let tmp = dir.join(format!(".login-{}-{id}.tmp", std::process::id()));
    let mut file = OpenOptions::new().create_new(true).write(true).mode(0o600).open(&tmp)?;
    let result = (|| -> Result<()> {
        file.write_all(token.as_bytes())?;
        file.sync_all()?;
        fs::rename(&tmp, dir.join("jwt"))?;
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result.context("write URnetwork authentication state")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checks_token_shape_and_expiry() {
        let token = |claims: &[u8]| format!("e30.{}.test", URL_SAFE_NO_PAD.encode(claims));
        assert!(valid_token(&token(br#"{"exp":101}"#), 100));
        assert!(!valid_token(&token(br#"{"exp":100}"#), 100));
        assert!(!valid_token(&token(br#"{"exp":"101"}"#), 100));
        assert!(valid_token(&token(br#"{}"#), 100));
        assert!(!valid_token("invalid", 100));
        assert!(!valid_token("e30.e30.test.extra", 100));
    }
}

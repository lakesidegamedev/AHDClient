//! Server-driven feature flags for optional online game surfaces (`world` and `sandbox`).
//!
//! Fetches `GET https://ahousedividedgame.com/api/client-flags`, validates strictly
//! against the fixed host allowlist, caches the last good response on disk, and
//! fails closed (both disabled) when never fetched or malformed.

use std::io::Read;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Manager, Url};

use crate::{ONLINE_URL, SANDBOX_HOST, SANDBOX_URL, WORLD_HOST, WORLD_URL};

const FLAGS_URL: &str = "https://ahousedividedgame.com/api/client-flags";
const FLAGS_FILE: &str = "client-flags.json";
const MAX_RESPONSE_BYTES: u64 = 16_384;
const MAX_LABEL_CHARS: usize = 40;
const CACHE_TTL_SECS: u64 = 300;
const FETCH_TIMEOUT_SECS: u64 = 8;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ClientFeatureFlag {
  pub enabled: bool,
  pub url: String,
  pub label: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ClientFeatures {
  pub world: ClientFeatureFlag,
  pub sandbox: ClientFeatureFlag,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ClientFlags {
  pub version: u32,
  pub features: ClientFeatures,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CachedFlags {
  fetched_at_secs: u64,
  flags: ClientFlags,
}

impl Default for ClientFlags {
  fn default() -> Self {
    Self {
      version: 1,
      features: ClientFeatures {
        world: ClientFeatureFlag {
          enabled: true,
          url: WORLD_URL.to_string(),
          label: "World Divided".to_string(),
        },
        sandbox: ClientFeatureFlag {
          enabled: false,
          url: SANDBOX_URL.to_string(),
          label: "Sandbox".to_string(),
        },
      },
    }
  }
}

fn memory_store() -> &'static Mutex<Option<CachedFlags>> {
  static STORE: OnceLock<Mutex<Option<CachedFlags>>> = OnceLock::new();
  STORE.get_or_init(|| Mutex::new(None))
}

fn now_secs() -> u64 {
  SystemTime::now()
    .duration_since(UNIX_EPOCH)
    .map(|duration| duration.as_secs())
    .unwrap_or(0)
}

fn flags_path(app: &AppHandle) -> Option<PathBuf> {
  app.path().app_data_dir().ok().map(|dir| dir.join(FLAGS_FILE))
}

fn sanitize_label(raw: &str, fallback: &str) -> String {
  let trimmed = raw.trim();
  if trimmed.is_empty() {
    return fallback.to_string();
  }
  let clean: String = trimmed
    .chars()
    .filter(|ch| !ch.is_control())
    .take(MAX_LABEL_CHARS)
    .collect();
  if clean.trim().is_empty() { fallback.to_string() } else { clean }
}

fn sanitize_feature(raw: Option<&ClientFeatureFlag>, expected_host: &str, canonical_url: &str, fallback_label: &str) -> ClientFeatureFlag {
  let Some(item) = raw else {
    return ClientFeatureFlag {
      enabled: false,
      url: canonical_url.to_string(),
      label: fallback_label.to_string(),
    };
  };
  let url_ok = Url::parse(&item.url).ok().is_some_and(|parsed| {
    parsed.scheme() == "https"
      && parsed.port_or_known_default() == Some(443)
      && parsed.username().is_empty()
      && parsed.password().is_none()
      && parsed.query().is_none()
      && parsed.fragment().is_none()
      && parsed.host_str() == Some(expected_host)
  });
  if !url_ok {
    return ClientFeatureFlag {
      enabled: false,
      url: canonical_url.to_string(),
      label: fallback_label.to_string(),
    };
  }
  ClientFeatureFlag {
    enabled: item.enabled,
    url: canonical_url.to_string(),
    label: sanitize_label(&item.label, fallback_label),
  }
}

/// Strictly validates a server response payload against the known host allowlist.
pub(crate) fn parse_flags_json(bytes: &[u8]) -> Option<ClientFlags> {
  if bytes.len() as u64 > MAX_RESPONSE_BYTES {
    return None;
  }
  let raw: serde_json::Value = serde_json::from_slice(bytes).ok()?;
  if raw.get("version")?.as_u64()? != 1 {
    return None;
  }
  let features = raw.get("features")?;
  let world_raw = features.get("world").and_then(|v| serde_json::from_value::<ClientFeatureFlag>(v.clone()).ok());
  let sandbox_raw = features.get("sandbox").and_then(|v| serde_json::from_value::<ClientFeatureFlag>(v.clone()).ok());
  Some(ClientFlags {
    version: 1,
    features: ClientFeatures {
      world: sanitize_feature(world_raw.as_ref(), WORLD_HOST, WORLD_URL, "World Divided"),
      sandbox: sanitize_feature(sandbox_raw.as_ref(), SANDBOX_HOST, SANDBOX_URL, "Sandbox"),
    },
  })
}

fn read_disk_cache(app: &AppHandle) -> Option<CachedFlags> {
  let path = flags_path(app)?;
  let bytes = std::fs::read(path).ok()?;
  let parsed: CachedFlags = serde_json::from_slice(&bytes).ok()?;
  let serialized = serde_json::to_vec(&parsed.flags).ok()?;
  let validated = parse_flags_json(&serialized)?;
  Some(CachedFlags {
    fetched_at_secs: parsed.fetched_at_secs,
    flags: validated,
  })
}

fn write_disk_cache(app: &AppHandle, cached: &CachedFlags) {
  let Some(path) = flags_path(app) else { return };
  if let Some(parent) = path.parent() {
    let _ = std::fs::create_dir_all(parent);
  }
  if let Ok(bytes) = serde_json::to_vec(cached) {
    let _ = std::fs::write(path, bytes);
  }
}

fn load_cached(app: &AppHandle) -> Option<CachedFlags> {
  if let Ok(guard) = memory_store().lock() {
    if let Some(cached) = guard.clone() {
      return Some(cached);
    }
  }
  let disk = read_disk_cache(app)?;
  if let Ok(mut guard) = memory_store().lock() {
    *guard = Some(disk.clone());
  }
  Some(disk)
}

fn store_cached(app: &AppHandle, flags: ClientFlags) -> CachedFlags {
  let cached = CachedFlags {
    fetched_at_secs: now_secs(),
    flags,
  };
  if let Ok(mut guard) = memory_store().lock() {
    *guard = Some(cached.clone());
  }
  write_disk_cache(app, &cached);
  cached
}

pub(crate) fn current_flags(app: &AppHandle) -> ClientFlags {
  load_cached(app).map(|cached| cached.flags).unwrap_or_default()
}

pub(crate) fn is_world_enabled() -> bool {
  memory_store()
    .lock()
    .ok()
    .and_then(|guard| guard.as_ref().map(|cached| cached.flags.features.world.enabled))
    .unwrap_or(true)
}

pub(crate) fn is_sandbox_enabled() -> bool {
  memory_store()
    .lock()
    .ok()
    .and_then(|guard| guard.as_ref().map(|cached| cached.flags.features.sandbox.enabled))
    .unwrap_or(false)
}

#[allow(dead_code)]
pub(crate) fn enabled_game_origins(app: &AppHandle) -> Vec<&'static str> {
  let flags = current_flags(app);
  let mut list = vec![ONLINE_URL];
  if flags.features.world.enabled {
    list.push(WORLD_URL);
  }
  if flags.features.sandbox.enabled {
    list.push(SANDBOX_URL);
  }
  list
}

fn fetch_remote_flags() -> Option<ClientFlags> {
  let agent = ureq::AgentBuilder::new()
    .timeout(Duration::from_secs(FETCH_TIMEOUT_SECS))
    .redirects(0)
    .build();
  let response = agent
    .get(FLAGS_URL)
    .set("Accept", "application/json")
    .set("User-Agent", concat!("AHDClient/", env!("CARGO_PKG_VERSION")))
    .call()
    .ok()?;
  if response.status() != 200 {
    return None;
  }
  let mut buf = Vec::new();
  response
    .into_reader()
    .take(MAX_RESPONSE_BYTES + 1)
    .read_to_end(&mut buf)
    .ok()?;
  parse_flags_json(&buf)
}

/// Prime the in-memory flag cache from disk on app startup and refresh in the background.
pub(crate) fn warm(app: AppHandle) {
  let _ = load_cached(&app);
  tauri::async_runtime::spawn_blocking(move || {
    if let Some(flags) = fetch_remote_flags() {
      let _ = store_cached(&app, flags);
    }
  });
}

#[tauri::command]
pub(crate) async fn get_client_flags(app: AppHandle) -> Result<ClientFlags, String> {
  let cached = load_cached(&app);
  let is_stale = cached
    .as_ref()
    .map(|entry| now_secs().saturating_sub(entry.fetched_at_secs) >= CACHE_TTL_SECS)
    .unwrap_or(true);
  if is_stale {
    let app_clone = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
      if let Some(flags) = fetch_remote_flags() {
        let _ = store_cached(&app_clone, flags);
      }
    });
  }
  Ok(cached.map(|entry| entry.flags).unwrap_or_default())
}

#[tauri::command]
pub(crate) async fn refresh_client_flags(app: AppHandle) -> Result<ClientFlags, String> {
  let app_clone = app.clone();
  let fetched = tauri::async_runtime::spawn_blocking(fetch_remote_flags)
    .await
    .map_err(|_| "client flags refresh failed".to_string())?;
  if let Some(flags) = fetched {
    return Ok(store_cached(&app_clone, flags).flags);
  }
  Ok(current_flags(&app))
}

#[cfg(test)]
mod tests {
  use super::{parse_flags_json, ClientFlags};

  #[test]
  fn defaults_world_on_and_sandbox_off() {
    let flags = ClientFlags::default();
    assert_eq!(flags.version, 1);
    assert!(flags.features.world.enabled);
    assert!(!flags.features.sandbox.enabled);
    assert_eq!(flags.features.world.url, "https://world.ahousedividedgame.com");
    assert_eq!(flags.features.sandbox.url, "https://sandbox.ahousedividedgame.com");
  }

  #[test]
  fn parses_valid_server_payload() {
    let json = br#"{
      "version": 1,
      "features": {
        "world": { "enabled": true, "url": "https://world.ahousedividedgame.com", "label": "World Divided" },
        "sandbox": { "enabled": false, "url": "https://sandbox.ahousedividedgame.com", "label": "Sandbox" }
      }
    }"#;
    let parsed = parse_flags_json(json).expect("valid payload");
    assert!(parsed.features.world.enabled);
    assert!(!parsed.features.sandbox.enabled);
    assert_eq!(parsed.features.world.label, "World Divided");
  }

  #[test]
  fn rejects_wrong_version_or_spoofed_hosts() {
    let wrong_version = br#"{"version":2,"features":{}}"#;
    assert!(parse_flags_json(wrong_version).is_none());

    let spoofed = br#"{
      "version": 1,
      "features": {
        "world": { "enabled": true, "url": "https://evil.example/world", "label": "Evil" },
        "sandbox": { "enabled": true, "url": "https://sandbox.ahousedividedgame.com:8443", "label": "BadPort" }
      }
    }"#;
    let parsed = parse_flags_json(spoofed).expect("sanitized payload");
    assert!(!parsed.features.world.enabled);
    assert!(!parsed.features.sandbox.enabled);
    assert_eq!(parsed.features.world.url, "https://world.ahousedividedgame.com");
    assert_eq!(parsed.features.sandbox.url, "https://sandbox.ahousedividedgame.com");
  }
}

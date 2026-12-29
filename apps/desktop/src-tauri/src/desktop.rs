//! Desktop-only half of AHDClient: the local singleplayer game process, the
//! per-world data directories, immutable game versions, and the guarded
//! desktop windows (embedded or separate) for the local game and the live
//! site. Nothing here compiles on Android or iOS; see `mobile.rs` for the
//! single-webview model those platforms use.

use std::fs::{self, File, OpenOptions};
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Emitter, Listener, Manager, State, Url, WebviewUrl, WebviewWindowBuilder, WindowEvent, WebviewBuilder, LogicalPosition, LogicalSize};
use tauri_plugin_notification::NotificationExt;
use tauri_plugin_opener::OpenerExt;
use tauri_plugin_shell::process::{CommandChild, CommandEvent};
use tauri_plugin_shell::ShellExt;
use fs2::FileExt;

use crate::{game_versions, node_path};
use crate::{help_destination, is_frame_resource, is_online_navigation_allowed, linked_account, HelpDestination, ONLINE_HOST, ONLINE_URL, SANDBOX_HOST, SANDBOX_URL, WORLD_URL};

const SETTINGS_SHORTCUT_SCRIPT: &str = r#"
document.addEventListener('keydown', function (event) {
  // Escape belongs to the game (it closes the game's own dialogs). Settings
  // is Ctrl or Cmd plus comma and Ask is Ctrl or Cmd plus K; the native menu carries the same accelerator.
  if ((event.ctrlKey || event.metaKey) && !event.altKey && !event.shiftKey && event.key === ',' && !event.repeat) {
    event.preventDefault();
    window.location.href = 'ahdclient://settings';
  } else if ((event.ctrlKey || event.metaKey) && !event.altKey && !event.shiftKey && (event.key === 'k' || event.key === 'K') && !event.repeat) {
    event.preventDefault();
    window.location.href = 'ahdclient://ask';
  }
}, true);
"#;

fn handle_settings_shortcut(app: &AppHandle, url: &Url) -> bool {
  if url.scheme() == "ahdclient" && url.host_str() == Some("ask") {
    let ask_app = app.clone();
    tauri::async_runtime::spawn(async move { let _ = crate::ask::open_ask_window(ask_app).await; });
    return true;
  }
  if url.scheme() != "ahdclient" || url.host_str() != Some("settings") { return false; }
  let _ = app.emit("client:settings", ());
  if let Some(main) = app.get_webview_window("main") {
    let _ = main.show();
    let _ = main.set_focus();
  }
  true
}

/// How long a start may take before we give up. The first run downloads
/// MongoDB (30 to 100 MB), so this has to survive a slow connection.
const START_TIMEOUT: Duration = Duration::from_secs(900);
/// A new world bootstraps thirty countries; give the request room.
const REQUEST_TIMEOUT: Duration = Duration::from_secs(900);
const LOG_TAIL: usize = 40;

/// The local game window may only navigate within its own loopback origin.
/// Anything else (wiki, Discord, an outside link) goes to the system browser.
fn is_local_game_url(url: &Url, port: u16) -> bool {
  url.scheme() == "http"
    && matches!(url.host_str(), Some("127.0.0.1") | Some("localhost"))
    && url.port() == Some(port)
}

// ---------------------------------------------------------------------------
// Worlds: one data directory per slot
// ---------------------------------------------------------------------------


#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
struct WorldMeta {
  slot: String,
  name: String,
  preset: String,
  created_at: String,
  last_played_at: String,
  #[serde(default)]
  turn: Option<u64>,
  #[serde(default)]
  character: Option<String>,
  #[serde(default)]
  setup: Option<serde_json::Value>,
  /// Game version this world last ran on. Missing on worlds made before 2.11.
  #[serde(default)]
  game_version: Option<String>,
  /// Pre-1.20 world that stays on the Classic game and is never upgraded.
  #[serde(default)]
  classic: bool,
}

/// Record the runtime a world just opened on. A world that opens on Classic is
/// pinned there for good; a newer stamp is never replaced by an older one.
fn stamped(mut meta: WorldMeta, version: Option<&str>, classic: bool) -> WorldMeta {
  meta.classic = meta.classic || classic;
  if let Some(version) = version {
    let older = meta.game_version.as_deref().is_some_and(|old| version_tuple(old) > version_tuple(version));
    if !older { meta.game_version = Some(version.to_string()); }
  }
  meta
}

fn version_tuple(v: &str) -> Vec<u64> { v.split('.').map(|p| p.parse().unwrap_or(0)).collect() }

fn now_iso() -> String {
  let secs = std::time::SystemTime::now()
    .duration_since(std::time::UNIX_EPOCH)
    .map(|d| d.as_secs())
    .unwrap_or(0);
  // Civil-time conversion without a chrono dependency (Howard Hinnant's algorithm).
  let days = (secs / 86_400) as i64;
  let (h, m, s) = ((secs / 3600) % 24, (secs / 60) % 60, secs % 60);
  let z = days + 719_468;
  let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
  let doe = z - era * 146_097;
  let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
  let y = yoe + era * 400;
  let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
  let mp = (5 * doy + 2) / 153;
  let d = doy - (153 * mp + 2) / 5 + 1;
  let mth = if mp < 10 { mp + 3 } else { mp - 9 };
  let y = if mth <= 2 { y + 1 } else { y };
  format!("{y:04}-{mth:02}-{d:02}T{h:02}:{m:02}:{s:02}Z")
}

/// Slot names become directory names; keep them boring.
fn valid_slot(slot: &str) -> bool {
  !slot.is_empty()
    && slot.len() <= 64
    && slot.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
}

pub(crate) fn worlds_dir(app: &AppHandle) -> Result<PathBuf, String> {
  let dir = app.path().app_data_dir().map_err(|e| e.to_string())?.join("worlds");
  fs::create_dir_all(&dir).map_err(|e| format!("cannot create {}: {e}", dir.display()))?;
  Ok(dir)
}

fn world_dir(app: &AppHandle, slot: &str) -> Result<PathBuf, String> {
  if !valid_slot(slot) {
    return Err(format!("invalid world slot {slot:?}"));
  }
  Ok(worlds_dir(app)?.join(slot))
}

fn read_meta(dir: &PathBuf) -> Option<WorldMeta> {
  let raw = fs::read_to_string(dir.join("world.json")).ok()?;
  serde_json::from_str(&raw).ok()
}

fn write_meta(dir: &PathBuf, meta: &WorldMeta) -> Result<(), String> {
  fs::create_dir_all(dir).map_err(|e| e.to_string())?;
  let tmp = dir.join("world.json.tmp");
  fs::write(&tmp, serde_json::to_vec_pretty(meta).map_err(|e| e.to_string())?).map_err(|e| e.to_string())?;
  fs::rename(&tmp, dir.join("world.json")).map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) fn list_worlds(app: AppHandle) -> Result<Vec<WorldMeta>, String> {
  let mut worlds: Vec<WorldMeta> = fs::read_dir(worlds_dir(&app)?)
    .map_err(|e| e.to_string())?
    .flatten()
    .filter(|entry| entry.path().is_dir())
    .filter_map(|entry| read_meta(&entry.path()))
    .map(|mut meta| { meta.classic = game_versions::world_is_classic(meta.game_version.as_deref(), meta.classic); meta })
    .collect();
  worlds.sort_by(|a, b| b.last_played_at.cmp(&a.last_played_at));
  Ok(worlds)
}

#[tauri::command]
pub(crate) fn create_world(app: AppHandle, slot: String, name: String, preset: String, setup: Option<serde_json::Value>, classic: Option<bool>) -> Result<WorldMeta, String> {
  let dir = world_dir(&app, &slot)?;
  if dir.join("world.json").exists() {
    return Err(format!("a world named {slot:?} already exists"));
  }
  // A Classic world is stamped with the Classic runtime it will always open on.
  let (game_version, classic) = if classic.unwrap_or(false) {
    let version = match game_versions::choose_runtime(true, game_versions::current_version(&app).as_deref(), &game_versions::installed_classic(&app), None)? {
      game_versions::Runtime::Classic(version) => version,
      game_versions::Runtime::Current => game_versions::current_version(&app).unwrap_or_else(|| game_versions::FALLBACK_STAMP.to_string()),
    };
    (version, true)
  } else {
    let version = game_versions::current_version(&app).unwrap_or_else(|| game_versions::FALLBACK_STAMP.to_string());
    let classic = game_versions::is_classic_version(&version);
    (version, classic)
  };
  let now = now_iso();
  let meta = WorldMeta {
    slot,
    name,
    preset,
    created_at: now.clone(),
    last_played_at: now,
    turn: None,
    character: None,
    setup,
    game_version: Some(game_version),
    classic,
  };
  write_meta(&dir, &meta)?;
  Ok(meta)
}

#[tauri::command]
pub(crate) fn touch_world(
  app: AppHandle,
  slot: String,
  turn: Option<u64>,
  character: Option<String>,
) -> Result<WorldMeta, String> {
  let dir = world_dir(&app, &slot)?;
  let mut meta = read_meta(&dir).ok_or_else(|| format!("no world at {slot:?}"))?;
  meta.last_played_at = now_iso();
  if turn.is_some() {
    meta.turn = turn;
  }
  if character.is_some() {
    meta.character = character;
  }
  write_meta(&dir, &meta)?;
  Ok(meta)
}

#[tauri::command]
pub(crate) fn delete_world(app: AppHandle, game: State<'_, Game>, slot: String) -> Result<(), String> {
  if game.0.lock().map_err(|_| "game state poisoned")?.slot.as_deref() == Some(slot.as_str()) {
    return Err("stop the game before deleting the world it is playing".into());
  }
  let dir = world_dir(&app, &slot)?;
  if !dir.join("world.json").exists() {
    return Err(format!("no world at {slot:?}"));
  }
  fs::remove_dir_all(&dir).map_err(|e| e.to_string())
}

// ---------------------------------------------------------------------------
// Managing worlds: rename, size, export, import, old autosaves
// ---------------------------------------------------------------------------

fn slot_is_running(game: &State<'_, Game>, slot: &str) -> Result<bool, String> {
  Ok(game.0.lock().map_err(|_| "game state poisoned")?.slot.as_deref() == Some(slot))
}

fn clean_name(name: &str) -> Result<String, String> {
  let name: String = name.split_whitespace().collect::<Vec<_>>().join(" ");
  if name.is_empty() {
    return Err("Give the world a name.".into());
  }
  if name.chars().count() > 60 {
    return Err("That name is too long. Use 60 characters or fewer.".into());
  }
  Ok(name)
}

#[tauri::command]
pub(crate) fn rename_world(app: AppHandle, game: State<'_, Game>, slot: String, name: String) -> Result<WorldMeta, String> {
  if slot_is_running(&game, &slot)? {
    return Err("Stop the world before renaming it.".into());
  }
  let dir = world_dir(&app, &slot)?;
  let mut meta = read_meta(&dir).ok_or_else(|| format!("no world at {slot:?}"))?;
  meta.name = clean_name(&name)?;
  write_meta(&dir, &meta)?;
  Ok(meta)
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct WorldSize {
  slot: String,
  size_bytes: u64,
}

/// Disk use per world. Walks the folders, so the screen asks for it after it
/// has drawn rather than with the list.
#[tauri::command]
pub(crate) async fn world_sizes(app: AppHandle) -> Result<Vec<WorldSize>, String> {
  let root = worlds_dir(&app)?;
  tauri::async_runtime::spawn_blocking(move || {
    fs::read_dir(&root)
      .map(|entries| {
        entries
          .flatten()
          .filter(|e| e.path().join("world.json").is_file())
          .filter_map(|e| Some(WorldSize { slot: e.file_name().into_string().ok()?, size_bytes: crate::world_archive::dir_size(&e.path()) }))
          .collect()
      })
      .map_err(|e| e.to_string())
  })
  .await
  .map_err(|e| e.to_string())?
}

/// Ask where to save, then pack the world. Returns the file written, or None
/// when the player cancelled the dialog.
#[tauri::command]
pub(crate) async fn export_world(app: AppHandle, game: State<'_, Game>, slot: String, title: String) -> Result<Option<String>, String> {
  use tauri_plugin_dialog::DialogExt;
  if slot_is_running(&game, &slot)? {
    return Err("Stop the world before exporting it.".into());
  }
  let dir = world_dir(&app, &slot)?;
  let mut meta = read_meta(&dir).ok_or_else(|| format!("no world at {slot:?}"))?;
  meta.classic = game_versions::world_is_classic(meta.game_version.as_deref(), meta.classic);
  let meta_json = serde_json::to_vec_pretty(&meta).map_err(|e| e.to_string())?;
  let suggested = format!("{slot}.ahdworld");
  let picked = {
    let app = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
      app.dialog().file().set_title(&title).set_file_name(&suggested).add_filter("AHD world", &["ahdworld"]).blocking_save_file()
    })
    .await
    .map_err(|e| e.to_string())?
  };
  let Some(picked) = picked else { return Ok(None) };
  let mut dest = picked.into_path().map_err(|e| e.to_string())?;
  if dest.extension().is_none() {
    dest.set_extension("ahdworld");
  }
  let out = dest.clone();
  tauri::async_runtime::spawn_blocking(move || crate::world_archive::export_world(&dir, &out, &meta_json))
    .await
    .map_err(|e| e.to_string())??;
  Ok(Some(dest.display().to_string()))
}

/// Unpack an archive as a new world. The version stamp and Classic pin travel
/// with the file; an existing world is never touched.
fn import_into(root: &std::path::Path, archive: &std::path::Path) -> Result<WorldMeta, String> {
  let staging = root.join(format!(".import-{}-{}", std::process::id(), now_iso().replace(':', "")));
  fs::create_dir_all(&staging).map_err(|e| e.to_string())?;
  let result = (|| -> Result<WorldMeta, String> {
    let raw = crate::world_archive::unpack_world(archive, &staging)?;
    let mut meta: WorldMeta = serde_json::from_slice(&raw).map_err(|_| "That file is not an AHD world.".to_string())?;
    let _ = fs::remove_file(staging.join(RESTORE_MARKER));
    let _ = fs::remove_file(staging.join(".ahdclient.lock"));
    let base = if valid_slot(&meta.slot) { meta.slot.clone() } else { "imported-world".to_string() };
    meta.slot = crate::world_archive::free_slot(root, &base);
    meta.classic = game_versions::world_is_classic(meta.game_version.as_deref(), meta.classic);
    write_meta(&staging, &meta)?;
    fs::rename(&staging, root.join(&meta.slot)).map_err(|e| e.to_string())?;
    Ok(meta)
  })();
  if result.is_err() {
    let _ = fs::remove_dir_all(&staging);
  }
  result
}

/// Ask for a world file and add it as a new world. None when cancelled.
#[tauri::command]
pub(crate) async fn import_world(app: AppHandle, title: String) -> Result<Option<WorldMeta>, String> {
  use tauri_plugin_dialog::DialogExt;
  let root = worlds_dir(&app)?;
  let picked = {
    let app = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
      app.dialog().file().set_title(&title).add_filter("AHD world", &["ahdworld"]).blocking_pick_file()
    })
    .await
    .map_err(|e| e.to_string())?
  };
  let Some(picked) = picked else { return Ok(None) };
  let path = picked.into_path().map_err(|e| e.to_string())?;
  tauri::async_runtime::spawn_blocking(move || import_into(&root, &path))
    .await
    .map_err(|e| e.to_string())?
    .map(Some)
}

/// Delete all but the newest `keep` autosaves. Manual and safety saves are
/// never touched. Returns how many were removed.
fn tidy_autosaves_in(world: &std::path::Path, keep: usize) -> Result<usize, String> {
  let mut removed = 0;
  for save in list_saves_in(world).into_iter().filter(|s| s.kind == "auto").skip(keep) {
    match delete_save_in(world, &save.id) {
      Ok(()) => removed += 1,
      Err(e) if e.contains("about to be loaded") => {}
      Err(e) => return Err(e),
    }
  }
  Ok(removed)
}

#[tauri::command]
pub(crate) fn delete_old_autosaves(app: AppHandle, game: State<'_, Game>, slot: String, keep: usize) -> Result<usize, String> {
  if slot_is_running(&game, &slot)? {
    return Err("Stop the world before clearing its autosaves.".into());
  }
  tidy_autosaves_in(&world_dir(&app, &slot)?, keep.min(50))
}

// ---------------------------------------------------------------------------
// Save slots
//
// The game writes saves into `<world>/saves/<id>/` (a `save.json` the list
// reads and the database dump it describes). Listing, deleting and queueing a
// load work straight from disk so they also work while the world is stopped,
// which is when the worlds screen offers them. Loading never touches the
// database from here: it leaves a marker, and the next start of the world
// applies it before the game opens.
// ---------------------------------------------------------------------------

const RESTORE_MARKER: &str = "restore-pending.json";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct SaveMeta {
  id: String,
  kind: String,
  name: String,
  #[serde(default)]
  turn: Option<i64>,
  #[serde(default)]
  preset: Option<String>,
  #[serde(default)]
  mode: Option<String>,
  #[serde(default)]
  character_name: Option<String>,
  created_at: String,
  #[serde(default)]
  size_bytes: u64,
}

/// `YYYYMMDDTHHMMSSZ-xxxxxx`, the id shape the game mints. Anything else is
/// never joined onto a path.
fn valid_save_id(id: &str) -> bool {
  let bytes = id.as_bytes();
  bytes.len() == 23
    && bytes[..8].iter().all(u8::is_ascii_digit)
    && bytes[8] == b'T'
    && bytes[9..15].iter().all(u8::is_ascii_digit)
    && bytes[15] == b'Z'
    && bytes[16] == b'-'
    && bytes[17..].iter().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(b))
}

fn read_save_meta(saves: &std::path::Path, id: &str) -> Option<SaveMeta> {
  let dir = saves.join(id);
  if !dir.join("world.ahdsave").is_file() {
    return None;
  }
  let meta: SaveMeta = serde_json::from_str(&fs::read_to_string(dir.join("save.json")).ok()?).ok()?;
  (meta.id == id).then_some(meta)
}

fn list_saves_in(world: &std::path::Path) -> Vec<SaveMeta> {
  let saves = world.join("saves");
  let mut out: Vec<SaveMeta> = fs::read_dir(&saves)
    .into_iter()
    .flatten()
    .flatten()
    .filter_map(|entry| entry.file_name().into_string().ok())
    .filter(|id| valid_save_id(id))
    .filter_map(|id| read_save_meta(&saves, &id))
    .collect();
  out.sort_by(|a, b| b.created_at.cmp(&a.created_at));
  out
}

fn pending_load(world: &std::path::Path) -> Option<String> {
  let raw = fs::read_to_string(world.join(RESTORE_MARKER)).ok()?;
  serde_json::from_str::<serde_json::Value>(&raw).ok()?.get("saveId")?.as_str().map(str::to_string)
}

fn delete_save_in(world: &std::path::Path, id: &str) -> Result<(), String> {
  if !valid_save_id(id) {
    return Err(format!("invalid save id {id:?}"));
  }
  if pending_load(world).as_deref() == Some(id) {
    return Err("That save is about to be loaded.".into());
  }
  let dir = world.join("saves").join(id);
  if !dir.is_dir() {
    return Err("That save no longer exists.".into());
  }
  fs::remove_dir_all(&dir).map_err(|e| e.to_string())
}

fn queue_load_in(world: &std::path::Path, id: &str) -> Result<SaveMeta, String> {
  if !valid_save_id(id) {
    return Err(format!("invalid save id {id:?}"));
  }
  let meta = read_save_meta(&world.join("saves"), id).ok_or("That save no longer exists.")?;
  let marker = serde_json::json!({ "saveId": id, "requestedAt": now_iso() });
  let tmp = world.join(format!("{RESTORE_MARKER}.tmp"));
  fs::write(&tmp, serde_json::to_vec_pretty(&marker).map_err(|e| e.to_string())?).map_err(|e| e.to_string())?;
  fs::rename(&tmp, world.join(RESTORE_MARKER)).map_err(|e| e.to_string())?;
  Ok(meta)
}

#[tauri::command]
pub(crate) fn list_world_saves(app: AppHandle, slot: String) -> Result<Vec<SaveMeta>, String> {
  Ok(list_saves_in(&world_dir(&app, &slot)?))
}

#[tauri::command]
pub(crate) fn delete_world_save(app: AppHandle, slot: String, id: String) -> Result<(), String> {
  delete_save_in(&world_dir(&app, &slot)?, &id)
}

/// Queue a save to be loaded on the next start of this world. The caller stops
/// the world first (if it is running) and starts it again afterwards.
#[tauri::command]
pub(crate) fn request_world_save_load(app: AppHandle, game: State<'_, Game>, slot: String, id: String) -> Result<SaveMeta, String> {
  if game.0.lock().map_err(|_| "game state poisoned")?.slot.as_deref() == Some(slot.as_str()) {
    return Err("stop the world before loading a save into it".into());
  }
  queue_load_in(&world_dir(&app, &slot)?, &id)
}

// ---------------------------------------------------------------------------
// The game process
// ---------------------------------------------------------------------------

#[derive(Default)]
struct GameInner {
  generation: u64,
  child: Option<CommandChild>,
  /// Set by the output drain when the supervisor process terminates, so a
  /// stop can wait for the real exit instead of guessing with a sleep.
  exited: Option<Arc<AtomicBool>>,
  port: Option<u16>,
  slot: Option<String>,
  hosted: bool,
  world_lease: Option<File>,
}

struct Game(Mutex<GameInner>, tokio::sync::Mutex<()>);

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct GameInfo {
  running: bool,
  hosted: bool,
  port: Option<u16>,
  slot: Option<String>,
  url: Option<String>,
  /// Address friends on the same network can open, only while hosting.
  lan_url: Option<String>,
}

impl GameInner {
  fn info(&self) -> GameInfo {
    GameInfo {
      running: self.child.is_some(),
      hosted: self.hosted,
      port: self.port,
      slot: self.slot.clone(),
      url: self.port.map(|p| format!("http://127.0.0.1:{p}")),
      lan_url: if self.hosted { self.port.zip(crate::hosting::lan_address()).map(|(p, ip)| crate::hosting::share_url(ip, p)) } else { None },
    }
  }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct GameLogEvent {
  line: String,
}

fn free_port() -> Result<u16, String> {
  TcpListener::bind(("127.0.0.1", 0))
    .and_then(|l| l.local_addr())
    .map(|a| a.port())
    .map_err(|e| format!("no free loopback port: {e}"))
}

fn launcher_script(dir: &std::path::Path) -> Result<PathBuf, String> {
  let path = dir.join("launch.mjs");
  if !path.exists() {
    return Err(format!(
      "game resources are missing ({}). This build was packaged without the game.",
      path.display()
    ));
  }
  Ok(path)
}

/// How long a stop waits for the supervisor to finish on its own. It stops
/// MongoDB through the database's own shutdown command and waits for the
/// checkpoint, which is what keeps the last turn on disk; killing it early
/// would only be needed for a supervisor that stopped answering its pipe.
const STOP_TIMEOUT: Duration = Duration::from_secs(20);

/// A world taken out of the shared state, still shutting down. Holding the
/// world lease here keeps the same world from being opened again until its
/// database has finished writing.
struct Stopping {
  child: Option<CommandChild>,
  exited: Option<Arc<AtomicBool>>,
  _lease: Option<File>,
}

/// Clears the running world from the shared state and hands back what still
/// has to be shut down. Quick: the slow wait happens in `wait_stopped`, off
/// the lock.
fn detach_locked(inner: &mut GameInner) -> Stopping {
  inner.generation = inner.generation.wrapping_add(1);
  let stopping = Stopping { child: inner.child.take(), exited: inner.exited.take(), _lease: inner.world_lease.take() };
  inner.port = None;
  inner.slot = None;
  inner.hosted = false;
  stopping
}

fn wait_stopped(stopping: Stopping) {
  let Stopping { child, exited, .. } = stopping;
  if let Some(mut child) = child {
    // Ask the Node supervisor to stop its server and MongoDB first. A direct
    // kill terminates only the supervisor and can strand the world processes.
    if child.write(b"shutdown\n").is_ok() {
      let started = std::time::Instant::now();
      while started.elapsed() < STOP_TIMEOUT {
        if exited.as_ref().is_some_and(|flag| flag.load(Ordering::SeqCst)) {
          break;
        }
        std::thread::sleep(Duration::from_millis(100));
      }
    }
    // Fallback for a supervisor that never exited: kill is harmless once it
    // has already gone.
    if !exited.as_ref().is_some_and(|flag| flag.load(Ordering::SeqCst)) {
      let _ = child.kill();
    }
  }
}

fn stop_locked(inner: &mut GameInner) {
  wait_stopped(detach_locked(inner));
}

/// True while a world is running, which is when closing the window has to
/// save first.
pub(crate) fn world_running(app: &AppHandle) -> bool {
  app.try_state::<Game>().and_then(|g| g.0.lock().ok().map(|i| i.child.is_some())).unwrap_or(false)
}

fn acquire_world_lease(home: &std::path::Path) -> Result<File, String> {
  let path = home.join(".ahdclient.lock");
  let file = OpenOptions::new().create(true).read(true).write(true).open(&path)
    .map_err(|e| format!("cannot open world lock {}: {e}", path.display()))?;
  file.try_lock_exclusive().map_err(|_| "This world is already open in another AHDClient instance.".to_string())?;
  Ok(file)
}

#[tauri::command]
pub(crate) fn game_status(game: State<'_, Game>) -> Result<GameInfo, String> {
  Ok(game.0.lock().map_err(|_| "game state poisoned")?.info())
}

#[tauri::command]
pub(crate) async fn game_stop(app: AppHandle, game: State<'_, Game>, quit: Option<bool>) -> Result<GameInfo, String> {
  if let Some(view) = app.get_webview("game-embedded") { let _ = view.close(); }
  if let Some(window) = app.get_webview_window("game") {
    let _ = window.close();
  }
  let stopping = {
    let mut inner = game.0.lock().map_err(|_| "game state poisoned")?;
    detach_locked(&mut inner)
  };
  // The wait can take many seconds: do it on a blocking thread and outside
  // the lock so status checks and the UI keep answering.
  tauri::async_runtime::spawn_blocking(move || wait_stopped(stopping))
    .await
    .map_err(|e| format!("stopping the world failed: {e}"))?;
  if quit == Some(true) {
    app.exit(0);
  }
  Ok(game.0.lock().map_err(|_| "game state poisoned")?.info())
}

/// Start the local game for a world slot. Resolves once the server says it is
/// ready, or fails with the tail of its output. Log lines stream to the
/// launcher as `game:log` events the whole time, so a first-run MongoDB
/// download is visible rather than a frozen button.
#[tauri::command]
pub(crate) async fn game_start(app: AppHandle, game: State<'_, Game>, slot: String, hosted: Option<bool>) -> Result<GameInfo, String> {
  let _start_guard = game.1.try_lock().map_err(|_| "a world is already starting")?;
  let home = world_dir(&app, &slot)?;
  if !home.join("world.json").exists() {
    return Err(format!("no world at {slot:?}"));
  }
  // Pick the runtime before anything starts: a Classic world must never be
  // opened by a newer game, and a missing Classic runtime asks for the download.
  let meta = read_meta(&home);
  let world_classic = game_versions::world_is_classic(meta.as_ref().and_then(|m| m.game_version.as_deref()), meta.as_ref().is_some_and(|m| m.classic));
  let current = game_versions::current_version(&app);
  let runtime = game_versions::choose_runtime(
    world_classic,
    current.as_deref(),
    &game_versions::installed_classic(&app),
    meta.as_ref().and_then(|m| m.game_version.as_deref()),
  )?;
  let (runtime_dir, runtime_version) = match &runtime {
    game_versions::Runtime::Classic(version) => (game_versions::runtime_dir(&app, version)?, Some(version.clone())),
    game_versions::Runtime::Current => (game_versions::game_dir(&app)?, current),
  };
  let generation = {
    let mut inner = game.0.lock().map_err(|_| "game state poisoned")?;
    if inner.child.is_some() {
      if inner.slot.as_deref() == Some(slot.as_str()) {
        return Ok(inner.info());
      }
      stop_locked(&mut inner);
    }
    inner.generation = inner.generation.wrapping_add(1);
    inner.generation
  };
  let world_lease = acquire_world_lease(&home)?;

  let script = node_path::path_for_node(&launcher_script(&runtime_dir)?);
  let launch_dir = script.parent().ok_or("game resource directory is missing")?;
  let runtime_home = app.path().app_data_dir().map_err(|e| e.to_string())?.join("runtime");
  fs::create_dir_all(&runtime_home).map_err(|e| format!("cannot create {}: {e}", runtime_home.display()))?;
  let hosted = hosted.unwrap_or(false);
  let mut mongo_port = free_port()?;
  // A hosted world keeps the port friends were given; a busy one falls back
  // to a free port, which is then remembered instead.
  let port = if hosted {
    let chosen = crate::hosting::choose_host_port(
      crate::hosting::read_preferred_port(&home),
      &[mongo_port],
      crate::hosting::host_port_free,
      || loop {
        let candidate = free_port()?;
        if candidate != mongo_port && crate::hosting::host_port_free(candidate) { break Ok(candidate); }
      },
    )?;
    crate::hosting::remember_port(&home, chosen);
    chosen
  } else {
    let mut port = free_port()?;
    while port == mongo_port { port = free_port()?; }
    port
  };
  let mut command = app
    .shell()
    // Named ahd-node, not node: Linux packages install sidecars into
    // /usr/bin, and a plain "node" would collide with the system one.
    .sidecar("ahd-node")
    .map_err(|e| format!("bundled Node is missing: {e}"))?
    .current_dir(launch_dir)
    .args([
      script.to_string_lossy().as_ref(),
      "--port",
      &port.to_string(),
      "--mongo-port",
      &mongo_port.to_string(),
      "--home",
      node_path::path_for_node(&home).to_string_lossy().as_ref(),
      "--runtime-home",
      node_path::path_for_node(&runtime_home).to_string_lossy().as_ref(),
      "--no-browser",
      "--parent-pid",
      &std::process::id().to_string(),
    ])
    .env("NODE_ENV", "production")
    // The first account in this isolated world owns its moderation panel.
    // Since every client world has its own database, bans remain world-only.
    .env("SINGLEPLAYER_ADMIN", "1");
  if hosted {
    command = command.arg("--host");
  }
  if let Ok(mongod) = std::env::var("MONGOD_PATH") {
    command = command.env("MONGOD_PATH", mongod);
  }

  let (mut rx, child) = command.spawn().map_err(|e| format!("could not start the game: {e}"))?;
  let exited = Arc::new(AtomicBool::new(false));
  {
    let mut inner = game.0.lock().map_err(|_| "game state poisoned")?;
    if inner.generation != generation {
      let _ = child.kill();
      return Err("world start cancelled".into());
    }
    inner.child = Some(child);
    inner.exited = Some(exited.clone());
    inner.port = Some(port);
    inner.slot = Some(slot.clone());
    inner.hosted = hosted;
    inner.world_lease = Some(world_lease);
  }

  let ready_marker = format!("ready at http://127.0.0.1:{port}");
  let mut tail: Vec<String> = Vec::new();
  let started = tokio::time::Instant::now();

  loop {
    let remaining = START_TIMEOUT.checked_sub(started.elapsed()).unwrap_or(Duration::ZERO);
    let event = match tokio::time::timeout(remaining, rx.recv()).await {
      Ok(Some(event)) => event,
      Ok(None) => {
        fail_start(&app, &game, &tail, generation);
        return Err(format!("the game exited before it was ready:\n{}", tail.join("\n")));
      }
      Err(_) => {
        fail_start(&app, &game, &tail, generation);
        return Err(format!(
          "the game did not become ready within {} seconds:\n{}",
          START_TIMEOUT.as_secs(),
          tail.join("\n")
        ));
      }
    };
    match event {
      CommandEvent::Stdout(bytes) | CommandEvent::Stderr(bytes) => {
        let line = String::from_utf8_lossy(&bytes).trim_end().to_string();
        if line.is_empty() {
          continue;
        }
        let _ = app.emit("game:log", GameLogEvent { line: line.clone() });
        tail.push(line.clone());
        if tail.len() > LOG_TAIL {
          tail.remove(0);
        }
        if line.contains(&ready_marker) {
          break;
        }
      }
      CommandEvent::Terminated(status) => {
        exited.store(true, Ordering::SeqCst);
        fail_start(&app, &game, &tail, generation);
        return Err(format!(
          "the game exited with code {:?} before it was ready:\n{}",
          status.code,
          tail.join("\n")
        ));
      }
      CommandEvent::Error(message) => {
        tail.push(message);
      }
      _ => {}
    }
  }

  // The world is open: remember which game it ran on.
  if let Some(meta) = read_meta(&home) {
    let _ = write_meta(&home, &stamped(meta, runtime_version.as_deref(), world_classic));
  }

  // Keep draining after readiness so the pipe never fills, and notice exits.
  let drain_app = app.clone();
  tauri::async_runtime::spawn(async move {
    while let Some(event) = rx.recv().await {
      match event {
        CommandEvent::Stdout(bytes) | CommandEvent::Stderr(bytes) => {
          let line = String::from_utf8_lossy(&bytes).trim_end().to_string();
          if !line.is_empty() {
            let _ = drain_app.emit("game:log", GameLogEvent { line });
          }
        }
        CommandEvent::Terminated(status) => {
          exited.store(true, Ordering::SeqCst);
          if let Some(game) = drain_app.try_state::<Game>() {
            if let Ok(mut inner) = game.0.lock() {
              if inner.generation != generation { break; }
              inner.child = None;
              inner.port = None;
              inner.slot = None;
            }
          }
          let _ = drain_app.emit(
            "game:exited",
            GameLogEvent { line: format!("game exited with code {:?}", status.code) },
          );
          if let Some(view) = drain_app.get_webview("game-embedded") { let _ = view.close(); }
          if let Some(window) = drain_app.get_webview_window("game") {
            let _ = window.close();
          }
          break;
        }
        _ => {}
      }
    }
  });

  let _ = touch_world(app.clone(), slot, None, None);
  Ok(game.0.lock().map_err(|_| "game state poisoned")?.info())
}

fn fail_start(app: &AppHandle, game: &State<'_, Game>, tail: &[String], generation: u64) {
  if let Ok(mut inner) = game.0.lock() {
    if inner.generation != generation { return; }
    stop_locked(&mut inner);
  }
  let _ = app.emit("game:exited", GameLogEvent { line: tail.last().cloned().unwrap_or_default() });
}

/// Proxy an HTTP request to the running game for the launcher (new game,
/// status). The launcher webview has no network access of its own by CSP;
/// routing through here keeps that true and keeps the game's loopback-only
/// gate honest, since the Host header is exactly what a browser would send.
#[tauri::command]
pub(crate) async fn game_request(
  game: State<'_, Game>,
  method: String,
  path: String,
  body: Option<serde_json::Value>,
) -> Result<serde_json::Value, String> {
  let port = game
    .0
    .lock()
    .map_err(|_| "game state poisoned")?
    .port
    .ok_or("the game is not running")?;
  if !path.starts_with("/api/singleplayer/") || path.contains("..") || path.contains(['\r', '\n', '\\']) {
    return Err(format!("refusing request path {path:?}"));
  }
  let url = format!("http://127.0.0.1:{port}{path}");
  let method = method.to_ascii_uppercase();
  tauri::async_runtime::spawn_blocking(move || {
    let agent = ureq::AgentBuilder::new().timeout(REQUEST_TIMEOUT).redirects(0).build();
    let request = agent.request(&method, &url).set("Accept", "application/json");
    let response = match body {
      Some(json) => request.send_json(json),
      None => request.call(),
    };
    match response {
      Ok(res) => res.into_json::<serde_json::Value>().map_err(|e| format!("bad response from the game: {e}")),
      Err(ureq::Error::Status(code, res)) => {
        let detail = res
          .into_json::<serde_json::Value>()
          .ok()
          .and_then(|v| v.get("error").and_then(|e| e.as_str()).map(str::to_string))
          .unwrap_or_else(|| format!("HTTP {code}"));
        Err(detail)
      }
      Err(e) => Err(format!("could not reach the game: {e}")),
    }
  })
  .await
  .map_err(|e| e.to_string())?
}
struct StatisticsConsent(AtomicBool);

#[tauri::command]
pub(crate) fn set_statistics_consent(consent: State<'_, StatisticsConsent>, enabled: bool) {
  consent.0.store(enabled, Ordering::SeqCst);
}

#[tauri::command]
pub(crate) async fn submit_statistics(app: AppHandle, consent: State<'_, StatisticsConsent>, report: serde_json::Value) -> Result<(), String> {
  if !consent.0.load(Ordering::SeqCst) { return Err("statistics sharing is disabled".into()); }
  let body = serde_json::to_string(&report).map_err(|_| "invalid report")?;
  if body.len() > 8192 { return Err("report is too large".into()); }
  tauri::async_runtime::spawn_blocking(move || {
    if !app.state::<StatisticsConsent>().0.load(Ordering::SeqCst) { return Err("statistics sharing is disabled".into()); }
    // A separate HTTP client with no WebView cookies, credentials, redirect
    // following, device identifiers, or request/response-body logging.
    let agent = ureq::AgentBuilder::new().timeout(Duration::from_secs(10)).redirects(0).build();
    let response = agent.post("https://ahousedividedgame.com/api/client/statistics")
      .set("Content-Type", "application/json")
      .set("User-Agent", "AHDClient/2")
      .send_string(&body).map_err(|_| "statistics delivery unavailable")?;
    if response.status() == 202 { Ok(()) } else { Err("statistics delivery unavailable".into()) }
  }).await.map_err(|_| "statistics delivery failed")?
}

#[tauri::command]
pub(crate) async fn link_account(app: AppHandle, separate_window: Option<bool>) -> Result<(), String> {
  let url: Url = format!("{ONLINE_URL}/client/link").parse().map_err(|_| "invalid account URL")?;
  if separate_window.unwrap_or(false) { open_online_url(app, url).await }
  else { open_embedded_view(&app, url, None, true) }
}

/// True when an online view is being sent to the live site's maintenance
/// screen. The account link view refuses that page and tells the launcher
/// instead: single-player runs locally, so the online down-window must never
/// look like the local game failing.
fn is_online_maintenance_page(url: &Url) -> bool {
  url.scheme() == "https"
    && matches!(url.host_str(), Some(crate::ONLINE_HOST) | Some("www.ahousedividedgame.com"))
    && url.path().trim_end_matches('/') == "/maintenance"
}

// ---------------------------------------------------------------------------
// Windows
// ---------------------------------------------------------------------------

const EMBEDDED_TOP: f64 = 48.0;

fn desktop_user_agent() -> String {
  let platform = match std::env::consts::OS {
    "windows" => "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/128.0.0.0 Safari/537.36",
    "macos" => "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 Version/17.0 Safari/605.1.15",
    _ => "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/128.0.0.0 Safari/537.36",
  };
  format!("{platform} AHDClient-Desktop/{}", env!("CARGO_PKG_VERSION"))
}

fn close_embedded(app: &AppHandle) {
  for label in EMBEDDED_LABELS {
    if let Some(view) = app.get_webview(label) { let _ = view.close(); }
  }
}

#[tauri::command]
pub(crate) fn close_embedded_game(app: AppHandle) {
  close_embedded(&app);
}

/// Every embedded child the launcher owns. Each sits above the launcher DOM,
/// so launcher dialogs must hide (never close) these while open; hiding keeps
/// the current path and session, closing would lose them.
const EMBEDDED_LABELS: [&str; 2] = ["game-embedded", "online-embedded"];

/// Hide the embedded child webviews so launcher DOM dialogs (settings,
/// diagnostics) work above them, or show them again when the dialogs close.
/// The views are never closed or navigated here, so the child keeps its
/// current path (including /profile) and session throughout.
#[tauri::command]
pub(crate) fn set_embedded_visible(app: AppHandle, visible: bool) -> Result<(), String> {
  for label in EMBEDDED_LABELS {
    if let Some(view) = app.get_webview(label) {
      if visible {
        view.show().map_err(|e| e.to_string())?;
      } else {
        view.hide().map_err(|e| e.to_string())?;
      }
    }
  }
  if visible {
    if let Some(main) = app.get_webview_window("main") {
      let _ = main.set_focus();
    }
  }
  Ok(())
}

/// Pure part of a game-view refresh: only a URL on the running game's own
/// loopback origin+port may be reloaded, and it reloads on its current path.
/// Anything else (multiplayer, an external page, a stale port from a previous
/// world) is refused, so a refresh can never navigate the player away from
/// the local game or across worlds. Returns the refreshed path for display.
fn refresh_target(current: &Url, port: u16) -> Result<String, String> {
  if !is_local_game_url(current, port) {
    return Err("the game view is not on the running local game".into());
  }
  match current.query() {
    Some(query) => Ok(format!("{}?{query}", current.path())),
    None => Ok(current.path().to_string()),
  }
}

/// Reload the local game view on its current path so funds, map, country and
/// briefing pages pick up the turn that just advanced. Embedded and separate
/// windows are both supported; multiplayer views are never touched.
#[tauri::command]
pub(crate) fn refresh_game_view(app: AppHandle, game: State<'_, Game>) -> Result<String, String> {
  let port = game
    .0
    .lock()
    .map_err(|_| "game state poisoned")?
    .port
    .ok_or("the game is not running")?;
  if let Some(view) = app.get_webview("game-embedded") {
    let current = view.url().map_err(|e| e.to_string())?;
    let path = refresh_target(&current, port)?;
    view.navigate(current).map_err(|e| e.to_string())?;
    return Ok(path);
  }
  if let Some(window) = app.get_webview_window("game") {
    let current = window.url().map_err(|e| e.to_string())?;
    let path = refresh_target(&current, port)?;
    window.navigate(current).map_err(|e| e.to_string())?;
    return Ok(path);
  }
  Err("no local game view is open".into())
}

// ---------------------------------------------------------------------------
// Browser basics: reload, back, forward, zoom, and the native menu
// ---------------------------------------------------------------------------

/// Game views in the order a menu action should reach them. Embedded views
/// come first because they sit inside the main window.
const GAME_VIEW_LABELS: [&str; 4] = ["game-embedded", "online-embedded", "game", "online"];

const ZOOM_MIN: f64 = 0.5;
const ZOOM_MAX: f64 = 3.0;
const ZOOM_STEP: f64 = 0.1;

fn active_game_view(app: &AppHandle) -> Option<tauri::Webview> {
  GAME_VIEW_LABELS.iter().find_map(|label| app.get_webview(label))
}

/// The zoom after one step, kept to one decimal so repeated steps never drift.
fn next_zoom(current: f64, direction: &str) -> Result<f64, String> {
  let next = match direction {
    "in" => current + ZOOM_STEP,
    "out" => current - ZOOM_STEP,
    "reset" => 1.0,
    other => return Err(format!("unknown zoom direction {other:?}")),
  };
  Ok(((next.clamp(ZOOM_MIN, ZOOM_MAX)) * 10.0).round() / 10.0)
}

pub(crate) fn zoom_file(app: &AppHandle) -> Option<PathBuf> {
  app.path().app_config_dir().ok().map(|dir| dir.join("game-zoom.json"))
}

fn saved_zoom(app: &AppHandle) -> f64 {
  zoom_file(app)
    .and_then(|path| fs::read_to_string(path).ok())
    .and_then(|text| serde_json::from_str::<serde_json::Value>(&text).ok())
    .and_then(|json| json.get("zoom").and_then(|z| z.as_f64()))
    .map(|zoom| zoom.clamp(ZOOM_MIN, ZOOM_MAX))
    .unwrap_or(1.0)
}

fn save_zoom(app: &AppHandle, zoom: f64) {
  let Some(path) = zoom_file(app) else { return };
  if let Some(dir) = path.parent() { let _ = fs::create_dir_all(dir); }
  let _ = fs::write(path, serde_json::json!({ "zoom": zoom }).to_string());
}

/// Give every open game view the remembered zoom. Called after a view opens.
fn apply_saved_zoom(app: &AppHandle) {
  let zoom = saved_zoom(app);
  if (zoom - 1.0).abs() < f64::EPSILON { return; }
  for label in GAME_VIEW_LABELS {
    if let Some(view) = app.get_webview(label) { let _ = view.set_zoom(zoom); }
  }
}

/// Sync the launcher language to AHDGame's `ahd-locale` cookie for live,
/// sandbox, and local singleplayer origins.
#[tauri::command]
pub(crate) fn sync_game_locale(app: AppHandle, language: String) -> Result<(), String> {
  let locale = crate::normalize_game_locale(&language)?;
  crate::set_game_locale(&app, locale);
  let script = crate::locale_cookie_script(locale);
  let local_port = app.try_state::<Game>().and_then(|game| game.0.lock().ok().and_then(|inner| inner.port));
  let mut views: Vec<tauri::Webview> = Vec::new();
  for label in ["main", "online-embedded", "game-embedded", "online", "game"] {
    if let Some(view) = app.get_webview(label) {
      views.push(view);
    }
  }
  for view in views {
    for host in [ONLINE_HOST, SANDBOX_HOST] {
      let raw = format!(
        "{}={locale}; Domain={host}; Path=/; Max-Age=31536000; SameSite=Lax; Secure",
        crate::LOCALE_COOKIE_NAME,
      );
      if let Ok(cookie) = tauri::webview::Cookie::parse(raw) {
        let _ = crate::webview_cookies::set_cookie(&app, &view, cookie);
      }
    }
    if local_port.is_some() {
      for host in ["127.0.0.1", "localhost"] {
        let raw = format!(
          "{}={locale}; Domain={host}; Path=/; Max-Age=31536000; SameSite=Lax",
          crate::LOCALE_COOKIE_NAME,
        );
        if let Ok(cookie) = tauri::webview::Cookie::parse(raw) {
          let _ = crate::webview_cookies::set_cookie(&app, &view, cookie);
        }
      }
    }
    if view.label() != "main" {
      let _ = view.eval(script.clone());
    }
  }
  Ok(())
}

/// Reload whichever game view is open, on its current page.
#[tauri::command]
pub(crate) fn game_reload(app: AppHandle) -> Result<(), String> {
  let view = active_game_view(&app).ok_or("no game view is open")?;
  view.eval("window.location.reload()").map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) fn game_back(app: AppHandle) -> Result<(), String> {
  let view = active_game_view(&app).ok_or("no game view is open")?;
  view.eval("window.history.back()").map_err(|e| e.to_string())
}

#[tauri::command]
pub(crate) fn game_forward(app: AppHandle) -> Result<(), String> {
  let view = active_game_view(&app).ok_or("no game view is open")?;
  view.eval("window.history.forward()").map_err(|e| e.to_string())
}

/// Zoom every open game view and remember the level for the next one.
/// `direction` is "in", "out" or "reset". Returns the new zoom factor.
#[tauri::command]
pub(crate) fn game_zoom(app: AppHandle, direction: String) -> Result<f64, String> {
  if active_game_view(&app).is_none() { return Err("no game view is open".into()); }
  let zoom = next_zoom(saved_zoom(&app), &direction)?;
  save_zoom(&app, zoom);
  for label in GAME_VIEW_LABELS {
    if let Some(view) = app.get_webview(label) { let _ = view.set_zoom(zoom); }
  }
  Ok(zoom)
}

fn toggle_game_fullscreen(app: &AppHandle) {
  let window = active_game_view(app)
    .map(|view| view.window())
    .or_else(|| app.get_window("main"));
  if let Some(window) = window {
    let on = window.is_fullscreen().unwrap_or(false);
    let _ = window.set_fullscreen(!on);
  }
}

/// Tauri's default menu (macOS needs its Edit entries or paste stops working)
/// plus a Game menu with the browser basics and the client's own actions.
fn build_menu(app: &AppHandle) -> tauri::Result<tauri::menu::Menu<tauri::Wry>> {
  use tauri::menu::{Menu, MenuItem, PredefinedMenuItem, Submenu};
  let menu = Menu::default(app)?;
  let item = |id: &str, text: &str, accel: &str| MenuItem::with_id(app, id, text, true, Some(accel));
  let game = Submenu::with_items(
    app,
    "Game",
    true,
    &[
      &item("game_reload", "Reload", "CmdOrCtrl+R")?,
      &item("game_back", "Back", if cfg!(target_os = "macos") { "Cmd+[" } else { "Alt+Left" })?,
      &item("game_forward", "Forward", if cfg!(target_os = "macos") { "Cmd+]" } else { "Alt+Right" })?,
      &PredefinedMenuItem::separator(app)?,
      &item("game_zoom_in", "Zoom in", "CmdOrCtrl+=")?,
      &item("game_zoom_out", "Zoom out", "CmdOrCtrl+-")?,
      &item("game_zoom_reset", "Actual size", "CmdOrCtrl+0")?,
      &item("game_fullscreen", "Full screen", if cfg!(target_os = "macos") { "Ctrl+Cmd+F" } else { "F11" })?,
      &PredefinedMenuItem::separator(app)?,
      &item("game_print", "Print...", "CmdOrCtrl+P")?,
      &PredefinedMenuItem::separator(app)?,
      &item("client_ask", "Ask about the game", "CmdOrCtrl+K")?,
      &item("client_end_turn", "End turn", "CmdOrCtrl+E")?,
      &item("client_settings", "Settings", "CmdOrCtrl+,")?,
      &item("client_shortcuts", "Keyboard shortcuts", "CmdOrCtrl+/")?,
    ],
  )?;
  menu.append(&game)?;
  Ok(menu)
}

fn bring_launcher_forward(app: &AppHandle) {
  if let Some(main) = app.get_webview_window("main") {
    let _ = main.show();
    let _ = main.set_focus();
  }
}

fn handle_menu_event(app: &AppHandle, id: &str) {
  match id {
    "game_reload" => { let _ = game_reload(app.clone()); }
    "game_back" => { let _ = game_back(app.clone()); }
    "game_forward" => { let _ = game_forward(app.clone()); }
    "game_zoom_in" => { let _ = game_zoom(app.clone(), "in".into()); }
    "game_zoom_out" => { let _ = game_zoom(app.clone(), "out".into()); }
    "game_zoom_reset" => { let _ = game_zoom(app.clone(), "reset".into()); }
    "game_fullscreen" => toggle_game_fullscreen(app),
    "game_print" => { if let Some(view) = active_game_view(app) { let _ = view.print(); } }
    "client_ask" => {
      let ask_app = app.clone();
      tauri::async_runtime::spawn(async move { let _ = crate::ask::open_ask_window(ask_app).await; });
    }
    "client_end_turn" => { let _ = app.emit("client:end-turn", ()); }
    "client_settings" => { bring_launcher_forward(app); let _ = app.emit("client:settings", ()); }
    "client_shortcuts" => { bring_launcher_forward(app); let _ = app.emit("client:shortcuts", ()); }
    _ => {}
  }
}

/// Handles a file the game page asks to download: it goes to the Downloads
/// folder under a name that never replaces another file, and a notice says
/// where it went. Files from anywhere other than the game page are refused.
fn download_handler(app: AppHandle, local_port: Option<u16>) -> impl Fn(tauri::Webview, tauri::webview::DownloadEvent<'_>) -> bool + Send + Sync + 'static {
  move |_webview, event| match event {
    tauri::webview::DownloadEvent::Requested { url, destination } => {
      let same_origin = match local_port {
        Some(port) => is_local_game_url(&url, port),
        None => is_online_navigation_allowed(&url),
      };
      if !crate::downloads::download_allowed(&url, same_origin) { return false; }
      let Ok(dir) = app.path().download_dir() else { return false };
      let name = crate::downloads::safe_file_name(destination);
      *destination = crate::downloads::unique_path(&dir, &name, |p| p.exists());
      true
    }
    tauri::webview::DownloadEvent::Finished { path, success, .. } => {
      let body = if success {
        match path.as_ref().and_then(|p| p.file_name()) {
          Some(name) => format!("{} is in your Downloads folder.", name.to_string_lossy()),
          None => "The file is in your Downloads folder.".to_string(),
        }
      } else {
        "The file could not be saved.".to_string()
      };
      let title = if success { "Saved" } else { "Download failed" };
      let _ = app.notification().builder().title(title).body(body).show();
      true
    }
    _ => true,
  }
}

fn open_embedded(app: &AppHandle, url: Url, local_port: Option<u16>) -> Result<(), String> {
  open_embedded_view(app, url, local_port, false)
}

fn open_embedded_view(app: &AppHandle, url: Url, local_port: Option<u16>, account_link: bool) -> Result<(), String> {
  close_embedded(app);
  let window = app.get_window("main").ok_or("launcher window is missing")?;
  let size = window.inner_size().map_err(|e| e.to_string())?
    .to_logical::<f64>(window.scale_factor().map_err(|e| e.to_string())?);
  let nav_app = app.clone();
  let popup_app = app.clone();
  let label = if local_port.is_some() { "game-embedded" } else { "online-embedded" };
  let builder = WebviewBuilder::new(label, WebviewUrl::External(url))
    .user_agent(&desktop_user_agent())
    .on_download(download_handler(app.clone(), local_port))
    .initialization_script(SETTINGS_SHORTCUT_SCRIPT)
    .initialization_script(crate::game_locale_init_script(app))
    .on_navigation(move |url| {
      if handle_settings_shortcut(&nav_app, url) { return false; }
      if is_frame_resource(url) { return true; }
      if account_link && is_online_maintenance_page(url) {
        let _ = nav_app.emit("account-link:maintenance", ());
        return false;
      }
      let allowed = match local_port {
        Some(port) => is_local_game_url(url, port),
        None => is_online_navigation_allowed(url),
      };
      if !allowed && matches!(url.scheme(), "https" | "http" | "mailto") {
        let _ = nav_app.opener().open_url(url.to_string(), None::<&str>);
      }
      allowed
    })
    .on_new_window(move |url, _| {
      if matches!(url.scheme(), "https" | "http" | "mailto") {
        let _ = popup_app.opener().open_url(url.to_string(), None::<&str>);
      }
      tauri::webview::NewWindowResponse::Deny
    });
  window.add_child(builder, LogicalPosition::new(0.0, EMBEDDED_TOP),
    LogicalSize::new(size.width, (size.height - EMBEDDED_TOP).max(1.0)))
    .map_err(|e| e.to_string())?;
  apply_saved_zoom(app);
  Ok(())
}



#[tauri::command]
pub(crate) async fn open_game_window(app: AppHandle, game: State<'_, Game>, path: Option<String>, separate_window: Option<bool>) -> Result<(), String> {
  let port = game
    .0
    .lock()
    .map_err(|_| "game state poisoned")?
    .port
    .ok_or("the game is not running")?;
  let path = path.unwrap_or_else(|| "/".to_string());
  if !path.starts_with('/') {
    return Err(format!("refusing game path {path:?}"));
  }
  let url: Url = format!("http://127.0.0.1:{port}{path}")
    .parse()
    .map_err(|e| format!("bad game URL: {e}"))?;

  if !separate_window.unwrap_or(false) {
    if let Some(existing) = app.get_webview_window("game") { let _ = existing.close(); }
    return open_embedded(&app, url, Some(port));
  }
  close_embedded(&app);
  if let Some(existing) = app.get_webview_window("game") {
    existing.navigate(url).map_err(|e| e.to_string())?;
    existing.set_focus().map_err(|e| e.to_string())?;
    return Ok(());
  }

  let nav_app = app.clone();
  let new_window_app = app.clone();
  let close_app = app.clone();
  let window = WebviewWindowBuilder::new(&app, "game", WebviewUrl::External(url))
    .user_agent(&desktop_user_agent())
    .on_download(download_handler(app.clone(), Some(port)))
    .initialization_script(SETTINGS_SHORTCUT_SCRIPT)
    .initialization_script(crate::game_locale_init_script(&app))
    .title("A House Divided")
    .inner_size(1440.0, 900.0)
    .center()
    .resizable(true)
    .on_navigation(move |url| {
      if handle_settings_shortcut(&nav_app, url) { return false; }
      if is_frame_resource(url) { return true; }
      if is_local_game_url(url, port) {
        true
      } else {
        let _ = nav_app.opener().open_url(url.to_string(), None::<&str>);
        false
      }
    })
    .on_new_window(move |url, _features| {
      let _ = new_window_app.opener().open_url(url.to_string(), None::<&str>);
      tauri::webview::NewWindowResponse::Deny
    })
    .build()
    .map_err(|e| e.to_string())?;
  apply_saved_zoom(&app);
  window.on_window_event(move |event| {
    if matches!(event, WindowEvent::CloseRequested { .. } | WindowEvent::Destroyed) {
      let _ = close_app.emit("game:window-closed", ());
      if let Some(main) = close_app.get_webview_window("main") {
        let _ = main.set_focus();
        let _ = main.show();
      }
    }
  });
  Ok(())
}

/// `target` is "live", "world", or "sandbox". Both "world" and "sandbox" are
/// gated by server-driven feature flags.
#[tauri::command]
pub(crate) async fn open_online_window(app: AppHandle, target: Option<String>, separate_window: Option<bool>) -> Result<(), String> {
  let flags = crate::client_flags::current_flags(&app);
  let base = match target.as_deref() {
    None | Some("live") => ONLINE_URL,
    Some("world") => {
      if !flags.features.world.enabled {
        return Err("World Divided is currently unavailable.".into());
      }
      WORLD_URL
    }
    Some("sandbox") => {
      if !flags.features.sandbox.enabled {
        return Err("Sandbox is currently unavailable.".into());
      }
      let account = linked_account(app.clone()).await?;
      if !account.is_some_and(|account| account.linked && account.supporter) {
        return Err("Sandbox requires supporter access. Link your supporter game account in Settings.".into());
      }
      SANDBOX_URL
    },
    Some(other) => return Err(format!("unknown online target {other:?}")),
  };
  let url: Url = base.parse().map_err(|e| format!("bad online URL: {e}"))?;
  if !separate_window.unwrap_or(false) {
    if let Some(existing) = app.get_webview_window("online") { let _ = existing.close(); }
    return open_embedded(&app, url, None);
  }
  close_embedded(&app);
  open_online_url(app, url).await
}

async fn open_online_url(app: AppHandle, url: Url) -> Result<(), String> {
  if let Some(existing) = app.get_webview_window("online") {
    existing.navigate(url).map_err(|e| e.to_string())?;
    existing.set_focus().map_err(|e| e.to_string())?;
    return Ok(());
  }
  let nav_app = app.clone();
  let new_window_app = app.clone();
  let close_app = app.clone();
  let title = if url.host_str() == Some(SANDBOX_HOST) {
    "A House Divided: Sandbox"
  } else {
    "A House Divided: Online"
  };
  let window = WebviewWindowBuilder::new(&app, "online", WebviewUrl::External(url))
    .user_agent(&desktop_user_agent())
    .on_download(download_handler(app.clone(), None))
    .initialization_script(SETTINGS_SHORTCUT_SCRIPT)
    .initialization_script(crate::game_locale_init_script(&app))
    .title(title)
    .inner_size(1280.0, 800.0)
    .center()
    .resizable(true)
    .on_navigation(move |url| {
      if handle_settings_shortcut(&nav_app, url) { return false; }
      if is_frame_resource(url) { return true; }
      if is_online_navigation_allowed(url) {
        true
      } else {
        let _ = nav_app.opener().open_url(url.to_string(), None::<&str>);
        false
      }
    })
    .on_new_window(move |url, _features| {
      let _ = new_window_app.opener().open_url(url.to_string(), None::<&str>);
      tauri::webview::NewWindowResponse::Deny
    })
    .build()
    .map_err(|e| e.to_string())?;
  apply_saved_zoom(&app);
  window.on_window_event(move |event| {
    if matches!(event, WindowEvent::CloseRequested { .. } | WindowEvent::Destroyed) {
      if let Some(main) = close_app.get_webview_window("main") {
        let _ = main.set_focus();
      }
    }
  });
  Ok(())
}

pub(crate) async fn open_briefing_url(app: AppHandle, url: Url) -> Result<(), String> {
  if let Some(view) = app.get_webview("online-embedded") {
    // A sandbox view must keep its own world and session.
    if view.url().ok().is_some_and(|u| u.host_str() == Some(crate::ONLINE_HOST)) {
      view.navigate(url).map_err(|_| "Cannot open game page.")?;
      if let Some(window) = app.get_window("main") {
        let _ = window.show();
        let _ = window.set_focus();
      }
      return Ok(());
    }
  }
  open_online_url(app, url).await
}

#[tauri::command]
pub(crate) async fn open_help_destination(app: AppHandle, route_id: String) -> Result<(), String> {
  match help_destination(&route_id) {
    Some(HelpDestination::Online(path)) => {
      let url: Url = format!("{ONLINE_URL}{path}").parse().map_err(|e| format!("bad Help URL: {e}"))?;
      open_online_url(app, url).await
    }
    Some(HelpDestination::External(url)) => app.opener().open_url(url, None::<&str>).map_err(|e| e.to_string()),
    None => Err(format!("unknown Help destination: {route_id}")),
  }
}

/// How this copy was installed, so the webview knows whether the in-app
/// updater can replace it. Only an AppImage can update itself on Linux;
/// package installs (deb, rpm) are owned by the system package manager.
#[tauri::command]
pub(crate) fn update_install_kind() -> &'static str {
  install_kind(cfg!(target_os = "linux"), std::env::var_os("APPIMAGE").is_some_and(|v| !v.is_empty()))
}

fn install_kind(linux: bool, appimage: bool) -> &'static str {
  if linux && !appimage { "package" } else { "self-updating" }
}

#[tauri::command]
pub(crate) async fn list_game_versions(app: AppHandle) -> Result<Vec<game_versions::GameVersion>, String> {
  tauri::async_runtime::spawn_blocking(move || game_versions::list(&app)).await.map_err(|_| "Game version check failed.".to_string())?
}

/// What the game runtime that would start now supports, or null when it ships
/// no (valid) manifest.
#[tauri::command]
pub(crate) async fn game_capabilities(app: AppHandle) -> Result<Option<serde_json::Value>, String> {
  tauri::async_runtime::spawn_blocking(move || {
    let dir = game_versions::game_dir(&app)?;
    // No manifest: say which version is running, so the client only offers
    // what that version accepts (autonomy v6 needs 1.16 or later).
    Ok(game_versions::read_capabilities(&dir).or_else(|| {
      game_versions::current_version(&app).map(|version| serde_json::json!({ "legacy": true, "gameVersion": version }))
    }))
  }).await.map_err(|_| "Game capabilities check failed.".to_string())?
}

/// Build facts of the game shipped inside this app (not a downloaded version).
#[tauri::command]
pub(crate) fn bundled_game_info(app: AppHandle) -> Result<game_versions::BundledGameInfo, String> {
  let dir = app.path().resource_dir().map_err(|e| e.to_string())?.join("game");
  Ok(game_versions::read_build_info(&dir))
}

/// The Classic runtime: which version, whether it is installed, and its size.
#[tauri::command]
pub(crate) async fn classic_game_info(app: AppHandle) -> Result<game_versions::ClassicInfo, String> {
  tauri::async_runtime::spawn_blocking(move || game_versions::classic_info(&app)).await.map_err(|_| "Classic game check failed.".to_string())
}

/// Stop a game download that is in progress.
#[tauri::command]
pub(crate) fn cancel_game_download() { game_versions::cancel_download(); }

#[tauri::command]
pub(crate) async fn install_game_version(app: AppHandle, game: State<'_, Game>, version: String) -> Result<(), String> {
  if game.0.lock().map_err(|_| "game state poisoned")?.child.is_some() { return Err("Stop the local game before changing versions.".into()); }
  tauri::async_runtime::spawn_blocking(move || game_versions::install(&app, &version)).await.map_err(|_| "Game installation failed.".to_string())?
}

#[tauri::command]
pub(crate) fn select_game_version(app: AppHandle, game: State<'_, Game>, version: Option<String>) -> Result<(), String> {
  if game.0.lock().map_err(|_| "game state poisoned")?.child.is_some() { return Err("Stop the local game before changing versions.".into()); }
  game_versions::select(&app, version.as_deref())
}

// ---------------------------------------------------------------------------


// ---------------------------------------------------------------------------
// Wiring
// ---------------------------------------------------------------------------

pub(crate) fn show_main_window(app: &AppHandle) {
  if let Some(window) = app.get_window("main") {
    let _ = window.unminimize();
    let _ = window.show();
    let _ = window.set_focus();
  }
}

/// Route an `ahdclient://` link. Only game pages that pass the same bounded
/// same-origin check as the briefing are opened; everything else just brings
/// the app to the front.
fn handle_link(app: &AppHandle, url: &Url) {
  show_main_window(app);
  if let Some(path) = crate::links::widget_page(url) {
    if let Ok(target) = format!("{ONLINE_URL}{path}").parse::<Url>() {
      let app = app.clone();
      tauri::async_runtime::spawn(async move { let _ = open_briefing_url(app, target).await; });
    }
  }
}

fn setup_deep_links(app: &AppHandle) {
  use tauri_plugin_deep_link::DeepLinkExt;
  // Installed packages register the scheme themselves; an AppImage or a dev
  // build has to do it at run time.
  #[cfg(any(target_os = "linux", windows))]
  { let _ = app.deep_link().register_all(); }
  if let Ok(Some(urls)) = app.deep_link().get_current() {
    for url in urls { handle_link(app, &url); }
  }
  let handle = app.clone();
  app.deep_link().on_open_url(move |event| {
    for url in event.urls() { handle_link(&handle, &url); }
  });
}

pub(crate) fn configure(builder: tauri::Builder<tauri::Wry>) -> tauri::Builder<tauri::Wry> {
  builder
    // First on purpose: a second launch (or a clicked ahdclient:// link) hands
    // its arguments to the running app, which comes to the front.
    .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| show_main_window(app)))
    .plugin(tauri_plugin_deep_link::init())
    .plugin(tauri_plugin_fs::init())
    // Used from Rust only (world export and import pick files here); no webview is granted dialog access.
    .plugin(tauri_plugin_dialog::init())
    .plugin(tauri_plugin_shell::init())
    .plugin(tauri_plugin_window_state::Builder::default().build())
    .plugin(tauri_plugin_process::init())
    .plugin(tauri_plugin_updater::Builder::new().build())
    .plugin(tauri_plugin_notification::init())
    // Start-on-sign-in is off until the player turns it on in Settings.
    .plugin(tauri_plugin_autostart::init(tauri_plugin_autostart::MacosLauncher::LaunchAgent, None))
    .manage(crate::desktop_alerts::AlertState::default())
    .manage(crate::tray::TrayState::default())
    .setup(|app| {
      crate::client_flags::warm(app.handle().clone());
      crate::desktop_alerts::start(app.handle());
      crate::tray::setup(app.handle());
      setup_deep_links(app.handle());
      app.set_menu(build_menu(app.handle())?)?;
      Ok(())
    })
    .on_menu_event(|app, event| handle_menu_event(app, event.id().as_ref()))
    .manage(Game(Mutex::new(GameInner::default()), tokio::sync::Mutex::new(())))
    .manage(StatisticsConsent(AtomicBool::new(false)))
    .manage(crate::ask::AskStreamState::default())
    .invoke_handler(tauri::generate_handler![
      crate::desktop_alerts::get_push_status,
      crate::desktop_alerts::configure_push,
      crate::desktop_alerts::send_test_push,
      crate::tray::get_tray_settings,
      crate::tray::set_keep_in_tray,
      crate::desktop_alerts::get_reminder_settings,
      crate::desktop_alerts::set_reminder_settings,
      crate::preferences::get_autostart,
      crate::preferences::set_autostart,
      crate::preferences::data_folder_info,
      crate::preferences::open_data_folder,
      crate::preferences::reset_native_settings,
      crate::briefing::get_briefing,
      crate::briefing::open_briefing_page,
      crate::briefing::open_game_page,
      crate::briefing::open_briefing_window,
      crate::briefing::set_briefing_pinned,
      set_statistics_consent,
      submit_statistics,
      crate::submit_diagnostics,
      crate::linked_account,
      crate::sign_out,
      sync_game_locale,
      crate::client_flags::get_client_flags,
      crate::client_flags::refresh_client_flags,
      link_account,
      close_embedded_game,
      set_embedded_visible,
      refresh_game_view,
      game_reload,
      game_back,
      game_forward,
      game_zoom,
      open_online_window,
      open_help_destination,
      crate::ask::open_ask_window,
      crate::ask::ask_api,
      crate::ask::ask_send,
      crate::ask::ask_stop,
      open_game_window,
      game_start,
      game_stop,
      game_status,
      game_request,
      list_worlds,
      create_world,
      touch_world,
      delete_world,
      rename_world,
      world_sizes,
      export_world,
      import_world,
      delete_old_autosaves,
      list_world_saves,
      delete_world_save,
      request_world_save_load,
      list_game_versions,
      game_capabilities,
      bundled_game_info,
      classic_game_info,
      cancel_game_download,
      install_game_version,
      select_game_version,
      update_install_kind,
    ])
    .on_window_event(|window, event| {
      if let WindowEvent::CloseRequested { api, .. } = event {
        if window.label() == "main" {
          if crate::tray::keep_running(window.app_handle()) {
            // The world keeps running behind the tray icon.
            api.prevent_close();
            let _ = window.hide();
          } else if world_running(window.app_handle()) && !CLOSE_PENDING.load(Ordering::SeqCst) {
            // Never drop a running world mid-write: the launcher saves, then
            // asks Rust to stop it and quit. If the launcher never answers
            // (page frozen), the next close goes through and on_exit stops
            // the world, so the window can always be closed.
            api.prevent_close();
            CLOSE_PENDING.store(true, Ordering::SeqCst);
            window.app_handle().once("app:close-handled", |_| CLOSE_PENDING.store(false, Ordering::SeqCst));
            let _ = window.emit("app:close-requested", ());
          }
        }
      }
      if window.label() == "main" && matches!(event, WindowEvent::Destroyed) {
        // A hidden Ask window must not keep the client process alive after quit.
        if let Some(ask) = window.app_handle().get_webview_window("ask") {
          let _ = ask.destroy();
        }
      }
      if window.label() == "main" && matches!(event, WindowEvent::Resized(_) | WindowEvent::ScaleFactorChanged { .. }) {
        if let (Ok(size), Ok(scale)) = (window.inner_size(), window.scale_factor()) {
          let logical = size.to_logical::<f64>(scale);
          for label in ["game-embedded", "online-embedded"] {
            if let Some(view) = window.app_handle().get_webview(label) {
              let _ = view.set_position(LogicalPosition::new(0.0, EMBEDDED_TOP));
              let _ = view.set_size(LogicalSize::new(logical.width, (logical.height - EMBEDDED_TOP).max(1.0)));
            }
          }
        }
      }
    })
}

/// A close request is waiting for the launcher to answer.
static CLOSE_PENDING: AtomicBool = AtomicBool::new(false);

/// Stop the local game when the app exits so no world process outlives it.
pub(crate) fn on_exit(app: &AppHandle) {
  if let Some(game) = app.try_state::<Game>() {
    if let Ok(mut inner) = game.0.lock() {
      stop_locked(&mut inner);
    }
  }
}

#[cfg(test)]
mod tests {
  use super::{is_online_maintenance_page, stamped, clean_name, import_into, read_meta, tidy_autosaves_in, WorldMeta, acquire_world_lease, delete_save_in, is_local_game_url, list_saves_in, queue_load_in, refresh_target, valid_save_id, valid_slot, EMBEDDED_LABELS};
  use tauri::Url;

  #[test]
  fn zoom_steps_stay_in_range_and_never_drift() {
    assert_eq!(super::next_zoom(1.0, "in"), Ok(1.1));
    let mut zoom = 1.0;
    for _ in 0..30 { zoom = super::next_zoom(zoom, "in").unwrap(); }
    assert_eq!(zoom, 3.0);
    for _ in 0..40 { zoom = super::next_zoom(zoom, "out").unwrap(); }
    assert_eq!(zoom, 0.5);
    assert_eq!(super::next_zoom(2.3, "reset"), Ok(1.0));
    assert!(super::next_zoom(1.0, "sideways").is_err());
  }

  #[test]
  fn only_non_appimage_linux_is_a_package_install() {
    assert_eq!(super::install_kind(true, false), "package");
    assert_eq!(super::install_kind(true, true), "self-updating");
    assert_eq!(super::install_kind(false, false), "self-updating");
  }

  #[test]
  fn account_link_view_recognizes_only_the_online_maintenance_page() {
    for page in ["https://ahousedividedgame.com/maintenance", "https://www.ahousedividedgame.com/maintenance/", "https://ahousedividedgame.com/maintenance?from=%2Fclient%2Flink"] {
      assert!(is_online_maintenance_page(&page.parse().unwrap()), "{page}");
    }
    for page in ["https://ahousedividedgame.com/client/link", "https://ahousedividedgame.com/login", "https://ahousedividedgame.com/maintenance-notes", "http://ahousedividedgame.com/maintenance", "http://127.0.0.1:3111/maintenance", "https://example.com/maintenance"] {
      assert!(!is_online_maintenance_page(&page.parse().unwrap()), "{page}");
    }
  }

  #[test]
  fn game_window_navigation_is_pinned_to_its_own_loopback_port() {
    let same: Url = "http://127.0.0.1:3111/country/us".parse().unwrap();
    let localhost: Url = "http://localhost:3111/".parse().unwrap();
    let other_port: Url = "http://127.0.0.1:3112/".parse().unwrap();
    let https: Url = "https://127.0.0.1:3111/".parse().unwrap();
    let remote: Url = "http://ahousedividedgame.com:3111/".parse().unwrap();
    let wiki: Url = "https://wiki.ahousedividedgame.com/".parse().unwrap();

    assert!(is_local_game_url(&same, 3111));
    assert!(is_local_game_url(&localhost, 3111));
    assert!(!is_local_game_url(&other_port, 3111));
    assert!(!is_local_game_url(&https, 3111));
    assert!(!is_local_game_url(&remote, 3111));
    assert!(!is_local_game_url(&wiki, 3111));
  }

  #[test]
  fn embedded_hide_show_covers_both_child_views() {
    assert!(EMBEDDED_LABELS.contains(&"game-embedded"));
    assert!(EMBEDDED_LABELS.contains(&"online-embedded"));
  }

  #[test]
  fn game_refresh_reloads_the_running_game_on_its_current_path() {
    let port = 3111;
    let country: Url = "http://127.0.0.1:3111/country/us".parse().unwrap();
    let with_query: Url = "http://127.0.0.1:3111/briefing?tab=funds".parse().unwrap();
    let root: Url = "http://localhost:3111/".parse().unwrap();
    assert_eq!(refresh_target(&country, port).as_deref(), Ok("/country/us"));
    assert_eq!(refresh_target(&with_query, port).as_deref(), Ok("/briefing?tab=funds"));
    assert_eq!(refresh_target(&root, port).as_deref(), Ok("/"));
  }

  #[test]
  fn game_refresh_refuses_anything_off_the_running_game() {
    let port = 3111;
    let multiplayer: Url = "https://ahousedividedgame.com/play".parse().unwrap();
    let stale_port: Url = "http://127.0.0.1:9999/country/us".parse().unwrap();
    let remote_host: Url = "http://example.com:3111/".parse().unwrap();
    let https_loopback: Url = "https://127.0.0.1:3111/".parse().unwrap();
    for url in [&multiplayer, &stale_port, &remote_host, &https_loopback] {
      assert!(refresh_target(url, port).is_err(), "refusing {url}");
    }
  }

  #[test]
  fn world_slots_are_plain_directory_names() {
    assert!(valid_slot("world-1"));
    assert!(valid_slot("cold_war_1953"));
    assert!(!valid_slot(""));
    assert!(!valid_slot("../etc"));
    assert!(!valid_slot("a/b"));
    assert!(!valid_slot("space here"));
  }

  #[test]
  fn a_world_can_only_be_owned_by_one_client_process() {
    let dir = std::env::temp_dir().join(format!("ahd-world-lease-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let first = acquire_world_lease(&dir).unwrap();
    assert!(acquire_world_lease(&dir).unwrap_err().contains("already open"));
    drop(first);
    assert!(acquire_world_lease(&dir).is_ok());
    let _ = std::fs::remove_dir_all(dir);
  }

  fn scratch_world(tag: &str) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!("ahd-saves-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
  }

  fn write_save(world: &std::path::Path, id: &str, created_at: &str, turn: i64) {
    let dir = world.join("saves").join(id);
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("world.ahdsave"), b"x").unwrap();
    let meta = format!(
      r#"{{"id":"{id}","kind":"manual","name":"Turn {turn}","turn":{turn},"preset":"1991-default","mode":null,"characterName":null,"createdAt":"{created_at}","sizeBytes":1}}"#
    );
    std::fs::write(dir.join("save.json"), meta).unwrap();
  }

  #[test]
  fn save_ids_are_the_shape_the_game_mints() {
    assert!(valid_save_id("20261101T120000Z-abc123"));
    assert!(!valid_save_id(""));
    assert!(!valid_save_id("../../20261101T120000Z-abc123"));
    assert!(!valid_save_id("20261101T120000Z-ABC123"));
    assert!(!valid_save_id("20261101T120000Z-abc12"));
  }

  #[test]
  fn saves_list_newest_first_and_skip_unfinished_ones() {
    let world = scratch_world("list");
    write_save(&world, "20261101T120000Z-aaaaaa", "2026-11-01T12:00:00.000Z", 1);
    write_save(&world, "20261101T130000Z-bbbbbb", "2026-11-01T13:00:00.000Z", 2);
    std::fs::create_dir_all(world.join("saves").join(".tmp-20261101T140000Z-cccccc")).unwrap();
    std::fs::create_dir_all(world.join("saves").join("20261101T150000Z-dddddd")).unwrap();
    let turns: Vec<_> = list_saves_in(&world).iter().map(|s| s.turn).collect();
    assert_eq!(turns, vec![Some(2), Some(1)]);
    let _ = std::fs::remove_dir_all(world);
  }

  #[test]
  fn a_load_leaves_a_marker_and_protects_its_save_from_deletion() {
    let world = scratch_world("load");
    let id = "20261101T120000Z-aaaaaa";
    write_save(&world, id, "2026-11-01T12:00:00.000Z", 1);
    assert!(queue_load_in(&world, "20261101T120000Z-ffffff").is_err());
    queue_load_in(&world, id).unwrap();
    let marker = std::fs::read_to_string(world.join("restore-pending.json")).unwrap();
    assert!(marker.contains(id));
    assert!(delete_save_in(&world, id).unwrap_err().contains("about to be loaded"));
    assert!(delete_save_in(&world, "../x").is_err());
    let _ = std::fs::remove_dir_all(world);
  }

  #[test]
  fn deleting_a_save_removes_only_that_save() {
    let world = scratch_world("delete");
    write_save(&world, "20261101T120000Z-aaaaaa", "2026-11-01T12:00:00.000Z", 1);
    write_save(&world, "20261101T130000Z-bbbbbb", "2026-11-01T13:00:00.000Z", 2);
    delete_save_in(&world, "20261101T120000Z-aaaaaa").unwrap();
    assert_eq!(list_saves_in(&world).len(), 1);
    assert!(delete_save_in(&world, "20261101T120000Z-aaaaaa").is_err());
    let _ = std::fs::remove_dir_all(world);
  }

  fn meta(game_version: Option<&str>, classic: bool) -> WorldMeta {
    WorldMeta {
      slot: "a".into(), name: "A".into(), preset: "1979-default".into(), created_at: String::new(), last_played_at: String::new(),
      turn: None, character: None, setup: None, game_version: game_version.map(str::to_string), classic,
    }
  }

  #[test]
  fn opening_a_pre_stamp_world_on_classic_pins_it() {
    let out = stamped(meta(None, false), Some("1.19.2"), true);
    assert!(out.classic);
    assert_eq!(out.game_version.as_deref(), Some("1.19.2"));
  }

  #[test]
  fn a_stamp_never_goes_backwards_and_classic_never_unsets() {
    let out = stamped(meta(Some("1.20.1"), false), Some("1.20.0"), false);
    assert_eq!(out.game_version.as_deref(), Some("1.20.1"));
    assert!(stamped(meta(Some("1.19.0"), true), Some("1.19.0"), false).classic);
    assert_eq!(stamped(meta(Some("1.9.0"), false), Some("1.10.0"), false).game_version.as_deref(), Some("1.10.0"));
  }
  #[test]
  fn names_are_trimmed_and_bounded() {
    assert_eq!(clean_name("  Cold   War  ").unwrap(), "Cold War");
    assert!(clean_name("   ").is_err());
    assert!(clean_name(&"x".repeat(61)).is_err());
  }

  #[test]
  fn autosave_tidy_keeps_the_newest_and_every_other_kind() {
    let world = scratch_world("tidy");
    let ids = ["20261101T100000Z-aaaaaa", "20261101T110000Z-bbbbbb", "20261101T120000Z-cccccc", "20261101T130000Z-dddddd"];
    for (i, id) in ids.iter().enumerate() {
      write_save(&world, id, &format!("2026-11-01T1{i}:00:00.000Z"), i as i64);
    }
    // The oldest save is a manual one: never removed.
    for id in &ids[1..] {
      let path = world.join("saves").join(id).join("save.json");
      std::fs::write(&path, std::fs::read_to_string(&path).unwrap().replace("\"manual\"", "\"auto\"")).unwrap();
    }
    assert_eq!(tidy_autosaves_in(&world, 1).unwrap(), 2);
    let left: Vec<String> = list_saves_in(&world).into_iter().map(|s| s.id).collect();
    assert_eq!(left, vec![ids[3].to_string(), ids[0].to_string()]);
    let _ = std::fs::remove_dir_all(world);
  }

  #[test]
  fn an_imported_classic_world_stays_classic_and_never_overwrites() {
    let root = scratch_world("import");
    let source = root.join("source");
    std::fs::create_dir_all(source.join("db")).unwrap();
    std::fs::write(source.join("db/data"), b"d").unwrap();
    let mut original = meta(Some("1.8.3"), true);
    original.slot = "cold-war".into();
    original.name = "Cold War".into();
    std::fs::write(source.join("world.json"), serde_json::to_vec(&original).unwrap()).unwrap();
    let file = root.join("cold-war.ahdworld");
    crate::world_archive::export_world(&source, &file, &serde_json::to_vec(&original).unwrap()).unwrap();

    let worlds = root.join("worlds");
    std::fs::create_dir_all(&worlds).unwrap();
    let first = import_into(&worlds, &file).unwrap();
    assert_eq!(first.slot, "cold-war");
    assert!(first.classic);
    assert_eq!(first.game_version.as_deref(), Some("1.8.3"));
    let second = import_into(&worlds, &file).unwrap();
    assert_eq!(second.slot, "cold-war-2");
    assert_eq!(read_meta(&worlds.join("cold-war")).unwrap(), first);
    assert!(worlds.join("cold-war-2/db/data").is_file());
    // No staging folders are left behind.
    assert_eq!(std::fs::read_dir(&worlds).unwrap().count(), 2);
    let _ = std::fs::remove_dir_all(root);
  }
}

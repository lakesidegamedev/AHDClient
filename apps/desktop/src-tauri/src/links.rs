//! App deep links shared by the phone shell. Pure functions, compiled on
//! every target so the desktop test run covers them.
#![cfg_attr(not(mobile), allow(dead_code))]

use tauri::Url;

/// The launcher page for `ahdclient://launcher[/briefing]`. The briefing
/// variant opens the launcher straight on its Briefing screen.
pub(crate) fn launcher_target(home: &Url, request: &Url) -> Url {
  let mut target = home.clone();
  target.set_query(None);
  target.set_fragment(None);
  if request.path().trim_end_matches('/') == "/briefing" {
    target.set_query(Some("screen=briefing"));
  }
  target
}

/// The game page an `ahdclient://page/<path>` link names (widget rows), with
/// its query. `None` for anything that is not a bounded same-origin path.
pub(crate) fn widget_page(url: &Url) -> Option<String> {
  if url.scheme() != "ahdclient" || url.host_str() != Some("page") { return None; }
  let path = match url.query() {
    Some(query) => format!("{}?{query}", url.path()),
    None => url.path().to_string(),
  };
  crate::briefing::game_page_path(&path).map(str::to_string)
}

/// Safe Universal Link path for `https://ahousedividedgame.com/...` (and `www.`).
/// Tao delivers iOS Universal Links through `RunEvent::Opened`; handling them
/// here ensures cold-launch and warm-launch links open the requested page
/// instead of falling through to auto-open.
pub(crate) fn universal_game_page(url: &Url) -> Option<String> {
  if url.scheme() != "https" { return None; }
  let host = url.host_str()?.to_ascii_lowercase();
  if host != "ahousedividedgame.com" && host != "www.ahousedividedgame.com" { return None; }
  if let Some(port) = url.port() {
    if port != 443 { return None; }
  }
  if !url.username().is_empty() || url.password().is_some() { return None; }
  let raw_path = if url.path().is_empty() { "/" } else { url.path() };
  let lowered = raw_path.to_ascii_lowercase();
  if lowered.contains("%2e") || lowered.contains("%2f") || lowered.contains("%5c")
    || lowered.contains("/../") || lowered.ends_with("/..")
    || raw_path.split('/').any(|part| part == ".") {
    return None;
  }
  const BLOCKED: &[&str] = &[
    "/api", "/login", "/auth", "/register", "/logout",
    "/reset-password", "/forgot-password", "/confirm-email", "/control", "/settings",
  ];
  for prefix in BLOCKED {
    if lowered == *prefix || lowered.starts_with(&format!("{prefix}/")) {
      return None;
    }
  }
  let mut full = raw_path.to_string();
  if let Some(query) = url.query() {
    full.push('?');
    full.push_str(query);
  }
  if let Some(fragment) = url.fragment() {
    full.push('#');
    full.push_str(fragment);
  }
  crate::briefing::game_page_path(&full).map(str::to_string)
}

#[cfg(test)]
mod tests {
  use super::{launcher_target, universal_game_page, widget_page};
  use tauri::Url;

  #[test]
  fn universal_links_open_safe_game_pages_including_survey() {
    let survey: Url = "https://ahousedividedgame.com/survey".parse().unwrap();
    let corp: Url = "https://www.ahousedividedgame.com/corporation/9?tab=sectors#top".parse().unwrap();
    assert_eq!(universal_game_page(&survey).as_deref(), Some("/survey"));
    assert_eq!(universal_game_page(&corp).as_deref(), Some("/corporation/9?tab=sectors#top"));
    for bad in [
      "https://ahousedividedgame.com/api/me",
      "https://ahousedividedgame.com/login",
      "https://ahousedividedgame.com/settings",
      "https://example.com/survey",
      "http://ahousedividedgame.com/survey",
    ] {
      assert_eq!(universal_game_page(&bad.parse().unwrap()), None, "{bad}");
    }
  }

  #[test]
  fn widget_rows_open_only_game_pages() {
    let row: Url = "ahdclient://page/corporation/9".parse().unwrap();
    let tabbed: Url = "ahdclient://page/corporation/9?tab=sectors".parse().unwrap();
    assert_eq!(widget_page(&row).as_deref(), Some("/corporation/9"));
    assert_eq!(widget_page(&tabbed).as_deref(), Some("/corporation/9?tab=sectors"));
    for bad in ["ahdclient://page//example.com", "ahdclient://briefing/profile", "https://page/corporation/9"] {
      assert_eq!(widget_page(&bad.parse().unwrap()), None, "{bad}");
    }
  }

  #[test]
  fn the_briefing_menu_item_opens_the_launcher_on_its_briefing_screen() {
    let home: Url = "tauri://localhost/index.html".parse().unwrap();
    let briefing: Url = "ahdclient://launcher/briefing".parse().unwrap();
    let launcher: Url = "ahdclient://launcher".parse().unwrap();
    assert_eq!(launcher_target(&home, &briefing).as_str(), "tauri://localhost/index.html?screen=briefing");
    assert_eq!(launcher_target(&home, &launcher).as_str(), "tauri://localhost/index.html");
    let android: Url = "http://tauri.localhost/?screen=briefing".parse().unwrap();
    assert_eq!(launcher_target(&android, &launcher).as_str(), "http://tauri.localhost/");
  }
}

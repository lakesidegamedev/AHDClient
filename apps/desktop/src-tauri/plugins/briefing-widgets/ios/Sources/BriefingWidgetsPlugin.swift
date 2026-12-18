import Foundation
import Tauri
import UIKit
import WebKit
import WidgetKit

final class BriefingWidgetsPlugin: Plugin, WKHTTPCookieStoreObserver {
  private weak var gameView: WKWebView?
  private var observers = [NSObjectProtocol]()
  private var syncGeneration = 0

  @objc public override func load(webview: WKWebView) {
    gameView = webview
    NativeLauncherAppearance.install(on: webview)
    JSDialogDelegate.install(on: webview)
    NativePush.shared.attach(webview)
    NativeAskController.shared.attach(webview)
    NativeNavController.shared.attach(webview)
    NativeQuickActions.shared.install()
    NativeLinkHandler.shared.install()
    webview.configuration.websiteDataStore.httpCookieStore.add(self)
    for name in [UIApplication.didBecomeActiveNotification, UIApplication.willResignActiveNotification] {
      observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
        self?.sync(force: true)
        NativePush.shared.refreshPermission()
      })
    }
    sync(force: true)
  }

  func cookiesDidChange(in cookieStore: WKHTTPCookieStore) { sync(force: false) }

  private func sync(force: Bool) {
    guard let store = gameView?.configuration.websiteDataStore.httpCookieStore else { return }
    syncGeneration += 1
    let generation = syncGeneration
    store.getAllCookies { [weak self] cookies in
      guard let self = self, generation == self.syncGeneration else { return }
      let filtered = cookies.filter { cookie in
        let rawDomain = cookie.domain.lowercased()
        let domain = rawDomain.hasPrefix(".") ? String(rawDomain.dropFirst()) : rawDomain
        let name = cookie.name
        let session = name == "auth-token" || name.hasPrefix("auth-token-") ||
          name == "authjs.session-token" || name == "__Secure-authjs.session-token" ||
          name == "next-auth.session-token" || name == "__Secure-next-auth.session-token" ||
          name.hasPrefix("authjs.session-token.") || name.hasPrefix("__Secure-authjs.session-token.") ||
          name.hasPrefix("next-auth.session-token.") || name.hasPrefix("__Secure-next-auth.session-token.")
        let validHost = domain == "ahousedividedgame.com" || domain == "www.ahousedividedgame.com"
        return validHost && session &&
          (cookie.expiresDate == nil || cookie.expiresDate! > Date()) &&
          "/api/client-status".hasPrefix(cookie.path)
      }
      var byName = [String: HTTPCookie]()
      for cookie in filtered {
        if let existing = byName[cookie.name] {
          let newHost = cookie.domain.lowercased().hasPrefix(".") ? String(cookie.domain.lowercased().dropFirst()) : cookie.domain.lowercased()
          let oldHost = existing.domain.lowercased().hasPrefix(".") ? String(existing.domain.lowercased().dropFirst()) : existing.domain.lowercased()
          let newPrimary = newHost == "ahousedividedgame.com"
          let oldPrimary = oldHost == "ahousedividedgame.com"
          if newPrimary && !oldPrimary {
            byName[cookie.name] = cookie
          } else if newPrimary == oldPrimary {
            let newExp = cookie.expiresDate ?? .distantFuture
            let oldExp = existing.expiresDate ?? .distantFuture
            if newExp > oldExp { byName[cookie.name] = cookie }
          }
        } else {
          byName[cookie.name] = cookie
        }
      }
      let selected = byName.values.sorted { $0.name < $1.name }
      let header = selected.map { "\($0.name)=\($0.value)" }.joined(separator: "; ")
      let changed = BriefingStore.session() != header
      guard changed || force else { return }
      BriefingStore.setSession(header)
      NativePush.shared.sync()
      if changed {
        DispatchQueue.main.async { NativeNavController.shared.sessionChanged() }
      }
      BriefingStore.refresh(maxAge: changed ? 0 : 60) { _ in WidgetCenter.shared.reloadAllTimelines() }
    }
  }

  @objc public func pushStatus(_ invoke: Invoke) {
    NativePush.shared.refreshPermission()
    invoke.resolve(NativePush.shared.status())
  }

  @objc public func sendTestPush(_ invoke: Invoke) {
    DispatchQueue.main.async {
      NativePush.shared.sendTest { invoke.resolve(["result": $0]) }
    }
  }

  @objc public func configurePush(_ invoke: Invoke) throws {
    struct Options: Decodable { let enabled: Bool }
    let options = try invoke.parseArgs(Options.self)
    NativePush.shared.configure(options.enabled) { invoke.resolve($0) }
  }

  /// The Rust side reads cookies here instead of through wry, whose reader
  /// re-enters the main run loop inside tao's event handler and aborts the
  /// app. IPC handlers run off the main thread; the cookie store needs main.
  @objc public func cookies(_ invoke: Invoke) {
    DispatchQueue.main.async { [weak self] in
      guard let store = self?.gameView?.configuration.websiteDataStore.httpCookieStore else {
        invoke.reject("The app session is unavailable.")
        return
      }
      store.getAllCookies { cookies in
        let rows: [[String: Any]] = cookies.map {
          ["name": $0.name, "value": $0.value, "domain": $0.domain, "path": $0.path, "secure": $0.isSecure]
        }
        guard let data = try? JSONSerialization.data(withJSONObject: rows),
          let json = String(data: data, encoding: .utf8) else {
          invoke.reject("The app session could not be read.")
          return
        }
        invoke.resolve(["cookies": json])
      }
    }
  }

  @objc public func deleteCookie(_ invoke: Invoke) throws {
    struct Options: Decodable { let name: String; let domain: String; let path: String }
    let options = try invoke.parseArgs(Options.self)
    DispatchQueue.main.async { [weak self] in
      guard let store = self?.gameView?.configuration.websiteDataStore.httpCookieStore else {
        invoke.reject("The app session is unavailable.")
        return
      }
      store.getAllCookies { cookies in
        let doomed = cookies.filter { $0.name == options.name && $0.domain == options.domain && $0.path == options.path }
        guard !doomed.isEmpty else { invoke.resolve(["deleted": 0]); return }
        let group = DispatchGroup()
        doomed.forEach { cookie in
          group.enter()
          store.delete(cookie) { group.leave() }
        }
        group.notify(queue: .main) { invoke.resolve(["deleted": doomed.count]) }
      }
    }
  }

  @objc public func showAsk(_ invoke: Invoke) {
    NativeAskController.shared.present()
    invoke.resolve(["ok": true])
  }

  @objc public func showExternal(_ invoke: Invoke) throws {
    struct Options: Decodable { let url: String }
    let options = try invoke.parseArgs(Options.self)
    guard let url = URL(string: options.url) else {
      invoke.reject("Not a link.")
      return
    }
    NativeNavController.shared.openExternalPage(url)
    invoke.resolve(["ok": true])
  }

  deinit {
    gameView?.configuration.websiteDataStore.httpCookieStore.remove(self)
    observers.forEach { NotificationCenter.default.removeObserver($0) }
  }
}

@_cdecl("init_plugin_briefing_widgets")
func initBriefingWidgets() -> Plugin { BriefingWidgetsPlugin() }

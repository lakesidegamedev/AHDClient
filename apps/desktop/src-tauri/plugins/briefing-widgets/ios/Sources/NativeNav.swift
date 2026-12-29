import Combine
import Foundation
import SafariServices
import SwiftUI
import WidgetKit
import UIKit
import WebKit

/// The dock, in place of the floating AHD button the site pages used to carry.
/// The game says what its tabs are (GET /api/mobile-dock); signed out, or on
/// a game that does not answer, the dock falls back to Game, Briefing, Ask and
/// More so nobody is stuck. One WKWebView still shows everything; a tab is a
/// page in it, a native sheet, or the native Ask sheet, and the dock follows
/// whatever page the webview is on, however the player got there. The dock
/// itself is SwiftUI (NativeDock*.swift).
///
/// The webview is moved into a host view and runs the full height behind the
/// floating dock, with its bottom content inset keeping the page scrollable
/// clear of it. The dock layer covers the host but only takes touches on the
/// dock, or everywhere while a panel is open. The host is also where hardware keyboard shortcuts live: it sits in
/// the responder chain above the webview, so Cmd+1 to Cmd+5 (the dock's tabs,
/// left to right) work while a page field has focus. iPad uses the same dock,
/// centered with a maximum width.
final class NativeNavController: NSObject {
  static let shared = NativeNavController()

  static let site = "https://ahousedividedgame.com"
  static let worldSite = "https://world.ahousedividedgame.com"
  static let worldHost = "world.ahousedividedgame.com"
  static let sandboxHost = "sandbox.ahousedividedgame.com"
  static let launcher = "tauri://localhost/"
  static let background = UIColor(red: 0x14 / 255, green: 0x14 / 255, blue: 0x1c / 255, alpha: 1)

  /// The tell the game keys on to hide its own web status footer. Only an app
  /// that actually attached the dock sends it, so an older app, or a dock that
  /// never attached, keeps the web footer.
  static let statusMarker = "AHDClientNativeStatus/1"
  static let gameHosts = ["ahousedividedgame.com", "www.ahousedividedgame.com", worldHost, sandboxHost]
  /// Pages the web status footer is not drawn on; the strip follows suit.
  private static let bareGamePaths: Set<String> = ["", "/login", "/register", "/banned"]

  private weak var webView: WKWebView?
  private weak var host: NativeNavHost?
  private let model = DockModel()
  private let haptics = UISelectionFeedbackGenerator()
  private let openHaptic = UIImpactFeedbackGenerator(style: .light)
  private let closeHaptic = UIImpactFeedbackGenerator(style: .soft)
  private let turnHaptic = UINotificationFeedbackGenerator()
  private let refreshControl = UIRefreshControl()
  private var loadingObservation: NSKeyValueObservation?
  private let messages = DockMessageHandler()
  private var slotConstraint: NSLayoutConstraint?
  private var hosting: UIHostingController<DockView>?
  private var topHosting: UIHostingController<DockTopBar>?
  private var topBarVisible = false
  private var cancellables = Set<AnyCancellable>()
  private var onInboxPage = false
  /// The signed-in session's fingerprint; nil signed out. Keys the layout cache.
  private var layoutAccount: String?
  private var searchReturn: (query: String, expires: Date)?
  /// The game's language cookie, read from the webview; unknown until first read.
  private var layoutLocale: String?
  private var localeKnown = false
  /// The country the page is about (Nation follows the page); nil is home.
  private var layoutCountry: String?
  private var onSandbox = false
  private var layoutFetchedAt = [String: Date]()
  private var layoutInFlight: String?
  private var lastGameURL: URL?
  private var lastURL: URL?
  private var lastPlace = ""
  private weak var container: DockContainerView?
  private let loadView = NativeLoadView()
  private var inboxVisitedAt = Date.distantPast
  private var urlObservation: NSKeyValueObservation?
  private var turnRefresh: DispatchWorkItem?
  /// The figures the widgets last drew from, so a reload only follows a change.
  private var widgetFigures: Data?
  private var lastTurnSignal = Date.distantPast
  private var timers = [Timer]()
  private var observers = [NSObjectProtocol]()
  private let preview = NativeDockPreview.requestedState()

  func attach(_ webView: WKWebView) {
    self.webView = webView
    DockLayoutCache.removeLegacy()
    install(attempt: 0)
  }

  /// wry adds the webview to its window's view after plugins load, so wait
  /// for a superview. If the dock never attaches the webview stays full size,
  /// exactly as it was before the dock existed.
  private func install(attempt: Int) {
    guard let webView else { return }
    guard let parent = webView.superview else {
      if attempt < 120 {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { [weak self] in self?.install(attempt: attempt + 1) }
      }
      return
    }
    if parent is NativeNavHost { return }

    let host = NativeNavHost(frame: parent.bounds)
    host.controller = self
    host.backgroundColor = Self.background
    host.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    parent.insertSubview(host, aboveSubview: webView)
    webView.removeFromSuperview()
    webView.translatesAutoresizingMaskIntoConstraints = false
    webView.allowsBackForwardNavigationGestures = true
    host.addSubview(webView)

    // The slot marks the strip of screen the dock floats over. The page runs
    // full height behind the dock and gets the height as a bottom content
    // inset, so content shows around and through the glass while still
    // scrolling clear of it. The slot anchors the load bar above the dock.
    let slot = UILayoutGuide()
    host.addLayoutGuide(slot)
    let slotHeight = slot.heightAnchor.constraint(equalToConstant: model.slotHeight)
    slotConstraint = slotHeight

    let container = DockContainerView()
    container.model = model
    container.backgroundColor = .clear
    container.translatesAutoresizingMaskIntoConstraints = false
    host.addSubview(container)
    self.container = container

    let hosting = UIHostingController(rootView: DockView(model: model))
    hosting.view.backgroundColor = .clear
    hosting.view.translatesAutoresizingMaskIntoConstraints = false
    hosting.overrideUserInterfaceStyle = model.palette.appearance
    // A hosting controller outside the view controller tree misses safe area
    // and size updates; adopt it into the one that owns the window.
    let owner = Self.owningController(of: host)
    owner?.addChild(hosting)
    container.addSubview(hosting.view)
    if let owner { hosting.didMove(toParent: owner) }
    self.hosting = hosting

    // Native glass top bar: page title, in-game week/month/year, turn clock or
    // depleting countdown ring, search and notifications.
    let top = UIHostingController(rootView: DockTopBar(model: model))
    top.view.backgroundColor = .clear
    top.view.translatesAutoresizingMaskIntoConstraints = false
    top.overrideUserInterfaceStyle = model.palette.appearance
    top.view.isHidden = true
    if let owner { owner.addChild(top) }
    host.addSubview(top.view)
    if let owner { top.didMove(toParent: owner) }
    self.topHosting = top
    let topLeading = top.view.leadingAnchor.constraint(greaterThanOrEqualTo: host.leadingAnchor, constant: 10)
    let topTrailing = top.view.trailingAnchor.constraint(lessThanOrEqualTo: host.trailingAnchor, constant: -10)
    let topWidth = top.view.widthAnchor.constraint(equalTo: host.widthAnchor, constant: -20)
    topWidth.priority = .defaultHigh
    NSLayoutConstraint.activate([
      top.view.topAnchor.constraint(equalTo: host.safeAreaLayoutGuide.topAnchor, constant: 6),
      top.view.centerXAnchor.constraint(equalTo: host.centerXAnchor),
      topLeading,
      topTrailing,
      topWidth,
      top.view.widthAnchor.constraint(lessThanOrEqualToConstant: DockStyle.maxWidth),
      top.view.heightAnchor.constraint(equalToConstant: 56),
    ])

    // The page fills the host behind the floating dock.
    NSLayoutConstraint.activate([
      slot.leadingAnchor.constraint(equalTo: host.leadingAnchor),
      slot.trailingAnchor.constraint(equalTo: host.trailingAnchor),
      slot.bottomAnchor.constraint(equalTo: host.bottomAnchor),
      slotHeight,
      webView.topAnchor.constraint(equalTo: host.topAnchor),
      webView.leadingAnchor.constraint(equalTo: host.leadingAnchor),
      webView.trailingAnchor.constraint(equalTo: host.trailingAnchor),
      webView.bottomAnchor.constraint(equalTo: host.bottomAnchor),
      container.topAnchor.constraint(equalTo: host.topAnchor),
      container.bottomAnchor.constraint(equalTo: host.bottomAnchor),
      container.leadingAnchor.constraint(equalTo: host.leadingAnchor),
      container.trailingAnchor.constraint(equalTo: host.trailingAnchor),
      hosting.view.topAnchor.constraint(equalTo: container.topAnchor),
      hosting.view.bottomAnchor.constraint(equalTo: container.bottomAnchor),
      hosting.view.leadingAnchor.constraint(equalTo: container.leadingAnchor),
      hosting.view.trailingAnchor.constraint(equalTo: container.trailingAnchor),
    ])
    self.host = host
    host.layoutIfNeeded()
    homeInsetChanged()
    moveSlot(to: model.slotHeight)
    loadView.onSettled = { [weak self] in self?.applyDockInset() }
    loadView.install(in: host, webView: webView, above: slot.topAnchor) { [weak self] in
      self?.perform(.launcher)
    }

    model.onSearch = { [weak self] in self?.openSearch() }
    model.onTab = { [weak self] tab in self?.handle(tab) }
    model.onDragBegan = { [weak self] in
      self?.openHaptic.prepare()
      self?.closeHaptic.prepare()
    }
    model.onOpenPath = { [weak self] path in self?.openGamePath(path) }
    model.onSwitchCharacter = { [weak self] path in self?.switchCharacter(path) }
    model.onOpenExternal = { [weak self] url in self?.openExternal(url) }
    model.onApp = { [weak self] app in self?.perform(app) }
    // A new layout can move the page to a different tab; look again.
    model.$layout.dropFirst().receive(on: DispatchQueue.main).sink { [weak self] _ in
      guard let self else { return }
      self.select(self.selection(for: self.lastURL))
    }.store(in: &cancellables)
    model.$slotHeight.removeDuplicates().dropFirst().receive(on: DispatchQueue.main).sink { [weak self] height in
      self?.moveSlot(to: height)
    }.store(in: &cancellables)
    observers.append(NotificationCenter.default.addObserver(forName: UIAccessibility.reduceMotionStatusDidChangeNotification, object: nil, queue: .main) { [weak self] _ in
      self?.model.reduceMotion = UIAccessibility.isReduceMotionEnabled
    })
    // An open panel is modal for VoiceOver: the page behind it is out of
    // reach, and the panel's title is announced as it opens.
    model.$expanded.removeDuplicates().dropFirst().receive(on: DispatchQueue.main).sink { [weak self] open in
      guard let self else { return }
      if open { self.model.showBarsNow() } else { self.model.scheduleAutoHide() }
      if open { self.openHaptic.impactOccurred() } else { self.closeHaptic.impactOccurred() }
      self.openHaptic.prepare()
      self.closeHaptic.prepare()
      self.container?.accessibilityViewIsModal = open
      if open { UIAccessibility.post(notification: .screenChanged, argument: self.model.title(of: self.model.panel)) }
    }.store(in: &cancellables)
    model.$barsHidden.removeDuplicates().dropFirst().receive(on: DispatchQueue.main).sink { [weak self] _ in
      guard let self else { return }
      self.applyBarsHidden(self.model.topBarHidden)
    }.store(in: &cancellables)
    model.$modalOpen.removeDuplicates().dropFirst().receive(on: DispatchQueue.main).sink { [weak self] _ in
      guard let self else { return }
      self.applyBarsHidden(self.model.topBarHidden)
    }.store(in: &cancellables)
    model.onHistoryBack = { [weak self] in self?.goBack() }
    model.onHistoryForward = { [weak self] in self?.goForward() }
    model.onReloadPage = { [weak self] in self?.reload() }
    model.onSharePage = { [weak self] in self?.shareCurrentPage() }
    model.$panel.removeDuplicates().dropFirst().receive(on: DispatchQueue.main).sink { [weak self] panel in
      guard let self, self.model.expanded else { return }
      UIAccessibility.post(notification: .screenChanged, argument: self.model.title(of: panel))
    }.store(in: &cancellables)
    // With the soft keyboard up the dock steps aside, as Android's does.
    observers.append(NotificationCenter.default.addObserver(forName: UIResponder.keyboardWillChangeFrameNotification, object: nil, queue: .main) { [weak self] note in
      self?.keyboardChanged(note)
    })
    observers.append(NotificationCenter.default.addObserver(forName: UIResponder.keyboardWillHideNotification, object: nil, queue: .main) { [weak self] _ in
      self?.model.setKeyboardUp(false, height: 0)
    })

    // Silences the floating AHD button mobile.rs keeps as a fallback for a
    // dock that never attached. The flag carries no data and no capability.
    let flag = "window.__ahdclientNativeTabs = true;"
    webView.configuration.userContentController.addUserScript(
      WKUserScript(source: flag, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    webView.evaluateJavaScript(flag, completionHandler: nil)

    bridgeTurnComplete(on: webView)
    bridgeMobileOverlay(on: webView)
    announceNativeStatus(on: webView)

    if let preview {
      applyPreview(preview)
      return
    }

    urlObservation = webView.observe(\.url, options: [.initial, .new]) { [weak self] view, _ in
      DispatchQueue.main.async { self?.follow(view.url) }
    }
    // The launcher's own screen changes are history updates the url
    // observation never sees; the launcher reports them through the handler.
    installLauncherReport(on: webView)
    installPullToRefresh(on: webView)
    // The status poll. BriefingStore also refuses to ask the network more
    // than once a minute, so this and the other triggers cannot pile up.
    timers.append(Timer.scheduledTimer(withTimeInterval: 60, repeats: true) { [weak self] _ in
      guard UIApplication.shared.applicationState == .active else { return }
      self?.refreshStatus()
    })
    observers.append(NotificationCenter.default.addObserver(forName: UIApplication.willResignActiveNotification, object: nil, queue: .main) { [weak self] _ in
      self?.model.sceneActive = false
    })
    observers.append(NotificationCenter.default.addObserver(forName: UIAccessibility.reduceTransparencyStatusDidChangeNotification, object: nil, queue: .main) { [weak self] _ in
      self?.model.reduceTransparency = UIAccessibility.isReduceTransparencyEnabled
    })
    observers.append(NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
      self?.model.sceneActive = true
      self?.refreshStatus()
      self?.refreshClientFlags()
      self?.refreshTurnStatusFallback(maxAge: 60)
      if let url = self?.webView?.url, NativeLoadView.isGamePage(url) {
        NativeAlerts.shared.clearDelivered(viewing: DockTabs.path(url))
      }
      self?.refreshLocale()
      self?.refreshLayout(maxAge: 30)
    })
    refreshLocale()
    refreshClientFlags(maxAge: 0)
    // Paint the last known figures and the cached tabs at once, then ask for fresh ones.
    apply(BriefingStore.read())
    refreshStatus()
    refreshTurnStatusFallback(maxAge: 0)
  }

  private static func owningController(of view: UIView) -> UIViewController? {
    var responder: UIResponder? = view
    while let next = responder?.next {
      if let controller = next as? UIViewController { return controller }
      responder = next
    }
    return nil
  }

  /// The home indicator inset of the window; the dock's bottom pad follows
  /// this and never the keyboard.
  func homeInsetChanged() {
    guard let inset = host?.window?.safeAreaInsets.bottom else { return }
    model.setHomeInset(inset)
  }

  private func keyboardChanged(_ note: Notification) {
    guard let frame = (note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? NSValue)?.cgRectValue else { return }
    guard let window = host?.window else { return }
    // Judge the keyboard against the app's own window, in its coordinates:
    // on iPad in Split View, Slide Over or a smaller window the app does not
    // own the bottom of the screen.
    let local = window.convert(frame, from: window.screen.coordinateSpace)
    let docked = DockKeyboard.coversDock(keyboard: local, window: window.bounds)
    // A native sheet (Ask) has its own keyboard; the page behind it stays put.
    if docked, let host, Self.owningController(of: host)?.presentedViewController != nil { return }
    let overlap = window.bounds.intersection(local)
    let kbHeight = docked && !overlap.isNull ? overlap.height : 0
    model.setKeyboardUp(docked, height: kbHeight)
  }

  private func moveSlot(to height: CGFloat) {
    slotConstraint?.constant = height
    if let webView {
      webView.scrollView.contentInset.bottom = height
      webView.scrollView.verticalScrollIndicatorInsets.bottom = height
    }
    applyDockInset()
    guard let host else { return }
    if model.reduceMotion {
      host.layoutIfNeeded()
      return
    }
    UIView.animate(withDuration: 0.28, delay: 0, options: [.beginFromCurrentState, .curveEaseInOut]) { host.layoutIfNeeded() }
  }

  /// Keeps the page's bottom padding in step with the floating dock height.
  private var lastInsetApplied: (height: CGFloat, place: String)?

  private func applyDockInset() {
    guard let webView else { return }
    let height = max(0, model.slotHeight)
    if let last = lastInsetApplied, abs(last.height - height) < 0.5, last.place == lastPlace {
      return
    }
    lastInsetApplied = (height, lastPlace)
    let script = "document.documentElement.style.setProperty('--native-dock-height','\(String(format: "%.1f", height))px')"
    webView.evaluateJavaScript(script, completionHandler: nil)
  }

  /// Opens a game page in place through the page's router when the bridge is
  /// ready, so the game does not reload and flash its loading screen. A full
  /// load is the fallback on first entry, /api/* redirects, or an older page.
  private func navigate(_ url: URL) {
    guard let webView else { return }
    if let current = webView.url, current.scheme == "https", url.scheme == "https",
       current.host == url.host, let components = URLComponents(url: url, resolvingAgainstBaseURL: false) {
      var path = components.percentEncodedPath
      if path.isEmpty { path = "/" }
      if path.hasPrefix("/api/") {
        if path.hasPrefix("/api/auth/active-character") {
          prepareCharacterSwitchRefresh()
        }
        webView.load(URLRequest(url: url))
        return
      }
      if let query = components.percentEncodedQuery, !query.isEmpty { path += "?" + query }
      if let fragment = components.percentEncodedFragment, !fragment.isEmpty { path += "#" + fragment }
      let quoted: String
      if let data = try? JSONSerialization.data(withJSONObject: [path]),
         let text = String(data: data, encoding: .utf8), text.count >= 2 {
        quoted = String(text.dropFirst().dropLast())
      } else {
        quoted = "\"/\""
      }
      let script = "(function(){try{return !!(window.__ahdNavigate&&window.__ahdNavigate(\(quoted)))}catch(e){return false}})()"
      webView.evaluateJavaScript(script) { [weak webView] result, _ in
        let ok = (result as? Bool) ?? ((result as? NSNumber)?.boolValue ?? false)
        if !ok { webView?.load(URLRequest(url: url)) }
      }
    } else {
      webView.load(URLRequest(url: url))
    }
  }

  // MARK: Page bridge

  /// The page announces a finished turn with a window event; this passes it
  /// on so the figures refresh at once instead of at the next poll. The
  /// handler accepts named events from game pages only.
  private func bridgeTurnComplete(on webView: WKWebView) {
    messages.controller = self
    let controller = webView.configuration.userContentController
    controller.removeScriptMessageHandler(forName: DockMessageHandler.name)
    controller.add(messages, name: DockMessageHandler.name)
    let script = """
      (function () {
        if (window.__ahdDockTurn) return;
        window.__ahdDockTurn = true;
        window.addEventListener('ahd:page-alerts-changed', function () {
          try { window.webkit.messageHandlers.\(DockMessageHandler.name).postMessage('page-alerts-changed'); } catch (e) {}
        });
        window.addEventListener('ahd:turn-complete', function () {
          try { window.webkit.messageHandlers.\(DockMessageHandler.name).postMessage('turn-complete'); } catch (e) {}
        });
        window.addEventListener('ahd:turn-status', function (event) {
          try { window.webkit.messageHandlers.\(DockMessageHandler.name).postMessage('turn-status:' + JSON.stringify(event.detail || {})); } catch (e) {}
        });
        window.addEventListener('scroll', function () {
          var now = Date.now();
          if (now - (window.__ahdLastScrollPost || 0) < 80) return;
          window.__ahdLastScrollPost = now;
          try { window.webkit.messageHandlers.\(DockMessageHandler.name).postMessage('scroll-activity'); } catch (e) {}
        }, true);
      })();
      """
    controller.addUserScript(WKUserScript(source: script, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    webView.evaluateJavaScript(script + "window.dispatchEvent(new Event('ahd:dock-ready'));", completionHandler: nil)
    let titleScript = """
      (function () {
        if (window.__ahdDockTitle) return;
        window.__ahdDockTitle = true;
        var last = "";
        var scheduled = false;
        function readSpacedText(el) {
          if (!el) return "";
          if (typeof el.innerText === "string" && el.innerText.trim()) {
            return el.innerText.split("\\n").join(" ").split("\\t").join(" ").split(" ").filter(function (p) { return p; }).join(" ");
          }
          var parts = [];
          function walk(node) {
            if (!node) return;
            if (node.nodeType === 3) {
              var s = (node.nodeValue || "").trim();
              if (s) parts.push(s);
              return;
            }
            if (node.nodeType === 1) {
              var children = node.childNodes;
              for (var i = 0; i < children.length; i++) walk(children[i]);
            }
          }
          walk(el);
          return parts.join(" ").split(" ").filter(function (p) { return p; }).join(" ");
        }
        function report() {
          scheduled = false;
          var title = (document.title || "").split("|")[0].trim();
          var heading = document.querySelector("h1");
          var spaced = readSpacedText(heading);
          if (spaced) title = spaced;
          if (!title || title === last) return;
          last = title;
          try { window.webkit.messageHandlers.\(DockMessageHandler.name).postMessage("page-title:" + title); } catch (e) {}
        }
        function queue() {
          if (scheduled) return;
          scheduled = true;
          requestAnimationFrame(report);
        }
        report();
        window.addEventListener("popstate", queue);
        window.addEventListener("hashchange", queue);
        setTimeout(report, 300);
        setTimeout(report, 1200);
        if (document.body) {
          new MutationObserver(queue).observe(document.body, { childList: true, subtree: true, characterData: true });
        } else {
          document.addEventListener("DOMContentLoaded", queue, { once: true });
        }
      })();
      """
    controller.addUserScript(WKUserScript(source: titleScript, injectionTime: .atDocumentEnd, forMainFrameOnly: true))
    webView.evaluateJavaScript(titleScript, completionHandler: nil)
  }

  /// Hides the duplicate web Ask Keir floating button inside the mobile shell
  /// and tells the dock when a web modal/dialog opens so the floating glass
  /// bar steps aside instead of covering modal buttons at the bottom.
  private func bridgeMobileOverlay(on webView: WKWebView) {
    let controller = webView.configuration.userContentController
    let script = """
      (function () {
        if (window.__ahdDockOverlay) return;
        window.__ahdDockOverlay = true;
        function injectStyle() {
          if (document.getElementById('ahd-native-dock-hide')) return;
          var style = document.createElement('style');
          style.id = 'ahd-native-dock-hide';
          style.textContent = '[data-ask-fab],[data-ask-sheet]{display:none!important;}html,body{overscroll-behavior-y:auto!important;}';
          (document.head || document.documentElement).appendChild(style);
        }
        injectStyle();
        var last = false;
        var scheduled = false;
        function hasOpenModal() {
          var nodes = document.querySelectorAll('[role="dialog"][aria-modal="true"],[role="alertdialog"][aria-modal="true"],dialog[open]');
          for (var i = 0; i < nodes.length; i++) {
            var el = nodes[i];
            if (el.getAttribute('aria-hidden') === 'true' || el.hasAttribute('inert')) continue;
            var st = window.getComputedStyle(el);
            if (st.display !== 'none' && st.visibility !== 'hidden' && st.opacity !== '0') return true;
          }
          return false;
        }
        function check() {
          scheduled = false;
          injectStyle();
          var open = hasOpenModal();
          if (open === last) return;
          last = open;
          try { window.webkit.messageHandlers.\(DockMessageHandler.name).postMessage(open ? 'modal-open' : 'modal-closed'); } catch (e) {}
        }
        function queue() {
          if (scheduled) return;
          scheduled = true;
          requestAnimationFrame(check);
        }
        function start() {
          injectStyle();
          if (!document.documentElement) return;
          new MutationObserver(queue).observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['open', 'aria-modal', 'aria-hidden', 'inert', 'role', 'style', 'class'] });
          queue();
        }
        if (document.readyState === 'loading') {
          document.addEventListener('DOMContentLoaded', start, { once: true });
        } else {
          start();
        }
      })();
      """
    controller.addUserScript(WKUserScript(source: script, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    webView.evaluateJavaScript(script, completionHandler: nil)
  }

  fileprivate func setModalOpen(_ open: Bool) {
    model.setModalOpen(open)
  }

  /// Adds the marker to the webview's user agent. It applies from the next
  /// navigation, so a game page already loaded is reloaded once to pick it up.
  private func announceNativeStatus(on webView: WKWebView) {
    func set(_ base: String) {
      guard !base.contains(Self.statusMarker) else { return }
      let truthful = DockUserAgent.truthful(base, isPad: UIDevice.current.userInterfaceIdiom == .pad, systemVersion: UIDevice.current.systemVersion)
      webView.customUserAgent = truthful + " " + Self.statusMarker
      if preview == nil, let host = webView.url?.host, Self.gameHosts.contains(host) { webView.reload() }
    }
    if let agent = webView.customUserAgent, !agent.isEmpty {
      set(agent)
    } else {
      webView.evaluateJavaScript("navigator.userAgent") { result, _ in
        if let agent = result as? String, !agent.isEmpty { set(agent) }
      }
    }
  }

  fileprivate func launcherMoved() {
    follow(webView?.url)
  }

  /// The launcher is the app's own page and changes screens with history
  /// updates, which the url observation does not see. It reports each one so
  /// no timer has to ask.
  private func installLauncherReport(on webView: WKWebView) {
    let script = """
      (function () {
        if (location.protocol !== 'tauri:' || window.__ahdDockNav) return;
        window.__ahdDockNav = true;
        function report() {
          try { window.webkit.messageHandlers.\(DockMessageHandler.name).postMessage('launcher-moved'); } catch (e) {}
        }
        ['pushState', 'replaceState'].forEach(function (name) {
          var original = history[name];
          history[name] = function () { var result = original.apply(this, arguments); report(); return result; };
        });
        window.addEventListener('popstate', report);
        window.addEventListener('hashchange', report);
      })();
      """
    webView.configuration.userContentController.addUserScript(
      WKUserScript(source: script, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    webView.evaluateJavaScript(script, completionHandler: nil)
  }

  private var refreshTimeout: DispatchWorkItem?
  private var pullRefreshing = false
  private var pendingCharacterSwitch = false

  private func prepareCharacterSwitchRefresh() {
    pendingCharacterSwitch = true
    layoutFetchedAt.removeAll()
  }

  private func switchCharacter(_ path: String) {
    guard let safe = BriefingStore.gamePath(path), let url = URL(string: siteOrigin() + safe) else { return }
    model.close()
    prepareCharacterSwitchRefresh()
    webView?.load(URLRequest(url: url))
  }

  /// Pull down at the top of a game page to reload it, using the floating
  /// bottom glass globe pill instead of the top system spinner.
  private func installPullToRefresh(on webView: WKWebView) {
    refreshControl.tintColor = .clear
    refreshControl.addTarget(self, action: #selector(pulledToRefresh), for: .valueChanged)
    loadingObservation = webView.observe(\.isLoading, options: [.new]) { [weak self] view, _ in
      guard !view.isLoading else { return }
      DispatchQueue.main.async {
        self?.endRefreshing()
        if let self, self.pendingCharacterSwitch, Self.isGamePageURL(view.url) {
          self.pendingCharacterSwitch = false
          self.refreshStatus(maxAge: 0)
          self.refreshLayout(maxAge: 0)
        }
      }
    }
  }

  @objc private func pulledToRefresh() {
    guard let webView, Self.isGamePageURL(webView.url) else {
      endRefreshing()
      return
    }
    openHaptic.impactOccurred()
    refreshControl.endRefreshing()
    pullRefreshing = true
    loadView.showLoadingNow()
    refreshTimeout?.cancel()
    let timeout = DispatchWorkItem { [weak self] in self?.endRefreshing() }
    refreshTimeout = timeout
    DispatchQueue.main.asyncAfter(deadline: .now() + 12, execute: timeout)
    webView.reload()
  }

  private func endRefreshing() {
    refreshTimeout?.cancel()
    refreshTimeout = nil
    if refreshControl.isRefreshing { refreshControl.endRefreshing() }
    guard pullRefreshing else { return }
    pullRefreshing = false
    turnHaptic.notificationOccurred(.success)
  }

  private static func isGamePageURL(_ url: URL?) -> Bool {
    guard let url else { return false }
    return url.scheme == "https" && gameHosts.contains(url.host ?? "")
  }

  /// A game page gets the control and vertical bounce so pull-to-refresh always triggers;
  /// the launcher gets none.
  private func syncRefreshControl(for url: URL) {
    guard let scrollView = webView?.scrollView else { return }
    if Self.isGamePageURL(url) {
      scrollView.bounces = true
      scrollView.alwaysBounceVertical = true
      if scrollView.refreshControl == nil { scrollView.refreshControl = refreshControl }
    } else if scrollView.refreshControl != nil {
      refreshControl.endRefreshing()
      scrollView.refreshControl = nil
    }
  }

  /// A link to an outside site opens in a Safari sheet over the game. The
  /// check is looser than the dock's own list: any plain https address.
  func openExternalPage(_ url: URL) {
    DispatchQueue.main.async { [weak self] in
      guard let self, url.scheme == "https", url.user == nil, url.password == nil, url.host != nil else { return }
      let safari = SFSafariViewController(url: url)
      safari.preferredBarTintColor = model.palette.ui(model.palette.card)
      safari.preferredControlTintColor = model.palette.ui(model.palette.selected)
      self.topController()?.present(safari, animated: true)
    }
  }

  fileprivate func pageAlertsChanged() {
    if layoutInFlight != nil { refreshAlertsAfterLayout = true }
    else { refreshLayout(maxAge: 0) }
  }

  private var refreshAlertsAfterLayout = false

  fileprivate func turnCompleted() {
    guard Date().timeIntervalSince(lastTurnSignal) > 4 else { return }
    lastTurnSignal = Date()
    model.turnProcessing = false
    model.processingStartedAt = nil
    model.processingProgress = nil
    turnHaptic.notificationOccurred(.success)
    refreshStatus(maxAge: 3)
    // The clock can lag the turn by a moment; look once more.
    DispatchQueue.main.asyncAfter(deadline: .now() + 8) { [weak self] in self?.refreshStatus(maxAge: 3) }
  }

  // MARK: Tabs

  /// A tap on a tab, or a Cmd+number: the tab does what the game (or the app,
  /// for its own tabs) says it does.
  func handle(_ tab: DockTab) {
    guard webView != nil else { return }
    if model.displayedID != tab.id { haptics.selectionChanged() }
    switch tab.kind {
    case .sheet(let key):
      if !model.expanded { refreshLayout(maxAge: 10) }
      model.toggleSheet(key)
    case .page(let href):
      model.close()
      openGamePath(href)
      // Highlight the tab at once; following the page corrects it if the
      // navigation is refused.
      select(tab.id)
    case .app(let app):
      model.close()
      perform(app, from: tab)
    }
  }

  /// Cmd+1 to Cmd+5: the dock's tabs, left to right.
  func openTab(at index: Int) {
    guard model.tabs.indices.contains(index) else { return }
    handle(model.tabs[index])
  }

  var tabTitles: [String] { model.tabs.map { $0.label } }

  /// The app's own destinations, from a tab or from the More sheet.
  func perform(_ app: DockApp, from tab: DockTab? = nil) {
    guard let webView else { return }
    let again = tab.map { $0.id == model.selectedID } ?? false
    let site = siteOrigin()
    switch app {
    case .game:
      if BriefingStore.sessionFingerprint() == nil {
        if let url = URL(string: Self.launcher), webView.url != url { webView.load(URLRequest(url: url)) }
        break
      }
      // Back to the page the player was last reading; Game again goes home.
      let target = again ? URL(string: site + "/") : lastGameURL ?? URL(string: site + "/")
      if let target { navigate(target) }
    case .briefing:
      if !again, let url = URL(string: Self.launcher + "?screen=briefing") { webView.load(URLRequest(url: url)) }
    case .inbox:
      if let url = URL(string: site + "/notifications") { navigate(url) }
    case .ask:
      NativeAskController.shared.present()
      return
    case .alerts:
      NativeAlerts.shared.showManager(from: topController())
      return
    case .worldDivided:
      if model.worldEnabled, let url = URL(string: Self.worldSite) { webView.load(URLRequest(url: url)) }
    case .launcher:
      if let url = URL(string: Self.launcher) { webView.load(URLRequest(url: url)) }
    case .settings:
      if let url = URL(string: Self.launcher + "?screen=settings") { webView.load(URLRequest(url: url)) }
    case .share:
      shareCurrentPage()
      return
    }
    if let tab { select(tab.id) }
  }

  /// A Home Screen quick action. Signed-out players land on the launcher, the
  /// rest use the same openers as the dock. False means the webview is not ready yet.
  func openQuickAction(_ action: QuickAction) -> Bool {
    guard let webView, let current = webView.url, current.absoluteString != "about:blank" else { return false }
    guard !(BriefingStore.session() ?? "").isEmpty else {
      if let url = URL(string: Self.launcher) { webView.load(URLRequest(url: url)) }
      return true
    }
    model.close()
    switch action {
    case .inbox: perform(.inbox)
    case .briefing: perform(.briefing)
    case .ask: perform(.ask)
    case .actions: openGamePath("/actions")
    }
    return true
  }

  /// Keep the shared destination out of login requests and provider callbacks.
  func openLink(_ path: String) -> Bool {
    guard let webView, let current = webView.url, current.absoluteString != "about:blank" else { return false }
    model.close()
    let destination: String
    if (BriefingStore.session() ?? "").isEmpty {
      guard let encoded = path.addingPercentEncoding(withAllowedCharacters: .alphanumerics) else { return false }
      destination = "/login#shared=" + encoded
    } else {
      destination = path
    }
    guard let url = URL(string: Self.site + destination) else { return false }
    if current.host?.lowercased() == Self.sandboxHost {
      guard let presenter = topController(), !(presenter is UIAlertController) else { return false }
      let german = layoutLocale == "de"
      let alert = UIAlertController(
        title: german ? "Link im Mehrspielermodus öffnen?" : "Open this link in Multiplayer?",
        message: german ? "Du verlässt die Sandbox." : "This will leave the Sandbox.",
        preferredStyle: .alert)
      alert.addAction(UIAlertAction(title: german ? "Abbrechen" : "Cancel", style: .cancel))
      alert.addAction(UIAlertAction(title: german ? "Öffnen" : "Open", style: .default) { [weak webView] _ in
        webView?.load(URLRequest(url: url))
      })
      presenter.present(alert, animated: true)
    } else {
      navigate(url)
    }
    return true
  }

  func showLinkFailure(_ url: URL) {
    var presenter = topController() ?? UIApplication.shared.connectedScenes
      .compactMap { $0 as? UIWindowScene }.flatMap { $0.windows }
      .first { $0.isKeyWindow }?.rootViewController
    while let next = presenter?.presentedViewController { presenter = next }
    let german = layoutLocale == "de"
    let alert = UIAlertController(
      title: german ? "Der Link konnte nicht geöffnet werden" : "Couldn’t open this link",
      message: url.absoluteString, preferredStyle: .alert)
    alert.addAction(UIAlertAction(title: german ? "Kopieren" : "Copy link", style: .default) { _ in
      UIPasteboard.general.string = url.absoluteString
    })
    alert.addAction(UIAlertAction(title: german ? "Schließen" : "Dismiss", style: .cancel))
    presenter?.present(alert, animated: true)
  }

  /// A row in a sheet or the status: a game page, never anything off the site.
  private func openGamePath(_ path: String) {
    guard let safe = BriefingStore.gamePath(path), let url = URL(string: siteOrigin() + safe) else { return }
    navigate(url)
  }

  private func forgetSearch() {
    searchReturn = nil
    model.recentPages = []
    if model.isSearchOpen { model.close(animated: false) }
  }

  private func recordRecentPage(path: String, title: String?) {
    guard !Self.bareGamePaths.contains(path), path != "/", let safe = BriefingStore.gamePath(path) else { return }
    let rawTitle = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    let cleaned: String
    if let cut = rawTitle.range(of: " | ") {
      cleaned = String(rawTitle[..<cut.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
    } else if !rawTitle.isEmpty && rawTitle != "A House Divided" {
      cleaned = rawTitle
    } else {
      let segment = safe.split(separator: "/").last.map(String.init) ?? safe
      cleaned = segment.replacingOccurrences(of: "-", with: " ").capitalized
    }
    guard !cleaned.isEmpty else { return }
    var next = model.recentPages.filter { $0.path != safe }
    next.insert(DockRecentPage(title: cleaned, path: safe), at: 0)
    model.recentPages = Array(next.prefix(4))
  }

  private func openSearch() {
    if model.isSearchOpen {
      model.close()
      return
    }
    guard let webView, let origin = URL(string: siteOrigin()) else { return }
    let cookieStore = webView.configuration.websiteDataStore.httpCookieStore
    let account = layoutAccount
    let initialQuery = searchReturn.flatMap { $0.expires > Date() ? $0.query : nil } ?? ""
    searchReturn = nil
    model.searchOrigin = origin
    model.searchCookieStore = cookieStore
    model.searchInitialQuery = initialQuery
    model.onSearchRemember = { [weak self] query in
      guard let self, account != nil, self.layoutAccount == account, !self.onSandbox,
            self.siteOrigin() == origin.absoluteString else { return }
      self.searchReturn = (query, Date().addingTimeInterval(300))
    }
    model.onSearchAllResults = { [weak self] term in
      guard let self, let url = DockSearchView.url(origin: origin, path: "search", query: term) else { return }
      self.navigate(url)
    }
    model.toggleSearch()
  }

  func reload() { webView?.reload() }
  func goBack() { if webView?.canGoBack == true { webView?.goBack() } }
  func goForward() { if webView?.canGoForward == true { webView?.goForward() } }
  func closePanel() { model.close() }
  var panelIsOpen: Bool { model.expanded }

  private func shareCurrentPage() {
    guard let url = webView?.url, Self.isGamePageURL(url), let presenter = topController() else { return }
    let items: [Any] = [model.pageTitle, url]
    let sheet = UIActivityViewController(activityItems: items, applicationActivities: nil)
    if let popover = sheet.popoverPresentationController {
      popover.sourceView = host
      popover.sourceRect = CGRect(x: (host?.bounds.midX ?? 0), y: (host?.bounds.maxY ?? 0) - 80, width: 1, height: 1)
    }
    presenter.present(sheet, animated: true)
  }

  private func siteOrigin() -> String {
    webView?.url?.host == Self.sandboxHost ? "https://" + Self.sandboxHost : Self.site
  }

  private static func isOurPage(_ url: URL?) -> Bool {
    guard let url, let host = url.host else { return false }
    if url.scheme == "tauri" && host == "localhost" { return true }
    return url.scheme == "https" && gameHosts.contains(host)
  }

  private func selection(for url: URL?) -> String? {
    DockTabs.selection(for: url, tabs: model.tabs, usingGameTabs: model.usingGameTabs, signedIn: layoutAccount != nil)
  }

  fileprivate func receivePalette(_ palette: DockPalette, from host: String) {
    guard let url = webView?.url, url.scheme == "https", url.host == host else { return }
    applyPalette(palette)
  }

  /// The page's own theme; the bars may be pinned to another one in Settings.
  private var pagePalette = DockPalette.standard

  private func applyBarPalette() {
    let bars = DockPalette.bars(over: pagePalette, themeMode: model.themeMode)
    guard bars != model.palette else { return }
    model.palette = bars
    hosting?.overrideUserInterfaceStyle = bars.appearance
    topHosting?.overrideUserInterfaceStyle = bars.appearance
  }

  private func applyPalette(_ next: DockPalette) {
    guard next != pagePalette else { return }
    pagePalette = next
    applyBarPalette()
    host?.overrideUserInterfaceStyle = next.appearance
    if let webView {
      webView.overrideUserInterfaceStyle = next.appearance
      NativeLauncherAppearance.apply(to: webView)
    }
    host?.backgroundColor = next.ui(next.page)
    webView?.scrollView.backgroundColor = next.ui(next.page)
    refreshControl.tintColor = .clear
    loadView.applyPalette(next)
  }

  private var flagsFetchedAt: Date?
  private var flagsInFlight = false

  private func refreshClientFlags(maxAge: TimeInterval = 300) {
    if flagsInFlight { return }
    if let last = flagsFetchedAt, Date().timeIntervalSince(last) < maxAge { return }
    guard let url = URL(string: Self.site + "/api/client-flags") else { return }
    flagsInFlight = true
    var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    URLSession.shared.dataTask(with: request) { [weak self] data, response, _ in
      defer { DispatchQueue.main.async { self?.flagsInFlight = false } }
      guard let self,
            let http = response as? HTTPURLResponse, http.statusCode == 200,
            let data, data.count <= 16_384,
            let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
            (json["version"] as? Int) == 1,
            let features = json["features"] as? [String: Any],
            let world = features["world"] as? [String: Any],
            let enabled = world["enabled"] as? Bool else { return }
      DispatchQueue.main.async {
        self.flagsFetchedAt = Date()
        self.model.worldEnabled = enabled
        UserDefaults.standard.set(enabled, forKey: "ahdWorldEnabled")
      }
    }.resume()
  }

  private func follow(_ url: URL?) {
    model.onWorldDivided = (url?.host?.lowercased() == Self.worldHost)
    guard Self.isOurPage(url), let url else { return }
    model.setModalOpen(false)
    let isGame = url.scheme == "https"
    if !isGame { applyPalette(.bars(over: .standard, themeMode: model.themeMode)) }
    let path = DockTabs.path(url)
    setTopBarVisible(isGame && !Self.bareGamePaths.contains(path))
    let inbox = isGame && path == "/notifications"
    if isGame && !inbox {
      lastGameURL = url
      rememberGamePage(url, path: path)
      recordRecentPage(path: path, title: webView?.title)
    }
    lastURL = url
    model.canGoBack = webView?.canGoBack ?? false
    model.canGoForward = webView?.canGoForward ?? false
    syncRefreshControl(for: url)
    // Only a move to another page closes the open sheet; a query or hash
    // update on the same page (a tabbed page syncing its tab) leaves it be.
    let place = (url.host ?? "") + path
    if place != lastPlace {
      let leftCreator = lastPlace.hasSuffix("/create-character") && path != "/create-character"
      lastPlace = place
      if isGame { NativeAlerts.shared.clearDelivered(viewing: path) }
      model.close()
      pageMoved(url, path: path, isGame: isGame)
      if leftCreator && isGame {
        layoutFetchedAt.removeAll()
        refreshStatus(maxAge: 0)
        refreshLayout(maxAge: 0)
      }
      applyDockInset()
    }
    let strip = Self.showsStatus(on: url)
    if strip != model.onStripPage {
      model.onStripPage = strip
      // Back on a game page: look for fresh figures.
      if strip { refreshStatus() }
    }
    if inbox != onInboxPage {
      // The player just read the inbox; ask the site for the new count.
      if onInboxPage { refreshStatus() }
      if inbox { inboxVisitedAt = Date() }
      onInboxPage = inbox
      refreshBadge()
    }
    let tab = selection(for: url)
    guard tab != model.selectedID else { return }
    // A new section of the game can change what the game wants in the dock.
    if model.selectedID != nil { refreshLayout(maxAge: 300) }
    select(tab)
  }

  /// A new page: sign-out pages drop the dock to the app tabs at once, the
  /// sandbox gets the app tabs, a country page moves Nation to that country,
  /// and the language cookie is looked at again.
  private func pageMoved(_ url: URL, path: String, isGame: Bool) {
    guard isGame else { return }
    if DockTabs.signedOutPaths.contains(path) {
      signedOutNavigation()
      return
    }
    // A vanished session drops the dock to the app tabs now, not at the next poll.
    syncAccount()
    let sandbox = url.host == Self.sandboxHost
    if sandbox != onSandbox {
      forgetSearch()
      onSandbox = sandbox
      // The sandbox is another world: the production account's tabs do not apply.
      reapplyLayout(strict: true)
      if !sandbox { refreshLayout(maxAge: 0) }
    }
    if !sandbox {
      let country = DockTabs.country(inPath: path)
      if country != layoutCountry {
        layoutCountry = country
        reapplyLayout(strict: false)
        refreshLayout(maxAge: 300)
      }
    }
    refreshLocale()
    refreshClientFlags(maxAge: 0)
  }

  /// Keep the live page for the next launch. Signed-in only, live host only,
  /// and never a sign-in page; the fingerprint ties it to this session.
  private func rememberGamePage(_ url: URL, path: String) {
    guard url.host == "ahousedividedgame.com", let account = layoutAccount else { return }
    let first = path.split(separator: "/").first.map(String.init) ?? ""
    guard !["login", "register", "logout", "auth", "api"].contains(first) else { return }
    let page = path + (url.query.map { "?" + $0 } ?? "")
    guard let safe = BriefingStore.gamePath(page) else { return }
    LastGameStore.save(path: safe, account: account)
  }

  /// /login, /register or /logout: forget the account's tabs now, then let
  /// the status poll say whether a session survived.
  private func signedOutNavigation() {
    forgetSearch()
    if let account = layoutAccount { DockLayoutCache.clear(account: account) }
    LastGameStore.clear()
    layoutAccount = nil
    model.signedIn = false
    layoutFetchedAt.removeAll()
    model.setLayout(nil)
    NativeAlerts.shared.cancelReminder()
    refreshStatus(maxAge: 0)
  }

  /// Rows the game marks external open outside the game webview: a Safari
  /// sheet for https, the mail app for mailto. Never `webView.load`.
  private func openExternal(_ url: URL) {
    guard DockExternal.url(url.absoluteString) != nil else { return }
    if url.scheme == "https" {
      let safari = SFSafariViewController(url: url)
      safari.preferredBarTintColor = model.palette.ui(model.palette.card)
      safari.preferredControlTintColor = model.palette.ui(model.palette.selected)
      topController()?.present(safari, animated: true)
    } else {
      UIApplication.shared.open(url, options: [:]) { [weak self] opened in
        if !opened { self?.showLinkFailure(url) }
      }
    }
  }

  private func topController() -> UIViewController? {
    var top = host.flatMap { Self.owningController(of: $0) }
    while let next = top?.presentedViewController { top = next }
    return top
  }

  /// Game pages carry the web status footer, except the bare ones.
  static func showsStatus(on url: URL?) -> Bool {
    guard let url, url.scheme == "https", let host = url.host, gameHosts.contains(host) else { return false }
    return !bareGamePaths.contains(DockTabs.path(url))
  }

  private func select(_ id: String?) {
    if model.selectedID != id { model.selectedID = id }
  }

  // MARK: Status

  /// Never blocks the UI: BriefingStore answers from its saved copy when the
  /// network is slow or down, and nothing here waits on it.
  private func setTopBarVisible(_ visible: Bool) {
    model.setAutoHidePageActive(visible)
    guard visible != topBarVisible || model.showsTopBar != visible else { return }
    topBarVisible = visible
    model.showsTopBar = visible
    topHosting?.view.isHidden = !visible
    applyBarsHidden(model.topBarHidden, animated: false)
    if visible { refreshTurnStatusFallback(maxAge: 60) }
    // The site reserves the top space for the native bar with CSS padding
    // (data-native-topbar), so the webview itself needs no top inset here.
    webView?.scrollView.contentInset.top = 0
    webView?.scrollView.verticalScrollIndicatorInsets.top = 0
  }

  private func applyBarsHidden(_ hidden: Bool, animated: Bool = true) {
    guard let view = topHosting?.view else { return }
    let offset: CGFloat = hidden ? -((host?.safeAreaInsets.top ?? 0) + 92) : 0
    let changes = {
      view.transform = CGAffineTransform(translationX: 0, y: offset)
      view.alpha = hidden ? 0 : 1
      view.isUserInteractionEnabled = !hidden
    }
    if animated && !model.reduceMotion {
      UIView.animate(withDuration: 0.25, delay: 0, options: [.beginFromCurrentState, .curveEaseOut], animations: changes)
    } else {
      changes()
    }
  }

  fileprivate func autoHideChanged(enabled: Bool, seconds: Double) {
    DispatchQueue.main.async { [weak self] in
      self?.model.configureAutoHide(enabled: enabled, seconds: seconds)
    }
  }

  fileprivate func applySettingsV2(_ json: String) {
    guard json.utf8.count <= 4096,
          let data = json.data(using: .utf8),
          let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
    let defaults = UserDefaults.standard
    DispatchQueue.main.async { [weak self] in
      guard let model = self?.model else { return }
      if let raw = object["surfaceStyle"] as? String, let style = DockSurfaceStyle(rawValue: raw) {
        model.surfaceStyle = style
        defaults.set(style.rawValue, forKey: "ahdSurfaceStyle")
      }
      if let mode = object["themeMode"] as? String, ["game", "dark", "light"].contains(mode) {
        model.themeMode = mode
        defaults.set(mode, forKey: "ahdThemeMode")
        self?.applyBarPalette()
      }
      if let list = object["pinnedMetrics"] as? [String] {
        let picked = Set(list).intersection(["funds", "actions", "cash"])
        if !picked.isEmpty {
          model.pinnedMetrics = picked
          defaults.set(picked.sorted(), forKey: "ahdPinnedMetrics")
        }
      }
      if let raw = object["density"] as? String, let density = DockDensity(rawValue: raw) {
        model.density = density
        defaults.set(density.rawValue, forKey: "ahdDensity")
      }
      if let value = object["seasonalEffects"] as? Bool {
        model.seasonalEffects = value
        defaults.set(value, forKey: "ahdSeasonalEffects")
      }
      if let value = object["showTabLabels"] as? Bool {
        model.showTabLabels = value
        defaults.set(value, forKey: "ahdShowTabLabels")
      }
      if let value = object["showStatusStrip"] as? Bool {
        model.showStatusStrip = value
        defaults.set(value, forKey: "ahdShowStatusStrip")
      }
      if let raw = object["topBarClockStyle"] as? String, let style = DockClockStyle(rawValue: raw) {
        model.topBarClockStyle = style
        defaults.set(style.rawValue, forKey: "ahdTopBarClockStyle")
      }
      if let value = object["topBarShowDate"] as? Bool {
        model.topBarShowDate = value
        defaults.set(value, forKey: "ahdTopBarShowDate")
      }
      if let value = object["topBarShowCharacter"] as? Bool {
        model.topBarShowCharacter = value
        defaults.set(value, forKey: "ahdTopBarShowCharacter")
      }
      if let value = object["topBarShowSearch"] as? Bool {
        model.topBarShowSearch = value
        defaults.set(value, forKey: "ahdTopBarShowSearch")
      }
    }
  }

  fileprivate func applyClientFlags(_ json: String) {
    guard json.utf8.count <= 8192,
          let data = json.data(using: .utf8),
          let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
          let features = object["features"] as? [String: Any] else { return }
    let world = (features["world"] as? [String: Any])?["enabled"] as? Bool
    DispatchQueue.main.async { [weak self] in
      guard let model = self?.model, let world else { return }
      model.worldEnabled = world
      UserDefaults.standard.set(world, forKey: "ahdWorldEnabled")
    }
  }

  fileprivate func scrollActivity() {
    DispatchQueue.main.async { [weak self] in
      self?.model.noteScrollActivity()
    }
  }

  fileprivate func pageTitleChanged(_ title: String) {
    let clean = title.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !clean.isEmpty else { return }
    let bounded = String(clean.prefix(64))
    DispatchQueue.main.async { [weak self] in self?.model.pageTitle = bounded }
  }

  fileprivate func turnStatusChanged(_ payload: String) {
    guard let data = payload.data(using: .utf8),
      let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
    let processing = object["isProcessing"] as? Bool ?? false
    let estimate = (object["estimatedTurnDurationMs"] as? NSNumber)?.doubleValue
    let progress = (object["processingProgress"] as? NSNumber)?.doubleValue
    let startedText = object["processingStartedAt"] as? String
    var started = Date()
    if let startedText {
      let precise = ISO8601DateFormatter()
      precise.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
      started = precise.date(from: startedText) ?? ISO8601DateFormatter().date(from: startedText) ?? Date()
    }
    let phaseLabel = (object["processingPhaseLabel"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
    let season = object["season"] as? [String: Any]
    let seasonActive = season?["active"] as? Bool ?? false
    let gameDate = object["gameDate"] as? [String: Any]
    let gameDateLabel = gameDate?["label"] as? String
    DispatchQueue.main.async { [weak self] in
      guard let self else { return }
      self.model.seasonActive = seasonActive
      if let gameDateLabel, !gameDateLabel.isEmpty { self.model.gameDateLabel = gameDateLabel }
      self.model.turnEstimateMs = estimate
      self.model.processingProgress = progress
      if processing {
        self.model.processingPhaseLabel = (phaseLabel?.isEmpty == false) ? phaseLabel : nil
        if !self.model.turnProcessing || self.model.processingStartedAt == nil {
          self.model.processingStartedAt = started
        }
        self.model.turnProcessing = true
      } else {
        self.model.turnProcessing = false
        self.model.processingStartedAt = nil
        self.model.processingProgress = nil
        self.model.processingPhaseLabel = nil
      }
    }
  }

  private var lastTurnStatusFetch = Date.distantPast

  private func refreshTurnStatusFallback(maxAge: TimeInterval = 60) {
    guard preview == nil else { return }
    guard Date().timeIntervalSince(lastTurnStatusFetch) >= maxAge else { return }
    guard let url = URL(string: siteOrigin() + "/api/game/turn/status") else { return }
    lastTurnStatusFetch = Date()
    let config = URLSessionConfiguration.ephemeral
    config.httpCookieStorage = nil
    config.urlCache = nil
    let session = URLSession(configuration: config)
    session.dataTask(with: url) { [weak self] data, response, _ in
      defer { session.finishTasksAndInvalidate() }
      guard let http = response as? HTTPURLResponse, http.statusCode == 200,
        let data, let text = String(data: data, encoding: .utf8) else { return }
      self?.turnStatusChanged(text)
    }.resume()
  }

  private func refreshStatus(maxAge: TimeInterval = 60) {
    guard preview == nil else { return }
    BriefingStore.refresh(maxAge: maxAge) { [weak self] saved in self?.apply(saved) }
  }

  /// Called when the webview's session cookies change (e.g. multi-account switch).
  func sessionChanged() {
    guard preview == nil else { return }
    syncAccount()
    refreshStatus(maxAge: 0)
  }

  private func apply(_ saved: SavedBriefing?) {
    guard preview == nil else { return }
    if let saved {
      let next = DockStatus(saved.data)
      if model.status != next { model.status = next }
    } else if BriefingStore.session() == nil {
      if model.status != nil { model.status = nil }
    }
    syncAccount()
    refreshBadge(saved)
    reloadWidgetsIfChanged(saved)
    scheduleTurnRefresh()
    if let saved { NativeAlerts.shared.updateBadge(unread: saved.data.inbox?.unread ?? 0) }
    offerAlerts(saved)
    NativeAlerts.shared.syncReminder(signedIn: saved != nil && layoutAccount != nil)
  }

  /// Widgets draw from the same snapshot. When the dock sees new figures, ask
  /// for a reload, but only if they changed: reloads count against a daily budget.
  private func reloadWidgetsIfChanged(_ saved: SavedBriefing?) {
    let encoder = JSONEncoder()
    encoder.outputFormatting = .sortedKeys
    let figures = saved.flatMap { try? encoder.encode($0.data) }
    guard figures != widgetFigures else { return }
    let first = widgetFigures == nil
    widgetFigures = figures
    // The first look after launch is the baseline; the app already reloads then.
    if !first { WidgetCenter.shared.reloadAllTimelines() }
  }

  /// The one-time alerts question, a moment after the first signed-in status
  /// load, never over a panel or another sheet, and only on a game page.
  private func offerAlerts(_ saved: SavedBriefing?) {
    guard saved != nil, layoutAccount != nil, !NativeAlerts.shared.asked else { return }
    DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) { [weak self] in
      guard let self, UIApplication.shared.applicationState == .active, !self.model.expanded,
        self.topController()?.presentedViewController == nil else { return }
      let onGame = self.webView?.url.map { NativeLoadView.isGamePage($0) && !self.onInboxPage } ?? false
      NativeAlerts.shared.askOnce(from: self.topController(), signedIn: self.layoutAccount != nil,
        statusLoaded: true, onGamePage: onGame)
    }
  }

  /// A look just after the turn clock runs out, so the new countdown shows
  /// without waiting for the next poll.
  private func scheduleTurnRefresh() {
    turnRefresh?.cancel()
    guard let next = model.status?.nextTurn else { return }
    let wait = next.timeIntervalSinceNow + 4
    guard wait > 0, wait < 6 * 3600 else { return }
    let work = DispatchWorkItem { [weak self] in self?.refreshStatus(maxAge: 3) }
    turnRefresh = work
    DispatchQueue.main.asyncAfter(deadline: .now() + wait, execute: work)
  }

  /// Unread count from the same snapshot the briefing and widgets use, shown
  /// on More when off game pages. On game pages the top web bar bell already
  /// displays the unread badge.
  private func refreshBadge(_ snapshot: SavedBriefing? = BriefingStore.read()) {
    let unread = Int(snapshot?.data.inbox?.unread ?? 0)
    let fresh = (snapshot?.updatedAt ?? .distantPast) > inboxVisitedAt
    let onGame = Self.isGamePageURL(webView?.url)
    let liveUnread = unread > 0 && fresh && !onInboxPage ? unread : 0
    if model.topBarUnread != liveUnread { model.topBarUnread = liveUnread }
    let value = onGame ? 0 : liveUnread
    if model.badge != value { model.badge = value }
  }

  // MARK: Layout

  /// The cache key for the dock on show: session, language, country.
  private func layoutKey() -> String? {
    layoutAccount.map { DockLayoutCache.key(account: $0, locale: layoutLocale, country: layoutCountry) }
  }

  /// Show the cached tabs for the current key. `strict` also drops to the app
  /// tabs when there is nothing cached; otherwise the dock keeps what it has
  /// until fresh tabs arrive. Signed out or on the sandbox: app tabs.
  private func reapplyLayout(strict: Bool) {
    guard layoutAccount != nil, !onSandbox else {
      model.setLayout(nil)
      return
    }
    if let cached = DockLayoutCache.load(key: layoutKey()) {
      model.setLayout(cached)
    } else if strict {
      model.setLayout(nil)
    }
  }

  /// The signed-in session decides the account: a different one (or none)
  /// swaps the dock to that account's cached tabs, or to the app tabs, at
  /// once, and a fresh copy is asked for behind it. The old account's cache
  /// goes with its session.
  private func syncAccount() {
    let next = BriefingStore.sessionFingerprint()
    guard next != layoutAccount else { return }
    forgetSearch()
    if let old = layoutAccount { DockLayoutCache.clear(account: old) }
    if next == nil || layoutAccount != nil { LastGameStore.clear() }
    layoutAccount = next
    model.signedIn = next != nil
    layoutFetchedAt.removeAll()
    if next == nil || localeKnown { reapplyLayout(strict: true) }
    if next != nil { refreshLayout(maxAge: 0) }
  }

  /// Reads the game's `ahd-locale` cookie from the webview. The game picks its
  /// language from that cookie alone; a change swaps to that language's cached
  /// tabs and asks for fresh ones.
  private func refreshLocale(then run: (() -> Void)? = nil) {
    guard let store = webView?.configuration.websiteDataStore.httpCookieStore else {
      run?()
      return
    }
    store.getAllCookies { [weak self] cookies in
      DispatchQueue.main.async {
        guard let self else { return }
        let value = cookies.first { $0.name == "ahd-locale" && $0.domain.hasSuffix("ahousedividedgame.com") }?.value
        let locale = DockLocale.valid(value)
        let first = !self.localeKnown
        let changed = first || locale != self.layoutLocale
        self.localeKnown = true
        self.layoutLocale = locale
        self.model.menuLocale = locale ?? "en"
        if changed && self.layoutAccount != nil {
          self.reapplyLayout(strict: first)
          self.refreshLayout(maxAge: 0)
        }
        run?()
      }
    }
  }

  /// Never blocks the UI. A failure keeps whatever the dock already has.
  private func refreshLayout(maxAge: TimeInterval) {
    guard preview == nil, !onSandbox, layoutAccount != nil else { return }
    guard localeKnown else {
      refreshLocale { [weak self] in self?.refreshLayout(maxAge: maxAge) }
      return
    }
    guard layoutInFlight == nil, let key = layoutKey(), let account = layoutAccount,
      Date().timeIntervalSince(layoutFetchedAt[key] ?? .distantPast) >= maxAge,
      let cookie = BriefingStore.session(), !cookie.isEmpty else { return }
    layoutInFlight = key
    layoutFetchedAt[key] = Date()
    DockLayoutClient.fetch(cookie: cookie, locale: layoutLocale, country: layoutCountry) { [weak self] outcome in
      guard let self else { return }
      self.layoutInFlight = nil
      defer {
        if self.refreshAlertsAfterLayout {
          self.refreshAlertsAfterLayout = false
          self.refreshLayout(maxAge: 0)
        }
      }
      // The session may have changed while the request was out: adopt it.
      guard BriefingStore.sessionFingerprint() == account else {
        self.syncAccount()
        return
      }
      // So may the language, the country or the world: ask again for what is on show now.
      guard self.layoutKey() == key, !self.onSandbox else {
        self.refreshLayout(maxAge: 0)
        return
      }
      switch outcome {
      case .layout(let layout, let bytes):
        DockLayoutCache.save(bytes, key: key)
        self.model.setLayout(layout)
      case .signedOut:
        DockLayoutCache.clear(account: account)
        self.model.setLayout(nil)
      case .unavailable:
        break
      }
    }
  }

  private func applyPreview(_ state: String) {
    if state == "loading" {
      select("game")
      loadView.showLoadingPreview()
      return
    }
    if state == "offline" {
      loadView.showPreview()
      model.setLayout(DockFixture.layout)
      select("game")
      model.onStripPage = false
      return
    }
    let signedOut = ["signedout", "briefing", "settings", "guestmore"].contains(state)
    model.setLayout(signedOut ? nil : DockFixture.layout)
    model.signedIn = !signedOut
    // The strip lives on game pages, so the strip states show a stand-in game
    // page, not the launcher the app opened on.
    if !signedOut, let webView {
      var page = NativeDockPreview.standInPage
      if ProcessInfo.processInfo.arguments.contains("-AHDLightGame"),
         let light = DockPalette("theme-v1:Lf8fafcffffffe2e8f00f172a4755695b4bdbffffff5b4bdb15803db91c1c") {
        applyPalette(light)
        page += "<style>body,h1{background:#f8fafc;color:#0f172a}span{color:#475569}.row{border-color:#e2e8f0}</style>"
      }
      webView.loadHTMLString(page, baseURL: URL(string: Self.site))
    }
    if state == "briefing" || state == "settings", let url = URL(string: Self.launcher + "?screen=" + state) {
      webView?.load(URLRequest(url: url))
    }
    select(state == "briefing" ? "briefing" : signedOut ? "game" : "state")
    model.onStripPage = !signedOut
    model.status = signedOut ? nil : DockStatus.sample()
    model.badge = signedOut ? 0 : 3
    if state == "alerts" {
      DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { [weak self] in
        NativeAlerts.shared.present(.ask, from: self?.topController(), preview: true)
      }
    }
    if state == "reminder" {
      DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { [weak self] in
        NativeAlerts.shared.present(.on, from: self?.topController(), preview: true)
      }
    }
    let panel: DockPanel? = state == "expanded" ? .status : state == "sheet" ? .sheet("state") : (state == "more" || state == "guestmore") ? .sheet("more") : nil
    if let panel {
      DispatchQueue.main.asyncAfter(deadline: .now() + 1) { [weak self] in self?.model.open(panel, animated: false) }
    }
  }

  deinit {
    timers.forEach { $0.invalidate() }
    observers.forEach { NotificationCenter.default.removeObserver($0) }
  }
}

/// Receives main-frame dock events from the launcher and game.
private final class DockMessageHandler: NSObject, WKScriptMessageHandler {
  static let name = "ahdDock"
  weak var controller: NativeNavController?

  func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
    guard message.name == Self.name, message.frameInfo.isMainFrame, let body = message.body as? String,
      let url = message.frameInfo.request.url else { return }
    if body == "launcher-moved", url.scheme == "tauri", url.host == "localhost" {
      controller?.launcherMoved()
    } else if body.hasPrefix("auto-hide:") {
      let allowed = (url.scheme == "tauri" && url.host == "localhost") ||
        (url.scheme == "https" && (url.port == nil || url.port == 443) && url.host.map { NativeNavController.gameHosts.contains($0) } == true)
      let parts = body.split(separator: ":")
      if allowed, parts.count >= 3 {
        controller?.autoHideChanged(enabled: parts[1] == "1", seconds: Double(parts[2]) ?? 4)
      }
    } else if body.hasPrefix("settings-v2:") {
      let allowed = (url.scheme == "tauri" && url.host == "localhost") ||
        (url.scheme == "https" && (url.port == nil || url.port == 443) && url.host.map { NativeNavController.gameHosts.contains($0) } == true)
      if allowed {
        controller?.applySettingsV2(String(body.dropFirst("settings-v2:".count)))
      }
    } else if body.hasPrefix("client-flags:") {
      let allowed = (url.scheme == "tauri" && url.host == "localhost")
      if allowed {
        controller?.applyClientFlags(String(body.dropFirst("client-flags:".count)))
      }
    } else if body == "scroll-activity", let host = url.host, NativeNavController.gameHosts.contains(host) {
      controller?.scrollActivity()
    } else if url.scheme == "https", url.port == nil || url.port == 443,
              let host = url.host, NativeNavController.gameHosts.contains(host),
              let palette = DockPalette(body) {
      controller?.receivePalette(palette, from: host)
    } else if body == "page-alerts-changed", let host = url.host, NativeNavController.gameHosts.contains(host) {
      controller?.pageAlertsChanged()
    } else if body == "modal-open" || body == "modal-closed" {
      let allowed = (url.scheme == "tauri" && url.host == "localhost") ||
        (url.scheme == "https" && (url.port == nil || url.port == 443) && url.host.map { NativeNavController.gameHosts.contains($0) } == true)
      if allowed { controller?.setModalOpen(body == "modal-open") }
    } else if body == "turn-complete", let host = url.host, NativeNavController.gameHosts.contains(host) {
      controller?.turnCompleted()
    } else if body.hasPrefix("page-title:"), let host = url.host, NativeNavController.gameHosts.contains(host) {
      controller?.pageTitleChanged(String(body.dropFirst("page-title:".count)))
    } else if body.hasPrefix("turn-status:"), let host = url.host, NativeNavController.gameHosts.contains(host) {
      controller?.turnStatusChanged(String(body.dropFirst("turn-status:".count)))
    }
  }
}

/// Holds the webview and the dock, and answers hardware keyboard
/// shortcuts. Holding Cmd on iPad lists them.
final class NativeNavHost: UIView {
  weak var controller: NativeNavController?

  override var canBecomeFirstResponder: Bool { true }

  override var keyCommands: [UIKeyCommand]? {
    // Cmd+1 to Cmd+5 are the dock's tabs, whatever the game or the fallback made them.
    var commands = (controller?.tabTitles ?? []).prefix(9).enumerated().map { index, title in
      command(title, input: String(index + 1), action: #selector(openTab(_:)), tag: index)
    }
    commands.append(command("Ask", input: "k", action: #selector(openAsk)))
    commands.append(command("Reload Page", input: "r", action: #selector(reloadPage)))
    commands.append(command("Back", input: "[", action: #selector(goBack)))
    commands.append(command("Forward", input: "]", action: #selector(goForward)))
    // Esc closes the open panel; it is only offered while one is open.
    if controller?.panelIsOpen == true {
      let close = UIKeyCommand(title: "Close", action: #selector(closePanel), input: UIKeyCommand.inputEscape)
      close.wantsPriorityOverSystemBehavior = true
      commands.append(close)
    }
    return commands
  }

  private func command(_ title: String, input: String, action: Selector, tag: Int? = nil) -> UIKeyCommand {
    let command = UIKeyCommand(title: title, action: action, input: input, modifierFlags: .command, propertyList: tag)
    command.wantsPriorityOverSystemBehavior = true
    return command
  }

  @objc private func openTab(_ sender: UIKeyCommand) {
    guard let index = sender.propertyList as? Int else { return }
    controller?.openTab(at: index)
  }

  @objc private func openAsk() { controller?.perform(.ask) }
  @objc private func reloadPage() { controller?.reload() }
  @objc private func goBack() { controller?.goBack() }
  @objc private func goForward() { controller?.goForward() }
  @objc private func closePanel() { controller?.closePanel() }

  override func safeAreaInsetsDidChange() {
    super.safeAreaInsetsDidChange()
    controller?.homeInsetChanged()
  }

  override func didMoveToWindow() {
    super.didMoveToWindow()
    controller?.homeInsetChanged()
    // With nothing focused yet, shortcuts still need a responder to start from.
    if window != nil { DispatchQueue.main.async { [weak self] in _ = self?.becomeFirstResponder() } }
  }
}

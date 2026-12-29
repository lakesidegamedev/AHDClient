import Combine
import SwiftUI
import UIKit
import WebKit

// What the dock shows and how a tap is understood. The tab row comes from the
// game (DockLayout) when there is one and from the app's own four tabs when
// there is not; either way the views see the same DockTab values.

/// A recently visited game page shown for 1-tap jump inside inline search.
struct DockRecentPage: Equatable, Identifiable {
  var id: String { path }
  let title: String
  let path: String
}

/// What the grown panel shows: the full status, one tab's sheet, or inline glass search.
enum DockPanel: Equatable {
  case status
  case sheet(String)
  case search

  var key: String {
    switch self {
    case .status: return "status"
    case .sheet(let name): return "sheet:" + name
    case .search: return "search"
    }
  }
}

extension DockTabs {
  /// The selected tab for a webview address, or nil to leave it alone.
  static func selection(for url: URL?, tabs: [DockTab], usingGameTabs: Bool, signedIn: Bool) -> String? {
    guard let url, let host = url.host else { return nil }
    if url.scheme == "tauri" && host == "localhost" {
      // The launcher marks its Briefing screen with #briefing (App.tsx).
      let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
      let briefing = url.fragment == "briefing" || query.contains { $0.name == "screen" && $0.value == "briefing" }
      if briefing, tabs.contains(where: { $0.id == "briefing" }) { return "briefing" }
      return signedIn ? "more" : "game"
    }
    guard url.scheme == "https", NativeNavController.gameHosts.contains(host) else { return nil }
    return usingGameTabs ? tab(forPath: path(url), in: tabs) : "game"
  }
}

// MARK: - Model

/// High-frequency spring progress, kept separate from DockModel so 60/120Hz
/// animation frames only re-evaluate motion-dependent views (scrim, panel
/// height, chevron) instead of the entire tab bar and hidden measuring sheets.
final class DockMotion: ObservableObject {
  @Published var progress: CGFloat = 0
}

final class DockModel: ObservableObject {
  @Published var palette = DockPalette.standard
  /// "game" follows the page's own theme, "dark" and "light" pin the bars.
  var themeMode = UserDefaults.standard.string(forKey: "ahdThemeMode") ?? "game"
  /// Which status strip figures show: funds, actions, cash. Never empty.
  @Published var pinnedMetrics: Set<String> = {
    Set(UserDefaults.standard.stringArray(forKey: "ahdPinnedMetrics") ?? ["funds", "actions", "cash"])
  }()
  @Published var surfaceStyle: DockSurfaceStyle = {
    DockSurfaceStyle(rawValue: UserDefaults.standard.string(forKey: "ahdSurfaceStyle") ?? "") ?? .solid
  }()
  @Published var density: DockDensity = {
    DockDensity(rawValue: UserDefaults.standard.string(forKey: "ahdDensity") ?? "") ?? .comfortable
  }()
  @Published var seasonalEffects: Bool = {
    UserDefaults.standard.object(forKey: "ahdSeasonalEffects") as? Bool ?? true
  }()
  @Published var showTabLabels: Bool = {
    UserDefaults.standard.object(forKey: "ahdShowTabLabels") as? Bool ?? true
  }()
  @Published var showStatusStrip: Bool = {
    UserDefaults.standard.object(forKey: "ahdShowStatusStrip") as? Bool ?? true
  }() { didSet { stripMayHaveChanged() } }
  @Published var topBarClockStyle: DockClockStyle = {
    DockClockStyle(rawValue: UserDefaults.standard.string(forKey: "ahdTopBarClockStyle") ?? "") ?? .chip
  }()
  @Published var topBarShowDate: Bool = {
    UserDefaults.standard.object(forKey: "ahdTopBarShowDate") as? Bool ?? true
  }()
  @Published var topBarShowCharacter: Bool = {
    UserDefaults.standard.object(forKey: "ahdTopBarShowCharacter") as? Bool ?? true
  }()
  @Published var topBarShowSearch: Bool = {
    UserDefaults.standard.object(forKey: "ahdTopBarShowSearch") as? Bool ?? true
  }()
  @Published var worldEnabled: Bool = {
    UserDefaults.standard.object(forKey: "ahdWorldEnabled") as? Bool ?? true
  }() { didSet { applyCustomTabs() } }
  @Published var onWorldDivided = false
  @Published var reduceTransparency = UIAccessibility.isReduceTransparencyEnabled
  @Published var sceneActive = true
  @Published var menuLocale = "en"
  var menuGerman: Bool { menuLocale == "de" }
  @Published private(set) var layout: DockLayout?
  @Published var tabs: [DockTab] = DockTabs.fallback
  @Published var signedIn = false
  @Published var customizing = false
  @Published var showsTopBar = false
  @Published var pageTitle = "A House Divided"
  @Published var gameDateLabel: String?
  @Published var seasonActive = false
  @Published var turnProcessing = false
  @Published var turnEstimateMs: Double?
  @Published var processingStartedAt: Date?
  @Published var processingProgress: Double?
  @Published var processingPhaseLabel: String?
  @Published var topBarUnread = 0
  @Published var canGoBack = false
  @Published var canGoForward = false
  var onHistoryBack: () -> Void = {}
  var onHistoryForward: () -> Void = {}
  var onReloadPage: () -> Void = {}
  var onSharePage: () -> Void = {}
  var actionCapWarning: Bool {
    guard let actions = status?.actions, let cap = status?.actionCap, cap > 0 else { return false }
    return actions >= cap * 0.8
  }
  var customOrder: [String]? = UserDefaults.standard.stringArray(forKey: "ahdDockCustomOrderV1")
  /// Auto-hide keeps the page clear; bars return on scroll and leave after a delay.
  @Published var barsHidden = false
  @Published var autoHideBars = UserDefaults.standard.bool(forKey: "ahdDockAutoHideBars")
  var autoHideDelay: TimeInterval = {
    let stored = UserDefaults.standard.double(forKey: "ahdDockAutoHideDelaySeconds")
    return stored > 0 ? min(60, max(1, stored)) : 4
  }()
  var autoHidePageActive = false
  var autoHideWork: DispatchWorkItem?
  /// The tab the current page belongs to.
  @Published var selectedID: String?
  /// Unread inbox count; zero hides it. Shown on More.
  @Published var badge = 0
  @Published var status: DockStatus? { didSet { stripMayHaveChanged() } }
  /// The page is a game page that carried the web status footer.
  @Published var onStripPage = false { didSet { stripMayHaveChanged() } }
  let motion = DockMotion()
  var progress: CGFloat { motion.progress }
  @Published private(set) var expanded = false
  /// The panel on show, kept while it closes so its content does not vanish.
  @Published private(set) var panel: DockPanel = .status
  @Published var reduceMotion = UIAccessibility.isReduceMotionEnabled
  /// Height kept clear at the bottom of the page for the floating dock.
  @Published private(set) var slotHeight: CGFloat = 96
  /// The soft keyboard is up: the dock steps aside, like Android, and the page
  /// gets the room, except when inline search is open inside the glass card.
  @Published private(set) var keyboardUp = false
  @Published private(set) var keyboardHeight: CGFloat = 0
  /// A web modal or dialog is open: hide the floating dock so modal buttons at
  /// the bottom of the screen stay visible and tappable.
  @Published private(set) var modalOpen = false
  var isSearchOpen: Bool { expanded && panel == .search }
  var isHidden: Bool { (keyboardUp && !isSearchOpen) || modalOpen }
  /// Inline search configuration, populated when search opens.
  @Published var searchOrigin: URL?
  weak var searchCookieStore: WKHTTPCookieStore?
  @Published var searchInitialQuery = ""
  @Published var searchSessionID = 0
  @Published var recentPages: [DockRecentPage] = []
  var onSearchRemember: (String) -> Void = { _ in }
  var onSearchAllResults: (String) -> Void = { _ in }
  /// Space under the dock surface: the window's home indicator inset only.
  /// It never follows the keyboard.
  @Published private(set) var bottomPad: CGFloat = 8
  /// Natural height of each panel's content, and the most the panel may grow.
  @Published private(set) var natural: [String: CGFloat] = [:]
  private(set) var capHeight: CGFloat = 400

  var baseHeight: CGFloat = 0 { didSet { updateSlot() } }
  var onSearch: () -> Void = {}
  var onTab: (DockTab) -> Void = { _ in }
  var onOpenPath: (String) -> Void = { _ in }
  var onSwitchCharacter: (String) -> Void = { _ in }
  var onOpenExternal: (URL) -> Void = { _ in }
  var onApp: (DockApp) -> Void = { _ in }
  let spring = DockSpring()

  init() {
    spring.onChange = { [weak self] value in self?.motion.progress = value }
  }

  /// Only on a game page, never on the launcher or the Briefing, and only for
  /// a signed-in player with a character when enabled in Settings.
  var showsStrip: Bool { showStatusStrip && onStripPage && selectedID != "briefing" && status?.showable == true }
  var usingGameTabs: Bool { layout != nil }
  var profiles: DockProfiles? { layout?.profiles }

  /// The tab to light up: the one whose sheet is open, else the page's.
  var displayedID: String? {
    if expanded, case .sheet(let key) = panel, let tab = tabs.first(where: { $0.kind == .sheet(key) }) { return tab.id }
    return selectedID
  }

  func setLayout(_ value: DockLayout?) {
    guard value != layout else { return }
    layout = value
    applyCustomTabs()
    // A sheet that no longer exists must not stay open.
    if expanded, case .sheet(let key) = panel, !tabs.contains(where: { $0.kind == .sheet(key) }) { close(animated: false) }
  }

  func sheet(_ key: String) -> DockSheet? { layout?.sheets[key] }

  // MARK: Slot and measuring

  private func updateSlot() {
    guard baseHeight > 0 else { return }
    let height = keyboardUp ? 0 : baseHeight + bottomPad + DockStyle.pageGap
    if abs(height - slotHeight) > 0.5 { slotHeight = height }
  }

  /// The window's bottom safe area (home indicator), the only thing the pad follows.
  func setHomeInset(_ inset: CGFloat) {
    let pad = max(inset - 8, 8)
    guard abs(pad - bottomPad) > 0.5 else { return }
    bottomPad = pad
    updateSlot()
  }

  func setKeyboardUp(_ up: Bool, height: CGFloat = 0) {
    let nextHeight = up ? max(0, height) : 0
    let changed = up != keyboardUp || abs(nextHeight - keyboardHeight) > 0.5
    guard changed else { return }
    if up && !isSearchOpen { close(animated: false) }
    keyboardUp = up
    keyboardHeight = nextHeight
    updateSlot()
  }

  func setModalOpen(_ open: Bool) {
    guard open != modalOpen else { return }
    if open { close(animated: false) }
    modalOpen = open
  }

  /// Effective visibility for native chrome (top bar hides for auto-hide or open web modals).
  var topBarHidden: Bool { barsHidden || modalOpen }

  /// What VoiceOver announces when a panel opens.
  func title(of panel: DockPanel) -> String {
    switch panel {
    case .status: return "Status"
    case .search: return "Search"
    case .sheet(let key):
      if let name = sheet(key)?.title, !name.isEmpty { return name }
      return tabs.first { $0.kind == .sheet(key) }?.label ?? "Menu"
    }
  }

  func measured(_ heights: [String: CGFloat]) {
    var next = natural
    var changed = false
    for (key, value) in heights where value > 1 {
      let existing = next[key] ?? 0
      if abs(existing - value) > 0.5 {
        next[key] = value
        changed = true
      }
    }
    if changed { natural = next }
  }

  func setCap(_ value: CGFloat) { capHeight = value }

  func extent(for panel: DockPanel) -> CGFloat { min(natural[panel.key] ?? 0, capHeight) }
  var currentExtent: CGFloat { extent(for: panel) }
  func scrolls(_ panel: DockPanel) -> Bool { (natural[panel.key] ?? 0) > capHeight + 0.5 }

  // MARK: Open and close

  private func stripMayHaveChanged() {
    if !showsStrip && panel == .status && (expanded || progress > 0) { close(animated: false) }
  }

  /// The strip's tap: open the status, or close whatever is open.
  func toggleStatus() {
    if expanded && panel == .status { close() } else { open(.status) }
  }

  func toggleSheet(_ key: String) {
    if expanded && panel == .sheet(key) { close() } else { open(.sheet(key)) }
  }

  func toggleSearch() {
    if expanded && panel == .search {
      close()
    } else {
      searchSessionID += 1
      open(.search)
    }
  }

  func open(_ target: DockPanel, velocity: CGFloat = 0, animated: Bool = true) {
    if (keyboardUp && target != .search) || (target == .status && !showsStrip) { return }
    if case .sheet(let key) = target, !tabs.contains(where: { $0.kind == .sheet(key) }) { return }
    if panel != target {
      // Swapping the content of a panel that is already open grows or
      // shrinks it to the new size instead of jumping.
      if animated && !reduceMotion && expanded {
        withAnimation(.spring(response: 0.38, dampingFraction: 0.82)) { panel = target }
      } else {
        panel = target
      }
    }
    expanded = true
    if animated && !reduceMotion {
      spring.run(to: 1, velocity: velocity)
    } else {
      spring.hold(at: 1)
    }
  }

  func close(velocity: CGFloat = 0, animated: Bool = true) {
    // Closing what is already closed (every tab tap does) starts no motion.
    if !expanded && progress < 0.001 && spring.value < 0.001 { return }
    expanded = false
    if animated && !reduceMotion {
      spring.run(to: 0, velocity: velocity)
    } else {
      spring.hold(at: 0)
    }
  }

  /// A drag released: settle open or closed with the finger's speed.
  func settle(open shouldOpen: Bool, velocity: CGFloat) {
    if shouldOpen { open(panel, velocity: velocity) } else { close(velocity: velocity) }
  }

  /// A drag began on a closed dock: it can only be pulling the status up.
  /// Called as a drag begins so haptics can be warmed up.
  var onDragBegan: (() -> Void)?

  func beginDrag() -> Bool {
    onDragBegan?()
    if expanded || progress > 0.001 { return true }
    guard showsStrip else { return false }
    panel = .status
    return true
  }

  func openPath(_ path: String) {
    close()
    onOpenPath(path)
  }

  func openLink(_ link: DockLink) {
    if link.external {
      close()
      if let url = DockExternal.url(link.href) { onOpenExternal(url) }
    } else {
      openPath(link.href)
    }
  }

  func openApp(_ app: DockApp) {
    close()
    onApp(app)
  }
}

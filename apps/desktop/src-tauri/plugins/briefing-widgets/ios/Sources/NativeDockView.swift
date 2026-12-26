import SwiftUI
import UIKit

// The dock's views: one rounded surface holding, from the bottom up, the tab
// row, the status strip and a panel that grows out of both. The panel is the
// full status or a tab's sheet; both share the surface so the dock reads as
// one thing that unfolds.

private struct DockBaseHeightKey: PreferenceKey {
  static var defaultValue: CGFloat = 0
  static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) { value = max(value, nextValue()) }
}

private struct DockPanelHeightKey: PreferenceKey {
  static var defaultValue: [String: CGFloat] = [:]
  static func reduce(value: inout [String: CGFloat], nextValue: () -> [String: CGFloat]) {
    value.merge(nextValue()) { _, new in new }
  }
}

struct DockView: View {
  private var palette: DockPalette { model.palette }
  @ObservedObject var model: DockModel
  @State private var dragStart: CGFloat?
  @Namespace private var pill
  /// An iPhone on its side: little height, plenty of width.
  @Environment(\.verticalSizeClass) private var verticalSizeClass
  private var compact: Bool { verticalSizeClass == .compact }

  private var motion: Animation {
    model.reduceMotion ? .easeInOut(duration: 0.15) : .spring(response: 0.38, dampingFraction: 0.78)
  }

  var body: some View {
    GeometryReader { geo in
      // The pad is the window's home-indicator inset, set by the host; when
      // inline search is open inside the glass card, lift above the keyboard.
      let pad = model.isSearchOpen && model.keyboardHeight > 0
        ? max(model.bottomPad, model.keyboardHeight + 8)
        : model.bottomPad
      let isSearch = model.panel == .search
      let available = max(0, geo.size.height - pad)
      // Search transforms the glass card to at most half-page (~46% height,
      // capped around 270pt) so 3-4 results scroll cleanly inside the card.
      let cap = isSearch
        ? min(max(180, available * 0.46), 270)
        : max(0, geo.size.height * 0.62)
      let extent = isSearch ? cap : min(model.natural[model.panel.key] ?? 0, cap)
      ZStack(alignment: .bottom) {
        DockScrimView(motion: model.motion, expanded: model.expanded, reduceMotion: model.reduceMotion) {
          model.close()
        }
        surface(extent: extent, scrollable: !isSearch && (model.natural[model.panel.key] ?? 0) > cap + 0.5)
          .frame(maxWidth: compact ? DockStyle.compactMaxWidth : DockStyle.maxWidth)
          .padding(.horizontal, 10)
          .padding(.bottom, pad)
          // With the keyboard or a web modal up the dock steps aside so modal
          // actions at the bottom of the screen stay visible and tappable.
          .opacity(model.isHidden || model.barsHidden ? 0 : 1)
          .allowsHitTesting(!model.isHidden && !model.barsHidden)
          .accessibilityHidden(model.isHidden || model.barsHidden)
          .offset(y: model.barsHidden ? 140 : 0)
          .animation(model.reduceMotion ? .easeInOut(duration: 0.15) : .easeOut(duration: 0.18), value: model.isHidden)
          .animation(model.reduceMotion ? .easeInOut(duration: 0.2) : .easeOut(duration: 0.25), value: model.barsHidden)
          .animation(model.reduceMotion ? .easeInOut(duration: 0.15) : .easeOut(duration: 0.22), value: pad)
      }
      .frame(width: geo.size.width, height: geo.size.height, alignment: .bottom)
      .onAppear { model.setCap(cap) }
      .onChange(of: cap) { model.setCap($0) }
    }
    .ignoresSafeArea()
    .environment(\.dockPalette, palette)
    .environment(\.colorScheme, palette.scheme)
    .onPreferenceChange(DockBaseHeightKey.self) { height in
      DispatchQueue.main.async { model.baseHeight = height }
    }
    .onPreferenceChange(DockPanelHeightKey.self) { heights in
      DispatchQueue.main.async { model.measured(heights) }
    }
    .sheet(isPresented: $model.customizing) {
      DockCustomizeView(model: model)
        .environment(\.dockPalette, palette)
        .environment(\.colorScheme, palette.scheme)
    }
  }

  // MARK: Surface

  private func surface(extent: CGFloat, scrollable: Bool) -> some View {
    VStack(spacing: 0) {
      DockPanelShell(
        motion: model.motion,
        expanded: model.expanded,
        reduceMotion: model.reduceMotion,
        extent: extent,
        onClose: { model.close() }
      ) {
        VStack(spacing: 0) {
          if !compact && model.expanded {
            Capsule()
              .fill(palette.text.opacity(0.25))
              .frame(width: 34, height: 4)
              .padding(.top, 6)
              .padding(.bottom, 2)
              .accessibilityHidden(true)
          }
          if scrollable {
            ScrollView(.vertical, showsIndicators: false) { panelContent(model.panel) }
          } else {
            panelContent(model.panel).simultaneousGesture(dragGesture)
          }
        }
      }
      Group {
        if compact {
          // One row: the status beside icon-only tabs.
          HStack(spacing: 0) {
            if model.showsStrip { strip.frame(maxWidth: .infinity) }
            tabRow.frame(maxWidth: model.showsStrip ? 340 : .infinity)
          }
        } else {
          VStack(spacing: 0) {
            if model.showsStrip { strip }
            tabRow
          }
        }
      }
      .background(
        GeometryReader { proxy in Color.clear.preference(key: DockBaseHeightKey.self, value: proxy.size.height) }
      )
      .background(measuring, alignment: .top)
      .contentShape(Rectangle())
      .simultaneousGesture(dragGesture)
    }
    .modifier(DockSurfaceModifier(palette: palette))
  }

  // MARK: Drag

  /// Drag the dock up to open the status, drag an open panel down to close it.
  /// It rides on the strip, the tab row and any panel short enough not to
  /// scroll, so a long sheet keeps its own scrolling.
  private var dragGesture: some Gesture {
    DragGesture(minimumDistance: 6, coordinateSpace: .global)
      .onChanged { value in
        if dragStart == nil {
          guard model.beginDrag() else { return }
          dragStart = model.spring.value
        }
        let extent = model.currentExtent
        guard extent > 1 else { return }
        let start = dragStart ?? 0
        model.spring.hold(at: min(max(start - value.translation.height / extent, 0), 1))
      }
      .onEnded { value in
        guard let start = dragStart else { return }
        dragStart = nil
        let extent = model.currentExtent
        guard extent > 1 else { model.close(); return }
        // Where the flick would come to rest, and how fast it was going.
        let rest = value.predictedEndTranslation.height
        let projected = start - rest / extent
        let velocity = -(rest - value.translation.height) / extent / 0.5
        model.settle(open: projected > 0.5, velocity: velocity)
      }
  }

  // MARK: Panel

  /// Invisible copies at natural height, one per panel, so each knows how far
  /// to grow before it is ever shown.
  private var measuring: some View {
    ZStack(alignment: .top) {
      ForEach(measuredPanels, id: \.key) { panel in
        panelContent(panel)
          .fixedSize(horizontal: false, vertical: true)
          .background(
            GeometryReader { proxy in
              Color.clear.preference(key: DockPanelHeightKey.self, value: [panel.key: proxy.size.height])
            }
          )
          .opacity(0)
          .allowsHitTesting(false)
          .accessibilityHidden(true)
      }
    }
  }

  private var measuredPanels: [DockPanel] {
    var list = [DockPanel]()
    if model.showsStrip { list.append(.status) }
    for tab in model.tabs {
      if case .sheet(let key) = tab.kind { list.append(.sheet(key)) }
    }
    return list
  }

  @ViewBuilder private func panelContent(_ panel: DockPanel) -> some View {
    switch panel {
    case .status: statusContent
    case .sheet(let key): DockSheetContent(model: model, key: key)
    case .search:
      if let origin = model.searchOrigin, let cookieStore = model.searchCookieStore {
        DockSearchView(
          origin: origin,
          cookieStore: cookieStore,
          initialQuery: model.searchInitialQuery,
          recentPages: model.recentPages,
          active: model.isSearchOpen,
          remember: model.onSearchRemember,
          open: { path in model.openPath(path) },
          allResults: model.onSearchAllResults,
          onClose: { model.close() }
        )
        .id(model.searchSessionID)
      }
    }
  }

  private var statusContent: some View {
    VStack(spacing: 0) {
      if model.showsTopBar {
        quickNavStrip
          .padding(.horizontal, 14)
          .padding(.top, 8)
          .padding(.bottom, 6)
      }
      if model.turnProcessing {
        turnProgressBanner
          .padding(.horizontal, 14)
          .padding(.bottom, 8)
      } else if model.actionCapWarning, let actions = model.status?.actions, let cap = model.status?.actionCap {
        Button { model.openPath("/actions") } label: {
          HStack(spacing: 8) {
            Image(systemName: "bolt.fill")
              .font(.system(size: 12, weight: .bold))
              .foregroundColor(Color.orange)
            Text("Actions nearly full (\(Int(actions))/\(Int(cap)))")
              .font(.caption.weight(.semibold))
              .foregroundColor(palette.text)
            Spacer()
            Text("Spend")
              .font(.caption2.weight(.bold))
              .foregroundColor(Color.orange)
          }
          .padding(.horizontal, 12)
          .padding(.vertical, 8)
          .background(RoundedRectangle(cornerRadius: 12, style: .continuous).fill(Color.orange.opacity(0.14)))
          .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).stroke(Color.orange.opacity(0.35), lineWidth: 0.8))
        }
        .buttonStyle(DockPressStyle(scale: 0.98))
        .padding(.horizontal, 14)
        .padding(.bottom, 8)
      }
      if let status = model.status {
        let list = DockStatusRows.build(status)
        ForEach(list) { row in
          DockRowView(row: row, reduce: model.reduceMotion) { path in model.openPath(path) }
          if row.id != list.last?.id {
            Rectangle().fill(palette.hairline).frame(height: 1).padding(.leading, 56)
          }
        }
      }
    }
    .padding(.top, 4)
    .padding(.bottom, 2)
  }

  private var quickNavStrip: some View {
    HStack(spacing: 8) {
      quickNavButton("chevron.left", label: "Back", enabled: model.canGoBack) {
        model.onHistoryBack()
      }
      quickNavButton("chevron.right", label: "Forward", enabled: model.canGoForward) {
        model.onHistoryForward()
      }
      quickNavButton("arrow.clockwise", label: "Reload", enabled: true) {
        model.close()
        model.onReloadPage()
      }
      quickNavButton("square.and.arrow.up", label: "Share", enabled: true) {
        model.close()
        model.onSharePage()
      }
    }
  }

  private func quickNavButton(_ symbol: String, label: String, enabled: Bool, action: @escaping () -> Void) -> some View {
    Button(action: action) {
      HStack(spacing: 4) {
        Image(systemName: symbol)
          .font(.system(size: 12, weight: .semibold))
        Text(label)
          .font(.caption2.weight(.semibold))
          .lineLimit(1)
      }
      .foregroundColor(enabled ? palette.text : palette.muted.opacity(0.5))
      .frame(maxWidth: .infinity, minHeight: 34)
      .background(RoundedRectangle(cornerRadius: 10, style: .continuous).fill(palette.base.opacity(0.55)))
      .overlay(RoundedRectangle(cornerRadius: 10, style: .continuous).stroke(palette.hairline, lineWidth: 0.7))
    }
    .buttonStyle(DockPressStyle(scale: 0.96))
    .disabled(!enabled)
    .accessibilityLabel(label)
  }

  private var turnProgressBanner: some View {
    TimelineView(.periodic(from: Date(), by: 1)) { context in
      let total = max(1, (model.turnEstimateMs ?? 30_000) / 1000)
      let started = model.processingStartedAt ?? context.date
      let elapsed = max(0, context.date.timeIntervalSince(started))
      let remaining = max(0, total - elapsed)
      let fraction = min(1, max(0.05, elapsed / total))
      VStack(alignment: .leading, spacing: 6) {
        HStack {
          Text(model.processingPhaseLabel ?? "Processing turn…")
            .font(.caption.weight(.semibold))
            .foregroundColor(palette.text)
            .lineLimit(1)
          Spacer()
          Text(remaining <= 0.05 ? "Finishing" : "\(Int(ceil(remaining)))s left")
            .font(.caption2.weight(.semibold).monospacedDigit())
            .foregroundColor(palette.selection)
        }
        GeometryReader { bar in
          ZStack(alignment: .leading) {
            Capsule().fill(palette.muted.opacity(0.2))
            Capsule().fill(palette.accent).frame(width: bar.size.width * CGFloat(fraction))
          }
        }
        .frame(height: 5)
      }
      .padding(10)
      .background(RoundedRectangle(cornerRadius: 12, style: .continuous).fill(palette.accent.opacity(0.1)))
      .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).stroke(palette.accent.opacity(0.28), lineWidth: 0.8))
    }
  }

  // MARK: Strip

  private var strip: some View {
    let rowHeight: CGFloat = compact ? 28 : 36
    return VStack(spacing: 0) {
      Button { model.toggleStatus() } label: {
        VStack(spacing: 0) {
          if !compact && !model.expanded { Capsule().fill(palette.text.opacity(0.25)).frame(width: 34, height: 4).padding(.top, 6) }
          DockStripContent(
            status: model.status ?? DockStatus(),
            motion: model.motion,
            active: model.expanded && model.panel == .status,
            reduce: model.reduceMotion
          )
          .padding(.horizontal, 16)
          .frame(minHeight: rowHeight)
        }
        .frame(maxWidth: .infinity, minHeight: 44)
        .contentShape(Rectangle())
      }
      .buttonStyle(DockPressStyle(scale: 0.99))
      .accessibilityIdentifier("ahdclient-dock-status")
      .accessibilityLabel(Text(stripLabel()))
      .accessibilityValue(Text(model.expanded && model.panel == .status ? "Expanded" : "Collapsed"))
      .accessibilityHint(Text(model.expanded && model.panel == .status ? "Hides the full status" : "Shows the full status"))
      .accessibilityAddTraits(.updatesFrequently)
      if !compact { Rectangle().fill(palette.hairline).frame(height: 1) }
    }
    .overlay(alignment: .trailing) { if compact { Rectangle().fill(palette.hairline).frame(width: 1) } }
  }

  private func stripLabel() -> String {
    guard let status = model.status else { return "Status" }
    var parts = ["Status"]
    if let next = status.nextTurn { parts.append("Next turn " + DockFormat.spokenCountdown(to: next, now: Date())) }
    if let funds = status.funds { parts.append("Funds " + DockFormat.spoken(funds)) }
    if let actions = status.actions {
      parts.append(String(Int(actions)) + (status.actionCap.map { " of " + String(Int($0)) } ?? "") + " actions")
    }
    return parts.joined(separator: ". ")
  }

  // MARK: Tabs

  private var tabRow: some View {
    HStack(spacing: 0) {
      ForEach(model.tabs) { tab in
        DockTabButton(tab: tab, selected: model.displayedID == tab.id,
          open: model.expanded && model.displayedID == tab.id,
          badge: tab.id == "more" ? max(model.badge, tab.badge) : tab.badge,
          attentionDot: tab.id == "actions" && model.actionCapWarning,
          reduce: model.reduceMotion, compact: compact, namespace: pill) { model.onTab(tab) }
      }
      if !model.showsTopBar {
        Button {
          model.onSearch()
        } label: {
          Image(systemName: "magnifyingglass")
            .font(.system(size: 19, weight: .semibold))
            .foregroundColor(model.isSearchOpen ? palette.selection : palette.text)
            .frame(width: 44, height: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(DockPressStyle(scale: 0.94))
        .accessibilityLabel("Search")
        .accessibilityIdentifier("ahdclient-dock-search")
      }
    }
    .padding(.horizontal, 4)
    .padding(.top, compact ? 0 : 2)
    .padding(.bottom, compact ? 0 : 4)
    // Like the system tab bar, the row stops growing past the largest
    // standard text size; the strip and the sheets keep scaling.
    .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    .animation(motion, value: model.displayedID)
  }
}

// MARK: - Surface and motion shells

/// Single glass layer on iOS 26+ (avoiding duplicate borders, top-gradient
/// pills, or stacked shadows on top of Liquid Glass), with a translucent
/// material fallback on older iOS releases.
private struct DockSurfaceModifier: ViewModifier {
  let palette: DockPalette

  func body(content: Content) -> some View {
    let shape = RoundedRectangle(cornerRadius: DockStyle.radius, style: .continuous)
    if #available(iOS 26.0, *) {
      content
        .clipShape(shape)
        .glassEffect(.regular, in: shape)
    } else {
      content
        .background(
          shape
            .fill(palette.base.opacity(0.55))
            .background(.ultraThinMaterial, in: shape)
        )
        .clipShape(shape)
        .overlay(shape.stroke(palette.hairline, lineWidth: 1))
        .shadow(color: Color.black.opacity(0.35), radius: 16, x: 0, y: 6)
    }
  }
}

private struct DockScrimView: View {
  @ObservedObject var motion: DockMotion
  let expanded: Bool
  let reduceMotion: Bool
  let onClose: () -> Void

  var body: some View {
    let progress = min(max(motion.progress, 0), 1.03)
    let level = reduceMotion ? (expanded ? 0.42 : 0) : 0.42 * Double(min(progress, 1))
    Color.black.opacity(level)
      .animation(reduceMotion ? Animation.easeInOut(duration: 0.2) : nil, value: expanded)
      .contentShape(Rectangle())
      .onTapGesture(perform: onClose)
      .gesture(
        DragGesture(minimumDistance: 10).onEnded { value in
          if value.translation.height > 20 { onClose() }
        }
      )
      .allowsHitTesting(progress > 0.001 || expanded)
      .accessibilityLabel(Text("Close"))
      .accessibilityAddTraits(.isButton)
      .accessibilityHidden(!expanded)
      .ignoresSafeArea()
  }
}

private struct DockPanelShell<Content: View>: View {
  @ObservedObject var motion: DockMotion
  let expanded: Bool
  let reduceMotion: Bool
  let extent: CGFloat
  let onClose: () -> Void
  @ViewBuilder let content: () -> Content

  var body: some View {
    let progress = min(max(motion.progress, 0), 1.03)
    content()
      .opacity(reduceMotion ? (expanded ? 1 : 0) : Double(min(1, progress * 1.6)))
      .animation(reduceMotion ? Animation.easeInOut(duration: 0.2) : nil, value: expanded)
      .frame(height: reduceMotion ? (expanded ? extent : 0) : extent * progress, alignment: .top)
      .clipped()
      .accessibilityHidden(!expanded)
      .accessibilityAction(.escape, onClose)
  }
}

// MARK: - Sheets

/// Keep the game's sections and add phone actions only on More.
struct DockSheetContent: View {
  @Environment(\.dockPalette) private var palette
  @ObservedObject var model: DockModel
  let key: String

  private var sheet: DockSheet? { model.sheet(key) }
  private var isMore: Bool { key == "more" }

  private var title: String { model.title(of: .sheet(key)) }

  private static let topBarLinkIDs: Set<String> = ["notifications", "profile", "portfolio", "wallet", "settings"]

  private var sections: [DockSection] {
    guard let sheet else { return [] }
    return sheet.sections.compactMap { section in
      let links = section.links.filter { link in
        if isMore && model.signedIn && Self.topBarLinkIDs.contains(link.id) { return false }
        let lower = link.href.lowercased()
        if link.id == "patreon" || lower.contains("patreon.com") || lower.contains("lakesidegames.net/supporters") {
          return false
        }
        return true
      }
      return links.isEmpty ? nil : DockSection(id: section.id, title: section.title, links: links)
    }
  }

  private func appRow(_ app: DockApp, _ icon: DockIcon, _ label: String, count: Int = 0) -> some View {
    DockSheetRow(label: label, icon: icon, count: count, external: false) { model.openApp(app) }
  }

  private func localizedAppLabel(_ key: String) -> String {
    switch (model.menuLocale, key) {
    case ("es", "briefing"): return "Informe"
    case ("pt", "briefing"): return "Resumo"
    case ("it", "briefing"): return "Briefing"
    case (_, "briefing"): return "Briefing"
    case ("es", "ask"): return "Preguntar"
    case ("fr", "ask"): return "Demander"
    case ("pt", "ask"): return "Perguntar"
    case ("it", "ask"): return "Chiedi"
    case (_, "ask"): return "Ask"
    case ("de", "alerts"): return "Handy-Benachrichtigungen"
    case ("es", "alerts"): return "Alertas del teléfono"
    case ("fr", "alerts"): return "Alertes du téléphone"
    case ("pt", "alerts"): return "Alertas do telefone"
    case ("it", "alerts"): return "Avvisi del telefono"
    case (_, "alerts"): return "Phone alerts"
    case ("de", "customizeBars"): return "Untere Leiste anpassen"
    case ("es", "customizeBars"): return "Personalizar barra inferior"
    case ("fr", "customizeBars"): return "Personnaliser la barre inférieure"
    case ("pt", "customizeBars"): return "Personalizar barra inferior"
    case ("it", "customizeBars"): return "Personalizza barra inferiore"
    case (_, "customizeBars"): return "Customize bottom bar"
    case ("de", "appSettings"): return "App-Einstellungen"
    case ("es", "appSettings"): return "Ajustes de la app"
    case ("fr", "appSettings"): return "Paramètres de l'app"
    case ("pt", "appSettings"): return "Definições da app"
    case ("it", "appSettings"): return "Impostazioni dell'app"
    case (_, "appSettings"): return "App settings"
    case ("de", "settings"): return "Einstellungen"
    case ("es", "settings"): return "Ajustes"
    case ("fr", "settings"): return "Paramètres"
    case ("pt", "settings"): return "Definições"
    case ("it", "settings"): return "Impostazioni"
    case (_, "settings"): return "Settings"
    case ("de", "home"): return "Spielstartseite"
    case ("es", "home"): return "Inicio del juego"
    case ("fr", "home"): return "Accueil du jeu"
    case ("pt", "home"): return "Início do jogo"
    case ("it", "home"): return "Home del gioco"
    case ("de", "support"): return "Spiel unterstützen"
    case ("es", "support"): return "Apoyar el juego"
    case ("fr", "support"): return "Soutenir le jeu"
    case ("pt", "support"): return "Apoiar o jogo"
    case ("it", "support"): return "Sostieni il gioco"
    case (_, "support"): return "Support the game"
    case ("de", "share"): return "Seite teilen"
    case ("es", "share"): return "Compartir página"
    case ("fr", "share"): return "Partager la page"
    case ("pt", "share"): return "Partilhar página"
    case ("it", "share"): return "Condividi pagina"
    case (_, "share"): return "Share page"
    default: return "Game home"
    }
  }

  @ViewBuilder private var appSection: some View {
    let showBriefing = !model.tabs.contains { $0.id == "briefing" }
    let showAsk = !model.tabs.contains { $0.id == "ask" }
    if model.usingGameTabs { sectionHeader("App") }
    if showBriefing { appRow(.briefing, DockAppIcons.briefing, localizedAppLabel("briefing")) }
    if showAsk { appRow(.ask, DockAppIcons.ask, localizedAppLabel("ask")) }
    if model.signedIn { appRow(.alerts, DockAppIcons.alerts, localizedAppLabel("alerts")) }
    appRow(.support, DockAppIcons.support, localizedAppLabel("support"))
    if model.showsTopBar { appRow(.share, DockAppIcons.share, localizedAppLabel("share")) }
    let label = model.usingGameTabs ? localizedAppLabel("appSettings") : localizedAppLabel("settings")
    appRow(.settings, DockAppIcons.settings, label)
    if model.usingGameTabs {
      DockSheetRow(label: localizedAppLabel("customizeBars"), icon: DockAppIcons.more, count: 0, external: false) {
        model.close()
        model.beginCustomization()
      }
    }
  }

  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      if !title.isEmpty {
        Text(title)
          .font(.headline)
          .foregroundColor(palette.text)
          .lineLimit(2)
          .truncationMode(.tail)
          .padding(.horizontal, 16)
          .padding(.top, 14)
          .padding(.bottom, 4)
          .frame(maxWidth: .infinity, alignment: .leading)
          .accessibilityAddTraits(.isHeader)
      }
      if isMore { appSection }
      ForEach(sections) { section in
        if let name = section.title, !name.isEmpty { sectionHeader(name) }
        ForEach(Array(section.links.enumerated()), id: \.element.id) { index, link in
          DockSheetRow(label: link.label, icon: link.icon, count: link.badge, external: link.external) { model.openLink(link) }
          if index < section.links.count - 1 { divider }
        }
      }
      if isMore && (model.signedIn || model.usingGameTabs) {
        divider
        appRow(.launcher, DockAppIcons.launcher, localizedAppLabel("home"))
      }
    }
    .padding(.bottom, 6)
  }

  private var divider: some View {
    Rectangle().fill(palette.hairline).frame(height: 1).padding(.leading, 16)
  }

  private func sectionHeader(_ name: String) -> some View {
    Text(name)
      .font(.footnote.weight(.semibold))
      .foregroundColor(palette.muted)
      .lineLimit(1)
      .truncationMode(.tail)
      .padding(.horizontal, 16)
      .padding(.top, 12)
      .padding(.bottom, 2)
      .frame(maxWidth: .infinity, alignment: .leading)
      .accessibilityAddTraits(.isHeader)
  }
}

struct DockSheetRow: View {
  @Environment(\.dockPalette) private var palette
  let label: String
  let icon: DockIcon?
  let count: Int
  let external: Bool
  let action: () -> Void
  @Environment(\.sizeCategory) private var sizeCategory

  var body: some View {
    Button(action: action) {
      HStack(spacing: 12) {
        // The icon column is always reserved, so labels line up whether or
        // not a row has an icon.
        Group {
          if let icon, icon.columns > 0 {
            DockPixelIcon(icon: icon, base: 20).foregroundColor(palette.muted)
          } else {
            Color.clear
          }
        }
        .frame(width: 28, height: 28)
        .accessibilityHidden(true)
        Text(label)
          .font(.body)
          .foregroundColor(palette.text)
          .lineLimit(sizeCategory.isAccessibilityCategory ? 4 : 2)
          .truncationMode(.tail)
          .fixedSize(horizontal: false, vertical: true)
        Spacer(minLength: 8)
        if count > 0 {
          Text(count > 99 ? "99+" : String(count))
            .font(.system(size: 12, weight: .bold))
            .foregroundColor(palette.badgeText)
            .padding(.horizontal, 6)
            .frame(minWidth: 20, minHeight: 20)
            .background(Capsule().fill(palette.accent))
            .accessibilityHidden(true)
        }
        Image(systemName: external ? "arrow.up.right" : "chevron.right")
          .font(.system(size: 11, weight: .bold))
          .foregroundColor(palette.muted.opacity(0.7))
          .accessibilityHidden(true)
      }
      .padding(.horizontal, 16)
      .padding(.vertical, 8)
      .frame(maxWidth: .infinity, minHeight: 48, alignment: .leading)
      .contentShape(Rectangle())
    }
    .buttonStyle(DockPressStyle(scale: 0.99))
    .hoverEffect(.highlight)
    .accessibilityElement(children: .ignore)
    .accessibilityLabel(Text(count > 0 ? "\(label), \(count) unread" : label))
    .accessibilityHint(Text(external ? "Opens outside the game" : "Opens the page"))
    .accessibilityAddTraits(.isButton)
  }
}

// MARK: - Pixel icons

/// The game's pixel icon, drawn as crisp square pixels in the current
/// foreground colour: whole device pixels per cell, no smoothing, no
/// fractional scaling. `emphasized` is the selected tab's small pop, one
/// device pixel more per cell, so it stays sharp too.
struct DockPixelIcon: View {
  let icon: DockIcon
  let base: CGFloat
  var emphasized = false
  /// 1 at the default text size, growing with Dynamic Type.
  @ScaledMetric(relativeTo: .caption2) private var factor: CGFloat = 1
  @Environment(\.displayScale) private var displayScale

  var body: some View {
    let side = min(base * factor, base * 1.25)
    // Room for the emphasized size; the drawing is centered in it.
    let box = side * 1.3
    Canvas { context, size in
      let columns = CGFloat(max(icon.columns, 1))
      let rows = CGFloat(max(icon.rows, 1))
      let screen = displayScale
      let fit = floor(min(side / columns, side / rows) * screen)
      let cell = max(fit + (emphasized ? 1 : 0), 1) / screen
      let x0 = ((size.width - cell * columns) / 2 * screen).rounded() / screen
      let y0 = ((size.height - cell * rows) / 2 * screen).rounded() / screen
      var path = Path()
      for (row, line) in icon.grid.enumerated() {
        for (column, character) in line.enumerated() where character == "1" {
          path.addRect(CGRect(x: x0 + CGFloat(column) * cell, y: y0 + CGFloat(row) * cell, width: cell, height: cell))
        }
      }
      context.fill(path, with: .foreground, style: FillStyle(antialiased: false))
    }
    .frame(width: box, height: box)
  }
}

// MARK: - Tab button

struct DockTabButton: View {
  @Environment(\.dockPalette) private var palette
  let tab: DockTab
  let selected: Bool
  let open: Bool
  let badge: Int
  var attentionDot = false
  let reduce: Bool
  var compact = false
  let namespace: Namespace.ID
  let action: () -> Void

  var body: some View {
    Button(action: action) {
      VStack(spacing: 3) {
        ZStack {
          if selected {
            if reduce {
              Capsule().fill(palette.selection.opacity(0.12)).transition(.opacity)
            } else {
              Capsule().fill(palette.selection.opacity(0.12)).matchedGeometryEffect(id: "dock-pill", in: namespace)
            }
          }
          icon
            .foregroundColor(selected ? palette.selection : palette.muted)
        }
        .frame(width: 58, height: 30)
        .overlay(badgeView, alignment: .topTrailing)
        if !compact { Text(tab.label)
          .font(.caption2.weight(.medium))
          .foregroundColor(selected ? palette.text : palette.muted)
          .lineLimit(1)
          .minimumScaleFactor(0.7)
          .truncationMode(.tail)
          .padding(.horizontal, 3) }
      }
      .frame(maxWidth: .infinity, minHeight: compact ? 44 : 54)
      .contentShape(Rectangle())
    }
    .buttonStyle(DockPressStyle(scale: 0.94))
    .hoverEffect(.highlight)
    .accessibilityIdentifier("ahdclient-tab-\(tab.id)")
    .accessibilityLabel(Text(badge > 0 ? "\(tab.label), \(badge) unread" : tab.label))
    .accessibilityValue(Text(isSheet ? (open ? "Open" : "Closed") : ""))
    .accessibilityHint(Text(isSheet ? "Opens a menu" : "Opens the page"))
    .accessibilityAddTraits(selected ? [.isSelected] : [])
  }

  /// Ids whose symbol has a filled form; the rest keep one look when selected.
  private static let filled: Set<String> = ["game", "briefing", "ask", "more", "company", "state"]

  private var isSheet: Bool {
    if case .sheet = tab.kind { return true }
    return false
  }

  @ViewBuilder private var icon: some View {
    if let icon = tab.icon, icon.columns > 0 {
      DockPixelIcon(icon: icon, base: 22, emphasized: selected && !reduce)
    } else {
      Image(systemName: selected && Self.filled.contains(tab.id) ? tab.symbol + ".fill" : tab.symbol)
        .font(.system(size: 20, weight: .medium))
        .scaleEffect(selected && !reduce ? 1.1 : 1)
    }
  }

  @ViewBuilder private var badgeView: some View {
    if badge > 0 {
      Text(badge > 99 ? "99+" : String(badge))
        .font(.system(size: 11, weight: .bold))
        .foregroundColor(palette.badgeText)
        .padding(.horizontal, 5)
        .frame(minWidth: 18, minHeight: 18)
        .background(Capsule().fill(palette.accent))
        .overlay(Capsule().stroke(palette.base, lineWidth: 1.5))
        .offset(x: 4, y: -5)
        .accessibilityHidden(true)
    } else if attentionDot {
      Circle()
        .fill(Color.orange)
        .frame(width: 8, height: 8)
        .overlay(Circle().stroke(palette.base, lineWidth: 1.2))
        .offset(x: 1, y: -2)
        .accessibilityHidden(true)
    }
  }
}

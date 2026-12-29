import Combine
import SwiftUI
import UIKit

// MARK: - Optional links and bottom-bar customization

extension DockTabs {
  /// Links a player may add to the bottom bar besides the server tabs.
  static let optionalTabs: [DockTab] = [
    DockTab(id: "world-divided", label: "World Divided", icon: DockAppIcons.worldDivided, symbol: "globe.americas.fill", kind: .app(.worldDivided), activePrefixes: []),
    DockTab(id: "briefing", label: "Briefing", icon: DockAppIcons.briefing, symbol: "newspaper", kind: .app(.briefing), activePrefixes: []),
    DockTab(id: "ask", label: "Ask", icon: DockAppIcons.ask, symbol: "bubble.left.and.bubble.right", kind: .app(.ask), activePrefixes: []),
    DockTab(id: "inbox", label: "Inbox", icon: DockAppIcons.inbox, symbol: "tray", kind: .app(.inbox), activePrefixes: []),
    DockTab(id: "world", label: "World", icon: nil, symbol: "globe", kind: .page("/world"), activePrefixes: ["/world"]),
    DockTab(id: "market", label: "Market", icon: nil, symbol: "chart.line.uptrend.xyaxis", kind: .page("/market"), activePrefixes: ["/market", "/stockmarket"]),
    DockTab(id: "help", label: "Help", icon: nil, symbol: "questionmark.circle", kind: .page("/wiki"), activePrefixes: ["/wiki", "/help"]),
  ]
}

extension DockModel {
  /// Six tabs fit the phone width without crowding or spilling past the dock.
  static let maxCustomTabs = 6

  private var allCustomizableTabs: [DockTab] {
    let base = DockTabs.tabs(for: layout)
    var list = base
    for extra in DockTabs.optionalTabs {
      if extra.id == "world-divided" && !worldEnabled { continue }
      if !list.contains(where: { $0.id == extra.id }) {
        list.append(extra)
      }
    }
    return list
  }

  private var activeOrder: [String] {
    Array((customOrder ?? tabs.map(\.id)).prefix(Self.maxCustomTabs))
  }

  var canAddCustomTab: Bool {
    activeOrder.count < Self.maxCustomTabs
  }

  var customizableTabs: [DockTab] {
    let all = allCustomizableTabs
    return activeOrder.compactMap { id in all.first { $0.id == id } }
  }

  var addableTabs: [DockTab] {
    let used = Set(activeOrder)
    return allCustomizableTabs.filter { !used.contains($0.id) }
  }

  func applyCustomTabs() {
    guard let layout else {
      tabs = DockTabs.tabs(for: nil)
      return
    }
    let base = DockTabs.tabs(for: layout)
    guard let order = customOrder else {
      tabs = base
      return
    }
    let all = allCustomizableTabs
    let selected = Array(order.compactMap { id in all.first { $0.id == id } }.prefix(Self.maxCustomTabs))
    tabs = selected.count >= 2 ? selected : base
  }

  func beginCustomization() {
    if customOrder == nil { customOrder = tabs.map(\.id) }
    customizing = true
  }

  func moveCustomTab(_ id: String, by delta: Int) {
    var order = activeOrder
    guard let index = order.firstIndex(of: id) else { return }
    let target = index + delta
    guard order.indices.contains(target) else { return }
    order.swapAt(index, target)
    customOrder = order
    persistCustomization()
  }

  func removeCustomTab(_ id: String) {
    var order = activeOrder
    guard order.count > 2, let index = order.firstIndex(of: id) else { return }
    order.remove(at: index)
    customOrder = order
    persistCustomization()
  }

  func addCustomTab(_ id: String) {
    guard canAddCustomTab, !activeOrder.contains(id) else { return }
    var order = activeOrder
    order.append(id)
    customOrder = order
    persistCustomization()
  }

  func resetCustomization() {
    customOrder = nil
    UserDefaults.standard.removeObject(forKey: "ahdDockCustomOrderV1")
    applyCustomTabs()
  }

  private func persistCustomization() {
    if let customOrder {
      UserDefaults.standard.set(customOrder, forKey: "ahdDockCustomOrderV1")
    } else {
      UserDefaults.standard.removeObject(forKey: "ahdDockCustomOrderV1")
    }
    applyCustomTabs()
  }
}

struct DockCustomizeView: View {
  @Environment(\.dockPalette) private var palette
  @ObservedObject var model: DockModel
  @Environment(\.dismiss) private var dismiss

  var body: some View {
    NavigationView {
      List {
        Section("Bottom bar") {
          ForEach(Array(model.customizableTabs.enumerated()), id: \.element.id) { index, tab in
            HStack(spacing: 12) {
              tabIcon(tab).frame(width: 24, height: 24)
              Text(tab.label).foregroundColor(palette.text).lineLimit(1)
              Spacer()
              Button { model.moveCustomTab(tab.id, by: -1) } label: {
                Image(systemName: "chevron.up").frame(width: 28, height: 28)
              }
              .disabled(index == 0)
              .accessibilityLabel("Move \(tab.label) up")
              Button { model.moveCustomTab(tab.id, by: 1) } label: {
                Image(systemName: "chevron.down").frame(width: 28, height: 28)
              }
              .disabled(index >= model.customizableTabs.count - 1)
              .accessibilityLabel("Move \(tab.label) down")
              Button { model.removeCustomTab(tab.id) } label: {
                Image(systemName: "minus.circle").frame(width: 28, height: 28)
              }
              .disabled(model.customizableTabs.count <= 2)
              .accessibilityLabel("Remove \(tab.label)")
            }
            .buttonStyle(.borderless)
          }
        }
        Section("Add links") {
          if !model.canAddCustomTab {
            Text("The bottom bar holds up to 6 links. Remove one to add another.")
              .foregroundColor(palette.muted)
          } else if model.addableTabs.isEmpty {
            Text("Every available link is already in the bottom bar.")
              .foregroundColor(palette.muted)
          }
          ForEach(model.canAddCustomTab ? model.addableTabs : []) { tab in
            Button {
              model.addCustomTab(tab.id)
            } label: {
              HStack(spacing: 12) {
                tabIcon(tab).frame(width: 24, height: 24)
                Text(tab.label).foregroundColor(palette.text)
                Spacer()
                Image(systemName: "plus.circle").foregroundColor(palette.accent)
              }
            }
            .buttonStyle(.borderless)
          }
        }
        Section {
          Button("Reset to default") { model.resetCustomization() }
        }
      }
      .navigationTitle("Bottom bar")
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .confirmationAction) {
          Button("Done") { dismiss() }
        }
      }
    }
    .tint(palette.accent)
  }

  @ViewBuilder private func tabIcon(_ tab: DockTab) -> some View {
    if let icon = tab.icon, icon.columns > 0 {
      DockPixelIcon(icon: icon, base: 18).foregroundColor(palette.muted)
    } else {
      Image(systemName: tab.symbol)
        .font(.system(size: 16, weight: .medium))
        .foregroundColor(palette.muted)
    }
  }
}

// MARK: - Native top bar

struct DockTopBar: View {
  @Environment(\.dockPalette) private var palette
  @ObservedObject var model: DockModel

  var body: some View {
    ZStack {
      DockWinterEffects(
        active: model.seasonActive && model.seasonalEffects && model.sceneActive && !model.barsHidden && !model.modalOpen && !model.expanded,
        reduce: model.reduceMotion
      )
      HStack(spacing: 10) {
        VStack(alignment: .leading, spacing: 1) {
          Text(model.pageTitle)
            .font(.system(.headline, design: .rounded).weight(.semibold))
            .foregroundColor(palette.text)
            .lineLimit(1)
            .minimumScaleFactor(0.8)
            .accessibilityAddTraits(.isHeader)
          if model.topBarShowDate, let date = dateLine {
            Text(date)
              .font(.system(.caption2, design: .rounded).weight(.medium))
              .foregroundColor(palette.muted)
              .lineLimit(1)
              .accessibilityLabel("In-game date \(date)")
          }
        }
        Spacer(minLength: 4)
        if model.topBarShowCharacter, let profiles = model.profiles, profiles.hasControls {
          Menu {
            ForEach(profiles.characters) { char in
              Button {
                if char.isActive {
                  model.openPath("/profile")
                } else {
                  model.onSwitchCharacter(char.switchHref)
                }
              } label: {
                if char.isActive {
                  Label("\(char.name) (\(char.countryId))", systemImage: "checkmark")
                } else {
                  Text("\(char.name) (\(char.countryId))")
                }
              }
            }
            if profiles.canCreateSecondProfile {
              Divider()
              Button {
                model.openPath("/create-character")
              } label: {
                Label("Create Second Profile", systemImage: "person.badge.plus")
              }
            }
          } label: {
            HStack(spacing: 3) {
              Text(profiles.activeCharacter?.countryId ?? "Profile")
                .font(.system(size: 11.5, weight: .bold, design: .rounded))
              Image(systemName: "chevron.down")
                .font(.system(size: 9, weight: .bold))
            }
            .foregroundColor(palette.text)
            .padding(.horizontal, 9)
            .frame(height: 28)
            .background(Capsule().fill(palette.base.opacity(0.42)))
            .overlay(Capsule().stroke(palette.hairline, lineWidth: 0.8))
          }
          .accessibilityLabel(
            profiles.activeCharacter.map { "Switch character, active \($0.name) (\($0.countryId))" }
              ?? "Characters"
          )
        }
        Button { model.toggleStatus() } label: {
          DockTopBarClock(model: model)
        }
        .buttonStyle(DockPressStyle(scale: 0.94))
        .accessibilityHint("Opens live turn details and quick actions")
        if model.topBarShowSearch {
          Button { model.onSearch() } label: {
            Image(systemName: "magnifyingglass")
              .font(.system(size: 15, weight: .semibold))
              .foregroundColor(palette.text)
              .frame(width: 34, height: 34)
              .background(Circle().fill(palette.base.opacity(0.6)))
              .overlay(Circle().stroke(palette.hairline, lineWidth: 0.7))
              .frame(width: 44, height: 44)
              .contentShape(Rectangle())
          }
          .buttonStyle(DockPressStyle(scale: 0.92))
          .accessibilityLabel("Search")
        }
        Button { model.openPath("/notifications") } label: {
          ZStack(alignment: .topTrailing) {
            Image(systemName: "bell")
              .font(.system(size: 15, weight: .semibold))
              .foregroundColor(palette.text)
              .frame(width: 36, height: 36)
              .background(Circle().fill(palette.base.opacity(0.42)))
            if model.topBarUnread > 0 {
              Text(model.topBarUnread > 9 ? "9+" : String(model.topBarUnread))
                .font(.system(size: 9, weight: .bold).monospacedDigit())
                .foregroundColor(palette.badgeText)
                .padding(.horizontal, 4)
                .frame(minWidth: 16, minHeight: 16)
                .background(Capsule().fill(palette.accent))
                .overlay(Capsule().stroke(palette.base, lineWidth: 1.5))
                .offset(x: 4, y: -3)
            }
          }
          .frame(width: 40, height: 40)
          .contentShape(Rectangle())
        }
        .buttonStyle(DockPressStyle(scale: 0.92))
        .accessibilityLabel(model.topBarUnread > 0 ? "Notifications, \(model.topBarUnread) unread" : "Notifications")
      }
      .padding(.horizontal, 12)
      .padding(.vertical, 7)
    }
    .frame(height: model.density == .compact ? 50 : 56)
    .modifier(DockTopBarSurface(palette: palette, style: model.surfaceStyle, reduceTransparency: model.reduceTransparency))
    .environment(\.colorScheme, palette.scheme)
  }

  private var dateLine: String? {
    if let label = model.gameDateLabel, !label.isEmpty { return Self.formatGameDate(label) }
    if let raw = model.status?.turnDate, !raw.isEmpty { return Self.formatGameDate(raw) }
    if let turn = model.status?.turn { return "Turn \(turn)" }
    return nil
  }

  static func formatGameDate(_ raw: String) -> String {
    let parts = raw.split(separator: ",").map { String($0).trimmingCharacters(in: .whitespaces) }
    if parts.count >= 3, parts[1].lowercased().hasPrefix("week") {
      return "\(parts[1]) · \(parts[0]) \(parts[2])"
    }
    if parts.count == 2, parts[1].lowercased().hasPrefix("week") {
      return "\(parts[1]) · \(parts[0])"
    }
    return raw.replacingOccurrences(of: ", ", with: " · ")
  }
}

private struct DockTopBarSurface: ViewModifier {
  let palette: DockPalette
  let style: DockSurfaceStyle
  let reduceTransparency: Bool

  func body(content: Content) -> some View {
    content.modifier(
      SleekSurfaceModifier(
        palette: palette,
        radius: DockDesign.topBarRadius,
        style: style,
        reduceTransparency: reduceTransparency
      )
    )
  }
}

private struct DockTopBarClock: View {
  @Environment(\.dockPalette) private var palette
  @ObservedObject var model: DockModel

  var body: some View {
    let paused = !model.sceneActive || model.topBarHidden
    if model.turnProcessing {
      TimelineView(.periodic(from: Date(), by: paused ? 60 : 1)) { context in
        let total = max(1, (model.turnEstimateMs ?? 30_000) / 1000)
        let started = model.processingStartedAt ?? context.date
        let remaining = max(0, total - context.date.timeIntervalSince(started))
        let fraction = CGFloat(max(0.06, min(1, remaining / total)))
        ZStack {
          Circle()
            .stroke(palette.muted.opacity(0.25), lineWidth: 3)
          Circle()
            .trim(from: 0, to: fraction)
            .stroke(palette.accent, style: StrokeStyle(lineWidth: 3, lineCap: .round))
            .rotationEffect(.degrees(-90))
          Text(remaining <= 0.05 ? "…" : "\(Int(ceil(remaining)))s")
            .font(.system(size: 10, weight: .semibold, design: .rounded).monospacedDigit())
            .foregroundColor(palette.text)
        }
        .frame(width: 36, height: 36)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Turn running")
        .accessibilityValue(remaining <= 0.05 ? "Finishing" : "\(Int(ceil(remaining))) seconds remaining")
      }
    } else {
      TimelineView(.periodic(from: Date(), by: paused ? 60 : 1)) { context in
        if model.topBarClockStyle == .ring {
          clockRing(now: context.date)
        } else {
          clockChip(now: context.date)
        }
      }
    }
  }

  @ViewBuilder private func clockRing(now: Date) -> some View {
    let soon = model.status?.nextTurn.map { $0.timeIntervalSince(now) > 0 && $0.timeIntervalSince(now) <= 300 } ?? false
    let accent = soon ? Color.orange : palette.selection
    ZStack {
      Circle()
        .stroke(palette.muted.opacity(0.24), lineWidth: 2.5)
      Circle()
        .trim(from: 0, to: soon ? 0.88 : 0.62)
        .stroke(accent, style: StrokeStyle(lineWidth: 2.5, lineCap: .round))
        .rotationEffect(.degrees(-90))
      Image(systemName: "clock")
        .font(.system(size: 12, weight: .semibold))
        .foregroundColor(accent)
    }
    .frame(width: 34, height: 34)
    .accessibilityElement(children: .ignore)
    .accessibilityLabel("Next turn")
    .accessibilityValue(clockText(now: now))
  }

  @ViewBuilder private func clockChip(now: Date) -> some View {
    let soon = model.status?.nextTurn.map { $0.timeIntervalSince(now) > 0 && $0.timeIntervalSince(now) <= 300 } ?? false
    HStack(spacing: 5) {
      if soon {
        Circle()
          .fill(Color.orange)
          .frame(width: 6, height: 6)
      } else {
        Image(systemName: "clock")
          .font(.system(size: 11, weight: .semibold))
          .foregroundColor(palette.muted)
          .accessibilityHidden(true)
      }
      Text(clockText(now: now))
        .font(.system(.footnote, design: .rounded).weight(.semibold).monospacedDigit())
        .foregroundColor(soon ? Color.orange : palette.text)
    }
    .padding(.horizontal, 9)
    .padding(.vertical, 6)
    .background(Capsule().fill(soon ? Color.orange.opacity(0.14) : palette.base.opacity(0.45)))
    .overlay(Capsule().stroke(soon ? Color.orange.opacity(0.45) : palette.hairline, lineWidth: 0.8))
    .accessibilityElement(children: .ignore)
    .accessibilityLabel("Next turn")
    .accessibilityValue(clockText(now: now))
  }

  private func clockText(now: Date) -> String {
    if let next = model.status?.nextTurn {
      return DockFormat.countdown(to: next, now: now)
    }
    if model.status?.turnActive == false { return "Paused" }
    if let turn = model.status?.turn { return "Turn \(turn)" }
    return "—"
  }
}

/// Native seasonal effects, only while the server marks a real-world season
/// active. Snow, a light strand and an ornament ride the top bar itself.
private struct DockWinterEffects: View {
  let active: Bool
  let reduce: Bool

  var body: some View {
    if active {
      TimelineView(.animation(minimumInterval: reduce ? 60 : 0.12, paused: reduce)) { timeline in
        Canvas { context, size in
          let t = reduce ? 0 : timeline.date.timeIntervalSinceReferenceDate
          var strand = Path()
          strand.move(to: CGPoint(x: 0, y: 5))
          for index in 0...12 {
            let x = size.width * CGFloat(index) / 12
            let y = 5 + 2.5 * CGFloat(sin(Double(index) * Double.pi / 3))
            strand.addLine(to: CGPoint(x: x, y: y))
          }
          context.stroke(strand, with: .color(Color.white.opacity(0.22)), lineWidth: 0.8)
          let bulbColors: [Color] = [.red, .yellow, .green, .blue, .orange, .purple]
          for index in 0..<12 {
            let x = size.width * (CGFloat(index) + 0.5) / 12
            let y = 6.5 + 2.5 * CGFloat(sin(Double(index) * Double.pi / 3))
            let color = bulbColors[index % bulbColors.count].opacity(0.85)
            context.fill(Path(ellipseIn: CGRect(x: x - 1.7, y: y - 1.7, width: 3.4, height: 3.4)), with: .color(color))
          }
          let width = max(size.width, 1)
          let height = max(size.height + 12, 1)
          for index in 0..<16 {
            let i = CGFloat(index)
            let drift = CGFloat(sin(t * 0.9 + Double(index))) * 7
            let rawX = i * 47 + drift
            let x = rawX.truncatingRemainder(dividingBy: width) + (rawX < 0 ? width : 0)
            let speed = 22.0 + Double(index % 5) * 8.0
            let rawY = CGFloat(t * speed + Double(index * 17))
            let y = rawY.truncatingRemainder(dividingBy: height) - 6
            let radius = CGFloat(1.1 + Double(index % 3) * 0.5)
            context.fill(
              Path(ellipseIn: CGRect(x: x, y: y, width: radius * 2, height: radius * 2)),
              with: .color(Color.white.opacity(0.55))
            )
          }
          let ornament = CGRect(x: size.width - 12, y: size.height - 12, width: 6, height: 6)
          context.fill(Path(ellipseIn: ornament), with: .color(Color.red.opacity(0.85)))
          context.fill(Path(CGRect(x: ornament.midX - 1, y: ornament.minY - 2, width: 2, height: 2)), with: .color(Color.yellow.opacity(0.9)))
        }
      }
      .allowsHitTesting(false)
      .accessibilityHidden(true)
    }
  }
}

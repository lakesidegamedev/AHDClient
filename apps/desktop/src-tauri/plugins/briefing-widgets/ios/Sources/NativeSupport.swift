import Foundation
import StoreKit
import SwiftUI
import UIKit

extension Notification.Name {
  static let ahdSupporterStatusChanged = Notification.Name("ahdSupporterStatusChanged")
}

/// Supporter tier catalog for App Store in-app purchases (StoreKit 2).
/// Perks intentionally exclude sandbox account access.
struct SupporterTierPlan: Identifiable {
  let id: String
  let tierKey: String
  let name: String
  let tagline: String
  let highlighted: Bool
  let perks: [String]

  static let all: [SupporterTierPlan] = [
    SupporterTierPlan(
      id: "net.lakesidegames.ahdclient.supporter.monthly",
      tierKey: "supporter",
      name: "Supporter",
      tagline: "Keep the servers running and unlock core supporter perks.",
      highlighted: false,
      perks: [
        "Ad-free browsing (or player-ads-only option)",
        "1 free player banner ad every 72 hours",
        "Supporter badge in-game and on Discord",
        "Animated GIF profile picture upload",
        "Profile highlight color and static profile borders",
        "Access to supporter chat on Discord",
        "Name on the Supporter Wall",
        "Higher daily Ask Keir energy",
      ]
    ),
    SupporterTierPlan(
      id: "net.lakesidegames.ahdclient.supporter_plus.monthly",
      tierKey: "supporter-plus",
      name: "Supporter+",
      tagline: "Full cosmetic set, permanent achievement, and extra reach.",
      highlighted: true,
      perks: [
        "Everything in Supporter",
        "2 free player banner ads every 48 hours",
        "Animated profile borders and picture frames",
        "Permanent Supporter achievement in-game",
        "Even higher daily Ask Keir energy",
      ]
    ),
    SupporterTierPlan(
      id: "net.lakesidegames.ahdclient.champion.monthly",
      tierKey: "supporter-plus-plus",
      name: "Champion",
      tagline: "Top-tier backing for players carrying the servers.",
      highlighted: false,
      perks: [
        "Everything in Supporter+",
        "Exclusive Champion profile borders",
        "One custom NPP politician rename request",
        "Top placement on the Supporter Wall",
        "Maximum daily Ask Keir energy",
      ]
    ),
  ]

  static let productIDs: [String] = all.map { $0.id }
}

private enum SyncOutcome {
  case synced
  case accountConflict(String)
  case failed(String)
}

@MainActor
final class SupporterStoreModel: ObservableObject {
  @Published var products: [String: Product] = [:]
  @Published var activeProductIDs: Set<String> = []
  @Published var loading = false
  @Published var purchasingID: String?
  @Published var statusMessage: String?
  @Published var errorMessage: String?
  @Published var pendingSyncTransaction: StoreKit.Transaction?
  @Published var pendingSyncJWS: String?

  private var appAccountToken: UUID?
  private var observer: NSObjectProtocol?

  private static let verifyEndpoint = URL(string: "https://ahousedividedgame.com/api/mobile/iap/apple/verify")!

  init() {
    observer = NotificationCenter.default.addObserver(
      forName: .ahdSupporterStatusChanged,
      object: nil,
      queue: .main
    ) { [weak self] _ in
      Task { await self?.refreshEntitlements(syncToServer: false) }
    }
  }

  deinit {
    if let observer { NotificationCenter.default.removeObserver(observer) }
  }

  func load() async {
    loading = true
    errorMessage = nil
    defer { loading = false }
    await fetchAccountToken()
    do {
      let fetched = try await Product.products(for: SupporterTierPlan.productIDs)
      var map: [String: Product] = [:]
      for product in fetched {
        map[product.id] = product
      }
      products = map
    } catch {
      errorMessage = "Could not load App Store prices right now."
    }
    await refreshEntitlements(syncToServer: false)
  }

  func priceLabel(for plan: SupporterTierPlan) -> String {
    guard let product = products[plan.id] else {
      return loading ? "Loading…" : "Unavailable"
    }
    return product.displayPrice + " / month"
  }

  func purchase(_ plan: SupporterTierPlan) async {
    guard (BriefingStore.session() ?? "").isEmpty == false else {
      errorMessage = "Sign in to your A House Divided account before subscribing."
      return
    }
    guard let product = products[plan.id] else {
      errorMessage = "This tier is not available from the App Store right now."
      return
    }
    if appAccountToken == nil {
      await fetchAccountToken()
    }
    purchasingID = plan.id
    errorMessage = nil
    statusMessage = nil
    defer { purchasingID = nil }
    do {
      var options = Set<Product.PurchaseOption>()
      if let token = appAccountToken {
        options.insert(.appAccountToken(token))
      }
      let result = try await product.purchase(options: options)
      switch result {
      case .success(let verification):
        switch verification {
        case .verified(let transaction):
          let outcome = await Self.syncTransactionToServer(jws: verification.jwsRepresentation)
          switch outcome {
          case .synced:
            // Finish only after the server confirms activation so StoreKit redelivers on failure.
            await transaction.finish()
            pendingSyncTransaction = nil
            pendingSyncJWS = nil
            await refreshEntitlements(syncToServer: false)
            NotificationCenter.default.post(name: .ahdSupporterStatusChanged, object: nil)
            statusMessage = "\(plan.name) is now active on your account."
          case .accountConflict(let reason):
            errorMessage = reason
            pendingSyncTransaction = transaction
            pendingSyncJWS = verification.jwsRepresentation
          case .failed(let reason):
            errorMessage = reason
            pendingSyncTransaction = transaction
            pendingSyncJWS = verification.jwsRepresentation
          }
        case .unverified:
          errorMessage = "Apple could not verify this transaction."
        }
      case .userCancelled:
        break
      case .pending:
        statusMessage = "Purchase is pending approval."
      @unknown default:
        break
      }
    } catch {
      errorMessage = "Purchase failed. Please try again."
    }
  }

  func retryPendingSync() async {
    guard let jws = pendingSyncJWS, let transaction = pendingSyncTransaction else { return }
    loading = true
    errorMessage = nil
    statusMessage = nil
    defer { loading = false }
    let outcome = await Self.syncTransactionToServer(jws: jws)
    switch outcome {
    case .synced:
      await transaction.finish()
      pendingSyncTransaction = nil
      pendingSyncJWS = nil
      await refreshEntitlements(syncToServer: false)
      NotificationCenter.default.post(name: .ahdSupporterStatusChanged, object: nil)
      statusMessage = "Supporter perks are now active on your account."
    case .accountConflict(let reason):
      errorMessage = reason
    case .failed(let reason):
      errorMessage = reason
    }
  }

  func restore() async {
    loading = true
    errorMessage = nil
    statusMessage = nil
    defer { loading = false }
    do {
      try await AppStore.sync()
      await refreshEntitlements(syncToServer: true)
      NotificationCenter.default.post(name: .ahdSupporterStatusChanged, object: nil)
      if errorMessage == nil {
        statusMessage = activeProductIDs.isEmpty
          ? "No active App Store supporter subscriptions found."
          : "Supporter subscription restored."
      }
    } catch {
      errorMessage = "Could not restore purchases. Try again."
    }
  }

  func manageSubscriptions() async {
    guard let scene = UIApplication.shared.connectedScenes
      .compactMap({ $0 as? UIWindowScene })
      .first(where: { $0.activationState == .foregroundActive }) else { return }
    try? await AppStore.showManageSubscriptions(in: scene)
  }

  func refreshEntitlements(syncToServer: Bool) async {
    var active = Set<String>()
    var syncFailure: String?
    for await verification in Transaction.currentEntitlements {
      guard case .verified(let transaction) = verification else { continue }
      guard SupporterTierPlan.productIDs.contains(transaction.productID) else { continue }
      if transaction.revocationDate == nil {
        active.insert(transaction.productID)
        if syncToServer {
          let outcome = await Self.syncTransactionToServer(jws: verification.jwsRepresentation)
          if case .accountConflict(let reason) = outcome {
            syncFailure = reason
          } else if case .failed(let reason) = outcome {
            syncFailure = reason
          }
        }
      } else if syncToServer {
        _ = await Self.syncTransactionToServer(jws: verification.jwsRepresentation)
      }
    }
    activeProductIDs = active
    if let syncFailure { errorMessage = syncFailure }
  }

  private func fetchAccountToken() async {
    guard let cookie = BriefingStore.session(), !cookie.isEmpty else { return }
    var request = URLRequest(url: Self.verifyEndpoint, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10)
    request.httpMethod = "GET"
    request.setValue(cookie, forHTTPHeaderField: "Cookie")
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    let config = URLSessionConfiguration.ephemeral
    config.httpCookieStorage = nil
    config.urlCache = nil
    let session = URLSession(configuration: config)
    defer { session.finishTasksAndInvalidate() }
    do {
      let (data, response) = try await session.data(for: request)
      guard let http = response as? HTTPURLResponse, http.statusCode == 200,
        let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
        let tokenString = json["appAccountToken"] as? String,
        let uuid = UUID(uuidString: tokenString) else { return }
      appAccountToken = uuid
    } catch {
      // Optional token fetch; server still validates receipt signature and ownership.
    }
  }

  fileprivate static func syncTransactionToServer(jws: String) async -> SyncOutcome {
    guard let cookie = BriefingStore.session(), !cookie.isEmpty else {
      return .failed("Sign in to finish activating your subscription.")
    }
    var request = URLRequest(url: verifyEndpoint, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 12)
    request.httpMethod = "POST"
    request.setValue(cookie, forHTTPHeaderField: "Cookie")
    request.setValue("application/json", forHTTPHeaderField: "Content-Type")
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    let payload: [String: String] = ["signedTransaction": jws]
    guard let body = try? JSONSerialization.data(withJSONObject: payload) else {
      return .failed("Could not prepare receipt for verification.")
    }
    request.httpBody = body
    do {
      let config = URLSessionConfiguration.ephemeral
      config.httpCookieStorage = nil
      config.urlCache = nil
      let session = URLSession(configuration: config)
      defer { session.finishTasksAndInvalidate() }
      let (data, response) = try await session.data(for: request)
      guard let http = response as? HTTPURLResponse else {
        return .failed("Could not reach the game server to activate perks. Tap Retry activation.")
      }
      if http.statusCode == 200 { return .synced }
      if http.statusCode == 403 || http.statusCode == 409 {
        let message = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["error"] as? String
        return .accountConflict(message ?? "This subscription is already linked to another A House Divided account.")
      }
      return .failed("Could not activate perks yet (error \(http.statusCode)). Tap Retry activation.")
    } catch {
      return .failed("Network error while activating perks. Your purchase is safe; tap Retry activation.")
    }
  }
}

final class NativeSupportController {
  static let shared = NativeSupportController()
  private var updatesTask: Task<Void, Never>?

  func startListening() {
    guard updatesTask == nil else { return }
    updatesTask = Task.detached(priority: .background) {
      for await verification in Transaction.updates {
        guard case .verified(let transaction) = verification else { continue }
        guard SupporterTierPlan.productIDs.contains(transaction.productID) else {
          await transaction.finish()
          continue
        }
        let outcome = await SupporterStoreModel.syncTransactionToServer(jws: verification.jwsRepresentation)
        if case .synced = outcome {
          await transaction.finish()
          await MainActor.run {
            NotificationCenter.default.post(name: .ahdSupporterStatusChanged, object: nil)
          }
        }
      }
    }
  }

  func present(from presenter: UIViewController?, palette: DockPalette) {
    guard let presenter else { return }
    let view = NativeSupportView(palette: palette) {
      presenter.dismiss(animated: true)
    }
    let sheet = UIHostingController(rootView: view)
    sheet.overrideUserInterfaceStyle = palette.appearance
    sheet.modalPresentationStyle = .pageSheet
    sheet.sheetPresentationController?.detents = [.large()]
    sheet.sheetPresentationController?.prefersGrabberVisible = true
    presenter.present(sheet, animated: true)
  }
}

private struct NativeSupportView: View {
  let palette: DockPalette
  let onClose: () -> Void
  @StateObject private var store = SupporterStoreModel()

  var body: some View {
    NavigationView {
      ScrollView {
        VStack(alignment: .leading, spacing: 14) {
          Text("Optional monthly support helps fund servers and ongoing development. Perks apply to your linked A House Divided account automatically.")
            .font(.footnote)
            .foregroundColor(palette.muted)

          if let status = store.statusMessage {
            Text(status)
              .font(.footnote.weight(.medium))
              .foregroundColor(palette.up)
              .padding(10)
              .frame(maxWidth: .infinity, alignment: .leading)
              .background(RoundedRectangle(cornerRadius: 10).fill(palette.up.opacity(0.12)))
          }

          if let error = store.errorMessage {
            VStack(alignment: .leading, spacing: 8) {
              Text(error)
                .font(.footnote.weight(.medium))
                .foregroundColor(palette.down)
              if store.pendingSyncJWS != nil {
                Button("Retry activation") {
                  Task { await store.retryPendingSync() }
                }
                .font(.footnote.weight(.semibold))
                .foregroundColor(palette.selection)
                .disabled(store.loading)
              }
            }
            .padding(10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 10).fill(palette.down.opacity(0.12)))
          }

          ForEach(SupporterTierPlan.all) { plan in
            tierCard(plan)
          }

          HStack(spacing: 12) {
            Button("Restore Purchases") {
              Task { await store.restore() }
            }
            .font(.footnote.weight(.semibold))
            .foregroundColor(palette.selection)

            Spacer()

            Button("Manage Subscription") {
              Task { await store.manageSubscriptions() }
            }
            .font(.footnote.weight(.semibold))
            .foregroundColor(palette.selection)
          }
          .padding(.top, 4)

          Text("Subscriptions renew monthly unless cancelled at least 24 hours before the end of the current period. Payment is charged to your Apple ID account. Manage or cancel anytime in your App Store account settings.")
            .font(.caption2)
            .foregroundColor(palette.muted)
            .padding(.top, 4)

          VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 16) {
              Link("Privacy Policy", destination: URL(string: "https://ahousedividedgame.com/privacy")!)
              Link("Terms of Service", destination: URL(string: "https://ahousedividedgame.com/terms")!)
            }
            Link("Terms of Use (Apple Standard EULA)", destination: URL(string: "https://www.apple.com/legal/internet-services/itunes/dev/stdeula/")!)
          }
          .font(.caption2.weight(.medium))
          .foregroundColor(palette.selection)
        }
        .padding(16)
      }
      .background(Color(palette.ui(palette.page)).ignoresSafeArea())
      .navigationTitle("Support the game")
      .navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .navigationBarTrailing) {
          Button("Done", action: onClose)
            .foregroundColor(palette.selection)
        }
      }
    }
    .navigationViewStyle(.stack)
    .preferredColorScheme(palette.scheme)
    .task { await store.load() }
  }

  @ViewBuilder
  private func tierCard(_ plan: SupporterTierPlan) -> some View {
    let isActive = store.activeProductIDs.contains(plan.id)
    let hasOtherPlan = !isActive && !store.activeProductIDs.isEmpty
    let busy = store.purchasingID == plan.id
    let unavailable = store.products[plan.id] == nil
    let buttonText = isActive ? "Current plan" : (hasOtherPlan ? "Switch to \(plan.name)" : "Subscribe to \(plan.name)")

    VStack(alignment: .leading, spacing: 10) {
      HStack(alignment: .firstTextBaseline) {
        VStack(alignment: .leading, spacing: 2) {
          HStack(spacing: 6) {
            Text(plan.name)
              .font(.headline)
              .foregroundColor(palette.text)
            if plan.highlighted {
              Text("Popular")
                .font(.caption2.weight(.bold))
                .foregroundColor(palette.badgeText)
                .padding(.horizontal, 7)
                .padding(.vertical, 2)
                .background(Capsule().fill(palette.accent))
            }
          }
          Text(plan.tagline)
            .font(.caption)
            .foregroundColor(palette.muted)
        }
        Spacer()
        Text(store.priceLabel(for: plan))
          .font(.subheadline.weight(.bold))
          .foregroundColor(palette.text)
      }

      VStack(alignment: .leading, spacing: 5) {
        ForEach(plan.perks, id: \.self) { perk in
          HStack(alignment: .top, spacing: 7) {
            Image(systemName: "checkmark")
              .font(.system(size: 11, weight: .bold))
              .foregroundColor(palette.selection)
              .padding(.top, 3)
            Text(perk)
              .font(.footnote)
              .foregroundColor(palette.text)
              .fixedSize(horizontal: false, vertical: true)
          }
        }
      }

      Button {
        Task { await store.purchase(plan) }
      } label: {
        HStack {
          if busy {
            ProgressView()
              .tint(palette.badgeText)
          } else {
            Text(buttonText)
              .font(.subheadline.weight(.semibold))
          }
        }
        .frame(maxWidth: .infinity, minHeight: 44)
        .foregroundColor((isActive || unavailable) ? palette.muted : palette.badgeText)
        .background(
          RoundedRectangle(cornerRadius: 12, style: .continuous)
            .fill((isActive || unavailable) ? palette.hairline : palette.accent)
        )
      }
      .disabled(isActive || busy || store.loading || unavailable)
    }
    .padding(14)
    .background(
      RoundedRectangle(cornerRadius: 16, style: .continuous)
        .fill(palette.base)
        .overlay(
          RoundedRectangle(cornerRadius: 16, style: .continuous)
            .stroke(plan.highlighted ? palette.accent : palette.hairline, lineWidth: plan.highlighted ? 1.5 : 1)
        )
    )
  }
}

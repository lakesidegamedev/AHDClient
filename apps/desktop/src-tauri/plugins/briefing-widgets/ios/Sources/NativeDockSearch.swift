import SwiftUI
import WebKit

private struct DockSearchResult: Decodable {
  var groupTitle: String?
  let title: String
  let subtitle: String
  let href: String
}

private struct DockSearchResponse: Decodable {
  let results: [DockSearchResult]
}

/// Compact inline search living directly inside the floating glass dock card.
/// Expands to roughly half the screen with 3-4 scrollable results instead of
/// presenting a full-page sheet.
struct DockSearchView: View {
  @Environment(\.dockPalette) private var palette
  let origin: URL
  let cookieStore: WKHTTPCookieStore
  let initialQuery: String
  let recentPages: [DockRecentPage]
  let active: Bool
  let remember: (String) -> Void
  let open: (String) -> Void
  let allResults: (String) -> Void
  let onClose: () -> Void
  @FocusState private var focused: Bool
  @State private var input = ""
  @State private var rows: [DockSearchResult] = []
  @State private var status = ""
  private let haptic = UISelectionFeedbackGenerator()

  static func url(origin: URL, path: String, query: String) -> URL? {
    var parts = URLComponents(url: origin.appendingPathComponent(path), resolvingAgainstBaseURL: false)
    parts?.queryItems = [URLQueryItem(name: "q", value: query)]
    if path == "api/search/universal" {
      parts?.queryItems?.append(URLQueryItem(name: "view", value: "dock"))
    }
    let encoded = parts?.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
    parts?.percentEncodedQuery = encoded
    return parts?.url
  }

  init(
    origin: URL,
    cookieStore: WKHTTPCookieStore,
    initialQuery: String,
    recentPages: [DockRecentPage] = [],
    active: Bool = true,
    remember: @escaping (String) -> Void,
    open: @escaping (String) -> Void,
    allResults: @escaping (String) -> Void,
    onClose: @escaping () -> Void
  ) {
    _input = State(initialValue: initialQuery)
    self.origin = origin
    self.cookieStore = cookieStore
    self.initialQuery = initialQuery
    self.recentPages = recentPages
    self.active = active
    self.remember = remember
    self.open = open
    self.allResults = allResults
    self.onClose = onClose
  }

  private var query: String { input.trimmingCharacters(in: .whitespacesAndNewlines) }

  var body: some View {
    VStack(spacing: 0) {
      HStack(spacing: 8) {
        Image(systemName: "magnifyingglass")
          .font(.system(size: 15, weight: .semibold))
          .foregroundColor(palette.muted)
        TextField("Search the game", text: $input)
          .focused($focused)
          .submitLabel(.search)
          .disableAutocorrection(true)
          .foregroundColor(palette.text)
          .onSubmit { submit() }
        if !input.isEmpty {
          Button {
            input = ""
          } label: {
            Image(systemName: "xmark.circle.fill")
              .font(.system(size: 15))
              .foregroundColor(palette.muted)
          }
          .buttonStyle(.plain)
          .accessibilityLabel("Clear search")
        }
        Button("Done") {
          focused = false
          onClose()
        }
        .font(.subheadline.weight(.semibold))
        .foregroundColor(palette.selection)
      }
      .padding(.horizontal, 14)
      .padding(.vertical, 10)
      .contentShape(Rectangle())
      .gesture(
        DragGesture(minimumDistance: 12).onEnded { value in
          if value.translation.height > 24 {
            focused = false
            onClose()
          }
        }
      )

      Rectangle().fill(palette.hairline).frame(height: 1)

      ScrollView(.vertical, showsIndicators: true) {
        VStack(alignment: .leading, spacing: 0) {
          ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
            if let group = row.groupTitle, !group.isEmpty {
              Text(group)
                .font(.caption.weight(.semibold))
                .foregroundColor(palette.muted)
                .padding(.top, 8)
                .padding(.bottom, 2)
                .accessibilityAddTraits(.isHeader)
            }
            Button { select(row.href) } label: {
              VStack(alignment: .leading, spacing: 2) {
                Text(row.title)
                  .font(.subheadline.weight(.semibold))
                  .foregroundColor(palette.text)
                  .lineLimit(1)
                if !row.subtitle.isEmpty {
                  Text(row.subtitle)
                    .font(.caption)
                    .foregroundColor(palette.muted)
                    .lineLimit(1)
                }
              }
              .padding(.vertical, 7)
              .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
              .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            Rectangle().fill(palette.hairline.opacity(0.6)).frame(height: 1)
          }
          if query.count >= 2 && !rows.isEmpty {
            Button("See all results") { submit() }
              .font(.subheadline.weight(.semibold))
              .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
              .foregroundColor(palette.selection)
          }
          if !status.isEmpty {
            Text(status)
              .font(.footnote)
              .foregroundColor(palette.muted)
              .padding(.vertical, 10)
          } else if query.count < 2 {
            if !recentPages.isEmpty {
              Text("Recent")
                .font(.caption.weight(.semibold))
                .foregroundColor(palette.muted)
                .padding(.top, 8)
                .padding(.bottom, 2)
                .accessibilityAddTraits(.isHeader)
              ForEach(recentPages.prefix(4)) { recent in
                Button { selectRecent(recent.path) } label: {
                  HStack(spacing: 8) {
                    Image(systemName: "clock.arrow.circlepath")
                      .font(.system(size: 13))
                      .foregroundColor(palette.muted)
                    VStack(alignment: .leading, spacing: 1) {
                      Text(recent.title)
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(palette.text)
                        .lineLimit(1)
                      Text(recent.path)
                        .font(.caption)
                        .foregroundColor(palette.muted)
                        .lineLimit(1)
                    }
                    Spacer(minLength: 4)
                  }
                  .padding(.vertical, 7)
                  .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                  .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                Rectangle().fill(palette.hairline.opacity(0.6)).frame(height: 1)
              }
            } else {
              Text("Type at least 2 characters to search")
                .font(.footnote)
                .foregroundColor(palette.muted)
                .padding(.vertical, 10)
            }
          }
        }
        .padding(.horizontal, 14)
      }
      .frame(maxHeight: .infinity)
    }
    .tint(palette.selection)
    .onAppear {
      if active {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.08) { focused = true }
      }
    }
    .onChange(of: active) { isActive in
      if isActive {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.08) { focused = true }
      } else {
        focused = false
      }
    }
    .onChange(of: input) { value in
      rows = []
      status = ""
      if value.utf16.count > 200 { input = String(decoding: value.utf16.prefix(200), as: UTF16.self) }
    }
    .task(id: input) { await search(query) }
  }

  private func submit() {
    guard query.count >= 2 else { return }
    focused = false
    remember(query)
    onClose()
    allResults(query)
  }

  private func select(_ path: String) {
    guard let safe = BriefingStore.gamePath(path) else { return }
    haptic.selectionChanged()
    focused = false
    remember(query)
    onClose()
    open(safe)
  }

  private func selectRecent(_ path: String) {
    guard let safe = BriefingStore.gamePath(path) else { return }
    haptic.selectionChanged()
    focused = false
    onClose()
    open(safe)
  }

  private static let searchSession: URLSession = {
    let config = URLSessionConfiguration.ephemeral
    config.timeoutIntervalForRequest = 8
    config.timeoutIntervalForResource = 10
    config.httpCookieStorage = nil
    config.urlCache = nil
    return URLSession(configuration: config, delegate: SearchRedirectPolicy(), delegateQueue: nil)
  }()

  @MainActor private func search(_ term: String) async {
    guard term.count >= 2 else { return }
    do {
      try await Task.sleep(nanoseconds: 220_000_000)
      status = "Searching…"
      guard let url = Self.url(origin: origin, path: "api/search/universal", query: term) else { return }
      var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
      let cookies: [HTTPCookie] = await withCheckedContinuation { continuation in
        cookieStore.getAllCookies { continuation.resume(returning: $0) }
      }
      try Task.checkCancellation()
      let host = (url.host ?? "").lowercased()
      let matching = cookies.filter { cookie in
        let d = cookie.domain.lowercased()
        let normalized = d.hasPrefix(".") ? String(d.dropFirst()) : d
        return host == normalized || host.hasSuffix("." + normalized)
      }
      let cookieHeader = HTTPCookie.requestHeaderFields(with: matching)["Cookie"]
      if let cookieHeader, !cookieHeader.isEmpty {
        request.setValue(cookieHeader, forHTTPHeaderField: "Cookie")
      }
      request.setValue("application/json", forHTTPHeaderField: "Accept")
      let (bytes, response) = try await Self.searchSession.data(for: request)
      try Task.checkCancellation()
      guard let http = response as? HTTPURLResponse, http.statusCode == 200 else { throw URLError(.badServerResponse) }
      let results = try JSONDecoder().decode(DockSearchResponse.self, from: bytes).results
      var previous: String?
      rows = results.filter { BriefingStore.gamePath($0.href) != nil }.prefix(12).map { result in
        var item = result
        if result.groupTitle == previous { item.groupTitle = nil }
        previous = result.groupTitle
        return item
      }
      status = rows.isEmpty ? "No results" : ""
    } catch {
      if !Task.isCancelled { status = "Search is unavailable. Try again." }
    }
  }
}

private final class SearchRedirectPolicy: NSObject, URLSessionTaskDelegate {
  func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
    completionHandler(nil)
  }
}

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

struct DockSearchView: View {
  @Environment(\.dockPalette) private var palette
  let origin: URL
  let cookieStore: WKHTTPCookieStore
  let remember: (String) -> Void
  let open: (String) -> Void
  let allResults: (String) -> Void
  @Environment(\.dismiss) private var dismiss
  @FocusState private var focused: Bool
  @State private var input = ""
  @State private var rows: [DockSearchResult] = []
  @State private var status = ""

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

  init(origin: URL, cookieStore: WKHTTPCookieStore, initialQuery: String,
       remember: @escaping (String) -> Void, open: @escaping (String) -> Void, allResults: @escaping (String) -> Void) {
    _input = State(initialValue: initialQuery)
    self.remember = remember
    self.origin = origin
    self.cookieStore = cookieStore
    self.open = open
    self.allResults = allResults
  }

  private var query: String { input.trimmingCharacters(in: .whitespacesAndNewlines) }

  var body: some View {
    VStack(spacing: 0) {
      HStack {
        Image(systemName: "magnifyingglass").foregroundColor(palette.muted)
        TextField("Search the game", text: $input)
          .focused($focused)
          .submitLabel(.search)
          .disableAutocorrection(true)
          .onSubmit { submit() }
        Button("Cancel") { dismiss() }.foregroundColor(palette.text)
      }
      .padding()
      Divider()
      ScrollView {
        VStack(alignment: .leading, spacing: 0) {
          ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
            if let group = row.groupTitle, !group.isEmpty {
              Text(group).font(.subheadline.weight(.semibold)).foregroundColor(palette.muted)
                .padding(.top, 12).accessibilityAddTraits(.isHeader)
            }
            Button { select(row.href) } label: {
              VStack(alignment: .leading, spacing: 3) {
                Text(row.title).font(.body.weight(.semibold)).foregroundColor(palette.text)
                if !row.subtitle.isEmpty { Text(row.subtitle).font(.footnote).foregroundColor(palette.muted).fixedSize(horizontal: false, vertical: true) }
              }
              .padding(.vertical, 9)
              .frame(maxWidth: .infinity, minHeight: 48, alignment: .leading)
              .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            Divider()
          }
          if query.count >= 2 && !rows.isEmpty {
            Button("See all results") { submit() }.frame(minHeight: 44).foregroundColor(palette.text)
          }
          if !status.isEmpty { Text(status).font(.footnote).foregroundColor(palette.muted).padding(.vertical) }
        }.padding(.horizontal)
      }
    }
    .padding(.top, 12)
    .frame(maxWidth: .infinity, maxHeight: .infinity)
    .background(palette.base.ignoresSafeArea())
    .tint(palette.selection)
    .preferredColorScheme(palette.scheme)
    .onAppear { focused = true }
    .onChange(of: input) { value in
      rows = []
      status = ""
      if value.utf16.count > 200 { input = String(decoding: value.utf16.prefix(200), as: UTF16.self) }
    }
    .task(id: input) { await search(query) }
  }

  private func submit() {
    guard query.count >= 2 else { return }
    remember(query)
    dismiss()
    allResults(query)
  }

  private func select(_ path: String) {
    guard let safe = BriefingStore.gamePath(path) else { return }
    remember(query)
    dismiss()
    open(safe)
  }

  @MainActor private func search(_ term: String) async {
    guard term.count >= 2 else { return }
    do {
      try await Task.sleep(nanoseconds: 320_000_000)
      status = "Searching…"
      guard let url = Self.url(origin: origin, path: "api/search/universal", query: term) else { return }
      var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
      let cookies: [HTTPCookie] = await withCheckedContinuation { continuation in
        cookieStore.getAllCookies { continuation.resume(returning: $0) }
      }
      try Task.checkCancellation()
      let jar = URLSessionConfiguration.ephemeral
      jar.httpCookieStorage?.setCookies(cookies, for: url, mainDocumentURL: origin)
      let client = URLSession(configuration: jar, delegate: SearchRedirectPolicy(), delegateQueue: nil)
      defer { client.invalidateAndCancel() }
      request.setValue("application/json", forHTTPHeaderField: "Accept")
      let (bytes, response) = try await client.data(for: request)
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

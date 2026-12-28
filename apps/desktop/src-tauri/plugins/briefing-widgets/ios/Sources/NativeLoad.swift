import ObjectiveC
import UIKit
import WebKit

/// Load feedback for the one webview: a floating "Loading…" spinner pill above
/// the dock while a page loads, and a "cannot reach the game" screen when the
/// page fails to load. wry installs a navigation delegate that enforces the host
/// allowlist, so this one wraps it: everything is forwarded to the original
/// delegate, and the load callbacks are only observed. It never decides a navigation.
final class NativeLoadDelegate: NSObject, WKNavigationDelegate {
  private static var key: UInt8 = 0
  private let inner: WKNavigationDelegate?
  var onStart: ((URL?) -> Void)?
  var onProgress: ((Double) -> Void)?
  var onFinish: (() -> Void)?
  var onFail: ((URL?, Error) -> Void)?

  private init(inner: WKNavigationDelegate?) {
    self.inner = inner
  }

  @discardableResult
  static func install(on webview: WKWebView) -> NativeLoadDelegate {
    if let existing = webview.navigationDelegate as? NativeLoadDelegate { return existing }
    let proxy = NativeLoadDelegate(inner: webview.navigationDelegate)
    // navigationDelegate is weak; the webview owns the proxy through this association.
    objc_setAssociatedObject(webview, &key, proxy, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
    webview.navigationDelegate = proxy
    return proxy
  }

  /// Errors that are not a failed load: a redirect or a new tap cancelled the
  /// previous request (-999), or the page asked to be handled elsewhere (102).
  static func isIgnorable(_ error: Error) -> Bool {
    let ns = error as NSError
    if ns.domain == NSURLErrorDomain && ns.code == NSURLErrorCancelled { return true }
    if ns.domain == "WebKitErrorDomain" && ns.code == 102 { return true }
    return false
  }

  override func responds(to aSelector: Selector!) -> Bool {
    super.responds(to: aSelector) || (inner?.responds(to: aSelector) ?? false)
  }

  override func forwardingTarget(for aSelector: Selector!) -> Any? {
    if let inner = inner, inner.responds(to: aSelector) { return inner }
    return super.forwardingTarget(for: aSelector)
  }

  func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
    onStart?(webView.url)
    inner?.webView?(webView, didStartProvisionalNavigation: navigation)
  }

  func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
    inner?.webView?(webView, didCommit: navigation)
  }

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
    onFinish?()
    inner?.webView?(webView, didFinish: navigation)
  }

  func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
    onFail?(webView.url, error)
    inner?.webView?(webView, didFailProvisionalNavigation: navigation, withError: error)
  }

  func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
    onFail?(webView.url, error)
    inner?.webView?(webView, didFail: navigation, withError: error)
  }
}

/// The floating spinner pill and the offline screen. Lives in the nav host, between the page and the dock.
final class NativeLoadView: NSObject {
  private let globe = CAShapeLayer()
  private let label = UILabel()
  private weak var webView: WKWebView?
  private let title = UILabel()
  private let detail = UILabel()
  private let retry = UIButton(type: .system)
  private let back = UIButton(type: .system)
  private let screen = UIView()
  private let indicator = UIView()
  private let orbit = CAShapeLayer()
  private var revealWork: DispatchWorkItem?
  private var failedURL: URL?
  var onSettled: (() -> Void)?
  private var onBack: (() -> Void)?
  private var previewing = false

  /// `above` is the top of the dock slot; the spinner floats above it and the
  /// screen fills the page area up to it.
  func install(in host: UIView, webView: WKWebView, above: NSLayoutYAxisAnchor, onBack: @escaping () -> Void) {
    self.webView = webView
    self.onBack = onBack

    screen.translatesAutoresizingMaskIntoConstraints = false
    screen.isHidden = true
    screen.accessibilityViewIsModal = true
    host.insertSubview(screen, aboveSubview: webView)
    buildScreen()

    applyPalette(.standard)
    installIndicator(in: host, above: above)

    NSLayoutConstraint.activate([
      screen.topAnchor.constraint(equalTo: host.topAnchor),
      screen.leadingAnchor.constraint(equalTo: host.leadingAnchor),
      screen.trailingAnchor.constraint(equalTo: host.trailingAnchor),
      screen.bottomAnchor.constraint(equalTo: above),
    ])

    let load = NativeLoadDelegate.install(on: webView)
    load.onStart = { [weak self] _ in DispatchQueue.main.async { self?.started() } }
    load.onFinish = { [weak self] in DispatchQueue.main.async { self?.finished() } }
    load.onFail = { [weak self] url, error in
      DispatchQueue.main.async { self?.failed(url: url, error: error) }
    }
  }

  private func installIndicator(in host: UIView, above: NSLayoutYAxisAnchor) {
    let glyph = UIView()
    let frame = CGRect(x: 0, y: 0, width: 24, height: 24)
    let paths = UIBezierPath(ovalIn: CGRect(x: 3, y: 3, width: 18, height: 18))
    paths.append(UIBezierPath(ovalIn: CGRect(x: 8, y: 3, width: 8, height: 18)))
    paths.move(to: CGPoint(x: 3, y: 12))
    paths.addLine(to: CGPoint(x: 21, y: 12))
    globe.frame = frame
    globe.path = paths.cgPath
    globe.lineWidth = 1
    globe.fillColor = UIColor.clear.cgColor
    glyph.layer.addSublayer(globe)
    orbit.frame = frame
    orbit.path = UIBezierPath(ovalIn: CGRect(x: 10, y: 1, width: 4, height: 4)).cgPath
    glyph.layer.addSublayer(orbit)

    label.text = "Loading…"
    label.font = UIFont.preferredFont(forTextStyle: .footnote)
    label.adjustsFontForContentSizeCategory = true

    let stack = UIStackView(arrangedSubviews: [glyph, label])
    stack.alignment = .center
    stack.spacing = 8
    stack.translatesAutoresizingMaskIntoConstraints = false
    indicator.translatesAutoresizingMaskIntoConstraints = false
    indicator.layer.cornerRadius = 18
    indicator.layer.borderWidth = 1
    indicator.layer.shadowColor = UIColor.black.cgColor
    indicator.layer.shadowOpacity = 0.25
    indicator.layer.shadowRadius = 8
    indicator.layer.shadowOffset = CGSize(width: 0, height: 3)
    indicator.isUserInteractionEnabled = false
    indicator.isHidden = true
    indicator.addSubview(stack)
    host.insertSubview(indicator, aboveSubview: screen)
    NSLayoutConstraint.activate([
      glyph.widthAnchor.constraint(equalToConstant: 24),
      glyph.heightAnchor.constraint(equalToConstant: 24),
      stack.topAnchor.constraint(equalTo: indicator.topAnchor, constant: 7),
      stack.bottomAnchor.constraint(equalTo: indicator.bottomAnchor, constant: -7),
      stack.leadingAnchor.constraint(equalTo: indicator.leadingAnchor, constant: 12),
      stack.trailingAnchor.constraint(equalTo: indicator.trailingAnchor, constant: -12),
      indicator.centerXAnchor.constraint(equalTo: host.centerXAnchor),
      indicator.bottomAnchor.constraint(equalTo: above, constant: -16),
    ])
  }

  private func showIndicator() {
    indicator.isHidden = false
    guard !UIAccessibility.isReduceMotionEnabled else { return }
    let spin = CABasicAnimation(keyPath: "transform.rotation.z")
    spin.fromValue = 0
    spin.toValue = 2 * Double.pi
    spin.duration = 1.65
    spin.repeatCount = .infinity
    orbit.add(spin, forKey: "globe-orbit")
  }

  private func hideIndicator() {
    revealWork?.cancel()
    indicator.isHidden = true
    orbit.removeAllAnimations()
  }

  func applyPalette(_ colors: DockPalette) {
    globe.strokeColor = colors.ui(colors.selected).cgColor
    orbit.fillColor = colors.ui(colors.foreground).cgColor
    label.textColor = colors.ui(colors.foreground)
    indicator.backgroundColor = DockDesign.elevatedUIColor(from: colors)
    indicator.layer.borderColor = colors.ui(colors.border).withAlphaComponent(0.9).cgColor
    indicator.overrideUserInterfaceStyle = colors.appearance
    screen.backgroundColor = colors.ui(colors.page)
    title.textColor = colors.ui(colors.foreground)
    detail.textColor = colors.ui(colors.secondary)
    retry.setTitleColor(colors.ui(colors.onPrimary), for: .normal)
    retry.backgroundColor = colors.ui(colors.primary)
    back.setTitleColor(colors.ui(colors.selected), for: .normal)
  }

  private func buildScreen() {
    title.text = "Cannot reach the game"
    title.font = UIFontMetrics(forTextStyle: .title2).scaledFont(for: .systemFont(ofSize: 22, weight: .bold))
    title.adjustsFontForContentSizeCategory = true
    title.textAlignment = .center
    title.numberOfLines = 0

    detail.text = "Check your connection and try again."
    detail.font = UIFont.preferredFont(forTextStyle: .body)
    detail.adjustsFontForContentSizeCategory = true
    detail.textAlignment = .center
    detail.numberOfLines = 0

    retry.setTitle("Retry", for: .normal)
    retry.titleLabel?.font = UIFont.preferredFont(forTextStyle: .headline)
    retry.titleLabel?.adjustsFontForContentSizeCategory = true
    retry.layer.cornerRadius = 12
    retry.contentEdgeInsets = UIEdgeInsets(top: 12, left: 28, bottom: 12, right: 28)
    retry.accessibilityIdentifier = "load-retry"
    retry.addTarget(self, action: #selector(retryTapped), for: .touchUpInside)

    back.setTitle("Back to launcher", for: .normal)
    back.titleLabel?.font = UIFont.preferredFont(forTextStyle: .body)
    back.titleLabel?.adjustsFontForContentSizeCategory = true
    back.accessibilityIdentifier = "load-back"
    back.addTarget(self, action: #selector(backTapped), for: .touchUpInside)

    let stack = UIStackView(arrangedSubviews: [title, detail, retry, back])
    stack.axis = .vertical
    stack.alignment = .center
    stack.spacing = 14
    stack.setCustomSpacing(22, after: detail)
    stack.translatesAutoresizingMaskIntoConstraints = false
    screen.addSubview(stack)
    NSLayoutConstraint.activate([
      stack.centerYAnchor.constraint(equalTo: screen.centerYAnchor),
      stack.leadingAnchor.constraint(greaterThanOrEqualTo: screen.leadingAnchor, constant: 24),
      stack.trailingAnchor.constraint(lessThanOrEqualTo: screen.trailingAnchor, constant: -24),
      stack.centerXAnchor.constraint(equalTo: screen.centerXAnchor),
      stack.widthAnchor.constraint(lessThanOrEqualToConstant: 420),
    ])
  }

  /// Screenshot mode: the screen with no network and no load behind it.
  func showPreview() {
    previewing = true
    screen.isHidden = false
  }

  func showLoadingPreview() {
    previewing = true
    showIndicator()
  }

  /// Shows the floating bottom glass globe pill immediately (used on pull-to-refresh).
  func showLoadingNow() {
    if previewing { return }
    screen.isHidden = true
    revealWork?.cancel()
    showIndicator()
  }

  private func started() {
    if previewing { return }
    // A new attempt clears the old failure so a retry can show the spinner.
    screen.isHidden = true
    if !indicator.isHidden { return }
    hideIndicator()
    let reveal = DispatchWorkItem { [weak self] in
      guard let self, self.webView?.isLoading == true else { return }
      self.showIndicator()
    }
    revealWork = reveal
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.25, execute: reveal)
  }

  private func finished() {
    if previewing { return }
    hideIndicator()
    onSettled?()
  }

  private func failed(url: URL?, error: Error) {
    if previewing || NativeLoadDelegate.isIgnorable(error) { return }
    hideIndicator()
    // The launcher is bundled, so only a game page can be unreachable. The
    // failing URL is on the error for a provisional failure; webView.url may
    // still be the previous page.
    let failing = ((error as NSError).userInfo[NSURLErrorFailingURLErrorKey] as? URL) ?? url
    guard let failing, Self.isGamePage(failing) else { return }
    failedURL = failing
    screen.isHidden = false
    UIAccessibility.post(notification: .screenChanged, argument: screen)
  }

  static func isGamePage(_ url: URL) -> Bool {
    url.scheme == "https" && NativeNavController.gameHosts.contains((url.host ?? "").lowercased())
  }

  @objc private func retryTapped() {
    guard let webView else { return }
    screen.isHidden = true
    if let url = failedURL {
      webView.load(URLRequest(url: url))
    } else {
      webView.reload()
    }
  }

  @objc private func backTapped() {
    screen.isHidden = true
    onBack?()
  }
}

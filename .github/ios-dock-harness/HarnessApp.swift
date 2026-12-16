import UIKit
import WebKit

// A bare app around the real NativeNavController so the dock can be rendered
// and screenshotted on a simulator in a few minutes, without the Tauri build.
// It loads a stand-in game page into a WKWebView and attaches the dock the
// same way the plugin does. Launch with -AHDDockPreview <state>.
/// -AHDForceLandscape makes the harness landscape-only so the simulator
/// opens it on its side (simctl cannot rotate a running device).
final class HarnessController: UIViewController {
  override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
    ProcessInfo.processInfo.arguments.contains("-AHDForceLandscape") ? .landscape : .all
  }
}

/// Serves the app's bundled frontend to WebKit for Simulator-only captures.
final class HarnessAssets: NSObject, WKURLSchemeHandler {
  let directory: URL

  init(directory: URL) { self.directory = directory }

  func webView(_ webView: WKWebView, start task: WKURLSchemeTask) {
    guard let url = task.request.url else {
      task.didFailWithError(URLError(.badURL))
      return
    }
    let path = url.path.isEmpty || url.path == "/" ? "index.html" : String(url.path.dropFirst())
    let file = directory.appendingPathComponent(path).standardizedFileURL
    guard file.path.hasPrefix(directory.path + "/"), let data = try? Data(contentsOf: file) else {
      task.didFailWithError(URLError(.fileDoesNotExist))
      return
    }
    let types = [
      "html": "text/html", "js": "text/javascript", "css": "text/css",
      "png": "image/png", "svg": "image/svg+xml", "jpg": "image/jpeg",
      "gif": "image/gif", "woff2": "font/woff2",
    ]
    let headers = ["Content-Type": types[file.pathExtension] ?? "application/octet-stream",
                   "Access-Control-Allow-Origin": "*"]
    guard let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: headers) else {
      task.didFailWithError(URLError(.cannotDecodeContentData))
      return
    }
    task.didReceive(response)
    task.didReceive(data)
    task.didFinish()
  }

  func webView(_ webView: WKWebView, stop task: WKURLSchemeTask) {}
}

@main
final class HarnessDelegate: UIResponder, UIApplicationDelegate {
  var window: UIWindow?

  func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
    let window = UIWindow(frame: UIScreen.main.bounds)
    let controller = HarnessController()
    controller.view.backgroundColor = UIColor(red: 0x14 / 255, green: 0x14 / 255, blue: 0x1c / 255, alpha: 1)
    let configuration = WKWebViewConfiguration()
    let frontend = Bundle.main.url(forResource: "frontend", withExtension: nil)
    if let frontend {
      configuration.setURLSchemeHandler(HarnessAssets(directory: frontend.standardizedFileURL), forURLScheme: "tauri")
      configuration.userContentController.addUserScript(WKUserScript(source: """
        window.__ahdclientNativeTabs = true;
        window.__TAURI_EVENT_PLUGIN_INTERNALS__ = { unregisterListener() {} };
        window.__TAURI_INTERNALS__ = {
          transformCallback() { return 1; },
          unregisterCallback() {},
          async invoke(command) {
            if (command === 'get_briefing') {
              return { status: 'signed-out', updatedAt: Date.now(), profile: null, election: null, corporation: null };
            }
            if (command === 'get_push_status') {
              return { enabled: false, available: true, registered: false, permissionGranted: false, message: 'Sign in to get game alerts.' };
            }
            return null;
          },
        };
        """, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    }
    let web = WKWebView(frame: controller.view.bounds, configuration: configuration)
    web.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    web.isOpaque = false
    web.backgroundColor = .clear
    var rows = ""
    for index in 1...40 {
      rows += "<div class='row'><b>Senate bill \(index)</b><span>Vote closes in \(index) turns</span></div>"
    }
    let html = """
      <meta name='viewport' content='width=device-width, initial-scale=1'>
      <style>
        body { margin: 0; background: #1b1b26; color: #e8e8ee; font: 16px -apple-system; }
        h1 { margin: 0; padding: 70px 16px 12px; background: #23233a; }
        .row { display: flex; justify-content: space-between; padding: 14px 16px; border-bottom: 1px solid #2c2c3c; }
        span { color: #9a9ab0; }
      </style>
      <h1>Stand-in game page</h1>\(rows)
      """
    if frontend != nil, let home = URL(string: "tauri://localhost/") {
      web.load(URLRequest(url: home))
    } else {
      web.loadHTMLString(html, baseURL: URL(string: "https://ahousedividedgame.com/"))
    }
    controller.view.addSubview(web)
    window.rootViewController = controller
    window.makeKeyAndVisible()
    self.window = window
    NativeNavController.shared.attach(web)
    if frontend != nil {
      NativeAskController.shared.attach(web)
      if NativeAskPreview.requestedState() != nil {
        waitForCapture(web, controller: controller, selector: nil)
      } else if NativeDockPreview.requestedState() == "briefing" {
        waitForCapture(web, controller: controller, selector: ".briefing-intro .briefing-open")
      } else if NativeDockPreview.requestedState() == "settings" {
        waitForCapture(web, controller: controller, selector: ".client-settings-mobile .client-settings-dialog")
      } else if ["signedout", "loading"].contains(NativeDockPreview.requestedState() ?? "") {
        waitForCapture(web, controller: controller, selector: ".mobile-home-stage h1")
      }
    }
    return true
  }

  @MainActor
  private func waitForCapture(_ web: WKWebView, controller: UIViewController, selector: String?, attempt: Int = 0) {
    guard attempt < 80 else { return }
    let retry = {
      DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
        self.waitForCapture(web, controller: controller, selector: selector, attempt: attempt + 1)
      }
    }
    guard let selector else {
      if controller.presentedViewController?.viewIfLoaded?.window == nil { retry() }
      else { Self.markCaptureReady() }
      return
    }
    web.evaluateJavaScript("document.querySelector('\(selector)') !== null") { value, _ in
      if value as? Bool == true { Self.markCaptureReady() }
      else { retry() }
    }
  }

  private static func markCaptureReady() {
    guard let directory = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first else { return }
    try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    try? Data().write(to: directory.appendingPathComponent("ahd-design-ready"), options: .atomic)
  }
}

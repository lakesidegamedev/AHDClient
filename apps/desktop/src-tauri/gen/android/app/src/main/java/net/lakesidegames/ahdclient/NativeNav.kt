package net.lakesidegames.ahdclient

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/**
 * The phone dock, in place of the floating AHD button the site pages used to
 * carry: the game's own tabs (Company, State, Nation, Actions, More) as the
 * game describes them at /api/mobile-dock, plus the status strip (see
 * NativeDock). Signed out, offline or against an older game it falls back to
 * Game, Briefing, Ask and More. One WebView still shows everything; a tab is a
 * page in it, a menu sheet, or the native Ask sheet, and the dock follows
 * whatever page the WebView is on, however the player got there.
 *
 * This class owns what the dock shows (the model, which tab, the unread badge,
 * the status figures and when they refresh) and what a tap does. NativeDock
 * only draws and animates.
 */
class NativeNav(private val activity: MainActivity, private val webView: WebView) : NativeDock.Listener {

  companion object {
    private const val LAUNCHER = "http://tauri.localhost/"
    private const val SITE_HOSTS = "ahousedividedgame.com|www.ahousedividedgame.com|sandbox.ahousedividedgame.com"
    private const val SANDBOX_HOST = "sandbox.ahousedividedgame.com"

    /** What the preview shows behind the dock in place of a game page: plain, dark and labelled. */
    private const val PREVIEW_PAGE =
      "<html><body style=\"margin:0;height:100vh;display:flex;align-items:center;justify-content:center;" +
        "background:#0f1016;color:#71717a;font:14px sans-serif\">Game page (screenshot preview)</body></html>"

    /** Tells the game this build draws its own status and menu dock, so the page hides both. Added once the dock is on screen. */
    const val NATIVE_MARKER = "AHDClientNativeStatus/1"

    /** The timer, in ms. Foreground, tab return and turn events ask sooner (see FORCED_GAP_MS). */
    private const val STATUS_INTERVAL_MS = 120_000L

    /** Quiet periods between status fetches: the timer never goes under a minute. */
    private const val STATUS_GAP_MS = 60_000L
    private const val FORCED_GAP_MS = 5_000L

    /** Gives the game a moment to finish writing a turn before the figures are read. */
    private const val TURN_SETTLE_MS = 1_500L

    /**
     * Forwards the game's `ahd:turn-complete` event to native code. Guarded so
     * running it twice on one page (document start, then at attach) adds one listener.
     */
    private const val TURN_BRIDGE =
      "(function(){if(window.__ahdDockBridge)return;window.__ahdDockBridge=1;" +
        "window.addEventListener('ahd:page-alerts-changed',function(){try{ahdDock.postMessage('page-alerts-changed')}catch(e){}});" +
        "window.addEventListener('ahd:turn-complete',function(){try{ahdDock.postMessage('turn-complete')}catch(e){}});})();"

    /** What the WebView is showing. Ask never is: it is a sheet. */
    enum class Page { LAUNCHER, BRIEFING, SITE }

    fun pageOf(url: String?): Page? {
      val uri = url?.let { Uri.parse(it) } ?: return null
      val host = uri.host ?: return null
      if (uri.scheme == "http" && host == "tauri.localhost") {
        // The launcher marks its Briefing screen with #briefing (App.tsx).
        return if (uri.fragment == "briefing" || uri.getQueryParameter("screen") == "briefing") Page.BRIEFING
        else Page.LAUNCHER
      }
      if (uri.scheme != "https" || host !in SITE_HOSTS.split('|')) return null
      return Page.SITE
    }

    /** The first path segment ("state" for /state/NY), the unit the model refreshes on. */
    fun sectionOf(path: String?): String? = path?.trim('/')?.substringBefore('/')?.takeIf { it.isNotEmpty() }
  }

  private var palette = DockPalette.DEFAULT
  var dock = NativeDock(activity, this)
    private set
  private val handler = Handler(Looper.getMainLooper())
  private var lastGameUrl: String? = null

  private val searchReturn = SearchReturn()
  private var searchSheet: DockSearchSheet? = null
  private val recentPages = ArrayDeque<Pair<String, String>>()

  private fun forgetSearch() {
    searchReturn.clear()
    recentPages.clear()
    searchSheet?.dismiss()
    searchSheet = null
  }

  private fun recordRecentPage(path: String, title: String?) {
    if (path == "/" || path.startsWith("/login") || path.startsWith("/register") || path.startsWith("/banned")) return
    val safe = DockModel.safePath(path) ?: return
    val rawTitle = (title ?: "").trim()
    val cleaned = when {
      rawTitle.contains(" | ") -> rawTitle.substringBefore(" | ").trim()
      rawTitle.isNotEmpty() && rawTitle != "A House Divided" -> rawTitle
      else -> safe.trim('/').substringAfterLast('/').replace('-', ' ')
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }
    if (cleaned.isEmpty()) return
    recentPages.removeAll { it.second == safe }
    recentPages.addFirst(cleaned to safe)
    while (recentPages.size > 4) recentPages.removeLast()
  }

  /** Loading bar and the cannot-reach-the-game screen, drawn just under the dock. */
  private val chrome = LoadChrome(activity, webView) { backToLauncher() }

  private fun backToLauncher() {
    webView.loadUrl(LAUNCHER)
  }

  private var lastInsetPx = -1
  private var lastInsetUrl: String? = null

  /**
   * Sends the page's bottom inset to the game so content clears the floating
   * dock while still showing behind and around it.
   */
  private fun syncPageInset() {
    val currentUrl = webView.url
    if (pageOf(currentUrl) != Page.SITE) return
    val px = dock.pageInset()
    if (px == lastInsetPx && currentUrl == lastInsetUrl) return
    lastInsetPx = px
    lastInsetUrl = currentUrl
    val js = "(function(){var d=window.devicePixelRatio||1;document.documentElement.style.setProperty('--native-dock-height',($px/d)+'px')})()"
    webView.evaluateJavascript(js, null)
  }

  /**
   * Opens a game page in place through the page's router when the bridge is
   * ready, so the game does not reload and flash its loading screen. A full
   * load is the fallback on the first entry or an older page.
   */
  private fun openGame(url: String) {
    val target = Uri.parse(url)
    val current = webView.url?.let { Uri.parse(it) }
    val encodedPath = target.encodedPath ?: "/"
    if (current != null && pageOf(webView.url) == Page.SITE && current.host == target.host && !encodedPath.startsWith("/api/")) {
      val path = encodedPath +
        (target.encodedQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: "") +
        (target.encodedFragment?.takeIf { it.isNotEmpty() }?.let { "#$it" } ?: "")
      val script = "(function(){try{return !!(window.__ahdNavigate&&window.__ahdNavigate(${JSONObject.quote(path)}))}catch(e){return false}})()"
      webView.evaluateJavascript(script) { ok ->
        if (ok != "true") webView.loadUrl(url)
      }
    } else {
      webView.loadUrl(url)
    }
  }

  private var page: Page? = null
  private var tabId: String? = null
  private var onInbox = false
  private var section: String? = null
  private var inboxVisitedAt = 0L
  private var ticks = 0
  private var previewing = false
  /** The game path on screen while the app is in front, for alerts: none is raised for the page being read. */
  @Volatile private var viewingPath: String? = null

  // What the dock knows, all in memory: disk and network are read on worker threads only.
  private var identity: String? = null
  private var checkedAccount = false
  private var locale: String? = null
  private var shownTextLocale: String? = null

  /** The country the page on screen is about (Nation follows it), or null for the home nation. */
  private var country: String? = null

  /** On a sign-in, registration or sign-out page. */
  private var authPage = false

  /** On the sandbox site: its pages are not the live account's, so the dock shows the fallback tabs. */
  private var sandbox = false

  /** The game's models (without the app section) for this account, by [DockKey.sub]. */
  private val models = HashMap<String, DockModel>()
  private var statusNow: DockStatus? = null
  private var inboxNow: Pair<Int, Long>? = null

  private var fetching: DockKey? = null
  private var refreshAgain = false
  private val lastFetch = HashMap<DockKey, Long>()
  private var statusFetchedAt = 0L
  private var appliedModel: DockModel = DockModel.fallback(false)

  private val follow = object : Runnable {
    override fun run() {
      CompanionSafety.run("dock follow") {
        // Every tick, and cheap (no disk): a sign-out, account switch or language change shows at once.
        checkAccount()
        followPage()
        if (ticks++ % 20 == 0) showStatus()
      }
      handler.postDelayed(this, 500)
    }
  }
  private val fetch = object : Runnable {
    override fun run() {
      CompanionSafety.run("dock status fetch") { requestRefresh(force = false) }
      handler.postDelayed(this, STATUS_INTERVAL_MS)
    }
  }

  fun attach() {
    val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
    if (chrome.parent == null) {
      // Under the dock, over the page; it follows the WebView's margins (so it ends where the dock begins).
      content.addView(chrome, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
      webView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> CompanionSafety.run("load chrome layout") { chrome.syncTo(webView) } }
      CompanionSafety.run("load watching client") { watchLoads() }
    }
    if (dock.parent == null) {
      // A transparent overlay: only the dock surface takes touches.
      content.addView(dock, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT, Gravity.BOTTOM))
      // Silences the floating AHD button mobile.rs keeps as a fallback for a
      // bar that never attached. A WebView too old for document-start scripts
      // shows both, which still leaves every action reachable.
      val flag = "window.__ahdclientNativeTabs = true;"
      val supportsScripts = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
      if (supportsScripts) {
        // The launcher reads the flag too, to drop its own Briefing and Ask
        // buttons while the dock shows them.
        WebViewCompat.addDocumentStartJavaScript(
          webView, flag, SITE_HOSTS.split('|').map { "https://$it" }.toSet() + "http://tauri.localhost"
        )
      }
      webView.evaluateJavascript(flag, null)
      CompanionSafety.run("dock turn bridge") { installTurnBridge(supportsScripts) }
      // Only now that the dock is on screen does the page learn to hide its own status bar and menu.
      CompanionSafety.run("dock user agent marker") { markUserAgent() }
    }
    ViewCompat.requestApplyInsets(webView)
  }

  /**
   * Puts the loading bar and the cannot-reach screen in front of the client the WebView already has.
   * That client (the app's navigation, request and script handling) is called first for everything.
   */
  private fun watchLoads() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_WEB_VIEW_CLIENT)) return
    val current = WebViewCompat.getWebViewClient(webView)
    if (current is LoadWatchingClient) return
    chrome.onPageFinished = { syncPageInset() }
    webView.setWebViewClient(LoadWatchingClient(current, chrome))
  }

  /**
   * Appends the native-dock marker to the WebView's user agent. A game page
   * that is already open was served without it, so it is reloaded once.
   */
  private fun markUserAgent() {
    val settings = webView.settings
    val agent = settings.userAgentString ?: ""
    if (agent.contains(NATIVE_MARKER)) return
    settings.userAgentString = "$agent $NATIVE_MARKER"
    if (pageOf(webView.url) == Page.SITE) webView.reload()
  }

  /**
   * The game page tells native code when a turn finished so the figures refresh
   * at once. A message listener, not a JavaScript interface: it answers only
   * to the game's own https pages.
   */
  private fun installTurnBridge(supportsScripts: Boolean) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
    val origins = SITE_HOSTS.split('|').map { "https://$it" }.toSet()
    WebViewCompat.addWebMessageListener(webView, "ahdDock", origins) { _, message, _, isMainFrame, _ ->
      if (isMainFrame && pageOf(webView.url) == Page.SITE) {
        DockPalette.parse(message.data)?.let { next ->
          CompanionSafety.run("dock theme") { applyPalette(next) }
        }
      }
      if (isMainFrame && message.data == "page-alerts-changed") {
        currentKey()?.let { lastFetch.remove(it) }
        if (fetching != null) refreshAgain = true else requestRefresh(force = false)
      }
      if (isMainFrame && message.data == "turn-complete") {
        handler.postDelayed({ CompanionSafety.run("dock turn refresh") { requestRefresh(force = true) } }, TURN_SETTLE_MS)
      }
    }
    if (supportsScripts) WebViewCompat.addDocumentStartJavaScript(webView, TURN_BRIDGE, origins)
    webView.evaluateJavascript(TURN_BRIDGE + "window.dispatchEvent(new Event('ahd:dock-ready'));", null)
  }

  fun resume() {
    CompanionSafety.run("dock model cache") {
      val first = !checkedAccount
      checkAccount()
      // Back in the app: read the saved models and figures once, off the UI thread (the first check already did).
      if (!first) identity?.let { loadCaches(it) }
    }
    handler.removeCallbacks(follow)
    handler.removeCallbacks(fetch)
    handler.post(follow)
    net.lakesidegames.briefing.NativePush.holdBack = { href -> AlertsPolicy.isViewing(href, viewingPath) }
    handler.post { CompanionSafety.run("alerts viewing") { updateViewing() } }
    // Coming back to the app is a reason to look again, without waiting for the timer.
    handler.post { CompanionSafety.run("dock foreground refresh") { requestRefresh(force = true) } }
    handler.postDelayed(fetch, STATUS_INTERVAL_MS)
    dock.resume()
  }

  fun pause() {
    viewingPath = null
    handler.removeCallbacks(follow)
    handler.removeCallbacks(fetch)
    dock.pause()
    CompanionSafety.run("last page save") { saveLastPage() }
  }

  /**
   * Remembers the live game page on screen for the next launch (the shared open-into-the-game
   * code restores it). Only for a signed-in player on a page worth returning to; a sign-in or
   * sign-out page, the sandbox or the launcher leave the saved page alone, and signing out
   * forgets it. The file is written off the UI thread.
   */
  private fun saveLastPage() {
    if (previewing) return
    val context = activity.applicationContext
    val account = BriefingWidgets.identity()
    if (account == null) {
      if (checkedAccount) Thread { LastGame.clear(context) }.start()
      return
    }
    val path = LastGame.pathToSave(webView.url) ?: return
    Thread { CompanionSafety.run("last page write") { LastGame.save(context, path, account) } }.start()
  }

  private fun applyPalette(next: DockPalette) {
    if (palette == next) return
    palette = next
    activity.window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(next.page))
    activity.findViewById<View>(android.R.id.content)?.setBackgroundColor(next.page)
    webView.setBackgroundColor(next.page)
    val bars = androidx.core.view.WindowCompat.getInsetsController(activity.window, webView)
    bars.isAppearanceLightStatusBars = next.light
    bars.isAppearanceLightNavigationBars = next.light
    chrome.applyPalette(next)
    rebuildDock()
  }

  /**
   * The text size, display size or layout direction changed. The dock reads those once when it
   * is built, so build a new one with the same state; the page itself is left alone.
   */
  fun rebuildDock() {
    val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
    val old = dock
    if (old.parent == null) return
    old.closeSheet(animate = false)
    old.pause()
    content.removeView(old)
    dock = NativeDock(activity, this, palette)
    content.addView(dock, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
      ViewGroup.LayoutParams.MATCH_PARENT, Gravity.BOTTOM))
    dock.resume()
    applyModel()
    showStatus()
    if (!previewing) dock.showSelected(tabId, animate = false)
    ViewCompat.requestApplyInsets(webView)
  }

  /** The window changed size: rotation, split screen, folding. */
  fun windowChanged() { dock.onWindowChanged() }

  /** A hardware keyboard shortcut. Returns whether it was handled. */
  fun shortcut(action: DockShortcuts.Action): Boolean {
    if (dock.parent == null || previewing) return false
    return when (action) {
      is DockShortcuts.Action.Tab -> dock.pressTab(action.index)
      DockShortcuts.Action.Ask -> { net.lakesidegames.briefing.NativeAskController.present(); true }
      DockShortcuts.Action.Reload -> { webView.reload(); true }
      DockShortcuts.Action.Back -> if (webView.canGoBack()) { webView.goBack(); true } else false
    }
  }

  /** Called from the WebView's insets listener; returns the dock's collapsed height. */
  fun layout(left: Int, top: Int, right: Int, bottom: Int, keyboard: Boolean): Int {
    if (dock.parent == null) return 0
    return dock.fit(left, top, right, bottom, keyboard)
  }

  /**
   * `ahdclient://dock?preview=collapsed|expanded|state|more|signedout|launcher|off`
   * shows the dock with the canned game model and canned figures, no network,
   * so a reviewer or CI can capture each state ("launcher" is the launcher
   * screen, where the status strip stays hidden). A tab tap ends it. Only
   * debug and CI builds accept the link (MainActivity); store builds ignore it.
   */
  fun preview(mode: String) {
    val showLight = mode == "light"
    val sample = if (showLight) DockPalette.parse("theme-v1:Lf8fafcffffffe2e8f00f172a4755695b4bdbffffff5b4bdb15803db91c1c") else null
    val changeTheme = palette.light != showLight
    applyPalette(sample ?: DockPalette.DEFAULT)
    if (mode == "off") {
      previewing = false
      dock.closeSheet(animate = false)
      applyModel()
      showStatus()
      return
    }
    previewing = true
    dock.closeSheet(animate = false)
    // Show the dock over the kind of page it belongs to: a game page (a small local placeholder, no
    // network), or the launcher.
    if (mode == "launcher" && page == Page.SITE) webView.loadUrl(LAUNCHER)
    else if (mode != "launcher" && (page != Page.SITE || changeTheme)) {
      val base = "${BriefingWidgets.ORIGIN}/preview"
      val html = if (showLight) PREVIEW_PAGE.replace("#0f1016", "#f8fafc").replace("#71717a", "#475569") else PREVIEW_PAGE
      webView.loadDataWithBaseURL(base, html, "text/html", "UTF-8", base)
    }
    if (mode == "signedout") {
      dock.setModel(DockModel.fallback(false))
      dock.setInboxBadge(0)
      dock.setStatus(null)
      dock.setStripAllowed(false)
      dock.showSelected("app-game", animate = false)
      return
    }
    val fixture = DockModel.fixture()
    dock.setModel(fixture)
    dock.setStatus(DockStatus.preview(System.currentTimeMillis()))
    dock.setInboxBadge(3)
    // The same rule the live dock applies: the strip belongs to game pages, not the launcher.
    dock.setStripAllowed(DockRouting.stripAllowed(onGamePage = mode != "launcher", signedIn = true, authPage = false, sandbox = false))
    dock.showSelected(if (mode == "launcher") "more" else "state", animate = false)
    when (mode) {
      "expanded" -> dock.setExpanded(true, animate = false)
      "state" -> dock.openMenu("state", animate = false)
      "more", "light" -> dock.openMenu("more", animate = false)
      // Design review only: the one-time sheet over the dock, buttons inert.
      "alerts" -> NativeAlerts.present(activity, AlertsPolicy.Mode.ASK, preview = true)
      // Design review only: the manager sheet with the turn reminder switch on, inert.
      "reminder" -> NativeAlerts.present(activity, AlertsPolicy.Mode.ON, preview = true)
    }
  }

  // ---- NativeDock.Listener ---------------------------------------------------

  override fun onTab(tab: DockTab, again: Boolean) {
    endPreview()
    CompanionSafety.run("dock ${tab.label}") {
      val site = siteOrigin()
      when {
        tab.app == AppAction.BRIEFING -> if (!again) { webView.loadUrl("$LAUNCHER?screen=briefing") }
        tab.app == AppAction.ASK -> net.lakesidegames.briefing.NativeAskController.present()
        tab.id == "app-game" && BriefingWidgets.identity() == null -> {
          if (pageOf(webView.url) != Page.LAUNCHER) webView.loadUrl(LAUNCHER)
        }
        // Back to the page the player was last reading; tapping Game again goes to the site's home page.
        tab.id == "app-game" -> openGame(if (again) "$site/" else lastGameUrl ?: "$site/")
        tab.href != null -> DockModel.safePath(tab.href)?.let { openGame(site + it) }
      }
    }
  }

  override fun onOpenLink(link: DockLink) {
    endPreview()
    CompanionSafety.run("dock link ${link.id}") {
      val site = siteOrigin()
      when {
        link.app == AppAction.BRIEFING -> { webView.loadUrl("$LAUNCHER?screen=briefing") }
        link.app == AppAction.INBOX -> openGame("$site/notifications")
        link.app == AppAction.ALERTS -> NativeAlerts.showManager(activity)
        link.app == AppAction.UPDATE -> AppUpdate.available(activity)?.let { AppUpdate.installOrOpen(activity, it) }
        link.app == AppAction.ASK -> net.lakesidegames.briefing.NativeAskController.present()
        link.app == AppAction.LAUNCHER -> { webView.loadUrl(LAUNCHER) }
        link.app == AppAction.SETTINGS -> { webView.loadUrl("$LAUNCHER?screen=settings") }
        // Wiki, Discord, Patreon, support mail: outside the game WebView, never loaded in it.
        link.external -> openExternal(link.href)
        else -> DockModel.safePath(link.href)?.let { openGame(site + it) }
      }
    }
  }

  /** Browser (or the mail app) for an allow-listed outside address; the check runs again here, at the last step. */
  private fun openExternal(href: String?) {
    val safe = DockModel.safeExternal(href) ?: return
    val uri = Uri.parse(safe)
    val intent = if (uri.scheme == "mailto") Intent(Intent.ACTION_SENDTO, uri)
    else Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
    try {
      activity.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
      android.app.AlertDialog.Builder(activity).setTitle(Texts.s(R.string.link_unavailable))
        .setMessage(safe)
        .setPositiveButton(android.R.string.copy) { _, _ ->
          activity.getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText("Link", safe))
        }
        .setNegativeButton(android.R.string.cancel, null).show()
    }
  }

  override fun onSearch() {
    endPreview()
    val origin = siteOrigin()
    val account = identity
    searchSheet?.dismiss()
    searchSheet = DockSearchSheet(activity, origin, palette, searchReturn.take(SystemClock.elapsedRealtime()),
      recentPages = recentPages.toList(),
      remember = { term ->
        if (accountLive() && account == identity && siteOrigin() == origin) {
          searchReturn.save(term, SystemClock.elapsedRealtime())
        }
      },
      open = ::onOpenPath,
      onClose = { searchSheet = null },
      allResults = { query ->
        val uri = Uri.parse(origin).buildUpon().path("/search").appendQueryParameter("q", query).build()
        openGame(uri.toString())
      })
    searchSheet?.show()
  }

  override fun onOpenPath(path: String) {
    endPreview()
    CompanionSafety.run("dock status link") {
      val safe = BriefingWidgets.gamePath(path) ?: return@run
      openGame(siteOrigin() + safe)
    }
  }

  override fun onCollapsedHeightChanged() {
    ViewCompat.requestApplyInsets(webView)
    syncPageInset()
  }

  override fun onExpandedChanged(expanded: Boolean) {
    // An open sheet is modal for TalkBack: the page behind it is not reachable until it closes.
    webView.importantForAccessibility =
      if (expanded) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    activity.onDockExpanded(expanded)
    if (expanded) requestRefresh(force = true)
  }

  override fun onTurnDue() {
    if (!previewing) requestRefresh(force = true)
  }

  private fun endPreview() {
    if (!previewing) return
    previewing = false
    applyModel()
    showStatus()
  }

  // ---- pages -----------------------------------------------------------------

  /** The sandbox keeps its own pages while the player is in it. */
  private fun siteOrigin(): String {
    val host = webView.url?.let { Uri.parse(it).host }
    return if (host == SANDBOX_HOST) "https://$host" else BriefingWidgets.ORIGIN
  }

  /** The tab the page on screen belongs to, in the model now showing. */
  private fun tabFor(page: Page, path: String?): String? {
    val model = appliedModel
    val more = model.tabs.firstOrNull { it.sheet == "more" }?.id
    val briefing = model.tabs.firstOrNull { it.app == AppAction.BRIEFING }?.id
    return when (page) {
      Page.LAUNCHER -> if (identity == null) model.tabs.firstOrNull { it.id == "app-game" }?.id ?: more else more
      Page.BRIEFING -> briefing ?: more
      Page.SITE -> {
        val claimed = model.activeTab(path)
        // The Inbox moved into More; keep More lit there unless the game claims the page.
        if (path?.trimEnd('/') == "/notifications" && (claimed == null || claimed.id == "app-game")) more else claimed?.id
      }
    }
  }

  private fun followPage() {
    val url = webView.url
    val now = pageOf(url) ?: return
    if (now != Page.SITE) applyPalette(DockPalette.DEFAULT)
    val uri = if (now == Page.SITE) Uri.parse(url) else null
    val path = uri?.path
    if (now == Page.SITE) lastGameUrl = url
    val nextSandbox = uri?.host == SANDBOX_HOST
    val nextAuth = now == Page.SITE && DockRouting.isAuthPath(path)
    val nextCountry = if (now == Page.SITE && !nextAuth) DockRouting.countryOf(path) else null
    val authChanged = nextAuth != authPage
    val sandboxChanged = nextSandbox != sandbox
    val countryChanged = nextCountry != country
    if (sandboxChanged || nextAuth && authChanged) forgetSearch()
    authPage = nextAuth
    sandbox = nextSandbox
    country = nextCountry
    // Signing in or out: the previous account's tabs are gone at once, and so is what was saved for it.
    if (authChanged && nextAuth) dropAccountModels()
    val tab = tabFor(now, path)
    val inbox = now == Page.SITE && path?.trimEnd('/') == "/notifications"
    val moved = now != page || tab != tabId || inbox != onInbox || authChanged || sandboxChanged || countryChanged
    if (!moved) return
    val leftInbox = onInbox && !inbox
    val returned = now == Page.SITE && page != null && page != Page.SITE
    val newSection = now == Page.SITE && sectionOf(path) != section
    page = now
    onInbox = inbox
    if (now == Page.SITE) section = sectionOf(path)
    if (authChanged || sandboxChanged || countryChanged) {
      // A different set of tabs may apply (fallback on sign-in pages and the sandbox, another country's Nation).
      applyModel()
    }
    tabId = tabFor(now, path)
    // The player just read the inbox, came back to the game, or finished signing in: look again.
    if (leftInbox || returned || (authChanged && !nextAuth)) {
      handler.post { CompanionSafety.run("dock status fetch") { requestRefresh(force = true) } }
    } else if (countryChanged) {
      // Nation follows the page; throttled per country.
      handler.post { CompanionSafety.run("dock country refresh") { requestRefresh(force = false) } }
    } else if (newSection) {
      // A new part of the game can mean a different state or company in the tabs; throttled to once a minute.
      handler.post { CompanionSafety.run("dock section refresh") { requestRefresh(force = false) } }
    }
    updateViewing()
    if (now == Page.SITE && path != null && !inbox) {
      recordRecentPage(path, webView.title)
    }
    if (inbox && !leftInbox) inboxVisitedAt = System.currentTimeMillis()
    if (!previewing) dock.showSelected(tabId)
    showStatus()
  }

  // ---- the model ---------------------------------------------------------------

  /** What a dock request would be for right now, or null when signed out. */
  private fun currentKey(): DockKey? = identity?.let { DockKey(it, locale, country) }

  /**
   * The game's model for the page on screen. While another country's tabs are
   * still loading, the last model in the same language stays; a model in
   * another language never does.
   */
  private fun gameModelNow(): DockModel? {
    val key = currentKey() ?: return null
    models[key.sub]?.let { return it }
    return models[DockKey.sub(key.locale, null)]
      ?: models.entries.firstOrNull { it.key.startsWith("${key.locale ?: "-"}|") }?.value
  }

  /** The player is signed in, on the live game, and not on a sign-in page. */
  private fun accountLive() = identity != null && !authPage && !sandbox

  private fun dropAccountModels() {
    models.clear()
    val context = activity.applicationContext
    Thread { DockModelStore.clear(context) }.start()
  }

  /**
   * A sign-in, sign-out, account switch or language change: start from what is
   * cached for that account (read on a worker), or the fallback, and look
   * again. Only reads the cookies, so it is cheap enough for every tick.
   */
  private fun checkAccount() {
    val nowId = BriefingWidgets.identity()
    val cookieLocale = DockModelStore.locale()
    val nowLocale = if (nowId == null) null else cookieLocale
    val accountChanged = !checkedAccount || nowId != identity
    // The app's own words follow the game's language, signed in or not.
    Texts.use(cookieLocale)
    if (!accountChanged && nowLocale == locale) {
      if (cookieLocale != shownTextLocale) { shownTextLocale = cookieLocale; applyModel(); showStatus() }
      return
    }
    shownTextLocale = cookieLocale
    checkedAccount = true
    if (accountChanged) {
      forgetSearch()
      if (identity != null) {
        lastGameUrl = null
        webView.clearHistory()
      }
    }
    identity = nowId
    locale = nowLocale
    if (accountChanged) {
      models.clear()
      statusNow = null
      inboxNow = null
      if (nowId == null) dropAccountModels() else loadCaches(nowId)
    }
    applyModel()
    showStatus()
    // Signed out or switched account: no reminder for the old one stays pending.
    if (accountChanged) CompanionSafety.run("turn reminder") { syncReminder() }
    // A different account, or language, has not fetched yet: look now.
    if (nowId != null) handler.post { CompanionSafety.run("dock account refresh") { requestRefresh(force = true) } }
  }

  /** Reads the saved models and the last status snapshot off the UI thread, then shows them. */
  private fun loadCaches(forIdentity: String) {
    val context = activity.applicationContext
    Thread {
      val saved = DockModelStore.cachedAll(context, forIdentity)
      val snapshot = readSnapshot(context)
      handler.post {
        if (identity != forIdentity) return@post
        for ((key, model) in saved) models.putIfAbsent(key, model)
        if (snapshot != null) {
        if (snapshot.first != null || identity == null) statusNow = snapshot.first
        if (snapshot.second != null || identity == null) inboxNow = snapshot.second
      }
        CompanionSafety.run("dock cache show") { applyModel(); showStatus() }
      }
    }.start()
  }

  /** The widgets' last status snapshot as dock figures plus the inbox count. Reads the file: worker threads only. */
  private fun readSnapshot(context: android.content.Context): Pair<DockStatus?, Pair<Int, Long>?>? =
    CompanionSafety.get("dock snapshot read", null as Pair<DockStatus?, Pair<Int, Long>?>?) {
      Pair(DockStatus.from(BriefingWidgets.snapshot(context)), BriefingWidgets.inbox(context))
    }

  private fun applyModel() {
    if (previewing) return
    val live = accountLive()
    val update = AppUpdate.available(activity)?.versionName
    val next = (if (live) gameModelNow() else null)?.withApp(live, update) ?: DockModel.fallback(live, update)
    appliedModel = next
    dock.setModel(next)
    // The tab list can change under the page: pick the matching tab again.
    val url = webView.url
    val shown = pageOf(url)
    if (shown != null) {
      tabId = tabFor(shown, if (shown == Page.SITE) Uri.parse(url).path else null)
      dock.showSelected(tabId, animate = false)
    }
  }

  // ---- status ------------------------------------------------------------------

  /**
   * Fetch the dock model for the page on screen (and, at most once a minute,
   * the status figures through the widgets' own request), then redraw from
   * memory. Never on the UI thread, never twice at once, and a model is not
   * asked for again within a minute (5 seconds when something just happened).
   */
  private fun requestRefresh(force: Boolean) {
    if (previewing || sandbox || authPage) return
    val key = currentKey() ?: return
    val running = fetching
    if (running != null) {
      // A different country or language than the one in flight: go again when it lands.
      if (running != key) refreshAgain = true
      return
    }
    val now = SystemClock.elapsedRealtime()
    val gap = if (force) FORCED_GAP_MS else STATUS_GAP_MS
    val last = lastFetch[key]
    if (last != null && now - last < gap) return
    val statusDue = statusFetchedAt == 0L || now - statusFetchedAt >= gap
    fetching = key
    lastFetch[key] = now
    if (statusDue) statusFetchedAt = now
    val context = activity.applicationContext
    Thread {
      var fetched: DockModelStore.Fetched? = null
      var snapshot: Pair<DockStatus?, Pair<Int, Long>?>? = null
      try {
        if (statusDue) BriefingWidgets.refresh(context)
        fetched = DockModelStore.refresh(context, key)
        snapshot = readSnapshot(context)
      } finally {
        handler.post { CompanionSafety.run("dock status show") { refreshed(key, fetched, snapshot) } }
      }
    }.start()
  }

  private fun refreshed(key: DockKey, fetched: DockModelStore.Fetched?, snapshot: Pair<DockStatus?, Pair<Int, Long>?>?) {
    fetching = null
    // The player signed out or switched while the request was out: say nothing about the new session.
    if (identity == key.identity) {
      when (fetched?.outcome) {
        DockModelStore.Outcome.UPDATED, DockModelStore.Outcome.UNCHANGED -> fetched.model?.let { models[key.sub] = it }
        DockModelStore.Outcome.SIGNED_OUT, DockModelStore.Outcome.UNAVAILABLE -> models.clear()
        // Offline or a server error keeps the last good model on screen.
        DockModelStore.Outcome.FAILED, null -> Unit
      }
      if (snapshot != null) {
        if (snapshot.first != null || identity == null) statusNow = snapshot.first
        if (snapshot.second != null || identity == null) inboxNow = snapshot.second
      }
      applyModel()
      showStatus()
      CompanionSafety.run("alerts offer") { offerAlerts() }
      CompanionSafety.run("turn reminder") { syncReminder() }
    }
    if (refreshAgain) {
      refreshAgain = false
      requestRefresh(force = false)
    }
  }

  /** Records the page on screen and takes alerts about it off the shade. Main thread only. */
  private fun updateViewing() {
    val url = webView.url
    val path = if (!previewing && pageOf(url) == Page.SITE) Uri.parse(url).let { u ->
      (u.encodedPath ?: "/") + (u.encodedQuery?.let { "?$it" } ?: "")
    } else null
    viewingPath = path
    if (path != null && !authPage) {
      val context = activity.applicationContext
      net.lakesidegames.briefing.NativePush.clearShown(context) { href -> AlertsPolicy.isViewing(href, path) }
    }
  }

  /** The first signed-in status load on a game page is the moment to ask about alerts, once. */
  private fun offerAlerts() {
    if (previewing || !accountLive() || page != Page.SITE || statusNow == null) return
    NativeAlerts.askOnce(activity, signedIn = true, statusLoaded = true, onGamePage = true)
  }

  /** Keeps the turn reminder matched to the next-turn time held in memory. */
  private fun syncReminder() {
    if (previewing) return
    NativeAlerts.syncReminder(activity.applicationContext, accountLive(), if (accountLive()) statusNow else null)
  }

  /** Redraws the dock from the figures held in memory. Cheap; safe to call often. */
  private fun showStatus() {
    if (previewing) return
    val signedIn = identity != null
    dock.setStatus(if (signedIn) statusNow else null)
    dock.setStripAllowed(DockRouting.stripAllowed(page == Page.SITE, signedIn, authPage, sandbox))
    // The Inbox badge on More is suppressed on game pages where the top web
    // bar bell already shows the unread count.
    val unread = inboxNow?.first ?: 0
    val fresh = (inboxNow?.second ?: 0L) > inboxVisitedAt
    dock.setInboxBadge(if (accountLive() && unread > 0 && fresh && !onInbox && page != Page.SITE) unread else 0)
  }
}

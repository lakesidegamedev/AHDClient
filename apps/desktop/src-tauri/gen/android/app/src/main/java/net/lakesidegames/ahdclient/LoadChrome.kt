package net.lakesidegames.ahdclient

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A thin layer over the game WebView: a 2 dp loading bar along the bottom edge of the page (just
 * above the dock) and a "Cannot reach the game" screen over the page when it fails to load. It
 * sits exactly where the WebView does and takes no touches except on the screen's own buttons.
 */
class LoadChrome(context: Context, private val webView: WebView, private val onBack: () -> Unit) : FrameLayout(context) {

  private val handler = Handler(Looper.getMainLooper())
  private val density = context.resources.displayMetrics.density
  private var failedUrl: String? = null
  private var loading = false
  private var loadingStartedAt = 0L
  /** True while the page being loaded is a game page, the only place the bar belongs. */
  var onGamePage = false

  private val primary = Color.rgb(0x4F, 0x46, 0xE5)
  private val ink = Color.rgb(0xA5, 0xB4, 0xFC)
  private val bar = object : View(context) {
    private val paint = Paint().apply { color = primary }
    override fun onDraw(canvas: Canvas) {
      canvas.drawRect(0f, 0f, LoadRules.barFill(webView.progress, width).toFloat(), height.toFloat(), paint)
    }
  }
  private val screen = LinearLayout(context)
  private val screenTexts = ArrayList<Pair<TextView, Int>>()
  private val indicator = LinearLayout(context)
  private val openingLabel = TextView(context)
  private val orbit = object : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    override fun onDraw(canvas: Canvas) {
      canvas.drawCircle(width / 2f, height / 8f, dp(2).toFloat(), paint)
    }
  }
  private var spin: ObjectAnimator? = null

  private val poll = object : Runnable {
    override fun run() {
      refresh()
      if (loading) handler.postDelayed(this, 100)
    }
  }

  init {
    // Never in the way of the page or the dock beneath the screen's own buttons.
    isClickable = false
    visibility = GONE
    addView(bar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (2 * density).toInt().coerceAtLeast(2), Gravity.BOTTOM))
    bar.visibility = GONE
    installIndicator()
    buildScreen(context)
    addView(screen, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    screen.visibility = GONE
  }

  private fun dp(v: Int) = (v * density).toInt()

  private fun installIndicator() {
    val globe = object : View(context) {
      private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink
        style = Paint.Style.STROKE
        strokeWidth = density
      }
      override fun onDraw(canvas: Canvas) {
        val size = width.toFloat()
        val center = size / 2f
        val radius = size * 0.375f
        canvas.drawCircle(center, center, radius, paint)
        canvas.drawOval(center - size / 6f, center - radius, center + size / 6f, center + radius, paint)
        canvas.drawLine(center - radius, center, center + radius, center, paint)
      }
    }
    val glyph = FrameLayout(context).apply {
      addView(globe, LayoutParams(dp(24), dp(24)))
      addView(orbit, LayoutParams(dp(24), dp(24)))
      importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    openingLabel.apply {
      setTextColor(Color.WHITE)
      textSize = 13f
      setPaddingRelative(dp(8), 0, 0, 0)
    }
    indicator.apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(12), dp(7), dp(12), dp(7))
      background = GradientDrawable().apply {
        setColor(Color.rgb(0x1D, 0x1D, 0x2A))
        setStroke(dp(1).coerceAtLeast(1), Color.argb(90, 0xA5, 0xB4, 0xFC))
        cornerRadius = dp(19).toFloat()
      }
      accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
      addView(glyph, LinearLayout.LayoutParams(dp(24), dp(24)))
      addView(openingLabel)
      visibility = GONE
    }
    addView(indicator, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
      Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(16) })
  }

  private fun showIndicator() {
    indicator.visibility = VISIBLE
    val animate = runCatching {
      Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(true)
    if (animate) {
      spin = ObjectAnimator.ofFloat(orbit, View.ROTATION, 0f, 360f).apply {
        duration = 1650
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        start()
      }
    }
  }

  private fun hideIndicator() {
    spin?.cancel()
    spin = null
    orbit.rotation = 0f
    indicator.visibility = GONE
  }

  private fun buildScreen(context: Context) {
    screen.orientation = LinearLayout.VERTICAL
    screen.gravity = Gravity.CENTER
    screen.setBackgroundColor(Color.parseColor("#14141C"))
    screen.isClickable = true
    screen.setPadding(dp(32), dp(32), dp(32), dp(32))
    val title = TextView(context).apply {
      text = Texts.s(LoadRules.TITLE)
      setTextColor(Color.parseColor("#F4F4F5"))
      textSize = 20f
      typeface = Typeface.DEFAULT_BOLD
      gravity = Gravity.CENTER
    }
    val detail = TextView(context).apply {
      text = Texts.s(LoadRules.DETAIL)
      setTextColor(Color.parseColor("#A1A1AA"))
      textSize = 15f
      gravity = Gravity.CENTER
      setPadding(0, dp(8), 0, dp(24))
    }
    val retry = Button(context).apply {
      text = Texts.s(LoadRules.RETRY)
      isAllCaps = false
      setTextColor(Color.WHITE)
      background = GradientDrawable().apply { setColor(primary); cornerRadius = dp(10).toFloat() }
      minimumWidth = dp(200)
      minimumHeight = dp(48)
      setOnClickListener { retryNow() }
    }
    val back = Button(context).apply {
      text = Texts.s(LoadRules.BACK)
      isAllCaps = false
      setTextColor(Color.parseColor("#E4E4E7"))
      background = null
      minimumHeight = dp(48)
      setOnClickListener { CompanionSafety.run("offline back to launcher") { hideError(); onBack() } }
    }
    screenTexts.addAll(listOf(title to LoadRules.TITLE, detail to LoadRules.DETAIL, retry to LoadRules.RETRY, back to LoadRules.BACK))
    screen.addView(title)
    screen.addView(detail)
    screen.addView(retry, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    screen.addView(back, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
  }

  /** Follows the WebView's own margins so the bar sits just above the dock and the screen fills the page area. */
  fun syncTo(view: View) {
    val source = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
    val mine = layoutParams as? ViewGroup.MarginLayoutParams ?: return
    if (mine.leftMargin != source.leftMargin || mine.topMargin != source.topMargin ||
      mine.rightMargin != source.rightMargin || mine.bottomMargin != source.bottomMargin) {
      mine.setMargins(source.leftMargin, source.topMargin, source.rightMargin, source.bottomMargin)
      layoutParams = mine
    }
  }

  private fun retryNow() {
    val url = failedUrl
    hideError()
    CompanionSafety.run("offline retry") {
      if (url != null && webView.url == url) webView.reload() else if (url != null) webView.loadUrl(url)
    }
  }

  fun showError(url: String?) {
    failedUrl = url
    stopLoading()
    Texts.syncFromCookie()
    for ((view, id) in screenTexts) view.text = Texts.s(id)
    screen.visibility = VISIBLE
    visibility = VISIBLE
  }

  fun hideError() {
    screen.visibility = GONE
    if (!loading) visibility = GONE
  }

  fun errorShown() = screen.visibility == VISIBLE

  fun startLoading() {
    loading = true
    loadingStartedAt = SystemClock.uptimeMillis()
    hideError()
    hideIndicator()
    handler.removeCallbacks(poll)
    handler.post(poll)
  }

  fun stopLoading() {
    loading = false
    handler.removeCallbacks(poll)
    hideIndicator()
    bar.visibility = GONE
    if (!errorShown()) visibility = GONE
  }

  private fun refresh() {
    val show = LoadRules.barVisible(webView.progress, onGamePage, errorShown())
    if (show) {
      visibility = VISIBLE
      bar.visibility = VISIBLE
      bar.invalidate()
      if (indicator.visibility != VISIBLE && SystemClock.uptimeMillis() - loadingStartedAt >= 350) {
        Texts.syncFromCookie()
        openingLabel.text = Texts.s(R.string.load_opening)
        showIndicator()
      }
    } else if (webView.progress >= 100 || !onGamePage) {
      stopLoading()
    }
  }

  override fun onDetachedFromWindow() {
    stopLoading()
    super.onDetachedFromWindow()
  }
}

/**
 * Wraps the client the WebView already has (wry's) and forwards its five overrides to it first,
 * unchanged, so the app's navigation policy, request handling and script injection behave as
 * before. It only adds: the loading bar, and the cannot-reach screen when the page itself fails
 * to load for a reason the player can act on.
 */
class LoadWatchingClient(private val inner: WebViewClient, private val chrome: LoadChrome) : WebViewClient() {
  /** The last address the inner client was asked to serve; its sign-in redirect case is a request for any other. */
  private var lastServed: String? = null

  override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
    lastServed = request.url.toString()
    return inner.shouldInterceptRequest(view, request)
  }

  override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
    inner.shouldOverrideUrlLoading(view, request)

  override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
    inner.onPageStarted(view, url, favicon)
    CompanionSafety.run("load bar start") {
      chrome.onGamePage = NativeNav.pageOf(url) == NativeNav.Companion.Page.SITE
      chrome.startLoading()
    }
  }

  override fun onPageFinished(view: WebView, url: String) {
    inner.onPageFinished(view, url)
    CompanionSafety.run("load bar finish") { chrome.stopLoading() }
  }

  override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
    inner.onReceivedError(view, request, error)
    CompanionSafety.run("cannot reach screen") {
      if (LoadRules.showsError(request.isForMainFrame, error.errorCode, request.url.toString(), lastServed)) {
        chrome.showError(request.url.toString())
      }
    }
  }
}

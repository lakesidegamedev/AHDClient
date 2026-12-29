package net.lakesidegames.ahdclient

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The phone dock: one Material 3 tonal surface that carries the game's tab
 * row (from the DockModel) and, above it, a slim status strip with campaign
 * cash, actions and a cycling liquid cash / net worth chip. Drag the dock up
 * or tap the strip and a sheet grows out of it with the full status; tap a
 * menu tab (State, Nation, More) and the same sheet grows with that menu
 * instead. Tapping a row opens that game page or runs an app action. Drawn
 * with plain views and spring animations so it needs no extra toolkit.
 *
 * The dock is a transparent overlay the size of the window. Touches outside
 * the surface fall through to the WebView. NativeNav owns what the dock
 * shows and does; the dock only draws, animates and reports taps through
 * [Listener].
 */
class NativeDock(
  context: Context,
  private val listener: Listener,
  private val palette: DockPalette = DockPalette.DEFAULT,
  private val settings: NativeSettings = NativeSettings(),
) : FrameLayout(context) {
  interface Listener {
    /** A page or app tab was tapped (menu tabs open their sheet here instead). [again] is true when it was already selected. */
    fun onTab(tab: DockTab, again: Boolean)

    fun onSearch()

    /** A menu sheet row was tapped: a game page or an app action. */
    fun onOpenLink(link: DockLink)

    /** A status row asked to open a game page. */
    fun onOpenPath(path: String)

    /** The collapsed dock changed height (the strip came or went, or the font scale changed). */
    fun onCollapsedHeightChanged()

    /** The sheet opened or closed, by tap, drag or code. */
    fun onExpandedChanged(expanded: Boolean)

    /** The turn countdown ran out. Called at most once a minute while it stays overdue. */
    fun onTurnDue()

    fun onBack() {}
    fun onForward() {}
    fun onReload() {}
    fun onShare() {}
  }

  companion object {
    private const val DOCK_SIDE_GAP_DP = 10
    private const val DOCK_BOTTOM_GAP_DP = 8
    private const val MAX_WIDTH_DP = 600
    private const val TAB_HEIGHT_DP = 56
    private const val STRIP_HEIGHT_DP = 48
    private const val HANDLE_HEIGHT_DP = 14
    private const val SHEET_SHARE = 0.8f
  }

  private val density = resources.displayMetrics.density
  private fun dp(value: Float) = (value * density + 0.5f).toInt()
  private fun dp(value: Int) = dp(value.toFloat())
  /** Room above and below a tab's icon and label; icon-only tabs stay centered and tall enough to tap. */
  private val tabPad = dp(if (!settings.showTabLabels) 10 else if (settings.compact) 4 else 6)
  private val tabHeight = dp(if (settings.compact || !settings.showTabLabels) 48 else TAB_HEIGHT_DP)
  private val stripHeight = dp(if (settings.compact) 44 else STRIP_HEIGHT_DP)

  private val handler = Handler(Looper.getMainLooper())
  private val scrim = View(context)
  private val panel = Panel(context)
  private val handle = HandleView(context)
  private val sheet = SheetBox(context)
  private val strip = Strip(context)
  private val tabRow = TabRow(context)

  private var status: DockStatus? = null
  private var turnStatus: TopBarTurnStatus? = null
  private var canGoBack = false
  private var canGoForward = false
  private var model: DockModel = DockModel.fallback(false)
  private var inboxUnread = 0
  private var autoHidden = false
  private var modalHidden = false

  /** The menu sheet that is (or was last) open, or null for the status sheet. */
  private var menuId: String? = null
  private var stripAllowed = false
  /** A short window (phone in landscape): no strip, the turn timer is the first row of More. */
  private var compact = false
  private var progress = 0f
  private var targetExpanded = false
  private var spring: SpringAnimation? = null
  private var running = false
  private var lastDueAt = 0L

  private var lastLeft = 0
  private var lastTop = 0
  private var lastRight = 0
  private var lastBottom = 0
  private var lastKeyboard = false
  private var reportedHeight = -1
  private var pageInset = 0

  val expanded: Boolean get() = targetExpanded

  /** Height the page keeps clear above its own bottom edge so content scrolls clear of the floating dock. */
  fun pageInset(): Int = pageInset

  /** Animator duration scale 0 is the phone's "remove animations" switch. */
  private fun reducedMotion(): Boolean = try {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
  } catch (_: Throwable) {
    false
  }

  init {
    clipChildren = false
    clipToPadding = false
    // MainActivity lays the dock and the WebView out from one set of insets.
    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets -> insets }
    scrim.setBackgroundColor(Color.BLACK)
    scrim.alpha = 0f
    scrim.visibility = View.GONE
    scrim.isClickable = true
    scrim.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    scrim.setOnClickListener { setExpanded(false) }
    addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

    panel.orientation = LinearLayout.VERTICAL
    panel.addView(handle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(HANDLE_HEIGHT_DP)))
    panel.addView(sheet, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    panel.addView(strip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    panel.addView(tabRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    addView(panel, LayoutParams(dp(MAX_WIDTH_DP), LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
    strip.visibility = View.GONE
    sheet.visibility = View.GONE
    tabRow.setTabs(model.tabs)
  }

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    // Tall enough for every row on most phones, never up under the status bar.
    val window = MeasureSpec.getSize(heightMeasureSpec)
    sheet.maxHeight = min((window * SHEET_SHARE).toInt(), window - lastTop - max(reportedHeight, 0) - dp(12)).coerceAtLeast(0)
    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
  }

  // ---- state from NativeNav ------------------------------------------------

  /** Called from the insets listener (the system bar insets). Returns the collapsed dock height, 0 while the keyboard is up. */
  fun fit(left: Int, top: Int, right: Int, bottom: Int, keyboard: Boolean): Int {
    lastLeft = left; lastTop = top; lastRight = right; lastBottom = bottom; lastKeyboard = keyboard
    // The keyboard covers the dock, as in other apps; the page gets the room.
    if (keyboard) {
      if (targetExpanded) setExpanded(false, animate = false)
      visibility = View.GONE
      if (pageInset != 0) {
        pageInset = 0
        post { listener.onCollapsedHeightChanged() }
      }
      return 0
    }
    visibility = View.VISIBLE
    // The window's own width, which also holds in split screen; the display's until first layout.
    val available = if (width > 0) width else resources.displayMetrics.widthPixels
    // Tablets and unfolded foldables: the dock follows the page's full width instead of floating mid-screen.
    val wide = DockShortcuts.isWide(resources.configuration.screenWidthDp)
    val sideGap = dp(DOCK_SIDE_GAP_DP)
    val usable = max(0, available - left - right - sideGap * 2)
    val width = if (wide) usable else min(usable, dp(MAX_WIDTH_DP))
    val bottomGap = dp(DOCK_BOTTOM_GAP_DP)
    val bottomMargin = bottom + bottomGap
    (panel.layoutParams as LayoutParams).let {
      if (it.width != width || it.bottomMargin != bottomMargin) {
        it.width = width
        it.bottomMargin = bottomMargin
        panel.layoutParams = it
      }
    }
    val exact = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
    val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
    tabRow.measure(exact, free)
    var height = dp(HANDLE_HEIGHT_DP) + tabRow.measuredHeight
    if (strip.visibility == View.VISIBLE) {
      strip.measure(exact, free)
      height += strip.measuredHeight
    }
    val total = height + bottomMargin
    pageInset = height + bottomGap
    // The sheet's room depends on this height: a strip that just appeared must not leave it taller than the screen allows.
    if (reportedHeight != total) requestLayout()
    reportedHeight = total
    return reportedHeight
  }

  /** The tab that matches the page on screen; null when none does. */
  fun showSelected(tabId: String?, animate: Boolean = true) = tabRow.select(tabId, animate && !reducedMotion())

  /** The tabs and menus the game described (or the app's fallback). Keeps the selection and an open sheet when it can. */
  fun setModel(next: DockModel) {
    if (sameModel(model, next)) return
    model = next
    tabRow.setTabs(next.tabs)
    tabRow.setBadge(inboxUnread)
    if (targetExpanded && menuId != null && next.sheets[menuId] == null) closeSheet(animate = false)
    else if (targetExpanded && menuId != null) bindSheet(animate = false)
  }

  private fun sameModel(a: DockModel, b: DockModel) = a.tabs == b.tabs && a.sheets == b.sheets

  /** Unread inbox items: a badge on the More tab and a count on the Inbox row. */
  fun setInboxBadge(count: Int) {
    if (count == inboxUnread) return
    inboxUnread = count
    tabRow.setBadge(count)
    if (menuId != null) bindSheet(animate = false)
  }

  /** The strip only shows on game pages; the launcher and Briefing have their own screens. */
  fun setStripAllowed(allowed: Boolean) {
    if (stripAllowed == allowed) return
    stripAllowed = allowed
    applyStripVisibility()
  }

  /** Auto-hide slides the whole dock down and fades it out, without reflowing the page. */
  fun setAutoHidden(hidden: Boolean, animate: Boolean = true) {
    if (autoHidden == hidden) return
    autoHidden = hidden
    applyHiddenState(animate)
  }

  fun setModalHidden(hidden: Boolean, animate: Boolean = true) {
    if (modalHidden == hidden) return
    modalHidden = hidden
    applyHiddenState(animate)
  }

  private fun applyHiddenState(animate: Boolean) {
    val hidden = autoHidden || modalHidden
    panel.animate().cancel()
    importantForAccessibility = if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
      else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    val targetY = if (hidden) (panel.height.coerceAtLeast(tabHeight) + dp(48)).toFloat() else 0f
    val targetAlpha = if (hidden) 0f else 1f
    if (animate && !reducedMotion()) {
      panel.animate().translationY(targetY).alpha(targetAlpha).setDuration(220).start()
    } else {
      panel.translationY = targetY
      panel.alpha = targetAlpha
    }
  }

  override fun dispatchTouchEvent(ev: MotionEvent): Boolean = if (autoHidden || modalHidden) false else super.dispatchTouchEvent(ev)

  /** Re-reads the window size; called when it changes (rotation, split screen, folding). */
  fun onWindowChanged() {
    val nowCompact = DockShortcuts.isCompactHeight(resources.configuration.screenHeightDp)
    if (nowCompact != compact) {
      compact = nowCompact
      if (menuId != null) bindSheet(animate = false)
      applyStripVisibility()
    } else {
      post { fit(lastLeft, lastTop, lastRight, lastBottom, lastKeyboard) }
    }
  }

  /** Ctrl+1 to Ctrl+6: acts like tapping the tab at [index]. */
  fun pressTab(index: Int): Boolean {
    val tab = model.tabs.getOrNull(index) ?: return false
    tabRow.activate(tab)
    return true
  }

  fun setStatus(next: DockStatus?) {
    val previous = status
    status = next
    strip.bind(next, previous != null && !reducedMotion())
    tabRow.setActionWarning(next?.actionCapWarning == true)
    if (menuId == null || statusInMenu) bindSheet(animate = menuId == null && previous != null && !reducedMotion())
    applyStripVisibility()
    updateTickText()
  }

  fun setTurnStatus(next: TopBarTurnStatus?) {
    turnStatus = next
    if (menuId == null && targetExpanded) bindSheet(animate = false)
  }

  fun setHistoryState(back: Boolean, forward: Boolean) {
    if (canGoBack == back && canGoForward == forward) return
    canGoBack = back
    canGoForward = forward
    if (menuId == null && targetExpanded) bindSheet(animate = false)
  }

  fun resume() {
    onWindowChanged()
    if (running) return
    running = true
    handler.post(ticker)
  }

  fun pause() {
    running = false
    handler.removeCallbacks(ticker)
  }

  /** Opens or closes the status sheet. */
  fun setExpanded(open: Boolean, animate: Boolean = true) {
    if (open) openSheet(null, animate) else closeSheet(animate)
  }

  fun openMenu(tabId: String, animate: Boolean = true) = openSheet(tabId, animate)

  /** Opens the menu sheet for a menu tab, or closes it when it is the one already open. */
  fun toggleMenu(tabId: String) {
    if (targetExpanded && menuId == tabId) closeSheet() else openSheet(tabId, animate = true)
  }

  fun closeSheet(animate: Boolean = true) {
    if (!targetExpanded && progress == 0f) return
    commitTarget(false)
    tabRow.setOpen(null)
    if (animate && !reducedMotion()) settle(0f, 0f) else {
      spring?.cancel()
      setProgress(0f)
    }
  }

  private fun openSheet(menu: String?, animate: Boolean) {
    val tab = model.tab(menu)
    if (menu != null && (tab?.sheet == null || model.sheets[tab.sheet] == null)) return
    if (menu == null && !statusAvailable) return
    val switching = targetExpanded && menuId != menu
    menuId = menu
    bindSheet(animate = false)
    if (!sheet.hasRows) { menuId = null; return }
    tabRow.setOpen(menu)
    if (switching && animate && !reducedMotion()) sheet.fadeIn()
    if (targetExpanded && !switching) return
    commitTarget(true)
    if (animate && !reducedMotion()) settle(1f, 0f) else {
      spring?.cancel()
      setProgress(1f)
    }
  }

  private fun commitTarget(value: Boolean) {
    if (targetExpanded == value) {
      strip.refreshState()
      return
    }
    targetExpanded = value
    strip.refreshState()
    listener.onExpandedChanged(value)
    // An open sheet is modal for screen readers: focus moves into it and says what it is.
    if (value) post { sheet.focusForAccessibility() }
  }

  /** What the sheet shows now: the open menu, or the status figures. */
  private fun bindSheet(animate: Boolean) {
    val id = menuId
    val tab = model.tab(id)
    val menu = tab?.sheet?.let { model.sheets[it] }
    if (id != null && menu != null) {
      sheet.bindMenu(menu, tab.label, inboxUnread, if (statusInMenu) status else null)
    } else {
      sheet.bindStatus(status, animate)
    }
  }

  /** No strip to show the figures (a short window, or switched off in Settings): More carries them. */
  private val statusInMenu: Boolean get() = compact || !settings.showStatusStrip

  /** The status sheet still opens from the top bar clock when Settings hides the strip. */
  private val statusAvailable: Boolean get() = stripAllowed && !compact && status?.hasStrip == true

  private fun applyStripVisibility() {
    val show = statusAvailable && settings.showStatusStrip
    val wanted = if (show) View.VISIBLE else View.GONE
    if (strip.visibility != wanted) strip.visibility = wanted
    if (!statusAvailable && targetExpanded && menuId == null) closeSheet(animate = false)
    // The page ends above the dock, so a new height needs a new layout pass.
    post {
      val before = reportedHeight
      fit(lastLeft, lastTop, lastRight, lastBottom, lastKeyboard)
      if (before >= 0 && before != reportedHeight) listener.onCollapsedHeightChanged()
    }
  }

  // ---- expand and collapse -------------------------------------------------

  private fun setProgress(value: Float) {
    progress = value.coerceIn(0f, 1f)
    sheet.reveal = progress
    scrim.alpha = progress * 0.5f
    val open = progress > 0f
    val wanted = if (open) View.VISIBLE else View.GONE
    if (scrim.visibility != wanted) scrim.visibility = wanted
    sheet.importantForAccessibility =
      if (open) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    // Fully closed: the next drag up opens the status figures again.
    if (progress == 0f && !targetExpanded && menuId != null) {
      menuId = null
      bindSheet(animate = false)
    }
  }

  private fun settle(target: Float, velocity: Float) {
    spring?.cancel()
    val animation = SpringAnimation(FloatValueHolder(progress))
    animation.spring = SpringForce(target).setStiffness(520f).setDampingRatio(0.9f)
    animation.setStartVelocity(velocity)
    animation.setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_SCALE)
    animation.addUpdateListener { _, value, _ -> setProgress(value) }
    animation.addEndListener { _, canceled, _, _ -> if (!canceled) { setProgress(target); if (spring === animation) spring = null } }
    spring = animation
    animation.start()
  }

  // ---- the live countdown --------------------------------------------------

  private val ticker = object : Runnable {
    override fun run() {
      if (!running) return
      CompanionSafety.run("dock countdown") { updateTickText() }
      handler.postDelayed(this, 1000)
    }
  }

  private fun updateTickText() {
    val current = status ?: return
    val now = System.currentTimeMillis()
    val remaining = current.nextTurnAt?.minus(now)
    strip.setCycle(current, (now / 4000L) % 2L == 1L, animate = false)
    sheet.setCountdown(current, remaining)
    sheet.updateTurnBanner(turnStatus, now)
    if (current.turnActive && remaining != null && remaining <= 0 && now - lastDueAt >= 60_000) {
      lastDueAt = now
      listener.onTurnDue()
    }
  }

  // ---- drawing the surface -------------------------------------------------

  /** One drag pill at the top of the panel; it rides the surface as the sheet opens. */
  private inner class HandleView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = DockM3.withAlpha(palette.text, 0.34f)
    }

    init {
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
      val w = dp(32).toFloat()
      val h = dp(4).toFloat()
      val cy = height / 2f
      canvas.drawRoundRect(width / 2f - w / 2, cy - h / 2, width / 2f + w / 2, cy + h / 2, h / 2, h / 2, paint)
    }
  }

  private inner class Panel(context: Context) : LinearLayout(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = DockM3.topBarBorder(palette)
      style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat()
    }
    private val bounds = RectF()
    private val tracker: VelocityTracker = VelocityTracker.obtain()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var baseY = 0f
    private var baseProgress = 0f
    private var startedInSheet = false
    private var dragging = false

    init {
      setWillNotDraw(false)
      clipChildren = false
      clipToOutline = true
      outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
          outline.setRoundRect(0, 0, view.width, view.height, dp(24).toFloat())
          // A shadow would show through a see-through panel as a dark smudge.
          if (settings.translucent) outline.alpha = 0f
        }
      }
      elevation = dp(10).toFloat()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
      super.onSizeChanged(w, h, oldw, oldh)
      if (w > 0 && h > 0) {
        fill.shader = LinearGradient(
          0f, 0f, 0f, h.toFloat(),
          intArrayOf(
            settings.surface(DockM3.dockTop(palette), palette.light),
            settings.surface(DockM3.dockBottom(palette), palette.light),
          ),
          floatArrayOf(0f, 1f),
          Shader.TileMode.CLAMP
        )
        sheen.shader = LinearGradient(
          0f, 0f, 0f, h.toFloat(),
          intArrayOf(0x10FFFFFF, 0x00FFFFFF),
          floatArrayOf(0f, 0.28f),
          Shader.TileMode.CLAMP
        )
      }
    }

    override fun onDraw(canvas: Canvas) {
      val radius = dp(24).toFloat()
      bounds.set(edge.strokeWidth / 2, edge.strokeWidth / 2, width - edge.strokeWidth / 2, height - edge.strokeWidth / 2)
      canvas.drawRoundRect(bounds, radius, radius, fill)
      canvas.drawRoundRect(bounds, radius, radius, sheen)
      canvas.drawRoundRect(bounds, radius, radius, edge)
    }

    /** Velocity in screen coordinates: the panel's own top moves with the finger, so local ones would read zero. */
    private fun track(ev: MotionEvent) {
      val screen = MotionEvent.obtain(ev)
      screen.setLocation(ev.rawX, ev.rawY)
      tracker.addMovement(screen)
      screen.recycle()
    }

    private fun canDrag(): Boolean = sheet.hasRows && (strip.visibility == View.VISIBLE || targetExpanded)

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
      if (!canDrag()) return false
      when (ev.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          tracker.clear()
          track(ev)
          downX = ev.rawX; downY = ev.rawY
          startedInSheet = sheet.height > 0 && ev.y < sheet.bottom
          dragging = false
        }
        MotionEvent.ACTION_MOVE -> {
          track(ev)
          val dy = ev.rawY - downY
          val dx = ev.rawX - downX
          if (!dragging && abs(dy) > slop && abs(dy) > abs(dx)) {
            // Inside the sheet only a downward pull from the top of its list
            // collapses it; anywhere else on the dock either direction drags.
            val allowed = if (startedInSheet) dy > 0 && !sheet.canScrollUp() else true
            if (allowed) {
              dragging = true
              spring?.cancel()
              baseY = ev.rawY
              baseProgress = progress
              parent?.requestDisallowInterceptTouchEvent(true)
              return true
            }
          }
        }
      }
      return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
      if (!dragging) return super.onTouchEvent(ev)
      track(ev)
      when (ev.actionMasked) {
        MotionEvent.ACTION_MOVE -> {
          val travel = max(1, sheet.fullHeight)
          setProgress(baseProgress - (ev.rawY - baseY) / travel)
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          dragging = false
          tracker.computeCurrentVelocity(1000)
          // Progress per second: dragging up (negative y velocity) opens it.
          val velocity = -tracker.yVelocity / max(1, sheet.fullHeight)
          val open = if (ev.actionMasked == MotionEvent.ACTION_CANCEL) progress > 0.5f else progress + velocity * 0.12f > 0.5f
          commitTarget(open && sheet.hasRows)
          if (!targetExpanded) tabRow.setOpen(null)
          if (reducedMotion()) setProgress(if (targetExpanded) 1f else 0f)
          else settle(if (targetExpanded) 1f else 0f, velocity)
        }
      }
      return true
    }
  }

  // ---- the sheet -----------------------------------------------------------

  private data class RowSpec(
    val key: String,
    val label: String,
    val value: CharSequence,
    val spoken: String,
    /** A game page on the status sheet. */
    val path: String? = null,
    /** A menu row's target: a game page or an app action. */
    val link: DockLink? = null,
    val icon: PixelIcon? = null,
    /** Menu rows always keep the leading icon column, drawn or not, so labels line up. */
    val reserveIcon: Boolean = false,
    /** Opens outside the game (browser or mail): shows an outward arrow instead of a chevron. */
    val external: Boolean = false,
  ) {
    val opens: Boolean get() = path != null || link != null
  }

  /** One line of the sheet: a section heading or a row. */
  private sealed class Entry {
    class Heading(val key: String, val text: String) : Entry()
    class Row(val spec: RowSpec) : Entry()
  }

  /** Grows from zero to its content height as [reveal] goes 0..1, anchored to the strip below it. */
  private inner class SheetBox(context: Context) : FrameLayout(context) {
    var reveal = 0f
      set(value) {
        field = value
        getChildAt(0)?.alpha = min(1f, value * 1.6f)
        requestLayout()
      }
    var maxHeight = Int.MAX_VALUE
    var fullHeight = 0
      private set
    val hasRows: Boolean get() = rows.isNotEmpty()

    private val scroll = ScrollView(context)
    private val column = LinearLayout(context)
    private val caption = TextView(context)
    private val quickNav = LinearLayout(context)
    private val backBtn = quickNavPill(Texts.s(R.string.dock_back)) { closeSheet(); listener.onBack() }
    private val forwardBtn = quickNavPill(Texts.s(R.string.dock_forward)) { closeSheet(); listener.onForward() }
    private val reloadBtn = quickNavPill(Texts.s(R.string.dock_reload)) { closeSheet(); listener.onReload() }
    private val shareBtn = quickNavPill(Texts.s(R.string.dock_share)) { closeSheet(); listener.onShare() }
    private val turnBanner = LinearLayout(context)
    private val turnBannerLabel = TextView(context)
    private val turnBannerTime = TextView(context)
    private val turnBannerTrack = FrameLayout(context)
    private val turnBannerFill = View(context)
    private val actionBanner = LinearLayout(context)
    private val actionBannerLabel = TextView(context)
    private val rows = LinkedHashMap<String, SheetRow>()
    private var turnRow: SheetRow? = null
    private var currentKeys: List<String> = emptyList()

    private fun quickNavPill(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
      text = label
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      setTextColor(palette.text)
      gravity = Gravity.CENTER
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
      minimumHeight = dp(34)
      background = RippleDrawable(
        ColorStateList.valueOf(DockM3.withAlpha(palette.text, 0.14f)),
        GradientDrawable().apply {
          cornerRadius = dp(10).toFloat()
          setColor(DockM3.tonalButton(palette, DockM3.dockTop(palette)))
          setStroke(max(1, dp(1)), DockM3.topBarBorder(palette))
        },
        null,
      )
      isClickable = true
      isFocusable = true
      setOnClickListener {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onClick()
      }
    }

    init {
      column.orientation = LinearLayout.VERTICAL
      column.setPadding(0, dp(10), 0, dp(4))
      quickNav.orientation = LinearLayout.HORIZONTAL
      quickNav.setPadding(dp(14), 0, dp(14), dp(8))
      listOf(backBtn, forwardBtn, reloadBtn, shareBtn).forEachIndexed { idx, btn ->
        quickNav.addView(btn, LinearLayout.LayoutParams(0, dp(34), 1f).also {
          if (idx > 0) it.marginStart = dp(6)
        })
      }
      quickNav.visibility = View.GONE
      column.addView(quickNav, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

      turnBanner.orientation = LinearLayout.VERTICAL
      turnBanner.setPadding(dp(12), dp(8), dp(12), dp(8))
      turnBanner.background = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(DockM3.withAlpha(palette.selected, if (palette.light) 0.10f else 0.14f))
        setStroke(max(1, dp(1)), DockM3.withAlpha(palette.selected, 0.30f))
      }
      val bannerRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
      turnBannerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      turnBannerLabel.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      turnBannerLabel.setTextColor(palette.text)
      turnBannerTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      turnBannerTime.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      turnBannerTime.setTextColor(if (palette.light) palette.primary else palette.selected)
      turnBannerTime.fontFeatureSettings = "tnum"
      bannerRow.addView(turnBannerLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
      bannerRow.addView(turnBannerTime, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
      turnBanner.addView(bannerRow)
      turnBannerTrack.background = GradientDrawable().apply {
        cornerRadius = dp(3).toFloat()
        setColor(DockM3.withAlpha(palette.muted, 0.22f))
      }
      turnBannerFill.background = GradientDrawable().apply {
        cornerRadius = dp(3).toFloat()
        setColor(if (palette.light) palette.primary else palette.selected)
      }
      turnBannerTrack.addView(turnBannerFill, LayoutParams(0, LayoutParams.MATCH_PARENT))
      turnBanner.addView(turnBannerTrack, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(5)).also {
        it.topMargin = dp(6)
      })
      turnBanner.visibility = View.GONE
      column.addView(turnBanner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).also {
        it.setMargins(dp(14), 0, dp(14), dp(8))
      })

      actionBanner.orientation = LinearLayout.HORIZONTAL
      actionBanner.gravity = Gravity.CENTER_VERTICAL
      actionBanner.setPadding(dp(12), dp(8), dp(12), dp(8))
      actionBanner.background = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(DockM3.withAlpha(0xfff59e0b.toInt(), 0.14f))
        setStroke(max(1, dp(1)), DockM3.withAlpha(0xfff59e0b.toInt(), 0.38f))
      }
      actionBanner.isClickable = true
      actionBanner.isFocusable = true
      actionBanner.setOnClickListener { closeSheet(); listener.onOpenPath("/actions") }
      actionBannerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      actionBannerLabel.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      actionBannerLabel.setTextColor(palette.text)
      val spendLabel = TextView(context).apply {
        text = Texts.s(R.string.dock_spend)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(0xfff59e0b.toInt())
      }
      actionBanner.addView(actionBannerLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
      actionBanner.addView(spendLabel)
      actionBanner.visibility = View.GONE
      column.addView(actionBanner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).also {
        it.setMargins(dp(14), 0, dp(14), dp(8))
      })

      caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      caption.setTextColor(palette.muted)
      caption.setPadding(dp(18), 0, dp(18), dp(6))
      caption.maxLines = 1
      caption.ellipsize = TextUtils.TruncateAt.END
      caption.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
      ViewCompat.setAccessibilityHeading(caption, true)
      column.addView(caption)
      scroll.addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
      scroll.isVerticalScrollBarEnabled = false
      scroll.overScrollMode = View.OVER_SCROLL_NEVER
      addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
      clipChildren = true
    }

    fun updateTurnBanner(turn: TopBarTurnStatus?, now: Long) {
      val runningClock = if (menuId == null) TopBarFormat.runningClock(turn, now) else null
      if (runningClock == null) {
        turnBanner.visibility = View.GONE
        return
      }
      turnBanner.visibility = View.VISIBLE
      turnBannerLabel.text = turn?.processingPhaseLabel ?: Texts.s(R.string.dock_processing_turn)
      turnBannerTime.text = if (runningClock.finishing) Texts.s(R.string.dock_top_turn_finishing)
      else Texts.s(R.string.dock_turn_left, kotlin.math.ceil(runningClock.remainingMs / 1000.0).toInt())
      val elapsedShare = (1f - runningClock.fraction).coerceIn(0.05f, 1f)
      val trackWidth = turnBannerTrack.width
      if (trackWidth > 0) {
        val lp = turnBannerFill.layoutParams
        lp.width = (trackWidth * elapsedShare).toInt()
        turnBannerFill.layoutParams = lp
      }
    }

    fun canScrollUp(): Boolean = scroll.canScrollVertically(-1)

    /** A short fade when one menu replaces another while the sheet stays open. */
    fun fadeIn() {
      column.animate().cancel()
      column.alpha = 0f
      column.animate().alpha(1f).setDuration(160).start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
      val width = MeasureSpec.getSize(widthMeasureSpec)
      scroll.measure(
        MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
        MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST),
      )
      fullHeight = scroll.measuredHeight
      setMeasuredDimension(width, (fullHeight * reveal).roundToInt())
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
      // Bottom aligned, so the rows slide up out of the strip as it opens.
      scroll.layout(0, (b - t) - scroll.measuredHeight, r - l, b - t)
    }

    fun bindStatus(next: DockStatus?, animate: Boolean) {
      val specs = if (next == null) emptyList() else statusSpecs(next)
      quickNav.visibility = if (stripAllowed) View.VISIBLE else View.GONE
      backBtn.isEnabled = canGoBack
      backBtn.alpha = if (canGoBack) 1f else 0.42f
      forwardBtn.isEnabled = canGoForward
      forwardBtn.alpha = if (canGoForward) 1f else 0.42f
      val warn = next?.actionCapWarning == true && next.actionsCount != null && next.actionCapValue != null
      actionBanner.visibility = if (warn && turnStatus?.processing != true) View.VISIBLE else View.GONE
      if (warn && next != null && next.actionsCount != null && next.actionCapValue != null) {
        actionBannerLabel.text = Texts.s(R.string.dock_actions_full, next.actionsCount.toInt(), next.actionCapValue.toInt())
      }
      updateTurnBanner(turnStatus, System.currentTimeMillis())
      apply(next?.turnTitle.orEmpty(), null, specs.map { Entry.Row(it) }, animate)
    }

    fun bindMenu(menu: DockSheet, tabLabel: String, unread: Int, compactStatus: DockStatus? = null) {
      quickNav.visibility = View.GONE
      turnBanner.visibility = View.GONE
      actionBanner.visibility = View.GONE
      val entries = ArrayList<Entry>()
      // Short windows have no strip: the turn timer leads the More sheet instead.
      if (compactStatus != null && menu.sections.any { section -> section.links.any { it.app != null } }) {
        statusSpecs(compactStatus).firstOrNull { it.key == "turn" }?.let { entries.add(Entry.Row(it)) }
      }
      menu.forDisplay().forEachIndexed { sectionIndex, section ->
        if (section.title.isNotEmpty()) entries.add(Entry.Heading("section-$sectionIndex-${section.id}", section.title))
        section.links.forEachIndexed { linkIndex, link ->
          val count = if (link.app == AppAction.INBOX) unread else link.badge
          val badge = if (count > 0) Texts.s(R.string.dock_unread_count, count) else ""
          val spoken = (if (badge.isNotEmpty()) "${link.label}, $badge" else link.label) + if (link.external) Texts.s(R.string.dock_opens_outside) else ""
          // Keyed by position: ids may repeat across sections.
          entries.add(Entry.Row(RowSpec("link-$sectionIndex-$linkIndex-${link.id}", link.label, badge, spoken, link = link,
            icon = link.icon, reserveIcon = true, external = link.external)))
        }
      }
      // The More sheet carries the app rows; title it like its tab ("More"), as on iOS.
      val title = if (menu.sections.any { section -> section.links.any { it.app != null } }) tabLabel
        else menu.title.ifEmpty { tabLabel }
      apply(title, title, entries, animate = false)
    }

    /** Moves screen-reader focus to the sheet's caption (or the sheet itself when it has none) when a reader is on. */
    fun focusForAccessibility() {
      val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
      if (manager?.isEnabled != true) return
      val target: View = if (caption.visibility == View.VISIBLE) caption else this
      target.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }

    private fun apply(title: String, paneTitle: String?, entries: List<Entry>, animate: Boolean) {
      val keys = entries.map { if (it is Entry.Row) it.spec.key else (it as Entry.Heading).key }
      caption.text = title
      caption.visibility = if (title.isEmpty()) View.GONE else View.VISIBLE
      ViewCompat.setAccessibilityPaneTitle(this, paneTitle ?: Texts.s(R.string.dock_status_details))
      val fixedChildren = 4
      if (keys != currentKeys) {
        for (index in column.childCount - 1 downTo fixedChildren) column.removeViewAt(index)
        rows.clear()
        turnRow = null
        for (entry in entries) {
          when (entry) {
            is Entry.Heading -> column.addView(heading(entry.text))
            is Entry.Row -> {
              val row = SheetRow(context)
              rows[entry.spec.key] = row
              if (entry.spec.key == "turn") turnRow = row
              column.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
          }
        }
        currentKeys = keys
        scroll.scrollTo(0, 0)
      }
      // The countdown row ticks by itself; everything else crossfades when a figure changes.
      for (entry in entries) {
        if (entry !is Entry.Row) continue
        rows[entry.spec.key]?.bind(entry.spec, animate && entry.spec.key != "turn") { spec ->
          closeSheet()
          if (spec.link != null) listener.onOpenLink(spec.link) else spec.path?.let { listener.onOpenPath(it) }
        }
      }
      // Collapsed, the sheet stays measured at zero height so a drag knows its travel.
      visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
      requestLayout()
    }

    private fun heading(text: String) = TextView(context).apply {
      this.text = text.uppercase()
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      setTextColor(palette.muted)
      letterSpacing = 0.08f
      setPadding(dp(18), dp(12), dp(18), dp(2))
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
      ViewCompat.setAccessibilityHeading(this, true)
    }

    fun setCountdown(current: DockStatus, remaining: Long?) {
      val row = turnRow ?: return
      row.bindValue(turnValue(current, remaining), turnSpoken(current, remaining), animate = false)
    }

    private fun statusSpecs(s: DockStatus): List<RowSpec> {
      val out = ArrayList<RowSpec>()
      if (s.nextTurnAt != null || !s.turnActive) {
        val remaining = s.nextTurnAt?.minus(System.currentTimeMillis())
        out.add(RowSpec("turn", Texts.s(R.string.dock_next_turn), turnValue(s, remaining), turnSpoken(s, remaining)))
      }
      for ((key, metric) in listOf(
        "funds" to s.funds, "actions" to s.actions, "corp" to s.corpCash,
        "state" to s.stateInfluence, "national" to s.nationalInfluence,
      )) {
        if (metric != null) out.add(RowSpec(key, metric.label, metricText(metric), metric.spoken, path = metric.path))
      }
      val inbox = ArrayList<Pair<String, Int>>()
      if (s.notifications > 0) inbox.add(Texts.s(R.string.dock_notifications) to s.notifications)
      if (s.mail > 0) inbox.add(Texts.s(R.string.dock_mail) to s.mail)
      if (inbox.isEmpty()) {
        out.add(RowSpec("inbox", Texts.s(R.string.dock_inbox), Texts.s(R.string.dock_all_read), Texts.s(R.string.dock_inbox_all_read), path = "/notifications"))
      } else {
        for ((label, count) in inbox) {
          out.add(RowSpec("inbox-$label", label, Texts.s(R.string.dock_unread_count, count), Texts.s(R.string.dock_tab_unread, label, count), path = "/notifications"))
        }
      }
      return out
    }

    private fun turnValue(s: DockStatus, remaining: Long?): CharSequence {
      if (!s.turnActive) return Texts.s(R.string.dock_paused)
      val at = s.nextTurnAt ?: return ""
      if (remaining == null || remaining <= 0) return Texts.s(R.string.dock_running)
      val clock = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(at))
      return Texts.s(R.string.dock_clock_in, clock, DockFormat.countdown(remaining))
    }

    private fun turnSpoken(s: DockStatus, remaining: Long?): String {
      if (!s.turnActive) return Texts.s(R.string.dock_spoken_next_paused)
      if (remaining == null) return Texts.s(R.string.dock_next_turn)
      if (remaining <= 0) return Texts.s(R.string.dock_spoken_next_running)
      return Texts.s(R.string.dock_spoken_next_in, DockFormat.spokenCountdown(remaining))
    }
  }

  private fun metricText(metric: DockMetric): CharSequence {
    val builder = SpannableStringBuilder(metric.value)
    if (metric.change != null) {
      val start = builder.length + 1
      builder.append(' ').append(metric.change)
      builder.setSpan(ForegroundColorSpan(if (metric.positive) palette.gain else palette.loss), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return builder
  }

  private fun ripple(): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf((palette.text and 0xffffff) or 0x24000000), null, ColorDrawable(Color.WHITE))

  /** A label, a value that crossfades when it changes, and a chevron when the row opens a page. */
  private inner class SheetRow(context: Context) : LinearLayout(context) {
    private val icon = PixelIconView(context)
    private val label = TextView(context)
    private val value = FadeText(context, palette.text, 14f, bold = true)
    private val chevron = TextView(context)
    private var boundTarget: Any? = null

    init {
      orientation = HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      minimumHeight = dp(48)
      setPadding(dp(18), dp(4), dp(18), dp(4))
      label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      label.setTextColor(palette.muted)
      // Long labels (a party, an office) ellipsize instead of pushing the row apart.
      label.maxLines = 2
      label.ellipsize = TextUtils.TruncateAt.END
      icon.setTint(palette.muted)
      value.gravity = Gravity.END
      chevron.text = "›"
      chevron.setTextColor(palette.muted)
      chevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
      addView(icon, LayoutParams(dp(20), dp(20)).also { it.marginEnd = dp(12) })
      icon.visibility = View.GONE
      if (resources.configuration.fontScale > 1.3f) {
        // Large text: the label sits above its figure so neither is squeezed.
        val stack = LinearLayout(context)
        stack.orientation = VERTICAL
        stack.addView(label)
        value.gravity = Gravity.START
        stack.addView(value)
        addView(stack, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
      } else {
        addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(value, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
      }
      addView(chevron, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).also { it.marginStart = dp(10) })
      ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          if (host.isClickable) info.className = android.widget.Button::class.java.name
        }
      })
    }

    fun bind(spec: RowSpec, animate: Boolean, open: (RowSpec) -> Unit) {
      label.text = spec.label
      // Menu rows are plain text on the primary color; status rows keep the muted label beside a bold figure.
      val menuRow = spec.link != null
      label.setTextColor(if (menuRow) palette.text else palette.muted)
      value.setText(spec.value, animate)
      // A row with no figure (a menu link) gives its space to the label.
      value.visibility = if (spec.value.isEmpty()) View.GONE else View.VISIBLE
      contentDescription = spec.spoken
      icon.setIcon(spec.icon)
      // The icon column is always there on menu rows, so labels line up whether or not a row has an icon.
      icon.visibility = if (spec.icon != null) View.VISIBLE else if (spec.reserveIcon) View.INVISIBLE else View.GONE
      val target: Any? = spec.link ?: spec.path
      chevron.text = if (spec.external) "\u2197" else "\u203A"
      chevron.visibility = if (target == null) View.GONE else View.VISIBLE
      // Only touch the ripple when the target changes, so a refresh never cuts a press short.
      if (target != boundTarget || background == null && target != null) {
        boundTarget = target
        if (target == null) {
          isClickable = false
          background = null
          setOnClickListener(null)
        } else {
          background = ripple()
          setOnClickListener { open(spec) }
        }
      }
      isFocusable = true
    }

    fun bindValue(text: CharSequence, spoken: String, animate: Boolean) {
      value.setText(text, animate)
      value.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
      contentDescription = spoken
    }
  }

  // ---- the strip -----------------------------------------------------------

  /**
   * One slim Material 3 line on top of the tab row: campaign cash with its
   * per-turn change, actions, and a plain inline chip that cycles between
   * liquid cash and net worth. The turn clock lives in the top bar. A tap or
   * drag opens the status sheet. When the phone is narrow or the font large
   * the figures ellipsize instead of wrapping to a second line.
   */
  private inner class Strip(context: Context) : ViewGroup(context) {
    private val fundsIcon = glyph(DockModel.FUNDS_ICON)
    private val funds = FadeText(context, palette.text, 11.5f, bold = true).also { it.tabularFigures() }
    private val actionsIcon = glyph(DockModel.ACTIONS_ICON)
    private val actions = FadeText(context, palette.text, 11.5f, bold = true).also { it.tabularFigures() }
    private val cycleIcon = glyph(DockModel.FUNDS_ICON)
    private val cycle = FadeText(context, palette.text, 11.5f, bold = true).also { it.tabularFigures() }

    private val glyphSize = dp(16)
    private val glyphGap = dp(5)
    private val minGap = dp(8)
    private var showing: List<Pair<View, View>> = emptyList()
    private var fundsFull: CharSequence = ""
    private var fundsValue: CharSequence? = null
    private var compactFor = -1
    private var current: DockStatus? = null
    private var cycleNet = false
    private var cycleSpoken = ""

    private fun glyph(icon: PixelIcon) = PixelIconView(context).also {
      it.setIcon(icon)
      it.setTint(palette.muted)
    }

    init {
      minimumHeight = stripHeight
      setPadding(dp(14), 0, dp(14), 0)
      for (view in listOf<View>(fundsIcon, funds, actionsIcon, actions, cycleIcon, cycle)) {
        addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
      }
      background = ripple()
      isClickable = true
      isFocusable = true
      for (view in listOf(funds, actions, cycle)) view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      setOnClickListener { if (targetExpanded && menuId == null) closeSheet() else openSheet(null, animate = true) }
      ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          info.className = android.widget.Button::class.java.name
          info.addAction(
            AccessibilityNodeInfoCompat.AccessibilityActionCompat(
              AccessibilityNodeInfo.ACTION_CLICK,
              if (targetExpanded && menuId == null) Texts.s(R.string.dock_hide_status) else Texts.s(R.string.dock_show_status),
            ),
          )
        }
      })
      refreshState()
    }

    fun refreshState() {
      ViewCompat.setStateDescription(this, if (targetExpanded && menuId == null) Texts.s(R.string.dock_expanded) else Texts.s(R.string.dock_collapsed))
    }

    private fun figures(): List<Pair<View, View>> = listOf(fundsIcon to funds, actionsIcon to actions, cycleIcon to cycle)
      .filter { (_, text) -> text.visibility != View.GONE }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
      val width = MeasureSpec.getSize(widthMeasureSpec)
      val inner = max(0, width - paddingLeft - paddingRight)
      val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
      val shown = figures()
      showing = shown
      val iconSpec = MeasureSpec.makeMeasureSpec(glyphSize, MeasureSpec.EXACTLY)
      for (view in listOf<View>(fundsIcon, actionsIcon, cycleIcon)) view.measure(iconSpec, iconSpec)
      if (fundsValue != null && compactFor != inner) {
        compactFor = inner
        funds.setText(fundsFull, animate = false)
        for ((_, text) in shown) text.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), free)
        val tight = shown.sumOf { (_, text) -> glyphSize + glyphGap + text.measuredWidth } + minGap * max(0, shown.size - 1) > inner
        if (tight) funds.setText(fundsValue!!, animate = false)
      }
      for ((_, text) in shown) text.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), free)
      var overflow = shown.sumOf { (_, text) -> glyphSize + glyphGap + text.measuredWidth } +
        minGap * max(0, shown.size - 1) - inner
      for (target in listOf<View>(funds, cycle, actions)) {
        if (overflow <= 0) break
        if (shown.none { it.second === target } || target.visibility != View.VISIBLE) continue
        val cut = min(overflow, max(0, target.measuredWidth - dp(36)))
        if (cut > 0) {
          target.measure(MeasureSpec.makeMeasureSpec(target.measuredWidth - cut, MeasureSpec.AT_MOST), free)
          overflow -= cut
        }
      }
      var content = glyphSize
      for ((_, text) in shown) content = max(content, text.measuredHeight)
      setMeasuredDimension(width, max(paddingTop + paddingBottom + content, suggestedMinimumHeight))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
      val inner = (r - l) - paddingLeft - paddingRight
      val left = paddingLeft
      val right = paddingLeft + inner
      val centre = paddingTop + ((b - t) - paddingTop - paddingBottom) / 2
      fun place(view: View, x: Int) {
        val top = centre - view.measuredHeight / 2
        view.layout(x, top, x + view.measuredWidth, top + view.measuredHeight)
      }
      fun itemWidth(pair: Pair<View, View>): Int = glyphSize + glyphGap + pair.second.measuredWidth
      fun placeItem(pair: Pair<View, View>, x: Int) {
        place(pair.first, x)
        place(pair.second, x + glyphSize + glyphGap)
      }
      val items = showing
      when (items.size) {
        1 -> placeItem(items[0], left)
        2 -> {
          placeItem(items[0], left)
          placeItem(items[1], right - itemWidth(items[1]))
        }
        3 -> {
          val first = items[0]
          val middle = items[1]
          val last = items[2]
          placeItem(first, left)
          placeItem(last, right - itemWidth(last))
          val firstEnd = left + itemWidth(first)
          val lastStart = right - itemWidth(last)
          val low = firstEnd + minGap
          val high = lastStart - minGap - itemWidth(middle)
          val centred = ((left + right - itemWidth(middle)) / 2)
          placeItem(middle, if (high >= low) centred.coerceIn(low, high) else low)
        }
      }
      for (view in listOf(fundsIcon, actionsIcon, cycleIcon, cycle)) {
        if (items.none { it.first === view || it.second === view }) view.layout(0, 0, 0, 0)
      }
    }

    fun bind(next: DockStatus?, animate: Boolean) {
      current = next
      val fundsOn = next?.funds != null && "funds" in settings.metrics
      val actionsOn = next?.actions != null && "actions" in settings.metrics
      val cycleOn = next != null && "cash" in settings.metrics && (next.personalLiquid != null || next.netWorth != null)
      funds.visibility = if (fundsOn) View.VISIBLE else View.GONE
      fundsIcon.visibility = if (fundsOn) View.VISIBLE else View.GONE
      actions.visibility = if (actionsOn) View.VISIBLE else View.GONE
      actionsIcon.visibility = if (actionsOn) View.VISIBLE else View.GONE
      cycle.visibility = if (cycleOn) View.VISIBLE else View.GONE
      cycleIcon.visibility = if (cycleOn) View.VISIBLE else View.GONE
      requestLayout()
      next?.funds?.let {
        fundsFull = metricText(it)
        fundsValue = if (it.change != null) it.value else null
        compactFor = -1
        funds.setText(fundsFull, animate)
      }
      next?.actions?.let { actions.setText(it.value.replace(" / ", "/"), animate) }
      setCycle(next, cycleNet, animate)
    }

    /** The strip cycles between liquid cash and net worth every four seconds. */
    fun setCycle(next: DockStatus?, showNetWorth: Boolean, animate: Boolean) {
      if (current !== next) current = next
      val hasNet = next?.netWorth != null
      val hasLiquid = next?.personalLiquid != null
      val useNet = showNetWorth && hasNet || !hasLiquid
      val value = if ("cash" !in settings.metrics) null else if (useNet) next?.netWorth else next?.personalLiquid
      if (value == null) {
        cycleSpoken = ""
        describe(next)
      } else {
        cycleNet = useNet
        cycleIcon.setIcon(if (useNet) DockModel.MARKET_ICON else DockModel.FUNDS_ICON)
        val currency = next?.homeCurrency
        val text = money(value, currency)
        cycle.setText(text, animate)
        if (useNet) cycleSpoken = Texts.s(R.string.dock_spoken_net_worth, spokenMoney(value, currency))
        else cycleSpoken = Texts.s(R.string.dock_spoken_liquid, spokenMoney(value, currency))
        if (cycle.visibility != View.VISIBLE) {
          cycle.visibility = View.VISIBLE
          cycleIcon.visibility = View.VISIBLE
          requestLayout()
        }
        describe(next)
      }
    }

    private fun money(value: Double, currency: String?): String {
      val code = currency?.takeIf { it.isNotBlank() && it != "null" }
      return if (code == null || code == "USD") "$" + DockFormat.number(value)
      else DockFormat.number(value, " $code")
    }

    private fun spokenMoney(value: Double, currency: String?): String {
      val code = currency?.takeIf { it.isNotBlank() && it != "null" }
      return if (code == null) DockFormat.spoken(value) else DockFormat.spoken(value) + " " + code
    }

    private fun describe(next: DockStatus?) {
      if (next == null) { contentDescription = ""; return }
      val parts = ArrayList<String>()
      if ("funds" in settings.metrics) next.funds?.spoken?.let { parts.add(it) }
      if ("actions" in settings.metrics) next.actions?.spoken?.let { parts.add(it) }
      if (cycleSpoken.isNotEmpty()) parts.add(cycleSpoken)
      contentDescription = Texts.s(R.string.dock_status_prefix, parts.joinToString(". "))
    }
  }

  /** Text that slides and fades to its new value instead of jumping. */
  private inner class FadeText(context: Context, color: Int, size: Float, bold: Boolean) : FrameLayout(context) {
    private val front = label(color, size, bold)
    private val back = label(color, size, bold)
    private var current: CharSequence = ""
    /** Where the text sits when this view is wider than it. */
    var gravity: Int = Gravity.START
      set(value) {
        field = value
        for (label in listOf(front, back)) {
          (label.layoutParams as LayoutParams).gravity = value
          label.requestLayout()
        }
      }

    init {
      addView(back, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
      addView(front, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
      back.alpha = 0f
    }

    /** Digits of equal width, so a ticking countdown does not shift its neighbours. */
    fun tabularFigures() {
      front.fontFeatureSettings = "tnum"
      back.fontFeatureSettings = "tnum"
    }

    private fun label(color: Int, size: Float, bold: Boolean) = TextView(context).apply {
      setTextColor(color)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
      if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    fun setText(text: CharSequence, animate: Boolean) {
      if (current.toString() == text.toString()) {
        // Same words; keep the spans (colors) current without any motion.
        front.text = text; current = text
        return
      }
      val first = current.isEmpty()
      current = text
      front.animate().cancel(); back.animate().cancel()
      if (!animate || first) {
        front.text = text; front.alpha = 1f; front.translationY = 0f
        back.alpha = 0f
        return
      }
      // The old value becomes the back label and floats up as the new one rises in.
      val rise = dp(7).toFloat()
      back.text = front.text
      back.alpha = 1f; back.translationY = 0f
      front.text = text
      front.alpha = 0f; front.translationY = rise
      back.animate().alpha(0f).translationY(-rise).setDuration(220).start()
      front.animate().alpha(1f).translationY(0f).setDuration(260).start()
    }
  }

  // ---- the tab row ---------------------------------------------------------

  private inner class TabRow(context: Context) : FrameLayout(context) {
    private val indicator = View(context)
    private val row = LinearLayout(context)
    private val tabs = LinkedHashMap<String, TabView>()
    private var shown: List<DockTab> = emptyList()
    private var selected: String? = null
    private var open: String? = null
    private var badge = 0
    private var actionWarning = false
    private val move = SpringAnimation(indicator, DynamicAnimation.TRANSLATION_X, 0f).also {
      it.spring = SpringForce(0f).setStiffness(620f).setDampingRatio(0.74f)
    }

    init {
      minimumHeight = tabHeight
      indicator.background = GradientDrawable().apply { setColor(DockM3.activePill(palette)); cornerRadius = dp(16).toFloat() }
      indicator.alpha = 0f
      indicator.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      addView(indicator, LayoutParams(dp(56), dp(30)).also { it.topMargin = tabPad - dp(2) })
      row.orientation = LinearLayout.HORIZONTAL
      addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** Rebuilds the tabs when the game described different ones; the selection carries over by id. */
    fun setTabs(next: List<DockTab>) {
      if (next == shown) return
      shown = next
      row.removeAllViews()
      tabs.clear()
      for (tab in next) {
        val view = TabView(context, tab)
        tabs[tab.id] = view
        row.addView(view, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        view.setOnClickListener { tapped(tab, view) }
      }
      if (selected !in tabs) selected = null
      if (open !in tabs) open = null
      refreshVisual(animate = false)
      requestLayout()
    }

    fun activate(tab: DockTab) = tapped(tab, null)

    private fun tapped(tab: DockTab, view: View?) {
      val again = selected == tab.id
      // A light tick only when the tab actually changes.
      if (!again && open != tab.id) view?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
      if (tab.sheet != null) {
        toggleMenu(tab.id)
        return
      }
      // Ask is a sheet over the current page, so the selection stays put.
      if (tab.app != AppAction.ASK) select(tab.id, !reducedMotion())
      if (targetExpanded) closeSheet()
      listener.onTab(tab, again)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
      super.onLayout(changed, l, t, r, b)
      if (changed) place(animate = false)
    }

    fun select(tab: String?, animate: Boolean) {
      if (tab == selected) return
      selected = tab
      refreshVisual(animate)
    }

    /** The menu tab whose sheet is open counts as selected while it is open. */
    fun setOpen(tab: String?) {
      if (tab == open) return
      open = tab
      refreshVisual(animate = !reducedMotion())
    }

    private fun refreshVisual(animate: Boolean) {
      val visual = open ?: selected
      for ((id, view) in tabs) view.setChecked(id == visual, animate)
      place(animate)
    }

    private fun place(animate: Boolean) {
      val tab = (open ?: selected)?.let { tabs[it] }
      if (tab == null || tab.width == 0) { indicator.alpha = 0f; return }
      val width = min(dp(52), max(dp(32), tab.width - dp(6)))
      if (indicator.layoutParams.width != width) { indicator.layoutParams.width = width; indicator.requestLayout() }
      val x = (row.left + tab.left + (tab.width - width) / 2).toFloat()
      val wasHidden = indicator.alpha == 0f
      indicator.alpha = 1f
      if (!animate || wasHidden) {
        move.cancel()
        indicator.translationX = x
      } else {
        move.animateToFinalPosition(x)
      }
    }

    fun setBadge(count: Int) {
      badge = count
      for (tab in shown) tabs[tab.id]?.setBadge(if (tab.sheet == "more") max(count, tab.badge) else tab.badge)
    }

    fun setActionWarning(warning: Boolean) {
      if (actionWarning == warning) return
      actionWarning = warning
      tabs["actions"]?.setActionWarning(warning)
    }
  }

  private inner class TabView(context: Context, private val tab: DockTab) : LinearLayout(context) {
    private val icon = PixelIconView(context)
    private val label = TextView(context)
    private val badge = TextView(context)
    private val actionDot = View(context)
    private var checked = false
    private var count = 0
    private var actionWarning = false
    private var tint = palette.muted
    private var tintAnimator: ValueAnimator? = null
    private val springX = SpringAnimation(icon, DynamicAnimation.SCALE_X, 1f).also { it.spring = bounce() }
    private val springY = SpringAnimation(icon, DynamicAnimation.SCALE_Y, 1f).also { it.spring = bounce() }

    private fun bounce() = SpringForce(1f).setStiffness(520f).setDampingRatio(0.5f)

    init {
      orientation = VERTICAL
      gravity = Gravity.CENTER_HORIZONTAL
      setPadding(0, tabPad, 0, tabPad)
      minimumHeight = tabHeight
      minimumWidth = dp(48)
      isClickable = true
      isFocusable = true
      background = ripple()

      val holder = FrameLayout(context)
      icon.setIcon(tab.icon)
      icon.setTint(palette.muted)
      holder.addView(icon, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
      badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
      badge.setTextColor(palette.onPrimary)
      badge.gravity = Gravity.CENTER
      badge.minWidth = dp(16)
      badge.setPadding(dp(4), 0, dp(4), 0)
      badge.background = GradientDrawable().apply {
        setColor(palette.primary)
        cornerRadius = dp(8).toFloat()
        setStroke(dp(1.5f), DockM3.dockTop(palette))
      }
      badge.visibility = View.GONE
      badge.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      holder.addView(badge, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(16), Gravity.TOP or Gravity.END))
      actionDot.background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0xfff59e0b.toInt())
        setStroke(dp(1.5f), DockM3.dockTop(palette))
      }
      actionDot.visibility = View.GONE
      actionDot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      holder.addView(actionDot, FrameLayout.LayoutParams(dp(9), dp(9), Gravity.TOP or Gravity.END).also {
        it.topMargin = dp(1)
        it.marginEnd = dp(3)
      })
      addView(holder, LayoutParams(dp(48), dp(28)))

      label.text = tab.label
      label.visibility = if (settings.showTabLabels) View.VISIBLE else View.GONE
      // Large text: a long single word ("Company") must still fit its tab, so the label steps down
      // (the scale still applies: 8sp at 1.6x reads about as large as 12.8sp) instead of breaking mid-word.
      label.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (resources.configuration.fontScale > 1.3f) 8f else 11f)
      label.setTextColor(palette.muted)
      // Large text: names (a state, a company) wrap to a second line before they are cut.
      label.maxLines = if (resources.configuration.fontScale > 1.3f) 2 else 1
      label.ellipsize = TextUtils.TruncateAt.END
      label.gravity = Gravity.CENTER
      label.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).also { it.topMargin = if (settings.compact) 0 else dp(2) })
      describe()
      ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          info.roleDescription = Texts.s(R.string.dock_tab_role)
          info.isSelected = checked
          if (tab.sheet != null) {
            info.addAction(
              AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                AccessibilityNodeInfo.ACTION_CLICK,
                if (checked && targetExpanded && menuId == tab.id) Texts.s(R.string.dock_close_menu, tab.fullLabel) else Texts.s(R.string.dock_open_menu, tab.fullLabel),
              ),
            )
          }
        }
      })
    }

    fun setChecked(value: Boolean, animate: Boolean) {
      if (checked == value) return
      checked = value
      val to = if (value) palette.selected else palette.muted
      val labelColor = if (value) palette.text else palette.muted
      tintAnimator?.cancel()
      if (animate) {
        tintAnimator = ValueAnimator.ofObject(ArgbEvaluator(), tint, to).apply {
          duration = 180
          addUpdateListener { applyTint(it.animatedValue as Int, labelColor) }
          start()
        }
        springX.animateToFinalPosition(if (value) 1.08f else 1f)
        springY.animateToFinalPosition(if (value) 1.08f else 1f)
      } else {
        applyTint(to, labelColor)
        icon.scaleX = if (value) 1.08f else 1f
        icon.scaleY = icon.scaleX
      }
      ViewCompat.setStateDescription(this, if (value) Texts.s(R.string.dock_selected) else null)
      isSelected = value
    }

    private fun applyTint(color: Int, labelColor: Int = color) {
      tint = color
      icon.setTint(color)
      label.setTextColor(labelColor)
    }

    fun setBadge(value: Int) {
      if (value == count) return
      count = value
      badge.text = if (value > 99) "99+" else value.toString()
      badge.visibility = if (value > 0) View.VISIBLE else View.GONE
      updateActionDot()
      describe()
    }

    fun setActionWarning(warning: Boolean) {
      if (actionWarning == warning) return
      actionWarning = warning
      updateActionDot()
    }

    private fun updateActionDot() {
      actionDot.visibility = if (tab.id == "actions" && actionWarning && count == 0) View.VISIBLE else View.GONE
    }

    private fun describe() {
      contentDescription = if (count > 0) Texts.s(R.string.dock_tab_unread, tab.fullLabel, count) else tab.fullLabel
    }
  }
}

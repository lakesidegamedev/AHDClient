package net.lakesidegames.ahdclient

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.OvalShape
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Material 3 Expressive top bar: translucent tonal surface with crisp vector
 * icons, page title, quiet in-game date, tappable turn clock / depleting ring
 * (with urgency tint under 5 minutes), search, and notifications badge.
 * Seasonal effects animate gently only while visible and active.
 */
class NativeTopBar(
  context: Context,
  private val listener: Listener,
  private val palette: DockPalette,
  private val settings: NativeSettings = NativeSettings(),
) : FrameLayout(context) {
  interface Listener {
    fun onSearch()
    fun onNotifications()
    fun onClock() {}
    fun onSwitchProfile() {}
  }

  companion object {
    private const val HEIGHT_DP = 58
    private const val COMPACT_HEIGHT_DP = 50
    private const val MAX_WIDTH_DP = 600
    private const val SIDE_GAP_DP = 10
    private const val CORNER_DP = 24
    private const val WINTER_FRAME_MS = 50L
  }

  private val density = resources.displayMetrics.density
  private fun dp(value: Float) = (value * density + 0.5f).toInt()
  private fun dp(value: Int) = dp(value.toFloat())
  private val barHeight = dp(if (settings.compact) COMPACT_HEIGHT_DP else HEIGHT_DP)

  private val handler = Handler(Looper.getMainLooper())
  private var running = false
  private var autoHidden = false
  private var modalHidden = false
  private var status: DockStatus? = null
  private var turn: TopBarTurnStatus? = null
  private var pageTitle = "A House Divided"
  private var seasonActive = false
  private var lastSpoken = ""

  private val winter = WinterView(context)
  private val row = LinearLayout(context)
  private val orb = SeasonOrbView(context)
  private val titleBlock = LinearLayout(context)
  private val title = TextView(context)
  private val dateRow = LinearLayout(context)
  private val dateIcon = ImageView(context)
  private val date = TextView(context)
  private val clock = FrameLayout(context)
  private val idleChip = LinearLayout(context)
  private val idleDot = View(context)
  private val idleIcon = ImageView(context)
  private val idleText = TextView(context)
  private val ring = TurnRingView(context)
  private val profileBtn = FrameLayout(context)
  private val profileChip = LinearLayout(context)
  private val profileText = TextView(context)
  private val search = TonalIconButton(context, R.drawable.ic_topbar_search, palette, showBadge = false)
  private val bell = TonalIconButton(context, R.drawable.ic_topbar_bell, palette, showBadge = true)
  private var unreadCount = 0
  private var profiles: DockProfiles? = null

  init {
    setWillNotDraw(true)
    clipToOutline = true
    outlineProvider = ViewOutlineProvider.BACKGROUND
    elevation = dp(8).toFloat()
    background = GradientDrawable(
      GradientDrawable.Orientation.TOP_BOTTOM,
      intArrayOf(
        settings.surface(DockM3.topBarTop(palette), palette.light),
        settings.surface(DockM3.topBarBottom(palette), palette.light),
      ),
    ).apply {
      cornerRadius = dp(CORNER_DP).toFloat()
      setStroke(max(1, dp(1)), DockM3.topBarBorder(palette))
    }
    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets -> insets }

    addView(winter, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

    row.orientation = LinearLayout.HORIZONTAL
    row.gravity = Gravity.CENTER_VERTICAL
    row.setPadding(dp(14), 0, dp(4), 0)
    row.clipChildren = false
    row.clipToPadding = false

    orb.visibility = View.GONE
    row.addView(orb, LinearLayout.LayoutParams(dp(30), dp(30)).also { it.marginEnd = dp(9) })

    titleBlock.orientation = LinearLayout.VERTICAL
    titleBlock.gravity = Gravity.CENTER_VERTICAL
    title.setTextColor(palette.text)
    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
    title.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    title.maxLines = 1
    title.ellipsize = TextUtils.TruncateAt.END
    title.text = pageTitle
    ViewCompat.setAccessibilityHeading(title, true)
    titleBlock.addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    dateRow.orientation = LinearLayout.HORIZONTAL
    dateRow.gravity = Gravity.CENTER_VERTICAL
    dateRow.visibility = View.GONE
    dateIcon.setImageResource(R.drawable.ic_topbar_calendar)
    dateIcon.imageTintList = ColorStateList.valueOf(palette.muted)
    dateIcon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    dateRow.addView(dateIcon, LinearLayout.LayoutParams(dp(11), dp(11)).also { it.marginEnd = dp(4) })
    date.setTextColor(palette.muted)
    date.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
    date.maxLines = 1
    date.ellipsize = TextUtils.TruncateAt.END
    dateRow.addView(date, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    titleBlock.addView(dateRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).also {
      it.topMargin = dp(1)
    })
    row.addView(titleBlock, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).also {
      it.marginEnd = dp(6)
    })

    // Turn clock chip (tappable to open full live turn progress + quick nav).
    clock.isClickable = true
    clock.isFocusable = true
    clock.background = RippleDrawable(
      ColorStateList.valueOf(DockM3.withAlpha(palette.text, 0.14f)),
      null,
      GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(Color.WHITE) },
    )
    clock.setOnClickListener {
      performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
      listener.onClock()
    }
    idleChip.orientation = LinearLayout.HORIZONTAL
    idleChip.gravity = Gravity.CENTER_VERTICAL
    idleChip.setPadding(dp(9), 0, dp(9), 0)
    idleDot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xfff59e0b.toInt()) }
    idleDot.visibility = View.GONE
    idleChip.addView(idleDot, LinearLayout.LayoutParams(dp(6), dp(6)).also { it.marginEnd = dp(5) })
    idleIcon.setImageResource(R.drawable.ic_topbar_clock)
    idleIcon.imageTintList = ColorStateList.valueOf(palette.muted)
    idleIcon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    idleChip.addView(idleIcon, LinearLayout.LayoutParams(dp(12), dp(12)).also { it.marginEnd = dp(4) })
    idleText.setTextColor(palette.text)
    idleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
    idleText.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    idleText.fontFeatureSettings = "tnum"
    idleText.maxLines = 1
    idleChip.addView(idleText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    styleIdleChip(soon = false)

    clock.addView(idleChip, LayoutParams(LayoutParams.WRAP_CONTENT, dp(28), Gravity.CENTER))
    ring.visibility = View.GONE
    ring.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    ring.setPalette(palette)
    clock.addView(ring, LayoutParams(dp(38), dp(38), Gravity.CENTER))
    ViewCompat.setAccessibilityDelegate(clock, object : AccessibilityDelegateCompat() {
      override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.className = android.widget.Button::class.java.name
        info.contentDescription = clockDescription()
      }
    })
    row.addView(clock, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)).also {
      it.marginEnd = dp(2)
    })

    // Native character switcher chip (shown when multi-profile switching or 2nd profile creation is active).
    profileBtn.visibility = View.GONE
    profileBtn.isClickable = true
    profileBtn.isFocusable = true
    profileBtn.background = RippleDrawable(
      ColorStateList.valueOf(DockM3.withAlpha(palette.text, 0.14f)),
      null,
      GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(Color.WHITE) },
    )
    profileBtn.setOnClickListener {
      performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
      listener.onSwitchProfile()
    }
    profileChip.orientation = LinearLayout.HORIZONTAL
    profileChip.gravity = Gravity.CENTER_VERTICAL
    profileChip.setPadding(dp(8), 0, dp(8), 0)
    profileChip.background = GradientDrawable().apply {
      cornerRadius = dp(14).toFloat()
      setColor(DockM3.tonalButton(palette, DockM3.topBarTop(palette)))
      setStroke(max(1, dp(1)), DockM3.topBarBorder(palette))
    }
    profileText.setTextColor(palette.text)
    profileText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
    profileText.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    profileText.maxLines = 1
    profileChip.addView(profileText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    profileBtn.addView(profileChip, LayoutParams(LayoutParams.WRAP_CONTENT, dp(28), Gravity.CENTER))
    row.addView(profileBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)).also {
      it.marginEnd = dp(2)
    })

    search.contentDescription = Texts.s(R.string.dock_search)
    search.setOnClickListener {
      performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
      listener.onSearch()
    }
    search.visibility = if (settings.showSearch) View.VISIBLE else View.GONE
    row.addView(search, LinearLayout.LayoutParams(dp(48), dp(48)))

    bell.setOnClickListener {
      performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
      listener.onNotifications()
    }
    row.addView(bell, LinearLayout.LayoutParams(dp(48), dp(48)))

    addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    updateBadge()
    updateClock()
  }

  fun setProfiles(nextProfiles: DockProfiles?) {
    profiles = nextProfiles
    if (nextProfiles == null || !nextProfiles.hasControls || !settings.showCharacter) {
      profileBtn.visibility = View.GONE
      return
    }
    val active = nextProfiles.activeCharacter
    profileText.text = if (active != null) "${active.countryId} ▾" else "▾"
    profileBtn.contentDescription = if (active != null) {
      Texts.s(R.string.dock_top_switch_profile, "${active.name} (${active.countryId})")
    } else {
      Texts.s(R.string.dock_profiles_title)
    }
    profileBtn.visibility = View.VISIBLE
  }

  private fun styleIdleChip(soon: Boolean) {
    idleChip.background = GradientDrawable().apply {
      cornerRadius = dp(14).toFloat()
      if (soon) {
        setColor(DockM3.withAlpha(0xfff59e0b.toInt(), if (palette.light) 0.16f else 0.18f))
        setStroke(max(1, dp(1)), DockM3.withAlpha(0xfff59e0b.toInt(), 0.45f))
      } else {
        setColor(DockM3.tonalButton(palette, DockM3.topBarTop(palette)))
        setStroke(max(1, dp(1)), DockM3.topBarBorder(palette))
      }
    }
    idleDot.visibility = if (soon) View.VISIBLE else View.GONE
    idleIcon.visibility = if (soon) View.GONE else View.VISIBLE
    idleText.setTextColor(if (soon) 0xfff59e0b.toInt() else palette.text)
  }

  private fun reducedMotion(): Boolean = try {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
  } catch (_: Throwable) {
    false
  }

  private fun isEffectivelyHidden(): Boolean = autoHidden || modalHidden

  fun setData(titleText: String?, nextStatus: DockStatus?, nextTurn: TopBarTurnStatus?, liveUnread: Int = nextStatus?.notifications ?: 0) {
    val clean = titleText?.trim()?.takeIf { it.isNotEmpty() }?.take(64) ?: "A House Divided"
    pageTitle = clean
    status = nextStatus
    turn = nextTurn
    unreadCount = liveUnread.coerceAtLeast(0)
    title.text = clean
    val line = if (settings.showDate) TopBarFormat.dateLine(nextTurn, nextStatus) else null
    if (line != null) {
      date.text = line
      dateRow.visibility = View.VISIBLE
      dateRow.contentDescription = Texts.s(R.string.dock_top_in_game_date, line)
    } else {
      date.text = ""
      dateRow.visibility = View.GONE
      dateRow.contentDescription = ""
    }
    val season = nextTurn?.seasonActive == true && settings.seasonalEffects
    seasonActive = season
    orb.visibility = if (season) View.VISIBLE else View.GONE
    winter.setActive(season && running && !isEffectivelyHidden())
    updateBadge()
    updateClock()
  }

  private fun updateBadge() {
    bell.setBadge(unreadCount)
    bell.contentDescription = if (unreadCount > 0) Texts.s(R.string.dock_top_notifications_unread, unreadCount)
      else Texts.s(R.string.dock_top_notifications)
  }

  private fun clockDescription(): String {
    val now = System.currentTimeMillis()
    val runningClock = TopBarFormat.runningClock(turn, now)
    return if (runningClock != null) {
      "${Texts.s(R.string.dock_top_turn_running)}. ${runningClock.spoken}"
    } else {
      "${Texts.s(R.string.dock_top_turn)}. ${TopBarFormat.idleClock(status, now)}"
    }
  }

  private fun updateClock() {
    val now = System.currentTimeMillis()
    val runningClock = TopBarFormat.runningClock(turn, now)
    if (runningClock != null) {
      idleChip.visibility = View.GONE
      ring.visibility = View.VISIBLE
      ring.show(runningClock.fraction, runningClock.text, soon = false)
      val spoken = clockDescription()
      if (spoken != lastSpoken) {
        lastSpoken = spoken
        clock.contentDescription = spoken
        ViewCompat.setStateDescription(clock, runningClock.spoken)
      }
    } else {
      val text = TopBarFormat.idleClock(status, now)
      idleText.text = text
      val soon = TopBarFormat.isTurnSoon(status, now)
      // Paused or no turn time yet: there is nothing to draw as a ring, so the chip says it in words.
      val idleRing = if (settings.ringClock) TopBarFormat.idleRing(status, now) else null
      ring.visibility = if (idleRing != null) View.VISIBLE else View.GONE
      idleChip.visibility = if (idleRing != null) View.GONE else View.VISIBLE
      if (idleRing != null) ring.show(idleRing.first, idleRing.second, soon)
      styleIdleChip(soon)
      val spoken = clockDescription()
      if (spoken != lastSpoken) {
        lastSpoken = spoken
        clock.contentDescription = spoken
        ViewCompat.setStateDescription(clock, text)
      }
    }
  }

  private val ticker = object : Runnable {
    override fun run() {
      if (!running) return
      CompanionSafety.run("top bar ticker") { updateClock() }
      handler.postDelayed(this, 1000)
    }
  }

  fun resume() {
    if (running) return
    running = true
    handler.post(ticker)
    winter.setActive(seasonActive && !isEffectivelyHidden())
  }

  fun pause() {
    running = false
    handler.removeCallbacks(ticker)
    winter.setActive(false)
  }

  override fun onDetachedFromWindow() {
    winter.setActive(false)
    super.onDetachedFromWindow()
  }

  /** Positions the bar under the status bar; mirrors the dock's width rules. */
  fun fit(left: Int, top: Int, right: Int, bottom: Int, keyboard: Boolean) {
    if (keyboard && isEffectivelyHidden()) return
    // The window's width, never this view's own: fit() sets that, so measuring it would shrink the bar on every call.
    val window = (parent as? View)?.width ?: 0
    val available = if (window > 0) window else resources.displayMetrics.widthPixels
    val wide = DockShortcuts.isWide(resources.configuration.screenWidthDp)
    val sideGap = dp(SIDE_GAP_DP)
    val usable = max(0, available - left - right - sideGap * 2)
    val targetWidth = min(usable, dp(MAX_WIDTH_DP))
    val centreOffset = max(0, (available - left - right - targetWidth) / 2 - sideGap)
    val params = layoutParams as? LayoutParams ?: return
    val newLeft = left + sideGap + centreOffset
    val newTop = top + dp(6)
    if (params.width != targetWidth || params.height != barHeight ||
      params.leftMargin != newLeft || params.topMargin != newTop) {
      params.width = targetWidth
      params.height = barHeight
      params.gravity = Gravity.TOP or Gravity.START
      params.leftMargin = newLeft
      params.topMargin = newTop
      layoutParams = params
    }
  }

  fun setAutoHidden(hidden: Boolean, animate: Boolean = true) {
    if (autoHidden == hidden) return
    autoHidden = hidden
    applyVisibility(animate)
  }

  fun setModalHidden(hidden: Boolean, animate: Boolean = true) {
    if (modalHidden == hidden) return
    modalHidden = hidden
    applyVisibility(animate)
  }

  private fun applyVisibility(animate: Boolean) {
    val hidden = isEffectivelyHidden()
    animate().cancel()
    importantForAccessibility = if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
      else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    winter.setActive(seasonActive && running && !hidden)
    val targetY = if (hidden) -(height.coerceAtLeast(barHeight) + dp(24)).toFloat() else 0f
    val targetAlpha = if (hidden) 0f else 1f
    if (animate && !reducedMotion()) {
      animate().translationY(targetY).alpha(targetAlpha).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
    } else {
      translationY = targetY
      alpha = targetAlpha
    }
  }

  override fun dispatchTouchEvent(ev: MotionEvent): Boolean = if (isEffectivelyHidden()) false else super.dispatchTouchEvent(ev)

  private inner class SeasonOrbView(context: Context) : FrameLayout(context) {
    private val icon = ImageView(context)

    init {
      background = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        if (palette.light) intArrayOf(0xffffffff.toInt(), 0xffe4efff.toInt())
        else intArrayOf(DockM3.mix(palette.card, palette.selected, 0.24f), DockM3.mix(palette.page, palette.primary, 0.18f)),
      ).apply {
        cornerRadius = dp(10).toFloat()
        setStroke(max(1, dp(1)), DockM3.withAlpha(if (palette.light) palette.primary else palette.selected, 0.30f))
      }
      icon.setImageResource(R.drawable.ic_topbar_snow)
      icon.imageTintList = ColorStateList.valueOf(if (palette.light) palette.primary else 0xffdbeafe.toInt())
      icon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      addView(icon, LayoutParams(dp(16), dp(16), Gravity.CENTER))
    }
  }

  /** Crisp 20dp Material vector icon inside a 36dp tonal circular pill with a 42dp touch target. */
  private inner class TonalIconButton(
    context: Context,
    iconRes: Int,
    private val palette: DockPalette,
    private val showBadge: Boolean,
  ) : FrameLayout(context) {
    private val pill = View(context)
    private val icon = ImageView(context)
    private val badgeView = TextView(context)
    private var badge = 0

    init {
      isClickable = true
      isFocusable = true
      minimumWidth = dp(48)
      minimumHeight = dp(48)
      clipChildren = false
      clipToPadding = false
      val mask = ShapeDrawable(OvalShape()).apply { paint.color = Color.WHITE }
      foreground = RippleDrawable(ColorStateList.valueOf(DockM3.withAlpha(palette.text, 0.16f)), null, mask)
      pill.background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(DockM3.tonalButton(palette, DockM3.topBarTop(palette)))
        setStroke(max(1, dp(1)), DockM3.topBarBorder(palette))
      }
      addView(pill, LayoutParams(dp(36), dp(36), Gravity.CENTER))

      icon.setImageResource(iconRes)
      icon.imageTintList = ColorStateList.valueOf(palette.text)
      icon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      addView(icon, LayoutParams(dp(19), dp(19), Gravity.CENTER))

      if (showBadge) {
        badgeView.setTextColor(Color.WHITE)
        badgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
        badgeView.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        badgeView.fontFeatureSettings = "tnum"
        badgeView.gravity = Gravity.CENTER
        badgeView.minWidth = dp(16)
        badgeView.setPadding(dp(4), 0, dp(4), 0)
        badgeView.background = GradientDrawable().apply {
          cornerRadius = dp(8).toFloat()
          setColor(palette.loss)
          setStroke(dp(1.5f), DockM3.topBarTop(palette))
        }
        badgeView.visibility = View.GONE
        badgeView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(badgeView, LayoutParams(LayoutParams.WRAP_CONTENT, dp(16), Gravity.TOP or Gravity.END).also {
          it.topMargin = dp(3)
          it.marginEnd = dp(2)
        })
      }

      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
      ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          info.className = android.widget.Button::class.java.name
        }
      })
    }

    fun setBadge(count: Int) {
      if (!showBadge || badge == count) return
      badge = count
      badgeView.text = if (count > 9) "9+" else count.toString()
      badgeView.visibility = if (count > 0) View.VISIBLE else View.GONE
    }
  }

  /** Gentle seasonal particles capped at ~20fps and completely stopped when hidden/paused. */
  private inner class WinterView(context: Context) : View(context) {
    private var active = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wire = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = dp(1).toFloat()
      color = DockM3.withAlpha(0xffffffff.toInt(), if (palette.light) 0.36f else 0.22f)
    }
    private val path = Path()
    private val bulbColors = intArrayOf(0xfff87171.toInt(), 0xff4ade80.toInt(), 0xfffbbf24.toInt(), 0xff60a5fa.toInt())
    private val frameLoop = Runnable {
      if (active && !reducedMotion() && visibility == View.VISIBLE) {
        invalidate()
        scheduleNext()
      }
    }

    init {
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      isClickable = false
      setWillNotDraw(false)
    }

    fun setActive(enabled: Boolean) {
      if (active == enabled) return
      active = enabled
      removeCallbacks(frameLoop)
      invalidate()
      if (active && !reducedMotion()) scheduleNext()
    }

    private fun scheduleNext() {
      removeCallbacks(frameLoop)
      postDelayed(frameLoop, WINTER_FRAME_MS)
    }

    override fun onDetachedFromWindow() {
      removeCallbacks(frameLoop)
      super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
      if (!active) return
      val w = width.toFloat()
      val h = height.toFloat()
      if (w <= 0f || h <= 0f) return
      val time = if (reducedMotion()) 0.0 else System.currentTimeMillis() / 1000.0
      for (i in 0 until 14) {
        val drift = (sin(time * 0.9 + i) * dp(6).toFloat()).toFloat()
        val rawX = i * dp(52).toFloat() + drift
        val x = ((rawX % w) + w) % w
        val speed = 18f + (i % 5) * 6f
        val rawY = (time * speed + i * 17.0).toFloat()
        val y = ((rawY % h) + h) % h - dp(4).toFloat()
        val radius = dp(1.0f + (i % 3) * 0.45f).toFloat()
        paint.color = DockM3.withAlpha(0xffffffff.toInt(), if (palette.light) 0.72f else 0.48f)
        canvas.drawCircle(x, y, radius, paint)
      }
      val baseY = h - dp(2).toFloat()
      val sag = dp(6).toFloat()
      val bulbCount = 10
      val step = w / bulbCount
      path.reset()
      path.moveTo(0f, baseY)
      for (i in 0 until bulbCount) {
        val x0 = i * step
        path.quadTo(x0 + step / 2f, baseY + sag, x0 + step, baseY)
      }
      canvas.drawPath(path, wire)
      for (i in 0 until bulbCount) {
        val x = (i + 0.5f) * step
        val y = baseY + sag * 0.76f
        val color = bulbColors[i % bulbColors.size]
        paint.color = DockM3.withAlpha(color, 0.28f)
        canvas.drawCircle(x, y, dp(4.5f).toFloat(), paint)
        paint.color = color
        canvas.drawCircle(x, y, dp(2.0f).toFloat(), paint)
      }
    }
  }

  private inner class TurnRingView(context: Context) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()
    private var fraction = 1f
    private var label = ""

    init {
      setWillNotDraw(false)
    }

    fun setPalette(p: DockPalette) {
      fill.color = DockM3.withAlpha(p.card, 0.85f)
      track.color = DockM3.withAlpha(p.muted, 0.24f)
      arc.color = if (p.light) p.primary else p.selected
      textPaint.color = p.text
      invalidate()
    }

    fun show(share: Float, text: String, soon: Boolean) {
      fraction = share
      label = text
      arc.color = if (soon) 0xfff59e0b.toInt() else if (palette.light) palette.primary else palette.selected
      invalidate()
    }

    override fun onDraw(canvas: Canvas) {
      val cx = width / 2f
      val cy = height / 2f
      val stroke = dp(3).toFloat()
      val radius = min(width, height) / 2f - stroke
      canvas.drawCircle(cx, cy, radius + stroke * 0.5f, fill)
      track.strokeWidth = stroke
      arc.strokeWidth = stroke
      rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
      canvas.drawArc(rect, 0f, 360f, false, track)
      canvas.drawArc(rect, -90f, 360f * fraction, false, arc)
      textPaint.textSize = dp(8).toFloat()
      textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
      textPaint.fontFeatureSettings = "tnum"
      val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
      canvas.drawText(label, cx, baseline, textPaint)
    }
  }
}

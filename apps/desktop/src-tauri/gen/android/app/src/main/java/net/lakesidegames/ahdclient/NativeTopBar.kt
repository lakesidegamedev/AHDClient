package net.lakesidegames.ahdclient

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The Material 3 top bar: a tonal surface carrying the page title, the quiet
 * in-game date, the turn clock (a depleting ring while a turn processes),
 * search and notifications. Winter snow, lights and the ornament only draw
 * while the server reports an active season. Drawn with plain views and
 * Canvas so it needs no extra toolkit.
 */
class NativeTopBar(context: Context, private val listener: Listener, private val palette: DockPalette) : FrameLayout(context) {
  interface Listener {
    fun onSearch()
    fun onNotifications()
  }

  companion object {
    private const val HEIGHT_DP = 60
    private const val MAX_WIDTH_DP = 600
    private const val SIDE_GAP_DP = 10

    private enum class Glyph { CALENDAR, CLOCK, SEARCH, BELL, SNOW }
  }

  private val density = resources.displayMetrics.density
  private fun dp(value: Float) = (value * density + 0.5f).toInt()
  private fun dp(value: Int) = dp(value.toFloat())

  private val handler = Handler(Looper.getMainLooper())
  private var running = false
  private var autoHidden = false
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
  private val dateIcon = LineIconView(context, Glyph.CALENDAR, dp(10), palette.muted)
  private val date = TextView(context)
  private val clock = FrameLayout(context)
  private val idleChip = LinearLayout(context)
  private val idleIcon = LineIconView(context, Glyph.CLOCK, dp(13), palette.muted)
  private val idleText = TextView(context)
  private val ring = TurnRingView(context)
  private val search = IconButtonView(context, Glyph.SEARCH, palette)
  private val bell = IconButtonView(context, Glyph.BELL, palette)

  init {
    setWillNotDraw(true)
    clipToOutline = true
    outlineProvider = ViewOutlineProvider.BACKGROUND
    elevation = dp(6).toFloat()
    background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
      DockM3.topBarTop(palette), DockM3.topBarBottom(palette),
    )).apply {
      cornerRadius = dp(22).toFloat()
      setStroke(max(1, dp(1)), DockM3.topBarBorder(palette))
    }
    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets -> insets }

    addView(winter, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).also {
      it.gravity = Gravity.FILL
    })

    row.orientation = LinearLayout.HORIZONTAL
    row.gravity = Gravity.CENTER_VERTICAL
    row.setPadding(dp(11), 0, dp(8), 0)
    row.clipChildren = false
    row.clipToPadding = false

    orb.visibility = View.GONE
    row.addView(orb, LinearLayout.LayoutParams(dp(29), dp(29)).also { it.marginEnd = dp(9) })

    titleBlock.orientation = LinearLayout.VERTICAL
    titleBlock.gravity = Gravity.CENTER_VERTICAL
    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
    title.setTextColor(palette.text)
    title.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    title.maxLines = 1
    title.ellipsize = TextUtils.TruncateAt.END
    ViewCompat.setAccessibilityHeading(title, true)
    titleBlock.addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    dateRow.orientation = LinearLayout.HORIZONTAL
    dateRow.gravity = Gravity.CENTER_VERTICAL
    dateRow.addView(dateIcon, LinearLayout.LayoutParams(dp(10), dp(10)).also { it.marginEnd = dp(4) })
    date.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
    date.setTextColor(palette.muted)
    date.maxLines = 1
    date.ellipsize = TextUtils.TruncateAt.END
    dateRow.addView(date, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    titleBlock.addView(dateRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).also {
      it.topMargin = dp(1)
    })
    row.addView(titleBlock, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).also {
      it.marginEnd = dp(4)
    })

    clock.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    clock.minimumWidth = dp(48)
    clock.minimumHeight = dp(48)
    idleChip.orientation = LinearLayout.HORIZONTAL
    idleChip.gravity = Gravity.CENTER_VERTICAL
    idleChip.setPadding(dp(7), 0, dp(8), 0)
    idleChip.background = GradientDrawable().apply {
      cornerRadius = dp(9).toFloat()
      setColor(DockM3.tonalButton(palette, DockM3.topBarBottom(palette)))
    }
    idleChip.addView(idleIcon, LinearLayout.LayoutParams(dp(13), dp(13)).also { it.marginEnd = dp(4) })
    idleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
    idleText.setTextColor(palette.text)
    idleText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    idleText.fontFeatureSettings = "tnum"
    idleText.maxLines = 1
    idleChip.addView(idleText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    clock.addView(idleChip, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(28), Gravity.CENTER))
    ring.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    clock.addView(ring, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
    idleChip.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO

    ring.setPalette(palette)
    idleIcon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    idleText.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    ViewCompat.setAccessibilityDelegate(clock, object : AccessibilityDelegateCompat() {
      override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.className = android.widget.TextView::class.java.name
        info.contentDescription = clockDescription()
      }
    })
    row.addView(clock, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).also {
      it.marginEnd = dp(2)
    })

    search.contentDescription = Texts.s(R.string.dock_search)
    search.setOnClickListener { listener.onSearch() }
    row.addView(search, LinearLayout.LayoutParams(dp(48), dp(48)))
    bell.setOnClickListener { listener.onNotifications() }
    row.addView(bell, LinearLayout.LayoutParams(dp(48), dp(48)))

    addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).also { it.gravity = Gravity.CENTER_VERTICAL })
    updateBadge()
    updateClock()
  }

  private fun reducedMotion(): Boolean = try {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
  } catch (_: Throwable) {
    false
  }

  fun setData(titleText: String?, nextStatus: DockStatus?, nextTurn: TopBarTurnStatus?) {
    val clean = titleText?.trim()?.takeIf { it.isNotEmpty() }?.take(64) ?: "A House Divided"
    pageTitle = clean
    status = nextStatus
    turn = nextTurn
    title.text = clean
    val line = TopBarFormat.dateLine(nextTurn, nextStatus)
    if (line != null) {
      date.text = line
      dateRow.visibility = View.VISIBLE
      dateRow.contentDescription = Texts.s(R.string.dock_top_in_game_date, line)
    } else {
      date.text = ""
      dateRow.visibility = View.GONE
      dateRow.contentDescription = ""
    }
    val season = nextTurn?.seasonActive == true
    seasonActive = season
    orb.visibility = if (season) View.VISIBLE else View.GONE
    winter.active = season
    winter.invalidate()
    updateBadge()
    updateClock()
  }

  private fun updateBadge() {
    val count = status?.notifications ?: 0
    bell.setBadge(count)
    bell.contentDescription = if (count > 0) Texts.s(R.string.dock_top_notifications_unread, count)
      else Texts.s(R.string.dock_top_notifications)
  }

  private fun clockDescription(): String {
    val now = System.currentTimeMillis()
    val running = TopBarFormat.runningClock(turn, now)
    return if (running != null) {
      "${Texts.s(R.string.dock_top_turn_running)}. ${running.spoken}"
    } else {
      "${Texts.s(R.string.dock_top_turn)}. ${TopBarFormat.idleClock(status, now)}"
    }
  }

  private fun updateClock() {
    val now = System.currentTimeMillis()
    val running = TopBarFormat.runningClock(turn, now)
    if (running != null) {
      idleChip.visibility = View.GONE
      ring.visibility = View.VISIBLE
      ring.setRunning(running)
      val spoken = clockDescription()
      if (spoken != lastSpoken) {
        lastSpoken = spoken
        clock.contentDescription = spoken
        ViewCompat.setStateDescription(clock, running.spoken)
      }
    } else {
      ring.visibility = View.GONE
      idleChip.visibility = View.VISIBLE
      val text = TopBarFormat.idleClock(status, now)
      idleText.text = text
      val spoken = clockDescription()
      if (spoken != lastSpoken) {
        lastSpoken = spoken
        clock.contentDescription = spoken
        ViewCompat.setStateDescription(clock, text)
      }
    }
    requestLayout()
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
  }

  fun pause() {
    running = false
    handler.removeCallbacks(ticker)
  }

  /** Positions the bar under the status bar; mirrors the dock's width rules. */
  fun fit(left: Int, top: Int, right: Int, bottom: Int, keyboard: Boolean) {
    if (keyboard && autoHidden) return
    val available = if (width > 0) width else resources.displayMetrics.widthPixels
    val wide = DockShortcuts.isWide(resources.configuration.screenWidthDp)
    val sideGap = dp(SIDE_GAP_DP)
    val usable = max(0, available - left - right - sideGap * 2)
    val targetWidth = if (wide) usable else min(usable, dp(MAX_WIDTH_DP))
    val centreOffset = if (wide) 0 else max(0, (available - left - right - targetWidth) / 2 - 0)
    val params = layoutParams as? LayoutParams ?: return
    val newLeft = left + sideGap + centreOffset
    val newTop = top + dp(6)
    if (params.width != targetWidth || params.height != dp(HEIGHT_DP) ||
      params.leftMargin != newLeft || params.topMargin != newTop) {
      params.width = targetWidth
      params.height = dp(HEIGHT_DP)
      params.gravity = Gravity.TOP or Gravity.START
      params.leftMargin = newLeft
      params.topMargin = newTop
      layoutParams = params
    }
  }

  /** Auto-hide slides the top bar up and fades it out, leaving the page untouched. */
  fun setAutoHidden(hidden: Boolean, animate: Boolean = true) {
    if (autoHidden == hidden) return
    autoHidden = hidden
    animate().cancel()
    importantForAccessibility = if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
      else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    val targetY = if (hidden) -(height.coerceAtLeast(dp(HEIGHT_DP)) + dp(24)).toFloat() else 0f
    val targetAlpha = if (hidden) 0f else 1f
    if (animate && !reducedMotion()) {
      animate().translationY(targetY).alpha(targetAlpha).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
    } else {
      translationY = targetY
      alpha = targetAlpha
    }
  }

  override fun dispatchTouchEvent(ev: MotionEvent): Boolean = if (autoHidden) false else super.dispatchTouchEvent(ev)

  private inner class SeasonOrbView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val snow = Glyph.SNOW
    private val bounds = RectF()

    override fun onDraw(canvas: Canvas) {
      bounds.set(0f, 0f, width.toFloat(), height.toFloat())
      val top = if (palette.light) 0xffffffff.toInt() else DockM3.mix(palette.card, palette.selected, 0.22f)
      val bottom = if (palette.light) 0xffe4efff.toInt() else DockM3.mix(palette.page, palette.primary, 0.18f)
      paint.shader = android.graphics.LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), top, bottom, android.graphics.Shader.TileMode.CLAMP)
      canvas.drawRoundRect(bounds, dp(10).toFloat(), dp(10).toFloat(), paint)
      paint.shader = null
      paint.style = Paint.Style.STROKE
      paint.strokeWidth = dp(1).toFloat()
      paint.color = if (palette.light) DockM3.withAlpha(palette.primary, 0.22f) else DockM3.withAlpha(palette.selected, 0.34f)
      canvas.drawRoundRect(bounds.insetCopy(0.5f * density), dp(10).toFloat(), dp(10).toFloat(), paint)
      paint.style = Paint.Style.FILL
      val ink = if (palette.light) palette.primary else 0xffdbeafe.toInt()
      drawGlyph(canvas, snow, ink, width / 2f, height / 2f, min(width, height) * 0.46f, dp(1.5f).toFloat())
    }

    private fun RectF.insetCopy(amount: Float): RectF = RectF(left + amount, top + amount, right - amount, bottom - amount)
  }

  private inner class IconButtonView(context: Context, private val glyph: Glyph, private val palette: DockPalette) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeBounds = RectF()
    private var badge = 0

    init {
      minimumWidth = dp(48)
      minimumHeight = dp(48)
      isClickable = true
      isFocusable = true
      background = RippleDrawable(ColorStateList.valueOf(DockM3.withAlpha(palette.text, 0.16f)), null, null)
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
      ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          info.className = android.widget.Button::class.java.name
        }
      })
    }

    fun setBadge(count: Int) {
      if (badge == count) return
      badge = count
      contentDescription = if (count > 0) Texts.s(R.string.dock_top_notifications_unread, count)
        else Texts.s(R.string.dock_top_notifications)
      invalidate()
    }

    override fun onDraw(canvas: Canvas) {
      val cx = width / 2f
      val cy = height / 2f
      val visual = dp(32).toFloat()
      paint.style = Paint.Style.FILL
      paint.color = if (palette.light) DockM3.mix(palette.card, palette.primary, 0.06f)
        else DockM3.withAlpha(0xffffffff.toInt(), 0.065f)
      canvas.drawRoundRect(cx - visual / 2, cy - visual / 2, cx + visual / 2, cy + visual / 2, visual / 2, visual / 2, paint)
      drawGlyph(canvas, glyph, palette.text, cx, cy, dp(15).toFloat(), dp(1.6f).toFloat())
      if (glyph == Glyph.BELL && badge > 0) {
        val text = if (badge > 9) "9+" else badge.toString()
        badgeText.color = Color.WHITE
        badgeText.textSize = dp(8.5f).toFloat()
        badgeText.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        badgeText.textAlign = Paint.Align.CENTER
        val textWidth = badgeText.measureText(text)
        val badgeHeight = dp(15).toFloat()
        val badgeWidth = max(badgeHeight, textWidth + dp(8).toFloat())
        val right = cx + visual / 2 - dp(1).toFloat()
        val top = cy - visual / 2 - dp(4).toFloat()
        badgeBounds.set(right - badgeWidth, top, right, top + badgeHeight)
        badgePaint.color = palette.loss
        canvas.drawRoundRect(badgeBounds, badgeHeight / 2, badgeHeight / 2, badgePaint)
        badgePaint.style = Paint.Style.STROKE
        badgePaint.strokeWidth = dp(1.5f).toFloat()
        badgePaint.color = DockM3.topBarTop(palette)
        canvas.drawRoundRect(badgeBounds, badgeHeight / 2, badgeHeight / 2, badgePaint)
        badgePaint.style = Paint.Style.FILL
        val baseline = badgeBounds.centerY() - (badgeText.descent() + badgeText.ascent()) / 2f
        canvas.drawText(text, badgeBounds.centerX(), baseline, badgeText)
      }
    }
  }

  private inner class WinterView(context: Context) : View(context) {
    var active = false
      set(value) {
        if (field == value) return
        field = value
        invalidate()
      }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wire = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = dp(1).toFloat()
      color = DockM3.withAlpha(0xffffffff.toInt(), if (palette.light) 0.36f else 0.22f)
    }
    private val path = Path()
    private val bulbColors = intArrayOf(0xfff87171.toInt(), 0xff4ade80.toInt(), 0xfffbbf24.toInt(), 0xff60a5fa.toInt())

    init {
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      isClickable = false
      setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
      if (!active) return
      val w = width.toFloat()
      val h = height.toFloat()
      if (w <= 0f || h <= 0f) return
      val time = if (reducedMotion()) 0.0 else System.currentTimeMillis() / 1000.0
      val count = 16
      for (i in 0 until count) {
        val drift = (sin(time * 0.9 + i) * dp(7).toFloat()).toFloat()
        val rawX = i * dp(47).toFloat() + drift
        val x = ((rawX % w) + w) % w
        val speed = 22f + (i % 5) * 8f
        val rawY = (time * speed + i * 17.0).toFloat()
        val y = ((rawY % h) + h) % h - dp(6).toFloat()
        val radius = dp(1.1f + (i % 3) * 0.5f).toFloat()
        paint.color = DockM3.withAlpha(0xffffffff.toInt(), if (palette.light) 0.88f else 0.55f)
        canvas.drawCircle(x, y, radius, paint)
      }
      for (i in 0 until 3) {
        val x = w * (0.16f + i * 0.34f)
        val y = h * (0.24f + (i % 2) * 0.32f)
        drawGlyph(canvas, Glyph.SNOW, DockM3.withAlpha(if (palette.light) 0xff38bdf8.toInt() else 0xffe0f2fe.toInt(), 0.52f),
          x, y, dp(7).toFloat(), dp(1f).toFloat())
      }
      // A sagging light strand rides the bottom edge of the bar.
      val baseY = h - dp(2).toFloat()
      val sag = dp(7).toFloat()
      val bulbCount = 12
      val step = w / bulbCount
      path.reset()
      path.moveTo(0f, baseY)
      for (i in 0 until bulbCount) {
        val x0 = i * step
        val xMid = x0 + step / 2f
        val x1 = x0 + step
        path.quadTo(xMid, baseY + sag, x1, baseY)
      }
      canvas.drawPath(path, wire)
      for (i in 0 until bulbCount) {
        val x = (i + 0.5f) * step
        val y = baseY + sag * 0.78f + dp(1).toFloat()
        val color = bulbColors[i % bulbColors.size]
        paint.color = DockM3.withAlpha(color, 0.30f)
        canvas.drawCircle(x, y, dp(5.4f).toFloat(), paint)
        paint.color = color
        canvas.drawOval(x - dp(2.15f), y - dp(3.25f), x + dp(2.15f), y + dp(3.25f), paint)
        paint.color = DockM3.withAlpha(0xffffffff.toInt(), 0.72f)
        canvas.drawCircle(x - dp(0.55f), y - dp(0.9f), dp(0.72f).toFloat(), paint)
      }
      if (!reducedMotion()) postInvalidateOnAnimation()
    }
  }

  private inner class TurnRingView(context: Context) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private var paletteRef: DockPalette = palette
    private var fraction = 1f
    private var label = ""
    private val rect = RectF()

    fun setPalette(next: DockPalette) {
      paletteRef = next
      fill.color = DockM3.withAlpha(next.primary, 0.10f)
      track.color = DockM3.withAlpha(next.muted, 0.28f)
      arc.color = if (next.light) next.primary else next.selected
      textPaint.color = if (next.light) next.primary else next.selected
      invalidate()
    }

    fun setRunning(running: TopBarRunningClock) {
      fraction = running.fraction
      label = running.text
      invalidate()
    }

    override fun onDraw(canvas: Canvas) {
      val w = width.toFloat()
      val h = height.toFloat()
      val cx = w / 2f
      val cy = h / 2f
      val stroke = dp(2.8f).toFloat()
      fill.color = DockM3.withAlpha(paletteRef.primary, 0.10f)
      canvas.drawCircle(cx, cy, min(w, h) / 2f - dp(0.8f), fill)
      val radius = min(w, h) / 2f - dp(6f)
      track.strokeWidth = stroke
      arc.strokeWidth = stroke
      rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
      canvas.drawArc(rect, 0f, 360f, false, track)
      canvas.drawArc(rect, -90f, 360f * fraction, false, arc)
      textPaint.textSize = dp(7.6f).toFloat()
      textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
      textPaint.fontFeatureSettings = "tnum"
      val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
      canvas.drawText(label, cx, baseline, textPaint)
    }
  }

  private inner class LineIconView(context: Context, private val glyph: Glyph, private val size: Int, private val color: Int) : View(context) {
    init {
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      setWillNotDraw(false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
      setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
      drawGlyph(canvas, glyph, color, width / 2f, height / 2f, min(width, height) * 0.46f, dp(1.4f).toFloat())
    }
  }

  private fun drawGlyph(canvas: Canvas, glyph: Glyph, color: Int, cx: Float, cy: Float, radius: Float, stroke: Float) {
    val paint = iconPaint(color, stroke)
    when (glyph) {
      Glyph.CALENDAR -> {
        val r = radius * 0.9f
        val left = cx - r
        val top = cy - r * 0.8f
        val right = cx + r
        val bottom = cy + r
        canvas.drawRoundRect(left, top, right, bottom, r * 0.3f, r * 0.3f, paint)
        canvas.drawLine(left + r * 0.45f, top - r * 0.25f, left + r * 0.45f, top + r * 0.35f, paint)
        canvas.drawLine(right - r * 0.45f, top - r * 0.25f, right - r * 0.45f, top + r * 0.35f, paint)
        canvas.drawLine(left + r * 0.12f, top + r * 0.62f, right - r * 0.12f, top + r * 0.62f, paint)
      }
      Glyph.CLOCK -> {
        canvas.drawCircle(cx, cy, radius * 0.92f, paint)
        canvas.drawLine(cx, cy - radius * 0.62f, cx, cy, paint)
        canvas.drawLine(cx, cy, cx + radius * 0.48f, cy + radius * 0.28f, paint)
      }
      Glyph.SEARCH -> {
        val r = radius * 0.62f
        canvas.drawCircle(cx - radius * 0.18f, cy - radius * 0.18f, r, paint)
        canvas.drawLine(cx + radius * 0.26f, cy + radius * 0.26f, cx + radius * 0.85f, cy + radius * 0.85f, paint)
      }
      Glyph.BELL -> {
        val path = Path()
        val left = cx - radius * 0.78f
        val right = cx + radius * 0.78f
        val top = cy - radius * 0.88f
        val bottom = cy + radius * 0.38f
        path.moveTo(left, bottom)
        path.lineTo(right, bottom)
        path.cubicTo(cx + radius * 0.42f, bottom - radius * 0.22f, right - radius * 0.12f, cy - radius * 0.2f, right - radius * 0.18f, top + radius * 0.22f)
        path.cubicTo(cx + radius * 0.45f, top, cx - radius * 0.45f, top, left + radius * 0.18f, top + radius * 0.22f)
        path.cubicTo(left + radius * 0.12f, cy - radius * 0.2f, cx - radius * 0.42f, bottom - radius * 0.22f, left, bottom)
        canvas.drawPath(path, paint)
        canvas.drawArc(cx - radius * 0.28f, bottom - radius * 0.18f, cx + radius * 0.28f, bottom + radius * 0.38f, 0f, 180f, false, paint)
      }
      Glyph.SNOW -> {
        val r = radius * 0.92f
        for (i in 0 until 3) {
          val angle = Math.PI / 3.0 * i - Math.PI / 2.0
          val dx = (cos(angle) * r).toFloat()
          val dy = (sin(angle) * r).toFloat()
          canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, paint)
        }
        for (i in 0 until 6) {
          val angle = Math.PI / 3.0 * i - Math.PI / 2.0
          val bx = cx + (cos(angle) * r * 0.62f).toFloat()
          val by = cy + (sin(angle) * r * 0.62f).toFloat()
          for (branch in listOf(-0.7, 0.7)) {
            val a = angle + branch
            canvas.drawLine(bx, by, bx + (cos(a) * r * 0.28f).toFloat(), by + (sin(a) * r * 0.28f).toFloat(), paint)
          }
        }
      }
    }
  }

  private fun iconPaint(color: Int, stroke: Float): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    this.color = color
    style = Paint.Style.STROKE
    strokeWidth = stroke
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
}

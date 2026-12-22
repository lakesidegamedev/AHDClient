package net.lakesidegames.ahdclient

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * Material 3 bottom sheet for reordering, removing, adding and resetting the
 * bottom bar links. Accessible move up/down, remove, add and reset actions
 * instead of a drag grid, so every action works with TalkBack and switch
 * access. Changes apply and persist as they are made.
 */
class DockCustomizeSheet(
  private val activity: Activity,
  private val palette: DockPalette,
  private val baseTabs: List<DockTab>,
  startOrder: List<String>,
  private val inboxUnread: Int = 0,
  private val onChange: (List<String>) -> Unit,
  private val onReset: () -> Unit,
  private val onDismiss: () -> Unit,
) {
  private val dialog = BottomSheetDialog(activity)
  private val column = LinearLayout(activity)
  private val density = activity.resources.displayMetrics.density
  private var currentOrder = startOrder.toMutableList()

  private fun dp(value: Int) = (value * density + 0.5f).toInt()

  private fun ripple(color: Int = palette.text) =
    RippleDrawable(ColorStateList.valueOf(DockM3.withAlpha(color, 0.14f)), null, null)

  private fun text(size: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
    setTextColor(color)
    if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
  }

  private fun buttonRole(view: View) {
    ViewCompat.setAccessibilityDelegate(view, object : AccessibilityDelegateCompat() {
      override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.className = android.widget.Button::class.java.name
      }
    })
  }

  private fun header(): View {
    val row = LinearLayout(activity).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.TOP
      setPadding(dp(4), dp(4), dp(4), dp(8))
    }
    val titles = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
    }
    titles.addView(text(20f, palette.text, bold = true).apply {
      text = Texts.s(R.string.dock_customize_bottom)
      ViewCompat.setAccessibilityHeading(this, true)
    })
    titles.addView(text(12f, palette.muted).apply {
      text = Texts.s(R.string.dock_customize_subtitle)
      setPadding(0, dp(4), 0, 0)
    })
    row.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    val done = text(14f, palette.onPrimary, bold = true).apply {
      text = Texts.s(R.string.dock_customize_done)
      gravity = Gravity.CENTER
      minHeight = dp(48)
      minimumHeight = dp(48)
      minWidth = dp(64)
      setPadding(dp(18), 0, dp(18), 0)
      background = GradientDrawable().apply {
        setColor(palette.primary)
        cornerRadius = dp(20).toFloat()
      }
      isClickable = true
      isFocusable = true
      buttonRole(this)
      setOnClickListener { dismiss() }
    }
    row.addView(done, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).also {
      it.leftMargin = dp(12)
    })
    return row
  }

  private fun caption(label: String) = text(11f, if (palette.light) palette.primary else palette.selected, bold = true).apply {
    text = label.uppercase()
    letterSpacing = 0.12f
    setPadding(dp(4), dp(16), dp(4), dp(6))
    ViewCompat.setAccessibilityHeading(this, true)
  }

  private fun listBackground() = GradientDrawable().apply {
    setColor(DockM3.mix(palette.card, palette.page, if (palette.light) 0.02f else 0.18f))
    setStroke(maxOf(1, dp(1)), DockM3.withAlpha(palette.border, 0.75f))
    cornerRadius = dp(16).toFloat()
  }

  private fun divider() = View(activity).apply {
    setBackgroundColor(DockM3.withAlpha(palette.border, 0.55f))
  }

  private fun glyphButton(glyph: String, description: String, enabled: Boolean, onClick: () -> Unit): TextView {
    val button = text(18f, if (enabled) palette.text else palette.muted).apply {
      this.text = glyph
      gravity = Gravity.CENTER
      minWidth = dp(48)
      minHeight = dp(48)
      minimumWidth = dp(48)
      minimumHeight = dp(48)
      contentDescription = description
      alpha = if (enabled) 1f else 0.32f
      isClickable = enabled
      isFocusable = enabled
      background = if (enabled) ripple() else null
      buttonRole(this)
      if (enabled) setOnClickListener { onClick() }
    }
    return button
  }

  private fun activeRow(tab: DockTab, index: Int, count: Int): View {
    val row = LinearLayout(activity).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      minimumHeight = dp(52)
      setPadding(dp(10), dp(2), dp(2), dp(2))
    }
    val icon = PixelIconView(activity).apply {
      setIcon(tab.icon)
      setTint(palette.muted)
    }
    row.addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)).also { it.marginEnd = dp(10) })
    row.addView(text(14f, palette.text).apply {
      text = tab.label
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    row.addView(glyphButton("\u2191", Texts.s(R.string.dock_customize_move_up, tab.label), index > 0) {
      currentOrder = DockCustomize.move(currentOrder, tab.id, -1).toMutableList()
      onChange(ArrayList(currentOrder))
      render()
    })
    row.addView(glyphButton("\u2193", Texts.s(R.string.dock_customize_move_down, tab.label), index < count - 1) {
      currentOrder = DockCustomize.move(currentOrder, tab.id, 1).toMutableList()
      onChange(ArrayList(currentOrder))
      render()
    })
    row.addView(glyphButton("\u2212", Texts.s(R.string.dock_customize_remove, tab.label), count > DockCustomize.MIN_VISIBLE) {
      currentOrder = DockCustomize.remove(currentOrder, tab.id).toMutableList()
      onChange(ArrayList(currentOrder))
      render()
    })
    return row
  }

  private fun addRow(tab: DockTab): View {
    val row = LinearLayout(activity).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      minimumHeight = dp(52)
      setPadding(dp(12), dp(2), dp(12), dp(2))
      isClickable = true
      isFocusable = true
      background = ripple()
      contentDescription = Texts.s(R.string.dock_customize_add_link, tab.label)
      buttonRole(this)
      setOnClickListener {
        currentOrder = DockCustomize.add(currentOrder, tab.id).toMutableList()
        onChange(ArrayList(currentOrder))
        render()
      }
    }
    val icon = PixelIconView(activity).apply {
      setIcon(tab.icon)
      setTint(palette.muted)
    }
    row.addView(icon, LinearLayout.LayoutParams(dp(20), dp(20)).also { it.marginEnd = dp(10) })
    row.addView(text(14f, palette.text).apply {
      text = tab.label
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    if (tab.id == "inbox" && inboxUnread > 0) {
      val badge = text(10f, palette.onPrimary, bold = true).apply {
        text = if (inboxUnread > 99) "99+" else inboxUnread.toString()
        gravity = Gravity.CENTER
        minWidth = dp(20)
        minHeight = dp(20)
        setPadding(dp(5), 0, dp(5), 0)
        background = GradientDrawable().apply {
          setColor(palette.primary)
          cornerRadius = dp(10).toFloat()
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
      }
      row.addView(badge, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(20)).also { it.marginEnd = dp(6) })
    }
    row.addView(text(20f, if (palette.light) palette.primary else palette.selected).apply {
      text = "+"
      gravity = Gravity.CENTER
      minWidth = dp(36)
      minHeight = dp(36)
      importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    })
    return row
  }

  private fun note(label: String) = text(13f, palette.muted).apply {
    text = label
    setPadding(dp(6), dp(6), dp(6), dp(8))
  }

  private fun render() {
    column.removeAllViews()
    column.addView(header())
    column.addView(caption(Texts.s(R.string.dock_customize_in_bar)))
    val active = DockCustomize.customizableTabs(baseTabs, currentOrder)
    val list = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
      background = listBackground()
      clipToOutline = true
    }
    active.forEachIndexed { index, tab ->
      if (index > 0) list.addView(divider(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, dp(1))))
      list.addView(activeRow(tab, index, active.size), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    column.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

    column.addView(caption(Texts.s(R.string.dock_customize_add)))
    val canAdd = DockCustomize.canAdd(baseTabs, currentOrder)
    val addable = DockCustomize.addableTabs(baseTabs, currentOrder)
    if (!canAdd) {
      column.addView(note(Texts.s(R.string.dock_customize_full)))
    } else if (addable.isEmpty()) {
      column.addView(note(Texts.s(R.string.dock_customize_none)))
    } else {
      val addList = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = listBackground()
        clipToOutline = true
      }
      addable.forEachIndexed { index, tab ->
        if (index > 0) addList.addView(divider(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, dp(1))))
        addList.addView(addRow(tab), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
      }
      column.addView(addList, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    val reset = text(14f, if (palette.light) palette.primary else palette.selected, bold = true).apply {
      text = Texts.s(R.string.dock_customize_reset)
      gravity = Gravity.CENTER_VERTICAL
      minimumHeight = dp(48)
      minHeight = dp(48)
      isClickable = true
      isFocusable = true
      contentDescription = Texts.s(R.string.dock_customize_reset)
      background = ripple(palette.primary)
      buttonRole(this)
      setOnClickListener {
        currentOrder = baseTabs.map { it.id }.take(DockCustomize.MAX_VISIBLE).toMutableList()
        onReset()
        render()
      }
    }
    column.addView(reset, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).also {
      it.topMargin = dp(10)
    })
  }

  fun show() {
    val scroll = ScrollView(activity).apply {
      isFillViewport = true
      isVerticalScrollBarEnabled = false
      addView(column, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    column.orientation = LinearLayout.VERTICAL
    column.setPadding(dp(18), dp(18), dp(18), dp(14))
    column.background = GradientDrawable().apply {
      setColor(if (palette.light) palette.card else DockM3.mix(palette.card, palette.page, 0.12f))
      cornerRadius = dp(28).toFloat()
      setStroke(maxOf(1, dp(1)), DockM3.topBarBorder(palette))
    }
    val wrapper = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(10), dp(8), dp(10), dp(12))
      addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    render()
    dialog.setContentView(wrapper)
    dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.setBackgroundColor(Color.TRANSPARENT)
    dialog.behavior.apply {
      state = BottomSheetBehavior.STATE_EXPANDED
      skipCollapsed = true
    }
    dialog.setOnDismissListener { onDismiss() }
    dialog.show()
  }

  fun dismiss() {
    if (dialog.isShowing) dialog.dismiss()
  }
}

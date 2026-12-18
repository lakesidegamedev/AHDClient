package net.lakesidegames.ahdclient

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.view.Gravity
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Search suggestions live only for this open sheet and its current query. */
class DockSearchSheet(
  private val activity: Activity,
  private val origin: String,
  private val palette: DockPalette,
  private val initialQuery: String,
  private val recentPages: List<Pair<String, String>> = emptyList(),
  private val remember: (String) -> Unit,
  private val onClose: () -> Unit,
  private val open: (String) -> Unit,
  private val allResults: (String) -> Unit,
) {
  private val dialog = BottomSheetDialog(activity)
  private val input = EditText(activity)
  private val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
  private val main = Handler(Looper.getMainLooper())
  private val worker = Executors.newSingleThreadExecutor()
  private var pending: Runnable? = null
  @Volatile private var generation = 0
  private val connection = AtomicReference<HttpURLConnection?>()
  private val cancellations = Executors.newSingleThreadExecutor()
  private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

  private data class Result(val group: String, val title: String, val subtitle: String, val href: String)
  fun dismiss() = dialog.dismiss()

  fun show() {
    val cardBg = GradientDrawable().apply {
      setColor(palette.card)
      setStroke(dp(1).coerceAtLeast(1), palette.border)
      cornerRadius = dp(24).toFloat()
    }
    val column = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
      background = cardBg
      setPadding(dp(16), dp(12), dp(16), dp(12))
    }
    input.apply {
      isSaveEnabled = false
      imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
      hint = Texts.s(R.string.dock_search_hint)
      setTextColor(palette.text)
      setHintTextColor(palette.muted)
      filters = arrayOf(InputFilter.LengthFilter(200))
      setSingleLine(true)
      doAfterTextChanged { queryChanged(it.toString().trim()) }
      setOnEditorActionListener { _, action, _ ->
        if (action == EditorInfo.IME_ACTION_SEARCH) { submit(); true } else false
      }
    }
    column.addView(input)
    // Compact ~3-4 scrollable results inside the rounded card, never full page.
    column.addView(ScrollView(activity).apply { addView(rows) }, LinearLayout.LayoutParams(-1, dp(216)))
    val wrapper = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(10), 0, dp(10), dp(10))
      addView(column, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    dialog.setContentView(wrapper)
    dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    dialog.findViewById<android.view.View>(com.google.android.material.R.id.design_bottom_sheet)?.setBackgroundColor(Color.TRANSPARENT)
    dialog.behavior.apply { state = BottomSheetBehavior.STATE_EXPANDED; skipCollapsed = true }
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    dialog.setOnDismissListener {
      generation++
      pending?.let(main::removeCallbacks)
      worker.shutdownNow()
      cancelRequest()
      cancellations.shutdown()
      onClose()
    }
    dialog.show()
    if (initialQuery.isNotEmpty()) {
      input.setText(initialQuery)
      input.selectAll()
    } else {
      showRecents()
    }
    input.requestFocus()
    input.post { (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
  }

  private fun queryChanged(term: String) {
    val version = ++generation
    pending?.let(main::removeCallbacks)
    cancelRequest()
    rows.removeAllViews()
    if (term.length < 2) {
      showRecents()
      return
    }
    val job = Runnable {
      showStatus(R.string.dock_search_loading)
      val uri = Uri.parse(origin).buildUpon().path("/api/search/universal").appendQueryParameter("view", "dock").appendQueryParameter("q", term).build()
      val cookie = CookieManager.getInstance().getCookie(uri.toString())
      worker.execute {
        val request = URL(uri.toString()).openConnection() as HttpURLConnection
        try {
          connection.set(request)
          if (version != generation) return@execute
          request.connectTimeout = 6000
          request.readTimeout = 6000
          request.instanceFollowRedirects = false
          request.useCaches = false
          request.setRequestProperty("Accept", "application/json")
          if (!cookie.isNullOrEmpty()) request.setRequestProperty("Cookie", cookie)
          val items = request.inputStream.bufferedReader().use { JSONObject(it.readText()).getJSONArray("results") }
          val results = (0 until minOf(items.length(), 12)).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val href = DockModel.safePath(item.optString("href")) ?: return@mapNotNull null
            Result(item.optString("groupTitle"), item.optString("title"), item.optString("subtitle"), href)
          }
          main.post {
            if (version == generation && dialog.isShowing) {
              rows.removeAllViews()
              if (results.isEmpty()) showStatus(R.string.dock_search_empty)
              var previousGroup = ""
              for ((group, title, subtitle, href) in results) {
                if (group.isNotBlank() && previousGroup != group) {
                  previousGroup = group
                  rows.addView(TextView(activity).apply {
                    text = group
                    textSize = 14f
                    setTextColor(palette.muted)
                    setPadding(0, dp(12), 0, dp(4))
                    androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
                  })
                }
                val row = LinearLayout(activity).apply {
                  orientation = LinearLayout.VERTICAL
                  gravity = Gravity.CENTER_VERTICAL
                  minimumHeight = dp(48)
                  isFocusable = true
                  setOnClickListener { select(href) }
                }
                row.addView(TextView(activity).apply { text = title; textSize = 16f; setTextColor(palette.text); setTypeface(typeface, Typeface.BOLD) })
                if (subtitle.isNotBlank()) row.addView(TextView(activity).apply { text = subtitle; setTextColor(palette.muted) })
                rows.addView(row)
              }
              if (results.isNotEmpty()) rows.addView(TextView(activity).apply {
                text = Texts.s(R.string.dock_search_all)
                setTextColor(palette.text)
                minHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                setOnClickListener { submit() }
              })
            }
          }
        } catch (_: Exception) {
          main.post { if (version == generation && dialog.isShowing) showStatus(R.string.dock_search_error) }
        } finally {
          request.disconnect()
          connection.compareAndSet(request, null)
        }
      }
    }
    pending = job
    main.postDelayed(job, 320)
  }

  private fun cancelRequest() {
    connection.getAndSet(null)?.let { request ->
      cancellations.execute { request.disconnect() }
    }
  }

  private fun showStatus(resource: Int) {
    rows.removeAllViews()
    rows.addView(TextView(activity).apply {
      text = Texts.s(resource)
      setTextColor(palette.muted)
      setPadding(0, dp(12), 0, dp(12))
      accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
    })
  }

  private fun submit() {
    val term = input.text.toString().trim()
    if (term.length < 2) return
    remember(term)
    dialog.dismiss()
    allResults(term)
  }

  private fun showRecents() {
    rows.removeAllViews()
    if (recentPages.isEmpty()) return
    rows.addView(TextView(activity).apply {
      text = "Recent"
      textSize = 13f
      setTextColor(palette.muted)
      setPadding(0, dp(8), 0, dp(4))
      androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
    })
    for ((title, href) in recentPages.take(4)) {
      val row = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        isFocusable = true
        setOnClickListener {
          performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
          dialog.dismiss()
          open(href)
        }
      }
      row.addView(TextView(activity).apply { text = title; textSize = 15f; setTextColor(palette.text); setTypeface(typeface, Typeface.BOLD) })
      row.addView(TextView(activity).apply { text = href; textSize = 12f; setTextColor(palette.muted) })
      rows.addView(row)
    }
  }

  private fun select(path: String) {
    input.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    remember(input.text.toString().trim())
    dialog.dismiss()
    open(path)
  }
}

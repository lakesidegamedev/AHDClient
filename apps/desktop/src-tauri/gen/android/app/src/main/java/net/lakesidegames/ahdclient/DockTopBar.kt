package net.lakesidegames.ahdclient

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

/** Parses the ISO timestamps the game sends, with or without milliseconds. */
object DockTime {
  private val PATTERNS = listOf(
    "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
    "yyyy-MM-dd'T'HH:mm:ssXXX",
    "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
    "yyyy-MM-dd'T'HH:mm:ss'Z'",
  )

  fun parseIso(value: String?): Long? {
    val text = value?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
    for (pattern in PATTERNS) {
      val parsed = CompanionSafety.get("dock time parse", null as Long?) {
        SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(text)?.time
      }
      if (parsed != null) return parsed
    }
    return null
  }
}

/**
 * The small payload the game sends on `ahd:turn-status` (from
 * `/api/game/turn/status`). Only the fields the top bar needs are kept.
 * Pure Kotlin plus org.json so parsing and the countdown are unit tested on
 * the JVM.
 */
data class TopBarTurnStatus(
  val processing: Boolean = false,
  val estimatedTurnDurationMs: Long? = null,
  val processingStartedAt: Long? = null,
  val processingProgress: Double? = null,
  val seasonActive: Boolean = false,
  val gameDateLabel: String? = null,
  val currentTurn: Int? = null,
  val active: Boolean = true,
  val processingPhaseLabel: String? = null,
  /** When the status arrived, the fallback start for a turn without a start time. */
  val receivedAt: Long = 0L,
) {
  companion object {
    fun parse(json: String, now: Long = System.currentTimeMillis()): TopBarTurnStatus? =
      try {
        parse(JSONObject(json), now)
      } catch (_: Exception) {
        null
      }

    fun parse(raw: JSONObject, now: Long = System.currentTimeMillis()): TopBarTurnStatus {
      val estimate = if (raw.has("estimatedTurnDurationMs") && !raw.isNull("estimatedTurnDurationMs")) {
        raw.optDouble("estimatedTurnDurationMs", Double.NaN).takeIf { it.isFinite() && it > 0 }?.toLong()
      } else null
      val progress = if (raw.has("processingProgress") && !raw.isNull("processingProgress")) {
        raw.optDouble("processingProgress", Double.NaN).takeIf { it.isFinite() }
      } else null
      val season = raw.optJSONObject("season")
      val gameDate = raw.optJSONObject("gameDate")
      val currentTurn = if (raw.has("currentTurn") && !raw.isNull("currentTurn")) {
        raw.optInt("currentTurn", -1).takeIf { it > 0 }
      } else null
      val phaseLabel = raw.optString("processingPhaseLabel").trim().takeIf { it.isNotEmpty() && it != "null" }
      return TopBarTurnStatus(
        processing = raw.optBoolean("isProcessing", false),
        estimatedTurnDurationMs = estimate,
        processingStartedAt = DockTime.parseIso(raw.optString("processingStartedAt").takeIf { raw.has("processingStartedAt") }),
        processingProgress = progress,
        seasonActive = season?.optBoolean("active", false) ?: false,
        gameDateLabel = gameDate?.optString("label")?.trim()?.takeIf { it.isNotEmpty() && it != "null" },
        currentTurn = currentTurn,
        active = raw.optBoolean("isActive", true),
        processingPhaseLabel = phaseLabel,
        receivedAt = now,
      )
    }
  }
}

/** What the top bar clock shows right now. */
data class TopBarRunningClock(
  val remainingMs: Long,
  /** Share of the estimate still remaining, clamped to 0.06..1 so the ring never vanishes. */
  val fraction: Float,
  val finishing: Boolean,
) {
  val text: String get() = if (finishing) "..." else "${ceil(remainingMs / 1000.0).toInt()}s"
  val spoken: String
    get() = if (finishing) Texts.s(R.string.dock_top_turn_finishing)
    else Texts.s(R.string.dock_top_turn_remaining, ceil(remainingMs / 1000.0).toInt())
}

object TopBarFormat {
  private const val DEFAULT_ESTIMATE_MS = 30_000L

  /** Formats the server date: "March, Week 2, 1953" becomes "Week 2 · March 1953". */
  fun formatGameDate(raw: String?): String? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parts = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.size >= 3 && parts[1].lowercase(Locale.US).startsWith("week")) {
      return "${parts[1]} · ${parts[0]} ${parts[2]}"
    }
    if (parts.size == 2 && parts[1].lowercase(Locale.US).startsWith("week")) {
      return "${parts[1]} · ${parts[0]}"
    }
    return text.replace(", ", " · ")
  }

  /** The date under the title; the turn status is fresher, the snapshot fills in offline. */
  fun dateLine(turn: TopBarTurnStatus?, status: DockStatus?): String? {
    val fromTurn = formatGameDate(turn?.gameDateLabel)
    if (fromTurn != null) return fromTurn
    val fromStatus = formatGameDate(status?.turnDate)
    if (fromStatus != null) return fromStatus
    return status?.turnNumber?.let { Texts.s(R.string.dock_turn_title, it) }
  }

  /** The idle chip: the next turn countdown, "Paused", or the current turn. */
  fun idleClock(status: DockStatus?, now: Long): String {
    if (status == null) return "-"
    if (!status.turnActive) return Texts.s(R.string.dock_paused)
    val next = status.nextTurnAt
    if (next != null) {
      val remaining = next - now
      val text = DockFormat.clock(remaining, active = true)
      if (text.isNotEmpty()) return text
    }
    val turn = status.turnNumber
    if (turn != null) return Texts.s(R.string.dock_turn_title, turn)
    return "-"
  }

  /** The next turn as a ring: share of the hour left and a short label. Null when there is no countdown to draw. */
  fun idleRing(status: DockStatus?, now: Long): Pair<Float, String>? {
    val next = status?.takeIf { it.turnActive }?.nextTurnAt ?: return null
    val remaining = next - now
    if (remaining <= 0L) return null
    val label = when {
      remaining < 60_000L -> "${ceil(remaining / 1000.0).toInt()}s"
      remaining < 6_000_000L -> "${ceil(remaining / 60_000.0).toInt()}m"
      else -> "${ceil(remaining / 3_600_000.0).toInt()}h"
    }
    return Pair((remaining / 3_600_000.0).coerceIn(0.06, 1.0).toFloat(), label)
  }

  /** True when under 5 minutes remain before the next turn fires. */
  fun isTurnSoon(status: DockStatus?, now: Long): Boolean {
    val next = status?.takeIf { it.turnActive }?.nextTurnAt ?: return false
    val remaining = next - now
    return remaining in 1L..300_000L
  }

  /** The depleting ring while a turn is processing; null when no turn is running. */
  fun runningClock(turn: TopBarTurnStatus?, now: Long): TopBarRunningClock? {
    val current = turn ?: return null
    if (!current.processing) return null
    val total = max(1L, current.estimatedTurnDurationMs ?: DEFAULT_ESTIMATE_MS)
    val started = current.processingStartedAt ?: current.receivedAt
    val elapsed = max(0L, now - started)
    val remaining = max(0L, total - elapsed)
    val fraction = (remaining.toDouble() / total.toDouble()).coerceIn(0.06, 1.0).toFloat()
    return TopBarRunningClock(remaining, fraction, remaining <= 50L)
  }

  /** The ring spoken state, stable enough not to chatter every second. */
  fun turnSpoken(turn: TopBarTurnStatus?, status: DockStatus?, now: Long): String {
    val running = runningClock(turn, now) ?: return idleClock(status, now)
    return running.spoken
  }
}

/** Material 3 tonal surface helpers shared by the top bar and dock. */
object DockM3 {
  fun mix(from: Int, to: Int, fraction: Float): Int {
    val t = fraction.coerceIn(0f, 1f)
    fun channel(shift: Int): Int {
      val a = (from shr shift) and 0xff
      val b = (to shr shift) and 0xff
      return (a + ((b - a) * t)).toInt().coerceIn(0, 255)
    }
    return (0xff shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
  }

  fun withAlpha(color: Int, alpha: Float): Int =
    (color and 0x00ffffff) or (((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()) shl 24)

  fun topBarTop(palette: DockPalette): Int =
    if (palette.light) mix(0xffffffff.toInt(), palette.card, 0.08f)
    else mix(mix(palette.card, palette.selected, 0.08f), 0xffffffff.toInt(), 0.03f)

  fun topBarBottom(palette: DockPalette): Int =
    if (palette.light) mix(0xfff1f4fb.toInt(), palette.card, 0.08f)
    else mix(palette.card, palette.page, 0.38f)

  fun dockTop(palette: DockPalette): Int =
    if (palette.light) 0xffffffff.toInt()
    else mix(palette.card, 0xffffffff.toInt(), 0.045f)

  fun dockBottom(palette: DockPalette): Int =
    if (palette.light) mix(0xfff7f9fd.toInt(), palette.card, 0.04f)
    else mix(palette.card, palette.page, 0.34f)

  fun activePill(palette: DockPalette): Int =
    mix(palette.card, palette.selected, if (palette.light) 0.14f else 0.19f)

  fun tonalButton(palette: DockPalette, surface: Int): Int =
    if (palette.light) mix(surface, palette.primary, 0.07f)
    else withAlpha(0xffffffff.toInt(), 0.08f)

  fun topBarBorder(palette: DockPalette): Int =
    if (palette.light) withAlpha(palette.border, 0.65f) else withAlpha(0xffffffff.toInt(), 0.11f)
}

/** Optional bottom bar links. Same six choices as iOS. */
object DockCustomize {
  const val MAX_VISIBLE = 6
  const val MIN_VISIBLE = 2

  fun optionalTabs(): List<DockTab> = listOf(
    DockTab("briefing", Texts.s(R.string.dock_briefing), DockModel.BRIEFING_ICON, app = AppAction.BRIEFING),
    DockTab("ask", Texts.s(R.string.dock_ask), DockModel.ASK_ICON, app = AppAction.ASK),
    DockTab("inbox", Texts.s(R.string.dock_inbox), DockModel.INBOX_ICON, app = AppAction.INBOX, activePrefixes = listOf("/notifications")),
    DockTab("world", Texts.s(R.string.dock_world), DockModel.WORLD_ICON, href = "/world", activePrefixes = listOf("/world")),
    DockTab("market", Texts.s(R.string.dock_market), DockModel.MARKET_ICON, href = "/market", activePrefixes = listOf("/market", "/stockmarket")),
    DockTab("help", Texts.s(R.string.dock_help), DockModel.HELP_ICON, href = "/wiki", activePrefixes = listOf("/wiki", "/help")),
  )

  fun allTabs(base: List<DockTab>): List<DockTab> {
    val seen = LinkedHashMap<String, DockTab>()
    for (tab in base) seen[tab.id] = tab
    for (tab in optionalTabs()) if (!seen.containsKey(tab.id)) seen[tab.id] = tab
    return seen.values.toList()
  }

  /** The ids currently in the bar, capped at six. */
  fun activeIds(base: List<DockTab>, order: List<String>?): List<String> {
    val source = if (order.isNullOrEmpty()) base.map { it.id } else order
    return source.distinct().take(MAX_VISIBLE)
  }

  /** Applies a saved order to the server tabs. An unusable order falls back to the server tabs. */
  fun visibleTabs(base: List<DockTab>, order: List<String>?): List<DockTab> {
    if (order == null) return base.take(MAX_VISIBLE)
    val all = allTabs(base)
    val chosen = order.mapNotNull { id -> all.firstOrNull { it.id == id } }.distinctBy { it.id }.take(MAX_VISIBLE)
    return if (chosen.size >= MIN_VISIBLE) chosen else base.take(MAX_VISIBLE)
  }

  fun customizableTabs(base: List<DockTab>, order: List<String>?): List<DockTab> {
    val all = allTabs(base)
    return activeIds(base, order).mapNotNull { id -> all.firstOrNull { it.id == id } }
  }

  fun addableTabs(base: List<DockTab>, order: List<String>?): List<DockTab> {
    val used = activeIds(base, order).toSet()
    return allTabs(base).filter { it.id !in used }
  }

  fun canAdd(base: List<DockTab>, order: List<String>?): Boolean =
    activeIds(base, order).size < MAX_VISIBLE

  fun move(order: List<String>, id: String, delta: Int): List<String> {
    val index = order.indexOf(id)
    if (index < 0) return order
    val target = index + delta
    if (target !in order.indices) return order
    val next = order.toMutableList()
    val moved = next.removeAt(index)
    next.add(target, moved)
    return next
  }

  fun remove(order: List<String>, id: String): List<String> {
    if (order.size <= MIN_VISIBLE) return order
    val next = order.filter { it != id }
    return if (next.size == order.size) order else next
  }

  fun add(order: List<String>, id: String): List<String> {
    if (order.size >= MAX_VISIBLE || id in order) return order
    return order + id
  }

  /** The starting order for a customization session: the saved one, or the tabs on screen. */
  fun startOrder(base: List<DockTab>, currentTabs: List<DockTab>, saved: List<String>?): List<String> {
    if (!saved.isNullOrEmpty()) return activeIds(base, saved)
    return currentTabs.map { it.id }.distinct().take(MAX_VISIBLE)
  }
}

object DockCustomOrderCodec {
  fun encode(ids: List<String>?): String? {
    if (ids == null) return null
    val array = org.json.JSONArray()
    for (id in ids.take(DockCustomize.MAX_VISIBLE)) DockModel.id(id)?.let { array.put(it) }
    return array.toString()
  }

  fun decode(raw: String?): List<String>? {
    if (raw.isNullOrBlank()) return null
    val array = try {
      org.json.JSONArray(raw)
    } catch (_: Exception) {
      return null
    }
    val out = ArrayList<String>()
    for (index in 0 until array.length()) {
      val id = DockModel.id(array.optString(index)) ?: continue
      if (id !in out) out.add(id)
      if (out.size >= DockCustomize.MAX_VISIBLE) break
    }
    return out.takeIf { it.isNotEmpty() }
  }
}

/** Rules for the auto-hide setting shared with the launcher and the game. */
object AutoHideRules {
  const val DEFAULT_DELAY_SECONDS = 4
  const val MIN_DELAY_SECONDS = 1
  const val MAX_DELAY_SECONDS = 60

  fun clamp(seconds: Int): Int = seconds.coerceIn(MIN_DELAY_SECONDS, MAX_DELAY_SECONDS)

  fun clampDelay(seconds: Double): Int {
    if (!seconds.isFinite()) return DEFAULT_DELAY_SECONDS
    return Math.round(seconds).toInt().coerceIn(MIN_DELAY_SECONDS, MAX_DELAY_SECONDS)
  }

  fun shouldSchedule(enabled: Boolean, onGamePage: Boolean, expanded: Boolean): Boolean =
    enabled && onGamePage && !expanded

  fun shouldHide(enabled: Boolean, onGamePage: Boolean, expanded: Boolean, alreadyHidden: Boolean): Boolean =
    enabled && onGamePage && !expanded && !alreadyHidden

  /** Parses "auto-hide:1:4" from the launcher settings bridge. */
  fun parseMessage(message: String): Pair<Boolean, Int>? {
    if (!message.startsWith("auto-hide:")) return null
    val parts = message.split(':')
    if (parts.size < 3) return null
    val enabled = when (parts[1]) {
      "1" -> true
      "0" -> false
      else -> return null
    }
    val seconds = parts[2].toDoubleOrNull() ?: return null
    return Pair(enabled, clampDelay(seconds))
  }

  fun pageActive(onGamePage: Boolean, authPage: Boolean): Boolean = onGamePage && !authPage
}

class DockPrefs(context: android.content.Context) {
  private val prefs = context.applicationContext.getSharedPreferences("ahd-dock", android.content.Context.MODE_PRIVATE)

  fun customOrder(): List<String>? = DockCustomOrderCodec.decode(prefs.getString(KEY_CUSTOM_ORDER, null))

  fun setCustomOrder(ids: List<String>?) {
    val editor = prefs.edit()
    val encoded = DockCustomOrderCodec.encode(ids)
    if (encoded == null) editor.remove(KEY_CUSTOM_ORDER) else editor.putString(KEY_CUSTOM_ORDER, encoded)
    editor.apply()
  }

  var autoHideBars: Boolean
    get() = prefs.getBoolean(KEY_AUTO_HIDE, false)
    set(value) { prefs.edit().putBoolean(KEY_AUTO_HIDE, value).apply() }

  var autoHideDelaySeconds: Int
    get() = AutoHideRules.clamp(prefs.getInt(KEY_AUTO_HIDE_DELAY, AutoHideRules.DEFAULT_DELAY_SECONDS))
    set(value) { prefs.edit().putInt(KEY_AUTO_HIDE_DELAY, AutoHideRules.clamp(value)).apply() }

  /** The launcher's last settings message, kept as sent so the bars look right before the launcher loads. */
  val nativeSettings: NativeSettings
    get() = NativeSettings.parse(prefs.getString(KEY_SETTINGS, null)) ?: NativeSettings()

  fun setNativeSettings(raw: String) = prefs.edit().putString(KEY_SETTINGS, raw).apply()

  var worldEnabled: Boolean
    get() = prefs.getBoolean(KEY_WORLD, true)
    set(value) { prefs.edit().putBoolean(KEY_WORLD, value).apply() }

  companion object {
    private const val KEY_SETTINGS = "ahdNativeSettingsV2"
    private const val KEY_WORLD = "ahdWorldEnabled"
    private const val KEY_CUSTOM_ORDER = "ahdDockCustomOrderV1"
    private const val KEY_AUTO_HIDE = "ahdDockAutoHideBars"
    private const val KEY_AUTO_HIDE_DELAY = "ahdDockAutoHideDelaySeconds"
  }
}

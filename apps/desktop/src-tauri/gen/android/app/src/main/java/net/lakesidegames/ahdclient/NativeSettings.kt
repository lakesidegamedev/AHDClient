package net.lakesidegames.ahdclient

import org.json.JSONObject

/**
 * The bar and dock choices from the app's Settings screen, sent by the launcher as
 * "settings-v2:{...}". Pure Kotlin plus org.json so it is unit tested on the JVM.
 */
data class NativeSettings(
  val translucent: Boolean = false,
  /** "game" follows the page's own theme, "dark" and "light" pin the bars. */
  val themeMode: String = "game",
  val compact: Boolean = false,
  val seasonalEffects: Boolean = true,
  val showTabLabels: Boolean = true,
  val showStatusStrip: Boolean = true,
  val ringClock: Boolean = false,
  val showDate: Boolean = true,
  val showCharacter: Boolean = true,
  val showSearch: Boolean = true,
  /** Which status strip figures show: any of [METRICS], never none. */
  val metrics: Set<String> = METRICS,
) {
  /** The colors the bars use over a page whose own theme is [page]. */
  fun palette(page: DockPalette): DockPalette = when {
    themeMode == "light" && !page.light -> LIGHT
    themeMode == "dark" && page.light -> DockPalette.DEFAULT
    else -> page
  }

  /** A bar surface: opaque, or letting a little of the page through. */
  fun surface(color: Int, light: Boolean): Int =
    if (translucent) DockM3.withAlpha(color, if (light) 0.88f else 0.86f) else color

  companion object {
    const val MESSAGE = "settings-v2:"
    val METRICS: Set<String> = linkedSetOf("funds", "actions", "cash")
    private const val MAX_LENGTH = 4096
    private val LIGHT = DockPalette.parse("theme-v1:Lf8fafcffffffe2e8f00f172a4755695b4bdbffffff5b4bdb15803db91c1c")!!

    /** Null for anything that is not a settings object; a missing or odd field keeps its default. */
    fun parse(raw: String?): NativeSettings? {
      if (raw == null || raw.length > MAX_LENGTH) return null
      val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
      val picked = json.optJSONArray("pinnedMetrics")?.let { list ->
        (0 until list.length()).map { list.optString(it) }.filter { it in METRICS }.toSet()
      }.orEmpty()
      return NativeSettings(
        translucent = json.optString("surfaceStyle") == "translucent",
        themeMode = json.optString("themeMode").takeIf { it == "dark" || it == "light" } ?: "game",
        compact = json.optString("density") == "compact",
        seasonalEffects = json.optBoolean("seasonalEffects", true),
        showTabLabels = json.optBoolean("showTabLabels", true),
        showStatusStrip = json.optBoolean("showStatusStrip", true),
        ringClock = json.optString("topBarClockStyle") == "ring",
        showDate = json.optBoolean("topBarShowDate", true),
        showCharacter = json.optBoolean("topBarShowCharacter", true),
        showSearch = json.optBoolean("topBarShowSearch", true),
        metrics = picked.ifEmpty { METRICS },
      )
    }
  }
}

/** The server's switches for the app, from `GET /api/client-flags` (version 1). */
object ClientFlags {
  const val MESSAGE = "client-flags:"
  private const val MAX_LENGTH = 16_384

  /** Whether World Divided is offered, or null when the reply does not say. */
  fun worldEnabled(raw: String?): Boolean? {
    if (raw == null || raw.length > MAX_LENGTH) return null
    val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
    if (json.optInt("version") != 1) return null
    return json.optJSONObject("features")?.optJSONObject("world")?.opt("enabled") as? Boolean
  }
}

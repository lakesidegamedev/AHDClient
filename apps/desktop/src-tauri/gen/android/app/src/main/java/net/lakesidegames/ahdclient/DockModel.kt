package net.lakesidegames.ahdclient

import org.json.JSONArray
import org.json.JSONObject

/**
 * What the dock's tab row and menu sheets show. The game describes them at
 * `GET /api/mobile-dock` (version 1); the app only draws them. Pure Kotlin plus
 * org.json so the parsing, the safety checks and the fallback are unit tested
 * on the JVM.
 *
 * Everything from the network is checked here: sizes are capped, links must
 * be paths on the game site, icons must be small grids of 0 and 1. Anything
 * that fails drops that tab, section or link rather than the whole dock, and a
 * model with too little left is rejected so the app falls back.
 */

/** Pixel art in the game's PixelNavIcon shape: rows of "0" and "1". */
data class PixelIcon(val rows: List<String>) {
  val height: Int get() = rows.size
  val width: Int get() = rows.maxOfOrNull { it.length } ?: 0
  fun filled(x: Int, y: Int): Boolean = rows.getOrNull(y)?.getOrNull(x) == '1'

  companion object {
    private const val MAX_SIZE = 32

    fun parse(raw: JSONObject?): PixelIcon? {
      val grid = raw?.optJSONArray("grid") ?: return null
      if (grid.length() == 0 || grid.length() > MAX_SIZE) return null
      val rows = ArrayList<String>(grid.length())
      for (index in 0 until grid.length()) {
        val row = grid.optString(index, "")
        if (row.isEmpty() || row.length > MAX_SIZE || row.any { it != '0' && it != '1' }) return null
        rows.add(row)
      }
      return PixelIcon(rows).takeIf { it.rows.any { row -> '1' in row } }
    }
  }
}

/** Fixed-size opaque game colors. No URLs, commands or player data. */
data class DockPalette(
  val light: Boolean, val page: Int, val card: Int, val border: Int, val text: Int,
  val muted: Int, val primary: Int, val onPrimary: Int, val selected: Int, val gain: Int, val loss: Int,
) {
  companion object {
    val DEFAULT = parse("theme-v1:D14141c1d1d2a2a2a3de8e8ee8f8f9d4f46e5ffffffa5b4fc22c55eef4c4d")!!

    fun parse(value: String?): DockPalette? {
      if (value == null || value.length != 70 || !value.startsWith("theme-v1:")) return null
      if (value[9] != 'D' && value[9] != 'L') return null
      val rgb = value.substring(10)
      if (rgb.any { it !in "0123456789abcdef" }) return null
      val c = rgb.chunked(6).map { it.toInt(16) or 0xff000000.toInt() }
      return DockPalette(value[9] == 'L', c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], c[8], c[9])
    }
  }
}

/** Things only the app can do, so only app-built menu rows carry one. */
enum class AppAction { BRIEFING, INBOX, ALERTS, ASK, LAUNCHER, SETTINGS, UPDATE, CUSTOMIZE, SHARE, CHECK_UPDATE, WORLD_DIVIDED, GAME }

data class DockLink(
  val id: String,
  val label: String,
  /** A path on the game site, an allow-listed outside address when [external], or null for an app action. */
  val href: String?,
  val icon: PixelIcon? = null,
  val app: AppAction? = null,
  /** Opens outside the game WebView (browser or mail app), never inside it. */
  val external: Boolean = false,
  val badge: Int = 0,
)

data class DockSection(val id: String, val title: String, val links: List<DockLink>)

data class DockSheet(val title: String, val sections: List<DockSection>)

data class DockTab(
  val id: String,
  /** What the tab shows: the game's short label when it sends one, else its label. */
  val label: String,
  val icon: PixelIcon,
  /** Tapping opens this game path... */
  val href: String? = null,
  /** ...or opens the menu sheet with this key. */
  val sheet: String? = null,
  /** ...or runs this app action (only the fallback tabs). */
  val app: AppAction? = null,
  val activePrefixes: List<String> = emptyList(),
  /** The full label, for screen readers and sheet titles. */
  val fullLabel: String = label,
  val badge: Int = 0,
)

data class DockCharacter(
  val id: String,
  val name: String,
  val countryId: String,
  val detail: String? = null,
  val isActive: Boolean = false,
  val switchHref: String,
)

data class DockProfiles(
  val canCreateSecondProfile: Boolean = false,
  val characters: List<DockCharacter> = emptyList(),
) {
  val hasControls: Boolean get() = characters.size > 1 || canCreateSecondProfile
  val activeCharacter: DockCharacter? get() = characters.firstOrNull { it.isActive } ?: characters.firstOrNull()
}

class DockModel(
  val tabs: List<DockTab>,
  val sheets: Map<String, DockSheet>,
  val fromGame: Boolean,
  val profiles: DockProfiles? = null,
) {
  fun tab(id: String?): DockTab? = tabs.firstOrNull { it.id == id }

  /**
   * The tab a game path belongs to: the one with the longest matching prefix
   * ("/country/us/region/NY" beats "/country/us"). A prefix matches whole path
   * segments, so "/country/us" does not claim "/country/usa"; query and hash
   * are ignored. Null when nothing claims the path (no tab lights).
   */
  fun activeTab(path: String?): DockTab? {
    val clean = path?.substringBefore('?')?.substringBefore('#')?.takeIf { it.startsWith("/") } ?: return null
    var best: DockTab? = null
    var bestLength = -1
    for (tab in tabs) {
      for (prefix in tab.activePrefixes) {
        val trimmed = prefix.trimEnd('/')
        val hit = trimmed.isEmpty() || clean == trimmed || clean.startsWith("$trimmed/")
        if (hit && trimmed.length > bestLength) { best = tab; bestLength = trimmed.length }
      }
    }
    return best
  }

  /**
   * Attach app-only actions to More. Top-bar utilities (Profile, Notifications,
   * Portfolio, Wallet, Settings) live in the web header, so More keeps only
   * app-exclusive actions plus the game navigation sections.
   */
  fun withApp(signedIn: Boolean, update: String? = null, otherWorld: AppAction? = null): DockModel {
    val existing = sheets["more"]
    val game = existing?.sections.orEmpty().mapNotNull { section ->
      val links = section.links.filter { !signedIn || it.id !in TOP_BAR_LINK_IDS }
      if (links.isEmpty()) null else if (links.size == section.links.size) section else DockSection(section.id, section.title, links)
    }
    val sections = listOf(appSection(signedIn, update, fromGame, otherWorld)) + game
    val merged = sheets + ("more" to DockSheet(existing?.title ?: Texts.s(R.string.dock_more), sections))
    return DockModel(tabs, merged, fromGame, profiles)
  }

  companion object {
    const val APP_SECTION_ID = "app"
    private const val APP_SECTION_TITLE = "App"
    private val TOP_BAR_LINK_IDS = setOf("notifications", "profile", "portfolio", "wallet", "settings")
    private const val MAX_TABS = 6
    private const val MAX_SECTIONS = 16
    private const val MAX_SECTIONS_SCANNED = 64
    private const val MAX_LINKS = 40
    private const val MAX_LABEL = 80
    private const val MAX_ID = 64
    private const val MAX_PREFIXES = 24
    private const val MAX_HREF = 300
    private const val MAX_CHARACTERS = 12

    /** The only outside places a menu row may open: https on these hosts, and the support address. */
    private val EXTERNAL_HOSTS = setOf(
      "wiki.ahousedividedgame.com", "discord.gg", "docs.lakesidegames.net",
    )
    const val SUPPORT_MAILTO = "mailto:admin@ahousedividedgame.com"

    /** The game's own paths only: bounded, absolute, no scheme, no host, no whitespace. */
    fun safePath(value: String?): String? = value?.takeIf { path ->
      path.length <= MAX_HREF && path.startsWith("/") && !path.startsWith("//") &&
        path.none { it == '\\' || it.isWhitespace() || it.isISOControl() }
    }

    private fun label(value: String?): String? =
      value?.trim()?.takeIf { it.isNotEmpty() && it != "null" }?.take(MAX_LABEL)

    /** Ids are only view keys: any non-empty string up to 64 characters without control characters ("state:overview" is real). */
    fun id(value: String?): String? =
      value?.takeIf { it.isNotEmpty() && it.length <= MAX_ID && it.none { c -> c.isISOControl() } }

    /**
     * An address a menu row may open outside the game: https on the allow-listed
     * hosts (no credentials, default port, plain ASCII) or the support mail
     * link. Anything else, javascript: data: file: or another host, is null.
     */
    fun safeExternal(value: String?): String? {
      val text = value ?: return null
      if (text.length > MAX_HREF || text.any { it == '\\' || it.isWhitespace() || it.isISOControl() || it.code > 126 }) return null
      if (text.equals(SUPPORT_MAILTO, ignoreCase = true)) return SUPPORT_MAILTO
      val uri = try { java.net.URI(text) } catch (_: java.net.URISyntaxException) { return null }
      if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return null
      if (uri.port != -1 && uri.port != 443) return null
      val host = uri.host?.lowercase() ?: return null
      return text.takeIf { host in EXTERNAL_HOSTS }
    }

    /** Null when the document is not a version 1 dock with at least two usable tabs. */
    fun parse(raw: JSONObject?): DockModel? {
      if (raw == null || raw.optInt("version", -1) != 1) return null
      val sheetsRaw = raw.optJSONObject("sheets")
      val sheets = LinkedHashMap<String, DockSheet>()
      if (sheetsRaw != null) {
        for (key in sheetsRaw.keys()) {
          if (id(key) == null) continue
          parseSheet(sheetsRaw.optJSONObject(key))?.let { sheets[key] = it }
        }
      }
      val tabsRaw = raw.optJSONArray("tabs") ?: return null
      val tabs = ArrayList<DockTab>()
      for (index in 0 until tabsRaw.length()) {
        if (tabs.size >= MAX_TABS) break
        val tab = parseTab(tabsRaw.optJSONObject(index), sheets) ?: continue
        if (tabs.none { it.id == tab.id }) tabs.add(tab)
      }
      if (tabs.size < 2) return null
      val used = tabs.mapNotNull { it.sheet }.toSet()
      val profiles = parseProfiles(raw.optJSONObject("profiles"))
      return DockModel(tabs, sheets.filterKeys { it in used }, fromGame = true, profiles = profiles)
    }

    private fun parseProfiles(raw: JSONObject?): DockProfiles? {
      raw ?: return null
      val canCreate = raw.optBoolean("canCreateSecondProfile", false)
      val charsRaw = raw.optJSONArray("characters")
      val characters = ArrayList<DockCharacter>()
      if (charsRaw != null) {
        for (i in 0 until minOf(charsRaw.length(), MAX_CHARACTERS)) {
          val item = charsRaw.optJSONObject(i) ?: continue
          val charId = id(item.optString("id")) ?: continue
          val name = label(item.optString("name")) ?: continue
          val country = label(item.optString("countryId"))?.take(8) ?: continue
          val switchHref = safePath(item.optString("switchHref").takeIf { item.has("switchHref") && !item.isNull("switchHref") })
            ?: continue
          val detail = label(item.optString("detail").takeIf { item.has("detail") && !item.isNull("detail") })
          val isActive = item.optBoolean("isActive", false)
          if (characters.none { it.id == charId }) {
            characters.add(DockCharacter(charId, name, country, detail, isActive, switchHref))
          }
        }
      }
      if (characters.size <= 1 && !canCreate) return null
      return DockProfiles(canCreateSecondProfile = canCreate, characters = characters)
    }

    private fun baseLabel(label: String, badge: Int): String =
      if (badge > 0) label.removeSuffix(" (" + (if (badge > 99) "99+" else badge.toString()) + ")") else label

    private fun parseTab(raw: JSONObject?, sheets: Map<String, DockSheet>): DockTab? {
      raw ?: return null
      val id = id(raw.optString("id")) ?: return null
      val full = label(raw.optString("label")) ?: return null
      // The game may send a short label for the tab ("Nation"); the full one stays for titles and screen readers.
      val label = label(raw.optString("shortLabel")) ?: full
      val icon = PixelIcon.parse(raw.optJSONObject("icon")) ?: return null
      val href = safePath(raw.optString("href").takeIf { raw.has("href") && !raw.isNull("href") })
      val sheet = raw.optString("sheet").takeIf { raw.has("sheet") && !raw.isNull("sheet") && it.isNotEmpty() }
      // A tab opens a page or a sheet. A sheet tab whose sheet did not survive has nothing to show.
      if (sheet != null && sheet !in sheets) return null
      if (sheet == null && href == null) return null
      val prefixes = ArrayList<String>()
      val rawPrefixes = raw.optJSONArray("activePrefixes")
      if (rawPrefixes != null) {
        for (i in 0 until minOf(rawPrefixes.length(), MAX_PREFIXES)) {
          safePath(rawPrefixes.optString(i, ""))?.let { prefixes.add(it) }
        }
      }
      if (href != null && prefixes.isEmpty()) prefixes.add(href)
      val badge = raw.optInt("badge").coerceAtLeast(0)
      return DockTab(id, baseLabel(label, badge), icon, href = if (sheet == null) href else null, sheet = sheet, activePrefixes = prefixes, fullLabel = baseLabel(full, badge), badge = badge)
    }

    private fun parseSheet(raw: JSONObject?): DockSheet? {
      raw ?: return null
      val title = label(raw.optString("title")) ?: ""
      val sectionsRaw = raw.optJSONArray("sections") ?: return null
      val sections = ArrayList<DockSection>()
      // The cap counts sections that survive: one dropped section never costs another its place.
      for (index in 0 until minOf(sectionsRaw.length(), MAX_SECTIONS_SCANNED)) {
        if (sections.size >= MAX_SECTIONS) break
        val section = sectionsRaw.optJSONObject(index) ?: continue
        val sectionId = id(section.optString("id")) ?: continue
        val links = ArrayList<DockLink>()
        val linksRaw = section.optJSONArray("links") ?: JSONArray()
        for (i in 0 until minOf(linksRaw.length(), MAX_LINKS)) {
          val link = linksRaw.optJSONObject(i) ?: continue
          parseLink(link)?.let { links.add(it) }
        }
        if (links.isNotEmpty()) sections.add(DockSection(sectionId, label(section.optString("title")) ?: "", links))
      }
      return DockSheet(title, sections)
    }

    private fun parseLink(link: JSONObject): DockLink? {
      val linkId = id(link.optString("id")) ?: return null
      val linkLabel = label(link.optString("label")) ?: return null
      val rawHref = link.optString("href").takeIf { link.has("href") && !link.isNull("href") }
      val external = link.optBoolean("external", false)
      // Game pages are paths; an outside address needs the flag and the allow list. Nothing else gets through.
      val href = (if (external) safeExternal(rawHref) else safePath(rawHref)) ?: return null
      val badge = link.optInt("badge").coerceAtLeast(0)
      return DockLink(linkId, baseLabel(linkLabel, badge), href, PixelIcon.parse(link.optJSONObject("icon")), external = external, badge = badge)
    }

    // ---- the app's own pieces -------------------------------------------------

    // 11x11 grids in the game's PixelNavIcon style, drawn as crisp squares like every other icon.
    // The same grids are used by the iOS dock so both platforms look alike (misc archive: app-row-icons.json).
    val GAME_ICON = grid("00000100000", "00011111000", "01111111110", "00000000000", "01010101010", "01010101010", "01010101010", "01010101010", "00000000000", "01111111110", "11111111111")
    val BRIEFING_ICON = grid("00000000000", "01111111110", "01000000010", "01011111010", "01000000010", "01011111010", "01000000010", "01011111010", "01000000010", "01111111110", "00000000000")
    val INBOX_ICON = grid("00000000000", "00000000000", "01111111110", "01100000110", "01010001010", "01001010010", "01000100010", "01000000010", "01111111110", "00000000000", "00000000000")
    val ALERTS_ICON = grid("00000100000", "00011111000", "00100000100", "00100000100", "00100000100", "00100000100", "01000000010", "01111111110", "00000000000", "00001110000", "00000000000")
    val ASK_ICON = grid("00000000000", "01111111110", "01000000010", "01001110010", "01000010010", "01000100010", "01000000010", "01000100010", "01111111110", "00011000000", "00100000000")
    val MORE_ICON = grid("00000000000", "01111011110", "01111011110", "01111011110", "01111011110", "00000000000", "01111011110", "01111011110", "01111011110", "01111011110", "00000000000")
    val LAUNCHER_ICON = grid("00000100000", "00001010000", "00010001000", "00100000100", "01111111110", "00100000100", "00100000100", "00100100100", "00100100100", "00111111100", "00000000000")
    val SETTINGS_ICON = grid("00001110000", "01001010010", "01110001110", "00100000100", "10001010001", "11001010011", "10001010001", "00100000100", "01110001110", "01001010010", "00001110000")
    val CLOCK_ICON = grid("00011111000", "00100000100", "01000000010", "10000100001", "10000100001", "10000111001", "10000000001", "01000000010", "00100000100", "00011111000", "00000000000")
    val FUNDS_ICON = grid("00000000000", "00000000000", "11111111111", "10000000001", "10001110001", "10001010001", "10001110001", "10000000001", "11111111111", "00000000000", "00000000000")
    val ACTIONS_ICON = grid("00000111000", "00001110000", "00011100000", "00111000000", "01111111100", "00000111000", "00001110000", "00011100000", "00111000000", "01110000000", "00000000000")
    val UPDATE_ICON = grid("00000100000", "00001110000", "00011111000", "00111111100", "00001110000", "00001110000", "00001110000", "00000000000", "01111111110", "00000000000", "00000000000")
    val CHEVRON_ICON = grid("00000000000", "00000000000", "00000000000", "00000100000", "00001010000", "00010001000", "00100000100", "01000000010", "00000000000", "00000000000", "00000000000")
    val WORLD_ICON = grid("00011111000", "00100000100", "01001100110", "01001000010", "11111111111", "01001000010", "01001100110", "01000000010", "00100000100", "00011111000", "00000000000")
    val WORLD_DIVIDED_ICON = grid("00011011000", "00100000100", "01000000010", "01011011010", "11011011011", "11000000011", "11011011011", "01011011010", "01000000010", "00100000100", "00011011000")
    val MARKET_ICON = grid("00000000000", "00000000110", "00000001110", "00000011010", "00000110010", "00001100010", "00011000010", "01110000010", "01100000000", "11111111110", "00000000000")
    val HELP_ICON = grid("00011111000", "00100000100", "01001110010", "01010001010", "01000001010", "01000010010", "01000110010", "01000000010", "00100000100", "00011111000", "00000000000")
    val SHARE_ICON = grid("00000100000", "00001110000", "00010101000", "00000100000", "01100100110", "01000100010", "01000000010", "01000000010", "01111111110", "00000000000", "00000000000")

    private fun grid(vararg rows: String) = PixelIcon(rows.toList())

    /** [otherWorld] is the game the player can switch to from here, or null when only one is offered. */
    fun appSection(signedIn: Boolean, update: String? = null, fromGame: Boolean = false, otherWorld: AppAction? = null): DockSection {
      val links = ArrayList<DockLink>()
      if (otherWorld == AppAction.WORLD_DIVIDED) links.add(DockLink("app-world-divided", "World Divided", null, WORLD_DIVIDED_ICON, AppAction.WORLD_DIVIDED))
      if (otherWorld == AppAction.GAME) links.add(DockLink("app-main-game", "A House Divided", null, GAME_ICON, AppAction.GAME))
      if (fromGame) links.add(DockLink("app-briefing", Texts.s(R.string.dock_briefing), null, BRIEFING_ICON, AppAction.BRIEFING))
      if (fromGame) links.add(DockLink("app-ask", Texts.s(R.string.dock_ask), null, ASK_ICON, AppAction.ASK))
      if (signedIn) links.add(DockLink("app-alerts", Texts.s(R.string.dock_phone_alerts), null, ALERTS_ICON, AppAction.ALERTS))
      if (fromGame) links.add(DockLink("app-share", Texts.s(R.string.dock_share), null, SHARE_ICON, AppAction.SHARE))
      val settingsLabel = if (fromGame) R.string.dock_app_settings else R.string.dock_settings
      links.add(DockLink("app-settings", Texts.s(settingsLabel), null, SETTINGS_ICON, AppAction.SETTINGS))
      if (fromGame) links.add(DockLink("app-customize", Texts.s(R.string.dock_customize_bottom), null, MORE_ICON, AppAction.CUSTOMIZE))
      if (update != null) links.add(DockLink("app-update", Texts.s(R.string.dock_update, update), null, UPDATE_ICON, AppAction.UPDATE))
      else links.add(DockLink("app-check-update", Texts.s(R.string.dock_check_update), null, UPDATE_ICON, AppAction.CHECK_UPDATE))
      if (fromGame || signedIn) links.add(DockLink("app-launcher", Texts.s(R.string.dock_launcher), null, LAUNCHER_ICON, AppAction.LAUNCHER))
      return DockSection(APP_SECTION_ID, if (fromGame) APP_SECTION_TITLE else "", links)
    }

    /**
     * Signed out, offline, or a game that predates the endpoint: Game, Briefing,
     * Ask and More, so the player is never stuck. More holds the app section only.
     */
    fun fallback(signedIn: Boolean, update: String? = null, otherWorld: AppAction? = null): DockModel {
      val tabs = listOf(
        DockTab("app-game", Texts.s(R.string.dock_game), GAME_ICON, href = "/", activePrefixes = listOf("/")),
        DockTab("app-briefing", Texts.s(R.string.dock_briefing), BRIEFING_ICON, app = AppAction.BRIEFING),
        DockTab("app-ask", Texts.s(R.string.dock_ask), ASK_ICON, app = AppAction.ASK),
        DockTab("app-more", Texts.s(R.string.dock_more), MORE_ICON, sheet = "more"),
      )
      return DockModel(tabs, emptyMap(), fromGame = false).withApp(signedIn, update, otherWorld)
    }

    /**
     * Canned model for the screenshot preview link, in the shape the game serves:
     * a "Company" tab, a short "Nation" label, section ids with colons, rows with
     * and without icons, outside links and the game's own Notifications row.
     */
    fun fixture(): DockModel = parse(JSONObject(FIXTURE_JSON))!!.withApp(true)

    private const val G_BRIEFCASE = """["00011111000","00010001000","01111111110","01000000010","01000000010","01111111110","01000100010","01000100010","01000000010","01111111110","00000000000"]"""
    private const val G_MAP = """["00000000000","01100111110","01011100010","01001010010","01001010010","01001010010","01001010010","01001010010","01111011110","00000000000","00000000000"]"""
    private const val G_FLAG = """["01111111100","01000000100","01000000100","01111111100","01000000000","01000000000","01000000000","01000000000","01000000000","01000000000","00000000000"]"""
    private const val G_BOLT = """["00000111000","00001110000","00011100000","00111000000","01111111100","00000111000","00001110000","00011100000","00111000000","01110000000","00000000000"]"""
    private const val G_APPS = """["00000000000","01111011110","01111011110","01111011110","01111011110","00000000000","01111011110","01111011110","01111011110","01111011110","00000000000"]"""
    private const val G_CAPITOL = """["00000100000","00011111000","01111111110","00000000000","01010101010","01010101010","01010101010","01010101010","00000000000","01111111110","11111111111"]"""
    private const val G_CHART = """["00000000000","00000000110","00000000110","00001100110","00001100110","11001100110","11001100110","11001100110","11001100110","00000000000","11111111111"]"""
    private const val G_PEOPLE = """["00110001100","01111011110","01111011110","00110001100","00000000000","01111011110","11111111111","10001110001","10001110001","00000000000","00000000000"]"""
    private const val G_BANK = """["00000100000","00011111000","01111111110","11111111111","00000000000","01100100110","01100100110","01100100110","01100100110","00000000000","11111111111"]"""
    private const val G_GEAR = """["00011011000","00111111100","01100000110","11001110011","11001010011","01101110110","01100000110","11000000011","01111111110","00110101100","00000000000"]"""
    private const val G_BOOK = """["00000000000","01111011110","01000100010","01000100010","01000100010","01000100010","01000100010","01000100010","01111111110","00000100000","00000000000"]"""
    private const val G_CHAT = """["00111111100","01000000010","10000000001","10010101001","10000000001","01000000010","00111111100","00010000000","00100000000","00000000000","00000000000"]"""
    private const val G_HEART = """["00000000000","00110001100","01111011110","01111111110","01111111110","00111111100","00011111000","00001110000","00000100000","00000000000","00000000000"]"""
    private const val G_BELL = """["00000100000","00011111000","00100000100","00100000100","00100000100","00100000100","01000000010","01111111110","00000000000","00001110000","00000000000"]"""

    private val FIXTURE_JSON = """
      {"version":1,
       "tabs":[
         {"id":"company","label":"Company","icon":{"name":"briefcase","grid":$G_BRIEFCASE},"href":"/corporation/7","activePrefixes":["/corporation/7"]},
         {"id":"state","label":"New York","icon":{"name":"map","grid":$G_MAP},"sheet":"state","activePrefixes":["/country/us/region/NY"]},
         {"id":"nation","label":"United States","shortLabel":"Nation","icon":{"name":"flag","grid":$G_FLAG},"sheet":"nation","activePrefixes":["/country/us"]},
         {"id":"actions","label":"Actions","icon":{"name":"bolt","grid":$G_BOLT},"href":"/actions","activePrefixes":["/actions"]},
         {"id":"more","label":"More","icon":{"name":"apps","grid":$G_APPS},"sheet":"more","activePrefixes":[]}],
       "sheets":{
         "state":{"title":"New York","sections":[
           {"id":"state:overview","title":"New York","links":[
             {"id":"overview","label":"Overview","href":"/country/us/region/NY","icon":{"grid":$G_CAPITOL}}]},
           {"id":"state:politics","title":"Politics","links":[
             {"id":"stateParty","label":"New York · Democratic-Republican Party","href":"/country/us/region/NY/party/1","icon":{"grid":$G_FLAG}},
             {"id":"elections","label":"Elections","href":"/country/us/region/NY?tab=politics&sub=elections","icon":{"grid":$G_PEOPLE}},
             {"id":"legislature","label":"Legislature","href":"/country/us/region/NY/legislature"},
             {"id":"governor","label":"Governor","href":"/country/us/region/NY/governor"},
             {"id":"courts","label":"Courts","href":"/country/us/region/NY/courts"}]},
           {"id":"state:economy","title":"Economy","links":[
             {"id":"economy","label":"State economy","href":"/country/us/region/NY?tab=economy","icon":{"grid":$G_CHART}},
             {"id":"budget","label":"State budget","href":"/country/us/region/NY/budget"}]}]},
         "nation":{"title":"United States","sections":[
           {"id":"switch-country","title":"View another country","links":[
             {"id":"country:US","label":"United States","href":"/country/us","icon":{"grid":$G_FLAG}},
             {"id":"country:UK","label":"United Kingdom","href":"/country/uk","icon":{"grid":$G_FLAG}}]},
           {"id":"nation:Government","title":"Government","links":[
             {"id":"legislature","label":"Legislature","href":"/country/us/legislature","icon":{"grid":$G_CAPITOL}},
             {"id":"executive","label":"Executive","href":"/country/us/executive","icon":{"grid":$G_CAPITOL}},
             {"id":"policy","label":"Policy","href":"/country/us/policy"}]},
           {"id":"nation:Economy","title":"Economy","links":[
             {"id":"centralBank","label":"Central bank","href":"/banking","icon":{"grid":$G_BANK}},
             {"id":"economy","label":"Economy","href":"/country/us/economy","icon":{"grid":$G_CHART}},
             {"id":"budget","label":"National budget","href":"/country/us/budget"}]}]},
         "more":{"title":"Everything","sections":[
           {"id":"you:you","title":"Profile","links":[
             {"id":"notifications","label":"Notifications (3)","href":"/notifications","icon":{"grid":$G_BELL}},
             {"id":"portfolio","label":"Portfolio","href":"/portfolio","icon":{"grid":$G_BANK}},
             {"id":"settings","label":"Settings","href":"/settings","icon":{"grid":$G_GEAR}}]},
           {"id":"help:community","title":"Community","links":[
             {"id":"discord","label":"Discord","href":"https://discord.gg/DmF8zJJuqN","external":true,"icon":{"grid":$G_CHAT}}]},
           {"id":"help:support","title":"Support","links":[
             {"id":"support","label":"Email support","href":"mailto:admin@ahousedividedgame.com","external":true,"icon":{"grid":$G_BOOK}},
             {"id":"privacy","label":"Privacy","href":"/privacy"}]}]}}}
    """.trimIndent()
  }
}

/**
 * Only More has app actions. Keep all app-exclusive controls together in one
 * App section instead of splitting them across duplicate headings, then show
 * the game sections, and place Game home at the bottom.
 */
fun DockSheet.forDisplay(): List<DockSection> {
  val app = sections.firstOrNull()?.links ?: return sections
  if (app.isEmpty() || app.any { it.app == null }) return sections
  val game = sections.drop(1)
  val primaryApp = app.filter { it.app != AppAction.LAUNCHER }
  val home = app.filter { it.app == AppAction.LAUNCHER }
  return buildList {
    if (primaryApp.isNotEmpty()) {
      add(DockSection("app-actions", if (game.isEmpty()) "" else "App", primaryApp))
    }
    addAll(game)
    if (home.isNotEmpty()) add(DockSection("app-home", "", home))
  }
}

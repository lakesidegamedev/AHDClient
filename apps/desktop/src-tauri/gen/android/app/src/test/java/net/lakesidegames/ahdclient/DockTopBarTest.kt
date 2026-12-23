package net.lakesidegames.ahdclient

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

class DockTopBarTest {
  init { TestTexts.install() }

  @Before fun locale() = Locale.setDefault(Locale.US)

  @Test fun parsesTheServerTurnStatusForTheTopBar() {
    val started = DockTime.parseIso("2026-12-22T10:00:00.000Z")
    assertNotNull(started)
    val status = TopBarTurnStatus.parse(JSONObject(
      """{"isProcessing":true,"estimatedTurnDurationMs":18000,"processingStartedAt":"2026-12-22T10:00:00.000Z",
      "processingProgress":0.4,"processingPhaseLabel":"Counting votes","season":{"active":true,"id":"winter"},"gameDate":{"label":"Week 2 · March 1953"},
      "currentTurn":818,"isActive":true}""",
    ), now = 1234L)
    assertTrue(status.processing)
    assertEquals(18_000L, status.estimatedTurnDurationMs)
    assertEquals(started, status.processingStartedAt)
    assertEquals(0.4, status.processingProgress!!, 0.0001)
    assertEquals("Counting votes", status.processingPhaseLabel)
    assertTrue(status.seasonActive)
    assertEquals("Week 2 · March 1953", status.gameDateLabel)
    assertEquals(818, status.currentTurn)
    assertTrue(status.active)
    assertEquals(1234L, status.receivedAt)
  }

  @Test fun seasonIsOffUnlessTheServerSaysActive() {
    val noSeason = TopBarTurnStatus.parse(JSONObject("""{"isProcessing":false,"isActive":true}"""))
    assertFalse(noSeason.seasonActive)
    val inactive = TopBarTurnStatus.parse(JSONObject("""{"season":{"active":false,"id":"winter"}}"""))
    assertFalse(inactive.seasonActive)
    val active = TopBarTurnStatus.parse(JSONObject("""{"season":{"active":true,"id":"winter"}}"""))
    assertTrue(active.seasonActive)
    assertNull(TopBarTurnStatus.parse("not json"))
  }

  @Test fun runningClockDepletesFromTheServerEstimate() {
    val started = 1_000_000L
    val status = TopBarTurnStatus(processing = true, estimatedTurnDurationMs = 18_000L, processingStartedAt = started, receivedAt = started)
    val midway = TopBarFormat.runningClock(status, started + 6_000L)!!
    assertEquals(12_000L, midway.remainingMs)
    assertEquals("12s", midway.text)
    assertFalse(midway.finishing)
    assertEquals(12_000.0 / 18_000.0, midway.fraction.toDouble(), 0.001)

    val finishing = TopBarFormat.runningClock(status, started + 18_000L)!!
    assertTrue(finishing.finishing)
    assertEquals(0L, finishing.remainingMs)
    assertEquals("...", finishing.text)
    assertEquals(0.06f, finishing.fraction)

    // An estimate that runs out holds in finishing state instead of faking completion.
    assertTrue(TopBarFormat.runningClock(status, started + 60_000L)!!.finishing)
    assertNull(TopBarFormat.runningClock(status.copy(processing = false), started))
  }

  @Test fun idleClockAndQuietDateFollowTheSnapshot() {
    val now = 1_700_000_000_000L
    fun status(next: Long?, active: Boolean) = DockStatus(
      nextTurnAt = next,
      turnActive = active, turnTitle = null, funds = null, actions = null, corpCash = null,
      stateInfluence = null, nationalInfluence = null, notifications = 0, mail = 0, updatedAt = now,
      turnNumber = 214, turnDate = "March, Week 2, 1953",
    )
    val running = status(now + 2 * 3_600_000L + 14 * 60_000L + 5_000L, true)
    assertEquals("2:14:05", TopBarFormat.idleClock(running, now))
    assertEquals("Week 2 · March 1953", TopBarFormat.formatGameDate(running.turnDate))
    assertEquals("Week 2 · March 1953", TopBarFormat.dateLine(null, running))
    assertEquals("Week 2 · March 1953", TopBarFormat.formatGameDate("Week 2 · March 1953"))
    assertEquals("March · 1953", TopBarFormat.formatGameDate("March, 1953"))
    assertEquals("Paused", TopBarFormat.idleClock(status(now + 3_600_000L, false), now))
    assertEquals("Turn 214", TopBarFormat.idleClock(status(null, true), now))
    assertEquals("-", TopBarFormat.idleClock(null, now))
    assertTrue(TopBarFormat.isTurnSoon(status(now + 120_000L, true), now))
    assertFalse(TopBarFormat.isTurnSoon(status(now + 600_000L, true), now))
    assertFalse(TopBarFormat.isTurnSoon(status(now + 120_000L, false), now))
    assertFalse(TopBarFormat.isTurnSoon(status(now - 1_000L, true), now))
  }

  @Test fun materialTonalSurfacesAreOpaqueAndThemeAware() {
    val dark = DockPalette.DEFAULT
    val light = DockPalette.parse("theme-v1:Lf8fafcffffffe2e8f00f172a4755695b4bdbffffff5b4bdb15803db91c1c")!!
    assertEquals(0xff000000.toInt(), DockM3.mix(0xff000000.toInt(), 0xffffffff.toInt(), 0f))
    assertEquals(0xffffffff.toInt(), DockM3.mix(0xff000000.toInt(), 0xffffffff.toInt(), 1f))
    assertEquals(0xff7f7f7f.toInt(), DockM3.mix(0xff000000.toInt(), 0xffffffff.toInt(), 0.5f))
    assertEquals(0x80ff0000.toInt(), DockM3.withAlpha(0xffff0000.toInt(), 0.5f))
    assertTrue(DockM3.topBarTop(dark) != DockM3.topBarBottom(dark))
    assertTrue(DockM3.topBarTop(dark) != DockM3.topBarTop(light))
    assertTrue(DockM3.activePill(dark) != dark.card)
    assertTrue(DockM3.activePill(light) != light.card)
    assertEquals(0xff, (DockM3.topBarTop(dark) ushr 24))
    assertEquals(0xff, (DockM3.dockTop(dark) ushr 24))
  }

  @Test fun customizationOptionsMatchTheSixApprovedLinks() {
    val optional = DockCustomize.optionalTabs()
    assertEquals(listOf("briefing", "ask", "inbox", "world", "market", "help"), optional.map { it.id })
    assertEquals(listOf("Briefing", "Ask", "Inbox", "World", "Market", "Help"), optional.map { it.label })
    assertEquals(AppAction.BRIEFING, optional[0].app)
    assertEquals(AppAction.ASK, optional[1].app)
    assertEquals(AppAction.INBOX, optional[2].app)
    assertEquals(listOf("/notifications"), optional[2].activePrefixes)
    assertEquals("/world", optional[3].href)
    assertEquals("/market", optional[4].href)
    assertEquals("/wiki", optional[5].href)
  }

  @Test fun customizationReordersAddsRemovesAndCapsAtSix() {
    val base = DockModel.fixture().tabs
    val ids = base.map { it.id }
    assertEquals(listOf("company", "state", "nation", "actions", "more"), ids)
    assertEquals(6, DockCustomize.add(ids, "market").size)
    assertFalse(DockCustomize.canAdd(base, DockCustomize.add(ids, "market")))
    // A seventh link cannot be added and cannot escape the six visible slots.
    assertEquals(6, DockCustomize.add(DockCustomize.add(ids, "market"), "help").size)
    assertEquals(6, DockCustomize.visibleTabs(base, DockCustomize.add(DockCustomize.add(ids, "market"), "help")).size)

    val moved = DockCustomize.move(ids, "nation", -1)
    assertEquals(listOf("company", "nation", "state", "actions", "more"), moved)
    assertEquals(ids, DockCustomize.move(ids, "company", -1))
    val removed = DockCustomize.remove(ids, "state")
    assertEquals(listOf("company", "nation", "actions", "more"), removed)
    assertEquals(listOf("nation", "actions"), DockCustomize.visibleTabs(base, listOf("nation", "actions")).map { it.id })
    // Fewer than two usable links falls back to the server tabs.
    assertEquals(ids, DockCustomize.visibleTabs(base, listOf("nope")).map { it.id })
    assertEquals(listOf("company", "state", "nation", "actions", "more"), DockCustomize.visibleTabs(base, null).map { it.id })
    assertEquals(listOf("Briefing", "Ask"), DockCustomize.visibleTabs(base, listOf("briefing", "ask")).map { it.label })
    assertEquals(2, DockCustomize.remove(listOf("briefing", "ask"), "briefing").size)
  }

  @Test fun addableLinksIncludeTheSixChoicesAndDoNotDuplicateServerTabs() {
    val base = DockModel.fixture().tabs
    val ids = base.map { it.id }
    val addable = DockCustomize.addableTabs(base, ids)
    assertEquals(listOf("briefing", "ask", "inbox", "world", "market", "help"), addable.map { it.id })
    val fixture = DockModel.fixture()
    val withMarketBase = DockModel(
      listOf(DockTab("market", "Market", DockModel.MARKET_ICON, href = "/market", activePrefixes = listOf("/market"))) + base,
      fixture.sheets,
      true,
    )
    assertTrue(DockCustomize.addableTabs(withMarketBase.tabs, withMarketBase.tabs.map { it.id }).none { it.id == "market" })
    assertEquals(ids, DockCustomize.startOrder(base, base, null))
    assertEquals(listOf("more", "company"), DockCustomize.startOrder(base, base, listOf("more", "company")))
  }

  @Test fun orderCodecRoundTripsAndRejectsJunk() {
    val order = listOf("company", "state", "nation", "more")
    assertEquals(order, DockCustomOrderCodec.decode(DockCustomOrderCodec.encode(order)))
    assertNull(DockCustomOrderCodec.decode(null))
    assertNull(DockCustomOrderCodec.decode("not json"))
    assertEquals(listOf("world", "market"), DockCustomOrderCodec.decode(DockCustomOrderCodec.encode(listOf("world", "market"))))
    assertNull(DockCustomOrderCodec.encode(null))
    assertEquals(
      listOf("company", "state", "nation", "more", "market", "help"),
      DockCustomOrderCodec.decode(DockCustomOrderCodec.encode(order + listOf("market", "help", "inbox"))),
    )
  }

  @Test fun autoHideRulesParseAndClampTheSharedSetting() {
    assertEquals(4, AutoHideRules.clampDelay(Double.NaN))
    assertEquals(1, AutoHideRules.clamp(0))
    assertEquals(60, AutoHideRules.clamp(999))
    assertEquals(12, AutoHideRules.clampDelay(12.4))
    assertEquals(Pair(true, 10), AutoHideRules.parseMessage("auto-hide:1:10"))
    assertEquals(Pair(false, 1), AutoHideRules.parseMessage("auto-hide:0:0"))
    assertNull(AutoHideRules.parseMessage("auto-hide:x:4"))
    assertNull(AutoHideRules.parseMessage("auto-hide:1"))
    assertNull(AutoHideRules.parseMessage("turn-complete"))
    assertTrue(AutoHideRules.shouldSchedule(true, true, false))
    assertFalse(AutoHideRules.shouldSchedule(true, true, true))
    assertFalse(AutoHideRules.shouldSchedule(false, true, false))
    assertTrue(AutoHideRules.shouldHide(true, true, false, false))
    assertFalse(AutoHideRules.shouldHide(true, true, false, true))
    assertFalse(AutoHideRules.shouldHide(false, true, false, false))
    assertTrue(AutoHideRules.pageActive(true, false))
    assertFalse(AutoHideRules.pageActive(true, true))
    assertFalse(AutoHideRules.pageActive(false, false))
  }
}

package net.lakesidegames.ahdclient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeSettingsTest {
  init { TestTexts.install() }

  @Test fun readsEveryChoiceTheSettingsScreenSends() {
    val settings = NativeSettings.parse(
      """{"surfaceStyle":"translucent","themeMode":"light","density":"compact","seasonalEffects":false,
      "showTabLabels":false,"showStatusStrip":false,"topBarClockStyle":"ring","topBarShowDate":false,
      "topBarShowCharacter":false,"topBarShowSearch":false,"pinnedMetrics":["cash"]}""",
    )
    assertEquals(
      NativeSettings(
        translucent = true, themeMode = "light", compact = true, seasonalEffects = false, showTabLabels = false,
        showStatusStrip = false, ringClock = true, showDate = false, showCharacter = false, showSearch = false,
        metrics = setOf("cash"),
      ),
      settings,
    )
  }

  @Test fun oddOrMissingValuesKeepTheDefaults() {
    assertEquals(NativeSettings(), NativeSettings.parse("{}"))
    assertEquals(NativeSettings(), NativeSettings.parse("""{"themeMode":"neon","density":4,"pinnedMetrics":["nope"]}"""))
    assertNull(NativeSettings.parse(null))
    assertNull(NativeSettings.parse("not json"))
    assertNull(NativeSettings.parse("{" + " ".repeat(5000) + "}"))
  }

  @Test fun aPinnedThemeOnlyReplacesAPageThatDiffers() {
    val dark = DockPalette.DEFAULT
    val light = NativeSettings(themeMode = "light").palette(dark)
    assertTrue(light.light)
    assertFalse(NativeSettings(themeMode = "dark").palette(light).light)
    assertEquals(light, NativeSettings().palette(light))
    assertEquals(dark, NativeSettings(themeMode = "dark").palette(dark))
  }

  @Test fun onlyTranslucentBarsLetThePageThrough() {
    val color = 0xff101010.toInt()
    assertEquals(color, NativeSettings().surface(color, light = false))
    assertTrue((NativeSettings(translucent = true).surface(color, light = false) ushr 24) < 0xff)
  }

  @Test fun worldFlagNeedsAClearAnswer() {
    assertEquals(true, ClientFlags.worldEnabled("""{"version":1,"features":{"world":{"enabled":true}}}"""))
    assertEquals(false, ClientFlags.worldEnabled("""{"version":1,"features":{"world":{"enabled":false}}}"""))
    assertNull(ClientFlags.worldEnabled("""{"version":2,"features":{"world":{"enabled":false}}}"""))
    assertNull(ClientFlags.worldEnabled("""{"version":1,"features":{}}"""))
    assertNull(ClientFlags.worldEnabled("<html>"))
  }

  @Test fun moreOffersTheOtherWorldFirst() {
    val into = DockModel.fallback(true, otherWorld = AppAction.WORLD_DIVIDED).sheets.getValue("more").forDisplay()
    assertEquals("World Divided", into.first().links.first().label)
    val back = DockModel.fixture().withApp(true, otherWorld = AppAction.GAME).sheets.getValue("more").forDisplay()
    assertEquals("A House Divided", back.first().links.first().label)
    assertTrue(DockModel.fallback(true).sheets.getValue("more").forDisplay().flatMap { it.links }
      .none { it.app == AppAction.WORLD_DIVIDED || it.app == AppAction.GAME })
  }

  @Test fun theRingCountsDownTheHour() {
    val now = 1_000_000L
    val status = DockStatus.preview(now)
    val next = status.nextTurnAt!!
    val half = TopBarFormat.idleRing(status, next - 1_800_000L)!!
    assertEquals(0.5f, half.first, 0.001f)
    assertEquals("30m", half.second)
    assertEquals("45s", TopBarFormat.idleRing(status, next - 45_000L)!!.second)
    assertNull(TopBarFormat.idleRing(status, next + 1L))
    assertNull(TopBarFormat.idleRing(null, now))
  }
}

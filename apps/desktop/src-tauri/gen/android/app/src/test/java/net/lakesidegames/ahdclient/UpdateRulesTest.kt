package net.lakesidegames.ahdclient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRulesTest {
  private val page = "https://lakesidegames.net/download/a-house-divided/"
  private val opsPage = "https://ops.lakesidegames.net/downloads/"
  private val apk = "https://ops.lakesidegames.net/downloads/AHDClient_2.12.2_universal.apk"
  private val sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

  private fun body(
    code: Any = 2011000,
    name: String = "2.11.0",
    url: String = page,
    apkUrl: String? = null,
    sha256: String? = null,
  ): String {
    val extra = buildString {
      if (apkUrl != null) append(""","apkUrl":"$apkUrl"""")
      if (sha256 != null) append(""","sha256":"$sha256"""")
    }
    return """{"versionCode":$code,"versionName":"$name","pageUrl":"$url"$extra}"""
  }

  @Test fun readsAGoodManifest() {
    val release = UpdateRules.parse(body())!!
    assertEquals(2011000L, release.versionCode)
    assertEquals("2.11.0", release.versionName)
    assertEquals(page, release.pageUrl)
    assertFalse(release.canInstallInApp)

    val opsRelease = UpdateRules.parse(body(url = opsPage))!!
    assertEquals(opsPage, opsRelease.pageUrl)
  }

  @Test fun readsVerifiedApkManifest() {
    val release = UpdateRules.parse(body(code = 2012002, name = "2.12.2", apkUrl = apk, sha256 = sha.uppercase()))!!
    assertTrue(release.canInstallInApp)
    assertEquals(apk, release.apkUrl)
    assertEquals(sha, release.sha256)

    // Missing or invalid digest drops in-app install but keeps the page fallback.
    val missingSha = UpdateRules.parse(body(apkUrl = apk))!!
    assertFalse(missingSha.canInstallInApp)
    assertNull(missingSha.apkUrl)
    assertNull(missingSha.sha256)

    val badHostApk = UpdateRules.parse(body(apkUrl = "https://evil.example/app.apk", sha256 = sha))!!
    assertFalse(badHostApk.canInstallInApp)
  }

  @Test fun checksDownloadRedirectHosts() {
    assertNotNull(UpdateRules.safeDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/123?sig=abc"))
    assertNotNull(UpdateRules.safeDownloadUrl("https://release-assets.githubusercontent.com/github-production-release-asset/123"))
    assertNull(UpdateRules.safeDownloadUrl("http://objects.githubusercontent.com/file.apk"))
    assertNull(UpdateRules.safeDownloadUrl("https://evil.example/file.apk"))
  }

  @Test fun rejectsBrokenOrUnsafeManifests() {
    for (bad in listOf(
      null, "", "not json", "{}", body(code = 0), body(code = -3), body(name = ""), body(name = "x".repeat(40)),
      body(url = "http://ops.lakesidegames.net/downloads/"), body(url = "https://evil.example/downloads/"),
      body(url = "https://ops.lakesidegames.net.evil.example/"), body(url = "https://user@ops.lakesidegames.net/"),
      body(url = "https://ops.lakesidegames.net:8443/"), body(url = "javascript:alert(1)"), body(url = ""),
      "x".repeat(5000),
    )) assertNull(bad.toString(), UpdateRules.parse(bad))
  }

  @Test fun comparesVersionCodes() {
    val release = UpdateRules.parse(body())!!
    assertTrue(UpdateRules.isNewer(2010000, release))
    assertFalse(UpdateRules.isNewer(2011000, release))
    assertFalse(UpdateRules.isNewer(2012000, release))
    assertFalse(UpdateRules.isNewer(1, null))
  }

  @Test fun playInstallsAreLeftToPlay() {
    assertFalse(UpdateRules.directInstall("com.android.vending"))
    assertTrue(UpdateRules.directInstall(null))
    assertTrue(UpdateRules.directInstall("com.google.android.packageinstaller"))
    assertTrue(UpdateRules.directInstall("com.android.shell"))
  }

  @Test fun checksPeriodically() {
    val interval = UpdateRules.CHECK_INTERVAL_MS
    assertTrue(UpdateRules.due(1000, 0))
    assertFalse(UpdateRules.due(interval - 1 + 5, 5))
    assertTrue(UpdateRules.due(interval + 5, 5))
    // A clock that went backwards must not stop checks for good.
    assertTrue(UpdateRules.due(5, 1000))
  }

  @Test fun bannerShowsOncePerVersion() {
    val release = UpdateRules.parse(body())!!
    assertTrue(UpdateRules.shouldBanner(true, 0, release))
    assertFalse(UpdateRules.shouldBanner(true, release.versionCode, release))
    assertFalse(UpdateRules.shouldBanner(false, 0, release))
    assertFalse(UpdateRules.shouldBanner(true, 0, null))
    val later = UpdateRules.parse(body(code = 2012000, name = "2.12.0"))!!
    assertTrue(UpdateRules.shouldBanner(true, release.versionCode, later))
    assertNotNull(later)
  }

  @Test fun verifiesApkSigningCertificates() {
    assertTrue(UpdateRules.signingCertMatches(setOf("AA:BB"), setOf("aa:bb", "cc:dd")))
    assertFalse(UpdateRules.signingCertMatches(emptySet(), setOf("aa:bb")))
    assertFalse(UpdateRules.signingCertMatches(setOf("aa:bb"), emptySet()))
    assertFalse(UpdateRules.signingCertMatches(setOf("11:22"), setOf("33:44")))
  }

  @Test fun computesBoundedDownloadProgress() {
    assertEquals(-1, UpdateRules.downloadPercent(1024L, 0L))
    assertEquals(-1, UpdateRules.downloadPercent(1024L, -10L))
    assertEquals(0, UpdateRules.downloadPercent(0L, 100L))
    assertEquals(50, UpdateRules.downloadPercent(50L, 100L))
    assertEquals(100, UpdateRules.downloadPercent(150L, 100L))
  }
}

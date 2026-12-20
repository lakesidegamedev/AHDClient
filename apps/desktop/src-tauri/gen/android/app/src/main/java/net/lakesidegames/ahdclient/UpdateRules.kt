package net.lakesidegames.ahdclient

import org.json.JSONObject

/**
 * The rules for telling direct-download players about a newer build, with no Android types so
 * they run on the JVM. When the manifest includes a verified APK address and SHA-256 digest,
 * the app can download, verify, and hand it to Android's package installer; otherwise it opens
 * the download page in the browser.
 */
object UpdateRules {
  /** The one place the manifest is fetched from. Never taken from anywhere else. */
  const val MANIFEST_URL = "https://ops.lakesidegames.net/downloads/AHDClient-android-latest.json"
  private val PAGE_HOSTS = setOf("lakesidegames.net", "ops.lakesidegames.net")
  private val APK_HOSTS = setOf("ops.lakesidegames.net", "lakesidegames.net", "github.com")
  private val DOWNLOAD_HOSTS = setOf(
    "ops.lakesidegames.net",
    "lakesidegames.net",
    "github.com",
    "release-assets.githubusercontent.com",
    "objects.githubusercontent.com",
  )
  const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
  const val MAX_APK_BYTES = 150L * 1024 * 1024
  private const val MAX_NAME = 32
  private const val MAX_PAGE = 200
  private const val MAX_APK_URL = 512
  private const val PLAY_STORE = "com.android.vending"

  class Release(
    val versionCode: Long,
    val versionName: String,
    val pageUrl: String,
    val apkUrl: String? = null,
    val sha256: String? = null,
  ) {
    val canInstallInApp: Boolean get() = apkUrl != null && sha256 != null
  }

  /** A manifest body as a release, or null when anything about it is off. */
  fun parse(body: String?): Release? {
    if (body.isNullOrBlank() || body.length > 4096) return null
    return try {
      val json = JSONObject(body)
      val code = json.optLong("versionCode", -1L)
      val name = json.optString("versionName", "").trim()
      val page = safePage(json.optString("pageUrl", ""))
      if (code <= 0 || name.isEmpty() || name.length > MAX_NAME || name.any { it.isISOControl() } || page == null) {
        return null
      }
      val rawApk = if (json.has("apkUrl") && !json.isNull("apkUrl")) safeApkUrl(json.optString("apkUrl", "")) else null
      val rawSha = if (json.has("sha256") && !json.isNull("sha256")) safeSha256(json.optString("sha256", "")) else null
      val hasVerifiedApk = rawApk != null && rawSha != null
      Release(
        versionCode = code,
        versionName = name,
        pageUrl = page,
        apkUrl = if (hasVerifiedApk) rawApk else null,
        sha256 = if (hasVerifiedApk) rawSha else null,
      )
    } catch (_: Exception) {
      null
    }
  }

  /** https on the Lakeside download hosts only, no credentials or odd port, so a bad manifest cannot send the player elsewhere. */
  fun safePage(value: String?): String? {
    if (value.isNullOrEmpty() || value.length > MAX_PAGE || value.any { it.code > 126 || it.code < 33 }) return null
    val uri = try { java.net.URI(value) } catch (_: Exception) { return null }
    val ok = uri.scheme == "https" && uri.host in PAGE_HOSTS && uri.port == -1 && uri.userInfo == null
    return value.takeIf { ok }
  }

  /** https APK link on our mirror or GitHub Releases only. */
  fun safeApkUrl(value: String?): String? {
    if (value.isNullOrEmpty() || value.length > MAX_APK_URL || value.any { it.code > 126 || it.code < 33 }) return null
    val uri = try { java.net.URI(value) } catch (_: Exception) { return null }
    val path = uri.path ?: return null
    val ok = uri.scheme == "https" && uri.host in APK_HOSTS && uri.port == -1 && uri.userInfo == null &&
      path.lowercase().endsWith(".apk")
    return value.takeIf { ok }
  }

  /** Allowed https target during APK download redirects (includes GitHub's release asset CDN). */
  fun safeDownloadUrl(value: String?): String? {
    if (value.isNullOrEmpty() || value.length > 2048 || value.any { it.code > 126 || it.code < 33 }) return null
    val uri = try { java.net.URI(value) } catch (_: Exception) { return null }
    val ok = uri.scheme == "https" && uri.host in DOWNLOAD_HOSTS && uri.port == -1 && uri.userInfo == null
    return value.takeIf { ok }
  }

  /** 64 lowercase hexadecimal characters. */
  fun safeSha256(value: String?): String? {
    val clean = value?.trim()?.lowercase() ?: return null
    if (clean.length != 64) return null
    if (clean.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
    return clean
  }

  fun isNewer(installedCode: Long, release: Release?): Boolean = release != null && release.versionCode > installedCode

  /**
   * Only builds that did not come from Google Play hear about updates: Play looks after its own.
   * An unknown installer (a browser, a file manager, adb) counts as direct.
   */
  fun directInstall(installer: String?): Boolean = installer != PLAY_STORE

  fun due(now: Long, lastCheck: Long): Boolean = lastCheck <= 0 || now < lastCheck || now - lastCheck >= CHECK_INTERVAL_MS

  /** The one-time banner: a newer build exists and the player has not been told about this particular one. */
  fun shouldBanner(newer: Boolean, announcedCode: Long, release: Release?): Boolean =
    newer && release != null && announcedCode < release.versionCode
}

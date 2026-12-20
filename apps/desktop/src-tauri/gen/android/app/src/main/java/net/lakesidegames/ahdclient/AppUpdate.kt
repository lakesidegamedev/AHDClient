package net.lakesidegames.ahdclient

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Direct-download players hear about a newer build: a periodic check of a tiny manifest,
 * a row in More, and a one-time notice. When the manifest includes a signed APK URL and
 * SHA-256 digest, the app downloads and verifies the APK and hands it to Android's package
 * installer; otherwise (or on failure) it opens the download page in the browser.
 * Google Play installs never see any of it.
 */
object AppUpdate {
  private const val PREFS = "ahd-update"
  private const val LAST_CHECK = "lastCheck"
  private const val CODE = "code"
  private const val NAME = "name"
  private const val PAGE = "page"
  private const val APK_URL = "apkUrl"
  private const val SHA256 = "sha256"
  private const val ANNOUNCED = "announced"
  private const val MAX_BYTES = 4096
  private const val MAX_REDIRECTS = 5

  @Volatile private var running = false
  @Volatile private var downloading = false

  private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private fun installedCode(context: Context): Long = try {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
  } catch (_: Exception) { Long.MAX_VALUE }

  @Suppress("DEPRECATION")
  private fun installer(context: Context): String? = try {
    if (Build.VERSION.SDK_INT >= 30) context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
    else context.packageManager.getInstallerPackageName(context.packageName)
  } catch (_: Exception) { null }

  private fun stored(context: Context): UpdateRules.Release? {
    val p = prefs(context)
    val code = p.getLong(CODE, 0L)
    val name = p.getString(NAME, null)
    val page = UpdateRules.safePage(p.getString(PAGE, null))
    if (code <= 0 || name.isNullOrEmpty() || page == null) return null
    val apk = UpdateRules.safeApkUrl(p.getString(APK_URL, null))
    val sha = UpdateRules.safeSha256(p.getString(SHA256, null))
    val verified = apk != null && sha != null
    return UpdateRules.Release(code, name, page, if (verified) apk else null, if (verified) sha else null)
  }

  /** The newer build the player can get, or null (up to date, Play install, or nothing known yet). */
  fun available(context: Context): UpdateRules.Release? {
    if (!UpdateRules.directInstall(installer(context))) return null
    return stored(context)?.takeIf { UpdateRules.isNewer(installedCode(context), it) }
  }

  /** On resume. Fetches periodically off the UI thread, then offers the one-time notice. */
  fun checkIfDue(activity: MainActivity) {
    val context = activity.applicationContext
    if (!UpdateRules.directInstall(installer(context))) return
    if (running) { announce(activity); return }
    val now = System.currentTimeMillis()
    if (!UpdateRules.due(now, prefs(context).getLong(LAST_CHECK, 0L))) { announce(activity); return }
    running = true
    Thread {
      try {
        val release = CompanionSafety.get("update check", null as UpdateRules.Release?) { fetch() }
        // A failed fetch still counts as a check, so an unreachable host is not retried on every resume.
        val edit = prefs(context).edit().putLong(LAST_CHECK, now)
        if (release != null) {
          edit.putLong(CODE, release.versionCode)
            .putString(NAME, release.versionName)
            .putString(PAGE, release.pageUrl)
            .putString(APK_URL, release.apkUrl)
            .putString(SHA256, release.sha256)
        }
        edit.apply()
      } finally {
        running = false
      }
      activity.runOnUiThread { CompanionSafety.run("update notice") { announce(activity) } }
    }.start()
  }

  private fun fetch(): UpdateRules.Release? {
    val connection = URL(UpdateRules.MANIFEST_URL).openConnection() as HttpURLConnection
    return try {
      connection.connectTimeout = 8000
      connection.readTimeout = 8000
      connection.instanceFollowRedirects = false
      if (connection.responseCode != 200) return null
      val bytes = connection.inputStream.use { it.readNBytesCapped(MAX_BYTES) } ?: return null
      UpdateRules.parse(String(bytes, Charsets.UTF_8))
    } finally {
      connection.disconnect()
    }
  }

  private fun java.io.InputStream.readNBytesCapped(limit: Int): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(1024)
    while (true) {
      val read = read(buffer)
      if (read < 0) break
      out.write(buffer, 0, read)
      if (out.size() > limit) return null
    }
    return out.toByteArray()
  }

  /** Shows the notice once per new version. Main thread only. */
  private fun announce(activity: MainActivity) {
    if (activity.isFinishing || activity.isDestroyed) return
    val release = available(activity)
    val p = prefs(activity)
    if (!UpdateRules.shouldBanner(release != null, p.getLong(ANNOUNCED, 0L), release)) return
    release ?: return
    p.edit().putLong(ANNOUNCED, release.versionCode).apply()
    val body = if (release.canInstallInApp) Texts.s(R.string.update_body_install) else Texts.s(R.string.update_body)
    val action = if (release.canInstallInApp) Texts.s(R.string.update_install_now) else Texts.s(R.string.update_download)
    AlertDialog.Builder(activity)
      .setTitle(Texts.s(R.string.update_title, release.versionName))
      .setMessage(body)
      .setPositiveButton(action) { _, _ -> installOrOpen(activity, release) }
      .setNegativeButton(Texts.s(R.string.update_later), null)
      .show()
  }

  /** Downloads and installs the verified APK in-app when available, falling back to the download page. */
  fun installOrOpen(activity: Activity, release: UpdateRules.Release) {
    val apkUrl = release.apkUrl
    val expectedSha = release.sha256
    if (apkUrl == null || expectedSha == null) {
      openPage(activity, release)
      return
    }
    if (downloading) {
      Toast.makeText(activity, Texts.s(R.string.update_downloading), Toast.LENGTH_SHORT).show()
      return
    }
    val context = activity.applicationContext
    val targetFile = cachedApkFile(context, release.versionCode)
    if (targetFile.isFile && verifyFileSha256(targetFile, expectedSha)) {
      promptOrInstall(activity, targetFile, release)
      return
    }
    downloading = true
    Toast.makeText(activity, Texts.s(R.string.update_downloading), Toast.LENGTH_LONG).show()
    Thread {
      val downloaded = CompanionSafety.get("update apk download", null as File?) {
        downloadAndVerify(context, release.versionCode, apkUrl, expectedSha)
      }
      downloading = false
      activity.runOnUiThread {
        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
        if (downloaded != null) {
          CompanionSafety.run("update apk install") { promptOrInstall(activity, downloaded, release) }
        } else {
          Toast.makeText(activity, Texts.s(R.string.update_download_failed), Toast.LENGTH_LONG).show()
          openPage(activity, release)
        }
      }
    }.start()
  }

  private fun updatesDir(context: Context): File = File(context.cacheDir, "updates").apply { mkdirs() }

  private fun cachedApkFile(context: Context, versionCode: Long): File =
    File(updatesDir(context), "AHDClient-$versionCode.apk")

  private fun downloadAndVerify(context: Context, versionCode: Long, startUrl: String, expectedSha: String): File? {
    val dir = updatesDir(context)
    dir.listFiles()?.forEach { existing ->
      if (existing.name != "AHDClient-$versionCode.apk") existing.delete()
    }
    val tempFile = File(dir, "AHDClient-$versionCode.apk.tmp")
    val finalFile = File(dir, "AHDClient-$versionCode.apk")
    var currentUrl: String? = UpdateRules.safeApkUrl(startUrl) ?: return null
    var redirects = 0
    while (currentUrl != null && redirects <= MAX_REDIRECTS) {
      val conn = URL(currentUrl).openConnection() as HttpURLConnection
      try {
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = false
        val code = conn.responseCode
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
          val location = conn.getHeaderField("Location") ?: return null
          val resolved = try { URL(URL(currentUrl), location).toString() } catch (_: Exception) { return null }
          currentUrl = UpdateRules.safeDownloadUrl(resolved) ?: return null
          redirects++
          continue
        }
        if (code != 200) return null
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        conn.inputStream.use { input ->
          FileOutputStream(tempFile).use { output ->
            val buf = ByteArray(16 * 1024)
            while (true) {
              val read = input.read(buf)
              if (read < 0) break
              total += read
              if (total > UpdateRules.MAX_APK_BYTES) {
                tempFile.delete()
                return null
              }
              digest.update(buf, 0, read)
              output.write(buf, 0, read)
            }
          }
        }
        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actualSha.equals(expectedSha, ignoreCase = true)) {
          tempFile.delete()
          return null
        }
        if (finalFile.exists()) finalFile.delete()
        if (!tempFile.renameTo(finalFile)) {
          tempFile.delete()
          return null
        }
        return finalFile
      } finally {
        conn.disconnect()
      }
    }
    tempFile.delete()
    return null
  }

  private fun verifyFileSha256(file: File, expectedSha: String): Boolean = try {
    if (file.length() <= 0 || file.length() > UpdateRules.MAX_APK_BYTES) false
    else {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buf = ByteArray(16 * 1024)
        while (true) {
          val read = input.read(buf)
          if (read < 0) break
          digest.update(buf, 0, read)
        }
      }
      val actual = digest.digest().joinToString("") { "%02x".format(it) }
      actual.equals(expectedSha, ignoreCase = true)
    }
  } catch (_: Exception) { false }

  private fun promptOrInstall(activity: Activity, apkFile: File, release: UpdateRules.Release) {
    if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
      AlertDialog.Builder(activity)
        .setTitle(Texts.s(R.string.update_permission_title))
        .setMessage(Texts.s(R.string.update_permission_body))
        .setPositiveButton(Texts.s(R.string.alerts_open_settings)) { _, _ ->
          try {
            activity.startActivity(
              Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            )
          } catch (_: ActivityNotFoundException) {
            openPage(activity, release)
          }
        }
        .setNeutralButton(Texts.s(R.string.update_download)) { _, _ -> openPage(activity, release) }
        .setNegativeButton(Texts.s(R.string.update_later), null)
        .show()
      return
    }
    launchInstaller(activity, apkFile, release)
  }

  private fun launchInstaller(activity: Activity, apkFile: File, release: UpdateRules.Release) {
    try {
      val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
      val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      activity.startActivity(intent)
    } catch (_: Exception) {
      openPage(activity, release)
    }
  }

  /** The browser, on the fixed download page. The address is checked again at the last step. */
  fun openPage(activity: Activity, release: UpdateRules.Release) {
    val page = UpdateRules.safePage(release.pageUrl) ?: return
    try {
      activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page)).addCategory(Intent.CATEGORY_BROWSABLE))
    } catch (_: ActivityNotFoundException) {
      // No browser on the phone: nothing to open.
    }
  }
}

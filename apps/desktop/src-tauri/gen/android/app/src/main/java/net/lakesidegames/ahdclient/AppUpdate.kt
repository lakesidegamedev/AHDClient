package net.lakesidegames.ahdclient

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct-download updater for Android builds installed outside Google Play:
 * checks AHDClient-android-latest.json periodically and in the background,
 * downloads with a progress dialog, verifies BOTH file SHA-256 and the APK
 * signing certificate against the installed app, resumes automatically after
 * the player enables "Install unknown apps", and hands off through
 * PackageInstaller (with FileProvider fallback).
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
  private const val NOTIFIED = "notified"
  private const val PENDING_CODE = "pendingInstallCode"
  private const val CHANNEL_ID = "ahd-updates"
  private const val NOTIFICATION_ID = 4402
  private const val MAX_BYTES = 4096
  private const val MAX_REDIRECTS = 5
  const val ACTION_INSTALL_STATUS = "net.lakesidegames.ahdclient.UPDATE_INSTALL_STATUS"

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

  private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
  }

  @Suppress("DEPRECATION")
  private fun installedSigningCerts(context: Context): Set<String> = try {
    val pm = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val info = pm.getPackageInfo(context.packageName, flags)
    extractCertDigests(info)
  } catch (_: Exception) { emptySet() }

  @Suppress("DEPRECATION")
  private fun archiveSigningCerts(context: Context, apkFile: File): Set<String> {
    return try {
      val pm = context.packageManager
      val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
      val info = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return emptySet()
      if (info.packageName != context.packageName) return emptySet()
      extractCertDigests(info)
    } catch (_: Exception) {
      emptySet()
    }
  }

  @Suppress("DEPRECATION")
  private fun extractCertDigests(info: android.content.pm.PackageInfo): Set<String> {
    val out = HashSet<String>()
    if (Build.VERSION.SDK_INT >= 28) {
      val signing = info.signingInfo
      val sigs = when {
        signing == null -> null
        signing.hasMultipleSigners() -> signing.apkContentsSigners
        else -> signing.signingCertificateHistory
      }
      sigs?.forEach { out.add(sha256Hex(it.toByteArray())) }
    } else {
      info.signatures?.forEach { out.add(sha256Hex(it.toByteArray())) }
    }
    return out
  }

  private fun verifySignature(context: Context, apkFile: File): Boolean {
    val installed = installedSigningCerts(context)
    val archive = archiveSigningCerts(context, apkFile)
    return UpdateRules.signingCertMatches(installed, archive)
  }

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

  /** Schedules a lightweight periodic background check on direct installs. */
  fun scheduleBackgroundCheck(context: Context) {
    val app = context.applicationContext
    if (!UpdateRules.directInstall(installer(app))) return
    CompanionSafety.run("update job schedule") {
      val scheduler = app.getSystemService(JobScheduler::class.java) ?: return@run
      if (scheduler.getPendingJob(UpdateRules.UPDATE_JOB_ID) != null) return@run
      val job = JobInfo.Builder(UpdateRules.UPDATE_JOB_ID, ComponentName(app, UpdateCheckJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setPeriodic(UpdateRules.BACKGROUND_INTERVAL_MS)
        .build()
      scheduler.schedule(job)
    }
  }

  /** Fetches the manifest synchronously (worker threads / JobService only). */
  internal fun refreshNow(context: Context): UpdateRules.Release? {
    val app = context.applicationContext
    if (!UpdateRules.directInstall(installer(app))) return null
    val now = System.currentTimeMillis()
    val release = CompanionSafety.get("update check", null as UpdateRules.Release?) { fetch() }
    val edit = prefs(app).edit().putLong(LAST_CHECK, now)
    if (release != null) {
      edit.putLong(CODE, release.versionCode)
        .putString(NAME, release.versionName)
        .putString(PAGE, release.pageUrl)
        .putString(APK_URL, release.apkUrl)
        .putString(SHA256, release.sha256)
    }
    edit.apply()
    return available(app)
  }

  /** On resume: resume any APK waiting on the unknown-sources permission, then check if due. */
  fun checkIfDue(activity: MainActivity) {
    val context = activity.applicationContext
    if (!UpdateRules.directInstall(installer(context))) return
    resumePendingInstall(activity)
    if (running) { announce(activity); return }
    val now = System.currentTimeMillis()
    if (!UpdateRules.due(now, prefs(context).getLong(LAST_CHECK, 0L))) { announce(activity); return }
    running = true
    Thread {
      try {
        refreshNow(context)
      } finally {
        running = false
      }
      activity.runOnUiThread { CompanionSafety.run("update notice") { announce(activity) } }
    }.start()
  }

  /** Player-initiated update check from More -> App settings. */
  fun checkNow(activity: Activity) {
    val context = activity.applicationContext
    if (!UpdateRules.directInstall(installer(context))) return
    if (running) return
    running = true
    Toast.makeText(activity, Texts.s(R.string.update_checking), Toast.LENGTH_SHORT).show()
    Thread {
      val release = try {
        refreshNow(context)
      } finally {
        running = false
      }
      activity.runOnUiThread {
        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
        if (release != null) {
          prefs(context).edit().putLong(ANNOUNCED, release.versionCode).apply()
          val body = if (release.canInstallInApp) Texts.s(R.string.update_body_install) else Texts.s(R.string.update_body)
          val action = if (release.canInstallInApp) Texts.s(R.string.update_install_now) else Texts.s(R.string.update_download)
          AlertDialog.Builder(activity)
            .setTitle(Texts.s(R.string.update_title, release.versionName))
            .setMessage(body)
            .setPositiveButton(action) { _, _ -> installOrOpen(activity, release) }
            .setNegativeButton(Texts.s(R.string.update_later), null)
            .show()
        } else {
          Toast.makeText(activity, Texts.s(R.string.update_up_to_date, BuildConfig.VERSION_NAME), Toast.LENGTH_SHORT).show()
        }
      }
    }.start()
  }

  /** Resumes installing a downloaded verified APK right after returning from Android Settings. */
  private fun resumePendingInstall(activity: Activity) {
    val p = prefs(activity)
    val pendingCode = p.getLong(PENDING_CODE, 0L)
    if (pendingCode <= 0L) return
    val release = available(activity)
    if (release == null || release.versionCode != pendingCode) {
      p.edit().remove(PENDING_CODE).apply()
      return
    }
    if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) return
    val file = cachedApkFile(activity.applicationContext, pendingCode)
    val expectedSha = release.sha256 ?: return
    if (file.isFile && verifyFileSha256(file, expectedSha) && verifySignature(activity.applicationContext, file)) {
      p.edit().remove(PENDING_CODE).apply()
      launchInstaller(activity, file, release)
    }
  }

  internal fun maybeNotify(context: Context, release: UpdateRules.Release) {
    val p = prefs(context)
    if (p.getLong(NOTIFIED, 0L) >= release.versionCode) return
    if (Build.VERSION.SDK_INT >= 33 &&
      context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      return
    }
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    if (Build.VERSION.SDK_INT >= 26) {
      val channel = NotificationChannel(
        CHANNEL_ID,
        Texts.s(R.string.update_channel_name),
        NotificationManager.IMPORTANCE_LOW,
      )
      manager.createNotificationChannel(channel)
    }
    val launch = Intent(context, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val pi = PendingIntent.getActivity(
      context,
      NOTIFICATION_ID,
      launch,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val notification = NotificationCompat.Builder(context, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(Texts.s(R.string.update_title, release.versionName))
      .setContentText(Texts.s(R.string.update_body_install))
      .setContentIntent(pi)
      .setAutoCancel(true)
      .build()
    manager.notify(NOTIFICATION_ID, notification)
    p.edit().putLong(NOTIFIED, release.versionCode).apply()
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

  private enum class DownloadResult { OK, CANCELLED, SIGNATURE_MISMATCH, FAILED }

  /** Downloads with progress, verifies SHA-256 + signing cert, and installs in-app. */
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
    if (targetFile.isFile && verifyFileSha256(targetFile, expectedSha) && verifySignature(context, targetFile)) {
      promptOrInstall(activity, targetFile, release)
      return
    }

    val cancelled = AtomicBoolean(false)
    val density = activity.resources.displayMetrics.density
    val pad = (20 * density).toInt()
    val box = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(pad, (12 * density).toInt(), pad, (8 * density).toInt())
    }
    val status = TextView(activity).apply {
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      text = Texts.s(R.string.update_downloading)
      gravity = Gravity.START
    }
    val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
      isIndeterminate = true
      max = 100
    }
    box.addView(status)
    box.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).also {
      it.topMargin = (10 * density).toInt()
    })
    val dialog = AlertDialog.Builder(activity)
      .setTitle(Texts.s(R.string.update_title, release.versionName))
      .setView(box)
      .setCancelable(false)
      .setNegativeButton(Texts.s(R.string.update_cancel)) { _, _ -> cancelled.set(true) }
      .show()

    downloading = true
    Thread {
      var result = DownloadResult.FAILED
      try {
        result = downloadAndVerify(context, release.versionCode, apkUrl, expectedSha, cancelled) { downloaded, total ->
          val pct = UpdateRules.downloadPercent(downloaded, total)
          activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            if (pct >= 0) {
              bar.isIndeterminate = false
              bar.progress = pct
              val dlMb = downloaded / (1024f * 1024f)
              val totMb = total / (1024f * 1024f)
              status.text = Texts.s(R.string.update_download_progress, "%.1f".format(dlMb), "%.1f".format(totMb), pct)
            } else {
              bar.isIndeterminate = true
              val dlMb = downloaded / (1024f * 1024f)
              status.text = Texts.s(R.string.update_downloading) + " (%.1f MB)".format(dlMb)
            }
          }
        }
      } finally {
        downloading = false
      }
      activity.runOnUiThread {
        if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) dialog.dismiss()
        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
        when (result) {
          DownloadResult.OK -> CompanionSafety.run("update apk install") { promptOrInstall(activity, targetFile, release) }
          DownloadResult.CANCELLED -> Unit
          DownloadResult.SIGNATURE_MISMATCH -> {
            targetFile.delete()
            Toast.makeText(activity, Texts.s(R.string.update_signature_mismatch), Toast.LENGTH_LONG).show()
          }
          DownloadResult.FAILED -> {
            Toast.makeText(activity, Texts.s(R.string.update_download_failed), Toast.LENGTH_LONG).show()
            openPage(activity, release)
          }
        }
      }
    }.start()
  }

  private fun updatesDir(context: Context): File = File(context.cacheDir, "updates").apply { mkdirs() }

  private fun cachedApkFile(context: Context, versionCode: Long): File =
    File(updatesDir(context), "AHDClient-$versionCode.apk")

  private fun downloadAndVerify(
    context: Context,
    versionCode: Long,
    startUrl: String,
    expectedSha: String,
    cancelled: AtomicBoolean,
    onProgress: (Long, Long) -> Unit,
  ): DownloadResult {
    val dir = updatesDir(context)
    dir.listFiles()?.forEach { existing ->
      if (existing.name != "AHDClient-$versionCode.apk") existing.delete()
    }
    val tempFile = File(dir, "AHDClient-$versionCode.apk.tmp")
    val finalFile = File(dir, "AHDClient-$versionCode.apk")
    var currentUrl: String? = UpdateRules.safeApkUrl(startUrl) ?: return DownloadResult.FAILED
    var redirects = 0
    while (currentUrl != null && redirects <= MAX_REDIRECTS) {
      if (cancelled.get()) return DownloadResult.CANCELLED
      val conn = URL(currentUrl).openConnection() as HttpURLConnection
      try {
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = false
        val code = conn.responseCode
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
          val location = conn.getHeaderField("Location") ?: return DownloadResult.FAILED
          val resolved = try { URL(URL(currentUrl), location).toString() } catch (_: Exception) { return DownloadResult.FAILED }
          currentUrl = UpdateRules.safeDownloadUrl(resolved) ?: return DownloadResult.FAILED
          redirects++
          continue
        }
        if (code != 200) return DownloadResult.FAILED
        val totalBytes = if (Build.VERSION.SDK_INT >= 24) conn.contentLengthLong else conn.contentLength.toLong()
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var lastReported = 0L
        conn.inputStream.use { input ->
          FileOutputStream(tempFile).use { output ->
            val buf = ByteArray(16 * 1024)
            while (true) {
              if (cancelled.get()) {
                tempFile.delete()
                return DownloadResult.CANCELLED
              }
              val read = input.read(buf)
              if (read < 0) break
              total += read
              if (total > UpdateRules.MAX_APK_BYTES) {
                tempFile.delete()
                return DownloadResult.FAILED
              }
              digest.update(buf, 0, read)
              output.write(buf, 0, read)
              if (total - lastReported >= 131_072L || (totalBytes > 0 && total == totalBytes)) {
                lastReported = total
                onProgress(total, totalBytes)
              }
            }
          }
        }
        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actualSha.equals(expectedSha, ignoreCase = true)) {
          tempFile.delete()
          return DownloadResult.FAILED
        }
        if (!verifySignature(context, tempFile)) {
          tempFile.delete()
          return DownloadResult.SIGNATURE_MISMATCH
        }
        if (finalFile.exists()) finalFile.delete()
        if (!tempFile.renameTo(finalFile)) {
          tempFile.delete()
          return DownloadResult.FAILED
        }
        return DownloadResult.OK
      } finally {
        conn.disconnect()
      }
    }
    tempFile.delete()
    return DownloadResult.FAILED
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
      prefs(activity).edit().putLong(PENDING_CODE, release.versionCode).apply()
      AlertDialog.Builder(activity)
        .setTitle(Texts.s(R.string.update_permission_title))
        .setMessage(Texts.s(R.string.update_permission_body))
        .setPositiveButton(Texts.s(R.string.alerts_open_settings)) { _, _ ->
          try {
            activity.startActivity(
              Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            )
          } catch (_: ActivityNotFoundException) {
            prefs(activity).edit().remove(PENDING_CODE).apply()
            openPage(activity, release)
          }
        }
        .setNeutralButton(Texts.s(R.string.update_download)) { _, _ ->
          prefs(activity).edit().remove(PENDING_CODE).apply()
          openPage(activity, release)
        }
        .setNegativeButton(Texts.s(R.string.update_later)) { _, _ ->
          prefs(activity).edit().remove(PENDING_CODE).apply()
        }
        .show()
      return
    }
    launchInstaller(activity, apkFile, release)
  }

  private fun launchInstaller(activity: Activity, apkFile: File, release: UpdateRules.Release) {
    // Prefer PackageInstaller Session API for cleaner update progress and error status.
    val sessionStarted = CompanionSafety.get("package installer session", false) {
      installViaSession(activity.applicationContext, apkFile)
    }
    if (sessionStarted) return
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

  private fun installViaSession(context: Context, apkFile: File): Boolean {
    val installer = context.packageManager.packageInstaller
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
      setAppPackageName(context.packageName)
      setSize(apkFile.length())
      if (Build.VERSION.SDK_INT >= 31) {
        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
      }
    }
    val sessionId = installer.createSession(params)
    installer.openSession(sessionId).use { session ->
      session.openWrite("ahd-update.apk", 0, apkFile.length()).use { out ->
        apkFile.inputStream().use { input -> input.copyTo(out, 32 * 1024) }
        session.fsync(out)
      }
      val intent = Intent(context, UpdateInstallReceiver::class.java).apply { action = ACTION_INSTALL_STATUS }
      val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
      else PendingIntent.FLAG_UPDATE_CURRENT
      val pi = PendingIntent.getBroadcast(context, sessionId, intent, flags)
      session.commit(pi.intentSender)
    }
    return true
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

/** Receives PackageInstaller status callbacks and shows the system confirmation prompt when needed. */
class UpdateInstallReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != AppUpdate.ACTION_INSTALL_STATUS) return
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
    when (status) {
      PackageInstaller.STATUS_PENDING_USER_ACTION -> {
        @Suppress("DEPRECATION")
        val confirm = if (Build.VERSION.SDK_INT >= 33) {
          intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
          intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
        confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let {
          CompanionSafety.run("update confirm prompt") { context.startActivity(it) }
        }
      }
      PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
      else -> {
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
          Toast.makeText(
            context,
            if (!message.isNullOrBlank()) Texts.s(R.string.update_install_failed) + " ($message)"
            else Texts.s(R.string.update_install_failed),
            Toast.LENGTH_LONG,
          ).show()
        }
      }
    }
  }
}

/** Periodic background job checking AHDClient-android-latest.json for direct installs. */
class UpdateCheckJob : JobService() {
  override fun onStartJob(params: JobParameters?): Boolean {
    Thread {
      try {
        val release = AppUpdate.refreshNow(applicationContext)
        if (release != null) AppUpdate.maybeNotify(applicationContext, release)
      } finally {
        jobFinished(params, false)
      }
    }.start()
    return true
  }

  override fun onStopJob(params: JobParameters?): Boolean = false
}

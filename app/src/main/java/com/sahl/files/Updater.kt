package com.sahl.files

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sahl updates (same way as Sahl Adhan):
 *  - checks GitHub Releases when the app opens and once a day in the background,
 *  - shows "New version available" with the first line of the release notes,
 *  - "Update now" opens the APK link in the browser; tap the download to install.
 * No install permission is needed, which keeps Play Protect calmer.
 */
object Updater {
    private const val REPO = "AliSherif1309/SahlFiles"
    data class Release(val code: Int, val name: String, val apkUrl: String, val notes: String)

    private fun ar(c: Context) = c.resources.configuration.locales[0].language == "ar"
    fun tr(c: Context, en: String, arText: String) = if (ar(c)) arText else en

    private const val TRUSTED_DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"

    internal fun parseVersionTuple(tag: String): List<Int> {
        val clean = tag.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+')
        if (clean.isEmpty()) return emptyList()
        return clean.split('.').mapNotNull { it.toIntOrNull() }
    }

    internal fun isNewerVersion(remoteTag: String, currentVersionName: String, currentVersionCode: Int): Boolean {
        val r = parseVersionTuple(remoteTag)
        val c = parseVersionTuple(currentVersionName)
        if (r.isNotEmpty() && c.isNotEmpty()) {
            val len = maxOf(r.size, c.size)
            for (i in 0 until len) {
                val rv = r.getOrElse(i) { 0 }
                val cv = c.getOrElse(i) { 0 }
                if (rv != cv) return rv > cv
            }
            return false
        }
        val legacyCode = remoteTag.substringAfterLast('.').toIntOrNull() ?: 0
        return legacyCode > currentVersionCode
    }

    internal fun isTrustedApkUrl(url: String): Boolean =
        url.startsWith(TRUSTED_DOWNLOAD_PREFIX, ignoreCase = false) && url.endsWith(".apk", ignoreCase = true)

    private fun fetchViaRedirectFallback(): Release? {
        var con: HttpURLConnection? = null
        return try {
            con = (URL("https://github.com/$REPO/releases/latest").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 8000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "SahlFiles")
            }
            val loc = con.getHeaderField("Location") ?: return null
            val tag = loc.substringAfterLast('/').takeIf { it.isNotBlank() && it != "latest" } ?: return null
            if (!isNewerVersion(tag, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)) return null
            val code = parseVersionTuple(tag).lastOrNull() ?: (BuildConfig.VERSION_CODE + 1)
            val pageUrl = "https://github.com/$REPO/releases/tag/$tag"
            Release(code, tag, pageUrl, "")
        } catch (_: Exception) {
            null
        } finally {
            con?.disconnect()
        }
    }

    /** Blocking — call off the main thread. Returns a release only if it is newer. */
    fun fetchNewer(): Release? {
        var con: HttpURLConnection? = null
        return try {
            con = (URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "SahlFiles")
            }
            val status = con.responseCode
            if (status == 403 || status == 429) return fetchViaRedirectFallback()
            if (status !in 200..299) return null
            val body = con.inputStream.bufferedReader().use { it.readText() }
            val j = JSONObject(body)
            val tag = j.getString("tag_name")
            if (!isNewerVersion(tag, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)) return null
            val code = parseVersionTuple(tag).lastOrNull() ?: (BuildConfig.VERSION_CODE + 1)
            val assets = j.getJSONArray("assets")
            var url = ""
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                val dl = a.optString("browser_download_url", "")
                if (name.endsWith(".apk", ignoreCase = true) && isTrustedApkUrl(dl)) {
                    url = dl
                    break
                }
            }
            if (url.isNotEmpty())
                Release(code, tag, url, j.optString("body").lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "")
            else null
        } catch (_: Exception) {
            null
        } finally {
            con?.disconnect()
        }
    }

    /** Opens the verified APK or release link in the browser; tap the download to install. */
    fun downloadAndInstall(ctx: Context, r: Release) {
        val safeUrl = if (isTrustedApkUrl(r.apkUrl) || r.apkUrl.startsWith("https://github.com/$REPO/releases/")) r.apkUrl
        else "https://github.com/$REPO/releases/latest"
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun availableText(c: Context, r: Release) = tr(c, "New version available: ${r.name}", "إصدار جديد متاح: ${r.name}")
    fun upToDateText(c: Context) = tr(c, "You have the latest version (v${BuildConfig.VERSION_NAME})", "لديك آخر إصدار (v${BuildConfig.VERSION_NAME})")
    fun checkingText(c: Context) = tr(c, "Checking…", "جارٍ التحقق…")
    fun checkText(c: Context) = tr(c, "Check for updates", "التحقق من التحديثات")
    fun updateNowText(c: Context) = tr(c, "Update now", "حدّث الآن")
    fun downloadingText(c: Context) = tr(c, "Downloading in your browser — tap the download when it finishes to install",
        "جارٍ التنزيل في المتصفح — اضغط على الملف بعد انتهاء التنزيل لتثبيته")

    /** Sets a battery-friendly daily alarm (inexact) that checks for updates in the background. */
    fun scheduleDaily(c: Context) {
        val i = Intent(c, UpdateCheckReceiver::class.java)
        if (PendingIntent.getBroadcast(c, 4501, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE) != null) return
        val pi = PendingIntent.getBroadcast(c, 4501, i, PendingIntent.FLAG_IMMUTABLE)
        c.getSystemService(AlarmManager::class.java).setInexactRepeating(AlarmManager.RTC,
            System.currentTimeMillis() + AlarmManager.INTERVAL_HOUR * 3, AlarmManager.INTERVAL_DAY, pi)
    }

    /** Once a day from the background: post a notification if an update exists (once per version). */
    fun dailyCheck(ctx: Context) {
        val p = ctx.getSharedPreferences("sahl_updates", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - p.getLong("lastUpdateCheck", 0) < 20 * 3600_000L) return
        p.edit().putLong("lastUpdateCheck", now).apply()
        val r = fetchNewer() ?: return
        if (p.getInt("notifiedCode", 0) == r.code) return
        p.edit().putInt("notifiedCode", r.code).apply()
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("updates", checkText(ctx), NotificationManager.IMPORTANCE_DEFAULT))
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return
        val open = PendingIntent.getActivity(ctx, 5, launch, PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(500, SahlNotif.apply(ctx, Notification.Builder(ctx, "updates"))
                .setContentTitle(availableText(ctx, r))
                .setContentText(r.notes.ifBlank { updateNowText(ctx) })
                .setContentIntent(open).setAutoCancel(true).build())
        } catch (e: SecurityException) { }
    }
}

/** Fired by the daily alarm; checks GitHub off the main thread. */
class UpdateCheckReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val done = goAsync()
        Thread { try { Updater.dailyCheck(c.applicationContext) } finally { done.finish() } }.start()
    }
}

/** In-app prompts: check on open, manual check from the menu — always with a clear result. */
object UpdatePrompt {
    private var checked = false
    fun checkOnStart(a: android.app.Activity) {
        Updater.scheduleDaily(a)
        if (checked) return; checked = true
        Thread { Updater.fetchNewer()?.let { r -> a.runOnUiThread { if (!a.isFinishing) offer(a, r) } } }.start()
    }

    fun checkNow(a: android.app.Activity) {
        a.toast(Updater.checkingText(a))
        Thread {
            val r = Updater.fetchNewer()
            a.runOnUiThread { if (r == null) a.toast(Updater.upToDateText(a)) else offer(a, r) }
        }.start()
    }

    private fun offer(a: android.app.Activity, r: Updater.Release) {
        SahlUi.sahlDialog(
            a = a,
            title = Updater.availableText(a, r),
            message = r.notes.ifBlank { t("A new version of Sahl Files is ready.", "إصدار جديد من سهل للملفات جاهز.") },
            positiveText = Updater.updateNowText(a),
            onPositive = {
                Updater.downloadAndInstall(a, r)
                android.widget.Toast.makeText(a, Updater.downloadingText(a), android.widget.Toast.LENGTH_LONG).show()
            },
            negativeText = t("Later", "لاحقًا")
        )
    }
}

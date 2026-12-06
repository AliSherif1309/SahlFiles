package com.sahl.files

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Sahl Core (light) — the shared pieces every Sahl app has:
 * crash report screen, the Sahl chime, and Sahl Union (signature permission in the manifest).
 */
object SahlCore {
    const val UNION = "com.sahl.permission.UNION"

    /** Saves any crash and opens a simple report screen (works even when the main screen crashes). */
    fun catchCrashes(c: Context) {
        val app = c.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        if (prev is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(app, prev))
    }

    private class Handler(val app: Context, val prev: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            try {
                val v = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName } catch (x: Exception) { "?" }
                val log = "${app.packageName} v$v\n" + android.util.Log.getStackTraceString(e).take(6000)
                app.startActivity(Intent(app, SahlCrashActivity::class.java).putExtra("log", log)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                android.os.Process.killProcess(android.os.Process.myPid())
                System.exit(10)
            } catch (x: Exception) { prev?.uncaughtException(t, e) }
        }
    }

    /** The Sahl chime — the shared notification sound of every Sahl app (res/raw/sahl_chime). */
    fun chime(c: Context): Uri = Uri.parse("android.resource://${c.packageName}/raw/sahl_chime")

    fun chimeChannel(c: Context, id: String, name: String, importance: Int = NotificationManager.IMPORTANCE_HIGH) =
        NotificationChannel(id, name, importance).apply {
            setSound(chime(c), AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        }
}

/** Crash-report screen styled with SahlUi (safely guarded so it cannot crash itself). */
class SahlCrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { C.init(this) } catch (_: Exception) {}
        val log = intent.getStringExtra("log") ?: t("No report", "لا يوجد تقرير")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.BG)
            setPadding(dp(20), dp(18), dp(20), dp(20))
        }
        box.addView(label(t("Sahl crash report", "تقرير أعطال سهل"), 22f, C.TEXT, true).apply {
            setPadding(0, 0, 0, dp(12))
        })
        box.addView(button(t("Copy report", "نسخ التقرير")) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("crash", log))
            Toast.makeText(this@SahlCrashActivity, t("Copied", "تم النسخ"), Toast.LENGTH_SHORT).show()
        }, lp(android.view.ViewGroup.LayoutParams.WRAP_CONTENT).margins(this, b = 14))
        val logCard = ScrollView(this).apply {
            background = round(C.CARD, 16, C.LINE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(TextView(this@SahlCrashActivity).apply {
                text = log
                textSize = 11f
                setTextColor(C.TEXT)
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
            })
        }
        box.addView(logCard, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(box)
        box.applySafeInsets()
    }
}

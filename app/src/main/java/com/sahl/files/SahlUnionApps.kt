package com.sahl.files

import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Collator
import kotlin.math.roundToInt

object SahlUnionApps {
    private const val ACTION = "com.sahl.action.UNION_APP"
    private data class UnionApp(
        val pkgs: List<String>,
        val en: String,
        val ar: String,
        val repo: String
    )

    private val apps = listOf(
        UnionApp(listOf("com.sahl.phone"), "Phone", "الهاتف", "SahlPhone"),
        UnionApp(listOf("com.sahl.contacts"), "Contacts", "جهات الاتصال", "SahlContacts"),
        UnionApp(listOf("com.sahl.messages"), "Messages", "الرسائل", "SahlMessages"),
        UnionApp(listOf("com.sahl.camera"), "Camera", "الكاميرا", "SahlCamera"),
        UnionApp(listOf("com.sahl.gallery"), "Gallery", "المعرض", "SahlGallery"),
        UnionApp(listOf("com.sahl.tasks"), "Tasks", "المهام", "SahlTasks"),
        UnionApp(listOf("com.sahl.voice"), "Voice", "الصوت", "SahlVoice"),
        UnionApp(listOf("com.sahl.files"), "Files", "الملفات", "SahlFiles"),
        UnionApp(listOf("com.sahl.adhan"), "Adhan", "الأذان", "SahlAdhan"),
        UnionApp(listOf("com.sahl.qibla", "com.aly.trueqibla"), "Qibla", "القبلة", "SahlQibla"),
        UnionApp(listOf("com.sahl.tools"), "Tools", "الأدوات", "SahlTools"),
        UnionApp(listOf("com.aly.sahlsync", "com.sahl.sync"), "Sync", "المزامنة", "SahlSync"),
        UnionApp(listOf("com.aly.sahlpdf", "com.sahl.pdf"), "PDF", "PDF", "SahlPDF"),
        UnionApp(listOf("com.sahl.home"), "Theme", "الثيم", "SahlHome")
    )


    internal data class Entry(val pkg: String, val label: String, val order: Int)
    internal fun sortedEntries(entries: List<Entry>, self: String, locale: java.util.Locale): List<Entry> {
        val collator = Collator.getInstance(locale)
        return entries.filter { it.pkg != self }.sortedWith { a, b ->
            compareValues(a.order, b.order).takeIf { it != 0 }
                ?: collator.compare(a.label, b.label).takeIf { it != 0 }
                ?: a.pkg.compareTo(b.pkg).takeIf { it != 0 }
                ?: a.label.compareTo(b.label)
        }.distinctBy { it.pkg }
    }

    @Suppress("DEPRECATION")
    fun strip(c: Context, textColor: Int): View {
        val pm = c.packageManager
        val density = c.resources.displayMetrics.density
        fun px(v: Float) = (v * density).roundToInt()
        val locale = c.resources.configuration.locales[0]
        val ar = locale.language == "ar"
        val entries = mutableListOf<Entry>()
        val launches = mutableMapOf<String, Intent>()
        val downloads = mutableMapOf<String, UnionApp>()
        val query = Intent(ACTION).addCategory(Intent.CATEGORY_DEFAULT)
        val flags = PackageManager.GET_META_DATA
        val resolved = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(query, PackageManager.ResolveInfoFlags.of(flags.toLong()))
        } else {
            pm.queryIntentActivities(query, flags)
        }
        for (ri in resolved.sortedBy { it.activityInfo.name }) {
            val ai = ri.activityInfo
            val pkg = ai.packageName
            if (pkg == c.packageName || !ai.exported || !ai.enabled || launches.containsKey(pkg)) continue
            val meta = ai.metaData
            val labelId = meta?.getInt("com.sahl.union.short_label", 0) ?: 0
            val localized = if (labelId != 0) runCatching {
                val res = pm.getResourcesForApplication(pkg)
                val config = android.content.res.Configuration(res.configuration).apply { setLocale(locale) }
                pm.getResourcesForApplication(pkg).let { source ->
                    @Suppress("DEPRECATION")
                    android.content.res.Resources(source.assets, source.displayMetrics, config).getString(labelId)
                }
            }.getOrNull() else null
            val label = localized?.takeIf { it.isNotBlank() }
                ?: ri.loadLabel(pm).toString().removePrefix("Sahl ").removePrefix("سهل ")
            entries.add(Entry(pkg, label, meta?.getInt("com.sahl.union.order", 1000) ?: 1000))
            launches[pkg] = Intent(ACTION).setComponent(ComponentName(pkg, ai.name))
        }
        for ((index, app) in apps.withIndex()) {
            if (c.packageName in app.pkgs || app.pkgs.any { launches.containsKey(it) }) continue
            val pkg = app.pkgs.firstOrNull { pm.getLaunchIntentForPackage(it) != null } ?: app.pkgs.first()
            entries.add(Entry(pkg, if (ar) app.ar else app.en, 1000 + index))
            val launch = pm.getLaunchIntentForPackage(pkg)
            if (launch != null) launches[pkg] = launch else downloads[pkg] = app
        }
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(10f), 0, px(4f))
        }
        for (entry in sortedEntries(entries, c.packageName, locale)) {
            val tile = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(px(6f), 0, px(6f), 0)
                isFocusable = true
                contentDescription = entry.label
                setOnClickListener {
                    val launch = launches[entry.pkg]
                    if (launch != null) {
                        runCatching { c.startActivity(Intent(launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    } else downloads[entry.pkg]?.let { openLatestApk(c, it, ar) }
                }
            }
            tile.addView(ImageView(c).apply {
                background = GradientDrawable().apply {
                    setColor(0xFF0E4D3B.toInt())
                    cornerRadius = px(14f).toFloat()
                    setStroke(px(1.5f).coerceAtLeast(1), 0xFFD4A359.toInt())
                }
                setPadding(px(10f), px(10f), px(10f), px(10f))
                scaleType = ImageView.ScaleType.FIT_CENTER
                val icon = runCatching { pm.getApplicationIcon(entry.pkg) }.getOrNull()
                if (icon != null) setImageDrawable(icon) else {
                    setImageResource(R.drawable.ic_sahl_download)
                    setColorFilter(0xFFD4A359.toInt())
                }
            }, LinearLayout.LayoutParams(px(56f), px(56f)))
            tile.addView(TextView(c).apply {
                text = entry.label
                textSize = 12f
                SahlUi.applyFont(this, false)
                setTextColor(textColor)
                gravity = Gravity.CENTER
                setPadding(0, px(4f), 0, 0)
            }, LinearLayout.LayoutParams(-2, -2))
            row.addView(tile, LinearLayout.LayoutParams(-2, -2))
        }
        return HorizontalScrollView(c).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }

    private fun openLatestApk(c: Context, app: UnionApp, ar: Boolean) {
        val appCtx = c.applicationContext
        Toast.makeText(
            appCtx,
            if (ar) "جاري تحميل ${app.ar}..." else "Downloading Sahl ${app.en}...",
            Toast.LENGTH_SHORT
        ).show()

        Thread {
            val fallback = "https://github.com/AliSherif1309/${app.repo}/releases/latest"
            var con: HttpURLConnection? = null
            val target = try {
                con = (URL("https://api.github.com/repos/AliSherif1309/${app.repo}/releases/latest").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", "SahlUnion")
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
                if (con.responseCode in 200..299) {
                    val body = con.inputStream.bufferedReader().use { it.readText() }
                    val assets = JSONObject(body).optJSONArray("assets")
                    var apkUrl: String? = null
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.getJSONObject(i)
                            val name = a.optString("name", "")
                            if (name.endsWith(".apk", ignoreCase = true)) {
                                apkUrl = a.optString("browser_download_url", "").takeIf { it.isNotEmpty() }
                                break
                            }
                        }
                    }
                    apkUrl ?: fallback
                } else fallback
            } catch (_: Exception) {
                fallback
            } finally {
                con?.disconnect()
            }

            Handler(Looper.getMainLooper()).post {
                try {
                    appCtx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) { }
            }
        }.start()
    }
}

package com.sahl.files

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date

/**
 * File Inspector: metadata, MD5/SHA-256 Checksum Verifier with live Match/Mismatch badge,
 * and full APK Analyzer (package name, version, min/targetSdk, permissions, signing cert SHA-256).
 */
object Inspector {
    fun show(a: Activity, f: File) {
        val main = Handler(Looper.getMainLooper())
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)

        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.dp(18), a.dp(10), a.dp(18), a.dp(10))
        }

        fun copyableRow(title: String, value: String): TextView {
            val tv = a.label("$title: $value", 12f, C.TEXT).apply {
                setPadding(0, a.dp(3), 0, a.dp(3))
                setTextIsSelectable(true)
            }
            col.addView(tv)
            return tv
        }

        col.addView(a.label(f.absolutePath, 12f, C.SUB).apply { setTextIsSelectable(true); setPadding(0, 0, 0, a.dp(6)) })
        copyableRow(t("Size", "الحجم"), "${f.length().human()} (${f.length()} B)")
        copyableRow(t("Type", "النوع"), Fs.mime(f))
        copyableRow(t("Modified", "آخر تعديل"), df.format(Date(f.lastModified())))

        // Checksum Verifier
        col.addView(a.label(t("Checksums", "التحقق من البصمة"), 14f, C.GREEN, true).apply { setPadding(0, a.dp(12), 0, a.dp(4)) })
        var md5Val = ""
        var shaVal = ""
        val md5Tv = a.label("MD5: …", 12f, C.SUB).apply { setTextIsSelectable(true) }
        val shaTv = a.label("SHA-256: …", 12f, C.SUB).apply { setTextIsSelectable(true); setPadding(0, a.dp(4), 0, 0) }
        col.addView(md5Tv)
        col.addView(shaTv)

        val copyRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, a.dp(6), 0, a.dp(6))
            addView(a.button(t("Copy MD5", "نسخ MD5"), false) {
                if (md5Val.isNotEmpty()) {
                    a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("MD5", md5Val))
                    a.toast(t("MD5 copied ✓", "تم نسخ MD5 ✓"))
                }
            }, lp(LinearLayout.LayoutParams.WRAP_CONTENT).margins(a, r = 8))
            addView(a.button(t("Copy SHA-256", "نسخ SHA-256"), false) {
                if (shaVal.isNotEmpty()) {
                    a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SHA-256", shaVal))
                    a.toast(t("SHA-256 copied ✓", "تم نسخ SHA-256 ✓"))
                }
            })
        }
        col.addView(copyRow)

        val expectedEt = EditText(a).apply {
            hint = t("Paste expected MD5 or SHA-256 to verify…", "الصق MD5 أو SHA-256 المتوقع للتحقق…")
            textSize = 13f
            setTextColor(C.TEXT)
            setHintTextColor(C.SUB)
        }
        val badgeTv = a.label("", 13f, C.SUB, true).apply { setPadding(0, a.dp(2), 0, a.dp(8)) }
        col.addView(expectedEt)
        col.addView(badgeTv)

        fun updateBadge() {
            val exp = expectedEt.text.toString().trim().lowercase()
            if (exp.isEmpty()) {
                badgeTv.text = ""
                return
            }
            if (md5Val.isEmpty() && shaVal.isEmpty()) {
                badgeTv.text = t("Computing hashes…", "جارٍ الحساب…")
                badgeTv.setTextColor(C.SUB)
                return
            }
            when {
                exp == md5Val.lowercase() -> {
                    badgeTv.text = t("✓ Match (MD5)", "✓ متطابق (MD5)")
                    badgeTv.setTextColor(C.GREEN)
                }
                exp == shaVal.lowercase() -> {
                    badgeTv.text = t("✓ Match (SHA-256)", "✓ متطابق (SHA-256)")
                    badgeTv.setTextColor(C.GREEN)
                }
                else -> {
                    badgeTv.text = t("✕ Mismatch", "✕ غير متطابق")
                    badgeTv.setTextColor(C.RED)
                }
            }
        }

        expectedEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a2: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { updateBadge() }
        })

        fun computeHashes() {
            md5Tv.text = "MD5: " + t("Computing…", "جارٍ الحساب…")
            shaTv.text = "SHA-256: " + t("Computing…", "جارٍ الحساب…")
            Thread {
                try {
                    val md5 = MessageDigest.getInstance("MD5")
                    val sha = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(256 * 1024)
                    f.inputStream().use { inp ->
                        while (!cancelled.get()) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            md5.update(buf, 0, n)
                            sha.update(buf, 0, n)
                        }
                    }
                    if (!cancelled.get()) {
                        val m = md5.digest().joinToString("") { "%02x".format(it) }
                        val s = sha.digest().joinToString("") { "%02x".format(it) }
                        main.post {
                            md5Val = m; shaVal = s
                            md5Tv.text = "MD5: $m"
                            shaTv.text = "SHA-256: $s"
                            updateBadge()
                        }
                    }
                } catch (_: Exception) {
                    main.post { md5Tv.text = "MD5: —"; shaTv.text = "SHA-256: —" }
                }
            }.start()
        }

        if (f.length() <= 100L * 1024 * 1024) {
            computeHashes()
        } else {
            md5Tv.text = "MD5: " + t("Large file (>100 MB)", "ملف كبير (>100 م.ب)")
            shaTv.text = ""
            col.addView(a.button(t("Compute checksums", "حساب البصمات"), false) { computeHashes() })
        }

        // APK Analyzer
        if (f.extension.equals("apk", true)) {
            col.addView(a.label(t("APK Inspector", "فاحص APK"), 14f, C.GREEN, true).apply { setPadding(0, a.dp(10), 0, a.dp(4)) })
            try {
                val pm = a.packageManager
                @Suppress("DEPRECATION")
                val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNING_CERTIFICATES
                @Suppress("DEPRECATION")
                val pkgInfo: PackageInfo? = pm.getPackageArchiveInfo(f.absolutePath, flags)
                if (pkgInfo != null) {
                    val ai = pkgInfo.applicationInfo
                    ai?.sourceDir = f.absolutePath
                    ai?.publicSourceDir = f.absolutePath
                    val appName = ai?.let { pm.getApplicationLabel(it).toString() } ?: f.nameWithoutExtension
                    copyableRow(t("App", "التطبيق"), appName)
                    copyableRow(t("Package", "الحزمة"), pkgInfo.packageName)
                    copyableRow(t("Version", "الإصدار"), "${pkgInfo.versionName ?: "?"} (${pkgInfo.longVersionCode})")
                    if (ai != null) {
                        copyableRow("SDK", "min ${ai.minSdkVersion} · target ${ai.targetSdkVersion}")
                    }
                    val sigs = pkgInfo.signingInfo?.apkContentsSigners
                    val certSha = sigs?.firstOrNull()?.let { sig ->
                        MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                            .joinToString(":") { "%02X".format(it) }
                    } ?: "—"
                    copyableRow(t("Signing SHA-256", "بصمة التوقيع"), certSha)
                    val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
                    col.addView(a.label(t("Permissions (${perms.size})", "الأذونات (${perms.size})"), 13f, C.TEXT, true).apply { setPadding(0, a.dp(6), 0, a.dp(2)) })
                    if (perms.isEmpty()) {
                        col.addView(a.label(t("None", "لا يوجد"), 12f, C.SUB))
                    } else {
                        col.addView(a.label(perms.joinToString("\n") { "• " + it.removePrefix("android.permission.") }, 11f, C.SUB).apply {
                            setTextIsSelectable(true)
                        })
                    }
                } else {
                    col.addView(a.label(t("Could not parse APK", "تعذّر تحليل ملف APK"), 12f, C.RED))
                }
            } catch (_: Exception) {
                col.addView(a.label(t("Could not parse APK", "تعذّر تحليل ملف APK"), 12f, C.RED))
            }
        }

        val dlg = a.dialog()
            .setTitle(f.name)
            .setView(ScrollView(a).apply { addView(col) })
            .setPositiveButton(t("OK", "موافق"), null)
        if (f.extension.equals("apk", true)) {
            dlg.setNeutralButton(t("Install / Open", "تثبيت / فتح")) { _, _ -> Fs.open(a, f) }
        }
        val created = dlg.create()
        created.setOnDismissListener { cancelled.set(true) }
        created.show()
    }
}

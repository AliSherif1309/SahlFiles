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
    private data class ApkMeta(
        val appName: String,
        val pkg: String,
        val ver: String,
        val sdk: String?,
        val certSha: String,
        val perms: List<String>
    )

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
                    a.toast(t("MD5 copied", "تم نسخ MD5"))
                }
            }, lp(LinearLayout.LayoutParams.WRAP_CONTENT).margins(a, r = 8))
            addView(a.button(t("Copy SHA-256", "نسخ SHA-256"), false) {
                if (shaVal.isNotEmpty()) {
                    a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SHA-256", shaVal))
                    a.toast(t("SHA-256 copied", "تم نسخ SHA-256"))
                }
            })
        }
        col.addView(copyRow)

        val expectedEt = SahlUi.sahlInput(
            a,
            hint = t("Paste expected MD5 or SHA-256 to verify…", "الصق MD5 أو SHA-256 المتوقع للتحقق…")
        ).apply { textSize = 13f }
        val badgeBox = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, a.dp(8), 0, a.dp(8))
        }
        col.addView(expectedEt, lp().margins(a, tp = 4))
        col.addView(badgeBox)

        fun updateBadge() {
            badgeBox.removeAllViews()
            val exp = expectedEt.text.toString().trim().lowercase()
            if (exp.isEmpty()) return
            if (md5Val.isEmpty() && shaVal.isEmpty()) {
                badgeBox.addView(SahlUi.statusPill(a, t("Computing hashes…", "جارٍ الحساب…"), C.BG, C.SUB))
                return
            }
            when {
                exp == md5Val.lowercase() -> {
                    badgeBox.addView(SahlUi.statusPill(a, t("Match (MD5)", "متطابق (MD5)"), C.SEL, C.GREEN, R.drawable.ic_sahl_check))
                }
                exp == shaVal.lowercase() -> {
                    badgeBox.addView(SahlUi.statusPill(a, t("Match (SHA-256)", "متطابق (SHA-256)"), C.SEL, C.GREEN, R.drawable.ic_sahl_check))
                }
                else -> {
                    badgeBox.addView(SahlUi.statusPill(a, t("Mismatch", "غير متطابق"), 0x22C0392B, C.RED, R.drawable.ic_sahl_close))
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
            val apkBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            apkBox.addView(a.label(t("Reading APK…", "جارٍ قراءة APK…"), 12f, C.SUB))
            col.addView(apkBox)
            val pm = a.packageManager
            val apkPath = f.absolutePath
            Thread {
                val meta: ApkMeta? = try {
                    @Suppress("DEPRECATION")
                    val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNING_CERTIFICATES
                    @Suppress("DEPRECATION")
                    val pkgInfo: PackageInfo? = pm.getPackageArchiveInfo(apkPath, flags)
                    if (pkgInfo != null) {
                        val ai = pkgInfo.applicationInfo
                        ai?.sourceDir = apkPath
                        ai?.publicSourceDir = apkPath
                        val appName = ai?.let { pm.getApplicationLabel(it).toString() } ?: f.nameWithoutExtension
                        val sdk = ai?.let {
                            t("min ${it.minSdkVersion} · target ${it.targetSdkVersion}",
                              "الأدنى ${it.minSdkVersion} · المستهدف ${it.targetSdkVersion}")
                        }
                        val sigs = pkgInfo.signingInfo?.apkContentsSigners
                        val certSha = sigs?.firstOrNull()?.let { sig ->
                            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                                .joinToString(":") { "%02X".format(it) }
                        } ?: "—"
                        val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
                        ApkMeta(appName, pkgInfo.packageName, "${pkgInfo.versionName ?: "?"} (${pkgInfo.longVersionCode})", sdk, certSha, perms)
                    } else null
                } catch (_: Exception) {
                    null
                }
                if (!cancelled.get()) {
                    main.post {
                        if (cancelled.get() || a.isFinishing) return@post
                        apkBox.removeAllViews()
                        fun addApkRow(title: String, value: String) {
                            apkBox.addView(a.label("$title: $value", 12f, C.TEXT).apply {
                                setPadding(0, a.dp(3), 0, a.dp(3))
                                setTextIsSelectable(true)
                            })
                        }
                        if (meta != null) {
                            addApkRow(t("App", "التطبيق"), meta.appName)
                            addApkRow(t("Package", "الحزمة"), meta.pkg)
                            addApkRow(t("Version", "الإصدار"), meta.ver)
                            meta.sdk?.let { addApkRow(t("SDK", "حزمة SDK"), it) }
                            addApkRow(t("Signing SHA-256", "بصمة التوقيع"), meta.certSha)
                            apkBox.addView(a.label(t("Permissions (${meta.perms.size})", "الأذونات (${meta.perms.size})"), 13f, C.TEXT, true).apply { setPadding(0, a.dp(6), 0, a.dp(2)) })
                            if (meta.perms.isEmpty()) {
                                apkBox.addView(a.label(t("None", "لا يوجد"), 12f, C.SUB))
                            } else {
                                apkBox.addView(a.label(meta.perms.joinToString("\n") { "• " + it.removePrefix("android.permission.") }, 11f, C.SUB).apply {
                                    setTextIsSelectable(true)
                                })
                            }
                        } else {
                            apkBox.addView(a.label(t("Could not parse APK", "تعذّر تحليل ملف APK"), 12f, C.RED))
                        }
                    }
                }
            }.start()
        }

        val isApk = f.extension.equals("apk", true)
        val dlg = SahlUi.sahlBottomSheet(
            a = a,
            title = f.name,
            content = col,
            positiveText = t("OK", "موافق"),
            neutralText = if (isApk) t("Install / Open", "تثبيت / فتح") else null,
            onNeutral = if (isApk) { _ -> Fs.open(a, f) } else null
        )
        dlg.setOnDismissListener { cancelled.set(true) }
    }
}

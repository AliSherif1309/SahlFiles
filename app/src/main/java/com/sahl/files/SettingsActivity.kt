package com.sahl.files

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/**
 * Dedicated Settings screen for Sahl Files:
 *  - Setup & Permissions health check
 *  - Browsing preferences (synced with MainActivity's "app" SharedPreferences)
 *  - SAF JSON Backup & Restore (excluding vault_prefs and volatile keys)
 *  - Updates & About
 *  - Sahl Suite Strip (SahlUnionApps)
 */
class SettingsActivity : Activity() {
    companion object {
        private const val REQ_EXPORT = 3101
        private const val REQ_IMPORT = 3102
        private const val REQ_NOTIF = 3103
    }

    private val main = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newSingleThreadExecutor()
    private val appPrefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }

    private lateinit var hiddenToggle: SahlUi.SahlToggleRow
    private lateinit var sizesToggle: SahlUi.SahlToggleRow
    private lateinit var sortValueTv: TextView
    private lateinit var healthSubTv: TextView
    private lateinit var healthPillHolder: LinearLayout

    private var healthSheet: FilesToolsHub.HealthSheetHandle? = null
    private var notifRequestedOnce = false

    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        main.post {
            if (!isFinishing) {
                refreshHealthSummary()
                healthSheet?.refresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        SahlCore.catchCrashes(this)
        super.onCreate(savedInstanceState)
        C.init(this)
        try {
            Shizuku.addRequestPermissionResultListener(shizukuListener)
        } catch (_: Throwable) {
        }
        buildUi()
        syncBrowsingUi()
        refreshHealthSummary()
    }

    override fun onResume() {
        super.onResume()
        syncBrowsingUi()
        refreshHealthSummary()
        healthSheet?.refresh()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        SahlUi.onConfigurationChanged(this)
    }

    override fun onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuListener)
        } catch (_: Throwable) {
        }
        ioPool.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ layout

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.BG)
        }

        val bar = topBarRes(t("Settings", "الإعدادات"), back = true)
        root.addView(bar, lp())

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(24))
        }

        // 1. Setup & Permissions
        content.addView(sectionHeader(t("Diagnostics", "التشخيص"), C.GREEN))
        content.addView(buildSetupCard(), lp().margins(this, b = 14))

        // 2. Browsing Preferences
        content.addView(sectionHeader(t("Browsing Preferences", "تفضيلات التصفح"), C.GREEN))
        content.addView(buildBrowsingCard(), lp().margins(this, b = 14))

        // 3. Backup & Restore
        content.addView(sectionHeader(t("Backup & Restore", "النسخ الاحتياطي والاستعادة"), C.GOLD))
        content.addView(buildBackupCard(), lp().margins(this, b = 14))

        // 4. Updates & About
        content.addView(sectionHeader(t("Updates & About", "التحديثات وحول التطبيق"), C.GREEN))
        content.addView(buildAboutCard(), lp().margins(this, b = 14))

        // 5. Sahl Suite Strip
        content.addView(sectionHeader(getString(R.string.union_title), C.GOLD))
        content.addView(buildSuiteCard(), lp().margins(this, b = 12))

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            clipToPadding = false
            addView(content, MATCH_PARENT, WRAP_CONTENT)
        }
        root.addView(scroll, lp(MATCH_PARENT, 0, 1f))

        // Explicit edge-to-edge insets: statusBars + displayCutout at top/sides, navigationBars at bottom
        val barBaseL = bar.paddingLeft
        val barBaseT = bar.paddingTop
        val barBaseR = bar.paddingRight
        val barBaseB = bar.paddingBottom
        val contentBaseL = content.paddingLeft
        val contentBaseT = content.paddingTop
        val contentBaseR = content.paddingRight
        val contentBaseB = content.paddingBottom

        root.setOnApplyWindowInsetsListener { _, insets ->
            val topCutout = insets.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
            val nav = insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout())
            bar.setPadding(
                barBaseL + topCutout.left,
                barBaseT + topCutout.top,
                barBaseR + topCutout.right,
                barBaseB
            )
            content.setPadding(
                contentBaseL + nav.left,
                contentBaseT,
                contentBaseR + nav.right,
                contentBaseB + nav.bottom
            )
            insets
        }

        setContentView(root)
        root.requestApplyInsets()
    }

    private fun sectionHeader(title: String, color: Int): TextView =
        label(title, 13f, color, bold = true).apply {
            setPaddingRelative(dp(6), dp(2), dp(6), dp(6))
        }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(C.LINE)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        }
    }

    private fun buildSetupCard(): LinearLayout {
        val card = cardBox()
        healthSubTv = label("", 12f, C.SUB).apply {
            setPadding(0, dp(2), 0, 0)
        }
        healthPillHolder = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ripple(round(Color.TRANSPARENT, 12))
            setPaddingRelative(dp(2), dp(6), dp(2), dp(6))
            isClickable = true

            addView(
                SahlUi.iconView(this@SettingsActivity, R.drawable.ic_sahl_check, 22, C.GREEN),
                LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) }
            )
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(t("Setup & Permissions", "الإعداد والأذونات"), 15f, C.TEXT, true))
                addView(healthSubTv)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
            addView(healthPillHolder, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

            setOnClickListener {
                healthSheet = FilesToolsHub.showHealthSheet(this@SettingsActivity) {
                    requestNotificationPermission()
                }
            }
        }
        card.addView(row, lp())
        return card
    }

    private fun buildBrowsingCard(): LinearLayout {
        val card = cardBox()

        hiddenToggle = SahlUi.SahlToggleRow(
            c = this,
            title = t("Show hidden files", "إظهار الملفات المخفية"),
            initial = appPrefs.getBoolean("hidden", false),
            subtitle = t("Display dotfiles and hidden system folders", "عرض الملفات والمجلدات التي تبدأ بنقطة")
        ) { on ->
            appPrefs.edit().putBoolean("hidden", on).apply()
        }
        card.addView(hiddenToggle, lp())
        card.addView(divider())

        sizesToggle = SahlUi.SahlToggleRow(
            c = this,
            title = t("Show folder sizes", "إظهار أحجام المجلدات"),
            initial = appPrefs.getBoolean("sizes", false),
            subtitle = t("Calculate folder sizes in the background", "حساب أحجام المجلدات في الخلفية")
        ) { on ->
            appPrefs.edit().putBoolean("sizes", on).apply()
        }
        card.addView(sizesToggle, lp())
        card.addView(divider())

        sortValueTv = label("", 12f, C.GREEN, true).apply {
            setPadding(0, dp(2), 0, 0)
        }
        val sortRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ripple(round(Color.TRANSPARENT, 12))
            setPaddingRelative(0, dp(10), 0, dp(6))
            isClickable = true

            addView(
                SahlUi.iconView(this@SettingsActivity, R.drawable.ic_sahl_rules, 22, C.GREEN),
                LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) }
            )
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(t("Default sort", "الترتيب الافتراضي"), 15f, C.TEXT))
                addView(sortValueTv)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(
                SahlUi.iconView(
                    this@SettingsActivity,
                    if (isAr) R.drawable.ic_sahl_chevron_start else R.drawable.ic_sahl_chevron_end,
                    20,
                    C.SUB
                ),
                LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) }
            )
            setOnClickListener { openSortPicker() }
        }
        card.addView(sortRow, lp())
        return card
    }

    private fun buildBackupCard(): LinearLayout {
        val card = cardBox()

        card.addView(
            settingsRow(
                iconRes = R.drawable.ic_sahl_upload,
                iconTint = C.GREEN,
                title = t("Export settings (JSON)", "تصدير الإعدادات (JSON)"),
                subtitle = t("Save browsing prefs, favourites, and cleaner rules", "حفظ تفضيلات التصفح والمفضلة وقواعد التنظيف")
            ) { launchExport() },
            lp()
        )
        card.addView(divider())

        card.addView(
            settingsRow(
                iconRes = R.drawable.ic_sahl_import,
                iconTint = C.GOLD,
                title = t("Import settings (JSON)", "استيراد الإعدادات (JSON)"),
                subtitle = t("Restore settings from a previously exported backup", "استعادة الإعدادات من نسخة احتياطية سابقة")
            ) { launchImport() },
            lp()
        )
        card.addView(divider())

        val note = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = round(C.SEL, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(
                SahlUi.iconView(this@SettingsActivity, R.drawable.ic_sahl_vault, 18, C.GOLD),
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
            )
            addView(
                label(
                    t(
                        "Private Vault files and PIN are excluded. Use encrypted .sahlvault backup inside Vault.",
                        "تُستثنى ملفات الخزنة الخاصة ورمز PIN. استخدم النسخ الاحتياطي المشفّر .sahlvault من داخل الخزنة."
                    ),
                    12f,
                    C.SUB
                ),
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            )
        }
        card.addView(note, lp().margins(this, tp = 6))
        return card
    }

    private fun buildAboutCard(): LinearLayout {
        val card = cardBox()

        card.addView(
            settingsRow(
                iconRes = R.drawable.ic_sahl_refresh,
                iconTint = C.GREEN,
                title = Updater.checkText(this),
                subtitle = t("Check GitHub Releases for a newer version", "البحث في إصدارات GitHub عن نسخة أحدث")
            ) { UpdatePrompt.checkNow(this) },
            lp()
        )
        card.addView(divider())

        card.addView(
            settingsRow(
                iconRes = R.drawable.ic_sahl_info,
                iconTint = C.SUB,
                title = t("App version", "إصدار التطبيق"),
                subtitle = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                showChevron = false
            ) {},
            lp()
        )
        card.addView(divider())

        card.addView(
            settingsRow(
                iconRes = R.drawable.ic_sahl_doc,
                iconTint = C.GOLD,
                title = t("Open-source credits", "تراخيص المصادر المفتوحة"),
                subtitle = t("Libraries and tools powering Sahl Files", "المكتبات والأدوات المستخدمة في سهل للملفات")
            ) { showCreditsDialog() },
            lp()
        )
        return card
    }

    private fun buildSuiteCard(): LinearLayout {
        val card = cardBox()
        card.addView(
            label(
                getString(R.string.union_description),
                12f,
                C.SUB
            ).apply { setPadding(0, 0, 0, dp(4)) }
        )
        card.addView(SahlUnionApps.strip(this, C.TEXT), lp())
        return card
    }

    private fun settingsRow(
        iconRes: Int,
        iconTint: Int,
        title: String,
        subtitle: String,
        showChevron: Boolean = true,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = if (showChevron) ripple(round(Color.TRANSPARENT, 12)) else null
        setPaddingRelative(0, dp(8), 0, dp(8))
        isClickable = showChevron

        addView(
            SahlUi.iconView(this@SettingsActivity, iconRes, 22, iconTint),
            LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) }
        )
        addView(LinearLayout(this@SettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 15f, C.TEXT))
            addView(label(subtitle, 12f, C.SUB).apply { setPadding(0, dp(2), 0, 0) })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (showChevron) {
            addView(
                SahlUi.iconView(
                    this@SettingsActivity,
                    if (isAr) R.drawable.ic_sahl_chevron_start else R.drawable.ic_sahl_chevron_end,
                    20,
                    C.SUB
                ),
                LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) }
            )
            setOnClickListener { onClick() }
        }
    }

    // ------------------------------------------------------------------ state sync

    private fun sortLabels(): Array<String> = arrayOf(
        t("Name", "الاسم"),
        t("Newest", "الأحدث"),
        t("Largest", "الأكبر"),
        t("Type", "النوع")
    )

    private fun syncBrowsingUi() {
        if (!::hiddenToggle.isInitialized) return
        hiddenToggle.isChecked = appPrefs.getBoolean("hidden", false)
        sizesToggle.isChecked = appPrefs.getBoolean("sizes", false)
        val sorts = sortLabels()
        val idx = appPrefs.getInt("sort", 0).coerceIn(0, sorts.lastIndex)
        sortValueTv.text = sorts[idx]
    }

    private fun openSortPicker() {
        val sorts = sortLabels()
        val current = appPrefs.getInt("sort", 0).coerceIn(0, sorts.lastIndex)
        SahlUi.sahlChoiceSheet(this, t("Default sort", "الترتيب الافتراضي"), sorts, current) { picked ->
            appPrefs.edit().putInt("sort", picked).apply()
            syncBrowsingUi()
        }
    }

    private fun refreshHealthSummary() {
        if (!::healthSubTv.isInitialized) return
        val appCtx = applicationContext
        Thread {
            val items = FilesHealth.evaluate(FilesHealth.capture(appCtx))
            val (ready, total) = FilesHealth.summaryCounts(items)
            val needsSetup = items.any { it.state == FilesHealth.ReadinessState.SETUP }
            runOnUiThread {
                if (isFinishing || !::healthSubTv.isInitialized) return@runOnUiThread
                healthSubTv.text = t("$ready of $total permissions ready", "$ready من $total أذونات جاهزة")
                healthPillHolder.removeAllViews()
                val pill = if (needsSetup) {
                    SahlUi.statusPill(this, t("Setup", "إعداد"), 0x26D4AF37, if (C.night) C.GOLD_LIGHT else 0xFFB08415.toInt())
                } else {
                    SahlUi.statusPill(this, t("Ready", "جاهز"), C.SEL, C.GREEN)
                }
                healthPillHolder.addView(pill, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
        }.start()
    }

    private fun showCreditsDialog() {
        val msg = t(
            "Sahl Files is built with pure Android platform Views and the following open-source libraries:\n\n" +
                "• AndroidX Core & SwipeRefreshLayout (Apache 2.0)\n" +
                "• Shizuku API (Apache 2.0)\n" +
                "• zip4j (Apache 2.0)\n" +
                "• Apache Commons Compress (Apache 2.0)\n" +
                "• XZ for Java (Public Domain)\n" +
                "• junrar (UnRAR license)\n" +
                "• ZXing Core (Apache 2.0)",
            "تطبيق سهل للملفات مبني بواجهات أندرويد الأصلية مع المكتبات مفتوحة المصدر التالية:\n\n" +
                "• AndroidX Core & SwipeRefreshLayout (Apache 2.0)\n" +
                "• Shizuku API (Apache 2.0)\n" +
                "• zip4j (Apache 2.0)\n" +
                "• Apache Commons Compress (Apache 2.0)\n" +
                "• XZ for Java (Public Domain)\n" +
                "• junrar (رخصة UnRAR)\n" +
                "• ZXing Core (Apache 2.0)"
        )
        SahlUi.sahlDialog(
            a = this,
            title = t("Open-source credits", "تراخيص المصادر المفتوحة"),
            message = msg,
            positiveText = t("OK", "موافق")
        )
    }

    // ------------------------------------------------------------------ notifications permission

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) {
            refreshHealthSummary()
            healthSheet?.refresh()
            return
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            refreshHealthSummary()
            healthSheet?.refresh()
            return
        }
        if (notifRequestedOnce && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            FilesToolsHub.openNotificationSettings(this)
        } else {
            notifRequestedOnce = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (!granted && Build.VERSION.SDK_INT >= 33 && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                FilesToolsHub.openNotificationSettings(this)
            }
            refreshHealthSummary()
            healthSheet?.refresh()
        }
    }

    // ------------------------------------------------------------------ SAF backup & restore

    private fun launchExport() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, FilesBackup.DEFAULT_FILENAME)
        }
        try {
            startActivityForResult(intent, REQ_EXPORT)
        } catch (_: Exception) {
            toast(t("No document picker available", "لا يتوفر منتقي ملفات على الجهاز"))
        }
    }

    private fun launchImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "*/*"))
        }
        try {
            startActivityForResult(intent, REQ_IMPORT)
        } catch (_: Exception) {
            toast(t("No document picker available", "لا يتوفر منتقي ملفات على الجهاز"))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT -> performExport(uri)
            REQ_IMPORT -> inspectAndConfirmImport(uri)
        }
    }

    private fun performExport(uri: Uri) {
        ioPool.execute {
            val ok = try {
                val json = FilesBackup.exportFromContext(applicationContext)
                contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: return@execute
                true
            } catch (_: Exception) {
                false
            }
            main.post {
                if (!isFinishing) {
                    toast(
                        if (ok) t("Settings exported", "تم تصدير الإعدادات")
                        else t("Could not export settings", "تعذّر تصدير الإعدادات")
                    )
                }
            }
        }
    }

    private fun inspectAndConfirmImport(uri: Uri) {
        ioPool.execute {
            val raw = try {
                contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            } catch (_: Exception) {
                null
            }
            if (raw == null) {
                main.post {
                    if (!isFinishing) toast(t("Could not read backup file", "تعذّرت قراءة ملف النسخة الاحتياطية"))
                }
                return@execute
            }
            val (parsed, error) = FilesBackup.parseAndValidate(raw)
            main.post {
                if (isFinishing) return@post
                if (error != null || parsed == null) {
                    toast(
                        t(
                            "Invalid backup file — existing settings unchanged",
                            "ملف نسخ احتياطي غير صالح — لم تتغير الإعدادات الحالية"
                        )
                    )
                    return@post
                }
                SahlUi.sahlDialog(
                    a = this,
                    title = t("Restore settings?", "استعادة الإعدادات؟"),
                    message = t(
                        "Restore ${parsed.entryCount} settings from this backup? Vault files and PIN are never modified.",
                        "هل تريد استعادة ${parsed.entryCount} إعداد من هذه النسخة؟ لن تتأثر ملفات الخزنة أو رمز PIN."
                    ),
                    positiveText = t("Restore", "استعادة"),
                    onPositive = { applyImport(raw) },
                    negativeText = t("Cancel", "إلغاء")
                )
            }
        }
    }

    private fun applyImport(rawJson: String) {
        ioPool.execute {
            val res = FilesBackup.importIntoContext(applicationContext, rawJson)
            main.post {
                if (isFinishing) return@post
                when (res) {
                    is FilesBackup.RestoreResult.Success -> {
                        syncBrowsingUi()
                        refreshHealthSummary()
                        toast(
                            t(
                                "Restored ${res.restoredCount} settings",
                                "تمت استعادة ${res.restoredCount} إعداد"
                            )
                        )
                    }
                    is FilesBackup.RestoreResult.Error -> {
                        toast(
                            t(
                                "Could not restore backup — existing settings unchanged",
                                "تعذّرت الاستعادة — لم تتغير الإعدادات الحالية"
                            )
                        )
                    }
                }
            }
        }
    }
}

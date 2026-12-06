package com.sahl.files

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON backup & restore for Sahl Files user preferences, favourites, and cleaner rules.
 * Strictly excludes vault_prefs (PIN, lockout, biometric), sahl_updates, and volatile keys.
 */
object FilesBackup {
    const val APP_ID = "com.sahl.files"
    const val SCHEMA_VERSION = 1
    const val DEFAULT_FILENAME = "sahl-files-backup.json"

    val ALLOWED_BUCKETS: Set<String> = setOf("app", "cleaner", "share")
    val BLOCKED_BUCKETS: Set<String> = setOf("vault_prefs", "sahl_updates")

    private val EXCLUDED_EXACT_KEYS: Set<String> = setOf(
        "recent",
        "fp",
        "history",
        "lastUpdateCheck",
        "notifiedCode",
        "wrong_count",
        "lockout_until",
        "auto_lock_ms",
        "pin_hash",
        "pin_salt",
        "salt",
        "biometric",
        "biometric_enabled",
        "master_key",
        "cached_count",
        "session_state"
    )

    private val EXCLUDED_KEY_FRAGMENTS: List<String> = listOf(
        "pin_hash",
        "pin_salt",
        "salt",
        "password",
        "secret",
        "lockout",
        "wrong_count",
        "biometric",
        "master_key",
        "lastupdatecheck",
        "notifiedcode",
        "timestamp",
        "cached_",
        "session_"
    )

    fun isExcludedKey(key: String): Boolean {
        if (key in EXCLUDED_EXACT_KEYS) return true
        val lower = key.lowercase()
        return EXCLUDED_KEY_FRAGMENTS.any { lower.contains(it) }
    }

    interface PrefStore {
        fun readBucket(bucket: String): Map<String, Any?>
        fun writeBucket(bucket: String, entries: Map<String, Any>)
    }

    data class ParsedBackup(
        val buckets: Map<String, Map<String, Any>>,
        val entryCount: Int
    )

    sealed class RestoreResult {
        data class Success(val restoredCount: Int, val bucketCount: Int) : RestoreResult()
        data class Error(val code: String, val message: String) : RestoreResult()
    }

    fun exportToJson(store: PrefStore, nowMs: Long = System.currentTimeMillis()): String {
        val prefsObj = JSONObject()
        for (bucket in ALLOWED_BUCKETS.sorted()) {
            if (bucket in BLOCKED_BUCKETS) continue
            val raw = store.readBucket(bucket)
            val bucketObj = JSONObject()
            for ((key, value) in raw.entries.sortedBy { it.key }) {
                if (value == null || isExcludedKey(key)) continue
                val encoded = encodeValue(value) ?: continue
                bucketObj.put(key, encoded)
            }
            if (bucketObj.length() > 0) {
                prefsObj.put(bucket, bucketObj)
            }
        }
        return JSONObject()
            .put("appId", APP_ID)
            .put("schemaVersion", SCHEMA_VERSION)
            .put("exportedAt", nowMs)
            .put("prefs", prefsObj)
            .toString(2)
    }

    fun parseAndValidate(jsonText: String): Pair<ParsedBackup?, RestoreResult.Error?> {
        if (jsonText.isBlank()) {
            return null to RestoreResult.Error("empty", "Backup file is empty.")
        }
        val root = try {
            JSONObject(jsonText)
        } catch (_: Exception) {
            return null to RestoreResult.Error("malformed_json", "Backup file is not valid JSON.")
        }

        val appId = root.optString("appId", "")
        if (appId != APP_ID) {
            return null to RestoreResult.Error("wrong_app_id", "Backup belongs to a different app.")
        }

        val rawVersion = root.opt("schemaVersion")
        val version = when (rawVersion) {
            is Int -> rawVersion
            is Long -> if (rawVersion in Int.MIN_VALUE..Int.MAX_VALUE) rawVersion.toInt() else -1
            else -> -1
        }
        if (version != SCHEMA_VERSION) {
            return null to RestoreResult.Error("unsupported_schema", "Unsupported backup schema version.")
        }

        val prefsObj = root.optJSONObject("prefs")
            ?: return null to RestoreResult.Error("empty_payload", "Backup contains no preferences.")

        val bucketKeys = prefsObj.keys()
        if (!bucketKeys.hasNext()) {
            return null to RestoreResult.Error("empty_payload", "Backup contains no preferences.")
        }

        val parsedBuckets = LinkedHashMap<String, Map<String, Any>>()
        var totalEntries = 0

        while (bucketKeys.hasNext()) {
            val bucket = bucketKeys.next()
            if (bucket in BLOCKED_BUCKETS || bucket !in ALLOWED_BUCKETS) {
                return null to RestoreResult.Error("disallowed_bucket", "Backup contains a disallowed preference bucket: $bucket.")
            }
            val bucketObj = prefsObj.optJSONObject(bucket)
                ?: return null to RestoreResult.Error("invalid_bucket", "Invalid bucket structure for $bucket.")

            val entries = LinkedHashMap<String, Any>()
            val entryKeys = bucketObj.keys()
            while (entryKeys.hasNext()) {
                val key = entryKeys.next()
                if (isExcludedKey(key)) {
                    return null to RestoreResult.Error("disallowed_key", "Backup contains a restricted key: $key.")
                }
                val entryObj = bucketObj.optJSONObject(key)
                    ?: return null to RestoreResult.Error("invalid_entry", "Invalid entry for key $key.")
                val decoded = decodeValue(entryObj)
                    ?: return null to RestoreResult.Error("invalid_value", "Invalid typed value for key $key.")
                entries[key] = decoded
                totalEntries++
            }
            if (entries.isNotEmpty()) {
                parsedBuckets[bucket] = entries
            }
        }

        if (totalEntries == 0) {
            return null to RestoreResult.Error("empty_payload", "Backup contains no restorable settings.")
        }

        return ParsedBackup(parsedBuckets, totalEntries) to null
    }

    fun importFromJson(store: PrefStore, jsonText: String): RestoreResult {
        val (parsed, error) = parseAndValidate(jsonText)
        if (error != null || parsed == null) {
            return error ?: RestoreResult.Error("invalid", "Invalid backup.")
        }
        for ((bucket, entries) in parsed.buckets) {
            store.writeBucket(bucket, entries)
        }
        return RestoreResult.Success(parsed.entryCount, parsed.buckets.size)
    }

    fun androidStore(ctx: Context): PrefStore = object : PrefStore {
        override fun readBucket(bucket: String): Map<String, Any?> {
            if (bucket !in ALLOWED_BUCKETS || bucket in BLOCKED_BUCKETS) return emptyMap()
            return ctx.getSharedPreferences(bucket, Context.MODE_PRIVATE).all
        }

        override fun writeBucket(bucket: String, entries: Map<String, Any>) {
            if (bucket !in ALLOWED_BUCKETS || bucket in BLOCKED_BUCKETS) return
            val ed = ctx.getSharedPreferences(bucket, Context.MODE_PRIVATE).edit()
            for ((k, v) in entries) {
                if (isExcludedKey(k)) continue
                when (v) {
                    is Boolean -> ed.putBoolean(k, v)
                    is Int -> ed.putInt(k, v)
                    is Long -> ed.putLong(k, v)
                    is Float -> ed.putFloat(k, v)
                    is String -> ed.putString(k, v)
                    is Set<*> -> {
                        val strSet = LinkedHashSet<String>()
                        for (item in v) {
                            if (item is String) strSet.add(item)
                        }
                        ed.putStringSet(k, strSet)
                    }
                }
            }
            ed.commit()
        }
    }

    fun exportFromContext(ctx: Context): String = exportToJson(androidStore(ctx))

    fun importIntoContext(ctx: Context, jsonText: String): RestoreResult {
        val result = importFromJson(androidStore(ctx), jsonText)
        if (result is RestoreResult.Success) {
            try {
                AutoClean.schedule(ctx, AutoClean.every(ctx), AutoClean.caches(ctx))
            } catch (_: Exception) {
            }
        }
        return result
    }

    private fun encodeValue(value: Any): JSONObject? = when (value) {
        is Boolean -> JSONObject().put("type", "boolean").put("value", value)
        is Int -> JSONObject().put("type", "int").put("value", value)
        is Long -> JSONObject().put("type", "long").put("value", value)
        is Float -> if (value.isFinite()) JSONObject().put("type", "float").put("value", value.toDouble()) else null
        is String -> JSONObject().put("type", "string").put("value", value)
        is Set<*> -> {
            val arr = JSONArray()
            val sorted = value.filterIsInstance<String>().sorted()
            for (s in sorted) arr.put(s)
            JSONObject().put("type", "string_set").put("value", arr)
        }
        else -> null
    }

    private fun decodeValue(obj: JSONObject): Any? {
        val type = obj.optString("type", "")
        if (!obj.has("value") || obj.isNull("value")) return null
        val raw = obj.get("value")
        return when (type) {
            "boolean" -> raw as? Boolean
            "int" -> when (raw) {
                is Int -> raw
                is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else null
                is Number -> {
                    val d = raw.toDouble()
                    if (d.isFinite() && d % 1.0 == 0.0 && d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) d.toInt() else null
                }
                else -> null
            }
            "long" -> when (raw) {
                is Long -> raw
                is Int -> raw.toLong()
                is Number -> {
                    val d = raw.toDouble()
                    if (d.isFinite() && d % 1.0 == 0.0) raw.toLong() else null
                }
                else -> null
            }
            "float" -> if (raw is Number) {
                val f = raw.toFloat()
                if (f.isFinite()) f else null
            } else null
            "string" -> raw as? String
            "string_set" -> {
                val arr = raw as? JSONArray ?: return null
                val out = LinkedHashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val elem = arr.opt(i) as? String ?: return null
                    out.add(elem)
                }
                out
            }
            else -> null
        }
    }
}

/**
 * Pure permission & integration readiness evaluation for Sahl Files.
 */
object FilesHealth {
    const val ID_ALL_FILES = "all_files"
    const val ID_NOTIFICATIONS = "notifications"
    const val ID_INSTALL_APKS = "install_apks"
    const val ID_USAGE_ACCESS = "usage_access"
    const val ID_SHIZUKU = "shizuku"

    enum class ReadinessState {
        READY,
        SETUP,
        OPTIONAL
    }

    data class PermissionSnapshot(
        val sdkInt: Int,
        val allFilesGranted: Boolean,
        val notificationsGranted: Boolean,
        val installPackagesGranted: Boolean,
        val usageStatsGranted: Boolean,
        val shizukuInstalled: Boolean,
        val shizukuRunning: Boolean,
        val shizukuGranted: Boolean
    )

    data class HealthItem(
        val id: String,
        val state: ReadinessState,
        val hasAction: Boolean
    )

    fun evaluate(s: PermissionSnapshot): List<HealthItem> {
        val allFiles = HealthItem(
            id = ID_ALL_FILES,
            state = if (s.allFilesGranted) ReadinessState.READY else ReadinessState.SETUP,
            hasAction = !s.allFilesGranted
        )

        val notifReady = s.sdkInt < 33 || s.notificationsGranted
        val notifications = HealthItem(
            id = ID_NOTIFICATIONS,
            state = if (notifReady) ReadinessState.READY else ReadinessState.OPTIONAL,
            hasAction = !notifReady
        )

        val installApks = HealthItem(
            id = ID_INSTALL_APKS,
            state = if (s.installPackagesGranted) ReadinessState.READY else ReadinessState.OPTIONAL,
            hasAction = !s.installPackagesGranted
        )

        val usageAccess = HealthItem(
            id = ID_USAGE_ACCESS,
            state = if (s.usageStatsGranted) ReadinessState.READY else ReadinessState.OPTIONAL,
            hasAction = !s.usageStatsGranted
        )

        val shizuku = when {
            s.shizukuGranted -> HealthItem(ID_SHIZUKU, ReadinessState.READY, hasAction = false)
            s.shizukuRunning -> HealthItem(ID_SHIZUKU, ReadinessState.SETUP, hasAction = true)
            else -> HealthItem(ID_SHIZUKU, ReadinessState.OPTIONAL, hasAction = s.shizukuInstalled)
        }

        return listOf(allFiles, notifications, installApks, usageAccess, shizuku)
    }

    fun summaryCounts(items: List<HealthItem>): Pair<Int, Int> =
        items.count { it.state == ReadinessState.READY } to items.size

    fun capture(ctx: Context): PermissionSnapshot {
        val sdk = Build.VERSION.SDK_INT
        val allFiles = try {
            Environment.isExternalStorageManager()
        } catch (_: Exception) {
            false
        }
        val notif = if (sdk < 33) {
            true
        } else {
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        }
        val install = try {
            ctx.packageManager.canRequestPackageInstalls()
        } catch (_: Exception) {
            false
        }
        val usage = try {
            Sh.usageAccess(ctx)
        } catch (_: Exception) {
            false
        }
        val shInstalled = try {
            Sh.installed(ctx)
        } catch (_: Exception) {
            false
        }
        val shRunning = try {
            Sh.running()
        } catch (_: Exception) {
            false
        }
        val shGranted = try {
            Sh.granted()
        } catch (_: Exception) {
            false
        }
        return PermissionSnapshot(
            sdkInt = sdk,
            allFilesGranted = allFiles,
            notificationsGranted = notif,
            installPackagesGranted = install,
            usageStatsGranted = usage,
            shizukuInstalled = shInstalled,
            shizukuRunning = shRunning,
            shizukuGranted = shGranted
        )
    }
}

/**
 * UI helpers for the Setup & Permissions Health Check bottom sheet.
 */
object FilesToolsHub {
    private val AMBER_BG = 0x26D4AF37
    private val AMBER_TEXT = 0xFFB08415.toInt()
    private val NEUTRAL_BG = 0x1A5E6B65

    class HealthSheetHandle(
        private val dialog: Dialog,
        private val refresher: () -> Unit
    ) {
        val isShowing: Boolean get() = dialog.isShowing
        fun refresh() {
            if (dialog.isShowing) refresher()
        }
    }

    fun showHealthSheet(
        a: Activity,
        onRequestNotificationPermission: () -> Unit
    ): HealthSheetHandle {
        val container = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, a.dp(4), 0, a.dp(4))
        }

        fun render() {
            container.removeAllViews()
            val snap = FilesHealth.capture(a)
            val items = FilesHealth.evaluate(snap)
            items.forEachIndexed { idx, item ->
                container.addView(buildHealthRow(a, item, snap, onRequestNotificationPermission))
                if (idx < items.lastIndex) {
                    container.addView(
                        View(a).apply { setBackgroundColor(C.LINE) },
                        LinearLayout.LayoutParams(MATCH_PARENT, a.dp(1).coerceAtLeast(1)).apply {
                            topMargin = a.dp(2)
                            bottomMargin = a.dp(2)
                        }
                    )
                }
            }
        }

        render()
        val dlg = SahlUi.sahlBottomSheet(
            a = a,
            title = t("Setup & Permissions", "الإعداد والأذونات"),
            subtitle = t(
                "Checks permissions used by Sahl Files. Updates automatically when you return.",
                "يتحقق من الأذونات التي يستخدمها سهل للملفات، ويتحدّث تلقائيًا عند العودة."
            ),
            content = container,
            positiveText = t("Done", "تم")
        )
        return HealthSheetHandle(dlg, ::render)
    }

    private fun buildHealthRow(
        a: Activity,
        item: FilesHealth.HealthItem,
        snap: FilesHealth.PermissionSnapshot,
        onRequestNotificationPermission: () -> Unit
    ): LinearLayout {
        val (title, subtitle) = when (item.id) {
            FilesHealth.ID_ALL_FILES -> t("All-Files Access", "الوصول إلى جميع الملفات") to
                t("Required to browse, copy, move, and clean device storage.", "مطلوب لتصفح ملفات الجهاز ونسخها ونقلها وتنظيفها.")
            FilesHealth.ID_NOTIFICATIONS -> t("Notifications", "الإشعارات") to
                t("Shows transfer progress, Wi-Fi share alerts, auto-clean, and updates.", "يعرض تقدم النقل وتنبيهات المشاركة والتنظيف التلقائي والتحديثات.")
            FilesHealth.ID_INSTALL_APKS -> t("Install APKs", "تثبيت ملفات APK") to
                t("Lets you install APK packages directly from Sahl Files.", "يتيح تثبيت حزم APK مباشرة من سهل للملفات.")
            FilesHealth.ID_USAGE_ACCESS -> t("App Usage Access", "الوصول لاستخدام التطبيقات") to
                t("Used by Cleaner to measure installed app cache sizes.", "يستخدمه المنظّف لقياس أحجام الذاكرة المؤقتة للتطبيقات.")
            else -> t("Shizuku Bridge", "جسر Shizuku") to when {
                snap.shizukuGranted -> t("Connected for Android/data leftovers and app caches.", "متصل للوصول لبقايا Android/data وذاكرة التطبيقات المؤقتة.")
                snap.shizukuRunning -> t("Shizuku is running — grant permission to enable deep cleaning.", "تطبيق Shizuku يعمل — امنحه الإذن لتفعيل التنظيف العميق.")
                snap.shizukuInstalled -> t("Installed but not running. Optional for Android/data & app caches.", "مثبّت لكنه غير نشط. اختياري لـ Android/data وذاكرة التطبيقات.")
                else -> t("Optional helper for Android/data leftovers & app caches.", "إضافة اختيارية لبقايا Android/data وذاكرة التطبيقات المؤقتة.")
            }
        }

        val (pillText, pillBg, pillColor) = when (item.state) {
            FilesHealth.ReadinessState.READY -> Triple(t("Ready", "جاهز"), C.SEL, C.GREEN)
            FilesHealth.ReadinessState.SETUP -> Triple(t("Setup", "إعداد"), AMBER_BG, if (C.night) C.GOLD_LIGHT else AMBER_TEXT)
            FilesHealth.ReadinessState.OPTIONAL -> Triple(t("Optional", "اختياري"), NEUTRAL_BG, C.SUB)
        }

        val actionLabel = when {
            item.id == FilesHealth.ID_ALL_FILES || item.id == FilesHealth.ID_NOTIFICATIONS -> t("Fix", "إصلاح")
            item.id == FilesHealth.ID_SHIZUKU && snap.shizukuRunning -> t("Fix", "إصلاح")
            else -> t("Setup", "إعداد")
        }

        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(a.dp(4), a.dp(11), a.dp(4), a.dp(11))
        }

        val textCol = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(a.label(title, 15f, C.TEXT, true))
            addView(a.label(subtitle, 12f, C.SUB).apply {
                setPadding(0, a.dp(2), 0, 0)
            })
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginEnd = a.dp(10)
        })

        val rightCol = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        if (item.hasAction) {
            rightCol.addView(
                strictActionPill(a, actionLabel, item.state == FilesHealth.ReadinessState.SETUP) {
                    triggerHealthAction(a, item.id, snap, onRequestNotificationPermission)
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = a.dp(6)
                }
            )
        }

        rightCol.addView(
            strictStatusPill(a, pillText, pillBg, pillColor),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        )

        row.addView(rightCol, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        return row
    }

    private fun strictStatusPill(c: Context, text: String, bgColor: Int, textColor: Int): TextView = TextView(c).apply {
        this.text = text
        textSize = 12f
        setTextColor(textColor)
        isSingleLine = true
        maxLines = 1
        ellipsize = null
        SahlUi.applyFont(this, true)
        background = c.round(bgColor, 16)
        setPaddingRelative(c.dp(10), c.dp(5), c.dp(10), c.dp(5))
    }

    private fun strictActionPill(c: Context, text: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(c).apply {
        this.text = text
        textSize = 12f
        setTextColor(if (primary) Color.WHITE else C.GREEN)
        isSingleLine = true
        maxLines = 1
        ellipsize = null
        SahlUi.applyFont(this, true)
        background = c.ripple(if (primary) c.round(C.GREEN, 16) else c.round(Color.TRANSPARENT, 16, C.GREEN))
        setPaddingRelative(c.dp(11), c.dp(5), c.dp(11), c.dp(5))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun triggerHealthAction(
        a: Activity,
        id: String,
        snap: FilesHealth.PermissionSnapshot,
        onRequestNotificationPermission: () -> Unit
    ) {
        when (id) {
            FilesHealth.ID_ALL_FILES -> openAllFilesSettings(a)
            FilesHealth.ID_NOTIFICATIONS -> onRequestNotificationPermission()
            FilesHealth.ID_INSTALL_APKS -> openInstallApkSettings(a)
            FilesHealth.ID_USAGE_ACCESS -> openUsageAccessSettings(a)
            FilesHealth.ID_SHIZUKU -> {
                if (snap.shizukuRunning && !snap.shizukuGranted) {
                    Sh.request()
                } else if (snap.shizukuInstalled) {
                    try {
                        a.packageManager.getLaunchIntentForPackage(Sh.PKG)?.let { a.startActivity(it) }
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    fun openAllFilesSettings(a: Activity) {
        try {
            a.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${a.packageName}")))
        } catch (_: Exception) {
            try {
                a.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Exception) {
                openAppDetails(a)
            }
        }
    }

    fun openNotificationSettings(a: Activity) {
        try {
            a.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, a.packageName)
            )
        } catch (_: Exception) {
            openAppDetails(a)
        }
    }

    private fun openInstallApkSettings(a: Activity) {
        try {
            a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}")))
        } catch (_: Exception) {
            openAppDetails(a)
        }
    }

    private fun openUsageAccessSettings(a: Activity) {
        try {
            a.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:${a.packageName}")))
        } catch (_: Exception) {
            try {
                a.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Exception) {
                openAppDetails(a)
            }
        }
    }

    private fun openAppDetails(a: Activity) {
        try {
            a.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}")))
        } catch (_: Exception) {
        }
    }
}

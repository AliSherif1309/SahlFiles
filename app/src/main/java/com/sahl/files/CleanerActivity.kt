package com.sahl.files

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/**
 * Cleaner (Pro): app caches (Shizuku), leftovers of uninstalled apps, junk files, your own rules,
 * duplicates, large files, installers, old downloads, empty folders, exclusions and scheduled auto-clean.
 * Safe by default: personal files go to the Recycle bin.
 */
class CleanerActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())

    private class Row(val header: Int = 0, val found: CleanEngine.Found? = null)
    private var found: List<CleanEngine.Found> = emptyList()
    private var rows: List<Row> = emptyList()
    private lateinit var summary: TextView
    private lateinit var cacheCard: LinearLayout
    private lateinit var list: ListView
    private lateinit var cleanBtn: TextView
    private val adapter = Adapter()
    @Volatile private var stop = false
    private var scanning = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        C.init(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(topBar(t("Cleaner", "التنظيف"), true,
            R.drawable.ic_sahl_rules to { rulesList() },
            R.drawable.ic_sahl_block to { exclusionsList() },
            R.drawable.ic_sahl_schedule to { scheduleDialog() }))

        val head = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(14), 0) }
        cacheCard = cardBox()
        head.addView(cacheCard, lp().margins(this, b = 8))
        summary = label(t("Find what takes space on your phone.", "اعرف ما الذي يشغل مساحة هاتفك."), 13f, C.SUB).apply { setPadding(dp(4), dp(4), dp(4), dp(4)) }
        head.addView(summary)

        list = ListView(this).apply {
            divider = null
            addHeaderView(head, null, false)
            adapter = this@CleanerActivity.adapter
            setOnItemClickListener { _, _, p, _ -> rows.getOrNull(p - headerViewsCount)?.let { tap(it) } }
            setOnItemLongClickListener { _, _, p, _ -> rows.getOrNull(p - headerViewsCount)?.found?.let { more(it) }; true }
        }
        root.addView(list, lp(h = 0, weight = 1f))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), dp(8), dp(12), dp(12)) }
        bar.addView(button(t("Scan", "فحص"), false) { scan() }, lp(0, WRAP_CONTENT, 1f).margins(this, r = 8))
        cleanBtn = button(t("Clean", "تنظيف")) { clean() }
        bar.addView(cleanBtn, lp(0, WRAP_CONTENT, 1f))
        root.addView(bar)
        setContentView(root)
        root.applySafeInsets()
        update()
        scan()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        SahlUi.onConfigurationChanged(this)
    }

    override fun onResume() { super.onResume(); drawCacheCard() }
    override fun onDestroy() { stop = true; super.onDestroy() }

    // ---------------------------------------------------------------- app caches card

    private fun drawCacheCard() {
        cacheCard.removeAllViews()
        cacheCard.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(SahlUi.iconView(this@CleanerActivity, R.drawable.ic_sahl_cleaner, 20, C.GREEN),
                LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
            addView(label(t("App caches", "ذاكرة التطبيقات المؤقتة"), 16f, C.TEXT, true))
        })
        val sub = label(t("Checking…", "جارٍ الفحص…"), 13f, C.SUB).apply { setPadding(0, dp(4), 0, dp(8)) }
        cacheCard.addView(sub)
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        cacheCard.addView(btns)
        val usage = Sh.usageAccess(this)
        when {
            !Sh.installed(this) -> { sub.text = t("Clearing other apps' caches needs the Shizuku app (no root).", "مسح ذاكرة التطبيقات الأخرى يحتاج تطبيق Shizuku (بدون روت).") }
            !Sh.running() -> { sub.text = t("Shizuku is installed but not running. Open it and press Start.", "Shizuku مثبّت لكنه لا يعمل. افتحه واضغط تشغيل.")
                btns.addView(button(t("Open Shizuku", "فتح Shizuku"), false) { packageManager.getLaunchIntentForPackage(Sh.PKG)?.let { startActivity(it) } }) }
            !Sh.granted() -> { sub.text = t("Allow Sahl Files in Shizuku to clear caches and find all leftovers.", "اسمح لسهل للملفات في Shizuku لمسح الذاكرة المؤقتة وإيجاد كل البقايا.")
                btns.addView(button(t("Allow", "السماح")) { Sh.request() }) }
            else -> sub.text = t("Ready.", "جاهز.")
        }
        if (!usage) btns.addView(button(t("Show sizes", "إظهار الأحجام"), false) {
            toast(t("Find Sahl Files and allow usage access", "ابحث عن سهل للملفات واسمح بالوصول للاستخدام"))
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }, lp(WRAP_CONTENT).marginsRelative(this, start = 8))
        if (!usage && !Sh.granted()) return
        Thread {
            val apps = if (usage) Sh.appCaches(this) else emptyList()
            val total = apps.sumOf { it.cache }
            main.post {
                if (isFinishing) return@post
                if (usage) sub.text = t("${total.human()} in ${apps.size} apps", "${total.human()} في ${apps.size} تطبيق") +
                    (if (Sh.granted()) "" else "\n" + t("Tap an app to clear it from its settings page, or allow Shizuku to clear all at once.", "اضغط تطبيقًا لمسحه من صفحة إعداداته، أو اسمح لـ Shizuku لمسح الكل مرة واحدة."))
                if (Sh.granted()) btns.addView(button(t("Clear all caches", "مسح كل الذاكرة المؤقتة")) {
                    val (d, _) = progress(t("Clearing caches", "مسح الذاكرة المؤقتة"))
                    Thread {
                        val ok = Sh.clearAllCaches()
                        val after = if (ok && usage) Sh.appCaches(this).sumOf { it.cache } else total
                        val delta = (total - after).coerceAtLeast(0L)
                        main.post {
                            d.dismiss()
                            val msg = when {
                                !ok -> t("Android refused — try again", "رفض أندرويد — أعد المحاولة")
                                usage && delta > 0L -> t("Freed ${delta.human()}", "تم تحرير ${delta.human()}")
                                else -> t("Caches trimmed", "تم مسح الذاكرة المؤقتة")
                            }
                            toast(msg)
                            drawCacheCard()
                        }
                    }.start()
                }, 0)
                if (apps.isNotEmpty()) btns.addView(button(t("Per app", "لكل تطبيق"), false) { perApp(apps) }, lp(WRAP_CONTENT).marginsRelative(this, start = 8))
            }
        }.start()
    }

    private fun perApp(apps: List<Sh.AppCache>) {
        val actions = apps.take(60).map { app ->
            SahlUi.SheetAction(
                title = app.label,
                iconRes = R.drawable.ic_sahl_apk,
                subtitle = app.cache.human(),
                tint = C.GREEN
            ) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + app.pkg)))
                toast(t("Storage > Clear cache", "التخزين > مسح الذاكرة المؤقتة"))
            }
        }
        SahlUi.sahlActionSheet(
            a = this,
            title = t("Biggest app caches", "أكبر ذاكرة مؤقتة للتطبيقات"),
            actions = actions,
            negativeText = t("Close", "إغلاق")
        )
    }

    // ---------------------------------------------------------------- results

    private fun tap(r: Row) {
        if (r.found == null) {
            val sec = found.filter { it.section == r.header }
            val on = sec.any { !it.checked }; sec.forEach { it.checked = on }
        } else r.found.checked = !r.found.checked
        adapter.notifyDataSetChanged(); update()
    }

    private fun more(x: CleanEngine.Found) {
        val f = x.file
        SahlUi.sahlActionSheet(
            a = this,
            title = f.name,
            actions = listOf(
                SahlUi.SheetAction(t("Open", "فتح"), R.drawable.ic_sahl_open_in, tint = C.GREEN) {
                    if (f.isDirectory || x.shell) toast(t("This is a folder", "هذا مجلد")) else Fs.open(this, f)
                },
                SahlUi.SheetAction(t("Show in folder", "عرض في المجلد"), R.drawable.ic_sahl_folder) {
                    startActivity(Intent(this, MainActivity::class.java).putExtra("path", f.parent).putExtra("select", f.absolutePath)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                },
                SahlUi.SheetAction(t("Never show this again (exclude)", "عدم إظهاره مجددًا (استثناء)"), R.drawable.ic_sahl_block, tint = C.GOLD) {
                    CleanEngine.exclude(this, x.path); setFound(found.filter { it.path != x.path }); toast(t("Excluded", "تم الاستثناء"))
                }
            ),
            negativeText = t("Cancel", "إلغاء")
        )
    }

    private fun setFound(f: List<CleanEngine.Found>) {
        found = f
        val order = listOf(CleanEngine.LEFTOVER, CleanEngine.JUNK, CleanEngine.RULES, CleanEngine.DUP, CleanEngine.LARGE, CleanEngine.APK, CleanEngine.OLD, CleanEngine.EMPTY)
        val out = ArrayList<Row>()
        for (sec in order) { val items = f.filter { it.section == sec }; if (items.isEmpty()) continue; out.add(Row(header = sec)); items.forEach { out.add(Row(found = it)) } }
        rows = out; adapter.notifyDataSetChanged(); update()
    }

    private fun update() {
        val picked = found.filter { it.checked }
        val size = picked.sumOf { it.size }
        cleanBtn.text = if (picked.isEmpty()) t("Clean", "تنظيف") else t("Clean ${size.human()}", "تنظيف ${size.human()}")
        cleanBtn.alpha = if (picked.isEmpty() || scanning) 0.5f else 1f
    }

    private fun scan() {
        if (scanning) return
        scanning = true; stop = false
        setFound(emptyList())
        summary.text = t("Scanning…", "جارٍ الفحص…")
        Thread {
            val res = try { CleanEngine.scan(this, stop = { stop }) { s -> main.post { summary.text = s } } } catch (e: Throwable) { emptyList() }
            main.post {
                scanning = false
                if (isFinishing) return@post
                setFound(res)
                summary.text = if (res.isEmpty()) t("All clean", "كل شيء نظيف")
                    else t("Tap a title to select its group · hold an item for more", "اضغط العنوان لتحديد المجموعة · اضغط مطولًا على عنصر للمزيد")
            }
        }.start()
    }

    private fun clean() {
        val picked = found.filter { it.checked }
        if (picked.isEmpty() || scanning) return
        SahlUi.sahlDialog(
            a = this,
            title = t("Clean ${picked.size} items?", "تنظيف ${picked.size} عنصر؟"),
            message = t("Selected items move to the Recycle bin for 30 days (app leftovers via Shizuku are removed immediately).", "تنتقل العناصر المحددة إلى المحذوفات لمدة 30 يومًا (بقايا التطبيقات عبر Shizuku تُحذف فورًا)."),
            positiveText = t("Clean", "تنظيف"),
            onPositive = { doClean(picked, false) },
            neutralText = t("Delete forever", "حذف نهائي"),
            onNeutral = {
                confirm(t("Delete forever?", "حذف نهائي؟"), t("This frees the space now and cannot be undone.", "سيُحرّر المساحة الآن ولا يمكن التراجع."), t("Delete", "حذف"), destructive = true) { doClean(picked, true) }
            },
            negativeText = t("Cancel", "إلغاء")
        )
    }

    private fun doClean(picked: List<CleanEngine.Found>, forever: Boolean) {
        val (d, set) = progress(t("Cleaning", "جارٍ التنظيف"))
        Thread {
            val (freed, bad) = CleanEngine.clean(picked, forever) { n, p -> set(n, p) }
            main.post {
                d.dismiss()
                SahlUi.sahlDialog(
                    a = this,
                    title = t("Done · ${freed.human()}", "تم · ${freed.human()}"),
                    message = t("Anything moved to the Recycle bin can be restored for 30 days.", "يمكن استعادة ما نُقل إلى المحذوفات خلال 30 يومًا.") +
                        if (bad > 0) "\n" + t("$bad items could not be removed.", "تعذّر حذف $bad عنصر.") else "",
                    positiveText = t("OK", "موافق")
                )
                scan()
            }
        }.start()
    }

    // ---------------------------------------------------------------- your rules

    private fun rulesList() {
        val rules = CleanEngine.rules(this)
        val actions = if (rules.isEmpty()) {
            listOf(SahlUi.SheetAction(
                title = t("No rules yet", "لا توجد قواعد بعد"),
                subtitle = t("Example: all .log files in Download older than 30 days.", "مثال: كل ملفات ‎.log‎ في التنزيلات الأقدم من 30 يومًا."),
                iconRes = R.drawable.ic_sahl_rules,
                tint = C.SUB
            ) {})
        } else {
            rules.mapIndexed { idx, r ->
                SahlUi.SheetAction(
                    title = r.name,
                    iconRes = if (r.on) R.drawable.ic_sahl_check else R.drawable.ic_sahl_close,
                    tint = if (r.on) C.GREEN else C.SUB,
                    trailingRes = if (r.auto) R.drawable.ic_sahl_schedule else 0,
                    trailingTint = C.GOLD
                ) { editRule(rules, idx) }
            }
        }
        SahlUi.sahlActionSheet(
            a = this,
            title = t("Your cleaning rules", "قواعد التنظيف الخاصة بك"),
            actions = actions,
            positiveText = t("New rule", "قاعدة جديدة"),
            onPositive = { editRule(rules, -1) },
            negativeText = t("Close", "إغلاق")
        )
    }

    private fun editRule(rules: MutableList<CleanEngine.Rule>, index: Int) {
        val r = rules.getOrNull(index) ?: CleanEngine.Rule(t("My rule", "قاعدتي"))
        fun field(hint: String, v: String, num: Boolean = false) =
            SahlUi.sahlInput(this, hint = hint, initial = v, numeric = num)
        val name = field(t("Rule name", "اسم القاعدة"), r.name)
        val nameHas = field(t("File name contains (e.g. screenshot)", "اسم الملف يحتوي (مثل screenshot)"), r.nameHas)
        val exts = field(t("Extensions (e.g. log, tmp, mp4)", "الامتدادات (مثل log, tmp, mp4)"), r.exts)
        val pathHas = field(t("Folder path contains (e.g. Download/Telegram)", "مسار المجلد يحتوي (مثل Download/Telegram)"), r.pathHas)
        val older = field(t("Older than (days, 0 = any)", "أقدم من (أيام، 0 = أي عمر)"), if (r.olderDays > 0) r.olderDays.toString() else "", true)
        val minMb = field(t("Bigger than (MB, 0 = any)", "أكبر من (م.ب، 0 = أي حجم)"), if (r.minMb > 0) r.minMb.toString() else "", true)
        val on = SahlUi.SahlToggleRow(this, t("Rule is on", "القاعدة مفعّلة"), r.on)
        val auto = SahlUi.SahlToggleRow(this, t("Also use in scheduled auto-clean", "استخدمها أيضًا في التنظيف التلقائي"), r.auto)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(4))
            listOf(name, nameHas, exts, pathHas, older, minMb).forEach { addView(it, lp().margins(this@CleanerActivity, b = 8)) }
            addView(on, lp())
            addView(auto, lp())
            addView(label(t("All filled fields must match. Leave a field empty to ignore it. Matching files go to the Recycle bin when cleaned.",
                "يجب أن تتطابق كل الحقول المملوءة. اترك الحقل فارغًا لتجاهله. الملفات المطابقة تنتقل إلى المحذوفات عند التنظيف."), 12f, C.SUB).apply { setPadding(0, dp(6), 0, 0) })
        }
        SahlUi.sahlBottomSheet(
            a = this,
            title = if (index < 0) t("New rule", "قاعدة جديدة") else t("Edit rule", "تعديل القاعدة"),
            content = box,
            positiveText = t("Save", "حفظ"),
            onPositive = {
                r.name = name.text.toString().ifBlank { t("My rule", "قاعدتي") }; r.nameHas = nameHas.text.toString(); r.exts = exts.text.toString()
                r.pathHas = pathHas.text.toString(); r.olderDays = older.text.toString().toIntOrNull() ?: 0; r.minMb = minMb.text.toString().toIntOrNull() ?: 0
                r.on = on.isChecked; r.auto = auto.isChecked
                if (r.empty()) { toast(t("Fill a name, extension or folder", "املأ الاسم أو الامتداد أو المجلد")); return@sahlBottomSheet }
                if (index < 0) rules.add(r)
                CleanEngine.saveRules(this, rules); toast(t("Saved — scanning again", "تم الحفظ — إعادة الفحص")); scan()
            },
            neutralText = if (index >= 0) t("Delete", "حذف") else null,
            onNeutral = if (index >= 0) { _ -> rules.removeAt(index); CleanEngine.saveRules(this, rules); scan() } else null,
            negativeText = t("Cancel", "إلغاء")
        )
    }

    // ---------------------------------------------------------------- exclusions

    private fun exclusionsList() {
        val ex = CleanEngine.exclusions(this).sorted()
        val actions = if (ex.isEmpty()) {
            listOf(SahlUi.SheetAction(
                title = t("Nothing excluded", "لا يوجد استثناء"),
                subtitle = t("Hold any item in the results to exclude it.", "اضغط مطولًا على أي عنصر في النتائج لاستثنائه."),
                iconRes = R.drawable.ic_sahl_block,
                tint = C.SUB
            ) {})
        } else {
            ex.map { path ->
                SahlUi.SheetAction(
                    title = path.removePrefix(Fs.root.absolutePath).ifEmpty { "/" },
                    iconRes = R.drawable.ic_sahl_folder,
                    tint = C.GREEN
                ) {
                    confirm(t("Remove this exclusion?", "إزالة هذا الاستثناء؟"), path, t("Remove", "إزالة"), destructive = true) {
                        CleanEngine.unexclude(this, path)
                    }
                }
            }
        }
        SahlUi.sahlActionSheet(
            a = this,
            title = t("Never cleaned", "مستثناة من التنظيف"),
            actions = actions,
            positiveText = t("Add folder", "إضافة مجلد"),
            onPositive = {
                ask(t("Folder to protect (e.g. DCIM/Camera)", "مجلد للحماية (مثل DCIM/Camera)")) { p ->
                    val f = File(Fs.root, p.trim().trim('/'))
                    if (!f.exists()) toast(t("Folder not found", "المجلد غير موجود")) else { CleanEngine.exclude(this, f.absolutePath); toast(t("Protected", "تمت الحماية")) }
                }
            },
            negativeText = t("Close", "إغلاق")
        )
    }

    // ---------------------------------------------------------------- schedule

    private fun scheduleDialog() {
        val opts = arrayOf(t("Off", "إيقاف"), t("Every day", "كل يوم"), t("Every week", "كل أسبوع"))
        val cur = when (AutoClean.every(this)) { 1 -> 1; 7 -> 2; else -> 0 }
        var pick = cur
        val caches = SahlUi.SahlToggleRow(
            this,
            t("Also clear app caches (needs Shizuku)", "امسح أيضًا ذاكرة التطبيقات المؤقتة (يحتاج Shizuku)"),
            AutoClean.caches(this)
        )
        val checks = ArrayList<android.widget.ImageView>()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        opts.forEachIndexed { idx, optLabel ->
            val checkIv = SahlUi.iconView(this, R.drawable.ic_sahl_check, 20, C.GREEN).apply {
                visibility = if (idx == pick) View.VISIBLE else View.INVISIBLE
            }
            checks.add(checkIv)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(dp(12), dp(12), dp(12), dp(12))
                background = ripple(round(Color.TRANSPARENT, 12))
                addView(label(optLabel, 15f, C.TEXT), lp(0, WRAP_CONTENT, 1f))
                addView(checkIv)
                setOnClickListener {
                    pick = idx
                    checks.forEachIndexed { i, iv -> iv.visibility = if (i == pick) View.VISIBLE else View.INVISIBLE }
                }
            }
            box.addView(row, lp())
        }
        box.addView(View(this).apply { setBackgroundColor(C.LINE) }, lp(h = dp(1)).margins(this, tp = 6, b = 4))
        box.addView(caches, lp())
        box.addView(label(t("Runs while charging. Cleans junk, leftovers, empty folders and rules enabled for auto-clean. Your own files go to the Recycle bin.",
            "يعمل أثناء الشحن. ينظّف الملفات غير المفيدة والبقايا والمجلدات الفارغة والقواعد المفعّلة للتنظيف التلقائي. ملفاتك تنتقل إلى المحذوفات."), 12f, C.SUB).apply { setPadding(0, dp(4), 0, 0) })

        SahlUi.sahlBottomSheet(
            a = this,
            title = t("Auto clean", "التنظيف التلقائي"),
            content = box,
            positiveText = t("Save", "حفظ"),
            onPositive = {
                AutoClean.schedule(this, when (pick) { 1 -> 1; 2 -> 7; else -> 0 }, caches.isChecked)
                toast(if (pick == 0) t("Auto clean is off", "التنظيف التلقائي متوقف") else t("Auto clean is on", "التنظيف التلقائي مفعّل"))
            },
            negativeText = t("Cancel", "إلغاء")
        )
    }

    // ---------------------------------------------------------------- rows

    private inner class Adapter : BaseAdapter() {
        private var sectionStats: Map<Int, Pair<Int, Long>> = emptyMap()
        override fun notifyDataSetChanged() {
            sectionStats = found.groupBy { it.section }.mapValues { (_, list) -> list.size to list.sumOf { it.size } }
            super.notifyDataSetChanged()
        }
        override fun getCount() = rows.size
        override fun getItem(p: Int) = rows[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(p: Int) = if (rows[p].found == null) 0 else 1

        override fun getView(p: Int, convert: View?, parent: ViewGroup?): View {
            val r = rows[p]
            if (r.found == null) {
                val tv = (convert as? TextView) ?: label("", 15f, C.GREEN, true).apply { setPadding(dp(18), dp(18), dp(18), dp(6)) }
                val (cnt, bytes) = sectionStats[r.header] ?: (0 to 0L)
                tv.text = "${CleanEngine.title(r.header)}  ·  $cnt  ·  ${bytes.human()}"
                return tv
            }
            val row = (convert as? LinearLayout) ?: LinearLayout(this@CleanerActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
                addView(SahlUi.iconView(this@CleanerActivity, R.drawable.ic_sahl_checkbox_off, 22, C.GREEN).apply { tag = "box" },
                    LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) })
                addView(SahlUi.iconView(this@CleanerActivity, R.drawable.ic_sahl_file, 20, C.SUB).apply { tag = "ic" },
                    LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
                addView(LinearLayout(this@CleanerActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label("", 14f).apply { tag = "name"; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
                    addView(label("", 12f, C.SUB).apply { tag = "sub"; maxLines = 1; ellipsize = TextUtils.TruncateAt.START })
                }, lp(0, WRAP_CONTENT, 1f))
                addView(label("", 13f, C.SUB).apply { tag = "size"; setPaddingRelative(dp(8), 0, 0, 0) })
            }
            val x = r.found!!; val f = x.file
            val boxIv = row.findViewWithTag<android.widget.ImageView>("box")
            boxIv.setImageResource(if (x.checked) R.drawable.ic_sahl_checkbox_on else R.drawable.ic_sahl_checkbox_off)
            boxIv.setColorFilter(if (x.checked) C.GREEN else C.SUB)
            val icIv = row.findViewWithTag<android.widget.ImageView>("ic")
            val isDir = x.section == CleanEngine.LEFTOVER || x.section == CleanEngine.EMPTY
            icIv.setImageResource(if (isDir) R.drawable.ic_sahl_folder else Fs.iconRes(f))
            icIv.setColorFilter(if (isDir) C.GREEN else C.SUB)
            row.findViewWithTag<TextView>("name").text = f.name
            row.findViewWithTag<TextView>("sub").text = (if (x.note.isNotEmpty()) x.note + " · " else "") + (f.parent?.removePrefix(Fs.root.absolutePath) ?: "")
            row.findViewWithTag<TextView>("size").text = if (x.size > 0) x.size.human() else ""
            return row
        }
    }
}

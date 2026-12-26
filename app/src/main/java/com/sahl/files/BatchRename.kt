package com.sahl.files

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * Batch Rename Tool: Find & Replace, Sequential Numbering, Date Prefix/Suffix,
 * and Case Normalization with a live Before -> After preview and safe two-pass rename.
 */
object BatchRename {
    private val worker = Executors.newSingleThreadExecutor()

    /** Returns the set of source files whose target name clashes with another target or an existing non-source file. */
    fun findConflicts(pairs: List<Pair<File, String>>, allSources: Collection<File>): Set<File> {
        val counts = pairs.groupingBy { it.second.lowercase() }.eachCount()
        val sourcePaths = allSources.map { it.absolutePath }.toSet()
        val clashes = HashSet<File>()
        for ((f, newName) in pairs) {
            val target = File(f.parentFile, newName)
            if ((counts[newName.lowercase()] ?: 0) > 1 || (target.exists() && target.absolutePath !in sourcePaths)) {
                clashes.add(f)
            }
        }
        return clashes
    }

    /**
     * Executes a safe two-pass rename via temporary hidden names.
     * If any rename fails in pass 1 or pass 2, all prior renames are rolled back cleanly so no `.sahl_ren_*` files remain.
     */
    fun executeTwoPass(
        toRename: List<Pair<File, String>>,
        renameOp: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) }
    ): Boolean {
        if (toRename.isEmpty()) return true
        val token = UUID.randomUUID().toString().take(8)
        fun writeRecovery(items: List<Triple<File, File, File>>) {
            val grouped = items.groupBy { it.first.parentFile }
            grouped.forEach { (parent, rows) ->
                if (parent == null) return@forEach
                val data = JSONArray()
                rows.forEach { (original, temp, final) ->
                    val current = when {
                        temp.exists() -> temp
                        final.exists() && !original.exists() -> final
                        else -> return@forEach
                    }
                    data.put(JSONObject().put("current", current.name).put("original", original.name).put("final", final.name))
                }
                if (data.length() > 0) try { File(parent, ".sahl_rename_recovery_$token.json").writeText(data.toString()) } catch (_: Exception) {}
            }
        }
        // Triple(originalSrc, tempFile, finalDst)
        val pass1 = ArrayList<Triple<File, File, File>>(toRename.size)
        for ((idx, pair) in toRename.withIndex()) {
            val (src, finalName) = pair
            val tmp = File(src.parentFile, ".sahl_ren_${token}_$idx")
            val dst = File(src.parentFile, finalName)
            if (renameOp(src, tmp)) {
                pass1.add(Triple(src, tmp, dst))
            } else {
                // Roll back pass 1 in reverse order
                var rollbackOk = true
                for ((orig, t, _) in pass1.asReversed()) {
                    if (!renameOp(t, orig)) rollbackOk = false
                }
                if (!rollbackOk) writeRecovery(pass1)
                return false
            }
        }
        val pass2Done = ArrayList<Triple<File, File, File>>(pass1.size)
        for (i in pass1.indices) {
            val item = pass1[i]
            val (_, tmp, dst) = item
            val canWrite = !dst.exists() && renameOp(tmp, dst)
            if (canWrite) {
                pass2Done.add(item)
            } else {
                // Roll back completed pass 2 entries to temp, then all to original
                var rollbackOk = true
                for ((_, t, d) in pass2Done.asReversed()) {
                    if (!renameOp(d, t)) rollbackOk = false
                }
                for ((orig, t, _) in pass1.asReversed()) {
                    if (t.exists() && !renameOp(t, orig)) rollbackOk = false
                }
                if (!rollbackOk) writeRecovery(pass1)
                return false
            }
        }
        return true
    }

    fun show(a: Activity, files: List<File>, onDone: () -> Unit) {
        if (files.isEmpty()) return
        val sorted = files.sortedBy { it.name.lowercase() }
        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.dp(4), a.dp(4), a.dp(4), a.dp(4))
        }

        fun field(hint: String, initial: String = "", numeric: Boolean = false) =
            SahlUi.sahlInput(a, hint = hint, initial = initial, numeric = numeric).apply { textSize = 14f }

        var ignoreCase = true
        var useSeq = false
        var padIdx = 2
        var dateIdx = 0
        var caseIdx = 0

        val findEt = field(t("Find text…", "بحث عن نص…"))
        val replEt = field(t("Replace with…", "استبدال بـ…"))
        val seqPrefixEt = field(t("Prefix (e.g. Invoice_)", "بادئة (مثل Invoice_)"))
        val seqStartEt = field(t("Start", "البداية"), "1", numeric = true)

        val padOpts = listOf("1", "01 (2)", "001 (3)", "0001 (4)")
        val dateOpts = listOf(
            t("Date: None", "التاريخ: بدون"),
            t("Date prefix (YYYY-MM-DD_)", "بادئة تاريخ (YYYY-MM-DD_)"),
            t("Date suffix (_YYYY-MM-DD)", "لاحقة تاريخ (_YYYY-MM-DD)")
        )
        val caseOpts = listOf(
            t("Case: Unchanged", "الأحرف: بدون تغيير"),
            t("lowercase", "أحرف صغيرة (lowercase)"),
            t("UPPERCASE", "أحرف كبيرة (UPPERCASE)"),
            t("Title Case", "حرف كبير أول كل كلمة")
        )

        val previewTitle = a.label(t("Preview", "معاينة"), 14f, C.GREEN, true).apply { setPadding(0, a.dp(10), 0, a.dp(4)) }
        val previewBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

        fun computeNames(): List<Pair<File, String>> {
            val find = findEt.text.toString()
            val repl = replEt.text.toString()
            val prefix = seqPrefixEt.text.toString()
            val start = seqStartEt.text.toString().toIntOrNull() ?: 1
            val pad = padIdx + 1

            return sorted.mapIndexed { idx, f ->
                val isDir = f.isDirectory
                val hasExt = !isDir && f.name.contains('.') && !f.name.startsWith('.')
                var base = if (hasExt) f.nameWithoutExtension else f.name
                val ext = if (hasExt) "." + f.extension else ""

                if (useSeq) {
                    val num = (start + idx).toString().padStart(pad, '0')
                    base = "$prefix$num"
                } else if (find.isNotEmpty()) {
                    base = base.replace(find, repl, ignoreCase = ignoreCase)
                }

                if (dateIdx != 0) {
                    val ds = df.format(Date(f.lastModified()))
                    base = if (dateIdx == 1) "${ds}_$base" else "${base}_$ds"
                }

                base = when (caseIdx) {
                    1 -> base.lowercase()
                    2 -> base.uppercase()
                    3 -> base.split(Regex("(?<=\\s)|(?=\\s)|(?<=_)|(?=_)|(?<=-)|(?=-)")).joinToString("") { part ->
                        if (part.isNotEmpty() && part[0].isLetter()) part[0].uppercaseChar() + part.substring(1).lowercase() else part
                    }
                    else -> base
                }

                val cleaned = Fs.cleanName(base + ext)
                f to cleaned
            }
        }

        fun refreshPreview() {
            val pairs = computeNames()
            previewBox.removeAllViews()
            val clashes = findConflicts(pairs, sorted)
            pairs.take(40).forEach { (f, newName) ->
                val clash = f in clashes
                val color = if (clash) C.RED else C.TEXT
                val itemRow = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, a.dp(3), 0, a.dp(3))
                    addView(a.label(f.name, 12f, C.SUB), lp(LinearLayout.LayoutParams.WRAP_CONTENT))
                    addView(SahlUi.iconView(a, R.drawable.ic_sahl_chevron_end, 14, if (clash) C.RED else C.GREEN),
                        LinearLayout.LayoutParams(a.dp(14), a.dp(14)).apply { marginStart = a.dp(4); marginEnd = a.dp(4) })
                    addView(a.label(newName, 12f, color, clash), lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                }
                previewBox.addView(itemRow)
            }
            if (pairs.size > 40) {
                previewBox.addView(a.label("… +${pairs.size - 40}", 12f, C.SUB))
            }
            val conflicts = clashes.size
            previewTitle.text = if (conflicts > 0) t("Preview ($conflicts conflicts)", "معاينة ($conflicts تعارض)") else t("Preview (${pairs.size} items)", "معاينة (${pairs.size} عنصر)")
        }

        fun pickerChip(title: String, value: () -> String, opts: List<String>, selected: () -> Int, onPick: (Int) -> Unit): TextView {
            val tv = a.label(value(), 13f, C.TEXT).apply {
                background = a.ripple(a.round(C.CARD_ELEVATED, 12, C.LINE))
                setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10))
                isClickable = true
            }
            tv.setOnClickListener {
                SahlUi.sahlChoiceSheet(a, title, opts.toTypedArray(), selected()) { idx ->
                    onPick(idx)
                    tv.text = value()
                    refreshPreview()
                }
            }
            return tv
        }

        val padChip = pickerChip(t("Digits", "عدد الخانات"), { padOpts[padIdx] }, padOpts, { padIdx }) { padIdx = it }
        val dateChip = pickerChip(t("Date", "التاريخ"), { dateOpts[dateIdx] }, dateOpts, { dateIdx }) { dateIdx = it }
        val caseChip = pickerChip(t("Letter case", "حالة الأحرف"), { caseOpts[caseIdx] }, caseOpts, { caseIdx }) { caseIdx = it }

        val seqRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(seqPrefixEt, lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f).apply { marginEnd = a.dp(6) })
            addView(seqStartEt, lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f).apply { marginEnd = a.dp(6) })
            addView(padChip, lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            gone(true)
        }

        val ignoreCaseRow = SahlUi.SahlToggleRow(a, t("Ignore case", "تجاهل حالة الأحرف"), true) { on ->
            ignoreCase = on; refreshPreview()
        }
        val seqToggleRow = SahlUi.SahlToggleRow(a, t("Sequential numbering", "ترقيم تسلسلي"), false) { on ->
            useSeq = on
            seqRow.gone(!on)
            findEt.isEnabled = !on
            replEt.isEnabled = !on
            refreshPreview()
        }

        // Quick presets strip (Wave 3)
        val presetRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            fun presetBtn(lbl: String, action: () -> Unit) = a.label(lbl, 12f, C.GREEN, true).apply {
                background = a.ripple(a.round(C.SEL, 14, C.LINE))
                setPadding(a.dp(10), a.dp(6), a.dp(10), a.dp(6))
                isClickable = true
                setOnClickListener { action(); refreshPreview() }
            }
            addView(presetBtn(t("Clean spaces", "تنظيف المسافات")) {
                useSeq = false; seqToggleRow.isChecked = false; seqRow.gone(true)
                findEt.isEnabled = true; replEt.isEnabled = true
                findEt.setText(" "); replEt.setText("_")
            }, lp(LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = a.dp(6) })
            addView(presetBtn(t("Date + 001", "تاريخ + 001")) {
                useSeq = true; seqToggleRow.isChecked = true; seqRow.gone(false)
                findEt.isEnabled = false; replEt.isEnabled = false
                dateIdx = 1; dateChip.text = dateOpts[1]
                padIdx = 2; padChip.text = padOpts[2]
            }, lp(LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        root.addView(presetRow, lp().margins(a, b = 8))
        root.addView(findEt, lp().margins(a, b = 6))
        root.addView(replEt, lp().margins(a, b = 4))
        root.addView(ignoreCaseRow)
        root.addView(seqToggleRow)
        root.addView(seqRow, lp().margins(a, tp = 6))
        root.addView(dateChip, lp().margins(a, tp = 6))
        root.addView(caseChip, lp().margins(a, tp = 6))
        root.addView(previewTitle)
        root.addView(previewBox)

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a2: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { refreshPreview() }
        }
        findEt.addTextChangedListener(watcher)
        replEt.addTextChangedListener(watcher)
        seqPrefixEt.addTextChangedListener(watcher)
        seqStartEt.addTextChangedListener(watcher)

        refreshPreview()

        SahlUi.sahlBottomSheet(
            a = a,
            title = t("Batch Rename (${files.size})", "إعادة تسمية جماعية (${files.size})"),
            content = root,
            positiveText = t("Rename", "تسمية"),
            onPositive = {
                val pairs = computeNames()
                if (findConflicts(pairs, sorted).isNotEmpty()) {
                    a.toast(t("Resolve name conflicts first", "عالج تعارض الأسماء أولًا"))
                    return@sahlBottomSheet
                }
                val toRename = pairs.filter { (f, n) -> f.name != n }
                if (toRename.isEmpty()) { a.toast(t("Nothing changed", "لم يتغير شيء")); return@sahlBottomSheet }
                val appCtx = a.applicationContext
                val main = Handler(Looper.getMainLooper())
                worker.execute {
                    val ok = executeTwoPass(toRename)
                    if (ok) {
                        val affected = toRename.flatMap { (src, newName) -> listOf(src, File(src.parentFile, newName)) }
                        Fs.notifyMediaChanged(appCtx, affected)
                    }
                    main.post {
                        if (!a.isFinishing) {
                            a.toast(if (ok) t("Renamed ${toRename.size} items", "تمت إعادة تسمية ${toRename.size} عنصر")
                                    else t("Some items could not be renamed", "تعذّرت إعادة تسمية بعض العناصر"))
                            onDone()
                        }
                    }
                }
            },
            negativeText = t("Cancel", "إلغاء")
        )
    }
}

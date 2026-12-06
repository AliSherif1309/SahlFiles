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
                for ((orig, t, _) in pass1.asReversed()) {
                    renameOp(t, orig)
                }
                return false
            }
        }
        val pass2Done = ArrayList<Triple<File, File, File>>(pass1.size)
        for (i in pass1.indices) {
            val item = pass1[i]
            val (_, tmp, dst) = item
            if (renameOp(tmp, dst)) {
                pass2Done.add(item)
            } else {
                // Roll back completed pass 2 entries to temp, then all to original
                for ((_, t, d) in pass2Done.asReversed()) {
                    renameOp(d, t)
                }
                for ((orig, t, _) in pass1.asReversed()) {
                    renameOp(t, orig)
                }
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

        val findEt = field(t("Find text…", "بحث عن نص…"))
        val replEt = field(t("Replace with…", "استبدال بـ…"))
        val ignoreCaseCb = CheckBox(a).apply {
            text = t("Ignore case", "تجاهل حالة الأحرف")
            setTextColor(C.TEXT)
            SahlUi.applyFont(this)
            isChecked = true
        }

        val seqCb = CheckBox(a).apply {
            text = t("Sequential numbering", "ترقيم تسلسلي")
            setTextColor(C.TEXT)
            SahlUi.applyFont(this)
        }
        val seqPrefixEt = field(t("Prefix (e.g. Invoice_)", "بادئة (مثل Invoice_)"))
        val seqStartEt = field(t("Start", "البداية"), "1", numeric = true)
        val padOpts = arrayOf("1", "01 (2)", "001 (3)", "0001 (4)")
        val padSp = Spinner(a).apply {
            adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, padOpts)
            setSelection(2)
        }
        val seqRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(seqPrefixEt, lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.5f).margins(a, r = 6))
            addView(seqStartEt, lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f).margins(a, r = 6))
            addView(padSp, lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            gone(true)
        }

        val dateOpts = arrayOf(
            t("Date: None", "التاريخ: بدون"),
            t("Date prefix (YYYY-MM-DD_)", "بادئة تاريخ (YYYY-MM-DD_)"),
            t("Date suffix (_YYYY-MM-DD)", "لاحقة تاريخ (_YYYY-MM-DD)")
        )
        val dateSp = Spinner(a).apply {
            adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, dateOpts)
        }

        val caseOpts = arrayOf(
            t("Case: Unchanged", "الأحرف: بدون تغيير"),
            t("lowercase", "أحرف صغيرة (lowercase)"),
            t("UPPERCASE", "أحرف كبيرة (UPPERCASE)"),
            t("Title Case", "حرف كبير أول كل كلمة")
        )
        val caseSp = Spinner(a).apply {
            adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, caseOpts)
        }

        val previewTitle = a.label(t("Preview", "معاينة"), 14f, C.GREEN, true).apply { setPadding(0, a.dp(10), 0, a.dp(4)) }
        val previewBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

        root.addView(findEt, lp().margins(a, b = 6))
        root.addView(replEt, lp().margins(a, b = 4))
        root.addView(ignoreCaseCb)
        root.addView(seqCb)
        root.addView(seqRow, lp().margins(a, tp = 6))
        root.addView(dateSp, lp().margins(a, tp = 6))
        root.addView(caseSp, lp().margins(a, tp = 6))
        root.addView(previewTitle)
        root.addView(previewBox)

        fun computeNames(): List<Pair<File, String>> {
            val find = findEt.text.toString()
            val repl = replEt.text.toString()
            val ic = ignoreCaseCb.isChecked
            val useSeq = seqCb.isChecked
            val prefix = seqPrefixEt.text.toString()
            val start = seqStartEt.text.toString().toIntOrNull() ?: 1
            val pad = padSp.selectedItemPosition + 1
            val dateMode = dateSp.selectedItemPosition
            val caseMode = caseSp.selectedItemPosition

            return sorted.mapIndexed { idx, f ->
                val isDir = f.isDirectory
                var base = if (isDir) f.name else f.nameWithoutExtension
                val ext = if (isDir || !f.name.contains('.') || f.name.startsWith('.')) "" else "." + f.extension

                if (useSeq) {
                    val num = (start + idx).toString().padStart(pad, '0')
                    base = "$prefix$num"
                } else if (find.isNotEmpty()) {
                    base = base.replace(find, repl, ignoreCase = ic)
                }

                if (dateMode != 0) {
                    val ds = df.format(Date(f.lastModified()))
                    base = if (dateMode == 1) "${ds}_$base" else "${base}_$ds"
                }

                base = when (caseMode) {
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

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a2: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { refreshPreview() }
        }
        findEt.addTextChangedListener(watcher)
        replEt.addTextChangedListener(watcher)
        seqPrefixEt.addTextChangedListener(watcher)
        seqStartEt.addTextChangedListener(watcher)
        ignoreCaseCb.setOnCheckedChangeListener { _, _ -> refreshPreview() }
        seqCb.setOnCheckedChangeListener { _, on ->
            seqRow.gone(!on)
            findEt.isEnabled = !on
            replEt.isEnabled = !on
            refreshPreview()
        }
        val selListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = refreshPreview()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        padSp.onItemSelectedListener = selListener
        dateSp.onItemSelectedListener = selListener
        caseSp.onItemSelectedListener = selListener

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

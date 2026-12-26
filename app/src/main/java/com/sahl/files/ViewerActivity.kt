package com.sahl.files

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.MediaController
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Built-in viewers: pictures (pinch to zoom, next / previous), text and code, web pages (HTML),
 * PDF, video and music. "Open with…" is always one tap away.
 */
class ViewerActivity : Activity() {
    companion object {
        private val text = setOf("txt", "log", "md", "markdown", "json", "xml", "csv", "tsv", "ini", "cfg", "conf", "yml", "yaml", "properties",
            "kt", "kts", "java", "py", "js", "ts", "css", "c", "h", "cpp", "cs", "sh", "bat", "ps1", "sql", "gradle", "srt", "vtt", "nfo", "toml", "env")
        private val html = setOf("html", "htm", "xhtml", "svg", "mht")
        private val image = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
        private val video = setOf("mp4", "mkv", "webm", "3gp", "m4v", "mov")
        private val audio = setOf("mp3", "m4a", "ogg", "wav", "flac", "aac", "opus", "amr")

        const val EXTRA_VAULT_ID = "vault_entry_id"
        const val EXTRA_VAULT_NAME = "vault_entry_name"

        fun kind(f: File): String? = when (f.extension.lowercase()) {
            in text -> "text"; in html -> "html"; in image -> "image"; in video -> "video"; in audio -> "audio"; "pdf" -> "pdf"
            else -> if (f.extension.isEmpty() && f.length() in 1..2_000_000 && looksText(f)) "text" else null
        }

        private fun looksText(f: File): Boolean = try {
            val b = f.inputStream().use { i -> ByteArray(2048).let { it.copyOf(i.read(it).coerceAtLeast(0)) } }
            b.isNotEmpty() && b.none { it.toInt() == 0 }
        } catch (_: Exception) { false }
    }

    private val main = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newSingleThreadExecutor()
    private val showGen = AtomicLong(0)
    private lateinit var file: File
    private lateinit var body: FrameLayout
    private lateinit var title: TextView
    private var siblingsDir: String? = null
    private var siblings: List<File> = emptyList()
    @Volatile private var pdf: PdfRenderer? = null
    @Volatile private var pfd: ParcelFileDescriptor? = null
    @Volatile private var pdfTargetWidth: Int = 0
    private var pdfAdapter: BaseAdapter? = null
    private var wrap = true

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        C.init(this)
        val vaultId = intent.getStringExtra(EXTRA_VAULT_ID)
        val vaultName = intent.getStringExtra(EXTRA_VAULT_NAME)
        if (vaultId != null && vaultName != null) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            title = label(vaultName, 17f, C.TEXT, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE; setPadding(dp(8), 0, dp(8), 0) }
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), dp(8), dp(6), dp(4))
                addView(iconResBtn(R.drawable.ic_sahl_back, C.TEXT) { finish() })
                addView(title, lp(0, WRAP_CONTENT, 1f))
            }
            body = FrameLayout(this)
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(bar); addView(body, lp(h = 0, weight = 1f))
            }
            setContentView(root)
            root.applySafeInsets(includeIme = true)
            showVaultInMemory(vaultId, vaultName)
            return
        }
        file = File(intent.getStringExtra("path") ?: run { finish(); return })
        title = label("", 17f, C.TEXT, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE; setPadding(dp(8), 0, dp(8), 0) }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), dp(8), dp(6), dp(4))
            addView(iconResBtn(R.drawable.ic_sahl_back, C.TEXT) { finish() })
            addView(title, lp(0, WRAP_CONTENT, 1f))
            addView(iconResBtn(R.drawable.ic_sahl_open_in, C.TEXT) { Fs.share(this@ViewerActivity, listOf(file)) })
            addView(TextView(this@ViewerActivity).apply {
                text = t("Open with…", "فتح بواسطة…"); textSize = 13f; setTextColor(C.GREEN)
                SahlUi.applyFont(this, true)
                setPadding(dp(12), dp(8), dp(12), dp(8)); background = ripple(round(Color.TRANSPARENT, 18, C.GREEN))
                setOnClickListener { Fs.open(this@ViewerActivity, file) }
            })
        }
        body = FrameLayout(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar); addView(body, lp(h = 0, weight = 1f))
        }
        setContentView(root)
        root.applySafeInsets(includeIme = true)
        show(file)
    }

    /** Zero-leak Vault viewer: decrypts into RAM only, never writes plaintext to cacheDir. */
    private fun showVaultInMemory(vaultId: String, vaultName: String) {
        body.removeAllViews()
        body.addView(android.widget.ProgressBar(this), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        val ext = vaultName.substringAfterLast('.', "").lowercase()
        val appCtx = applicationContext
        ioPool.execute {
            val bytes = Vault.readBytesInMemory(appCtx, vaultId)
            if (bytes == null) {
                main.post { if (!isFinishing) { toast(t("Could not decrypt file", "تعذّر فك تشفير الملف")); finish() } }
                return@execute
            }
            if (ext in image) {
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                val maxDim = 2048
                var sample = 1
                while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) sample *= 2
                val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
                bytes.fill(0)
                main.post {
                    if (isFinishing) { bmp?.recycle(); return@post }
                    body.removeAllViews()
                    if (bmp == null) { toast(t("Could not decode image", "تعذّر عرض الصورة")); finish(); return@post }
                    body.addView(ImageView(this).apply {
                        setImageBitmap(bmp)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                }
            } else {
                val textStr = String(bytes, 0, minOf(bytes.size, 2 * 1024 * 1024), Charsets.UTF_8)
                bytes.fill(0)
                main.post {
                    if (isFinishing) return@post
                    body.removeAllViews()
                    val sv = ScrollView(this).apply {
                        setPadding(dp(16), dp(12), dp(16), dp(24))
                        addView(TextView(this@ViewerActivity).apply {
                            text = textStr; textSize = 14f; setTextColor(C.TEXT)
                            typeface = android.graphics.Typeface.MONOSPACE
                            setTextIsSelectable(true)
                        })
                    }
                    body.addView(sv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        SahlUi.onConfigurationChanged(this)
        if (pdf != null) {
            val newW = resources.displayMetrics.widthPixels
            if (newW > 0 && newW != pdfTargetWidth) {
                pdfTargetWidth = newW
                pages.evictAll()
                pdfAdapter?.notifyDataSetChanged()
            }
        }
    }

    private fun closePdf() {
        val r = pdf
        val fd = pfd
        pdf = null
        pfd = null
        pdfAdapter = null
        if (r != null) {
            synchronized(r) {
                try { r.close() } catch (_: Exception) {}
                try { fd?.close() } catch (_: Exception) {}
            }
        } else {
            try { fd?.close() } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        showGen.incrementAndGet()
        closePdf()
        pages.evictAll()
        renderPool.shutdownNow()
        ioPool.shutdownNow()
        super.onDestroy()
    }

    private fun show(f: File) {
        val gen = showGen.incrementAndGet()
        file = f; title.text = f.name
        body.removeAllViews()
        closePdf()
        when (kind(f)) {
            "text" -> showText(f)
            "html" -> showWeb(Uri.fromFile(f).toString(), html = true)
            "image" -> showImage(f, gen)
            "video", "audio" -> showMedia(f)
            "pdf" -> showPdf(f, gen)
            else -> { Fs.open(this, f); finish() }
        }
    }

    private fun message(s: String) = body.addView(label(s, 15f, C.SUB).apply { gravity = Gravity.CENTER; setPadding(dp(30), dp(40), dp(30), 0) })

    // ---------------------------------------------------------------- text & code

    private fun showText(f: File) {
        message(t("Opening…", "جارٍ الفتح…"))
        Thread {
            val limit = 2L * 1024 * 1024
            val bytes = f.inputStream().use { i -> i.readNBytesCompat(minOf(f.length(), limit).toInt()) }
            var s = String(bytes, Charsets.UTF_8)
            if (s.count { it == '�' } > 3) s = String(bytes, Charset.forName("windows-1256"))   // older Arabic files
            if (f.extension.equals("json", true)) s = try {
                val tr = s.trim(); if (tr.startsWith("[")) JSONArray(tr).toString(2) else JSONObject(tr).toString(2)
            } catch (_: Exception) { s }
            val raw = String(bytes, Charsets.UTF_8).let { r ->
                if (s == r || !f.extension.equals("json", true)) s else r
            }
            val cut = f.length() > limit
            main.post { if (!isFinishing) { if (intent.getBooleanExtra("edit", false) && !cut) { intent.removeExtra("edit"); editText(raw) } else drawText(s, raw, cut) } }
        }.start()
    }

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = read(b, off, n - off); if (r < 0) break; off += r }
        return if (off == n) b else b.copyOf(off)
    }

    private fun drawText(s: String, raw: String = s, cut: Boolean, mdPreview: Boolean = false) {
        body.removeAllViews()
        val ext = file.extension.lowercase()
        val isMd = ext == "md" || ext == "markdown"
        val code = ext !in setOf("txt", "md", "markdown", "srt", "vtt", "nfo", "")

        if (isMd && mdPreview) {
            val w = web()
            w.loadDataWithBaseURL(null, mdToHtml(s), "text/html", "utf-8", null)
            body.addView(w, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            body.addView(TextView(this).apply {
                text = t("Source", "المصدر"); textSize = 12f; setTextColor(Color.WHITE)
                SahlUi.applyFont(this, true)
                setPadding(dp(14), dp(8), dp(14), dp(8)); background = round(C.GREEN, 18)
                setOnClickListener { drawText(s, raw, cut, false) }
            }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(dp(16), dp(16), dp(16), dp(16)) })
            return
        }

        val tv = TextView(this).apply {
            text = s; textSize = if (code) 13f else 16f; setTextColor(C.TEXT); setTextIsSelectable(true)
            typeface = if (code) Typeface.MONOSPACE else SahlUi.font(this@ViewerActivity)
            setLineSpacing(0f, if (code) 1.1f else 1.35f)
            setPadding(dp(16), dp(12), dp(16), dp(64))
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (cut) addView(label(t("Large file — showing the first 2 MB. Use “Open with…” for the rest.", "ملف كبير — يُعرض أول 2 م.ب فقط. استخدم «فتح بواسطة…» للباقي."), 13f, C.GOLD).apply { setPadding(dp(16), dp(8), dp(16), 0) })
            addView(tv)
        }
        val scroll = ScrollView(this)
        if (wrap) scroll.addView(col) else scroll.addView(HorizontalScrollView(this).apply { addView(col) })

        val searchEt = android.widget.EditText(this).apply {
            hint = t("Find in file…", "بحث في الملف…"); textSize = 14f; setTextColor(C.TEXT); setHintTextColor(C.SUB); isSingleLine = true
            SahlUi.applyFont(this)
        }
        val matchTv = label("", 12f, C.SUB).apply { setPadding(dp(6), 0, dp(6), 0) }
        val hits = ArrayList<Int>()
        var hitIdx = 0
        fun applySearch(jump: Boolean = false) {
            val q = searchEt.text.toString()
            hits.clear()
            if (q.isEmpty()) { tv.text = s; matchTv.text = ""; return }
            var idx = s.indexOf(q, ignoreCase = true)
            while (idx >= 0) {
                hits.add(idx)
                idx = s.indexOf(q, idx + q.length.coerceAtLeast(1), ignoreCase = true)
                if (hits.size >= 500) break
            }
            if (hits.isEmpty()) { tv.text = s; matchTv.text = "0/0"; return }
            hitIdx = ((hitIdx % hits.size) + hits.size) % hits.size
            val sp = android.text.SpannableString(s)
            for ((i, pos) in hits.withIndex()) {
                val color = if (i == hitIdx) 0xFFD4AF37.toInt() else 0x55D4AF37
                sp.setSpan(android.text.style.BackgroundColorSpan(color), pos, pos + q.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            tv.text = sp
            matchTv.text = "${hitIdx + 1}/${hits.size}"
            if (jump) {
                val pos = hits[hitIdx]
                tv.post {
                    val ly = tv.layout ?: return@post
                    val y = ly.getLineTop(ly.getLineForOffset(pos))
                    scroll.smoothScrollTo(0, (y - dp(40)).coerceAtLeast(0))
                }
            }
        }
        searchEt.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(p0: CharSequence?, p1: Int, p2: Int, p3: Int) {}
            override fun onTextChanged(p0: CharSequence?, p1: Int, p2: Int, p3: Int) {}
            override fun afterTextChanged(p0: android.text.Editable?) { hitIdx = 0; applySearch(true) }
        })
        val searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.CARD); setPadding(dp(10), dp(4), dp(10), dp(4))
            addView(searchEt, lp(0, WRAP_CONTENT, 1f))
            addView(matchTv)
            addView(iconResBtn(R.drawable.ic_sahl_chevron_start, C.TEXT) { if (hits.isNotEmpty()) { hitIdx--; applySearch(true) } })
            addView(iconResBtn(R.drawable.ic_sahl_chevron_end, C.TEXT) { if (hits.isNotEmpty()) { hitIdx++; applySearch(true) } })
            addView(iconResBtn(R.drawable.ic_sahl_close, C.TEXT) { searchEt.setText(""); this@apply.gone(true) })
            gone(true)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(searchBar)
            addView(scroll, lp(MATCH_PARENT, 0, 1f))
        }
        body.addView(container, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val fabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        val searchPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8)); background = ripple(round(C.GREEN, 18))
            isClickable = true
            addView(SahlUi.iconView(this@ViewerActivity, R.drawable.ic_sahl_search, 16, Color.WHITE))
            setOnClickListener {
                searchBar.gone(searchBar.visibility == View.VISIBLE)
                if (searchBar.visibility == View.VISIBLE) searchEt.requestFocus()
            }
        }
        fabRow.addView(searchPill, lp(WRAP_CONTENT).margins(this, r = 8))
        if (!cut) {
            val editPill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8)); background = ripple(round(C.GREEN, 18))
                isClickable = true
                addView(SahlUi.iconView(this@ViewerActivity, R.drawable.ic_sahl_edit, 15, Color.WHITE),
                    LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) })
                addView(label(t("Edit", "تعديل"), 13f, Color.WHITE, true))
                setOnClickListener { editText(raw) }
            }
            fabRow.addView(editPill, lp(WRAP_CONTENT).margins(this, r = 8))
        }
        if (isMd) fabRow.addView(TextView(this).apply {
            text = t("Preview", "معاينة"); textSize = 13f; setTextColor(Color.WHITE)
            SahlUi.applyFont(this, true)
            setPadding(dp(14), dp(8), dp(14), dp(8)); background = round(C.GOLD, 18)
            setOnClickListener { drawText(s, raw, cut, true) }
        }, lp(WRAP_CONTENT).margins(this, r = 8))
        if (code) fabRow.addView(TextView(this).apply {
            text = if (wrap) t("No wrap", "بدون التفاف") else t("Wrap", "التفاف"); textSize = 12f; setTextColor(Color.WHITE)
            SahlUi.applyFont(this, true)
            setPadding(dp(14), dp(8), dp(14), dp(8)); background = round(C.GREEN, 18)
            setOnClickListener { wrap = !wrap; drawText(s, raw, cut, false) }
        })
        body.addView(fabRow, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(dp(16), dp(16), dp(16), dp(16)) })
    }

    private fun mdToHtml(md: String): String {
        val bg = if (C.night) "#0F1715" else "#F7F5EE"
        val fg = if (C.night) "#EDEBE3" else "#17221E"
        val card = if (C.night) "#162320" else "#FFFFFF"
        fun esc(x: String) = x.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        fun inline(x: String) = esc(x)
            .replace(Regex("`([^`]+)`"), "<code>$1</code>")
            .replace(Regex("\\*\\*([^*]+)\\*\\*"), "<b>$1</b>")
            .replace(Regex("\\*([^*]+)\\*"), "<i>$1</i>")
        val sb = StringBuilder("<html><head><meta name='viewport' content='width=device-width,initial-scale=1'><style>" +
            "body{background:$bg;color:$fg;font:16px/1.6 system-ui,sans-serif;padding:16px;margin:0}" +
            "code,pre{background:$card;border-radius:6px;padding:2px 6px;font-family:monospace;font-size:14px}" +
            "pre{padding:12px;overflow:auto}h1,h2,h3{color:#0B5D4B;margin:16px 0 6px}blockquote{border-left:3px solid #D4AF37;margin:8px 0;padding-left:12px;opacity:.85}" +
            "</style></head><body>")
        var inCode = false
        for (line in md.lines()) {
            if (line.trimStart().startsWith("```")) {
                sb.append(if (inCode) "</pre>" else "<pre>"); inCode = !inCode; continue
            }
            if (inCode) { sb.append(esc(line)).append("\n"); continue }
            when {
                line.startsWith("### ") -> sb.append("<h3>").append(inline(line.drop(4))).append("</h3>")
                line.startsWith("## ") -> sb.append("<h2>").append(inline(line.drop(3))).append("</h2>")
                line.startsWith("# ") -> sb.append("<h1>").append(inline(line.drop(2))).append("</h1>")
                line.startsWith("> ") -> sb.append("<blockquote>").append(inline(line.drop(2))).append("</blockquote>")
                line.trimStart().startsWith("- ") || line.trimStart().startsWith("* ") ->
                    sb.append("<div>• ").append(inline(line.trimStart().drop(2))).append("</div>")
                line.isBlank() -> sb.append("<br>")
                else -> sb.append("<p>").append(inline(line)).append("</p>")
            }
        }
        if (inCode) sb.append("</pre>")
        return sb.append("</body></html>").toString()
    }

    private fun editText(original: String) {
        body.removeAllViews()
        val isJson = file.extension.equals("json", true)
        val code = file.extension.lowercase() !in setOf("txt", "md", "markdown", "srt", "vtt", "nfo", "")
        val ed = android.widget.EditText(this).apply {
            setText(original); textSize = if (code) 13f else 16f; setTextColor(C.TEXT)
            typeface = if (code) Typeface.MONOSPACE else SahlUi.font(this@ViewerActivity)
            gravity = Gravity.TOP or Gravity.START; background = null
            setPadding(dp(16), dp(12), dp(16), dp(80))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            requestFocus()
        }
        body.addView(ed, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            if (isJson) {
                addView(button(t("Format", "تنسيق"), false) {
                    val tr = ed.text.toString().trim()
                    try {
                        val fmt = if (tr.startsWith("[")) JSONArray(tr).toString(2) else JSONObject(tr).toString(2)
                        ed.setText(fmt)
                    } catch (_: Exception) { toast(t("Invalid JSON", "JSON غير صالح")) }
                }, lp(WRAP_CONTENT).margins(this@ViewerActivity, r = 8))
            }
            addView(button(t("Cancel", "إلغاء"), false) {
                if (ed.text.toString() == original) drawText(original, original, false)
                else confirm(t("Discard changes?", "تجاهل التعديلات؟"), "", t("Discard", "تجاهل"), destructive = true) { drawText(original, original, false) }
            }, lp(WRAP_CONTENT).margins(this@ViewerActivity, r = 8))
            addView(button(t("Save", "حفظ")) {
                val txt = ed.text.toString()
                val target = file
                ioPool.execute {
                    val saved = try {
                        val tmp = File(target.parentFile, "." + target.name + ".saving")
                        tmp.writeText(txt, Charsets.UTF_8)
                        if (!tmp.renameTo(target)) { target.writeText(txt, Charsets.UTF_8); tmp.delete() }
                        true
                    } catch (_: Exception) {
                        false
                    }
                    main.post {
                        if (isFinishing) return@post
                        if (saved) {
                            toast(t("Saved", "تم الحفظ"))
                            drawText(txt, txt, false)
                        } else {
                            toast(t("Could not save here", "تعذّر الحفظ هنا"))
                        }
                    }
                }
            })
        }
        body.addView(bar, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(dp(16), dp(16), dp(16), dp(16)) })
    }

    // ---------------------------------------------------------------- web pages & pictures (WebView gives smooth pinch-zoom)

    private fun web() = WebView(this).apply {
        setBackgroundColor(if (C.night) Color.BLACK else Color.WHITE)
        settings.apply {
            builtInZoomControls = true; displayZoomControls = false
            loadWithOverviewMode = true; useWideViewPort = true
            allowFileAccess = true
            javaScriptEnabled = false        // local pages are shown, not run: safer
        }
    }

    private fun showWeb(url: String, html: Boolean) {
        val w = web()
        body.addView(w, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        w.loadUrl(url)
        if (html) body.addView(TextView(this).apply {
            text = t("Turn on scripts", "تشغيل السكربتات"); textSize = 12f; setTextColor(Color.WHITE)
            SahlUi.applyFont(this, true)
            setPadding(dp(14), dp(8), dp(14), dp(8)); background = round(C.GREEN, 18)
            setOnClickListener {
                confirm(t("Run this page's scripts?", "تشغيل سكربتات الصفحة؟"), t("Only for pages you trust.", "فقط للصفحات التي تثق بها."), t("Run", "تشغيل")) {
                    w.settings.javaScriptEnabled = true; w.reload(); visibility = View.GONE
                }
            }
        }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(dp(16), dp(16), dp(16), dp(16)) })
    }

    private fun escapeAttr(s: String): String = s
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun showImage(f: File, gen: Long) {
        val bg = if (C.night) "#000" else "#111"
        val safeSrc = escapeAttr(Uri.fromFile(f).toString())
        val page = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=8'>" +
            "<style>html,body{margin:0;height:100%;background:$bg;display:flex;align-items:center;justify-content:center}" +
            "img{max-width:100%;max-height:100%;object-fit:contain;image-orientation:from-image}</style></head>" +
            "<body><img src=\"$safeSrc\"></body></html>"
        val w = web().apply { setBackgroundColor(Color.BLACK); settings.useWideViewPort = false }
        body.addView(w, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        w.loadDataWithBaseURL(Uri.fromFile(f.parentFile ?: f).toString() + "/", page, "text/html", "utf-8", null)

        fun attachNav(list: List<File>) {
            val i = list.indexOfFirst { it.absolutePath == f.absolutePath }
            if (list.size > 1 && i >= 0) {
                fun nav(iconRes: Int, to: Int, g: Int) = body.addView(ImageView(this).apply {
                    setImageResource(iconRes)
                    setColorFilter(Color.WHITE)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    val p = dp(12)
                    setPadding(p, p, p, p)
                    background = ripple(round(0x66000000, 30))
                    setOnClickListener { show(list[(to + list.size) % list.size]) }
                }, FrameLayout.LayoutParams(dp(52), dp(52), g or Gravity.CENTER_VERTICAL).apply { setMargins(dp(10), 0, dp(10), 0) })
                nav(R.drawable.ic_sahl_chevron_start, i - 1, Gravity.START)
                nav(R.drawable.ic_sahl_chevron_end, i + 1, Gravity.END)
                body.addView(label("${i + 1} / ${list.size}", 13f, Color.WHITE).apply {
                    setPadding(dp(12), dp(4), dp(12), dp(4)); background = round(0x66000000, 14)
                }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(18) })
            }
        }

        val parentPath = f.parentFile?.absolutePath
        if (siblings.isNotEmpty() && siblingsDir == parentPath) {
            attachNav(siblings)
        } else {
            ioPool.execute {
                val scanned = (f.parentFile?.listFiles() ?: emptyArray())
                    .filter { kind(it) == "image" }.sortedBy { it.name.lowercase() }
                main.post {
                    if (!isFinishing && showGen.get() == gen) {
                        siblingsDir = parentPath
                        siblings = scanned
                        attachNav(scanned)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- video & music

    private fun showMedia(f: File) {
        body.setBackgroundColor(Color.BLACK)
        val v = VideoView(this)
        val mc = MediaController(this).apply { setAnchorView(v) }
        v.setMediaController(mc)
        v.setVideoURI(Uri.fromFile(f))
        v.setOnPreparedListener { it.isLooping = false; v.start(); mc.show(0) }
        v.setOnErrorListener { _, _, _ -> toast(t("Can't play this here — opening another app", "لا يمكن تشغيله هنا — فتح تطبيق آخر")); Fs.open(this, f); true }
        body.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        if (kind(f) == "audio") {
            val audioBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(24))
                addView(SahlUi.iconView(this@ViewerActivity, R.drawable.ic_sahl_audio, 64, C.GOLD))
                addView(label(f.nameWithoutExtension, 20f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(14), 0, 0)
                })
            }
            body.addView(audioBox, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }
        body.setOnClickListener { mc.show(0) }
    }

    override fun onPause() { super.onPause(); (body.getChildAt(0) as? VideoView)?.pause() }

    // ---------------------------------------------------------------- PDF

    private val pages = object : LruCache<Int, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }
    private val renderPool = Executors.newSingleThreadExecutor()

    private fun showPdf(f: File, gen: Long) {
        message(t("Opening…", "جارٍ الفتح…"))
        renderPool.execute {
            val (fd, r) = try {
                val openedPfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    openedPfd to PdfRenderer(openedPfd)
                } catch (e: Exception) {
                    try { openedPfd.close() } catch (_: Exception) {}
                    throw e
                }
            } catch (_: Exception) {
                main.post {
                    if (!isFinishing && showGen.get() == gen) {
                        body.removeAllViews()
                        message(t("This PDF is protected or damaged. Use “Open with…”.", "ملف PDF محمي أو تالف. استخدم «فتح بواسطة…»."))
                    }
                }
                return@execute
            }
            main.post {
                if (isFinishing || showGen.get() != gen) {
                    synchronized(r) {
                        try { r.close() } catch (_: Exception) {}
                        try { fd.close() } catch (_: Exception) {}
                    }
                    return@post
                }
                pfd = fd; pdf = r; pages.evictAll()
                pdfTargetWidth = resources.displayMetrics.widthPixels.coerceAtLeast(1)
                body.removeAllViews()
                val maxDim = 4096
                val maxPixels = 12_000_000L
                val pageAdapter = object : BaseAdapter() {
                    override fun getCount() = r.pageCount
                    override fun getItem(p: Int) = p
                    override fun getItemId(p: Int) = p.toLong()
                    override fun getView(p: Int, convert: View?, parent: ViewGroup?): View {
                        val iv = (convert as? ImageView) ?: ImageView(this@ViewerActivity).apply {
                            adjustViewBounds = true; setPadding(0, dp(4), 0, dp(4))
                        }
                        val width = pdfTargetWidth.coerceAtLeast(1)
                        val renderTag = p to width
                        iv.tag = renderTag
                        val cached = pages.get(p)
                        if (cached != null) iv.setImageBitmap(cached)
                        else {
                            iv.setImageBitmap(null); iv.minimumHeight = (width * 1.4).toInt()
                            if (!isDestroyed && !renderPool.isShutdown) try { renderPool.execute {
                                val bmp = synchronized(r) {
                                    if (pdf !== r || pdfTargetWidth != width) return@execute
                                    r.openPage(p).use { pg ->
                                        var rw = width.coerceIn(1, maxDim)
                                        var rh = (rw.toFloat() * pg.height / pg.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
                                        if (rh > maxDim) {
                                            val sc = maxDim.toFloat() / rh
                                            rh = maxDim
                                            rw = (rw * sc).toInt().coerceAtLeast(1)
                                        }
                                        val px = rw.toLong() * rh.toLong()
                                        if (px > maxPixels) {
                                            val sc = kotlin.math.sqrt(maxPixels.toDouble() / px.toDouble())
                                            rw = (rw * sc).toInt().coerceAtLeast(1)
                                            rh = (rh * sc).toInt().coerceAtLeast(1)
                                        }
                                        Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888).also {
                                            it.eraseColor(Color.WHITE); pg.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                        }
                                    }
                                }
                                if (pdfTargetWidth == width) {
                                    pages.put(p, bmp)
                                    main.post { if (iv.tag == renderTag) { iv.minimumHeight = 0; iv.setImageBitmap(bmp) } }
                                }
                            } } catch (_: java.util.concurrent.RejectedExecutionException) {}
                        }
                        return iv
                    }
                }
                pdfAdapter = pageAdapter
                val lv = ListView(this).apply {
                    divider = null; setBackgroundColor(if (C.night) 0xFF222222.toInt() else 0xFFE0E0E0.toInt())
                    adapter = pageAdapter
                }
                body.addView(lv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                body.addView(label(t("${r.pageCount} pages", "${r.pageCount} صفحة"), 12f, Color.WHITE).apply {
                    setPadding(dp(12), dp(4), dp(12), dp(4)); background = round(0x88000000.toInt(), 14)
                }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(16) })
            }
        }
    }
}

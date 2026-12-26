package com.sahl.files

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Browse any supported archive (.zip, .7z, .rar, .tar, .tar.gz, .tgz, .gz, .tar.xz)
 * like a folder, preview or extract individual files, or extract all in the background.
 */
class ArchiveActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newSingleThreadExecutor()
    private val loadGen = AtomicLong(0)
    private lateinit var archive: File
    private var password: String? = null
    private var allEntries: List<Zip.Entry> = emptyList()
    private var prefix = ""

    private class Node(val name: String, val fullPath: String, val isDir: Boolean, val size: Long, val encrypted: Boolean, val entry: Zip.Entry? = null)
    private var nodes: List<Node> = emptyList()

    private lateinit var pathTv: TextView
    private lateinit var infoTv: TextView
    private lateinit var listView: ListView
    private val adapter = Adapter()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        C.init(this)
        val p = intent.getStringExtra("path") ?: run { finish(); return }
        archive = File(p)
        if (!archive.exists()) { finish(); return }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.BG) }
        root.addView(topBar(archive.name, true,
            R.drawable.ic_sahl_download to { extractAll() },
            R.drawable.ic_sahl_open_in to { Fs.open(this, archive) }))

        pathTv = label("", 13f, C.GREEN, true).apply {
            setPadding(dp(18), dp(4), dp(18), dp(2)); maxLines = 1; ellipsize = TextUtils.TruncateAt.START
        }
        infoTv = label("", 12f, C.SUB).apply { setPadding(dp(18), 0, dp(18), dp(6)) }
        root.addView(pathTv)
        root.addView(infoTv)

        listView = ListView(this).apply {
            adapter = this@ArchiveActivity.adapter
            divider = null
            setOnItemClickListener { _, _, pos, _ -> tap(nodes[pos]) }
            setOnItemLongClickListener { _, _, pos, _ -> extractNode(nodes[pos]); true }
        }
        root.addView(listView, lp(h = 0, weight = 1f))
        setContentView(root)
        root.applySafeInsets()

        loadArchive()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        SahlUi.onConfigurationChanged(this)
    }

    override fun onDestroy() {
        loadGen.incrementAndGet()
        ioPool.shutdownNow()
        Zip.purgePreviewCache(applicationContext)
        super.onDestroy()
    }

    private fun loadArchive() {
        val gen = loadGen.incrementAndGet()
        val (d, _) = progress(t("Reading archive", "جارٍ قراءة الأرشيف"))
        ioPool.execute {
            try {
                val list = Zip.list(archive, password)
                if (loadGen.get() != gen) return@execute
                main.post {
                    if (isFinishing || loadGen.get() != gen) { try { d.dismiss() } catch (_: Exception) {}; return@post }
                    d.dismiss()
                    allEntries = list
                    val files = list.filter { !it.dir }
                    val tot = files.sumOf { it.size.coerceAtLeast(0L) }
                    infoTv.text = t("${files.size} files · ${tot.human()} uncompressed", "${files.size} ملف · ${tot.human()} بعد الفك")
                    showFolder("")
                }
            } catch (_: Zip.PasswordRequiredException) {
                main.post {
                    try { d.dismiss() } catch (_: Exception) {}
                    if (isFinishing || loadGen.get() != gen) return@post
                    ask(t("Password required", "كلمة المرور مطلوبة"), password = true) { pwd ->
                        password = pwd
                        loadArchive()
                    }
                }
            } catch (e: Zip.UnsupportedArchiveException) {
                main.post {
                    try { d.dismiss() } catch (_: Exception) {}
                    if (isFinishing || loadGen.get() != gen) return@post
                    SahlUi.sahlDialog(
                        a = this,
                        title = archive.name,
                        message = e.message,
                        positiveText = t("Open with…", "فتح بواسطة…"),
                        onPositive = { Fs.open(this, archive); finish() },
                        negativeText = t("Close", "إغلاق"),
                        onNegative = { finish() }
                    )
                }
            } catch (_: Exception) {
                main.post {
                    try { d.dismiss() } catch (_: Exception) {}
                    if (isFinishing || loadGen.get() != gen) return@post
                    SahlUi.sahlDialog(
                        a = this,
                        title = archive.name,
                        message = t("Could not read this archive. It may be damaged or use an unsupported format.", "تعذّرت قراءة هذا الأرشيف. قد يكون تالفًا أو بصيغة غير مدعومة."),
                        positiveText = t("Open with…", "فتح بواسطة…"),
                        onPositive = { Fs.open(this, archive); finish() },
                        negativeText = t("Close", "إغلاق"),
                        onNegative = { finish() }
                    )
                }
            }
        }
    }

    private fun showFolder(p: String) {
        prefix = p
        val cleanPrefix = p.trim('/')
        pathTv.text = if (cleanPrefix.isEmpty()) archive.name else archive.name + " / " + cleanPrefix.replace("/", " / ")

        val dirs = LinkedHashMap<String, Node>()
        val files = ArrayList<Node>()
        val pfx = if (cleanPrefix.isEmpty()) "" else "$cleanPrefix/"

        for (e in allEntries) {
            val norm = e.name.replace('\\', '/').trimStart('/')
            if (!norm.startsWith(pfx)) continue
            val rest = norm.removePrefix(pfx).trimEnd('/')
            if (rest.isEmpty()) continue
            val slash = rest.indexOf('/')
            if (slash >= 0) {
                val dirName = rest.substring(0, slash)
                val full = pfx + dirName + "/"
                if (!dirs.containsKey(dirName)) {
                    dirs[dirName] = Node(dirName, full, true, 0L, e.encrypted)
                }
            } else if (e.dir || norm.endsWith("/")) {
                if (!dirs.containsKey(rest)) {
                    dirs[rest] = Node(rest, pfx + rest + "/", true, 0L, e.encrypted, e)
                }
            } else {
                files.add(Node(rest, e.name, false, e.size, e.encrypted, e))
            }
        }
        nodes = dirs.values.sortedBy { it.name.lowercase() } + files.sortedBy { it.name.lowercase() }
        adapter.notifyDataSetChanged()
        listView.setSelection(0)
    }

    private fun tap(n: Node) {
        if (n.isDir) {
            showFolder(n.fullPath)
            return
        }
        val gen = loadGen.incrementAndGet()
        val (d, _) = progress(t("Opening ${n.name}", "جارٍ فتح ${n.name}"))
        ioPool.execute {
            val f = try { Zip.extractSingleToCache(this, archive, n.fullPath, password) } catch (_: Exception) { null }
            main.post {
                try { d.dismiss() } catch (_: Exception) {}
                if (isFinishing || loadGen.get() != gen) return@post
                if (f == null) {
                    toast(t("Could not open this file", "تعذّر فتح هذا الملف"))
                } else if (ViewerActivity.kind(f) != null) {
                    startActivity(Intent(this, ViewerActivity::class.java).putExtra("path", f.absolutePath))
                } else {
                    Fs.open(this, f)
                }
            }
        }
    }

    private fun extractNode(n: Node) {
        val matching = if (n.isDir) {
            val pfx = n.fullPath.trimStart('/')
            allEntries.filter { !it.dir && it.name.replace('\\', '/').trimStart('/').startsWith(pfx) }
        } else {
            listOfNotNull(n.entry)
        }
        if (matching.isEmpty()) return
        val dest = Fs.freeName(archive.parentFile ?: Fs.root, archive.nameWithoutExtension)
        SahlUi.sahlDialog(
            a = this,
            title = n.name,
            message = t("Extract ${matching.size} file(s) to ${dest.name}?", "فك ${matching.size} ملف إلى ${dest.name}؟"),
            positiveText = t("Extract", "فك"),
            onPositive = {
                TransferService.enqueueExtract(
                    this, archive, dest,
                    only = matching.map { it.name }.toSet(),
                    password = password,
                    totalBytes = matching.sumOf { it.size.coerceAtLeast(0L) }
                )
                toast(t("Extracting in background…", "جارٍ الفك في الخلفية…"))
            },
            negativeText = t("Cancel", "إلغاء")
        )
    }

    private fun extractAll() {
        if (allEntries.isEmpty()) return
        val dest = Fs.freeName(archive.parentFile ?: Fs.root, archive.nameWithoutExtension)
        val total = allEntries.filter { !it.dir }.sumOf { it.size.coerceAtLeast(0L) }
        TransferService.enqueueExtract(this, archive, dest, only = null, password = password, totalBytes = total)
        toast(t("Extracting to ${dest.name}…", "جارٍ الفك إلى ${dest.name}…"))
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val clean = prefix.trim('/')
        if (clean.isNotEmpty()) {
            val parent = clean.substringBeforeLast('/', "")
            showFolder(if (parent.isEmpty()) "" else "$parent/")
        } else {
            super.onBackPressed()
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = nodes.size
        override fun getItem(p: Int) = nodes[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, convert: View?, parent: ViewGroup?): View {
            val row = (convert as? LinearLayout) ?: LinearLayout(this@ArchiveActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                val frame = android.widget.FrameLayout(this@ArchiveActivity).apply {
                    background = round(C.CARD, 12, C.LINE)
                    addView(android.widget.ImageView(this@ArchiveActivity).apply {
                        tag = "ic"; scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                    }, android.widget.FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
                }
                addView(frame, LinearLayout.LayoutParams(dp(44), dp(44)))
                addView(LinearLayout(this@ArchiveActivity).apply {
                    orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(14), 0, 0, 0)
                    addView(LinearLayout(this@ArchiveActivity).apply {
                        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                        addView(SahlUi.iconView(this@ArchiveActivity, R.drawable.ic_sahl_vault, 14, C.GOLD).apply {
                            tag = "lock"; gone(true)
                        }, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(6) })
                        addView(label("", 15f).apply { tag = "name"; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, lp(0, WRAP_CONTENT, 1f))
                    })
                    addView(label("", 12f, C.SUB).apply { tag = "sub" })
                }, lp(0, WRAP_CONTENT, 1f))
            }
            val n = nodes[p]
            val iv = row.findViewWithTag<android.widget.ImageView>("ic")
            iv.setImageResource(if (n.isDir) R.drawable.ic_sahl_folder else Fs.iconRes(File(n.name)))
            iv.setColorFilter(if (n.isDir) C.GREEN else C.TEXT)
            row.findViewWithTag<View>("lock").gone(!(n.encrypted && !n.isDir))
            row.findViewWithTag<TextView>("name").text = n.name
            row.findViewWithTag<TextView>("sub").text = if (n.isDir) t("Folder · hold to extract", "مجلد · اضغط مطولًا للفك")
                                                         else "${n.size.human()} · " + t("hold to extract", "اضغط مطولًا للفك")
            return row
        }
    }
}

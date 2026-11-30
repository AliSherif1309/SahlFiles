package com.sahl.files

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Sahl Files — the phone file manager.
 * Tap opens, long-press selects. Selected items can be copied, moved, renamed, shared,
 * sent over Wi-Fi (Sahl Share / LocalSend), locked in the Vault or moved to the Recycle bin.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private val thumbs = LruCache<String, Bitmap>(120)
    private val thumbPool = Executors.newFixedThreadPool(3)
    private class RowMeta(val isDir: Boolean, val size: Long, val mod: Long, val count: Int, val iconRes: Int, val isThumb: Boolean, val dateStr: String)
    private val rowMeta = java.util.concurrent.ConcurrentHashMap<String, RowMeta>()

    private var built = false
    private lateinit var pathTv: TextView
    private lateinit var storageTv: TextView
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var selBar: LinearLayout
    private lateinit var selCount: TextView
    private lateinit var pasteBar: LinearLayout
    private lateinit var pasteTv: TextView
    private lateinit var places: LinearLayout
    private lateinit var storageCards: LinearLayout
    private lateinit var tabBar: LinearLayout
    private lateinit var transferBanner: LinearLayout
    private lateinit var transferTitle: TextView
    private lateinit var transferSub: TextView
    private lateinit var transferBar: ProgressBar
    private lateinit var transferPauseBtn: TextView
    private lateinit var copyTabAct: View
    private lateinit var moveTabAct: View
    private lateinit var swipe: androidx.swiperefreshlayout.widget.SwipeRefreshLayout
    private val adapter = Adapter()

    private class Tab(var dir: File, var title: String, var pos: Pair<Int, Int>? = null)
    private val tabs = mutableListOf(Tab(Fs.root, ""))
    private var activeTab = 0

    private var dir: File = Fs.root
    private var items: List<File> = emptyList()
    private var searching: String? = null
    private val sel = LinkedHashSet<File>()
    private var clip: List<File> = emptyList()
    private var clipMove = false
    private val positions = HashMap<String, Pair<Int, Int>>()   // folder -> (first row, its offset)
    private var pendingSelect: String? = null

    private val mediaRx = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (built) {
                buildPlaces()
                buildStorageCards()
            }
        }
    }

    private fun savePos() {
        if (!::list.isInitialized || searching != null) return
        positions[dir.absolutePath] = list.firstVisiblePosition to (list.getChildAt(0)?.top ?: 0)
    }

    private var sort: Int
        get() = prefs.getInt("sort", 0)              // 0 name, 1 newest, 2 largest, 3 type
        set(v) { prefs.edit().putInt("sort", v).apply() }
    private var showSizes: Boolean
        get() = prefs.getBoolean("sizes", false)
        set(v) { prefs.edit().putBoolean("sizes", v).apply() }
    private val dirSizes = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var sizeJob = 0
    private var favs: Set<String>
        get() = prefs.getStringSet("favs", emptySet())!!.toSet()
        set(v) { prefs.edit().putStringSet("favs", v).apply() }
    private var showHidden: Boolean
        get() = prefs.getBoolean("hidden", false)
        set(v) { prefs.edit().putBoolean("hidden", v).apply() }

    override fun onCreate(b: Bundle?) {
        SahlCore.catchCrashes(this)
        super.onCreate(b)
        C.init(this)
        intent.getStringExtra("path")?.let { dir = File(it) }
        tabs[0].dir = dir
        tabs[0].title = tabLabel(dir)
        pendingSelect = intent.getStringExtra("select")
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addDataScheme("file")
        }
        registerReceiver(mediaRx, f, Context.RECEIVER_EXPORTED)
    }

    override fun onPause() {
        super.onPause()
        savePos()
        TransferService.listener = null
        TransferService.onFinished = null
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        // remember where to go; onResume (right after this) loads it, so the two never race
        i.getStringExtra("path")?.let { savePos(); dir = File(it); searching = null; pendingSelect = i.getStringExtra("select") }
    }

    override fun onResume() {
        super.onResume()
        if (!Fs.hasAccess()) { built = false; showPermission(); return }
        if (!built) { build(); built = true; Thread { Trash.autoClean() }.start() }
        TransferService.listener = { st -> renderTransferBanner(st) }
        TransferService.onFinished = { _, dest, _, msg ->
            toast(msg)
            if (built && (dest.absolutePath == dir.absolutePath || dest.parentFile?.absolutePath == dir.absolutePath)) {
                load(dir, keep = true)
            }
        }
        renderTransferBanner(TransferService.currentStatus)
        val v = virtual; virtual = null
        if (v != null) showVirtual("📊 " + v.first, v.second)
        else if (searching == null) { val sel0 = pendingSelect; pendingSelect = null; load(dir, keep = true, select = sel0) }
        UpdatePrompt.checkOnStart(this)
    }

    override fun onDestroy() {
        try { unregisterReceiver(mediaRx) } catch (_: Exception) {}
        super.onDestroy()
        thumbPool.shutdownNow()
    }

    // ------------------------------------------------------------------ permission

    private fun showPermission() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            addView(label("📁", 64f).apply { gravity = Gravity.CENTER }, lp())
            addView(label(t("Sahl Files", "سهل للملفات"), 26f, C.TEXT, true).apply { gravity = Gravity.CENTER }, lp().margins(this@MainActivity, tp = 12))
            addView(label(t("To show and manage your files, allow “All files access” for Sahl Files.\nNothing leaves your phone unless you send it.",
                "لعرض ملفاتك وإدارتها، اسمح بـ «الوصول إلى جميع الملفات» لتطبيق سهل للملفات.\nلا يخرج شيء من هاتفك إلا إذا أرسلته أنت."), 15f, C.SUB)
                .apply { gravity = Gravity.CENTER }, lp().margins(this@MainActivity, tp = 10, b = 22))
            addView(button(t("Allow access", "السماح بالوصول")) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
                catch (e: Exception) { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }, lp(WRAP_CONTENT))
        }
        setContentView(box)
        box.applySafeInsets()
    }

    // ------------------------------------------------------------------ layout

    private fun build() {
        val rootView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.BG) }
        rootView.addView(topBarRes(t("Sahl Files", "سهل للملفات"), false,
            R.drawable.ic_sahl_refresh to { refresh() },
            R.drawable.ic_sahl_search to { search() },
            R.drawable.ic_sahl_more to { menu() }))

        tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), dp(2), dp(12), dp(4)) }
        rootView.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabBar) })
        refreshTabs()

        places = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), 0, dp(12), 0) }
        rootView.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(places) })
        buildPlaces()

        storageCards = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), dp(6), dp(12), dp(2)) }
        rootView.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(storageCards) })
        buildStorageCards()

        transferTitle = label("", 13f, C.TEXT, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        transferSub = label("", 11f, C.SUB).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        transferBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        transferPauseBtn = TextView(this).apply {
            text = "⏸"; textSize = 15f; setTextColor(C.TEXT); setPadding(dp(8), dp(4), dp(8), dp(4))
            background = ripple(null); setOnClickListener { TransferService.togglePause(this@MainActivity) }
        }
        val transferCancelBtn = TextView(this).apply {
            text = "✕"; textSize = 15f; setTextColor(C.RED); setPadding(dp(8), dp(4), dp(8), dp(4))
            background = ripple(null); setOnClickListener { TransferService.cancelCurrent(this@MainActivity) }
        }
        transferBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = round(C.CARD, 14); setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL; addView(transferTitle); addView(transferSub)
                }, lp(0, WRAP_CONTENT, 1f))
                addView(transferPauseBtn)
                addView(transferCancelBtn)
            })
            addView(transferBar, lp(MATCH_PARENT, dp(6)).margins(this@MainActivity, tp = 4))
            gone(true)
        }
        rootView.addView(transferBanner, lp().margins(this, 12, 4, 12, 2))

        storageTv = label("", 12f, C.SUB).apply {
            setPadding(dp(18), dp(6), dp(18), 0)
            setOnClickListener { startActivity(Intent(this@MainActivity, StorageActivity::class.java)) }
        }
        rootView.addView(storageTv)
        pathTv = label("", 13f, C.GREEN, true).apply {
            setPadding(dp(18), dp(6), dp(18), dp(6)); maxLines = 1; ellipsize = TextUtils.TruncateAt.START
        }
        rootView.addView(pathTv)

        pasteTv = label("", 14f, C.TEXT)
        pasteBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = round(C.SEL, 14); setPadding(dp(14), dp(6), dp(8), dp(6))
            addView(pasteTv, lp(0, WRAP_CONTENT, 1f))
            addView(button(t("Paste here", "لصق هنا")) { paste() })
            addView(iconBtn("✕") { clip = emptyList(); refreshBars() })
        }
        rootView.addView(pasteBar, lp().margins(this, 12, 2, 12, 4))

        list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            divider = null; selector = ripple(null)
            setOnItemClickListener { _, _, p, _ -> tap(items[p]) }
            setOnItemLongClickListener { _, _, p, _ -> toggle(items[p]); true }
        }
        empty = label("", 15f, C.SUB).apply { gravity = Gravity.CENTER; setPadding(dp(30), dp(60), dp(30), 0) }
        swipe = androidx.swiperefreshlayout.widget.SwipeRefreshLayout(this).apply {
            setColorSchemeColors(C.GREEN, C.GOLD)
            setProgressBackgroundColorSchemeColor(C.CARD)
            setOnChildScrollUpCallback { _, _ -> list.canScrollVertically(-1) }   // only pull when the list is at the top
            setOnRefreshListener { refresh() }
            addView(FrameLayout(this@MainActivity).apply {
                addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            })
        }
        rootView.addView(swipe, lp(MATCH_PARENT, 0, 1f))

        // selection actions
        selCount = label("", 14f, C.TEXT, true).apply { setPadding(dp(14), 0, dp(10), 0) }
        val acts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun act(iconRes: Int, name: String, tint: Int = C.TEXT, run: () -> Unit): View = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6)); background = ripple(null)
            addView(ImageView(this@MainActivity).apply {
                setImageResource(iconRes); setColorFilter(tint)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(label(name, 11f, C.SUB).apply { gravity = Gravity.CENTER; setPadding(0, dp(3), 0, 0) })
            setOnClickListener { run() }
        }.also { acts.addView(it) }
        val goldSel = 0xFFF5C84C.toInt()
        act(R.drawable.ic_sahl_check_all, t("All", "الكل"), C.GREEN) { sel.addAll(items); refreshBars(); adapter.notifyDataSetChanged() }
        act(R.drawable.ic_sahl_copy, t("Copy", "نسخ")) { setClip(false) }
        act(R.drawable.ic_sahl_move, t("Move", "نقل")) { setClip(true) }
        copyTabAct = act(R.drawable.ic_sahl_copy, t("Copy→Tab", "نسخ←تبويب"), C.GREEN) { transferToOtherTab(false) }
        moveTabAct = act(R.drawable.ic_sahl_move, t("Move→Tab", "نقل←تبويب"), C.GREEN) { transferToOtherTab(true) }
        act(R.drawable.ic_sahl_edit, t("Rename", "تسمية")) { rename() }
        act(R.drawable.ic_sahl_bin, t("Delete", "حذف")) { delete() }
        act(R.drawable.ic_sahl_share, t("Share", "مشاركة")) { Fs.share(this, sel.toList()) }
        act(R.drawable.ic_sahl_open_in, t("Open with", "فتح بواسطة")) {
            val f = sel.singleOrNull()?.takeIf { it.isFile }
            if (f == null) toast(t("Select one file", "حدّد ملفًا واحدًا")) else { sel.clear(); refreshBars(); adapter.notifyDataSetChanged(); Fs.open(this, f) }
        }
        act(R.drawable.ic_sahl_zip, t("Zip", "ضغط")) { zipSelected() }
        act(R.drawable.ic_sahl_star, t("Favourite", "مفضلة"), goldSel) { toggleFav() }
        act(R.drawable.ic_sahl_send, t("Send", "إرسال"), C.GREEN) { sendWifi() }
        act(R.drawable.ic_sahl_vault, t("Vault", "الخزنة"), goldSel) { toVault() }
        act(R.drawable.ic_sahl_info, t("Details", "تفاصيل"), C.SUB) { details() }
        selBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = round(C.CARD, 18)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(selCount, lp(0, WRAP_CONTENT, 1f))
                addView(iconResBtn(R.drawable.ic_sahl_close, C.TEXT) { sel.clear(); refreshBars(); adapter.notifyDataSetChanged() })
            })
            addView(HorizontalScrollView(this@MainActivity).apply { isHorizontalScrollBarEnabled = false; addView(acts) })
        }
        rootView.addView(selBar, lp().margins(this, 10, 4, 10, 6))

        // bottom: the premium tools
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; background = round(C.CARD, 22)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fun navItem(iconRes: Int, name: String, tint: Int = C.TEXT, run: () -> Unit) = nav.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(6)); background = ripple(null)
            addView(ImageView(this@MainActivity).apply {
                setImageResource(iconRes); setColorFilter(tint)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }, LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(label(name, 11f, C.SUB).apply { gravity = Gravity.CENTER; setPadding(0, dp(3), 0, 0) })
            setOnClickListener { run() }
        }, lp(0, WRAP_CONTENT, 1f))
        val gold = 0xFFF5C84C.toInt()
        navItem(R.drawable.ic_sahl_add, t("New", "جديد"), C.GREEN) { addMenu() }
        navItem(R.drawable.ic_sahl_cleaner, t("Cleaner", "التنظيف"), C.TEXT) { startActivity(Intent(this, CleanerActivity::class.java)) }
        navItem(R.drawable.ic_sahl_vault, t("Vault", "الخزنة"), gold) { startActivity(Intent(this, VaultActivity::class.java)) }
        navItem(R.drawable.ic_sahl_share, t("Share", "المشاركة"), C.TEXT) { startActivity(Intent(this, ShareActivity::class.java)) }
        navItem(R.drawable.ic_sahl_bin, t("Bin", "المحذوفات"), C.SUB) { recycleBin() }
        rootView.addView(nav, lp().margins(this, 10, 0, 10, 10))

        setContentView(rootView)
        rootView.applySafeInsets(includeIme = true)
        refreshBars()
    }

    private fun chip(iconRes: Int, text: String, tint: Int = C.GREEN, run: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(7), dp(14), dp(7))
        background = ripple(round(C.CARD, 18))
        addView(ImageView(this@MainActivity).apply {
            setImageResource(iconRes); setColorFilter(tint)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }, LinearLayout.LayoutParams(dp(16), dp(16)).margins(this@MainActivity, r = 6))
        addView(label(text, 13f, C.TEXT))
        setOnClickListener { run() }
    }

    private fun buildPlaces() {
        places.removeAllViews()
        fun add(iconRes: Int, name: String, f: File, tint: Int = C.GREEN) {
            if (!f.exists()) return
            places.addView(chip(iconRes, name, tint) { load(f) }, lp(WRAP_CONTENT).margins(this, r = 8))
        }
        val r = Fs.root
        val gold = 0xFFF5C84C.toInt()
        add(R.drawable.ic_sahl_phone, t("Phone", "الهاتف"), r)
        places.addView(chip(R.drawable.ic_sahl_recent, t("Recent", "الأخيرة")) { showRecent() }, lp(WRAP_CONTENT).margins(this, r = 8))
        for (p in favs.sorted()) {
            val f = File(p); if (!f.exists()) continue
            places.addView(chip(R.drawable.ic_sahl_star, f.name, gold) { if (f.isDirectory) load(f) else openFile(f) }.apply {
                setOnLongClickListener {
                    confirm(t("Remove from favourites?", "إزالة من المفضلة؟"), f.name, t("Remove", "إزالة")) { favs = favs - p; buildPlaces() }; true
                }
            }, lp(WRAP_CONTENT).margins(this, r = 8))
        }
        add(R.drawable.ic_sahl_download, t("Download", "التنزيلات"), File(r, Environment.DIRECTORY_DOWNLOADS))
        add(R.drawable.ic_sahl_camera, t("Camera", "الكاميرا"), File(r, "DCIM/Camera"))
        add(R.drawable.ic_sahl_image, t("Pictures", "الصور"), File(r, Environment.DIRECTORY_PICTURES))
        add(R.drawable.ic_sahl_doc, t("Documents", "المستندات"), File(r, Environment.DIRECTORY_DOCUMENTS))
        add(R.drawable.ic_sahl_audio, t("Music", "الصوتيات"), File(r, Environment.DIRECTORY_MUSIC))
        add(R.drawable.ic_sahl_video, t("Movies", "الفيديو"), File(r, Environment.DIRECTORY_MOVIES))
        add(R.drawable.ic_sahl_chat, "WhatsApp", File(r, "Android/media/com.whatsapp/WhatsApp/Media"))
        add(R.drawable.ic_sahl_share, t("Received", "المستلمة"), Fs.received)
        try {
            val sm = getSystemService(StorageManager::class.java)
            for (v in sm.storageVolumes) if (v.isRemovable) v.directory?.let { add(R.drawable.ic_sahl_sd, v.getDescription(this), it) }
        } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ tabs, removable storage, transfer banner

    private fun tabLabel(d: File): String =
        if (d.absolutePath == Fs.root.absolutePath) t("Phone", "الهاتف") else d.name.ifEmpty { d.absolutePath }

    private fun refreshTabs() {
        if (!::tabBar.isInitialized) return
        tabBar.removeAllViews()
        tabs.forEachIndexed { idx, tab ->
            val on = idx == activeTab
            val pill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = ripple(round(if (on) C.GREEN else C.CARD, 16))
                setPadding(dp(12), dp(5), dp(if (tabs.size > 1) 6 else 12), dp(5))
                addView(label(tab.title, 12f, if (on) Color.WHITE else C.TEXT, on).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                })
                if (tabs.size > 1) {
                    addView(TextView(this@MainActivity).apply {
                        text = "✕"; textSize = 11f; setTextColor(if (on) Color.WHITE else C.SUB)
                        setPadding(dp(8), dp(2), dp(4), dp(2))
                        setOnClickListener { closeTab(idx) }
                    })
                }
                setOnClickListener { if (!on) switchTab(idx) }
            }
            tabBar.addView(pill, lp(WRAP_CONTENT).margins(this, r = 6))
        }
        if (tabs.size < 4) {
            tabBar.addView(TextView(this).apply {
                text = "＋"; textSize = 14f; setTextColor(C.GREEN); gravity = Gravity.CENTER
                background = ripple(round(C.CARD, 16))
                setPadding(dp(12), dp(4), dp(12), dp(4))
                setOnClickListener { openInNewTab(Fs.root) }
            })
        }
    }

    private fun switchTab(idx: Int) {
        if (idx !in tabs.indices) return
        savePos()
        tabs[activeTab].dir = dir
        tabs[activeTab].title = tabLabel(dir)
        tabs[activeTab].pos = positions[dir.absolutePath]
        activeTab = idx
        val target = tabs[idx]
        target.pos?.let { positions[target.dir.absolutePath] = it }
        refreshTabs()
        load(target.dir, keep = true)
    }

    private fun openInNewTab(d: File) {
        if (tabs.size >= 4) { toast(t("Max 4 tabs", "الحد الأقصى 4 تبويبات")); return }
        savePos()
        tabs[activeTab].dir = dir
        tabs[activeTab].title = tabLabel(dir)
        tabs.add(Tab(d, tabLabel(d)))
        activeTab = tabs.size - 1
        refreshTabs()
        load(d, keep = true)
    }

    private fun closeTab(idx: Int) {
        if (tabs.size <= 1 || idx !in tabs.indices) return
        tabs.removeAt(idx)
        if (activeTab >= tabs.size) activeTab = tabs.size - 1
        else if (activeTab > idx) activeTab--
        refreshTabs()
        load(tabs[activeTab].dir, keep = true)
    }

    private fun buildStorageCards() {
        if (!::storageCards.isInitialized) return
        storageCards.removeAllViews()
        val vols = try {
            val sm = getSystemService(StorageManager::class.java)
            sm.storageVolumes.filter { it.isRemovable && it.directory != null && it.directory!!.exists() && it.directory!!.canRead() }
        } catch (_: Exception) { emptyList() }
        storageCards.gone(vols.isEmpty())
        for (v in vols) {
            val d = v.directory ?: continue
            val st = try { StatFs(d.absolutePath) } catch (_: Exception) { null }
            val total = st?.totalBytes?.coerceAtLeast(1L) ?: 1L
            val free = st?.availableBytes ?: 0L
            val usedPct = ((total - free) * 100 / total).toInt().coerceIn(0, 100)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = ripple(round(C.CARD, 14))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_sahl_sd); setColorFilter(C.GOLD)
                    }, LinearLayout.LayoutParams(dp(18), dp(18)).margins(this@MainActivity, r = 6))
                    addView(label(v.getDescription(this@MainActivity), 13f, C.TEXT, true).apply {
                        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    }, lp(0, WRAP_CONTENT, 1f))
                    addView(TextView(this@MainActivity).apply {
                        text = "⏏"; textSize = 15f; setTextColor(C.SUB); setPadding(dp(8), 0, 0, 0)
                        setOnClickListener {
                            try { startActivity(Intent(Settings.ACTION_MEMORY_CARD_SETTINGS)) }
                            catch (_: Exception) {
                                try { startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) } catch (_: Exception) {}
                            }
                        }
                    })
                })
                if (st != null) {
                    addView(label(t("${free.human()} free of ${total.human()}", "متاح ${free.human()} من ${total.human()}"), 11f, C.SUB)
                        .apply { setPadding(0, dp(2), 0, dp(4)) })
                    addView(ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100; progress = usedPct
                    }, lp(dp(170), dp(4)))
                }
                setOnClickListener { load(d) }
                setOnLongClickListener { openInNewTab(d); true }
            }
            storageCards.addView(card, lp(WRAP_CONTENT).margins(this, r = 8))
        }
    }

    private fun renderTransferBanner(st: TransferService.Status?) {
        if (!::transferBanner.isInitialized) return
        if (st == null || !st.active) {
            transferBanner.gone(true)
            return
        }
        transferBanner.gone(false)
        transferTitle.text = st.title + (if (st.queueSize > 1) " (+${st.queueSize - 1})" else "")
        val pct = if (st.total > 0) (st.done * 100 / st.total).toInt().coerceIn(0, 100) else 0
        transferBar.progress = pct
        val speedStr = if (st.paused) t("Paused", "متوقف مؤقتًا")
                       else if (st.speedBps > 0) "${st.speedBps.human()}/s · ETA ${TransferService.formatEta(st.etaSec)}"
                       else "${st.done.human()} / ${st.total.human()}"
        transferSub.text = (if (st.fileName.isNotEmpty()) "${st.fileName} · " else "") + "$pct% · $speedStr"
        transferPauseBtn.text = if (st.paused) "▶" else "⏸"
    }

    // ------------------------------------------------------------------ listing

    private fun sorted(fs: List<File>): List<File> {
        val len = HashMap<File, Long>(fs.size * 2); val mod = HashMap<File, Long>(fs.size * 2); val isDir = HashMap<File, Boolean>(fs.size * 2)
        for (f in fs) { val d = f.isDirectory; isDir[f] = d; len[f] = if (d) dirSizes[f.absolutePath] ?: 0L else f.length(); if (sort == 1) mod[f] = f.lastModified() }
        val byName = compareBy<File, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
        val c: Comparator<File> = when (sort) {
            1 -> compareByDescending<File> { mod[it] ?: 0L }
            2 -> compareByDescending<File> { len[it] ?: 0L }.then(byName)
            3 -> compareBy<File> { it.extension.lowercase() }.then(byName)
            else -> byName
        }
        return fs.sortedWith(compareBy<File> { isDir[it] != true }.then(c))
    }

    private fun buildMeta(f: File, df: DateFormat): RowMeta {
        val d = f.isDirectory
        val count = if (d) (f.list()?.size ?: 0) else 0
        val size = if (d) 0L else f.length()
        val mod = f.lastModified()
        val icon = Fs.iconRes(f)
        val thumb = !d && (Fs.isImage(f) || Fs.isVideo(f))
        return RowMeta(d, size, mod, count, icon, thumb, df.format(Date(mod)))
    }

    private fun load(d: File, keep: Boolean = false, select: String? = null) {
        if (!keep) savePos()
        searching = null
        val target = if (d.isDirectory) d else Fs.root
        Thread {
            val all = (target.listFiles() ?: emptyArray()).filter { showHidden || !it.name.startsWith(".") }
            val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
            for (f in all) rowMeta[f.absolutePath] = buildMeta(f, df)
            val s = sorted(all)
            main.post {
                dir = target; items = s
                if (activeTab in tabs.indices) {
                    tabs[activeTab].dir = target
                    tabs[activeTab].title = tabLabel(target)
                    refreshTabs()
                }
                if (!keep) sel.clear()
                adapter.notifyDataSetChanged()
                val rel = target.absolutePath.removePrefix(Fs.root.absolutePath).trim('/')
                pathTv.text = (listOf(t("Phone", "الهاتف")) + rel.split('/').filter { it.isNotEmpty() }).joinToString("  ›  ")
                empty.text = t("This folder is empty", "هذا المجلد فارغ")
                empty.gone(items.isNotEmpty())
                storage()
                refreshBars()
                val picked = select?.let { p -> items.indexOfFirst { it.absolutePath == p } }?.takeIf { it >= 0 }
                val saved = positions[target.absolutePath]
                if (items.isNotEmpty()) when {
                    picked != null -> list.setSelectionFromTop(picked, dp(120))
                    saved != null -> list.setSelectionFromTop(saved.first.coerceIn(0, items.size - 1), saved.second)
                    else -> list.setSelection(0)
                }
                measureFolders()
                swipe.isRefreshing = false
            }
        }.start()
    }

    /** Reloads what is on screen (pull down, or the ↻ button). */
    private fun refresh() {
        val s = searching
        when {
            s == null -> { dirSizes.keys.removeAll { it.startsWith(dir.absolutePath) }; buildPlaces(); buildStorageCards(); load(dir, keep = true) }
            s.startsWith("🕘") -> { showRecent(); swipe.isRefreshing = false }
            else -> { items = items.filter { it.exists() }; adapter.notifyDataSetChanged(); swipe.isRefreshing = false }
        }
    }

    // ------------------------------------------------------------------ ＋ new

    private fun addMenu() {
        if (searching != null) { toast(t("Open a folder first", "افتح مجلدًا أولًا")); return }
        dialog().setTitle(t("Add to this folder", "إضافة إلى هذا المجلد")).setItems(arrayOf(
            t("📁  New folder", "📁  مجلد جديد"),
            t("📝  New text file", "📝  ملف نصي جديد"),
            t("📥  Add files from another app…", "📥  إضافة ملفات من تطبيق آخر…"))) { _, w ->
            when (w) {
                0 -> newFolder()
                1 -> newTextFile()
                2 -> startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 11)
            }
        }.show()
    }

    private fun newTextFile() = ask(t("File name", "اسم الملف"), t("Note", "ملاحظة")) { n ->
        val name = Fs.cleanName(n).let { if (it.contains('.')) it else "$it.txt" }
        val f = File(dir, name)
        if (f.exists()) { toast(t("That name is taken", "الاسم مستخدم")); return@ask }
        try { f.writeText("") } catch (e: Exception) { toast(t("Cannot create a file here", "لا يمكن إنشاء ملف هنا")); return@ask }
        load(dir, keep = true, select = f.absolutePath)
        startActivity(Intent(this, ViewerActivity::class.java).putExtra("path", f.absolutePath).putExtra("edit", true))
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != 11 || res != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) } ?: data.data?.let { uris.add(it) }
        val to = dir
        val (d, set) = progress(t("Adding files", "جارٍ إضافة الملفات"))
        Thread {
            var last: File? = null; var bad = 0
            uris.forEachIndexed { i, u ->
                try {
                    var name = "file"
                    contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name }
                    val target = Fs.freeName(to, Fs.cleanName(name))
                    set("${i + 1}/${uris.size} · ${target.name}", i * 100 / uris.size)
                    contentResolver.openInputStream(u)!!.use { inp -> target.outputStream().use { inp.copyTo(it, 256 * 1024) } }
                    last = target
                } catch (e: Exception) { bad++ }
            }
            main.post {
                d.dismiss()
                toast(if (bad > 0) t("$bad files could not be added", "تعذّرت إضافة $bad ملف") else t("Added ${uris.size} files ✓", "تمت إضافة ${uris.size} ملف ✓"))
                load(to, keep = true, select = last?.absolutePath)
            }
        }.start()
    }

    /** Folder sizes: measured in the background, one folder at a time, and remembered. */
    private fun measureFolders() {
        if (!showSizes) return
        val job = ++sizeJob
        val dirs = items.filter { it.isDirectory && !dirSizes.containsKey(it.absolutePath) }
        if (dirs.isEmpty()) return
        Thread {
            for (d in dirs) {
                if (job != sizeJob) return@Thread
                dirSizes[d.absolutePath] = Fs.sizeOf(d)
                main.post { if (job == sizeJob) adapter.notifyDataSetChanged() }
            }
            main.post { if (job == sizeJob && sort == 2 && searching == null) { items = sorted(items); adapter.notifyDataSetChanged() } }
        }.start()
    }

    private fun showVirtual(title: String, files: List<File>) {
        sizeJob++
        searching = title; items = files; sel.clear()
        adapter.notifyDataSetChanged(); refreshBars()
        pathTv.text = title
        empty.text = t("Nothing here", "لا يوجد شيء"); empty.gone(items.isNotEmpty())
        if (items.isNotEmpty()) list.setSelection(0)
    }

    private fun showRecent() {
        val l = (prefs.getString("recent", "") ?: "").split('\n').filter { it.isNotEmpty() }.map { File(it) }.filter { it.exists() }
        showVirtual(t("🕘 Recent files", "🕘 الملفات الأخيرة"), l)
    }

    private fun openFile(f: File) {
        val old = (prefs.getString("recent", "") ?: "").split('\n').filter { it.isNotEmpty() && it != f.absolutePath }
        prefs.edit().putString("recent", (listOf(f.absolutePath) + old).take(40).joinToString("\n")).apply()
        when {
            Zip.isArchive(f) -> startActivity(Intent(this, ArchiveActivity::class.java).putExtra("path", f.absolutePath))
            ViewerActivity.kind(f) != null -> startActivity(Intent(this, ViewerActivity::class.java).putExtra("path", f.absolutePath))
            else -> Fs.open(this, f)
        }
    }

    private fun toggleFav() {
        val ps = sel.map { it.absolutePath }.toSet()
        val cur = favs
        favs = if (ps.all { it in cur }) cur - ps else cur + ps
        toast(if (ps.all { it in favs }) t("Added to favourites ★", "أُضيفت إلى المفضلة ★") else t("Removed from favourites", "أُزيلت من المفضلة"))
        sel.clear(); refreshBars(); adapter.notifyDataSetChanged(); buildPlaces()
    }

    // ------------------------------------------------------------------ zip

    private fun zipSelected() {
        val src = sel.toList()
        val base = if (src.size == 1) src[0].nameWithoutExtension.ifEmpty { src[0].name } else t("Archive", "ملفات")
        val nameEt = EditText(this).apply { setText(base); setSelection(base.length); hint = t("Archive name", "اسم الأرشيف") }
        val passEt = EditText(this).apply {
            hint = t("Password (optional, AES-256)", "كلمة مرور (اختياري، AES-256)")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0)
            addView(nameEt, lp())
            addView(passEt, lp().margins(this@MainActivity, tp = 8))
        }
        dialog().setTitle(t("Create ZIP", "إنشاء ملف مضغوط")).setView(box)
            .setPositiveButton(t("Create", "إنشاء")) { _, _ ->
                val n = nameEt.text.toString().trim().ifEmpty { base }
                val pwd = passEt.text.toString().ifEmpty { null }
                val target = Fs.freeName(dir, Fs.cleanName(n).removeSuffix(".zip") + ".zip")
                sel.clear(); refreshBars(); adapter.notifyDataSetChanged()
                TransferService.enqueueCompress(this, src, target, pwd)
                toast(t("Compressing in background…", "جارٍ الضغط في الخلفية…"))
            }
            .setNegativeButton(t("Cancel", "إلغاء"), null).show()
    }

    private fun zipMenu(f: File) {
        val (d, _) = progress(t("Reading", "جارٍ القراءة"))
        Thread {
            val entries = try { Zip.list(f) } catch (e: Exception) { null }
            main.post {
                d.dismiss()
                if (entries == null) {
                    dialog().setTitle(f.name).setMessage(t("This zip is damaged or uses a format Sahl Files can't read (password or RAR/7z).", "هذا الملف تالف أو بصيغة لا يقرؤها سهل للملفات (كلمة مرور أو RAR/7z)."))
                        .setPositiveButton(t("Open with…", "فتح بواسطة…")) { _, _ -> Fs.open(this, f) }.setNegativeButton(t("Close", "إغلاق"), null).show()
                    return@post
                }
                val files = entries.filter { !it.dir }
                val total = files.sumOf { it.size.coerceAtLeast(0) }
                val preview = files.take(12).joinToString("\n") { "• ${it.name}" } + if (files.size > 12) "\n…" else ""
                val folder = File(f.parentFile, f.nameWithoutExtension)
                dialog().setTitle("🗜 ${f.name}")
                    .setMessage(t("${files.size} files · ${total.human()} when extracted\n\n", "${files.size} ملف · ${total.human()} بعد الفك\n\n") + preview)
                    .setPositiveButton(t("Extract all", "فك الكل")) { _, _ -> unzip(f, Fs.freeName(f.parentFile!!, folder.name), null, total) }
                    .setNeutralButton(t("Choose files", "اختيار ملفات")) { _, _ -> pickFromZip(f, files, folder) }
                    .setNegativeButton(t("Open with…", "فتح بواسطة…")) { _, _ -> Fs.open(this, f) }
                    .show()
            }
        }.start()
    }

    private fun pickFromZip(f: File, files: List<Zip.Entry>, folder: File) {
        val shown = files.take(500)
        val checked = BooleanArray(shown.size)
        dialog().setTitle(t("Choose files to extract", "اختر الملفات لفكّها"))
            .setMultiChoiceItems(shown.map { "${it.name}  (${it.size.coerceAtLeast(0).human()})" }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton(t("Extract", "فك")) { _, _ ->
                val only = shown.filterIndexed { i, _ -> checked[i] }
                if (only.isEmpty()) toast(t("Nothing chosen", "لم يتم اختيار شيء"))
                else unzip(f, Fs.freeName(f.parentFile!!, folder.name), only.map { it.name }.toSet(), only.sumOf { it.size.coerceAtLeast(0) })
            }
            .setNegativeButton(t("Cancel", "إلغاء"), null).show()
    }

    private fun unzip(f: File, dest: File, only: Set<String>?, total: Long) {
        val (d, set) = progress(t("Extracting", "جارٍ الفك"))
        val tot = total.coerceAtLeast(1)
        Thread {
            val n = try { Zip.extract(f, dest, only) { name, done -> set("$name · ${done.human()}", (done * 100 / tot).toInt().coerceAtMost(100)) } } catch (e: Exception) { -1 }
            main.post {
                d.dismiss()
                if (n < 0) toast(t("Could not extract — the zip may be damaged", "تعذّر الفك — قد يكون الملف تالفًا"))
                else { toast(t("Extracted $n files ✓", "تم فك $n ملف ✓")); load(dest) }
            }
        }.start()
    }

    private fun storage() {
        try {
            val st = StatFs(dir.absolutePath)
            storageTv.text = t("Free ${st.availableBytes.human()} of ${st.totalBytes.human()}", "متاح ${st.availableBytes.human()} من ${st.totalBytes.human()}")
        } catch (_: Exception) { storageTv.text = "" }
    }

    private fun tap(f: File) {
        if (sel.isNotEmpty()) { toggle(f); return }
        if (f.isDirectory) load(f) else openFile(f)
    }

    private fun toggle(f: File) {
        if (!sel.remove(f)) sel.add(f)
        adapter.notifyDataSetChanged(); refreshBars()
    }

    private fun refreshBars() {
        selBar.gone(sel.isEmpty())
        selCount.text = t("${sel.size} selected", "تم تحديد ${sel.size}")
        if (::copyTabAct.isInitialized) {
            copyTabAct.gone(tabs.size < 2)
            moveTabAct.gone(tabs.size < 2)
        }
        pasteBar.gone(clip.isEmpty())
        pasteTv.text = if (clipMove) t("Move ${clip.size} items", "نقل ${clip.size} عنصر") else t("Copy ${clip.size} items", "نسخ ${clip.size} عنصر")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            !built -> super.onBackPressed()
            sel.isNotEmpty() -> { sel.clear(); adapter.notifyDataSetChanged(); refreshBars() }
            searching != null -> load(dir, keep = true)
            dir.absolutePath != Fs.root.absolutePath && dir.parentFile?.canRead() == true -> load(dir.parentFile!!, select = dir.absolutePath)
            else -> super.onBackPressed()
        }
    }

    // ------------------------------------------------------------------ actions

    private fun newFolder() = ask(t("New folder name", "اسم المجلد الجديد")) { n ->
        val f = File(dir, Fs.cleanName(n))
        if (f.exists() || f.mkdirs()) load(dir, keep = true, select = f.absolutePath) else toast(t("Cannot create a folder here", "لا يمكن إنشاء مجلد هنا"))
    }

    private fun setClip(move: Boolean) {
        clip = sel.toList(); clipMove = move; sel.clear()
        adapter.notifyDataSetChanged(); refreshBars()
        toast(t("Open the destination folder, then tap Paste", "افتح المجلد الهدف ثم اضغط لصق"))
    }

    private fun paste() {
        val src = clip; val move = clipMove; val to = dir
        clip = emptyList(); refreshBars()
        startTransferWithConflicts(src, to, move)
    }

    private fun transferToOtherTab(move: Boolean) {
        if (tabs.size < 2 || sel.isEmpty()) return
        val src = sel.toList()
        val others = tabs.indices.filter { it != activeTab }
        if (others.size == 1) {
            val dst = tabs[others[0]].dir
            sel.clear(); refreshBars(); adapter.notifyDataSetChanged()
            startTransferWithConflicts(src, dst, move)
        } else {
            val labels = others.map { tabs[it].title }.toTypedArray()
            dialog().setTitle(if (move) t("Move to tab", "نقل إلى تبويب") else t("Copy to tab", "نسخ إلى تبويب"))
                .setItems(labels) { _, w ->
                    val dst = tabs[others[w]].dir
                    sel.clear(); refreshBars(); adapter.notifyDataSetChanged()
                    startTransferWithConflicts(src, dst, move)
                }.setNegativeButton(t("Cancel", "إلغاء"), null).show()
        }
    }

    private fun startTransferWithConflicts(src: List<File>, dstDir: File, move: Boolean) {
        val conflicts = src.filter { File(dstDir, it.name).exists() }
        if (conflicts.isEmpty()) {
            TransferService.enqueueCopyMove(this, src, dstDir, move)
            return
        }
        val map = HashMap<String, ConflictAction>()
        fun askAt(idx: Int) {
            if (idx >= conflicts.size) {
                TransferService.enqueueCopyMove(this, src, dstDir, move, map, ConflictAction.KEEP_BOTH)
                return
            }
            val item = conflicts[idx]
            val applyAll = CheckBox(this).apply {
                text = t("Apply to all (${conflicts.size - idx} remaining)", "تطبيق على الكل (${conflicts.size - idx} متبقٍ)")
                setTextColor(C.TEXT)
            }
            val msgTv = label(
                t("“${item.name}” already exists in ${dstDir.name}.", "«${item.name}» موجود بالفعل في ${dstDir.name}."),
                14f, C.TEXT
            ).apply { setPadding(0, 0, 0, dp(8)) }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), 0)
                addView(msgTv)
                if (conflicts.size - idx > 1) addView(applyAll)
            }
            fun choose(action: ConflictAction) {
                if (applyAll.isChecked) {
                    TransferService.enqueueCopyMove(this, src, dstDir, move, map, action)
                } else {
                    map[item.name] = action
                    askAt(idx + 1)
                }
            }
            dialog().setTitle(t("File conflict", "تعارض ملفات")).setView(box).setCancelable(false)
                .setPositiveButton(t("Overwrite", "استبدال")) { _, _ -> choose(ConflictAction.OVERWRITE) }
                .setNeutralButton(t("Keep both", "الاحتفاظ بالاثنين")) { _, _ -> choose(ConflictAction.KEEP_BOTH) }
                .setNegativeButton(t("Skip", "تخطي")) { _, _ -> choose(ConflictAction.SKIP) }
                .show()
        }
        askAt(0)
    }

    private fun rename() {
        if (sel.size > 1) {
            BatchRename.show(this, sel.toList()) {
                sel.clear(); refreshBars(); load(dir, keep = true)
            }
            return
        }
        val f = sel.singleOrNull() ?: run { toast(t("Select items to rename", "حدّد عناصر لإعادة التسمية")); return }
        ask(t("New name", "الاسم الجديد"), f.name) { n ->
            val to = File(f.parentFile, Fs.cleanName(n))
            if (to.exists()) toast(t("That name is taken", "الاسم مستخدم"))
            else if (f.renameTo(to)) load(dir, keep = true, select = to.absolutePath)
            else toast(t("Could not rename", "تعذّرت إعادة التسمية"))
        }
    }

    private fun delete() {
        val list = sel.toList()
        dialog().setTitle(t("Delete ${list.size} items?", "حذف ${list.size} عنصر؟"))
            .setMessage(t("They go to the Recycle bin for 30 days.", "ستنتقل إلى المحذوفات لمدة 30 يومًا."))
            .setPositiveButton(t("Recycle bin", "إلى المحذوفات")) { _, _ -> removeAll(list, true) }
            .setNeutralButton(t("Delete forever", "حذف نهائي")) { _, _ ->
                confirm(t("Delete forever?", "حذف نهائي؟"), t("This cannot be undone.", "لا يمكن التراجع عن هذا."), t("Delete", "حذف")) { removeAll(list, false) }
            }
            .setNegativeButton(t("Cancel", "إلغاء"), null).show()
    }

    private fun removeAll(list: List<File>, toBin: Boolean) {
        val (d, set) = progress(t("Deleting", "جارٍ الحذف"))
        Thread {
            var bad = 0
            list.forEachIndexed { i, f ->
                set(f.name, i * 100 / list.size)
                val ok = if (toBin) Trash.put(f) else f.deleteRecursively()
                if (!ok) bad++
            }
            main.post {
                d.dismiss()
                toast(if (bad > 0) t("$bad items could not be deleted", "تعذّر حذف $bad عنصر") else t("Done ✓", "تم ✓"))
                load(dir, keep = true)
            }
        }.start()
    }

    private fun sendWifi() {
        startActivity(Intent(this, ShareActivity::class.java).putStringArrayListExtra("paths", ArrayList(sel.map { it.absolutePath })))
        sel.clear(); refreshBars(); adapter.notifyDataSetChanged()
    }

    private fun toVault() {
        val fs = sel.filter { it.isFile }
        if (fs.isEmpty()) { toast(t("Select files (not folders) for the Vault", "حدّد ملفات (وليس مجلدات) للخزنة")); return }
        startActivity(Intent(this, VaultActivity::class.java).putStringArrayListExtra("add", ArrayList(fs.map { it.absolutePath })))
        sel.clear(); refreshBars(); adapter.notifyDataSetChanged()
    }

    private fun details() {
        val fs = sel.toList()
        if (fs.size == 1 && fs[0].isFile) {
            Inspector.show(this, fs[0])
            return
        }
        val (d, set) = progress(t("Details", "التفاصيل"))
        Thread {
            val size = fs.sumOf { Fs.sizeOf(it) }; val count = fs.sumOf { Fs.countIn(it) }
            val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            val msg = if (fs.size == 1) {
                val f = fs[0]
                "${f.absolutePath}\n\n" + t("Size", "الحجم") + ": ${size.human()}\n" +
                    (if (f.isDirectory) t("Files", "الملفات") + ": $count\n" else t("Type", "النوع") + ": ${Fs.mime(f)}\n") +
                    t("Modified", "آخر تعديل") + ": ${df.format(Date(f.lastModified()))}"
            } else t("${fs.size} items · $count files\nTotal ${size.human()}", "${fs.size} عنصر · $count ملف\nالمجموع ${size.human()}")
            set("", -1)
            main.post { d.dismiss(); dialog().setTitle(if (fs.size == 1) fs[0].name else t("Details", "التفاصيل")).setMessage(msg).setPositiveButton(t("OK", "موافق"), null).show() }
        }.start()
    }

    private fun search() = ask(t("Search in this folder", "بحث في هذا المجلد")) { q ->
        val from = dir
        val (d, set) = progress(t("Searching…", "جارٍ البحث…"))
        Thread {
            val res = ArrayList<File>(); var n = 0
            for (f in from.walkTopDown().onEnter { showHidden || !it.name.startsWith(".") || it == from }) {
                if (f != from && f.name.contains(q, true)) { res.add(f); if (res.size >= 3000) break }
                if (++n % 500 == 0) set(t("$n checked · ${res.size} found", "تم فحص $n · وُجد ${res.size}"), -1)
            }
            main.post {
                d.dismiss()
                showVirtual(t("🔍 “$q” · ${res.size} results", "🔍 «$q» · ${res.size} نتيجة"), sorted(res))
            }
        }.start()
    }

    private fun menu() {
        val sorts = arrayOf(t("Name", "الاسم"), t("Newest", "الأحدث"), t("Largest", "الأكبر"), t("Type", "النوع"))
        val opts = arrayOf(
            t("Sort: ", "الترتيب: ") + sorts[sort],
            if (showHidden) t("Hide hidden files", "إخفاء الملفات المخفية") else t("Show hidden files", "إظهار الملفات المخفية"),
            t("Storage map", "خريطة المساحة"),
            if (showSizes) t("Hide folder sizes", "إخفاء أحجام المجلدات") else t("Show folder sizes", "إظهار أحجام المجلدات"),
            t("Check for updates", "البحث عن تحديث"),
            t("About", "حول التطبيق"))
        dialog().setItems(opts) { _, w ->
            when (w) {
                0 -> dialog().setTitle(t("Sort by", "ترتيب حسب")).setSingleChoiceItems(sorts, sort) { dd, s -> sort = s; dd.dismiss(); load(dir, keep = true) }.show()
                1 -> { showHidden = !showHidden; load(dir, keep = true) }
                2 -> startActivity(Intent(this, StorageActivity::class.java))
                3 -> { showSizes = !showSizes; if (!showSizes) dirSizes.clear(); load(dir, keep = true) }
                4 -> UpdatePrompt.checkNow(this)
                5 -> dialog().setTitle(t("Sahl Files", "سهل للملفات"))
                    .setMessage("v${BuildConfig.VERSION_NAME}\n\n" + t("File manager, cleaner, private vault and Wi-Fi sharing (works with LocalSend).\nPart of the Sahl apps family.",
                        "مدير ملفات ومنظّف وخزنة خاصة ومشاركة عبر الواي فاي (يعمل مع LocalSend).\nمن عائلة تطبيقات سهل."))
                    .setPositiveButton(t("OK", "موافق"), null).show()
            }
        }.show()
    }

    private fun recycleBin() {
        val (d, set) = progress(t("Recycle bin", "المحذوفات"))
        Thread {
            val its = Trash.items(); val total = its.sumOf { Fs.sizeOf(it.file) }
            set("", -1)
            main.post {
                d.dismiss()
                if (its.isEmpty()) { toast(t("The Recycle bin is empty", "سلة المحذوفات فارغة")); return@post }
                val names = its.map { "${Fs.icon(it.file)}  ${it.file.name.substringAfter('_')}\n     ${it.from.removePrefix(Fs.root.absolutePath).substringBeforeLast('/')}" }.toTypedArray()
                dialog().setTitle(t("Recycle bin · ${total.human()}", "المحذوفات · ${total.human()}"))
                    .setItems(names) { _, i ->
                        val it = its[i]
                        dialog().setTitle(it.file.name.substringAfter('_'))
                            .setPositiveButton(t("Restore", "استعادة")) { _, _ ->
                                val (rd, _) = progress(t("Restoring", "جارٍ الاستعادة"))
                                Thread {
                                    val ok = Trash.restore(it)
                                    main.post {
                                        rd.dismiss()
                                        toast(if (ok) t("Restored ✓", "تمت الاستعادة ✓") else t("Could not restore", "تعذّرت الاستعادة"))
                                        load(dir, keep = true)
                                    }
                                }.start()
                            }
                            .setNeutralButton(t("Delete forever", "حذف نهائي")) { _, _ -> Thread { Trash.purge(it) }.start() }
                            .setNegativeButton(t("Cancel", "إلغاء"), null).show()
                    }
                    .setNeutralButton(t("Empty bin", "إفراغ")) { _, _ ->
                        confirm(t("Empty the Recycle bin?", "إفراغ المحذوفات؟"), t("Frees ${total.human()}. This cannot be undone.", "سيُحرّر ${total.human()}. لا يمكن التراجع."), t("Empty", "إفراغ")) {
                            Thread { Trash.emptyAll(); main.post { toast(t("Emptied ✓", "تم الإفراغ ✓")) } }.start()
                        }
                    }
                    .setNegativeButton(t("Close", "إغلاق"), null).show()
            }
        }.start()
    }

    // ------------------------------------------------------------------ rows

    private class Holder(val ic: ImageView, val img: ImageView, val name: TextView, val sub: TextView, val check: TextView)

    private inner class Adapter : BaseAdapter() {
        private val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
        private val selBg by lazy { round(C.SEL, 14) }
        var favSet: Set<String> = emptySet()
        override fun notifyDataSetChanged() { favSet = favs; super.notifyDataSetChanged() }
        override fun getCount() = items.size
        override fun getItem(p: Int) = items[p]
        override fun getItemId(p: Int) = p.toLong()

        override fun getView(p: Int, convert: View?, parent: ViewGroup?): View {
            val row: LinearLayout
            val h: Holder
            if (convert is LinearLayout && convert.tag is Holder) {
                row = convert
                h = convert.tag as Holder
            } else {
                val ic = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.CENTER_INSIDE }
                val img = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = round(C.CARD, 12) }
                val name = label("", 15f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
                val sub = label("", 12f, C.SUB).apply { maxLines = 1 }
                val check = label("", 18f, C.GREEN)
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    val frame = FrameLayout(this@MainActivity).apply {
                        background = round(C.CARD, 12)
                        addView(ic, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
                        addView(img, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    }
                    addView(frame, LinearLayout.LayoutParams(dp(46), dp(46)))
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0)
                        addView(name)
                        addView(sub)
                    }, lp(0, WRAP_CONTENT, 1f))
                    addView(check)
                }
                h = Holder(ic, img, name, sub, check)
                row.tag = h
            }
            val f = items[p]
            val m = rowMeta[f.absolutePath] ?: buildMeta(f, df).also { rowMeta[f.absolutePath] = it }
            h.name.text = if (f.absolutePath in favSet) "★ " + f.name else f.name
            h.sub.text = when {
                searching != null -> f.parent?.removePrefix(Fs.root.absolutePath)?.ifEmpty { "/" } ?: ""
                m.isDir -> t("${m.count} items", "${m.count} عنصر") +
                    (if (showSizes) " · " + (dirSizes[f.absolutePath]?.human() ?: "…") else "") + " · " + m.dateStr
                else -> m.size.human() + " · " + m.dateStr
            }
            val on = f in sel
            h.check.text = if (on) "✔" else ""
            row.background = if (on) selBg else null
            h.ic.setImageResource(m.iconRes)
            h.img.setImageDrawable(null); h.img.visibility = View.INVISIBLE
            if (m.isThumb) {
                val key = f.absolutePath + m.mod
                h.img.setTag(R.id.thumb_key, key)
                val cached = thumbs.get(key)
                if (cached != null) { h.img.setImageBitmap(cached); h.img.visibility = View.VISIBLE }
                else thumbPool.execute {
                    if (h.img.getTag(R.id.thumb_key) != key) return@execute
                    val bmp = try {
                        if (Fs.isImage(f)) ThumbnailUtils.createImageThumbnail(f, Size(160, 160), null)
                        else ThumbnailUtils.createVideoThumbnail(f, Size(160, 160), null)
                    } catch (_: Exception) { null } ?: return@execute
                    thumbs.put(key, bmp)
                    main.post { if (h.img.getTag(R.id.thumb_key) == key) { h.img.setImageBitmap(bmp); h.img.visibility = View.VISIBLE } }
                }
            } else h.img.setTag(R.id.thumb_key, null)
            return row
        }
    }


    companion object {
        /** A ready list of files to show (from the Storage map). */
        @Volatile var virtual: Pair<String, List<File>>? = null
    }
}

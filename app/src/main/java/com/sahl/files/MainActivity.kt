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
import java.util.concurrent.atomic.AtomicLong

/**
 * Sahl Files — the phone file manager.
 * Tap opens, long-press selects. Selected items can be copied, moved, renamed, shared,
 * sent over Wi-Fi (Sahl Share / LocalSend), locked in the Vault or moved to the Recycle bin.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private val thumbs = object : LruCache<String, Bitmap>(10 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val thumbPool = Executors.newFixedThreadPool(3)
    private val ioPool = Executors.newSingleThreadExecutor()
    private val loadGen = AtomicLong(0)
    private class RowMeta(val isDir: Boolean, val size: Long, val mod: Long, val count: Int, val iconRes: Int, val isThumb: Boolean, val dateStr: String)
    private val rowMeta = LruCache<String, RowMeta>(2000)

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
    private lateinit var transferPauseBtn: ImageView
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
    private var viewingRecent = false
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
        val appCtx = applicationContext
        ioPool.execute {
            if (!Vault.unlocked) Vault.purgeOpenCache(appCtx)
            Zip.purgePreviewCache(appCtx)
        }
        if (b != null) {
            val savedTabs = b.getStringArrayList("tabs")
            if (!savedTabs.isNullOrEmpty()) {
                tabs.clear()
                savedTabs.forEach { p -> val d = File(p); tabs.add(Tab(d, tabLabel(d))) }
                activeTab = b.getInt("activeTab", 0).coerceIn(0, tabs.lastIndex)
                dir = tabs[activeTab].dir
            }
        }
        intent.getStringExtra("path")?.let { dir = File(it) }
        if (activeTab in tabs.indices) {
            tabs[activeTab].dir = dir
            tabs[activeTab].title = tabLabel(dir)
        }
        pendingSelect = intent.getStringExtra("select")
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addDataScheme("file")
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(mediaRx, f, Context.RECEIVER_EXPORTED)
        else registerReceiver(mediaRx, f)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList("tabs", ArrayList(tabs.map { it.dir.absolutePath }))
        outState.putInt("activeTab", activeTab)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        SahlUi.onConfigurationChanged(this)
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
        i.getStringExtra("path")?.let { savePos(); dir = File(it); searching = null; viewingRecent = false; pendingSelect = i.getStringExtra("select") }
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
        if (v != null) showVirtual(v.first, v.second)
        else if (searching == null) { val sel0 = pendingSelect; pendingSelect = null; load(dir, keep = true, select = sel0) }
        UpdatePrompt.checkOnStart(this)
    }

    override fun onDestroy() {
        loadGen.incrementAndGet()
        try { unregisterReceiver(mediaRx) } catch (_: Exception) {}
        super.onDestroy()
        thumbs.evictAll()
        thumbPool.shutdownNow()
        ioPool.shutdownNow()
    }

    // ------------------------------------------------------------------ permission

    private fun showPermission() {
        val iconBadge = FrameLayout(this).apply {
            background = round(C.CARD, 24, C.LINE)
            addView(SahlUi.iconView(this@MainActivity, R.drawable.ic_sahl_folder, 48, C.GREEN),
                FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            addView(iconBadge, LinearLayout.LayoutParams(dp(88), dp(88)))
            addView(label(t("Sahl Files", "سهل للملفات"), 26f, C.TEXT, true).apply { gravity = Gravity.CENTER }, lp().margins(this@MainActivity, tp = 16))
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
        transferPauseBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_sahl_pause); setColorFilter(C.TEXT)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val p = dp(8); setPadding(p, p, p, p)
            background = ripple(null)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { TransferService.togglePause(this@MainActivity) }
        }
        val transferCancelBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_sahl_close); setColorFilter(C.RED)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val p = dp(8); setPadding(p, p, p, p)
            background = ripple(null)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { TransferService.cancelCurrent(this@MainActivity) }
        }
        transferBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = round(C.CARD, 14, C.LINE); setPadding(dp(12), dp(8), dp(12), dp(8))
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
            background = round(C.SEL, 14, C.LINE); setPadding(dp(14), dp(6), dp(8), dp(6))
            addView(pasteTv, lp(0, WRAP_CONTENT, 1f))
            addView(button(t("Paste here", "لصق هنا")) { paste() })
            addView(iconResBtn(R.drawable.ic_sahl_close, C.TEXT) { clip = emptyList(); refreshBars() })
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
        act(R.drawable.ic_sahl_check_all, t("All", "الكل"), C.GREEN) { sel.addAll(items); refreshBars(); adapter.notifyDataSetChanged() }
        act(R.drawable.ic_sahl_copy, t("Copy", "نسخ")) { setClip(false) }
        act(R.drawable.ic_sahl_move, t("Move", "نقل")) { setClip(true) }
        copyTabAct = act(R.drawable.ic_sahl_copy, t("Copy to tab", "نسخ لتبويب"), C.GREEN) { transferToOtherTab(false) }
        moveTabAct = act(R.drawable.ic_sahl_move, t("Move to tab", "نقل لتبويب"), C.GREEN) { transferToOtherTab(true) }
        act(R.drawable.ic_sahl_edit, t("Rename", "تسمية")) { rename() }
        act(R.drawable.ic_sahl_bin, t("Delete", "حذف")) { delete() }
        act(R.drawable.ic_sahl_share, t("Share", "مشاركة")) { Fs.share(this, sel.toList()) }
        act(R.drawable.ic_sahl_open_in, t("Open with", "فتح بواسطة")) {
            val f = sel.singleOrNull()?.takeIf { it.isFile }
            if (f == null) toast(t("Select one file", "حدّد ملفًا واحدًا")) else { sel.clear(); refreshBars(); adapter.notifyDataSetChanged(); Fs.open(this, f) }
        }
        act(R.drawable.ic_sahl_zip, t("Zip", "ضغط")) { zipSelected() }
        act(R.drawable.ic_sahl_star, t("Favourite", "مفضلة"), C.GOLD) { toggleFav() }
        act(R.drawable.ic_sahl_send, t("Send", "إرسال"), C.GREEN) { sendWifi() }
        act(R.drawable.ic_sahl_vault, t("Vault", "الخزنة"), C.GOLD) { toVault() }
        act(R.drawable.ic_sahl_info, t("Details", "تفاصيل"), C.SUB) { details() }
        selBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = round(C.CARD, 18, C.LINE)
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
            orientation = LinearLayout.HORIZONTAL; background = round(C.CARD, 22, C.LINE)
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
        navItem(R.drawable.ic_sahl_add, t("New", "جديد"), C.GREEN) { addMenu() }
        navItem(R.drawable.ic_sahl_cleaner, t("Cleaner", "التنظيف"), C.TEXT) { startActivity(Intent(this, CleanerActivity::class.java)) }
        navItem(R.drawable.ic_sahl_vault, t("Vault", "الخزنة"), C.GOLD) { startActivity(Intent(this, VaultActivity::class.java)) }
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
        background = ripple(round(C.CARD, 18, C.LINE))
        addView(ImageView(this@MainActivity).apply {
            setImageResource(iconRes); setColorFilter(tint)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })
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
        add(R.drawable.ic_sahl_phone, t("Phone", "الهاتف"), r)
        places.addView(chip(R.drawable.ic_sahl_recent, t("Recent", "الأخيرة")) { showRecent() }, lp(WRAP_CONTENT).margins(this, r = 8))
        for (p in favs.sorted()) {
            val f = File(p); if (!f.exists()) continue
            places.addView(chip(R.drawable.ic_sahl_star, f.name, C.GOLD) { if (f.isDirectory) load(f) else openFile(f) }.apply {
                setOnLongClickListener {
                    confirm(t("Remove from favourites?", "إزالة من المفضلة؟"), f.name, t("Remove", "إزالة"), destructive = true) { favs = favs - p; buildPlaces() }; true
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
                background = ripple(round(if (on) C.GREEN else C.CARD, 16, if (on) 0 else C.LINE))
                setPaddingRelative(dp(12), dp(5), dp(if (tabs.size > 1) 6 else 12), dp(5))
                addView(label(tab.title, 12f, if (on) Color.WHITE else C.TEXT, on).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                })
                if (tabs.size > 1) {
                    addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_sahl_close)
                        setColorFilter(if (on) Color.WHITE else C.SUB)
                        scaleType = ImageView.ScaleType.CENTER_INSIDE
                        setPaddingRelative(dp(6), dp(2), dp(2), dp(2))
                        setOnClickListener { closeTab(idx) }
                    }, LinearLayout.LayoutParams(dp(22), dp(20)))
                }
                setOnClickListener { if (!on) switchTab(idx) }
            }
            tabBar.addView(pill, lp(WRAP_CONTENT).margins(this, r = 6))
        }
        if (tabs.size < 4) {
            tabBar.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_sahl_add)
                setColorFilter(C.GREEN)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                background = ripple(round(C.CARD, 16, C.LINE))
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener { openInNewTab(Fs.root) }
            }, LinearLayout.LayoutParams(dp(36), dp(28)))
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
                background = ripple(round(C.CARD, 14, C.LINE))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_sahl_sd); setColorFilter(C.GOLD)
                    }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) })
                    addView(label(v.getDescription(this@MainActivity), 13f, C.TEXT, true).apply {
                        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    }, lp(0, WRAP_CONTENT, 1f))
                    addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_sahl_eject); setColorFilter(C.SUB)
                        scaleType = ImageView.ScaleType.CENTER_INSIDE
                        setPaddingRelative(dp(8), dp(2), dp(2), dp(2))
                        setOnClickListener {
                            try { startActivity(Intent(Settings.ACTION_MEMORY_CARD_SETTINGS)) }
                            catch (_: Exception) {
                                try { startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) } catch (_: Exception) {}
                            }
                        }
                    }, LinearLayout.LayoutParams(dp(26), dp(22)))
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
                       else if (st.speedBps > 0) TransferService.formatSpeedEta(st.speedBps, st.etaSec)
                       else "${st.done.human()} / ${st.total.human()}"
        transferSub.text = (if (st.fileName.isNotEmpty()) "${st.fileName} · " else "") + "$pct% · $speedStr"
        transferPauseBtn.setImageResource(if (st.paused) R.drawable.ic_sahl_play else R.drawable.ic_sahl_pause)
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
        viewingRecent = false
        val target = if (d.isDirectory) d else Fs.root
        val gen = loadGen.incrementAndGet()
        ioPool.execute {
            if (loadGen.get() != gen) return@execute
            val all = (target.listFiles() ?: emptyArray()).filter { showHidden || !it.name.startsWith(".") }
            val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
            for (f in all) rowMeta.put(f.absolutePath, buildMeta(f, df))
            val s = sorted(all)
            if (loadGen.get() != gen) return@execute
            main.post {
                if (isFinishing || loadGen.get() != gen) return@post
                dir = target; items = s
                if (activeTab in tabs.indices) {
                    tabs[activeTab].dir = target
                    tabs[activeTab].title = tabLabel(target)
                    refreshTabs()
                }
                if (!keep) sel.clear()
                adapter.notifyDataSetChanged()
                val rel = target.absolutePath.removePrefix(Fs.root.absolutePath).trim('/')
                pathTv.text = (listOf(t("Phone", "الهاتف")) + rel.split('/').filter { it.isNotEmpty() }).joinToString(" / ")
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
        }
    }

    /** Reloads what is on screen (pull down, or the refresh button). */
    private fun refresh() {
        val s = searching
        when {
            s == null -> { dirSizes.keys.removeAll { it.startsWith(dir.absolutePath) }; buildPlaces(); buildStorageCards(); load(dir, keep = true) }
            viewingRecent -> { showRecent(); swipe.isRefreshing = false }
            else -> {
                val snap = items.toList()
                ioPool.execute {
                    val kept = snap.filter { it.exists() }
                    main.post { if (!isFinishing) { items = kept; adapter.notifyDataSetChanged(); swipe.isRefreshing = false } }
                }
            }
        }
    }

    // ------------------------------------------------------------------ new

    private fun addMenu() {
        if (searching != null) { toast(t("Open a folder first", "افتح مجلدًا أولًا")); return }
        SahlUi.sahlActionSheet(
            a = this,
            title = t("Add to this folder", "إضافة إلى هذا المجلد"),
            actions = listOf(
                SahlUi.SheetAction(t("New folder", "مجلد جديد"), R.drawable.ic_sahl_folder, tint = C.GREEN) { newFolder() },
                SahlUi.SheetAction(t("New text file", "ملف نصي جديد"), R.drawable.ic_sahl_edit, tint = C.TEXT) { newTextFile() },
                SahlUi.SheetAction(t("Add files from another app…", "إضافة ملفات من تطبيق آخر…"), R.drawable.ic_sahl_import, tint = C.GOLD) {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 11)
                }
            ),
            negativeText = t("Cancel", "إلغاء")
        )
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
            val added = ArrayList<File>()
            uris.forEachIndexed { i, u ->
                try {
                    var name = "file"
                    contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name }
                    val target = Fs.freeName(to, Fs.cleanName(name))
                    set("${i + 1}/${uris.size} · ${target.name}", i * 100 / uris.size)
                    contentResolver.openInputStream(u)!!.use { inp -> target.outputStream().use { inp.copyTo(it, 256 * 1024) } }
                    last = target
                    added.add(target)
                } catch (e: Exception) { bad++ }
            }
            if (added.isNotEmpty()) Fs.notifyMediaChanged(this, added)
            main.post {
                d.dismiss()
                toast(if (bad > 0) t("$bad files could not be added", "تعذّرت إضافة $bad ملف") else t("Added ${uris.size} files", "تمت إضافة ${uris.size} ملف"))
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

    private fun showVirtual(title: String, files: List<File>, isRecent: Boolean = false) {
        sizeJob++
        viewingRecent = isRecent
        searching = title; items = files; sel.clear()
        adapter.notifyDataSetChanged(); refreshBars()
        pathTv.text = title
        empty.text = t("Nothing here", "لا يوجد شيء"); empty.gone(items.isNotEmpty())
        if (items.isNotEmpty()) list.setSelection(0)
    }

    private fun showRecent() {
        val l = (prefs.getString("recent", "") ?: "").split('\n').filter { it.isNotEmpty() }.map { File(it) }.filter { it.exists() }
        showVirtual(t("Recent files", "الملفات الأخيرة"), l, isRecent = true)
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
        toast(if (ps.all { it in favs }) t("Added to favourites", "أُضيفت إلى المفضلة") else t("Removed from favourites", "أُزيلت من المفضلة"))
        sel.clear(); refreshBars(); adapter.notifyDataSetChanged(); buildPlaces()
    }

    // ------------------------------------------------------------------ zip

    private fun zipSelected() {
        val src = sel.toList()
        val base = if (src.size == 1) src[0].nameWithoutExtension.ifEmpty { src[0].name } else t("Archive", "ملفات")
        val nameEt = SahlUi.sahlInput(this, hint = t("Archive name", "اسم الأرشيف"), initial = base)
        val passEt = SahlUi.sahlInput(this, hint = t("Password (optional, AES-256)", "كلمة مرور (اختياري، AES-256)"), password = true)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(nameEt, lp())
            addView(passEt, lp().margins(this@MainActivity, tp = 10))
        }
        SahlUi.sahlDialog(
            a = this,
            title = t("Create ZIP", "إنشاء ملف مضغوط"),
            content = box,
            positiveText = t("Create", "إنشاء"),
            onPositive = {
                val n = nameEt.text.toString().trim().ifEmpty { base }
                val pwd = passEt.text.toString().ifEmpty { null }
                val target = Fs.freeName(dir, Fs.cleanName(n).removeSuffix(".zip") + ".zip")
                sel.clear(); refreshBars(); adapter.notifyDataSetChanged()
                TransferService.enqueueCompress(this, src, target, pwd)
                toast(t("Compressing in background…", "جارٍ الضغط في الخلفية…"))
            },
            negativeText = t("Cancel", "إلغاء")
        )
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
            val actions = others.map { tabIdx ->
                SahlUi.SheetAction(tabs[tabIdx].title, R.drawable.ic_sahl_folder, tint = C.GREEN) {
                    val dst = tabs[tabIdx].dir
                    sel.clear(); refreshBars(); adapter.notifyDataSetChanged()
                    startTransferWithConflicts(src, dst, move)
                }
            }
            SahlUi.sahlActionSheet(
                a = this,
                title = if (move) t("Move to tab", "نقل إلى تبويب") else t("Copy to tab", "نسخ إلى تبويب"),
                actions = actions,
                negativeText = t("Cancel", "إلغاء")
            )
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
            val applyAll = SahlUi.SahlToggleRow(
                this,
                t("Apply to all (${conflicts.size - idx} remaining)", "تطبيق على الكل (${conflicts.size - idx} متبقٍ)"),
                false
            )
            val msgTv = label(
                t("“${item.name}” already exists in ${dstDir.name}.", "«${item.name}» موجود بالفعل في ${dstDir.name}."),
                14f, C.TEXT
            ).apply { setPadding(0, 0, 0, dp(8)) }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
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
            SahlUi.sahlDialog(
                a = this,
                title = t("File conflict", "تعارض ملفات"),
                content = box,
                positiveText = t("Overwrite", "استبدال"),
                onPositive = { choose(ConflictAction.OVERWRITE) },
                neutralText = t("Keep both", "الاحتفاظ بالاثنين"),
                onNeutral = { choose(ConflictAction.KEEP_BOTH) },
                negativeText = t("Skip", "تخطي"),
                onNegative = { choose(ConflictAction.SKIP) },
                cancelable = false
            )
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
            else if (f.renameTo(to)) {
                Fs.notifyMediaChanged(this, listOf(f, to))
                load(dir, keep = true, select = to.absolutePath)
            } else toast(t("Could not rename", "تعذّرت إعادة التسمية"))
        }
    }

    private fun delete() {
        val list = sel.toList()
        SahlUi.sahlDialog(
            a = this,
            title = t("Delete ${list.size} items?", "حذف ${list.size} عنصر؟"),
            message = t("They go to the Recycle bin for 30 days.", "ستنتقل إلى المحذوفات لمدة 30 يومًا."),
            positiveText = t("Recycle bin", "إلى المحذوفات"),
            onPositive = { removeAll(list, true) },
            neutralText = t("Delete forever", "حذف نهائي"),
            onNeutral = {
                confirm(t("Delete forever?", "حذف نهائي؟"), t("This cannot be undone.", "لا يمكن التراجع عن هذا."), t("Delete", "حذف"), destructive = true) { removeAll(list, false) }
            },
            negativeText = t("Cancel", "إلغاء")
        )
    }

    private fun removeAll(list: List<File>, toBin: Boolean) {
        val (d, set) = progress(t("Deleting", "جارٍ الحذف"))
        Thread {
            var bad = 0
            val removed = ArrayList<File>()
            list.forEachIndexed { i, f ->
                set(f.name, i * 100 / list.size)
                val ok = if (toBin) Trash.put(f) else f.deleteRecursively()
                if (ok) removed.add(f) else bad++
            }
            if (removed.isNotEmpty()) Fs.notifyMediaChanged(this, removed)
            main.post {
                d.dismiss()
                toast(if (bad > 0) t("$bad items could not be deleted", "تعذّر حذف $bad عنصر") else t("Done", "تم"))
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
            main.post {
                d.dismiss()
                SahlUi.sahlDialog(
                    a = this,
                    title = if (fs.size == 1) fs[0].name else t("Details", "التفاصيل"),
                    message = msg,
                    positiveText = t("OK", "موافق")
                )
            }
        }.start()
    }

    private fun search() = ask(t("Search in this folder", "بحث في هذا المجلد")) { q ->
        val from = dir
        val gen = loadGen.incrementAndGet()
        val (d, set) = progress(t("Searching…", "جارٍ البحث…"))
        ioPool.execute {
            val res = ArrayList<File>(); var n = 0
            val visited = HashSet<String>()
            for (f in from.walkTopDown().onEnter { dirEntry ->
                if (loadGen.get() != gen) false
                else if (dirEntry != from && (Fs.isSymlink(dirEntry) || (!showHidden && dirEntry.name.startsWith(".")))) false
                else visited.add(try { dirEntry.canonicalPath } catch (_: Exception) { dirEntry.absolutePath })
            }) {
                if (loadGen.get() != gen) break
                if (f != from && f.name.contains(q, true)) { res.add(f); if (res.size >= 3000) break }
                if (++n % 500 == 0) set(t("$n checked · ${res.size} found", "تم فحص $n · وُجد ${res.size}"), -1)
            }
            val sortedRes = if (loadGen.get() == gen) sorted(res) else emptyList()
            main.post {
                try { d.dismiss() } catch (_: Exception) {}
                if (isFinishing || loadGen.get() != gen) return@post
                showVirtual(t("Search: “$q” · ${res.size} results", "بحث: «$q» · ${res.size} نتيجة"), sortedRes)
            }
        }
    }

    private fun menu() {
        val sorts = arrayOf(t("Name", "الاسم"), t("Newest", "الأحدث"), t("Largest", "الأكبر"), t("Type", "النوع"))
        SahlUi.sahlActionSheet(
            a = this,
            title = t("Options", "الخيارات"),
            actions = listOf(
                SahlUi.SheetAction(t("Sort: ", "الترتيب: ") + sorts[sort], R.drawable.ic_sahl_rules, tint = C.GREEN) {
                    SahlUi.sahlChoiceSheet(this, t("Sort by", "ترتيب حسب"), sorts, sort) { s ->
                        sort = s; load(dir, keep = true)
                    }
                },
                SahlUi.SheetAction(
                    if (showHidden) t("Hide hidden files", "إخفاء الملفات المخفية") else t("Show hidden files", "إظهار الملفات المخفية"),
                    R.drawable.ic_sahl_folder
                ) { showHidden = !showHidden; load(dir, keep = true) },
                SahlUi.SheetAction(t("Storage map", "خريطة المساحة"), R.drawable.ic_sahl_storage, tint = C.GOLD) {
                    startActivity(Intent(this, StorageActivity::class.java))
                },
                SahlUi.SheetAction(
                    if (showSizes) t("Hide folder sizes", "إخفاء أحجام المجلدات") else t("Show folder sizes", "إظهار أحجام المجلدات"),
                    R.drawable.ic_sahl_info
                ) { showSizes = !showSizes; if (!showSizes) dirSizes.clear(); load(dir, keep = true) },
                SahlUi.SheetAction(t("Settings", "الإعدادات"), R.drawable.ic_sahl_settings, tint = C.GREEN) {
                    startActivity(Intent(this, SettingsActivity::class.java))
                },
                SahlUi.SheetAction(t("Check for updates", "البحث عن تحديث"), R.drawable.ic_sahl_refresh) {
                    UpdatePrompt.checkNow(this)
                },
                SahlUi.SheetAction(t("About", "حول التطبيق"), R.drawable.ic_sahl_info, tint = C.SUB) {
                    SahlUi.sahlDialog(
                        a = this,
                        title = t("Sahl Files", "سهل للملفات"),
                        message = "v${BuildConfig.VERSION_NAME}\n\n" + t("File manager, cleaner, private vault and Wi-Fi sharing (works with LocalSend).\nPart of the Sahl apps family.",
                            "مدير ملفات ومنظّف وخزنة خاصة ومشاركة عبر الواي فاي (يعمل مع LocalSend).\nمن عائلة تطبيقات سهل."),
                        positiveText = t("OK", "موافق")
                    )
                }
            ),
            negativeText = t("Close", "إغلاق")
        )
    }

    private fun recycleBin() {
        val (d, set) = progress(t("Recycle bin", "المحذوفات"))
        Thread {
            val its = Trash.items(); val total = its.sumOf { Fs.sizeOf(it.file) }
            set("", -1)
            main.post {
                d.dismiss()
                if (its.isEmpty()) { toast(t("The Recycle bin is empty", "سلة المحذوفات فارغة")); return@post }
                val actions = its.map { item ->
                    SahlUi.SheetAction(
                        title = item.file.name.substringAfter('_'),
                        iconRes = Fs.iconRes(item.file),
                        subtitle = item.from.removePrefix(Fs.root.absolutePath).substringBeforeLast('/'),
                        tint = if (item.file.isDirectory) C.GREEN else C.TEXT
                    ) {
                        SahlUi.sahlDialog(
                            a = this,
                            title = item.file.name.substringAfter('_'),
                            message = item.from.removePrefix(Fs.root.absolutePath),
                            positiveText = t("Restore", "استعادة"),
                            onPositive = {
                                val (rd, _) = progress(t("Restoring", "جارٍ الاستعادة"))
                                Thread {
                                    val restored = Trash.restoreWithResult(item)
                                    if (restored != null) Fs.notifyMediaChanged(this, listOf(restored))
                                    main.post {
                                        rd.dismiss()
                                        toast(if (restored != null) t("Restored", "تمت الاستعادة") else t("Could not restore", "تعذّرت الاستعادة"))
                                        load(dir, keep = true)
                                    }
                                }.start()
                            },
                            neutralText = t("Delete forever", "حذف نهائي"),
                            onNeutral = { Thread { Trash.purge(item) }.start() },
                            negativeText = t("Cancel", "إلغاء")
                        )
                    }
                }
                SahlUi.sahlActionSheet(
                    a = this,
                    title = t("Recycle bin · ${total.human()}", "المحذوفات · ${total.human()}"),
                    actions = actions,
                    neutralText = t("Empty bin", "إفراغ"),
                    onNeutral = {
                        confirm(t("Empty the Recycle bin?", "إفراغ المحذوفات؟"), t("Frees ${total.human()}. This cannot be undone.", "سيُحرّر ${total.human()}. لا يمكن التراجع."), t("Empty", "إفراغ"), destructive = true) {
                            Thread { Trash.emptyAll(); main.post { toast(t("Emptied", "تم الإفراغ")) } }.start()
                        }
                    },
                    negativeText = t("Close", "إغلاق")
                )
            }
        }.start()
    }

    // ------------------------------------------------------------------ rows

    private class Holder(val ic: ImageView, val img: ImageView, val star: ImageView, val name: TextView, val sub: TextView, val check: ImageView)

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
                val star = SahlUi.iconView(this@MainActivity, R.drawable.ic_sahl_star, 14, C.GOLD).apply { gone(true) }
                val name = label("", 15f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
                val sub = label("", 12f, C.SUB).apply { maxLines = 1 }
                val check = SahlUi.iconView(this@MainActivity, R.drawable.ic_sahl_check, 20, C.GREEN).apply { gone(true) }
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    val frame = FrameLayout(this@MainActivity).apply {
                        background = round(C.CARD, 12, C.LINE)
                        addView(ic, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
                        addView(img, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    }
                    addView(frame, LinearLayout.LayoutParams(dp(46), dp(46)))
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(14), 0, 0, 0)
                        addView(LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                            addView(star, LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(5) })
                            addView(name, lp(0, WRAP_CONTENT, 1f))
                        })
                        addView(sub)
                    }, lp(0, WRAP_CONTENT, 1f))
                    addView(check, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) })
                }
                h = Holder(ic, img, star, name, sub, check)
                row.tag = h
            }
            val f = items[p]
            val cached = rowMeta.get(f.absolutePath)
            val m = cached ?: RowMeta(false, 0L, 0L, 0, Fs.iconRes(f), Fs.isImage(f) || Fs.isVideo(f), "").also {
                ioPool.execute {
                    val real = buildMeta(f, df)
                    rowMeta.put(f.absolutePath, real)
                    main.post { if (!isFinishing) adapter.notifyDataSetChanged() }
                }
            }
            h.star.gone(f.absolutePath !in favSet)
            h.name.text = f.name
            h.sub.text = when {
                searching != null -> f.parent?.removePrefix(Fs.root.absolutePath)?.ifEmpty { "/" } ?: ""
                cached == null -> "…"
                m.isDir -> countLabel(m.count, "item", "items", "عنصر واحد", "عنصران", "عناصر", "عنصرًا") +
                    (if (showSizes) " · " + (dirSizes[f.absolutePath]?.human() ?: "…") else "") + " · " + m.dateStr
                else -> m.size.human() + " · " + m.dateStr
            }
            val on = f in sel
            h.check.gone(!on)
            row.background = if (on) selBg else null
            h.ic.setImageResource(m.iconRes)
            h.ic.setColorFilter(if (m.isDir) C.GREEN else C.TEXT)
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

package com.sahl.files

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Sahl Share — replaces LocalSend. Sends to / receives from LocalSend on any device,
 * other phones with Sahl Files, and any browser (address + code).
 */
class ShareActivity : Activity(), Lan.Events {
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("share", 0) }
    private var items: List<Lan.Item> = emptyList()
    private var text: String? = null
    private var lastQrUrl: String? = null

    private lateinit var meTv: TextView
    private lateinit var webTv: TextView
    private lateinit var qrIv: ImageView
    private lateinit var sendTv: TextView
    private lateinit var peersBox: LinearLayout
    private lateinit var historyBox: LinearLayout
    private lateinit var statusTv: TextView
    private var recvDialog: Pair<Dialog, (String, Int) -> Unit>? = null
    private var asking: Dialog? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        C.init(this)
        if (intent.getBooleanExtra("stop", false)) { ShareService.stop(this); finish(); return }
        build()
        take(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        ShareService.start(this)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        SahlUi.onConfigurationChanged(this)
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        if (i.getBooleanExtra("stop", false)) { ShareService.stop(this); finish(); return }
        take(i)
    }

    override fun onResume() {
        super.onResume()
        ShareService.ui = this
        Lan.onPeers = { main.post { drawPeers() } }
        main.postDelayed({ refreshMe(); ShareService.inst?.discovery?.announce(); webShare() }, 600)
        drawPeers()
        ShareService.waiting.peek()?.let { ask(it) }
    }

    override fun onPause() {
        super.onPause()
        if (ShareService.ui === this) ShareService.ui = null
        Lan.onPeers = null
    }

    override fun onDestroy() {
        super.onDestroy()
        bg.shutdownNow()
        if (!isChangingConfigurations && !prefs.getBoolean("background", false) && ShareService.waiting.isEmpty()) ShareService.stop(this)
    }

    /** Files handed over by Sahl Files (paths) or by any app's Share menu (streams / text). */
    private fun take(i: Intent) {
        val paths = i.getStringArrayListExtra("paths")
        if (paths != null) {
            // Reject external apps trying to smuggle internal app-data paths via exported ShareActivity.
            val safePaths = paths.filter { Lan.isAllowedSharePath(this, it) }
            if (safePaths.isEmpty()) return
            text = null
            bg.execute {
                val loaded = Lan.fileItems(safePaths)
                main.post {
                    if (!isFinishing) {
                        items = loaded
                        text = null
                        refreshSend()
                    }
                }
            }
            return
        }
        val uris = ArrayList<Uri>()
        when (i.action) {
            Intent.ACTION_SEND -> {
                i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
                if (uris.isEmpty()) i.getStringExtra(Intent.EXTRA_TEXT)?.let {
                    text = it; items = emptyList(); refreshSend(); return
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
        }
        if (uris.isNotEmpty()) {
            val appCtx = applicationContext
            bg.execute {
                val loaded = uris.mapNotNull { Lan.uriItem(appCtx, it) }
                main.post {
                    if (!isFinishing) {
                        items = loaded
                        text = null
                        refreshSend()
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- layout

    private fun build() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(14), dp(20)) }

        // this phone
        val me = cardBox()
        meTv = label("", 16f, C.TEXT, true)
        statusTv = label("", 13f, C.SUB)
        val phoneBadge = FrameLayout(this).apply {
            background = round(C.SEL, 14)
            addView(SahlUi.iconView(this@ShareActivity, R.drawable.ic_sahl_phone, 24, C.GREEN),
                FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        }
        me.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(phoneBadge, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })
            addView(LinearLayout(this@ShareActivity).apply { orientation = LinearLayout.VERTICAL; addView(meTv); addView(statusTv) }, lp(0, WRAP_CONTENT, 1f))
            addView(iconResBtn(R.drawable.ic_sahl_edit, C.TEXT) {
                ask(t("Name shown to other devices", "الاسم الظاهر للأجهزة الأخرى"), Lan.alias(this@ShareActivity)) {
                    Lan.setAlias(this@ShareActivity, it); refreshMe(); ShareService.inst?.discovery?.announce()
                }
            })
        })
        me.addView(toggle(t("Keep receiving after I close this screen", "استمر في الاستلام بعد إغلاق هذه الشاشة"), "background"))
        me.addView(toggle(t("Accept files without asking", "قبول الملفات دون سؤال"), "quick"))
        col.addView(me, lp().margins(this, b = 12))

        // what to send
        val send = cardBox()
        send.addView(label(t("To send", "للإرسال"), 15f, C.GREEN, true))
        sendTv = label("", 14f, C.SUB).apply { setPadding(0, dp(4), 0, dp(8)) }
        send.addView(sendTv)
        send.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button(t("Files", "ملفات"), false) { pick() }, lp(0, WRAP_CONTENT, 1f).margins(this@ShareActivity, r = 6))
            addView(button(t("Text", "نص"), false) {
                ask(t("Message to send", "الرسالة")) {
                    text = it; items = emptyList()
                    ShareService.inst?.server?.sharedClip = it
                    refreshSend()
                }
            }, lp(0, WRAP_CONTENT, 1f).margins(this@ShareActivity, r = 6))
            addView(button(t("Clipboard", "الحافظة"), false) {
                val clip = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                if (clip.isEmpty()) toast(t("Clipboard is empty", "الحافظة فارغة"))
                else {
                    text = clip; items = emptyList()
                    ShareService.inst?.server?.sharedClip = clip
                    refreshSend()
                    toast(t("Clipboard ready to send", "الحافظة جاهزة للإرسال"))
                }
            }, lp(0, WRAP_CONTENT, 1f).margins(this@ShareActivity, r = 6))
            addView(button(t("Clear", "مسح"), false) { items = emptyList(); text = null; refreshSend() }, lp(0, WRAP_CONTENT, 0.8f))
        })
        col.addView(send, lp().margins(this, b = 12))

        // nearby
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPaddingRelative(dp(4), dp(6), 0, dp(4))
            addView(label(t("Nearby devices", "الأجهزة القريبة"), 16f, C.TEXT, true), lp(0, WRAP_CONTENT, 1f))
            addView(iconResBtn(R.drawable.ic_sahl_refresh, C.TEXT) { Lan.peers.clear(); drawPeers(); ShareService.inst?.discovery?.announce() })
            addView(iconResBtn(R.drawable.ic_sahl_search, C.TEXT) { scan() })
            addView(iconResBtn(R.drawable.ic_sahl_add, C.GREEN) { addByIp() })
        })
        peersBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(peersBox, lp().margins(this, b = 12))

        // browser
        val web = cardBox()
        web.addView(label(t("Browser file manager (PC, TV, iPhone…)", "إدارة الملفات من المتصفح (كمبيوتر، تلفاز، آيفون…)"), 15f, C.GREEN, true))
        qrIv = ImageView(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            gone(true)
        }
        webTv = label("", 15f, C.TEXT).apply { setPadding(0, dp(6), 0, dp(4)); setTextIsSelectable(true) }
        web.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(webTv, lp(0, WRAP_CONTENT, 1f))
            addView(qrIv, LinearLayout.LayoutParams(dp(140), dp(140)).margins(this@ShareActivity, l = 10, tp = 6, b = 4))
        })
        web.addView(label(t("Scan the QR code or open the address on the same Wi-Fi and type the code: browse, view, download, upload, rename and delete. The code changes every time Sahl Share starts.",
            "امسح رمز QR أو افتح العنوان على نفس شبكة الواي فاي واكتب الرمز: تصفّح وعرض وتنزيل ورفع وإعادة تسمية وحذف. يتغيّر الرمز في كل مرة يبدأ فيها سهل للمشاركة."), 13f, C.SUB))
        web.addView(toggle(t("Let the browser see all my files (off = Received folder only)", "السماح للمتصفح برؤية كل ملفاتي (عند الإيقاف: مجلد المستلمة فقط)"), "webfull"))
        col.addView(web, lp().margins(this, b = 12))

        // recent transfers
        val histCard = cardBox()
        histCard.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(label(t("Recent transfers", "التحويلات الأخيرة"), 15f, C.GREEN, true), lp(0, WRAP_CONTENT, 1f))
            addView(TextView(this@ShareActivity).apply {
                text = t("Clear", "مسح"); textSize = 13f; setTextColor(C.SUB); setPadding(dp(8), dp(4), dp(4), dp(4))
                SahlUi.applyFont(this, true)
                setOnClickListener { Lan.clearHistory(this@ShareActivity); drawHistory() }
            })
        })
        historyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, 0) }
        histCard.addView(historyBox)
        col.addView(histCard, lp().margins(this, b = 12))
        drawHistory()

        val openRecBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(11), dp(18), dp(11))
            background = ripple(round(Color.TRANSPARENT, 24, C.GREEN))
            isClickable = true
            addView(SahlUi.iconView(this@ShareActivity, R.drawable.ic_sahl_folder, 18, C.GREEN),
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            addView(label(t("Open received files", "فتح الملفات المستلمة"), 15f, C.GREEN, true))
            setOnClickListener {
                startActivity(Intent(this@ShareActivity, MainActivity::class.java).putExtra("path", Fs.received.apply { mkdirs() }.absolutePath).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        }
        col.addView(openRecBtn)
        col.addView(label(t("Works with the LocalSend app on Windows, Mac, Linux, iPhone and Android. Same Wi-Fi only; nothing goes through the internet.",
            "يعمل مع تطبيق LocalSend على ويندوز وماك ولينكس وآيفون وأندرويد. على نفس الواي فاي فقط؛ لا يمر شيء عبر الإنترنت."), 12f, C.SUB)
            .apply { setPadding(dp(6), dp(14), dp(6), 0); gravity = Gravity.CENTER })

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(t("Sahl Share", "سهل للمشاركة"), true))
            addView(ScrollView(this@ShareActivity).apply { addView(col) }, lp(h = 0, weight = 1f))
        }
        setContentView(root)
        root.applySafeInsets()
        refreshMe(); refreshSend()
    }

    private fun toggle(text: String, key: String) =
        SahlUi.SahlToggleRow(this, text, prefs.getBoolean(key, false)) { on ->
            prefs.edit().putBoolean(key, on).apply()
        }

    private fun refreshMe() {
        if (!::meTv.isInitialized) return
        meTv.text = Lan.alias(this)
        val ip = Lan.ip()
        statusTv.text = if (ip == "?") t("Not on Wi-Fi — connect to Wi-Fi or turn on hotspot", "غير متصل بالواي فاي — اتصل بشبكة أو شغّل نقطة الاتصال")
                        else t("Visible on Wi-Fi · $ip", "ظاهر على الواي فاي · $ip")
        val srv = ShareService.inst?.server
        val code = srv?.code ?: "…"
        webTv.text = if (ip == "?") "—" else "http://$ip:${Lan.PORT}\n" + t("Code: ", "الرمز: ") + code
        if (ip != "?" && srv != null) {
            val qrKey = "$ip:${Lan.PORT}:$code"
            if (qrKey != lastQrUrl) {
                lastQrUrl = qrKey
                val token = srv.mintQrToken()
                val url = "http://$ip:${Lan.PORT}/?t=$token"
                val sz = dp(140)
                bg.execute {
                    val bmp = makeQr(url, sz)
                    main.post {
                        if (!isFinishing && lastQrUrl == qrKey) {
                            if (bmp != null) {
                                qrIv.setImageBitmap(bmp)
                                qrIv.gone(false)
                            } else {
                                qrIv.gone(true)
                            }
                        }
                    }
                }
            }
        } else {
            lastQrUrl = null
            qrIv.gone(true)
        }
    }

    private fun makeQr(text: String, size: Int): Bitmap? = try {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) for (y in 0 until size) {
            bmp.setPixel(x, y, if (m.get(x, y)) Color.BLACK else Color.WHITE)
        }
        bmp
    } catch (_: Exception) { null }

    private fun drawHistory() {
        if (!::historyBox.isInitialized) return
        historyBox.removeAllViews()
        val list = Lan.history(this)
        if (list.isEmpty()) {
            historyBox.addView(label(t("No transfers yet.", "لا توجد تحويلات بعد."), 13f, C.SUB))
            return
        }
        val df = DateFormat.getTimeInstance(DateFormat.SHORT)
        for (h in list.take(8)) {
            val isOut = h.dir == "out"
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
                addView(SahlUi.iconView(
                    this@ShareActivity,
                    if (isOut) R.drawable.ic_sahl_upload else R.drawable.ic_sahl_download,
                    16,
                    if (isOut) C.GREEN else C.GOLD
                ), LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
                addView(label("${h.summary} · ${h.peer} · ${df.format(Date(h.at))}", 13f, C.TEXT), lp(0, WRAP_CONTENT, 1f))
                setOnClickListener {
                    if (h.path.isNotEmpty()) {
                        val f = File(h.path)
                        if (f.exists()) showInFolder(f)
                    }
                }
            }
            historyBox.addView(row)
        }
    }

    private fun refreshSend() {
        if (!::sendTv.isInitialized) return
        sendTv.text = when {
            text != null -> t("Message: ", "رسالة: ") + text!!.take(80)
            items.isEmpty() -> t("Nothing yet. Pick files or text, then tap a device below.", "لا شيء بعد. اختر ملفات أو نصًا ثم اضغط على جهاز بالأسفل.")
            items.size == 1 -> "${items[0].name} · ${items[0].size.human()}"
            else -> t("${items.size} files · ${items.sumOf { it.size }.human()}", "${items.size} ملف · ${items.sumOf { it.size }.human()}")
        }
        webShare()
    }

    private fun webShare() { ShareService.inst?.server?.webShare = items }

    private fun drawPeers() {
        if (!::peersBox.isInitialized) return
        peersBox.removeAllViews()
        val list = Lan.peers.values.sortedBy { it.alias.lowercase() }
        if (list.isEmpty()) {
            peersBox.addView(label(t("Looking… Open LocalSend or Sahl Share on the other device.\nNot showing? Tap Search to scan the network or Add to enter an address.",
                "جارٍ البحث… افتح LocalSend أو سهل للمشاركة على الجهاز الآخر.\nلا يظهر؟ اضغط البحث لفحص الشبكة أو الإضافة لإدخال عنوان."), 13f, C.SUB).apply { setPadding(dp(6), dp(8), dp(6), dp(8)) })
            return
        }
        for (p in list) peersBox.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = ripple(round(C.CARD, 16, C.LINE)); setPadding(dp(14), dp(12), dp(14), dp(12))
            val devIcon = FrameLayout(this@ShareActivity).apply {
                background = round(C.BG, 12)
                addView(SahlUi.iconView(this@ShareActivity, p.iconRes, 22, C.GREEN),
                    FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            }
            addView(devIcon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
            addView(LinearLayout(this@ShareActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(p.alias, 15f, C.TEXT, true)); addView(label(p.ip, 12f, C.SUB))
            }, lp(0, WRAP_CONTENT, 1f))
            addView(SahlUi.statusPill(this@ShareActivity, t("Send", "إرسال"), C.SEL, C.GREEN, R.drawable.ic_sahl_send),
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
            setOnClickListener { sendTo(p) }
        }, lp().margins(this, b = 8))
    }

    // ---------------------------------------------------------------- actions

    private fun pick() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 5)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != 5 || res != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) } ?: data.data?.let { uris.add(it) }
        Thread { val its = uris.mapNotNull { Lan.uriItem(this, it) }; main.post { items = its; text = null; refreshSend() } }.start()
    }

    private fun sendTo(p: Lan.Peer) {
        val msg = text
        if (msg == null && items.isEmpty()) { toast(t("Pick files or text first", "اختر ملفات أو نصًا أولًا")); return }
        val (d, set) = progress(t("Sending to ${p.alias}", "إرسال إلى ${p.alias}"))
        val its = items
        Thread {
            val result = if (msg != null) Lan.sendText(this, p, msg)
                else Lan.send(this, p, its) { name, done, total -> set("$name · ${done.human()} / ${total.human()}", if (done == 0L) -1 else (done * 100 / total).toInt()) }
            if (result.ok) {
                val summary = if (msg != null) t("Message: ", "رسالة: ") + msg.take(60) else if (its.size == 1) its[0].name else t("${its.size} files", "${its.size} ملف")
                val tot = if (msg != null) msg.length.toLong() else its.sumOf { it.size }
                Lan.recordHistory(this, "out", p.alias, summary, tot)
            }
            main.post {
                d.dismiss(); drawHistory()
                SahlUi.sahlDialog(this, message = result.message, positiveText = t("OK", "موافق"))
            }
        }.start()
    }

    private fun scan() {
        val (d, set) = progress(t("Searching this Wi-Fi", "البحث في شبكة الواي فاي"))
        set(t("Checking every address… a few seconds", "فحص كل العناوين… ثوانٍ قليلة"), -1)
        Thread { Lan.scan(this); main.post { d.dismiss(); drawPeers(); if (Lan.peers.isEmpty()) toast(t("No devices found", "لم يُعثر على أجهزة")) } }.start()
    }

    private fun addByIp() = ask(t("Device address (e.g. 192.168.1.20)", "عنوان الجهاز (مثل 192.168.1.20)")) { ip ->
        Thread { val p = Lan.probe(this, ip.trim(), 3000); main.post { if (p == null) toast(t("No LocalSend device at $ip", "لا يوجد جهاز LocalSend على $ip")) else drawPeers() } }.start()
    }

    // ---------------------------------------------------------------- events (on screen)

    override fun ask(r: Lan.Request) {
        if (asking?.isShowing == true) return
        val list = r.names.take(8).joinToString("\n") { "• $it" } + if (r.names.size > 8) "\n…" else ""
        asking = SahlUi.sahlDialog(
            a = this,
            title = t("${r.from} wants to send ${r.names.size} files (${r.total.human()})", "${r.from} يريد إرسال ${r.names.size} ملف (${r.total.human()})"),
            message = list,
            positiveText = t("Accept", "قبول"),
            onPositive = { ShareService.waiting.remove(r); r.answer(true) },
            negativeText = t("Decline", "رفض"),
            onNegative = { ShareService.waiting.remove(r); r.answer(false) },
            cancelable = false
        )
    }

    override fun progress(name: String, done: Long, total: Long) {
        main.post {
            val pd = recvDialog ?: progress(t("Receiving", "جارٍ الاستلام")).also { recvDialog = it }
            pd.second("$name · ${done.human()} / ${total.human()}", if (total > 0) (done * 100 / total).toInt() else -1)
        }
    }

    @Volatile private var lastFile: File? = null
    override fun received(f: File) { lastFile = f }

    private var doneDialog: Dialog? = null
    override fun finished(count: Int, from: String) {
        recvDialog?.first?.dismiss(); recvDialog = null
        doneDialog?.dismiss()
        doneDialog = SahlUi.sahlDialog(
            a = this,
            title = t("Received $count files", "تم استلام $count ملف"),
            message = t("From $from · saved in Download/Sahl Files", "من $from · محفوظة في التنزيلات/Sahl Files"),
            positiveText = if (count == 1) t("Open", "فتح") else t("Show files", "عرض الملفات"),
            onPositive = {
                val f = lastFile
                if (count == 1 && f != null && f.exists()) {
                    when {
                        Zip.isArchive(f) -> startActivity(Intent(this, ArchiveActivity::class.java).putExtra("path", f.absolutePath))
                        ViewerActivity.kind(f) == null -> Fs.open(this, f)
                        else -> startActivity(Intent(this, ViewerActivity::class.java).putExtra("path", f.absolutePath))
                    }
                } else showInFolder(f)
            },
            neutralText = if (count == 1) t("Show in folder", "عرض في المجلد") else null,
            onNeutral = if (count == 1) { _ -> showInFolder(lastFile) } else null,
            negativeText = t("Close", "إغلاق")
        )
        drawHistory()
    }

    private fun showInFolder(f: File?) {
        val dir = f?.parentFile?.takeIf { it.exists() } ?: Fs.received
        startActivity(Intent(this, MainActivity::class.java).putExtra("path", dir.absolutePath).putExtra("select", f?.absolutePath)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    override fun message(from: String, text: String) {
        SahlUi.sahlDialog(
            a = this,
            title = t("Message from $from", "رسالة من $from"),
            message = text,
            positiveText = t("Copy", "نسخ"),
            onPositive = {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("text", text))
                toast(t("Copied", "تم النسخ"))
            },
            negativeText = t("Close", "إغلاق")
        )
    }
}

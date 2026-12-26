package com.sahl.files

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/** The private Vault screen: unlock with fingerprint or PIN, add / open / restore / delete hidden files. */
class VaultActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private var pendingAdd: List<String> = emptyList()
    private var entries: List<Vault.Entry> = emptyList()
    private val adapter = Adapter()
    private var openingOther = false

    private fun lockAsync() {
        Vault.master = null
        val appCtx = applicationContext
        bg.execute { Vault.lock(appCtx) }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)   // no screenshots, hidden in recent apps
        C.init(this)
        pendingAdd = intent.getStringArrayListExtra("add") ?: emptyList()
        val timeout = Vault.autoLockMs(this)
        if (!Vault.unlocked || timeout == 0L || (Vault.backgroundedAt > 0L && System.currentTimeMillis() - Vault.backgroundedAt > timeout)) {
            lockAsync()
        }
        Vault.backgroundedAt = 0L
        if (!Vault.unlocked) Vault.purgeOpenCache(this)
        when {
            !Vault.isSetUp(this) -> setupScreen()
            Vault.unlocked -> opened()
            else -> lockedScreen()
        }
    }

    override fun onStop() {
        super.onStop()
        // leaving the app locks the vault immediately or after the configured timeout
        if (!openingOther && !isChangingConfigurations) {
            val timeout = Vault.autoLockMs(this)
            if (timeout == 0L) {
                lockAsync()
                finish()
            } else {
                Vault.backgroundedAt = System.currentTimeMillis()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val wasOther = openingOther
        openingOther = false
        if (!wasOther && Vault.unlocked && Vault.backgroundedAt > 0L) {
            val timeout = Vault.autoLockMs(this)
            if (timeout > 0L && System.currentTimeMillis() - Vault.backgroundedAt > timeout) {
                lockAsync()
                lockedScreen()
            }
            Vault.backgroundedAt = 0L
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        SahlUi.onConfigurationChanged(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!isChangingConfigurations && !openingOther) lockAsync()
        bg.shutdown()
    }

    // ---------------------------------------------------------------- setup & unlock

    private fun page(iconRes: Int, title: String, text: String, vararg buttons: View) {
        val iconBadge = android.widget.FrameLayout(this).apply {
            background = round(C.CARD, 24, C.LINE)
            addView(SahlUi.iconView(this@VaultActivity, iconRes, 44, C.GOLD),
                android.widget.FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            addView(iconBadge, LinearLayout.LayoutParams(dp(84), dp(84)))
            addView(label(title, 24f, C.TEXT, true).apply { gravity = Gravity.CENTER }, lp().margins(this@VaultActivity, tp = 16))
            addView(label(text, 14f, C.SUB).apply { gravity = Gravity.CENTER }, lp().margins(this@VaultActivity, tp = 8, b = 20))
            buttons.forEach { addView(it, lp(WRAP_CONTENT).margins(this@VaultActivity, b = 10)) }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(t("Vault", "الخزنة"), true))
            addView(box, lp(h = 0, weight = 1f))
        }
        setContentView(root)
        root.applySafeInsets()
    }

    private fun setupScreen() = page(R.drawable.ic_sahl_vault, t("Your private Vault", "خزنتك الخاصة"),
        t("Files you put here are encrypted on this phone and hidden from the gallery and other apps.\n\nChoose a PIN (at least 4 digits). If you forget it and fingerprint stops working, the files cannot be recovered — nobody can open them, not even us.",
          "الملفات التي تضعها هنا تُشفَّر على هذا الهاتف وتُخفى عن المعرض والتطبيقات الأخرى.\n\nاختر رمزًا سريًا (4 أرقام على الأقل). إذا نسيته وتعطّلت البصمة فلا يمكن استرجاع الملفات — لا أحد يستطيع فتحها، حتى نحن."),
        button(t("Create PIN", "إنشاء الرمز")) {
            ask(t("New PIN", "الرمز الجديد"), password = true, numeric = true) { p1 ->
                if (p1.length < 4) { toast(t("Use at least 4 digits", "استخدم 4 أرقام على الأقل")); return@ask }
                ask(t("Repeat the PIN", "أعد كتابة الرمز"), password = true, numeric = true) { p2 ->
                    if (p1 != p2) { toast(t("The PINs don't match", "الرمزان غير متطابقين")); return@ask }
                    val (d, _) = progress(t("Creating the Vault", "إنشاء الخزنة"))
                    Thread {
                        Vault.setup(this, p1)
                        main.post { d.dismiss(); offerBio() }
                    }.start()
                }
            }
        },
        button(t("Restore from backup", "استعادة من نسخة احتياطية"), primary = false) { pickRestoreBackup() })

    private fun canBio(): Boolean {
        val km = getSystemService(KeyguardManager::class.java)
        val bm = getSystemService(BiometricManager::class.java)
        return km.isDeviceSecure && bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun offerBio() {
        if (!canBio()) { opened(); return }
        SahlUi.sahlDialog(
            a = this,
            title = t("Unlock with fingerprint?", "الفتح بالبصمة؟"),
            message = t("You can still use the PIN any time.", "يمكنك دائمًا استخدام الرمز أيضًا."),
            positiveText = t("Yes", "نعم"),
            onPositive = { turnOnBio { opened() } },
            negativeText = t("Not now", "ليس الآن"),
            onNegative = { opened() },
            cancelable = false
        )
    }

    private fun promptCrypto(cipher: javax.crypto.Cipher, onOk: (javax.crypto.Cipher) -> Unit) {
        val p = BiometricPrompt.Builder(this)
            .setTitle(t("Unlock the Vault", "فتح الخزنة"))
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton(t("Use PIN", "استخدام الرمز"), mainExecutor) { _, _ -> openingOther = false }
            .build()
        openingOther = true
        p.authenticate(BiometricPrompt.CryptoObject(cipher), CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                openingOther = false
                val authed = result?.cryptoObject?.cipher ?: cipher
                onOk(authed)
            }
            override fun onAuthenticationError(code: Int, msg: CharSequence?) { openingOther = false }
        })
    }

    private fun turnOnBio(then: () -> Unit) {
        val cipher = Vault.prepareBioEncryptCipher()
        if (cipher == null) { toast(t("Set a strong biometric lock first", "فعّل قفل البصمة أولًا")); then(); return }
        promptCrypto(cipher) { authed ->
            toast(if (Vault.enableBio(this, authed)) t("Fingerprint unlock is on", "تم تفعيل الفتح بالبصمة") else t("Could not turn on fingerprint", "تعذّر تفعيل البصمة"))
            then()
        }
    }

    private fun lockedScreen() {
        val bio = Vault.bioEnabled(this) && canBio()
        val buttons = ArrayList<View>()
        if (bio) buttons.add(button(t("Unlock with fingerprint", "الفتح بالبصمة")) { bioUnlock() })
        buttons.add(button(t("Use PIN", "استخدام الرمز"), primary = !bio) { pinUnlock() })
        page(R.drawable.ic_sahl_vault, t("Vault is locked", "الخزنة مقفلة"), t("${pendingAdd.size.takeIf { it > 0 }?.let { "$it files are waiting to be added.\n" } ?: ""}Unlock to continue.",
            "${pendingAdd.size.takeIf { it > 0 }?.let { "$it ملف بانتظار الإضافة.\n" } ?: ""}افتح للمتابعة."), *buttons.toTypedArray())
        if (bio) bioUnlock()
    }

    private fun bioUnlock() {
        val cipher = Vault.prepareBioDecryptCipher(this)
        if (cipher == null) {
            toast(t("Fingerprint key updated — unlock with PIN once", "تم تحديث مفتاح البصمة — افتح بالرمز مرة واحدة"))
            return
        }
        promptCrypto(cipher) { authed ->
            if (Vault.unlockBio(this, authed)) opened()
            else toast(t("Fingerprint key changed — use the PIN", "تغيّر مفتاح البصمة — استخدم الرمز"))
        }
    }

    private fun pinUnlock() {
        val sec = Vault.remainingLockoutSec(this)
        if (sec > 0L) {
            toast(t("Too many tries — wait ${sec}s", "محاولات كثيرة — انتظر $sec ثانية"))
            return
        }
        ask(t("Vault PIN", "رمز الخزنة"), password = true, numeric = true) { pin ->
            val (d, _) = progress(t("Unlocking", "جارٍ الفتح"))
            Thread {
                val ok = Vault.unlockPin(this, pin)
                main.post {
                    d.dismiss()
                    if (ok) { Vault.resetFailures(this); opened() }
                    else {
                        Vault.recordFailure(this)
                        val waitSec = Vault.remainingLockoutSec(this)
                        if (waitSec > 0L) {
                            toast(t("Wrong PIN — locked for ${waitSec}s", "رمز خاطئ — مقفل لمدة $waitSec ثانية"))
                        } else {
                            toast(t("Wrong PIN", "رمز خاطئ"))
                        }
                    }
                }
            }.start()
        }
    }

    // ---------------------------------------------------------------- unlocked

    private lateinit var info: TextView
    private lateinit var listView: ListView

    private fun opened() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(topBar(t("Vault", "الخزنة"), true,
            R.drawable.ic_sahl_settings to { settings() },
            R.drawable.ic_sahl_vault to { lockAsync(); finish() }))
        info = label("", 13f, C.SUB).apply { setPadding(dp(18), 0, dp(18), dp(6)) }
        root.addView(info)
        listView = ListView(this).apply {
            adapter = this@VaultActivity.adapter; divider = null
            setOnItemClickListener { _, _, p, _ -> itemMenu(entries[p]) }
        }
        root.addView(listView, lp(h = 0, weight = 1f))
        val addBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = ripple(round(C.GREEN, 24))
            setPadding(dp(18), dp(12), dp(18), dp(12))
            isClickable = true
            addView(SahlUi.iconView(this@VaultActivity, R.drawable.ic_sahl_add, 18, Color.WHITE),
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            addView(label(t("Add files", "إضافة ملفات"), 15f, Color.WHITE, true))
            setOnClickListener { pick() }
        }
        root.addView(addBtn, lp().margins(this, 16, 6, 16, 14))
        setContentView(root)
        root.applySafeInsets(includeIme = true)
        reload()
        if (pendingAdd.isNotEmpty()) { val p = pendingAdd; pendingAdd = emptyList(); addPaths(p) }
    }

    private fun reload() {
        Thread {
            val e = Vault.entries(this)
            main.post {
                entries = e; adapter.notifyDataSetChanged()
                info.text = if (e.isEmpty()) t("Empty. Add files here, or select files in Sahl Files and tap Vault.", "فارغة. أضف ملفات هنا، أو حدّد ملفات في سهل للملفات واضغط الخزنة.")
                            else t("${e.size} files · ${e.sumOf { it.size }.human()} · encrypted", "${e.size} ملف · ${e.sumOf { it.size }.human()} · مشفّرة")
            }
        }.start()
    }

    /** Files chosen in Sahl Files: encrypt, then remove the original. */
    private fun addPaths(paths: List<String>) {
        val files = paths.map { File(it) }.filter { it.isFile }
        val (d, set) = progress(t("Encrypting", "جارٍ التشفير"))
        Thread {
            var bad = 0
            val removed = ArrayList<File>()
            files.forEachIndexed { i, f ->
                val ok = Vault.add(this, f.name, f.parent ?: "", f.inputStream()) { done -> set("${i + 1}/${files.size} · ${f.name}", (done * 100 / f.length().coerceAtLeast(1)).toInt()) }
                if (ok) {
                    if (f.delete()) removed.add(f)
                } else bad++
            }
            if (removed.isNotEmpty()) Fs.notifyMediaChanged(this, removed)
            main.post {
                d.dismiss(); reload()
                toast(if (bad > 0) t("$bad files could not be added", "تعذّرت إضافة $bad ملف") else t("Moved into the Vault", "تم النقل إلى الخزنة"))
            }
        }.start()
    }

    private fun pick() {
        openingOther = true
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 7)
    }

    private fun pickExportBackup() {
        openingOther = true
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/zip").putExtra(Intent.EXTRA_TITLE, "SahlVault_backup.sahlvault")
        startActivityForResult(i, 8)
    }

    private fun pickRestoreBackup() {
        openingOther = true
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        startActivityForResult(i, 9)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        openingOther = false
        if (res != RESULT_OK || data == null) return
        if (req == 8) {
            val u = data.data ?: return
            val (d, set) = progress(t("Exporting encrypted backup", "تصدير نسخة مشفّرة"))
            Thread {
                val ok = try {
                    contentResolver.openOutputStream(u)?.use { out -> Vault.exportBackup(this, out) { name, pct -> set(name, pct) } } ?: false
                } catch (_: Exception) { false }
                main.post {
                    d.dismiss()
                    toast(if (ok) t("Backup exported", "تم تصدير النسخة الاحتياطية") else t("Export failed", "فشل التصدير"))
                }
            }.start()
            return
        }
        if (req == 9) {
            val u = data.data ?: return
            val (d, set) = progress(t("Restoring backup", "استعادة النسخة الاحتياطية"))
            Thread {
                val ok = try {
                    contentResolver.openInputStream(u)?.use { inp -> Vault.importBackup(this, inp) { name, pct -> set(name, pct) } } ?: false
                } catch (_: Exception) { false }
                main.post {
                    d.dismiss()
                    if (ok) {
                        toast(t("Restored. Unlock with the backup PIN", "تمت الاستعادة. افتح برمز النسخة الاحتياطية"))
                        lockedScreen()
                    } else {
                        toast(t("Invalid or damaged backup file", "ملف نسخة احتياطية غير صالح أو تالف"))
                    }
                }
            }.start()
            return
        }
        if (req != 7 || !Vault.unlocked) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) } ?: data.data?.let { uris.add(it) }
        val (d, set) = progress(t("Encrypting", "جارٍ التشفير"))
        Thread {
            val added = ArrayList<Uri>()
            uris.forEachIndexed { i, u ->
                var name = "file"; var size = 1L
                contentResolver.query(u, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
                        c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it).coerceAtLeast(1) }
                    }
                }
                val inp = try { contentResolver.openInputStream(u) } catch (_: Exception) { null } ?: return@forEachIndexed
                if (Vault.add(this, name, "", inp) { done -> set("${i + 1}/${uris.size} · $name", (done * 100 / size).toInt()) }) added.add(u)
            }
            main.post {
                d.dismiss(); reload()
                if (added.isEmpty()) return@post
                SahlUi.sahlDialog(
                    a = this,
                    title = t("Added ${added.size} files", "تمت إضافة ${added.size} ملف"),
                    message = t("Delete the originals so they are only in the Vault?", "حذف الملفات الأصلية لتبقى في الخزنة فقط؟"),
                    positiveText = t("Delete originals", "حذف الأصل"),
                    positiveDestructive = true,
                    onPositive = {
                        val cr = contentResolver
                        bg.execute {
                            var bad = 0
                            for (u in added) if (!(try { DocumentsContract.deleteDocument(cr, u) } catch (_: Exception) { false })) bad++
                            if (bad > 0) main.post {
                                if (!isFinishing) toast(t("$bad originals could not be deleted — remove them yourself", "تعذّر حذف $bad ملف أصلي — احذفها بنفسك"))
                            }
                        }
                    },
                    negativeText = t("Keep them", "إبقاؤها")
                )
            }
        }.start()
    }

    private fun itemMenu(e: Vault.Entry) {
        SahlUi.sahlActionSheet(
            a = this,
            title = e.name,
            actions = listOf(
                SahlUi.SheetAction(t("Open", "فتح"), R.drawable.ic_sahl_open_in, tint = C.GREEN) {
                    val ext = e.name.substringAfterLast('.', "").lowercase()
                    val inAppMemoryOk = ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "txt", "md", "json", "xml", "csv", "log", "kt", "java", "py", "js", "html", "css", "yml", "yaml", "ini", "conf", "sh", "sql") && e.size <= 24L * 1024 * 1024
                    if (inAppMemoryOk) {
                        openingOther = true
                        startActivity(Intent(this, ViewerActivity::class.java)
                            .putExtra(ViewerActivity.EXTRA_VAULT_ID, e.id)
                            .putExtra(ViewerActivity.EXTRA_VAULT_NAME, e.name))
                    } else {
                        decryptTo(e, File(Vault.openDir(this), e.id).apply { mkdirs() }.let { File(it, Fs.cleanName(e.name)) }) { f ->
                            openingOther = true; Fs.open(this, f)
                        }
                    }
                },
                SahlUi.SheetAction(t("Restore to phone", "استعادة إلى الهاتف"), R.drawable.ic_sahl_download, tint = C.TEXT) {
                    val dest = File(e.from).takeIf { e.from.isNotEmpty() && it.isDirectory && it.canWrite() } ?: Fs.received.apply { mkdirs() }
                    decryptTo(e, Fs.freeName(dest, Fs.cleanName(e.name))) { f ->
                        val appCtx = applicationContext
                        bg.execute {
                            Vault.remove(appCtx, e)
                            Fs.notifyMediaChanged(appCtx, listOf(f))
                            main.post {
                                if (!isFinishing) {
                                    reload()
                                    toast(t("Restored to ", "تمت الاستعادة إلى ") + f.parent?.removePrefix(Fs.root.absolutePath))
                                }
                            }
                        }
                    }
                },
                SahlUi.SheetAction(t("Delete forever", "حذف نهائي"), R.drawable.ic_sahl_bin, tint = C.RED) {
                    confirm(t("Delete forever?", "حذف نهائي؟"), e.name, t("Delete", "حذف"), destructive = true) {
                        val appCtx = applicationContext
                        bg.execute {
                            Vault.remove(appCtx, e)
                            main.post { if (!isFinishing) reload() }
                        }
                    }
                }
            ),
            negativeText = t("Cancel", "إلغاء")
        )
    }

    private fun decryptTo(e: Vault.Entry, target: File, done: (File) -> Unit) {
        val (d, set) = progress(t("Decrypting", "جارٍ فك التشفير"))
        Thread {
            val ok = Vault.export(this, e, target.outputStream()) { n -> set(e.name, (n * 100 / e.size.coerceAtLeast(1)).toInt()) }
            main.post {
                d.dismiss()
                if (ok) done(target) else { target.delete(); toast(t("This file is damaged and could not be opened", "هذا الملف تالف ولا يمكن فتحه")) }
            }
        }.start()
    }

    private fun settings() {
        val bioOn = Vault.bioEnabled(this)
        val curTimeout = Vault.autoLockMs(this)
        val timeoutLabel = when (curTimeout) {
            60_000L -> t("1 min", "دقيقة واحدة")
            300_000L -> t("5 min", "5 دقائق")
            else -> t("Immediate", "فوري")
        }
        SahlUi.sahlActionSheet(
            a = this,
            title = t("Vault settings", "إعدادات الخزنة"),
            actions = listOf(
                SahlUi.SheetAction(t("Change PIN", "تغيير الرمز"), R.drawable.ic_sahl_edit) {
                    ask(t("New PIN", "الرمز الجديد"), password = true, numeric = true) { p1 ->
                        if (p1.length < 4) { toast(t("Use at least 4 digits", "استخدم 4 أرقام على الأقل")); return@ask }
                        ask(t("Repeat the PIN", "أعد كتابة الرمز"), password = true, numeric = true) { p2 ->
                            if (p1 != p2) toast(t("The PINs don't match", "الرمزان غير متطابقين"))
                            else Thread { Vault.changePin(this, p1); main.post { toast(t("PIN changed", "تم تغيير الرمز")) } }.start()
                        }
                    }
                },
                SahlUi.SheetAction(
                    if (bioOn) t("Turn off fingerprint unlock", "إيقاف الفتح بالبصمة") else t("Turn on fingerprint unlock", "تفعيل الفتح بالبصمة"),
                    R.drawable.ic_sahl_vault,
                    tint = if (bioOn) C.GOLD else C.TEXT
                ) {
                    if (bioOn) { Vault.disableBio(this); toast(t("Fingerprint unlock is off", "تم إيقاف الفتح بالبصمة")) }
                    else if (canBio()) turnOnBio {} else toast(t("Set a screen lock and fingerprint first", "فعّل قفل الشاشة والبصمة أولًا"))
                },
                SahlUi.SheetAction(t("Auto-lock: $timeoutLabel", "القفل التلقائي: $timeoutLabel"), R.drawable.ic_sahl_schedule) {
                    val labels = arrayOf(t("Immediate on background", "فوري عند الخروج"), t("1 minute", "دقيقة واحدة"), t("5 minutes", "5 دقائق"))
                    val values = longArrayOf(0L, 60_000L, 300_000L)
                    val curIdx = values.indexOfFirst { it == curTimeout }.coerceAtLeast(0)
                    SahlUi.sahlChoiceSheet(this, t("Auto-lock timeout", "مهلة القفل التلقائي"), labels, curIdx) { which ->
                        Vault.setAutoLockMs(this, values[which])
                        toast(t("Updated", "تم التحديث"))
                    }
                },
                SahlUi.SheetAction(t("Export encrypted backup", "تصدير نسخة احتياطية مشفّرة"), R.drawable.ic_sahl_upload) {
                    pickExportBackup()
                },
                SahlUi.SheetAction(t("Restore from backup", "استعادة من نسخة احتياطية"), R.drawable.ic_sahl_import) {
                    confirm(t("Restore backup?", "استعادة نسخة احتياطية؟"),
                        t("This replaces the current Vault contents with the backup.", "سيستبدل هذا محتويات الخزنة الحالية بالنسخة الاحتياطية."),
                        t("Choose file", "اختيار ملف")) { pickRestoreBackup() }
                }
            ),
            negativeText = t("Close", "إغلاق")
        )
    }

    private inner class Adapter : BaseAdapter() {
        private val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
        override fun getCount() = entries.size
        override fun getItem(p: Int) = entries[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, convert: View?, parent: ViewGroup?): View {
            val row = (convert as? LinearLayout) ?: LinearLayout(this@VaultActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                val frame = android.widget.FrameLayout(this@VaultActivity).apply {
                    background = round(C.CARD, 12, C.LINE)
                    addView(android.widget.ImageView(this@VaultActivity).apply {
                        tag = "ic"; scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                    }, android.widget.FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
                }
                addView(frame, LinearLayout.LayoutParams(dp(46), dp(46)))
                addView(LinearLayout(this@VaultActivity).apply {
                    orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(14), 0, 0, 0)
                    addView(label("", 15f).apply { tag = "name"; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE })
                    addView(label("", 12f, C.SUB).apply { tag = "sub" })
                }, lp(0, WRAP_CONTENT, 1f))
            }
            val e = entries[p]
            val iv = row.findViewWithTag<android.widget.ImageView>("ic")
            iv.setImageResource(Fs.iconRes(File(e.name)))
            iv.setColorFilter(C.GREEN)
            row.findViewWithTag<TextView>("name").text = e.name
            row.findViewWithTag<TextView>("sub").text = e.size.human() + " · " + df.format(Date(e.added))
            return row
        }
    }
}

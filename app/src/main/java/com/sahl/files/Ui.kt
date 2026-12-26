package com.sahl.files

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/** The Sahl family look: emerald + gold, light/dark, Arabic/English (RTL follows the phone language). */
object C {
    var GREEN = 0xFF0B5D4B.toInt()
    var GREEN_LIGHT = 0xFF1E8A70.toInt()
    var GOLD = 0xFFD4AF37.toInt()
    var GOLD_LIGHT = 0xFFE2C25B.toInt()
    var RED = 0xFFC0392B.toInt()
    var night = false
    var BG = 0xFFF7F5EE.toInt()
    var CARD = 0xFFFFFFFF.toInt()
    var CARD_ELEVATED = 0xFFFDFCF9.toInt()
    var TEXT = 0xFF17221E.toInt()
    var SUB = 0xFF5E6B65.toInt()
    var SEL = 0xFFE0F0E9.toInt()
    var LINE = 0xFFE4E0D5.toInt()

    fun init(a: Activity) {
        night = (a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        GREEN = a.getColor(R.color.sahl_emerald)
        GREEN_LIGHT = a.getColor(R.color.sahl_emerald_light)
        GOLD = a.getColor(R.color.sahl_gold)
        GOLD_LIGHT = a.getColor(R.color.sahl_gold_light)
        RED = a.getColor(R.color.sahl_red)
        BG = a.getColor(R.color.sahl_bg)
        CARD = a.getColor(R.color.sahl_card)
        CARD_ELEVATED = a.getColor(R.color.sahl_card_elevated)
        TEXT = a.getColor(R.color.sahl_text)
        SUB = a.getColor(R.color.sahl_sub)
        SEL = a.getColor(R.color.sahl_sel)
        LINE = a.getColor(R.color.sahl_line)

        a.window.setDecorFitsSystemWindows(false)
        a.window.decorView.setBackgroundColor(BG)
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        val appearance = if (night) 0 else mask
        a.window.insetsController?.setSystemBarsAppearance(appearance, mask)
    }
}

val isAr: Boolean get() = Locale.getDefault().language == "ar"
fun t(en: String, ar: String) = if (isAr) ar else en

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()
fun Context.toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

fun View.applySafeInsets(includeIme: Boolean = false) {
    val l = paddingLeft; val t = paddingTop; val r = paddingRight; val b = paddingBottom
    setOnApplyWindowInsetsListener { v, insets ->
        val mask = WindowInsets.Type.systemBars() or
            WindowInsets.Type.displayCutout() or
            (if (includeIme) WindowInsets.Type.ime() else 0)
        val ins = insets.getInsets(mask)
        v.setPadding(l + ins.left, t + ins.top, r + ins.right, b + ins.bottom)
        insets
    }
    requestApplyInsets()
}

fun Context.label(s: CharSequence, size: Float = 15f, color: Int = C.TEXT, bold: Boolean = false) = TextView(this).apply {
    text = s; textSize = size; setTextColor(color)
    SahlUi.applyFont(this, bold)
}

fun Context.round(color: Int, radius: Int = 16, stroke: Int = 0) = GradientDrawable().apply {
    cornerRadius = dp(radius).toFloat(); setColor(color)
    if (stroke != 0) setStroke(dp(1), stroke)
}

fun Context.ripple(bg: android.graphics.drawable.Drawable?) =
    RippleDrawable(ColorStateList.valueOf(0x331E8A70), bg, round(Color.WHITE))

fun Context.button(s: String, primary: Boolean = true, onClick: () -> Unit) = TextView(this).apply {
    text = s; textSize = 15f; gravity = Gravity.CENTER
    SahlUi.applyFont(this, true)
    setTextColor(if (primary) Color.WHITE else C.GREEN)
    setPadding(dp(18), dp(11), dp(18), dp(11))
    background = ripple(if (primary) round(C.GREEN, 24) else round(Color.TRANSPARENT, 24, C.GREEN))
    isClickable = true
    setOnClickListener { onClick() }
}

fun Context.cardBox() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = round(C.CARD, 18, C.LINE)
    setPadding(dp(16), dp(14), dp(16), dp(14))
}

fun lp(w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
fun LinearLayout.LayoutParams.margins(c: Context, l: Int = 0, tp: Int = 0, r: Int = 0, b: Int = 0) =
    apply { setMargins(c.dp(l), c.dp(tp), c.dp(r), c.dp(b)) }
fun LinearLayout.LayoutParams.marginsRelative(c: Context, start: Int = 0, tp: Int = 0, end: Int = 0, b: Int = 0) =
    apply { topMargin = c.dp(tp); bottomMargin = c.dp(b); marginStart = c.dp(start); marginEnd = c.dp(end) }

/** Title row with an optional back arrow and vector icon actions. */
fun Activity.topBar(title: String, back: Boolean, vararg actions: Pair<Int, () -> Unit>) =
    topBarRes(title, back, *actions)

fun Activity.topBarRes(title: String, back: Boolean, vararg actions: Pair<Int, () -> Unit>) = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(8), dp(10), dp(8), dp(6))
    if (back) addView(iconResBtn(R.drawable.ic_sahl_back, C.TEXT) { onBackPressed() })
    addView(label(title, 22f, C.TEXT, true).apply { setPaddingRelative(dp(10), 0, 0, 0) }, lp(0, WRAP_CONTENT, 1f))
    for ((resId, run) in actions) addView(iconResBtn(resId, C.TEXT, run))
}

fun Context.iconResBtn(resId: Int, tint: Int = C.TEXT, run: () -> Unit) = ImageView(this).apply {
    setImageResource(resId)
    setColorFilter(tint)
    scaleType = ImageView.ScaleType.CENTER_INSIDE
    val p = dp(11)
    setPadding(p, p, p, p)
    background = ripple(null)
    layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
    setOnClickListener { run() }
}

fun Activity.ask(title: String, initial: String = "", password: Boolean = false, numeric: Boolean = false, onOk: (String) -> Unit) {
    val e = SahlUi.sahlInput(this, initial = initial, password = password, numeric = numeric)
    SahlUi.sahlDialog(
        a = this,
        title = title,
        content = e,
        positiveText = t("OK", "موافق"),
        onPositive = {
            val v = e.text.toString().trim()
            if (v.isNotEmpty()) onOk(v)
        },
        negativeText = t("Cancel", "إلغاء")
    )
}

fun Activity.confirm(title: String, msg: String, ok: String, destructive: Boolean = false, run: () -> Unit) {
    SahlUi.sahlDialog(
        a = this,
        title = title,
        message = msg.ifEmpty { null },
        positiveText = ok,
        positiveDestructive = destructive,
        onPositive = { run() },
        negativeText = t("Cancel", "إلغاء")
    )
}

/** A small progress window. Returns (dialog, set(text, percent 0..100 or -1)). */
fun Activity.progress(title: String): Pair<Dialog, (String, Int) -> Unit> {
    val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; isIndeterminate = true }
    val msg = label("", 13f, C.SUB).apply { maxLines = 2; setPadding(0, dp(8), 0, 0) }
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(bar, lp()); addView(msg, lp())
    }
    val d = SahlUi.sahlDialog(this, title = title, content = box, cancelable = false)
    return d to { text: String, p: Int ->
        runOnUiThread {
            msg.text = text
            if (p < 0) bar.isIndeterminate = true else { bar.isIndeterminate = false; bar.progress = p }
        }
    }
}

/** Proper Arabic pluralization (1 / 2 / 3-10 / 11+); falls back to English singular/plural. */
fun countLabel(n: Int, enOne: String, enMany: String, arOne: String, arTwo: String, arFew: String, arMany: String): String {
    if (!isAr) return "$n ${if (n == 1) enOne else enMany}"
    val mod100 = n % 100
    return when {
        n == 1 -> arOne
        n == 2 -> arTwo
        mod100 in 3..10 -> "$n $arFew"
        else -> "$n $arMany"
    }
}

fun Long.human(): String {
    if (this < 1024) return "$this B"
    val u = arrayOf("KB", "MB", "GB", "TB"); var v = this / 1024.0; var i = 0
    while (v >= 1024 && i < u.size - 1) { v /= 1024; i++ }
    return String.format(Locale.US, if (v < 10) "%.1f %s" else "%.0f %s", v, u[i])
}

fun View.gone(g: Boolean) { visibility = if (g) View.GONE else View.VISIBLE }

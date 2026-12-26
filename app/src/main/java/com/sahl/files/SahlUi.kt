package com.sahl.files

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.WeakHashMap

/**
 * Unified Sahl Visual Kit (100% pure platform Android Views, zero AppCompat/Material).
 * Provides Thmanyah font loading, rounded dialogs & bottom sheets with safe insets and
 * rotation adaptation, animated emerald/gold pill toggles, and unclipped status pills.
 */
object SahlUi {
    private var cachedFont: Typeface? = null
    private var fontLoaded = false
    private val openDialogs = WeakHashMap<Dialog, Boolean>() // value: true = bottom sheet, false = center dialog

    fun font(c: Context): Typeface {
        if (!fontLoaded) {
            fontLoaded = true
            cachedFont = try {
                c.resources.getFont(R.font.thmanyah)
            } catch (_: Exception) {
                null
            }
        }
        return cachedFont ?: Typeface.DEFAULT
    }

    fun applyFont(tv: TextView, bold: Boolean = false) {
        val base = font(tv.context)
        tv.typeface = if (bold) Typeface.create(base, Typeface.BOLD) else base
    }

    fun iconView(c: Context, resId: Int, sizeDp: Int = 22, tint: Int = C.TEXT) = ImageView(c).apply {
        setImageResource(resId)
        setColorFilter(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        layoutParams = LinearLayout.LayoutParams(c.dp(sizeDp), c.dp(sizeDp))
    }

    fun sahlInput(
        c: Context,
        hint: String = "",
        initial: String = "",
        password: Boolean = false,
        numeric: Boolean = false
    ) = EditText(c).apply {
        this.hint = hint
        if (initial.isNotEmpty()) {
            setText(initial)
            setSelection(initial.length)
        }
        textSize = 15f
        setTextColor(C.TEXT)
        setHintTextColor(C.SUB)
        applyFont(this, false)
        setPadding(c.dp(14), c.dp(12), c.dp(14), c.dp(12))
        background = c.round(C.BG, 14, C.LINE)
        inputType = when {
            numeric && password -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            numeric -> InputType.TYPE_CLASS_NUMBER
            else -> InputType.TYPE_CLASS_TEXT
        }
    }

    /** Single-line unclipped status pill (always WRAP_CONTENT; pair with weight=1f sibling). */
    fun statusPill(
        c: Context,
        text: String,
        bgColor: Int = C.SEL,
        textColor: Int = C.GREEN,
        iconRes: Int = 0
    ): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = c.round(bgColor, 16)
        setPaddingRelative(c.dp(10), c.dp(5), c.dp(10), c.dp(5))
        if (iconRes != 0) {
            addView(iconView(c, iconRes, 14, textColor), LinearLayout.LayoutParams(c.dp(14), c.dp(14)).apply {
                marginEnd = c.dp(5)
            })
        }
        addView(TextView(c).apply {
            this.text = text
            textSize = 12f
            setTextColor(textColor)
            isSingleLine = true
            maxLines = 1
            ellipsize = null
            applyFont(this, true)
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    /** Animated emerald/gold pill toggle row replacing the stock platform toggle. */
    class SahlToggleRow(
        c: Context,
        title: String,
        initial: Boolean = false,
        subtitle: String? = null,
        var onToggle: ((Boolean) -> Unit)? = null
    ) : LinearLayout(c) {
        private val trackW = c.dp(48)
        private val trackH = c.dp(28)
        private val thumbSz = c.dp(22)
        private val inset = c.dp(3)
        private val trackBg = GradientDrawable().apply { cornerRadius = (trackH / 2f) }
        private val thumbView: View
        private val trackFrame: FrameLayout

        var isChecked: Boolean = initial
            set(value) {
                if (field == value) return
                field = value
                render(animate = true)
            }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(0, c.dp(10), 0, c.dp(10))
            background = c.ripple(null)
            isClickable = true

            val textCol = LinearLayout(c).apply {
                orientation = VERTICAL
                addView(c.label(title, 14f, C.TEXT))
                if (!subtitle.isNullOrEmpty()) {
                    addView(c.label(subtitle, 12f, C.SUB).apply { setPadding(0, c.dp(2), 0, 0) })
                }
            }
            addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = c.dp(12) })

            thumbView = View(c).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                }
                elevation = c.dp(2).toFloat()
            }
            trackFrame = FrameLayout(c).apply {
                background = trackBg
                addView(thumbView, FrameLayout.LayoutParams(thumbSz, thumbSz, Gravity.CENTER_VERTICAL or Gravity.START).apply {
                    marginStart = inset
                })
            }
            addView(trackFrame, LinearLayout.LayoutParams(trackW, trackH))
            render(animate = false)

            setOnClickListener {
                isChecked = !isChecked
                onToggle?.invoke(isChecked)
            }
        }

        private fun render(animate: Boolean) {
            trackBg.setColor(if (isChecked) C.GREEN else C.LINE)
            trackBg.setStroke(context.dp(1), if (isChecked) C.GOLD else C.LINE)
            val travel = (trackW - thumbSz - inset * 2).toFloat()
            val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL || isAr
            val tx = if (isChecked) (if (rtl) -travel else travel) else 0f
            if (animate) {
                thumbView.animate().translationX(tx).setDuration(150).start()
            } else {
                thumbView.translationX = tx
            }
        }
    }

    data class SheetAction(
        val title: String,
        val iconRes: Int = 0,
        val subtitle: String? = null,
        val tint: Int = C.TEXT,
        val trailingRes: Int = 0,
        val trailingTint: Int = C.GREEN,
        val onClick: () -> Unit
    )

    fun sheetRow(
        c: Context,
        title: String,
        iconRes: Int = 0,
        subtitle: String? = null,
        tint: Int = C.TEXT,
        trailingRes: Int = 0,
        trailingTint: Int = C.GREEN,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(c.dp(16), c.dp(13), c.dp(16), c.dp(13))
        background = c.ripple(c.round(Color.TRANSPARENT, 14))
        isClickable = true
        if (iconRes != 0) {
            addView(iconView(c, iconRes, 22, tint), LinearLayout.LayoutParams(c.dp(22), c.dp(22)).apply {
                marginEnd = c.dp(14)
            })
        }
        addView(LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            addView(c.label(title, 15f, if (tint == C.RED) C.RED else C.TEXT, false).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (!subtitle.isNullOrEmpty()) {
                addView(c.label(subtitle, 12f, C.SUB).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, c.dp(2), 0, 0)
                })
            }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (trailingRes != 0) {
            addView(iconView(c, trailingRes, 20, trailingTint), LinearLayout.LayoutParams(c.dp(20), c.dp(20)).apply {
                marginStart = c.dp(10)
            })
        }
        setOnClickListener { onClick() }
    }

    private fun pillButton(c: Context, text: String, style: Int, onClick: () -> Unit) = TextView(c).apply {
        // style: 0 = subtle secondary, 1 = emerald primary, 2 = destructive red, 3 = subtle text
        this.text = text
        textSize = 14f
        gravity = Gravity.CENTER
        applyFont(this, true)
        setPadding(c.dp(16), c.dp(10), c.dp(16), c.dp(10))
        when (style) {
            1 -> {
                setTextColor(Color.WHITE)
                background = c.ripple(c.round(C.GREEN, 22))
            }
            2 -> {
                setTextColor(Color.WHITE)
                background = c.ripple(c.round(C.RED, 22))
            }
            3 -> {
                setTextColor(C.SUB)
                background = c.ripple(c.round(Color.TRANSPARENT, 22))
            }
            else -> {
                setTextColor(C.GREEN)
                background = c.ripple(c.round(C.SEL, 22, C.LINE))
            }
        }
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** Centered Sahl dialog with rounded surface, ScrollView body, safe insets, and pill buttons. */
    fun sahlDialog(
        a: Activity,
        title: String? = null,
        message: String? = null,
        content: View? = null,
        positiveText: String? = null,
        positiveDestructive: Boolean = false,
        onPositive: ((Dialog) -> Unit)? = null,
        negativeText: String? = null,
        onNegative: ((Dialog) -> Unit)? = null,
        neutralText: String? = null,
        onNeutral: ((Dialog) -> Unit)? = null,
        cancelable: Boolean = true,
        autoDismissPositive: Boolean = true,
        show: Boolean = true
    ): Dialog {
        val d = Dialog(a)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setCancelable(cancelable)

        val card = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = a.round(C.CARD, 22, C.LINE)
            setPadding(a.dp(20), a.dp(20), a.dp(20), a.dp(16))
        }

        if (!title.isNullOrEmpty()) {
            card.addView(a.label(title, 18f, C.TEXT, true).apply {
                setPadding(0, 0, 0, a.dp(10))
            })
        }

        val bodyCol = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        if (!message.isNullOrEmpty()) {
            bodyCol.addView(a.label(message, 14f, C.SUB).apply {
                setLineSpacing(0f, 1.2f)
                setPadding(0, 0, 0, if (content != null) a.dp(10) else a.dp(4))
            })
        }
        if (content != null) {
            bodyCol.addView(content, lp())
        }
        val scroll = ScrollView(a).apply {
            isVerticalScrollBarEnabled = true
            addView(bodyCol, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        card.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val hasButtons = positiveText != null || negativeText != null || neutralText != null
        if (hasButtons) {
            val btnRow = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, a.dp(16), 0, 0)
            }
            if (neutralText != null) {
                btnRow.addView(pillButton(a, neutralText, 3) {
                    d.dismiss()
                    onNeutral?.invoke(d)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = a.dp(6) })
                btnRow.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
            }
            if (negativeText != null) {
                btnRow.addView(pillButton(a, negativeText, 0) {
                    d.dismiss()
                    onNegative?.invoke(d)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = if (positiveText != null) a.dp(8) else 0 })
            }
            if (positiveText != null) {
                btnRow.addView(pillButton(a, positiveText, if (positiveDestructive) 2 else 1) {
                    if (autoDismissPositive) d.dismiss()
                    onPositive?.invoke(d)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            card.addView(btnRow, lp())
        }

        card.setOnApplyWindowInsetsListener { v, insets ->
            val nav = insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(a.dp(20) + nav.left, a.dp(20), a.dp(20) + nav.right, a.dp(16) + nav.bottom)
            insets
        }

        d.setContentView(card)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        applyDialogMetrics(a, d, sheet = false)
        openDialogs[d] = false
        d.setOnDismissListener { openDialogs.remove(d) }
        if (show && !a.isFinishing) d.show()
        return d
    }

    /** Bottom sheet with drag handle, top-rounded corners, ScrollView body, and navigationBar insets. */
    fun sahlBottomSheet(
        a: Activity,
        title: String? = null,
        subtitle: String? = null,
        content: View,
        positiveText: String? = null,
        onPositive: ((Dialog) -> Unit)? = null,
        neutralText: String? = null,
        onNeutral: ((Dialog) -> Unit)? = null,
        negativeText: String? = null,
        onNegative: ((Dialog) -> Unit)? = null,
        cancelable: Boolean = true,
        show: Boolean = true
    ): Dialog {
        val d = Dialog(a)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setCancelable(cancelable)

        val r = a.dp(24).toFloat()
        val sheetBg = GradientDrawable().apply {
            setColor(C.CARD)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setStroke(a.dp(1), C.LINE)
        }

        val sheet = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = sheetBg
            setPadding(a.dp(16), a.dp(10), a.dp(16), a.dp(16))
        }

        // Drag handle
        val handle = View(a).apply { background = a.round(C.LINE, 3) }
        sheet.addView(handle, LinearLayout.LayoutParams(a.dp(38), a.dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = a.dp(12)
        })

        if (!title.isNullOrEmpty()) {
            sheet.addView(a.label(title, 18f, C.TEXT, true).apply {
                setPaddingRelative(a.dp(4), 0, a.dp(4), if (subtitle.isNullOrEmpty()) a.dp(10) else a.dp(2))
            })
        }
        if (!subtitle.isNullOrEmpty()) {
            sheet.addView(a.label(subtitle, 13f, C.SUB).apply {
                setPaddingRelative(a.dp(4), 0, a.dp(4), a.dp(10))
            })
        }

        val scroll = ScrollView(a).apply {
            isVerticalScrollBarEnabled = true
            addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        sheet.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        if (positiveText != null || neutralText != null || negativeText != null) {
            val bar = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, a.dp(12), 0, 0)
            }
            if (neutralText != null) {
                bar.addView(pillButton(a, neutralText, 3) {
                    d.dismiss()
                    onNeutral?.invoke(d)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = a.dp(6) })
                bar.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
            }
            if (negativeText != null) {
                bar.addView(pillButton(a, negativeText, 0) {
                    d.dismiss()
                    onNegative?.invoke(d)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = if (positiveText != null) a.dp(8) else 0 })
            }
            if (positiveText != null) {
                bar.addView(pillButton(a, positiveText, 1) {
                    d.dismiss()
                    onPositive?.invoke(d)
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            sheet.addView(bar, lp())
        }

        sheet.setOnApplyWindowInsetsListener { v, insets ->
            val nav = insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(a.dp(16) + nav.left, a.dp(10), a.dp(16) + nav.right, a.dp(16) + nav.bottom)
            insets
        }

        d.setContentView(sheet)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        applyDialogMetrics(a, d, sheet = true)
        openDialogs[d] = true
        d.setOnDismissListener { openDialogs.remove(d) }
        if (show && !a.isFinishing) d.show()
        return d
    }

    /** Convenience bottom sheet for an action list (menus, item options). */
    fun sahlActionSheet(
        a: Activity,
        title: String? = null,
        subtitle: String? = null,
        actions: List<SheetAction>,
        positiveText: String? = null,
        onPositive: ((Dialog) -> Unit)? = null,
        neutralText: String? = null,
        onNeutral: ((Dialog) -> Unit)? = null,
        negativeText: String? = null
    ): Dialog {
        lateinit var dlg: Dialog
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        actions.forEachIndexed { idx, act ->
            col.addView(sheetRow(a, act.title, act.iconRes, act.subtitle, act.tint, act.trailingRes, act.trailingTint) {
                dlg.dismiss()
                act.onClick()
            })
            if (idx < actions.lastIndex) {
                col.addView(View(a).apply { setBackgroundColor(C.LINE) }, LinearLayout.LayoutParams(MATCH_PARENT, a.dp(1).coerceAtLeast(1)).apply {
                    marginStart = a.dp(16); marginEnd = a.dp(16)
                })
            }
        }
        dlg = sahlBottomSheet(
            a, title = title, subtitle = subtitle, content = col,
            positiveText = positiveText, onPositive = onPositive,
            neutralText = neutralText, onNeutral = onNeutral,
            negativeText = negativeText
        )
        return dlg
    }

    /** Convenience bottom sheet for single-choice pickers (Sort by, Auto-lock timeout). */
    fun sahlChoiceSheet(
        a: Activity,
        title: String,
        options: Array<String>,
        selected: Int,
        onPick: (Int) -> Unit
    ): Dialog {
        val actions = options.mapIndexed { idx, label ->
            SheetAction(
                title = label,
                tint = if (idx == selected) C.GREEN else C.TEXT,
                trailingRes = if (idx == selected) R.drawable.ic_sahl_check else 0,
                trailingTint = C.GREEN
            ) { onPick(idx) }
        }
        return sahlActionSheet(a, title = title, actions = actions, negativeText = t("Cancel", "إلغاء"))
    }

    private fun applyDialogMetrics(a: Activity, d: Dialog, sheet: Boolean) {
        val dm = a.resources.displayMetrics
        val maxW = if (sheet) minOf(dm.widthPixels, a.dp(560)) else minOf(dm.widthPixels - a.dp(32), a.dp(480))
        d.window?.setLayout(maxW, WRAP_CONTENT)
    }

    /** Call from Activity.onConfigurationChanged() so open sheets/dialogs adapt smoothly on rotation. */
    fun onConfigurationChanged(a: Activity) {
        for ((d, isSheet) in openDialogs.entries.toList()) {
            if (d.isShowing) applyDialogMetrics(a, d, isSheet)
        }
    }
}

package com.sahl.files

import android.app.Notification
import android.content.Context
import android.view.View
import android.widget.RemoteViews

/**
 * Shared emerald-pine + gold-accent notification card renderer for Sahl Files.
 * Uses DecoratedCustomViewStyle with RemoteViews-safe collapsed and expanded layouts.
 */
internal object SahlNotifCard {
    const val COLOR_GOLD = 0xFFF5C84C.toInt()
    const val COLOR_MINT = 0xFF80E5C8.toInt()
    const val COLOR_CORAL = 0xFFFF9B93.toInt()
    const val COLOR_TEXT_PRIMARY = 0xFFF1F5F9.toInt()
    const val COLOR_TEXT_SECONDARY = 0xFFCBE5DC.toInt()

    enum class Tone(val pillBgRes: Int, val pillTextColor: Int) {
        GOLD(R.drawable.bg_sahl_notif_pill_gold, COLOR_GOLD),
        MINT(R.drawable.bg_sahl_notif_pill_mint, COLOR_MINT),
        CORAL(R.drawable.bg_sahl_notif_pill_coral, COLOR_CORAL)
    }

    data class Spec(
        val badge: String,
        val tone: Tone,
        val title: String,
        val subtitle: String,
        val trailingValue: String? = null,
        val panelPrimary: String = subtitle,
        val panelPrimaryColor: Int = COLOR_TEXT_PRIMARY,
        val panelSecondary: String? = null,
        val progress: Int? = null,
        val indeterminate: Boolean = false
    )

    fun apply(ctx: Context, builder: Notification.Builder, spec: Spec): Notification.Builder {
        val collapsed = buildCollapsed(ctx, spec)
        val expanded = buildExpanded(ctx, spec)
        return SahlNotif.apply(ctx, builder)
            .setContentTitle(spec.title)
            .setContentText(spec.subtitle)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
    }

    private fun buildCollapsed(ctx: Context, spec: Spec): RemoteViews {
        val rv = RemoteViews(ctx.packageName, R.layout.notif_sahl_card_collapsed)
        bindHeader(rv, spec)
        if (spec.subtitle.isNotBlank()) {
            rv.setViewVisibility(R.id.notif_subtitle, View.VISIBLE)
            rv.setTextViewText(R.id.notif_subtitle, spec.subtitle)
        } else {
            rv.setViewVisibility(R.id.notif_subtitle, View.GONE)
        }
        bindProgress(rv, spec)
        return rv
    }

    private fun buildExpanded(ctx: Context, spec: Spec): RemoteViews {
        val rv = RemoteViews(ctx.packageName, R.layout.notif_sahl_card_expanded)
        bindHeader(rv, spec)
        bindProgress(rv, spec)

        val hasPrimary = spec.panelPrimary.isNotBlank()
        val hasSecondary = !spec.panelSecondary.isNullOrBlank()
        if (hasPrimary || hasSecondary) {
            rv.setViewVisibility(R.id.notif_panel, View.VISIBLE)
            if (hasPrimary) {
                rv.setViewVisibility(R.id.notif_panel_primary, View.VISIBLE)
                rv.setTextViewText(R.id.notif_panel_primary, spec.panelPrimary)
                rv.setTextColor(R.id.notif_panel_primary, spec.panelPrimaryColor)
            } else {
                rv.setViewVisibility(R.id.notif_panel_primary, View.GONE)
            }
            if (hasSecondary) {
                rv.setViewVisibility(R.id.notif_panel_secondary, View.VISIBLE)
                rv.setTextViewText(R.id.notif_panel_secondary, spec.panelSecondary)
            } else {
                rv.setViewVisibility(R.id.notif_panel_secondary, View.GONE)
            }
        } else {
            rv.setViewVisibility(R.id.notif_panel, View.GONE)
        }
        return rv
    }

    private fun bindHeader(rv: RemoteViews, spec: Spec) {
        if (spec.badge.isNotBlank()) {
            rv.setViewVisibility(R.id.notif_pill, View.VISIBLE)
            rv.setTextViewText(R.id.notif_pill, spec.badge)
            rv.setInt(R.id.notif_pill, "setBackgroundResource", spec.tone.pillBgRes)
            rv.setTextColor(R.id.notif_pill, spec.tone.pillTextColor)
        } else {
            rv.setViewVisibility(R.id.notif_pill, View.GONE)
        }
        rv.setTextViewText(R.id.notif_title, spec.title)
        if (!spec.trailingValue.isNullOrBlank()) {
            rv.setViewVisibility(R.id.notif_value, View.VISIBLE)
            rv.setTextViewText(R.id.notif_value, spec.trailingValue)
            rv.setTextColor(R.id.notif_value, COLOR_GOLD)
        } else {
            rv.setViewVisibility(R.id.notif_value, View.GONE)
        }
    }

    private fun bindProgress(rv: RemoteViews, spec: Spec) {
        if (spec.progress != null || spec.indeterminate) {
            rv.setViewVisibility(R.id.notif_progress, View.VISIBLE)
            rv.setProgressBar(
                R.id.notif_progress,
                100,
                (spec.progress ?: 0).coerceIn(0, 100),
                spec.indeterminate
            )
        } else {
            rv.setViewVisibility(R.id.notif_progress, View.GONE)
        }
    }
}

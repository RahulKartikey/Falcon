package dev.falcon.app

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color

data class ThemePalette(
    val isDark: Boolean,
    val pageBg: Int,
    val cardBg: Int,
    val cardBorder: Int,
    val panelBg: Int,
    val panelBorder: Int,
    val inputBg: Int,
    val inputBorder: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val accent: Int,
    val accentSoft: Int,
    val onAccent: Int,
    val trackBg: Int,
    val segmentBg: Int,
    val segmentSelectedBg: Int,
    val positive: Int,
    val positiveSoft: Int,
    val warning: Int,
    val warningSoft: Int,
    val danger: Int,
    val dangerSoft: Int,
    val divider: Int
) {
    companion object {
        fun of(context: Context): ThemePalette {
            val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val dark = mode == Configuration.UI_MODE_NIGHT_YES
            return if (dark) {
                ThemePalette(
                    isDark = true,
                    pageBg = Color.parseColor("#080C15"),
                    cardBg = Color.parseColor("#101726"),
                    cardBorder = Color.parseColor("#1E2B44"),
                    panelBg = Color.parseColor("#FF0F1624"),
                    panelBorder = Color.parseColor("#2B3B59"),
                    inputBg = Color.parseColor("#0B101B"),
                    inputBorder = Color.parseColor("#243352"),
                    textPrimary = Color.parseColor("#F2F6FC"),
                    textSecondary = Color.parseColor("#8EA0BE"),
                    accent = Color.parseColor("#38BDF8"),
                    accentSoft = Color.parseColor("#2238BDF8"),
                    onAccent = Color.parseColor("#041320"),
                    trackBg = Color.parseColor("#1D2940"),
                    segmentBg = Color.parseColor("#151E30"),
                    segmentSelectedBg = Color.parseColor("#22304B"),
                    positive = Color.parseColor("#34D399"),
                    positiveSoft = Color.parseColor("#1F34D399"),
                    warning = Color.parseColor("#FBBF24"),
                    warningSoft = Color.parseColor("#20FBBF24"),
                    danger = Color.parseColor("#FB7185"),
                    dangerSoft = Color.parseColor("#22FB7185"),
                    divider = Color.parseColor("#1AFFFFFF")
                )
            } else {
                ThemePalette(
                    isDark = false,
                    pageBg = Color.parseColor("#F2F6FB"),
                    cardBg = Color.parseColor("#FFFFFF"),
                    cardBorder = Color.parseColor("#DFE7F2"),
                    panelBg = Color.parseColor("#FFFFFFFF"),
                    panelBorder = Color.parseColor("#180C1E3C"),
                    inputBg = Color.parseColor("#ECF2F9"),
                    inputBorder = Color.parseColor("#CFDCEB"),
                    textPrimary = Color.parseColor("#0C1829"),
                    textSecondary = Color.parseColor("#5B6E8A"),
                    accent = Color.parseColor("#0284C7"),
                    accentSoft = Color.parseColor("#160284C7"),
                    onAccent = Color.WHITE,
                    trackBg = Color.parseColor("#D8E3F0"),
                    segmentBg = Color.parseColor("#E8EFF7"),
                    segmentSelectedBg = Color.parseColor("#FFFFFF"),
                    positive = Color.parseColor("#059669"),
                    positiveSoft = Color.parseColor("#18059669"),
                    warning = Color.parseColor("#D97706"),
                    warningSoft = Color.parseColor("#18D97706"),
                    danger = Color.parseColor("#E11D48"),
                    dangerSoft = Color.parseColor("#18E11D48"),
                    divider = Color.parseColor("#120C1E3C")
                )
            }
        }
    }
}

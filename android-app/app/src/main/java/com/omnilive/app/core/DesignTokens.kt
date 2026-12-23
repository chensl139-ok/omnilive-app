package com.omnilive.app.core

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import com.omnilive.app.R
import com.omnilive.app.model.QuickPreset

/**
 * Obsidian Titanium & Liquid Aurora Design System (v3.1.0).
 * Centralizes all colors, specular glass cards, squircle icon tokens, and luxury UI factories
 * across MainActivity, BottomSheets, Dynamic Island HUD, Stage Board, and Decision Prompts.
 */
object DesignTokens {

    // Core Obsidian Surfaces
    const val BG_OBSIDIAN = 0xFF04060C.toInt()
    const val SURFACE_SHEET = 0xFF080C16.toInt()
    const val SURFACE_GLASS = 0xFF0D1322.toInt()
    const val SURFACE_ELEVATED = 0xFF131B2E.toInt()
    const val SURFACE_INPUT = 0xFF0B101D.toInt()

    // Specular Borders & Hairlines
    const val BORDER_HAIRLINE = 0x22FFFFFF
    const val BORDER_SUBTLE = 0x16FFFFFF
    const val BORDER_ACTIVE_CYAN = 0x8060A5FA.toInt()
    const val BORDER_ACTIVE_EMERALD = 0x8834D399.toInt()
    const val BORDER_GOLD = 0x66E5C98B

    // Typography Hierarchy
    const val TEXT_PLATINUM = 0xFFF8FAFC.toInt()
    const val TEXT_SILVER = 0xFFCBD5E1.toInt()
    const val TEXT_MUTED = 0xFF8C9BB5.toInt()
    const val TEXT_DIM = 0xFF5E6E8A.toInt()

    // Flagship Accents
    const val GOLD_CHAMPAGNE = 0xFFE5C98B.toInt()
    const val GOLD_DEEP = 0xFFC8A660.toInt()
    const val SAPPHIRE = 0xFF60A5FA.toInt()
    const val AURORA_TEAL = 0xFF2DD4BF.toInt()
    const val EMERALD = 0xFF34D399.toInt()
    const val VIOLET = 0xFFA78BFA.toInt()
    const val AMBER = 0xFFFBBF24.toInt()
    const val CRIMSON = 0xFFFB7185.toInt()
    const val CRIMSON_SOLID = 0xFFE11D48.toInt()

    // Tinted Translucent Pill Fills
    const val FILL_GOLD_SOFT = 0x1CE5C98B
    const val FILL_CYAN_SOFT = 0x2060A5FA
    const val FILL_EMERALD_SOFT = 0x2034D399
    const val FILL_CRIMSON_SOFT = 0x26FB7185
    const val FILL_VIOLET_SOFT = 0x20A78BFA
    const val FILL_AMBER_SOFT = 0x20FBBF24

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
    fun dpF(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density

    /**
     * Multi-layer frosted obsidian card with subtle vertical depth gradient and specular hairline rim.
     */
    fun glassCard(
        ctx: Context,
        radiusDp: Float = 18f,
        strokeColor: Int = BORDER_HAIRLINE,
        strokeWidthDp: Float = 1f,
        topColor: Int = 0xE6111829.toInt(),
        bottomColor: Int = 0xF20A0F1C.toInt()
    ): Drawable {
        val base = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(topColor, bottomColor)
        ).apply {
            cornerRadius = dpF(ctx, radiusDp)
            setStroke(dpF(ctx, strokeWidthDp).toInt().coerceAtLeast(1), strokeColor)
        }
        val topGlow = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x14FFFFFF, 0x00FFFFFF)
        ).apply {
            cornerRadius = dpF(ctx, radiusDp)
        }
        return LayerDrawable(arrayOf(base, topGlow))
    }

    fun glassPill(
        ctx: Context,
        fillColor: Int = 0xD90E1525.toInt(),
        strokeColor: Int = BORDER_HAIRLINE,
        radiusDp: Float = 999f
    ): Drawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dpF(ctx, radiusDp)
        setStroke(dpF(ctx, 1f).toInt().coerceAtLeast(1), strokeColor)
    }

    /**
     * Luxury champagne-gold or sapphire primary CTA gradient button drawable.
     */
    fun primaryCtaDrawable(
        ctx: Context,
        startColor: Int = 0xFFF1DAB0.toInt(),
        endColor: Int = 0xFFCDA964.toInt(),
        radiusDp: Float = 16f
    ): Drawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(startColor, endColor)
    ).apply {
        cornerRadius = dpF(ctx, radiusDp)
        setStroke(dpF(ctx, 1f).toInt().coerceAtLeast(1), 0x44FFFFFF)
    }

    fun emeraldCtaDrawable(ctx: Context, radiusDp: Float = 16f): Drawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(0xFF34D399.toInt(), 0xFF059669.toInt())
    ).apply {
        cornerRadius = dpF(ctx, radiusDp)
        setStroke(dpF(ctx, 1f).toInt().coerceAtLeast(1), 0x44FFFFFF)
    }

    fun secondaryBtnDrawable(
        ctx: Context,
        fillColor: Int = SURFACE_ELEVATED,
        strokeColor: Int = BORDER_HAIRLINE,
        radiusDp: Float = 15f
    ): Drawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dpF(ctx, radiusDp)
        setStroke(dpF(ctx, 1f).toInt().coerceAtLeast(1), strokeColor)
    }

    fun sheetDragHandle(ctx: Context): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(ctx, 16)
        }
        background = GradientDrawable().apply {
            setColor(0x40FFFFFF)
            cornerRadius = dpF(ctx, 4f)
        }
    }

    fun sheetEyebrow(ctx: Context, text: String, color: Int = GOLD_CHAMPAGNE): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 10.5f
        letterSpacing = 0.14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(color)
        setPadding(0, 0, 0, dp(ctx, 4))
    }

    fun sheetTitle(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 19f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(TEXT_PLATINUM)
        letterSpacing = -0.01f
    }

    fun sheetSubtitle(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 12.5f
        setTextColor(TEXT_MUTED)
        setLineSpacing(dpF(ctx, 2.5f), 1f)
        setPadding(0, dp(ctx, 5), 0, dp(ctx, 16))
    }

    fun actionButton(
        ctx: Context,
        title: String,
        bg: Drawable,
        textColor: Int = TEXT_PLATINUM,
        bold: Boolean = false,
        topMarginDp: Int = 10
    ): AppCompatButton = AppCompatButton(ctx).apply {
        text = title
        textSize = 13.5f
        isAllCaps = false
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        background = bg
        setPadding(dp(ctx, 16), dp(ctx, 13), dp(ctx, 16), dp(ctx, 13))
        stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(ctx, topMarginDp) }
    }

    data class PresetVisualSpec(
        @DrawableRes val iconRes: Int,
        val tintColor: Int,
        val badgeFillColor: Int,
        val borderTint: Int,
        val tagLabel: String
    )

    /**
     * Maps presets to bespoke crisp vector icons + Obsidian Titanium harmonic color accents,
     * eliminating crude system emojis from the flagship Bento Launchpad.
     */
    fun presetVisualSpec(preset: QuickPreset): PresetVisualSpec {
        return when {
            preset.id == "preset_clear_bg" || preset.title.contains("清后台") || preset.title.contains("杀后台") -> PresetVisualSpec(
                iconRes = R.drawable.ic_phone_agent,
                tintColor = EMERALD,
                badgeFillColor = 0x2234D399,
                borderTint = 0x3334D399,
                tagLabel = "AGENT"
            )
            preset.actionType == "camera" || preset.id == "preset_camera" -> PresetVisualSpec(
                iconRes = R.drawable.ic_camera,
                tintColor = AURORA_TEAL,
                badgeFillColor = 0x222DD4BF,
                borderTint = 0x332DD4BF,
                tagLabel = "VISION"
            )
            preset.actionType == "screen" || preset.id == "preset_screen" -> PresetVisualSpec(
                iconRes = R.drawable.ic_screen_share,
                tintColor = SAPPHIRE,
                badgeFillColor = 0x2260A5FA,
                borderTint = 0x3360A5FA,
                tagLabel = "SCREEN"
            )
            preset.actionType == "lasso" || preset.id == "preset_lasso" -> PresetVisualSpec(
                iconRes = R.drawable.ic_lasso,
                tintColor = GOLD_CHAMPAGNE,
                badgeFillColor = 0x22E5C98B,
                borderTint = 0x38E5C98B,
                tagLabel = "LASSO"
            )
            preset.id == "preset_board_demo" || preset.title.contains("白板") -> PresetVisualSpec(
                iconRes = R.drawable.ic_stage_board,
                tintColor = VIOLET,
                badgeFillColor = 0x22A78BFA,
                borderTint = 0x33A78BFA,
                tagLabel = "BOARD"
            )
            preset.id == "preset_hok" || preset.title.contains("游戏") -> PresetVisualSpec(
                iconRes = R.drawable.ic_gamepad,
                tintColor = EMERALD,
                badgeFillColor = 0x2234D399,
                borderTint = 0x3334D399,
                tagLabel = "AGENT"
            )
            preset.id == "preset_settings_demo" || preset.actionType == "phone_sheet" -> PresetVisualSpec(
                iconRes = R.drawable.ic_device_search,
                tintColor = AMBER,
                badgeFillColor = 0x22FBBF24,
                borderTint = 0x30FBBF24,
                tagLabel = "SYSTEM"
            )
            else -> PresetVisualSpec(
                iconRes = R.drawable.ic_sparkle,
                tintColor = GOLD_CHAMPAGNE,
                badgeFillColor = 0x22E5C98B,
                borderTint = 0x33E5C98B,
                tagLabel = "CUSTOM"
            )
        }
    }

    /**
     * Builds a luxury 32dp rounded squircle icon badge for Bento cards and sheets.
     */
    fun iconSquircle(
        ctx: Context,
        @DrawableRes iconRes: Int,
        tintColor: Int,
        fillColor: Int,
        sizeDp: Int = 32,
        iconSizeDp: Int = 17
    ): FrameLayout {
        val box = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
            background = GradientDrawable().apply {
                setColor(fillColor)
                cornerRadius = dpF(ctx, 10f)
                setStroke(dpF(ctx, 1f).toInt().coerceAtLeast(1), (tintColor and 0x00FFFFFF) or 0x38000000)
            }
        }
        val iv = ImageView(ctx).apply {
            setImageDrawable(ContextCompat.getDrawable(ctx, iconRes))
            imageTintList = ColorStateList.valueOf(tintColor)
            layoutParams = FrameLayout.LayoutParams(dp(ctx, iconSizeDp), dp(ctx, iconSizeDp), Gravity.CENTER)
        }
        box.addView(iv)
        return box
    }
}

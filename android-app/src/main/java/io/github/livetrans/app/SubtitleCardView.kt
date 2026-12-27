package io.github.livetrans.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView

/**
 * Shared subtitle card used by both the floating overlay and the settings preview.
 * Its typography, padding, rounded background and palette follow SimulSub's
 * CaptionOverlayView; LiveTrans intentionally renders translated text only.
 */
internal class SubtitleCardView(context: Context) : TextView(context) {
    data class Palette(
        val name: String,
        val foreground: Int,
        val background: Int,
        val shadow: Boolean = true,
    )

    private val cardBackground = GradientDrawable().apply {
        cornerRadius = dp(12f).toFloat()
    }

    init {
        setPadding(dp(18f), dp(10f), dp(18f), dp(10f))
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setLineSpacing(dp(2f).toFloat(), 1f)
        background = cardBackground
        applyStyle(13f, 0, 78)
    }

    fun applyStyle(
        sizeSp: Float,
        paletteIndex: Int,
        alphaPercent: Int,
        alignment: Int = 1,
        drawBackground: Boolean = true,
    ) {
        gravity = (when (alignment.coerceIn(0, 2)) {
            0 -> Gravity.LEFT
            2 -> Gravity.RIGHT
            else -> Gravity.CENTER_HORIZONTAL
        }) or Gravity.BOTTOM
        val palette = PALETTES[paletteIndex.coerceIn(PALETTES.indices)]
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp.coerceIn(5f, 36f))
        setTextColor(palette.foreground)
        val alpha = alphaPercent.coerceIn(0, 100)
        // The in-app appearance preview draws the original rounded subtitle background.
        // The floating overlay delegates its full-card background to the outer container.
        cardBackground.setColor(
            if (drawBackground) {
                (palette.background and 0x00FFFFFF) or ((alpha * 255 / 100) shl 24)
            } else {
                Color.TRANSPARENT
            }
        )
        if (palette.shadow) {
            val radius = if (alpha < 20) dp(4f).toFloat() else dp(3f).toFloat()
            setShadowLayer(radius, 0f, dp(1f).toFloat(), 0xEE000000.toInt())
        } else {
            setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        }
        cardBackground.setStroke(
            dp(0.5f).coerceAtLeast(1),
            if (drawBackground && palette.shadow && alpha >= 20) 0x1AFFFFFF else Color.TRANSPARENT
        )
        invalidate()
    }

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()

    companion object {
        val PALETTES = listOf(
            Palette("墨色", 0xFFFFFFFF.toInt(), 0xFF1A1A1E.toInt()),
            Palette("经典白", 0xFFFFFFFF.toInt(), 0xFF100E1A.toInt()),
            Palette("影院黄", 0xFFFFE066.toInt(), Color.BLACK),
            Palette("薄荷绿", 0xFFA7F3D0.toInt(), 0xFF0B1F1A.toInt()),
            Palette("天空蓝", 0xFFBAE6FD.toInt(), 0xFF0B1726.toInt()),
            Palette("樱花粉", 0xFFFBCFE8.toInt(), 0xFF24101C.toInt()),
            Palette("白底黑字", 0xFF16151C.toInt(), Color.WHITE, shadow = false),
        )
    }
}

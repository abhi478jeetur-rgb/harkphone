package com.harkphone.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable

/**
 * HarkPhone ki ek hi pehchan — main screen, floating button aur neela
 * glow kinara, teeno yahi tokens istemal karte hain.
 * Gehra kaala canvas, ek hi accent (neela), gol kone, saaf typography.
 * Koi asset/font download nahi — sab code se banta hai, app halka rehta hai.
 */
object Design {
    val Canvas: Int = Color.parseColor("#06080F")
    val Surface: Int = Color.parseColor("#10141F")
    val Surface2: Int = Color.parseColor("#171E2E")
    val Border: Int = Color.parseColor("#232B3D")
    val Text: Int = Color.parseColor("#F2F5FA")
    val Muted: Int = Color.parseColor("#93A0B4")
    val Accent: Int = Color.parseColor("#3B82F6")
    val AccentBright: Int = Color.parseColor("#60A5FA")
    val AccentDeep: Int = Color.parseColor("#1D4ED8")
    val Amber: Int = Color.parseColor("#F59E0B")
    val Grey: Int = Color.parseColor("#5B6472")
    val Danger: Int = Color.parseColor("#F87171")

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    /** Gol kone wala dabba (card / input / button ki neev). */
    fun rounded(
        context: Context,
        fill: Int,
        stroke: Int? = null,
        radiusDp: Int = 16,
        strokeDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(context, radiusDp).toFloat()
        setColor(fill)
        if (stroke != null) setStroke(dp(context, strokeDp), stroke)
    }

    /** Button ki satah: gol kone + halki ripple (dabane ka ehsaas). */
    fun buttonSurface(context: Context, fill: Int, stroke: Int? = null): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(Color.argb(48, 255, 255, 255)),
            rounded(context, fill, stroke, radiusDp = 14),
            null
        )

    /** Floating gol button ki satah. */
    fun circle(context: Context, fill: Int, stroke: Int, strokeDp: Int = 2): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            setStroke(dp(context, strokeDp), stroke)
        }
}

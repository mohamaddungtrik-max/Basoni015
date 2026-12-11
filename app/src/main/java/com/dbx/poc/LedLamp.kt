/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import kotlin.math.min

/** Lampu LED bulat: warna dan pendarnya diatur dari luar. */
class LedLamp(ctx: Context) : View(ctx) {

    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = 0xFF000000.toInt()
    }
    private var col = 0xFF1A2A1A.toInt()
    private var pendar = 0f

    fun set(warna: Int, kuatPendar: Float) {
        if (warna != col || kuatPendar != pendar) {
            col = warna
            pendar = kuatPendar
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = (44 * resources.displayMetrics.density).toInt()
        setMeasuredDimension(s, s)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f
        if (pendar > 0.05f) {
            val a = (150 * pendar).toInt().coerceIn(0, 255)
            val tengah = (a shl 24) or (col and 0x00FFFFFF)
            glow.shader = RadialGradient(
                cx, cy, r, intArrayOf(tengah, col and 0x00FFFFFF), null, Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, r, glow)
        }
        core.color = col
        canvas.drawCircle(cx, cy, r * 0.55f, core)
        core.color = 0x55FFFFFF
        canvas.drawCircle(cx - r * 0.15f, cy - r * 0.15f, r * 0.17f, core)
        canvas.drawCircle(cx, cy, r * 0.55f, rim)
    }
}

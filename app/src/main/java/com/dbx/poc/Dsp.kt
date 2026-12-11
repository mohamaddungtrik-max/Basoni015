/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import kotlin.math.log10

internal const val SR = 48000
internal const val FRAMES = 480 // 10 ms per putaran

fun clip16(x: Float): Short =
    (if (x > 32767f) 32767f else if (x < -32768f) -32768f else x).toInt().toShort()

/**
 * Penyangga melingkar satu-penulis / satu-pembaca tanpa kunci.
 * Penulis = thread rekam, pembaca = thread mixer.
 */
class ShortRing(minSize: Int) {
    private val cap: Int
    private val mask: Long
    private val buf: ShortArray

    @Volatile private var head = 0L // total yang sudah ditulis
    @Volatile private var tail = 0L // total yang sudah dibaca

    init {
        var c = 1
        while (c < minSize) c = c shl 1
        cap = c
        mask = (c - 1).toLong()
        buf = ShortArray(c)
    }

    fun available(): Int = (head - tail).toInt()

    /** Tulis semua atau tidak sama sekali (supaya potongan tidak terpotong separuh). */
    fun writeAll(src: ShortArray, n: Int): Boolean {
        val h = head
        if (cap - (h - tail).toInt() < n) return false
        for (i in 0 until n) buf[((h + i) and mask).toInt()] = src[i]
        head = h + n
        return true
    }

    fun read(dst: ShortArray, n: Int): Int = read(dst, 0, n)

    fun read(dst: ShortArray, offset: Int, n: Int): Int {
        val t = tail
        val av = (head - t).toInt()
        val k = if (n < av) n else av
        for (i in 0 until k) dst[offset + i] = buf[((t + i) and mask).toInt()]
        tail = t + k
        return k
    }

    fun drop(n: Int) {
        val av = (head - tail).toInt()
        tail += if (n < av) n else av
    }
}

// ---------------------------------------------------------------- lampu LED

private val PEAK_STOPS = floatArrayOf(-70f, -50f, -30f, -14f, -6f, -1f)
private val GR_STOPS = floatArrayOf(0f, 0.5f, 2f, 4f, 7f, 10f)

// mati -> hijau redup -> hijau terang -> kuning -> jingga -> merah
private val LED_COLS = intArrayOf(
    0xFF1A2A1A.toInt(),
    0xFF1E6E2C.toInt(),
    0xFF35F05A.toInt(),
    0xFFFFE600.toInt(),
    0xFFFF8A00.toInt(),
    0xFFFF1E1E.toInt()
)

private fun mixColor(a: Int, b: Int, t: Float): Int {
    fun ch(s: Int): Int {
        val x = (a shr s) and 0xFF
        val y = (b shr s) and 0xFF
        return (x + (y - x) * t).toInt()
    }
    return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

private fun ramp(v: Float, stops: FloatArray): Int {
    if (v <= stops[0]) return LED_COLS[0]
    for (i in 1 until stops.size) {
        if (v <= stops[i]) {
            val t = (v - stops[i - 1]) / (stops[i] - stops[i - 1])
            return mixColor(LED_COLS[i - 1], LED_COLS[i], t)
        }
    }
    return LED_COLS[LED_COLS.size - 1]
}

/** Puncak dalam dBFS -> warna lampu. */
fun ledColorPeak(db: Float): Int = ramp(db, PEAK_STOPS)

/** Seberapa besar limiter menekan (dB) -> warna lampu. */
fun ledColorGr(reductionDb: Float): Int = ramp(reductionDb, GR_STOPS)

/** Kekuatan cahaya (0..1) dari dBFS, untuk pendar di sekitar lampu. */
fun ledGlowPeak(db: Float): Float = ((db + 60f) / 50f).coerceIn(0f, 1f)

fun peakToDb(p: Int): Float = if (p <= 0) -100f else 20f * log10(p / 32768f)

package com.libraknows.key2notes.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/** Windowed-sinc resampler (anti-aliased), using a precomputed kernel table. */
object Resampler {
    private const val HALF_TAPS = 16
    private const val TABLE_RES = 256

    fun resample(x: FloatArray, inRate: Int, outRate: Int, onProgress: (Float) -> Unit = {}): FloatArray {
        if (inRate == outRate || x.isEmpty()) return x
        val ratio = outRate.toDouble() / inRate
        val cutoff = min(1.0, ratio) * 0.94
        val support = HALF_TAPS / cutoff // half width, in input samples

        val tableLen = (support * TABLE_RES).toInt() + 2
        val table = FloatArray(tableLen) { j ->
            val d = j.toDouble() / TABLE_RES
            if (d >= support) 0f else {
                val s = if (d == 0.0) 1.0 else sin(PI * cutoff * d) / (PI * cutoff * d)
                val w = 0.5 + 0.5 * cos(PI * d / support) // Hann
                (cutoff * s * w).toFloat()
            }
        }

        val outLen = floor(x.size * ratio).toInt()
        val out = FloatArray(outLen)
        val step = (outLen / 50).coerceAtLeast(1)
        for (n in 0 until outLen) {
            val t = n / ratio
            val start = ceil(t - support).toInt().coerceAtLeast(0)
            val end = floor(t + support).toInt().coerceAtMost(x.size - 1)
            var acc = 0f
            for (i in start..end) {
                val pos = kotlin.math.abs(t - i) * TABLE_RES
                val j = pos.toInt()
                if (j >= tableLen - 1) continue
                val frac = (pos - j).toFloat()
                val k = table[j] + (table[j + 1] - table[j]) * frac
                acc += x[i] * k
            }
            out[n] = acc
            if (n % step == 0) onProgress(n.toFloat() / outLen)
        }
        return out
    }
}

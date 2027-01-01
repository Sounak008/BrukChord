package com.music.bitchord.playback.karaoke

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Pure-Kotlin polyphase Blackman-windowed sinc resampler for Karaoke fallback.
 *
 * Used whenever [com.music.bitchord.playback.smart.MelSpectrogram.resample] is
 * unavailable (e.g., `libbitchord_analysis.so` failed to load on a device, or
 * a short end-of-track chunk produces zero samples). Caches filter banks per
 * `(inputRate, outputRate)` so repeated 5.5 s chunks at 48 / 88.2 / 96 / 176.4 /
 * 192 kHz stay fast on ART.
 */
object NvsResampler {
    private const val ZERO_CROSSINGS = 16
    private const val MAX_PHASES = 1024

    private class FilterBank(
        val up: Int,
        val down: Int,
        val reach: Int,
        val taps: Int,
        /** Row-major `[up][taps]` normalized unity-gain Blackman-sinc weights. */
        val weights: FloatArray,
    )

    private val cache = HashMap<Pair<Long, Long>, FilterBank>()

    fun resample(samples: FloatArray, inputRate: Double, outputRate: Double): FloatArray {
        if (samples.isEmpty() || inputRate <= 0.0 || outputRate <= 0.0) return FloatArray(0)
        if (abs(inputRate - outputRate) < 1e-6) return samples

        val inWhole = wholeRateOrNull(inputRate)
        val outWhole = wholeRateOrNull(outputRate)
        if (inWhole != null && outWhole != null) {
            val bank = filterBankFor(inWhole, outWhole)
            if (bank != null) {
                val out = runPolyphase(samples, bank)
                if (out.isNotEmpty()) return out
            }
        }
        return runLinearFallback(samples, outputRate / inputRate)
    }

    private fun wholeRateOrNull(rate: Double): Long? {
        val rounded = rate.roundToLong()
        return if (rounded >= 1L && abs(rate - rounded.toDouble()) <= 1e-6) rounded else null
    }

    private fun gcd(a: Long, b: Long): Long {
        var x = a
        var y = b
        while (y != 0L) {
            val t = x % y
            x = y
            y = t
        }
        return x
    }

    private fun sinc(x: Double): Double {
        if (abs(x) < 1e-12) return 1.0
        val s = PI * x
        return sin(s) / s
    }

    private fun blackman(position: Double): Double =
        0.42 - 0.5 * cos(2.0 * PI * position) + 0.08 * cos(4.0 * PI * position)

    private fun kernelAt(offset: Double, cutoff: Double, halfWidth: Double): Double {
        val d = abs(offset)
        if (d >= halfWidth) return 0.0
        val window = blackman((d + halfWidth) / (2.0 * halfWidth))
        return 2.0 * cutoff * sinc(2.0 * cutoff * d) * window
    }

    private fun filterBankFor(inputRate: Long, outputRate: Long): FilterBank? {
        val key = inputRate to outputRate
        synchronized(cache) {
            cache[key]?.let { return it }
        }
        val d = gcd(inputRate, outputRate)
        val up = outputRate / d
        val down = inputRate / d
        if (up > MAX_PHASES || up <= 0L || down <= 0L) return null

        val ratio = up.toDouble() / down.toDouble()
        val cutoff = 0.5 * min(1.0, ratio)
        val halfWidth = ZERO_CROSSINGS.toDouble() / (2.0 * cutoff)
        val reach = ceil(halfWidth).toInt() + 1
        val taps = 2 * reach + 1
        val weights = FloatArray(up.toInt() * taps)
        val row = DoubleArray(taps)

        for (phase in 0 until up.toInt()) {
            val fraction = phase.toDouble() / up.toDouble()
            var sum = 0.0
            for (k in 0 until taps) {
                val w = kernelAt(fraction - (k - reach).toDouble(), cutoff, halfWidth)
                row[k] = w
                sum += w
            }
            val inv = if (sum != 0.0) 1.0 / sum else 0.0
            val base = phase * taps
            for (k in 0 until taps) {
                weights[base + k] = (row[k] * inv).toFloat()
            }
        }
        val bank = FilterBank(up.toInt(), down.toInt(), reach, taps, weights)
        synchronized(cache) {
            if (cache.size > 16) cache.clear()
            cache[key] = bank
        }
        return bank
    }

    private fun runPolyphase(input: FloatArray, bank: FilterBank): FloatArray {
        val outCount = floor(input.size.toDouble() * bank.up / bank.down).toInt()
        if (outCount <= 0) return FloatArray(0)
        val out = FloatArray(outCount)
        val up = bank.up.toLong()
        val down = bank.down.toLong()
        val reach = bank.reach
        val taps = bank.taps
        val weights = bank.weights
        val size = input.size

        for (i in 0 until outCount) {
            val pos = i.toLong() * down
            val whole = (pos / up).toInt()
            val phase = (pos % up).toInt()
            val wBase = phase * taps
            val first = whole - reach
            if (first >= 0 && first + taps <= size) {
                var sum = 0f
                for (k in 0 until taps) {
                    sum += weights[wBase + k] * input[first + k]
                }
                out[i] = sum
            } else {
                var sum = 0.0
                var weightSum = 0.0
                for (k in 0 until taps) {
                    val idx = (first + k).coerceIn(0, size - 1)
                    val w = weights[wBase + k].toDouble()
                    sum += w * input[idx].toDouble()
                    weightSum += w
                }
                out[i] = if (weightSum != 0.0) (sum / weightSum).toFloat() else 0f
            }
        }
        return out
    }

    private fun runLinearFallback(input: FloatArray, ratio: Double): FloatArray {
        val outCount = maxOf(1, floor(input.size * ratio).toInt())
        val out = FloatArray(outCount)
        val last = input.size - 1
        for (i in 0 until outCount) {
            val src = i / ratio
            val idx0 = floor(src).toInt().coerceIn(0, last)
            val idx1 = (idx0 + 1).coerceAtMost(last)
            val frac = (src - idx0).toFloat()
            out[i] = input[idx0] + (input[idx1] - input[idx0]) * frac
        }
        return out
    }
}

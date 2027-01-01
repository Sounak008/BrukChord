package com.music.bitchord.playback.karaoke

import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exact PyTorch-compatible STFT / iSTFT codec for `cwuom/neri-vocal-separation`:
 *  - Periodic Hann window `0.5 * (1 - cos(2πn / nFft))`
 *  - Center-aligned reflect padding (`pad = nFft / 2`)
 *  - Plane order matching `nvs/stft.py`: `[L_re, R_re, L_im, R_im]`
 *  - Per-window RMS loudness normalization (`TARGET_RMS = 0.1`, `RMS_FLOOR = 1e-3`)
 *  - Supports any power-of-2 [nFft] (4096 for `nvs-m-v1`, 2048 for `nvs-p-v5`).
 */
internal class NvsStft(
    val nFft: Int,
    val hop: Int,
    val bins: Int,
    val frames: Int,
) {
    init {
        require(nFft > 0 && (nFft and (nFft - 1)) == 0) { "nFft must be a power of 2: $nFft" }
        require(bins <= nFft / 2 + 1)
    }

    val chunkSamples: Int = (frames - 1) * hop
    private val halfFft = nFft / 2
    private val planeSize = bins * frames

    private val window = FloatArray(nFft) { n ->
        (0.5 * (1.0 - cos(2.0 * PI * n / nFft))).toFloat()
    }
    private val cosTab = FloatArray(nFft / 2) { cos(2.0 * PI * it / nFft).toFloat() }
    private val sinTab = FloatArray(nFft / 2) { sin(2.0 * PI * it / nFft).toFloat() }
    private val rev = IntArray(nFft).also { table ->
        var j = 0
        for (i in 1 until nFft) {
            var bit = nFft shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            table[i] = j
        }
    }

    private val re = FloatArray(nFft)
    private val im = FloatArray(nFft)
    private val waveOut = FloatArray(chunkSamples + nFft)
    private val winSqSum = FloatArray(chunkSamples + nFft)
    // Staging array avoids ~2M per-element direct ByteBufferAsFloatBuffer calls per chunk,
    // which are ~5x slower on ART than a single bulk get/put.
    private val staging = FloatArray(PLANES * planeSize)

    /**
     * Computes RMS loudness gain over `[validSamples]` real stereo samples and writes the
     * normalized complex spectrum `[1, 4, bins, frames]` into direct buffer [out].
     */
    fun analyze(left: FloatArray, right: FloatArray, validSamples: Int, out: FloatBuffer): Float {
        val count = validSamples.coerceIn(0, chunkSamples)
        var sumSq = 0.0
        for (i in 0 until count) {
            val l = left[i].toDouble()
            val r = right[i].toDouble()
            sumSq += l * l + r * r
        }
        val rms = if (count > 0) sqrt(sumSq / (count * 2.0)).toFloat() else 0f
        val gain = TARGET_RMS / max(rms, RMS_FLOOR)

        analyzeChannel(left, gain, rePlane = 0, imPlane = 2)
        analyzeChannel(right, gain, rePlane = 1, imPlane = 3)
        out.clear()
        out.put(staging)
        out.rewind()
        return gain
    }

    private fun analyzeChannel(
        samples: FloatArray,
        gain: Float,
        rePlane: Int,
        imPlane: Int,
    ) {
        val reBase = rePlane * planeSize
        val imBase = imPlane * planeSize
        val last = chunkSamples - 1
        for (t in 0 until frames) {
            val centre = t * hop
            val start = centre - halfFft
            for (n in 0 until nFft) {
                val idx = reflectIndex(start + n, last)
                val s = if (idx < samples.size) samples[idx] else 0f
                re[n] = s * gain * window[n]
                im[n] = 0f
            }
            fft(re, im, inverse = false)
            for (k in 0 until bins) {
                val pos = k * frames + t
                staging[reBase + pos] = re[k]
                staging[imBase + pos] = im[k]
            }
        }
    }

    /**
     * Converts `[1, 4, bins, frames]` vocal spectrum [spec] back into planar stereo PCM
     * (`outLeft`, `outRight`, length >= [chunkSamples]) divided by [gain].
     */
    fun synthesize(spec: FloatBuffer, gain: Float, outLeft: FloatArray, outRight: FloatArray) {
        spec.rewind()
        spec.get(staging)
        spec.rewind()
        val invGain = 1f / gain
        synthesizeChannel(rePlane = 0, imPlane = 2, invGain = invGain, out = outLeft)
        synthesizeChannel(rePlane = 1, imPlane = 3, invGain = invGain, out = outRight)
    }

    private fun synthesizeChannel(
        rePlane: Int,
        imPlane: Int,
        invGain: Float,
        out: FloatArray,
    ) {
        val reBase = rePlane * planeSize
        val imBase = imPlane * planeSize
        waveOut.fill(0f)
        winSqSum.fill(0f)

        for (t in 0 until frames) {
            re.fill(0f)
            im.fill(0f)
            for (k in 0 until bins) {
                val pos = k * frames + t
                re[k] = staging[reBase + pos]
                im[k] = staging[imBase + pos]
            }
            for (k in 1 until halfFft) {
                re[nFft - k] = re[k]
                im[nFft - k] = -im[k]
            }
            fft(re, im, inverse = true)
            val start = t * hop
            for (n in 0 until nFft) {
                val w = window[n]
                waveOut[start + n] += re[n] * w
                winSqSum[start + n] += w * w
            }
        }
        for (i in 0 until chunkSamples) {
            val denom = winSqSum[i + halfFft]
            out[i] = if (denom > 1e-8f) (waveOut[i + halfFft] / denom) * invGain else 0f
        }
    }

    private fun reflectIndex(raw: Int, last: Int): Int {
        if (last <= 0) return 0
        var i = raw
        if (i < 0) i = -i
        if (i > last) {
            val period = 2 * last
            val m = i % period
            i = if (m <= last) m else period - m
        }
        return i
    }

    private fun fft(aRe: FloatArray, aIm: FloatArray, inverse: Boolean) {
        val n = nFft
        for (i in 0 until n) {
            val j = rev[i]
            if (i < j) {
                var t = aRe[i]; aRe[i] = aRe[j]; aRe[j] = t
                t = aIm[i]; aIm[i] = aIm[j]; aIm[j] = t
            }
        }
        val sign = if (inverse) 1f else -1f
        var length = 2
        while (length <= n) {
            val half = length / 2
            val stride = n / length
            var start = 0
            while (start < n) {
                for (k in 0 until half) {
                    val wr = cosTab[k * stride]
                    val wi = sign * sinTab[k * stride]
                    val a = start + k
                    val b = a + half
                    val tr = aRe[b] * wr - aIm[b] * wi
                    val ti = aRe[b] * wi + aIm[b] * wr
                    aRe[b] = aRe[a] - tr
                    aIm[b] = aIm[a] - ti
                    aRe[a] += tr
                    aIm[a] += ti
                }
                start += length
            }
            length = length shl 1
        }
        if (inverse) {
            val inv = 1f / n
            for (i in 0 until n) {
                aRe[i] *= inv
                aIm[i] *= inv
            }
        }
    }

    companion object {
        const val TARGET_RMS = 0.1f
        const val RMS_FLOOR = 1e-3f
        const val PLANES = 4
    }
}

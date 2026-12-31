package com.music.bitchord.playback.karaoke

import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class NvsStftTest {

    @Test
    fun roundTripStandard4096() {
        verifyRoundTrip(nFft = 4096, hop = 1024, bins = 2048, frames = 32)
    }

    @Test
    fun roundTripUltra2048() {
        verifyRoundTrip(nFft = 2048, hop = 441, bins = 1024, frames = 32)
    }

    private fun verifyRoundTrip(nFft: Int, hop: Int, bins: Int, frames: Int) {
        val codec = NvsStft(nFft = nFft, hop = hop, bins = bins, frames = frames)
        val len = codec.chunkSamples
        val left = FloatArray(len) { i ->
            (0.4 * sin(2.0 * PI * 440.0 * i / 44100.0) +
                0.25 * cos(2.0 * PI * 2300.0 * i / 44100.0)).toFloat()
        }
        val right = FloatArray(len) { i ->
            (0.35 * sin(2.0 * PI * 880.0 * i / 44100.0) -
                0.2 * cos(2.0 * PI * 5100.0 * i / 44100.0)).toFloat()
        }
        val spec = ByteBuffer
            .allocateDirect(4 * bins * frames * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        val gain = codec.analyze(left, right, len, spec)
        val outL = FloatArray(len)
        val outR = FloatArray(len)
        codec.synthesize(spec, gain, outL, outR)

        // Check interior samples away from boundary padding for tight reconstruction.
        var maxErr = 0f
        for (i in nFft until len - nFft) {
            maxErr = maxOf(maxErr, abs(outL[i] - left[i]), abs(outR[i] - right[i]))
        }
        assertTrue("STFT round-trip error too high ($maxErr) for nFft=$nFft hop=$hop", maxErr < 0.01f)
    }
}

package com.music.bitchord.playback.karaoke

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class NvsResamplerTest {

    @Test
    fun sameRateReturnsInputUnchanged() {
        val input = FloatArray(128) { it / 128f }
        val out = NvsResampler.resample(input, 44100.0, 44100.0)
        assertSame(input, out)
    }

    @Test
    fun resamples48k96kAnd192kTo44100WithExpectedLength() {
        for (rate in listOf(48000.0, 88200.0, 96000.0, 176400.0, 192000.0)) {
            val seconds = 0.25
            val n = (rate * seconds).toInt()
            val input = FloatArray(n) { i -> sin(2.0 * PI * 440.0 * i / rate).toFloat() }
            val out = NvsResampler.resample(input, rate, 44100.0)
            val expected = (n * 44100.0 / rate).toInt()
            assertTrue("rate=$rate expected~$expected got=${out.size}", abs(out.size - expected) <= 1)
            // Verify interior samples closely track a 440 Hz sine wave at 44.1 kHz.
            var maxErr = 0f
            for (i in 200 until out.size - 200) {
                val ref = sin(2.0 * PI * 440.0 * i / 44100.0).toFloat()
                val err = abs(out[i] - ref)
                if (err > maxErr) maxErr = err
            }
            assertTrue("rate=$rate maxErr=$maxErr", maxErr < 0.02f)
        }
    }

    @Test
    fun preservesDcUnityGain() {
        val input = FloatArray(4800) { 0.5f }
        val out = NvsResampler.resample(input, 48000.0, 44100.0)
        assertTrue(out.isNotEmpty())
        for (sample in out) {
            assertEquals(0.5f, sample, 1e-3f)
        }
    }

    @Test
    fun handlesSingleSampleTailWithoutReturningEmpty() {
        val out = NvsResampler.resample(floatArrayOf(0.25f), 48000.0, 44100.0)
        assertEquals(1, out.size)
        assertEquals(0.25f, out[0], 1e-5f)
    }
}

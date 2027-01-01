package com.music.bitchord.playback.smart

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioDecoderPcmTest {

    @Test
    fun bytesPerSampleMatchesLinearPcmEncodings() {
        assertEquals(1, AudioDecoder.bytesPerSample(C.ENCODING_PCM_8BIT))
        assertEquals(2, AudioDecoder.bytesPerSample(C.ENCODING_PCM_16BIT))
        assertEquals(3, AudioDecoder.bytesPerSample(C.ENCODING_PCM_24BIT))
        assertEquals(4, AudioDecoder.bytesPerSample(C.ENCODING_PCM_32BIT))
        assertEquals(4, AudioDecoder.bytesPerSample(C.ENCODING_PCM_FLOAT))
    }

    @Test
    fun decodes8BitUnsignedPcm() {
        val buf = ByteBuffer.wrap(byteArrayOf(0, 128.toByte(), 255.toByte())).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(-1f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_8BIT), 1e-4f)
        assertEquals(0f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_8BIT), 1e-4f)
        assertEquals(127f / 128f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_8BIT), 1e-4f)
    }

    @Test
    fun decodes16BitSignedPcm() {
        val buf = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(Short.MIN_VALUE)
        buf.putShort(0)
        buf.putShort(Short.MAX_VALUE)
        buf.flip()
        assertEquals(-1f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_16BIT), 1e-5f)
        assertEquals(0f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_16BIT), 1e-5f)
        assertEquals(32767f / 32768f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_16BIT), 1e-5f)
    }

    @Test
    fun decodes24BitPackedSignedPcm() {
        // -8388608 (0x800000), 0 (0x000000), +8388607 (0x7FFFFF) in little-endian 3-byte packing.
        val bytes = byteArrayOf(
            0x00, 0x00, 0x80.toByte(),
            0x00, 0x00, 0x00,
            0xFF.toByte(), 0xFF.toByte(), 0x7F,
        )
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(-1f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_24BIT), 1e-6f)
        assertEquals(0f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_24BIT), 1e-6f)
        assertEquals(8388607f / 8388608f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_24BIT), 1e-6f)
    }

    @Test
    fun decodes32BitSignedPcm() {
        val buf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(Int.MIN_VALUE)
        buf.putInt(0)
        buf.putInt(Int.MAX_VALUE)
        buf.flip()
        assertEquals(-1f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_32BIT), 1e-6f)
        assertEquals(0f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_32BIT), 1e-6f)
        assertEquals(1f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_32BIT), 1e-6f)
    }

    @Test
    fun decodesFloat32PcmAndSanitizesNonFinite() {
        val buf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        buf.putFloat(-0.5f)
        buf.putFloat(0.75f)
        buf.putFloat(Float.NaN)
        buf.putFloat(Float.POSITIVE_INFINITY)
        buf.flip()
        assertEquals(-0.5f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_FLOAT), 1e-6f)
        assertEquals(0.75f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_FLOAT), 1e-6f)
        assertEquals(0f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_FLOAT), 1e-6f)
        assertEquals(0f, AudioDecoder.readPcmSample(buf, C.ENCODING_PCM_FLOAT), 1e-6f)
    }
}

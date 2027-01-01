/*
 * Modeled on Orchard's own AudioDecoder (https://github.com/SFG5453/Orchard),
 * scoped down to the platform MediaCodec path — Orchard prefers a native
 * libopus decode with the platform decoder as its documented fallback; this
 * only needs the fallback, since BitChord has no reason to carry a second
 * Opus decoder purely for background analysis.
 *
 * Copyright (C) 2026 Kushagra Singh
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or (at your
 * option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.music.bitchord.playback.smart

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import com.music.bitchord.playback.AudioOutputPolicy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Decodes a region of a cached track to mono float PCM, for [TrackAnalyzer].
 *
 * Only a region: a transition only ever reads the tail of the outgoing track
 * and the head of the incoming one, not either track in full, and decoding a
 * whole album's worth of audio to analyse thirty seconds of it would cost
 * battery for nothing.
 *
 * Everything here is best-effort. A codec that will not configure, a
 * container Android cannot parse, a region past the end — all return null,
 * and the caller falls back to no analysis, which the transition policy
 * already handles as its bottom rung.
 */
object AudioDecoder {

    private const val TAG = "BitChordAudioDecoder"
    private const val TIMEOUT_US = 10_000L

    /** Decoded mono PCM at the container's own sample rate; the caller resamples. */
    data class Pcm(val samples: FloatArray, val sampleRate: Double)

    /**
     * Decoded planar stereo PCM at the container's own sample rate.
     *
     * Planar rather than interleaved because the only consumer is the vocal
     * front end, which wants one array per channel; a mono source is widened
     * by sharing the same samples on both sides, which is what the model was
     * trained to see for centre-panned material anyway.
     */
    data class StereoPcm(val left: FloatArray, val right: FloatArray, val sampleRate: Double)

    /**
     * Reads the audio duration a fully-cached container advertises, without
     * decoding it. Queue metadata isn't always trustworthy, so this is the
     * fallback [TrackAnalyzer] reaches for when a track's own duration is
     * missing or non-finite.
     */
    fun containerDurationSeconds(source: MediaDataSource): Double? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(source)
            (0 until extractor.trackCount)
                .mapNotNull { index ->
                    val format = extractor.getTrackFormat(index)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: return@mapNotNull null
                    if (!mime.startsWith("audio/") || !format.containsKey(MediaFormat.KEY_DURATION)) {
                        return@mapNotNull null
                    }
                    format.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 }?.div(1_000_000.0)
                }
                .maxOrNull()
                ?.takeIf { it.isFinite() && it > 0 }
        } catch (error: Exception) {
            Log.w(TAG, "Could not read duration from cached media", error)
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Decodes [startSeconds] to [endSeconds] of [source], downmixed to mono at
     * the container's native rate.
     *
     * The extractor seeks to the closest sync sample at or before the
     * requested start, so a little more audio than asked for may come back at
     * the front; the caller is given the real start via the returned offset
     * so frame indices still map to true track times.
     *
     * [abort] is polled once per pass of the decode loop; answering true
     * abandons the decode as if it had failed. A whole-track decode is the
     * longest single thing analysis does, and it holds tens of megabytes of
     * PCM while it runs, so the caller that no longer wants the answer wants
     * it stopped rather than merely ignored.
     */
    fun decodeRegion(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean = { false },
    ): Pair<Pcm, Double>? {
        val chunks = ArrayList<FloatArray>()
        val decoded = decodeRaw(source, startSeconds, endSeconds, abort) { buffer, info, channels, _, encoding ->
            chunks += toMono(buffer, info, channels, encoding)
        } ?: return null
        return Pcm(flatten(chunks), decoded.first) to decoded.second
    }

    /**
     * As [decodeRegion], but keeping the two channels apart.
     *
     * Only the vocal front end needs this: open-unmix was trained on stereo,
     * and handing it a duplicated mono mix throws away the very stereo
     * information it uses to tell a centred vocal from the instruments
     * around it.
     */
    fun decodeRegionStereo(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean = { false },
    ): Pair<StereoPcm, Double>? {
        val left = ArrayList<FloatArray>()
        val right = ArrayList<FloatArray>()
        val decoded = decodeRaw(source, startSeconds, endSeconds, abort) { buffer, info, channels, _, encoding ->
            toStereo(buffer, info, channels, encoding, left, right)
        } ?: return null
        return StereoPcm(flatten(left), flatten(right), decoded.first) to decoded.second
    }

    /**
     * As [decodeRegion], but handing each decoded mono chunk to [onChunk] instead
     * of keeping it, so a caller that only reduces the audio never holds the
     * region. Returns the output rate paired with the region's real start.
     */
    fun streamRegion(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean = { false },
        onChunk: (samples: FloatArray, atSeconds: Double, sampleRate: Int) -> Unit,
    ): Pair<Double, Double>? =
        decodeRaw(source, startSeconds, endSeconds, abort) { buffer, info, channels, rate, encoding ->
            onChunk(toMono(buffer, info, channels, encoding), info.presentationTimeUs / 1_000_000.0, rate)
        }

    /** Concatenates the decoded chunks into one contiguous buffer. */
    private fun flatten(chunks: List<FloatArray>): FloatArray {
        val samples = FloatArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(samples, offset)
            offset += chunk.size
        }
        return samples
    }

    /**
     * Common contract for sequential stereo chunk readers used by
     * [com.music.bitchord.playback.karaoke.NvsVocalEngine].
     */
    interface StereoChunkReader : AutoCloseable {
        fun describe(): String = javaClass.simpleName
        fun readRegion(startSec: Double, endSec: Double): Pair<StereoPcm, Double>?
        fun canContinueTo(nextStartSec: Double): Boolean
    }

    /**
     * Runs the decode loop, handing each output buffer to [onBuffer], and
     * returns the output sample rate paired with the region's real start.
     *
     * Shared by the mono and stereo entry points so there is one dequeue loop
     * to get right rather than two that can drift apart; all that differs
     * between them is how a buffer is reduced, which is what [onBuffer] owns.
     */
    private fun decodeRaw(
        source: MediaDataSource,
        startSeconds: Double,
        endSeconds: Double,
        abort: () -> Boolean,
        onBuffer: (ByteBuffer, MediaCodec.BufferInfo, Int, Int, Int) -> Unit,
    ): Pair<Double, Double>? {
        if (endSeconds <= startSeconds) return null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(source)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null

            val startUs = (startSeconds * 1_000_000).toLong()
            val endUs = (endSeconds * 1_000_000).toLong()
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            codec = createAudioDecoder(mime) ?: return null
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var outputChannels = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 1
            var outputRate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 0
            var outputEncoding = format.intOrNull(MediaFormat.KEY_PCM_ENCODING) ?: C.ENCODING_PCM_16BIT
            var actualStartSeconds = -1.0
            var sawFirstSample = false
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                // Polled at the top of the loop rather than only around the
                // model passes that follow: everything decoded so far goes with
                // it, and on a long track that is most of what the analysis
                // costs in both time and heap. `finally` still tears the codec
                // and extractor down.
                if (abort()) return null
                // Every free input slot is filled, and every ready output
                // drained, before anything waits. Feeding one packet and then
                // blocking for its frame left the loop waiting on the codec's
                // latency once per 20 ms Opus frame: about 6 ms each, which is
                // most of what decoding a region cost. It only blocks now when
                // neither side could move.
                var progressed = false
                while (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(0L)
                    if (inputIndex < 0) break
                    val inputBuffer = codec.getInputBuffer(inputIndex) ?: break
                    progressed = true
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    val sampleTimeUs = extractor.sampleTime
                    if (sampleSize < 0 || (sampleTimeUs in 0..Long.MAX_VALUE && sampleTimeUs > endUs)) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs, 0)
                        extractor.advance()
                    }
                }

                var timeout = if (progressed) 0L else TIMEOUT_US
                while (!outputDone) {
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeout)
                    if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    timeout = 0L
                    when (outputIndex) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFormat = codec.outputFormat
                            outputRate = newFormat.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: outputRate
                            outputChannels = newFormat.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: outputChannels
                            outputEncoding = newFormat.intOrNull(MediaFormat.KEY_PCM_ENCODING) ?: outputEncoding
                        }
                        MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                        else -> if (outputIndex >= 0) {
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                            }
                            if (bufferInfo.size > 0) {
                                if (!sawFirstSample) {
                                    actualStartSeconds = bufferInfo.presentationTimeUs / 1_000_000.0
                                    sawFirstSample = true
                                }
                                codec.getOutputBuffer(outputIndex)?.let { output ->
                                    onBuffer(output, bufferInfo, outputChannels, outputRate, outputEncoding)
                                }
                                if (bufferInfo.presentationTimeUs > endUs) outputDone = true
                            }
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }

            if (!sawFirstSample || outputRate <= 0) return null
            return outputRate.toDouble() to actualStartSeconds
        } catch (error: Exception) {
            Log.w(TAG, "Region decode failed", error)
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * Picks a platform [MediaCodec] decoder for [mime]:
     *  - Returns null for ALAC when FFmpeg is available, letting
     *    [com.music.bitchord.playback.karaoke.Media3StereoReader] decode ALAC reliably.
     *  - For FLAC, prefers software codecs and excludes Samsung's broken float codec.
     */
    private fun createAudioDecoder(mime: String): MediaCodec? {
        if (mime == MimeTypes.AUDIO_ALAC && runCatching { FfmpegLibrary.supportsFormat(mime) }.getOrDefault(false)) {
            return null
        }
        if (mime == MimeTypes.AUDIO_FLAC) {
            val candidates = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
                    .filterNot { AudioOutputPolicy.isUnsafeFloatFlacDecoder(it.name) }
                    .sortedBy { info ->
                        val lower = info.name.lowercase()
                        if (lower.startsWith("c2.android.") || lower.startsWith("omx.google.")) 0 else 1
                    }
            }.getOrDefault(emptyList())
            for (info in candidates) {
                val created = runCatching { MediaCodec.createByCodecName(info.name) }.getOrNull()
                if (created != null) return created
            }
        }
        return runCatching { MediaCodec.createDecoderByType(mime) }
            .onFailure { Log.w(TAG, "No decoder for $mime", it) }
            .getOrNull()
    }

    /** Bytes per individual PCM sample for [pcmEncoding] (defaults to 2 for 16-bit). */
    internal fun bytesPerSample(pcmEncoding: Int): Int = when (pcmEncoding) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 2
    }

    /** Reads one normalized float sample in `[-1, 1]` from a little-endian [buffer]. */
    internal fun readPcmSample(buffer: ByteBuffer, pcmEncoding: Int): Float = when (pcmEncoding) {
        C.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 0xFF) - 128) / 128f
        C.ENCODING_PCM_24BIT -> {
            val b0 = buffer.get().toInt() and 0xFF
            val b1 = buffer.get().toInt() and 0xFF
            val b2 = buffer.get().toInt() // sign-extended high byte
            (((b2 shl 16) or (b1 shl 8) or b0).toFloat()) / 8388608f
        }
        C.ENCODING_PCM_32BIT -> (buffer.getInt().toDouble() / 2147483648.0).toFloat()
        C.ENCODING_PCM_FLOAT -> buffer.getFloat().let { if (it.isFinite()) it else 0f }
        else -> buffer.getShort().toFloat() / 32768f
    }

    /** Downmixes one linear PCM output buffer (8/16/24/32-bit int or Float32) to mono float in [-1, 1]. */
    private fun toMono(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        channels: Int,
        pcmEncoding: Int = C.ENCODING_PCM_16BIT,
    ): FloatArray {
        val safeChannels = max(1, channels)
        val view = buffer.duplicate().apply {
            order(ByteOrder.LITTLE_ENDIAN)
            position(info.offset)
            limit(info.offset + info.size)
        }
        val frameBytes = safeChannels * bytesPerSample(pcmEncoding)
        val frames = view.remaining() / frameBytes
        val mono = FloatArray(frames)
        for (index in 0 until frames) {
            var sum = 0f
            for (c in 0 until safeChannels) sum += readPcmSample(view, pcmEncoding)
            mono[index] = sum / safeChannels.toFloat()
        }
        return mono
    }

    /**
     * Splits one linear PCM output buffer (8/16/24/32-bit int or Float32) into planar
     * left/right float in [-1, 1], appending each to its own accumulator.
     *
     * A mono source is widened by giving both sides the same samples, and
     * anything above two channels keeps only the first two: the model's input
     * is stereo, and a downmix of a 5.1 track would put the centre channel —
     * where the vocal usually is — into both sides at half level, which is
     * the opposite of helpful for telling a vocal apart from the bed.
     */
    private fun toStereo(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        channels: Int,
        pcmEncoding: Int = C.ENCODING_PCM_16BIT,
        left: MutableList<FloatArray>,
        right: MutableList<FloatArray>,
    ) {
        val safeChannels = max(1, channels)
        val view = buffer.duplicate().apply {
            order(ByteOrder.LITTLE_ENDIAN)
            position(info.offset)
            limit(info.offset + info.size)
        }
        val sampleBytes = bytesPerSample(pcmEncoding)
        val frames = view.remaining() / (safeChannels * sampleBytes)
        val leftChunk = FloatArray(frames)
        val rightChunk = FloatArray(frames)
        for (index in 0 until frames) {
            val l = readPcmSample(view, pcmEncoding)
            val r = if (safeChannels > 1) readPcmSample(view, pcmEncoding) else l
            if (safeChannels > 2) {
                view.position(view.position() + (safeChannels - 2) * sampleBytes)
            }
            leftChunk[index] = l
            rightChunk[index] = r
        }
        left += leftChunk
        right += rightChunk
    }

    /**
     * Stateful sequential stereo decoder for chunk-by-chunk consumers like
     * [com.music.bitchord.playback.karaoke.NvsVocalEngine]. Re-opening
     * [MediaExtractor] + [MediaCodec] per 5.5 s chunk forces an O(startSec)
     * WebM/Opus scan on every chunk; keeping one reader open reduces every
     * sequential chunk's decode to a flat incremental read.
     */
    class StereoStreamReader private constructor(
        private val source: MediaDataSource,
        private val extractor: MediaExtractor,
        private val codec: MediaCodec,
        private var outputChannels: Int,
        private var outputRate: Int,
        private var outputEncoding: Int,
    ) : StereoChunkReader {
        override fun describe(): String = "StereoStreamReader(${outputRate}Hz,enc=$outputEncoding)"

        private val bufferInfo = MediaCodec.BufferInfo()
        private var inputDone = false
        private var outputDone = false
        private var sawFirstSample = false
        private var bufferStartSec = 0.0
        private var leftBuf = FloatArray(0)
        private var rightBuf = FloatArray(0)
        private var closed = false

        /**
         * Returns the sample-accurate stereo slice for `[startSec, endSec)`
         * paired with its real start timestamp, or null if the decoder hit
         * EOF/error without producing any samples in that range.
         */
        override fun readRegion(startSec: Double, endSec: Double): Pair<StereoPcm, Double>? {
            if (closed || endSec <= startSec) return null
            if (!fillUntil(endSec)) return null
            if (outputRate <= 0 || leftBuf.isEmpty()) return null

            val drop = ((startSec - bufferStartSec) * outputRate).toInt().coerceAtLeast(0)
            if (drop > 0) {
                val keep = (leftBuf.size - drop).coerceAtLeast(0)
                leftBuf = if (keep > 0) leftBuf.copyOfRange(drop, leftBuf.size) else FloatArray(0)
                rightBuf = if (keep > 0) rightBuf.copyOfRange(drop, rightBuf.size) else FloatArray(0)
                bufferStartSec += drop.toDouble() / outputRate
            }
            if (leftBuf.isEmpty()) return null
            val want = ((endSec - bufferStartSec) * outputRate).toInt().coerceAtLeast(1)
            val take = minOf(want, leftBuf.size)
            val outL = if (take == leftBuf.size) leftBuf.copyOf() else leftBuf.copyOfRange(0, take)
            val outR = if (take == rightBuf.size) rightBuf.copyOf() else rightBuf.copyOfRange(0, take)
            return StereoPcm(outL, outR, outputRate.toDouble()) to bufferStartSec
        }

        /** True when [nextStartSec] is still ahead of or inside the retained tail. */
        override fun canContinueTo(nextStartSec: Double): Boolean {
            if (closed || outputRate <= 0 || !sawFirstSample) return false
            val curEnd = bufferStartSec + leftBuf.size.toDouble() / outputRate
            return nextStartSec >= bufferStartSec - 0.05 && nextStartSec <= curEnd + 10.0
        }

        private fun fillUntil(endSec: Double): Boolean {
            val endUs = (endSec * 1_000_000.0).toLong()
            val newLeft = ArrayList<FloatArray>()
            val newRight = ArrayList<FloatArray>()
            try {
                while (!outputDone) {
                    if (sawFirstSample && outputRate > 0) {
                        val buffered = leftBuf.size + newLeft.sumOf { it.size }
                        if (bufferStartSec + buffered.toDouble() / outputRate >= endSec) break
                    }
                    var progressed = false
                    while (!inputDone) {
                        val inputIndex = codec.dequeueInputBuffer(0L)
                        if (inputIndex < 0) break
                        val inputBuffer = codec.getInputBuffer(inputIndex) ?: break
                        progressed = true
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        val sampleTimeUs = extractor.sampleTime
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs, 0)
                            extractor.advance()
                            if (sampleTimeUs > endUs + 250_000L) break
                        }
                    }

                    var timeout = if (progressed) 0L else TIMEOUT_US
                    while (!outputDone) {
                        val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeout)
                        if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        timeout = 0L
                        when (outputIndex) {
                            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val newFormat = codec.outputFormat
                                outputRate = newFormat.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: outputRate
                                outputChannels = newFormat.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: outputChannels
                                outputEncoding = newFormat.intOrNull(MediaFormat.KEY_PCM_ENCODING) ?: outputEncoding
                            }
                            MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                            else -> if (outputIndex >= 0) {
                                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                    outputDone = true
                                }
                                if (bufferInfo.size > 0) {
                                    if (!sawFirstSample) {
                                        bufferStartSec = bufferInfo.presentationTimeUs / 1_000_000.0
                                        sawFirstSample = true
                                    }
                                    codec.getOutputBuffer(outputIndex)?.let { output ->
                                        toStereo(output, bufferInfo, outputChannels, outputEncoding, newLeft, newRight)
                                    }
                                }
                                codec.releaseOutputBuffer(outputIndex, false)
                                if (sawFirstSample && outputRate > 0) {
                                    val buffered = leftBuf.size + newLeft.sumOf { it.size }
                                    if (bufferStartSec + buffered.toDouble() / outputRate >= endSec) break
                                }
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                Log.w(TAG, "Stream region decode failed", error)
                if (!sawFirstSample && newLeft.isEmpty() && leftBuf.isEmpty()) return false
            }
            if (newLeft.isNotEmpty()) {
                val extra = newLeft.sumOf { it.size }
                val mergedL = FloatArray(leftBuf.size + extra)
                val mergedR = FloatArray(rightBuf.size + extra)
                leftBuf.copyInto(mergedL, 0)
                rightBuf.copyInto(mergedR, 0)
                var offset = leftBuf.size
                for (i in newLeft.indices) {
                    val l = newLeft[i]
                    val r = newRight[i]
                    l.copyInto(mergedL, offset)
                    r.copyInto(mergedR, offset)
                    offset += l.size
                }
                leftBuf = mergedL
                rightBuf = mergedR
            }
            return sawFirstSample && outputRate > 0 && leftBuf.isNotEmpty()
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
            runCatching { source.close() }
        }

        companion object {
            fun open(source: MediaDataSource, seekSeconds: Double): StereoStreamReader? {
                val extractor = MediaExtractor()
                var codec: MediaCodec? = null
                return try {
                    extractor.setDataSource(source)
                    val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                        extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    } ?: run {
                        extractor.release()
                        return null
                    }
                    extractor.selectTrack(trackIndex)
                    val format = extractor.getTrackFormat(trackIndex)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: run {
                        extractor.release()
                        return null
                    }
                    val startUs = (seekSeconds.coerceAtLeast(0.0) * 1_000_000.0).toLong()
                    if (startUs > 0L) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec = createAudioDecoder(mime) ?: run {
                        extractor.release()
                        return null
                    }
                    codec.configure(format, null, null, 0)
                    codec.start()
                    val channels = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 1
                    val rate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 0
                    val encoding = format.intOrNull(MediaFormat.KEY_PCM_ENCODING) ?: C.ENCODING_PCM_16BIT
                    StereoStreamReader(source, extractor, codec, channels, rate, encoding)
                } catch (error: Exception) {
                    Log.w(TAG, "Failed opening StereoStreamReader", error)
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                    runCatching { extractor.release() }
                    null
                }
            }
        }
    }

    private fun MediaFormat.intOrNull(key: String): Int? = if (containsKey(key)) getInteger(key) else null
}

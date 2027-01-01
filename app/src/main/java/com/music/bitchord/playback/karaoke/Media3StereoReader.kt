package com.music.bitchord.playback.karaoke

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.playback.AudioOutputPolicy
import com.music.bitchord.playback.SmbDataSource
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.audio.PcmBoundary
import com.music.bitchord.playback.audio.PcmEncoding
import com.music.bitchord.playback.audio.PrecisionAudioSink
import com.music.bitchord.playback.dsd.DsdExtractorsFactory
import com.music.bitchord.playback.smart.AudioDecoder
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Headless Media3-based sequential stereo PCM reader for Karaoke.
 *
 * Uses the exact same decoding stack as live playback — [DefaultMediaSourceFactory]
 * (MPEG-DASH `.mpd`, HLS `.m3u8`, progressive containers), [DsdExtractorsFactory]
 * (DSF/DFF), platform decoders (with safe software FLAC preference), and
 * [FfmpegAudioRenderer] (ALAC, FLAC fallback, TrueHD, AC-3/E-AC-3/Atmos, DTS) —
 * feeding decoded samples through [PcmBoundary] so 8/16/24/32-bit int and Float32
 * lossless / hi-res streams at any sample rate decode cleanly into planar Float32 stereo.
 *
 * Backpressures decoding once ~[MAX_LOOKAHEAD_SEC] of PCM sits ahead of the last
 * read position, so memory stays tiny and no unneeded segments are fetched.
 */
@UnstableApi
class Media3StereoReader private constructor(
    private val label: String,
    private val thread: HandlerThread,
    private val handler: Handler,
    private val sink: CaptureAudioSink,
    private val ownedDataSource: MediaDataSource?,
) : AudioDecoder.StereoChunkReader {

    @Volatile private var player: ExoPlayer? = null
    @Volatile private var closed = false
    @Volatile private var fatalError: String? = null

    override fun describe(): String = label

    override fun readRegion(startSec: Double, endSec: Double): Pair<AudioDecoder.StereoPcm, Double>? {
        if (closed || endSec <= startSec) return null
        val deadlineMs = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        while (!closed) {
            val result = sink.tryRead(startSec, endSec, deadlineReached = false)
            if (result != null) return result
            val err = fatalError
            if (err != null) {
                TrackLog.w(TAG, "$label failed: $err")
                return null
            }
            if (System.currentTimeMillis() >= deadlineMs) {
                TrackLog.w(TAG, "$label timed out waiting for [${"%.1f".format(startSec)}, ${"%.1f".format(endSec)})")
                return sink.tryRead(startSec, endSec, deadlineReached = true)
            }
            sink.awaitChange(WAIT_POLL_MS)
        }
        return null
    }

    override fun canContinueTo(nextStartSec: Double): Boolean {
        if (closed || fatalError != null) return false
        return sink.canContinueTo(nextStartSec)
    }

    override fun close() {
        if (closed) return
        closed = true
        sink.close()
        val p = player
        player = null
        if (thread.isAlive && handler.looper.thread !== Thread.currentThread()) {
            val done = CountDownLatch(1)
            handler.post {
                runCatching { p?.release() }
                runCatching { ownedDataSource?.close() }
                done.countDown()
                thread.quitSafely()
            }
            runCatching { done.await(2, TimeUnit.SECONDS) }
        } else {
            runCatching { p?.release() }
            runCatching { ownedDataSource?.close() }
            thread.quitSafely()
        }
    }

    private fun start(
        context: Context,
        dataSourceFactory: DataSource.Factory,
        mediaItem: MediaItem,
        seekSeconds: Double,
    ): Boolean {
        val ready = CountDownLatch(1)
        var started = false
        handler.post {
            if (closed) {
                ready.countDown()
                return@post
            }
            try {
                val renderersFactory = object : DefaultRenderersFactory(context) {
                    init {
                        setEnableAudioFloatOutput(true)
                        setMediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
                            // Route ALAC to FFmpeg (platform ALAC decoders misbehave mid-track),
                            // and prefer software FLAC without Samsung's broken float codec.
                            if (mimeType == MimeTypes.AUDIO_ALAC && ffmpegDecodesAlac) {
                                return@setMediaCodecSelector emptyList()
                            }
                            val selector = if (mimeType == MimeTypes.AUDIO_FLAC) {
                                MediaCodecSelector.PREFER_SOFTWARE
                            } else {
                                MediaCodecSelector.DEFAULT
                            }
                            val candidates = selector.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                            if (mimeType == MimeTypes.AUDIO_FLAC) {
                                candidates.filterNot { AudioOutputPolicy.isUnsafeFloatFlacDecoder(it.name) }
                            } else {
                                candidates
                            }
                        }
                    }

                    override fun buildAudioRenderers(
                        context: Context,
                        extensionRendererMode: Int,
                        mediaCodecSelector: MediaCodecSelector,
                        enableDecoderFallback: Boolean,
                        audioSink: AudioSink,
                        eventHandler: Handler,
                        eventListener: AudioRendererEventListener,
                        out: ArrayList<Renderer>,
                    ) {
                        super.buildAudioRenderers(
                            context,
                            extensionRendererMode,
                            mediaCodecSelector,
                            enableDecoderFallback,
                            audioSink,
                            eventHandler,
                            eventListener,
                            out,
                        )
                        out.add(FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
                    }

                    override fun buildAudioSink(
                        context: Context,
                        enableFloatOutput: Boolean,
                        enableAudioTrackPlaybackParams: Boolean,
                    ): AudioSink = sink
                }

                val mediaSourceFactory = DefaultMediaSourceFactory(
                    dataSourceFactory,
                    DsdExtractorsFactory(),
                )
                val exo = ExoPlayer.Builder(context, renderersFactory)
                    .setMediaSourceFactory(mediaSourceFactory)
                    .setLooper(handler.looper)
                    .setHandleAudioBecomingNoisy(false)
                    .build()
                exo.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        val msg = error.cause?.message ?: error.message ?: error.errorCodeName
                        fatalError = msg
                        Log.w(TAG, "$label player error: $msg", error)
                        sink.wake()
                    }
                })
                player = exo
                val startMs = (seekSeconds.coerceAtLeast(0.0) * 1000.0).toLong()
                exo.setMediaItem(mediaItem, startMs)
                exo.prepare()
                exo.playWhenReady = true
                started = true
            } catch (err: Throwable) {
                fatalError = err.message ?: err.javaClass.simpleName
                Log.e(TAG, "$label failed to initialize", err)
                sink.wake()
            } finally {
                ready.countDown()
            }
        }
        runCatching { ready.await(5, TimeUnit.SECONDS) }
        if (!started || fatalError != null) {
            close()
            return false
        }
        return true
    }

    /**
     * In-memory [AudioSink] that accepts linear PCM of any bit depth (8/16/24/32-bit int
     * and Float32) at any sample rate, converts it to normalized planar stereo Float32,
     * and applies backpressure once [MAX_LOOKAHEAD_SEC] of audio is buffered.
     */
    private class CaptureAudioSink : AudioSink {
        private val lock = Object()
        private var closed = false
        private var listener: AudioSink.Listener? = null
        private var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT
        private var audioAttributes: AudioAttributes = AudioAttributes.DEFAULT
        private var skipSilenceEnabled = false

        private var sampleRate = 0
        private var channels = 0
        private var rawEncoding = C.ENCODING_INVALID
        private var pcmEncoding: PcmEncoding? = null
        private var audioBlock = AudioBlock(channelCount = 2, capacityFrames = BLOCK_FRAMES)

        private var sawFirstSample = false
        private var inputEnded = false
        private var streamOffsetUs = 0L
        private var bufferStartSec = 0.0
        private var leftBuf = FloatArray(0)
        private var rightBuf = FloatArray(0)
        private var acceptedPositionUs = 0L

        fun wake() {
            synchronized(lock) { lock.notifyAll() }
        }

        fun close() {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
        }

        fun awaitChange(timeoutMs: Long) {
            synchronized(lock) {
                if (closed || inputEnded) return
                runCatching { lock.wait(timeoutMs) }
            }
        }

        fun canContinueTo(nextStartSec: Double): Boolean = synchronized(lock) {
            if (closed || sampleRate <= 0 || !sawFirstSample) return@synchronized false
            val curEnd = bufferStartSec + leftBuf.size.toDouble() / sampleRate
            nextStartSec >= bufferStartSec - 0.05 && nextStartSec <= curEnd + 10.0
        }

        fun tryRead(
            startSec: Double,
            endSec: Double,
            deadlineReached: Boolean,
        ): Pair<AudioDecoder.StereoPcm, Double>? = synchronized(lock) {
            if (closed) return@synchronized null
            if (!sawFirstSample || sampleRate <= 0) {
                return@synchronized null
            }
            val curEnd = bufferStartSec + leftBuf.size.toDouble() / sampleRate
            if (!inputEnded && !deadlineReached && curEnd < endSec) {
                return@synchronized null
            }
            val drop = ((startSec - bufferStartSec) * sampleRate).toInt().coerceAtLeast(0)
            if (drop > 0) {
                val keep = (leftBuf.size - drop).coerceAtLeast(0)
                leftBuf = if (keep > 0) leftBuf.copyOfRange(drop, leftBuf.size) else FloatArray(0)
                rightBuf = if (keep > 0) rightBuf.copyOfRange(drop, rightBuf.size) else FloatArray(0)
                bufferStartSec += drop.toDouble() / sampleRate
                lock.notifyAll()
            }
            if (leftBuf.isEmpty()) {
                return@synchronized null
            }
            val want = ((endSec - bufferStartSec) * sampleRate).toInt().coerceAtLeast(1)
            val take = minOf(want, leftBuf.size)
            val outL = if (take == leftBuf.size) leftBuf.copyOf() else leftBuf.copyOfRange(0, take)
            val outR = if (take == rightBuf.size) rightBuf.copyOf() else rightBuf.copyOfRange(0, take)
            AudioDecoder.StereoPcm(outL, outR, sampleRate.toDouble()) to bufferStartSec
        }

        override fun setListener(listener: AudioSink.Listener) {
            this.listener = listener
        }

        override fun supportsFormat(format: Format): Boolean =
            getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

        override fun getFormatSupport(format: Format): Int {
            val mime = format.sampleMimeType
            if (mime != null && mime != MimeTypes.AUDIO_RAW) return AudioSink.SINK_FORMAT_UNSUPPORTED
            val supportedEnc = format.pcmEncoding == C.ENCODING_PCM_8BIT ||
                PrecisionAudioSink.mapToPcmEncoding(format.pcmEncoding) != null
            if (!supportedEnc) return AudioSink.SINK_FORMAT_UNSUPPORTED
            if (format.channelCount !in 1..PrecisionAudioSink.MAX_CHANNELS) return AudioSink.SINK_FORMAT_UNSUPPORTED
            if (format.sampleRate <= 0) return AudioSink.SINK_FORMAT_UNSUPPORTED
            return AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        }

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = synchronized(lock) {
            if (sawFirstSample) acceptedPositionUs else AudioSink.CURRENT_POSITION_NOT_SET
        }

        override fun configure(
            inputFormat: Format,
            specifiedBufferSize: Int,
            outputChannels: IntArray?,
        ) {
            synchronized(lock) {
                sampleRate = inputFormat.sampleRate
                channels = inputFormat.channelCount
                rawEncoding = inputFormat.pcmEncoding
                pcmEncoding = PrecisionAudioSink.mapToPcmEncoding(rawEncoding)
                if (audioBlock.channelCount != channels && channels > 0) {
                    audioBlock = AudioBlock(channelCount = channels, capacityFrames = BLOCK_FRAMES)
                }
            }
        }

        override fun play() {}
        override fun pause() {}
        override fun handleDiscontinuity() {}

        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int,
        ): Boolean = synchronized(lock) {
            if (closed) return@synchronized true
            val ch = channels
            val sr = sampleRate
            if (ch <= 0 || sr <= 0) return@synchronized true

            // Backpressure once enough lookahead audio is queued so memory stays bounded.
            if (leftBuf.size >= (sr * MAX_LOOKAHEAD_SEC).toInt()) {
                return@synchronized false
            }

            if (!buffer.hasRemaining()) return@synchronized true
            val enc = pcmEncoding
            val is8Bit = rawEncoding == C.ENCODING_PCM_8BIT
            val bytesPerFrame = when {
                is8Bit -> ch
                enc != null -> enc.bytesPerFrame(ch)
                else -> return@synchronized true
            }
            val availFrames = buffer.remaining() / bytesPerFrame
            if (availFrames <= 0) {
                buffer.position(buffer.limit())
                return@synchronized true
            }

            if (!sawFirstSample) {
                // ExoPlayer adds a large renderer timestamp offset (e.g. 1e12 µs) to
                // presentationTimeUs and reports it via setOutputStreamOffsetUs(); subtract
                // it here so bufferStartSec is true track time matching PrecisionAudioSink.
                val trackTimeUs = (presentationTimeUs - streamOffsetUs).coerceAtLeast(0L)
                bufferStartSec = trackTimeUs / 1_000_000.0
                sawFirstSample = true
                acceptedPositionUs = presentationTimeUs
            }

            val addL = FloatArray(availFrames)
            val addR = FloatArray(availFrames)
            if (is8Bit) {
                for (i in 0 until availFrames) {
                    val s0 = ((buffer.get().toInt() and 0xFF) - 128) / 128f
                    var s1 = s0
                    for (c in 1 until ch) {
                        val v = ((buffer.get().toInt() and 0xFF) - 128) / 128f
                        if (c == 1) s1 = v
                    }
                    addL[i] = s0
                    addR[i] = s1
                }
            } else if (enc != null) {
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                var copied = 0
                while (copied < availFrames) {
                    val chunk = minOf(availFrames - copied, audioBlock.capacityFrames)
                    val got = PcmBoundary.decode(buffer, enc, audioBlock, maxFrames = chunk)
                    if (got <= 0) break
                    val samples = audioBlock.samples
                    for (i in 0 until got) {
                        val base = i * ch
                        val l = samples[base]
                        val r = if (ch > 1) samples[base + 1] else l
                        addL[copied + i] = l
                        addR[copied + i] = r
                    }
                    copied += got
                }
            }

            val mergedL = FloatArray(leftBuf.size + availFrames)
            val mergedR = FloatArray(rightBuf.size + availFrames)
            leftBuf.copyInto(mergedL, 0)
            rightBuf.copyInto(mergedR, 0)
            addL.copyInto(mergedL, leftBuf.size)
            addR.copyInto(mergedR, rightBuf.size)
            leftBuf = mergedL
            rightBuf = mergedR

            val durUs = Util.sampleCountToDurationUs(availFrames.toLong(), sr)
            acceptedPositionUs = maxOf(acceptedPositionUs + durUs, presentationTimeUs + durUs)
            listener?.onPositionAdvancing(System.currentTimeMillis())
            lock.notifyAll()
            true
        }

        override fun playToEndOfStream() {
            synchronized(lock) {
                inputEnded = true
                lock.notifyAll()
            }
        }

        override fun isEnded(): Boolean = synchronized(lock) { inputEnded }
        override fun hasPendingData(): Boolean = false

        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            this.playbackParameters = playbackParameters
        }

        override fun getPlaybackParameters(): PlaybackParameters = playbackParameters

        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
            this.skipSilenceEnabled = skipSilenceEnabled
        }

        override fun getSkipSilenceEnabled(): Boolean = skipSilenceEnabled

        override fun setAudioAttributes(audioAttributes: AudioAttributes) {
            this.audioAttributes = audioAttributes
        }

        override fun getAudioAttributes(): AudioAttributes = audioAttributes

        override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
            synchronized(lock) {
                streamOffsetUs = outputStreamOffsetUs
            }
        }

        override fun setAudioSessionId(audioSessionId: Int) {}
        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {}
        override fun getAudioTrackBufferSizeUs(): Long = 200_000L
        override fun enableTunnelingV21() {}
        override fun disableTunneling() {}
        override fun setVolume(volume: Float) {}

        override fun flush() {
            synchronized(lock) {
                sawFirstSample = false
                inputEnded = false
                bufferStartSec = 0.0
                leftBuf = FloatArray(0)
                rightBuf = FloatArray(0)
                acceptedPositionUs = 0L
                lock.notifyAll()
            }
        }

        override fun reset() {
            flush()
        }
    }

    /** Adapts a random-access [MediaDataSource] (cached or local file) to Media3's [DataSource]. */
    private class MediaDataSourceAdapter(
        private val source: MediaDataSource,
    ) : BaseDataSource(/* isNetwork = */ false) {
        private var uri: Uri? = null
        private var position = 0L
        private var bytesRemaining = C.LENGTH_UNSET.toLong()
        private var opened = false

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            transferInitializing(dataSpec)
            val total = runCatching { source.size }.getOrDefault(-1L)
            position = dataSpec.position
            bytesRemaining = when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                total >= 0L -> (total - position).coerceAtLeast(0L)
                else -> C.LENGTH_UNSET.toLong()
            }
            opened = true
            transferStarted(dataSpec)
            return bytesRemaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
            val want = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                length
            } else {
                minOf(length.toLong(), bytesRemaining).toInt()
            }
            val read = try {
                source.readAt(position, buffer, offset, want)
            } catch (e: Exception) {
                throw IOException("MediaDataSource readAt($position) failed", e)
            }
            if (read <= 0) return C.RESULT_END_OF_INPUT
            position += read
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
            bytesTransferred(read)
            return read
        }

        override fun getUri(): Uri? = uri

        override fun close() {
            if (opened) {
                opened = false
                transferEnded()
            }
            uri = null
        }
    }

    companion object {
        private const val TAG = "Media3StereoReader"
        private const val BLOCK_FRAMES = 4096
        private const val MAX_LOOKAHEAD_SEC = 18.0
        private const val WAIT_POLL_MS = 50L
        private const val WAIT_TIMEOUT_MS = 25_000L

        private val ffmpegDecodesAlac by lazy { FfmpegLibrary.supportsFormat(MimeTypes.AUDIO_ALAC) }

        /**
         * Opens a resolved stream URL (including Tidal/addon MPEG-DASH `.mpd`, extensionless
         * `/dash/{id}`, HLS `.m3u8`, `smb://`, or progressive FLAC/ALAC/WAV/DSD URLs).
         */
        fun openStream(
            context: Context,
            url: String,
            headers: Map<String, String>,
            mimeType: String?,
            seekSeconds: Double,
        ): Media3StereoReader? {
            val thread = HandlerThread("NvsDecode").apply { start() }
            val handler = Handler(thread.looper)
            val sink = CaptureAudioSink()
            val label = when (mimeType) {
                MimeTypes.APPLICATION_MPD -> "Media3(DASH)"
                MimeTypes.APPLICATION_M3U8 -> "Media3(HLS)"
                else -> "Media3(stream)"
            }
            val reader = Media3StereoReader(label, thread, handler, sink, ownedDataSource = null)
            val httpFactory = OkHttpDataSource.Factory(Http.client).apply {
                if (headers.isNotEmpty()) setDefaultRequestProperties(headers)
            }
            val dsFactory = SmbDataSource.RoutingFactory(
                DefaultDataSource.Factory(context.applicationContext, httpFactory),
            )
            val item = MediaItem.Builder()
                .setUri(url)
                .apply { if (mimeType != null) setMimeType(mimeType) }
                .build()
            return if (reader.start(context.applicationContext, dsFactory, item, seekSeconds)) {
                reader
            } else {
                null
            }
        }

        /**
         * Opens an already-open random-access [MediaDataSource] (from `AudioCache`, `Downloads`,
         * or `content://`) through Media3 + [FfmpegAudioRenderer] + [DsdExtractorsFactory].
         * Takes ownership of [source] and closes it when this reader closes (or fails to open).
         */
        fun openDataSource(
            context: Context,
            source: MediaDataSource,
            seekSeconds: Double,
        ): Media3StereoReader? {
            val thread = HandlerThread("NvsDecode").apply { start() }
            val handler = Handler(thread.looper)
            val sink = CaptureAudioSink()
            val reader = Media3StereoReader("Media3(local/cache)", thread, handler, sink, ownedDataSource = source)
            val dsFactory = DataSource.Factory { MediaDataSourceAdapter(source) }
            val item = MediaItem.fromUri("bitchord://karaoke-source")
            return if (reader.start(context.applicationContext, dsFactory, item, seekSeconds)) {
                reader
            } else {
                runCatching { source.close() }
                null
            }
        }
    }
}

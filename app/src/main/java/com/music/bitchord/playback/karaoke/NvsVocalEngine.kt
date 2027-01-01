package com.music.bitchord.playback.karaoke

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.util.Log
import androidx.media3.common.MimeTypes
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.download.Downloads
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.QualityUpgrade
import com.music.bitchord.playback.SmartTrackBuffer
import com.music.bitchord.playback.StreamChoice
import com.music.bitchord.playback.StreamContainer
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.LocalAudioSource
import com.music.bitchord.playback.smart.MelSpectrogram
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.pytorch.executorch.DType
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * BrukChord's real neural vocal separator powered by **ExecuTorch 1.5.1** and
 * `cwuom/neri-vocal-separation` (`nvs-p-v5.pte` pruned Mel-Band RoFormer at **10.90 dB SDR**,
 * or `nvs-m-v1.pte` fast 25 MB tier at **7.69 dB SDR**).
 *
 * Works chunk-by-chunk around the live playhead with 6% overlap crossfade and stores
 * separated vocals as compact interleaved `Int16` stereo at 44.1 kHz, so:
 *  - Playback subtracts the exact neural vocal waveform (`out = mix - vocals * (1 - level)`)
 *    leaving centered electric guitars intact and cutting high-frequency falsetto cleanly.
 *  - Seeking or re-toggling karaoke on the same song is instant (cached chunks stay ready).
 */
class NvsVocalEngine(context: Context) {
    data class Item(val id: String, val uri: Uri, val durationSeconds: Double)

    sealed interface Status {
        data object Off : Status
        data class Downloading(val percent: Int) : Status
        data object LoadingModel : Status
        data class Preparing(val note: String? = null) : Status
        data object Ready : Status
        data class Failed(val reason: String) : Status
    }

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    @Volatile private var currentId: String? = null
    @Volatile private var currentItem: Item? = null
    @Volatile private var playheadSec: Double = 0.0
    @Volatile private var status: Status = Status.Off
    @Volatile private var paused = false

    private var spec: NvsModels.Spec = NvsModels.activeSpec()
    private var module: Module? = null
    private var moduleFile: String? = null
    private var failedModuleFile: String? = null
    private var stft: NvsStft? = null
    private var inputBuf: FloatBuffer? = null
    private var fallbackBuf: FloatBuffer? = null
    private var inputTensor: Tensor? = null
    private var chunkStepSamples = 0
    private var fadeSamples = 0
    private var streamReader: AudioDecoder.StereoChunkReader? = null
    private var streamReaderId: String? = null
    private var streamReaderUri: String? = null
    private var streamReaderComplete = false
    private var streamReaderIsMedia3 = false
    private var loggedReaderForId: String? = null
    private var loggedResamplerFallbackForId: String? = null
    private var copyMissSinceMs = 0L
    private var lastFailureNote: String? = null

    // Per-chunk Int16 interleaved stereo accompaniment & vocal PCM at 44.1 kHz,
    // computed from the exact same aligned decoded buffer so mixing is phase-locked
    // with ZERO double-vocal / slapback echo artifacts even on compressed Opus/AAC streams.
    private class StemChunk(val accomp: ShortArray, val vocal: ShortArray)
    private class StemTail(val accomp: ShortArray, val vocal: ShortArray)

    private val chunks = ConcurrentHashMap<Int, StemChunk>()
    private val tails = ConcurrentHashMap<Int, StemTail>()
    private val failedChunks = ConcurrentHashMap.newKeySet<Int>()
    private var job: Job? = null

    fun status(): Status = status

    fun follow(item: Item?) {
        paused = false
        if (item == null) {
            stop()
            return
        }
        failedModuleFile = null
        if (currentId != item.id) {
            chunks.clear()
            tails.clear()
            failedChunks.clear()
            currentId = item.id
            currentItem = item
            loggedReaderForId = null
            loggedResamplerFallbackForId = null
            copyMissSinceMs = 0L
            lastFailureNote = null
            status = Status.Preparing()
            TrackLog.d(TAG, "karaoke follow ${item.id} (${"%.1f".format(item.durationSeconds)}s) uri=${item.uri.scheme}://${item.uri.authority}")
            Log.i(TAG, "Following new track ${item.id} (${item.durationSeconds}s)")
        } else {
            val uriChanged = currentItem?.uri?.toString() != item.uri.toString()
            currentItem = item
            if (uriChanged) {
                failedChunks.clear()
                copyMissSinceMs = 0L
                lastFailureNote = null
                loggedReaderForId = null
                scope.launch { closeStreamReader() }
            }
            if (hasChunkAt(playheadSec)) {
                status = Status.Ready
            }
        }
        ensureWorker()
    }

    /** Stops active inference while keeping cached vocal chunks for the current song. */
    fun pauseKeepingCache() {
        paused = true
        job?.cancel()
        job = null
        scope.launch { closeStreamReader() }
    }

    /** Frees every cached chunk and unloads the ExecuTorch model. */
    fun stop() {
        paused = true
        job?.cancel()
        job = null
        currentId = null
        currentItem = null
        failedModuleFile = null
        loggedReaderForId = null
        loggedResamplerFallbackForId = null
        copyMissSinceMs = 0L
        lastFailureNote = null
        chunks.clear()
        tails.clear()
        failedChunks.clear()
        status = Status.Off
        scope.launch { releaseModule() }
    }

    fun playheadAt(seconds: Double) {
        playheadSec = seconds.coerceAtLeast(0.0)
        if (!paused && currentId != null) {
            val s = status
            if (s is Status.Preparing && hasChunkAt(playheadSec)) {
                status = Status.Ready
            } else if (s is Status.Ready && !hasChunkAt(playheadSec)) {
                status = Status.Preparing()
            }
        }
    }

    /**
     * Returns true and writes the exact phase-locked mixed stereo sample
     * (`accompaniment + vocal * vocalLevel`) at [trackSample] of a [streamSampleRate]
     * stream into [outPair], or false if that chunk has not finished separating yet.
     *
     * Never subtracts an externally-decoded vocal from ExoPlayer's buffer, so packet-seek
     * offsets, Opus pre-skip, or sample-rate conversion phase differences can NEVER cause
     * double vocals or echo.
     */
    fun sampleMixed(
        trackSample: Long,
        streamSampleRate: Int,
        vocalLevel: Float,
        outPair: FloatArray,
    ): Boolean {
        if (trackSample < 0 || streamSampleRate <= 0 || chunkStepSamples <= 0) return false
        val pos44 = if (streamSampleRate == MODEL_RATE) {
            trackSample.toDouble()
        } else {
            trackSample.toDouble() * MODEL_RATE / streamSampleRate
        }
        val idx0 = pos44.toLong()
        val frac = (pos44 - idx0).toFloat()
        val c0 = (idx0 / chunkStepSamples).toInt()
        val ch0 = chunks[c0] ?: return false
        val o0 = (idx0 - c0.toLong() * chunkStepSamples).toInt()
        if (o0 < 0 || o0 * 2 + 1 >= ch0.accomp.size) return false

        val v = vocalLevel.coerceIn(0f, 1f)
        val l0 = (ch0.accomp[o0 * 2] + ch0.vocal[o0 * 2] * v) * INV_SHORT
        val r0 = (ch0.accomp[o0 * 2 + 1] + ch0.vocal[o0 * 2 + 1] * v) * INV_SHORT

        val idx1 = idx0 + 1
        val c1 = (idx1 / chunkStepSamples).toInt()
        val ch1 = chunks[c1]
        val o1 = (idx1 - c1.toLong() * chunkStepSamples).toInt()
        if (ch1 != null && o1 >= 0 && o1 * 2 + 1 < ch1.accomp.size) {
            val l1 = (ch1.accomp[o1 * 2] + ch1.vocal[o1 * 2] * v) * INV_SHORT
            val r1 = (ch1.accomp[o1 * 2 + 1] + ch1.vocal[o1 * 2 + 1] * v) * INV_SHORT
            outPair[0] = (l0 + (l1 - l0) * frac).coerceIn(-1f, 1f)
            outPair[1] = (r0 + (r1 - r0) * frac).coerceIn(-1f, 1f)
        } else {
            outPair[0] = l0.coerceIn(-1f, 1f)
            outPair[1] = r0.coerceIn(-1f, 1f)
        }
        return true
    }

    private fun hasChunkAt(seconds: Double): Boolean {
        if (chunkStepSamples <= 0) return false
        val chunkIdx = ((seconds * MODEL_RATE) / chunkStepSamples).toInt().coerceAtLeast(0)
        return chunks.containsKey(chunkIdx)
    }

    private fun ensureWorker() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive && !paused) {
                val item = currentItem ?: break
                val activeSpec = NvsModels.activeSpec()
                val file = NvsModels.readyFile(activeSpec)
                if (file == null) {
                    // Model was deleted or missing — unload any stale in-memory module first.
                    if (module != null) releaseModule()
                    val dl = NvsModels.state.value
                    when (dl) {
                        is NvsModels.DownloadState.Downloading -> {
                            status = Status.Downloading(dl.percent)
                        }
                        is NvsModels.DownloadState.Failed -> {
                            status = Status.Failed("Download failed: ${dl.message}")
                            delay(IDLE_MS)
                            continue
                        }
                        else -> {
                            NvsModels.ensureDownloaded(activeSpec)
                            status = Status.Downloading(0)
                        }
                    }
                    delay(POLL_MS)
                    continue
                }

                if (!ensureModuleLoaded(activeSpec, file)) {
                    delay(IDLE_MS)
                    continue
                }
                if (status is Status.LoadingModel) {
                    status = if (hasChunkAt(playheadSec)) Status.Ready else Status.Preparing()
                }

                val targetChunk = pickNextChunk(item)
                if (targetChunk == null) {
                    if (hasChunkAt(playheadSec)) {
                        status = Status.Ready
                    } else if (failedChunks.isNotEmpty()) {
                        status = Status.Failed(lastFailureNote ?: "Karaoke failed on this track")
                    }
                    delay(IDLE_MS)
                    continue
                }

                val produced = try {
                    runChunk(item, targetChunk)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    val reason = "Separation error: ${err.message ?: err.javaClass.simpleName}"
                    lastFailureNote = reason
                    TrackLog.e(TAG, "karaoke chunk $targetChunk threw for ${item.id}: $reason", err)
                    Log.e(TAG, "Chunk $targetChunk failed for ${item.id}", err)
                    failedChunks.add(targetChunk)
                    if (!hasChunkAt(playheadSec)) {
                        status = Status.Failed(reason)
                    }
                    false
                }
                if (produced) {
                    copyMissSinceMs = 0L
                    lastFailureNote = null
                    status = if (hasChunkAt(playheadSec)) Status.Ready else Status.Preparing()
                } else {
                    delay(POLL_MS)
                }
            }
        }
    }

    private fun pickNextChunk(item: Item): Int? {
        val step = chunkStepSamples
        if (step <= 0) return null
        val cur = ((playheadSec * MODEL_RATE) / step).toInt().coerceAtLeast(0)
        val total = if (item.durationSeconds > 0) {
            ((item.durationSeconds * MODEL_RATE) / step).toInt() + 1
        } else {
            cur + 2
        }
        // Always prioritize playhead chunk, then upcoming chunks ahead.
        for (idx in cur until minOf(total, cur + LOOKAHEAD_CHUNKS)) {
            if (!chunks.containsKey(idx) && idx !in failedChunks) return idx
        }
        return null
    }

    private fun ensureModuleLoaded(targetSpec: NvsModels.Spec, file: File): Boolean {
        if (module != null && moduleFile == file.absolutePath && spec.id == targetSpec.id) {
            return true
        }
        if (failedModuleFile == file.absolutePath && status is Status.Failed) {
            return false
        }
        releaseModule()
        status = Status.LoadingModel
        return runCatching {
            val threads = minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
            val loaded = Module.load(file.absolutePath, Module.LOAD_MODE_MMAP, threads)
            loaded.loadMethod("forward")
            val codec = NvsStft(targetSpec.nFft, targetSpec.hop, targetSpec.bins, targetSpec.frames)
            val floats = NvsStft.PLANES * targetSpec.bins * targetSpec.frames
            val direct = ByteBuffer
                .allocateDirect(floats * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            val shape = longArrayOf(1L, NvsStft.PLANES.toLong(), targetSpec.bins.toLong(), targetSpec.frames.toLong())
            val tensor = Tensor.fromBlob(direct, shape)

            spec = targetSpec
            module = loaded
            moduleFile = file.absolutePath
            failedModuleFile = null
            stft = codec
            inputBuf = direct
            inputTensor = tensor
            fadeSamples = (targetSpec.chunkSamples * OVERLAP_FRACTION).toInt().coerceAtLeast(0)
            chunkStepSamples = targetSpec.chunkSamples - fadeSamples
            // Clear LoadingModel immediately so the UI shows "Getting the vocals ready"
            // while decoding/STFT/inference runs on the first chunk.
            status = if (hasChunkAt(playheadSec)) Status.Ready else Status.Preparing()
            TrackLog.d(TAG, "karaoke loaded ${targetSpec.id} (${file.length()} bytes)")
            Log.i(TAG, "Loaded ExecuTorch ${targetSpec.id}: chunk=${targetSpec.chunkSamples} step=$chunkStepSamples fade=$fadeSamples")
            true
        }.getOrElse { err ->
            val reason = "Model error: ${err.message ?: err.javaClass.simpleName}"
            TrackLog.e(TAG, "karaoke model load failed: $reason", err)
            Log.e(TAG, "Failed loading ExecuTorch model ${targetSpec.id}", err)
            failedModuleFile = file.absolutePath
            status = Status.Failed(reason)
            false
        }
    }

    private fun releaseModule() {
        closeStreamReader()
        runCatching { module?.destroy() }
        module = null
        moduleFile = null
        stft = null
        inputBuf = null
        fallbackBuf = null
        inputTensor = null
    }

    private fun closeStreamReader() {
        runCatching { streamReader?.close() }
        streamReader = null
        streamReaderId = null
        streamReaderUri = null
        streamReaderComplete = false
        streamReaderIsMedia3 = false
    }

    private data class ResolvedStreamInfo(val url: String, val headers: Map<String, String>, val mimeType: String?)

    /**
     * Resolves the active stream URL, HTTP headers, and manifest MIME type (if any)
     * for [item] from the records playback already wrote — never re-resolving on the network.
     */
    private fun resolvedStreamFor(item: Item): ResolvedStreamInfo? {
        val uriText = item.uri.toString()
        val smart = SmartTrackBuffer.resolvedStreamOf(uriText)
        val forced = QualityUpgrade.forcedStream(item.uri)
        val choice = StreamChoice.of(item.id)
        val url = when {
            smart != null -> smart.url
            forced != null -> forced.url
            choice != null -> choice.url
            item.uri.scheme == "smb" -> uriText
            else -> return null
        }
        val headers = when {
            smart != null && smart.headers.isNotEmpty() -> smart.headers
            forced != null && forced.headers.isNotEmpty() -> forced.headers
            choice != null && choice.headers.isNotEmpty() -> choice.headers
            else -> StreamResolver.mediaHeadersFor(url)
        }
        val mime = StreamContainer.manifestMimeOf(url)
            ?: StreamContainer.manifestServing(item.id)
        return ResolvedStreamInfo(url, headers, mime)
    }

    /** True when the leading bytes of [source] are an XML DASH manifest or HLS playlist. */
    private fun looksLikeManifest(source: MediaDataSource): Boolean {
        val head = ByteArray(512)
        val read = runCatching { source.readAt(0L, head, 0, head.size) }.getOrDefault(-1)
        if (read <= 0) return false
        val text = String(head, 0, read, Charsets.ISO_8859_1).removePrefix("ï»¿").trimStart()
        return text.startsWith("#EXTM3U") || text.contains("<MPD")
    }

    private fun openMedia3Fallback(
        item: Item,
        decodeFrom: Double,
        copy: Copy?,
        source: MediaDataSource?,
        resolved: ResolvedStreamInfo?,
    ): AudioDecoder.StereoChunkReader? {
        // Use local/cached bytes only when complete (so Media3 doesn't hit an early EOF
        // on a still-downloading hi-res FLAC) and never when the bytes are a manifest XML.
        if (source != null) {
            val usableLocal = copy?.complete == true && (copy.isLocal || !looksLikeManifest(source))
            if (usableLocal) {
                Media3StereoReader.openDataSource(appContext, source, decodeFrom)?.let { return it }
            } else {
                runCatching { source.close() }
            }
        }
        val info = resolved ?: resolvedStreamFor(item) ?: return null
        return Media3StereoReader.openStream(appContext, info.url, info.headers, info.mimeType, decodeFrom)
    }

    private fun runChunk(item: Item, chunkIdx: Int): Boolean {
        val activeModule = module ?: return false
        val codec = stft ?: return false
        val specBuf = inputBuf ?: return false
        val tensor = inputTensor ?: return false
        val chunkLen = spec.chunkSamples
        val step = chunkStepSamples
        val fade = fadeSamples

        val startSec = (chunkIdx.toLong() * step).toDouble() / MODEL_RATE
        if (item.durationSeconds > 0 && startSec >= item.durationSeconds) {
            return false
        }
        // Keep one reader open across sequential chunks so WebM/Opus/FLAC tracks
        // are only sought once instead of re-scanned from byte 0 every 5.5 s.
        val decodeFrom = (startSec - 0.5).coerceAtLeast(0.0)
        val endSec = startSec + chunkLen.toDouble() / MODEL_RATE
        val uriText = item.uri.toString()
        val resolved = resolvedStreamFor(item)
        val isManifestStream = resolved?.mimeType != null
        val isSmbStream = item.uri.scheme == "smb"
        val copy = if (isManifestStream || isSmbStream) null else copyOf(item.uri)
        val waitedForCache = !isManifestStream && !isSmbStream && copy == null &&
            copyMissSinceMs != 0L && (System.currentTimeMillis() - copyMissSinceMs > CACHE_WAIT_WARN_MS)
        val useDirectStream = isManifestStream || isSmbStream || (waitedForCache && resolved != null)
        val effectiveComplete = useDirectStream || (copy?.complete == true)

        if (!useDirectStream && copy == null) {
            val now = System.currentTimeMillis()
            if (copyMissSinceMs == 0L) {
                copyMissSinceMs = now
                TrackLog.w(TAG, "karaoke copyOf miss for ${item.id} key=${AudioCache.cacheKeyOf(item.uri)} renditions=${AudioCache.renditionsOf(item.uri).size} resolved=${resolved != null}")
            }
            if (!hasChunkAt(playheadSec) && now - copyMissSinceMs > CACHE_WAIT_WARN_MS) {
                status = Status.Preparing("Waiting for audio to cache…")
            }
            return false
        }
        copyMissSinceMs = 0L

        val canReuse = streamReader != null &&
            streamReaderId == item.id &&
            streamReaderUri == uriText &&
            streamReaderComplete == effectiveComplete &&
            streamReader?.canContinueTo(startSec) == true
        val reader = if (canReuse) {
            streamReader
        } else {
            closeStreamReader()
            if (useDirectStream) {
                val info = resolved ?: return false
                Media3StereoReader.openStream(appContext, info.url, info.headers, info.mimeType, decodeFrom)?.also {
                    streamReader = it
                    streamReaderId = item.id
                    streamReaderUri = uriText
                    streamReaderComplete = true
                    streamReaderIsMedia3 = true
                }
            } else {
                val source = copy?.open() ?: run {
                    if (!hasChunkAt(playheadSec)) {
                        status = Status.Preparing("Opening audio source…")
                    }
                    return false
                }
                val isCachedManifest = !copy.isLocal && looksLikeManifest(source)
                if (isCachedManifest) {
                    runCatching { source.close() }
                    val info = resolved ?: run {
                        if (!hasChunkAt(playheadSec)) status = Status.Preparing("Waiting for stream URL…")
                        return false
                    }
                    Media3StereoReader.openStream(appContext, info.url, info.headers, info.mimeType ?: MimeTypes.APPLICATION_MPD, decodeFrom)?.also {
                        streamReader = it
                        streamReaderId = item.id
                        streamReaderUri = uriText
                        streamReaderComplete = true
                        streamReaderIsMedia3 = true
                    }
                } else {
                    // Fast path: platform MediaExtractor + MediaCodec (now supports 8/16/24/32-bit int & Float32).
                    val fast = AudioDecoder.StereoStreamReader.open(source, decodeFrom)
                    if (fast != null) {
                        fast.also {
                            streamReader = it
                            streamReaderId = item.id
                            streamReaderUri = uriText
                            streamReaderComplete = copy.complete
                            streamReaderIsMedia3 = false
                        }
                    } else {
                        // Universal fallback: Media3 + FFmpeg (ALAC, hi-res WAV, FLAC) + DSD (DSF/DFF).
                        openMedia3Fallback(item, decodeFrom, copy, source, resolved)?.also {
                            streamReader = it
                            streamReaderId = item.id
                            streamReaderUri = uriText
                            streamReaderComplete = true
                            streamReaderIsMedia3 = true
                        }
                    }
                }
            }
        }
        if (reader == null) {
            val reason = "Could not decode this audio format"
            lastFailureNote = reason
            TrackLog.w(TAG, "karaoke reader open failed for ${item.id} chunk=$chunkIdx manifest=$isManifestStream complete=$effectiveComplete")
            if (effectiveComplete) {
                failedChunks.add(chunkIdx)
                if (!hasChunkAt(playheadSec)) status = Status.Failed(reason)
            } else if (!hasChunkAt(playheadSec)) {
                status = Status.Preparing("Buffering audio…")
            }
            return false
        }
        var decoded = reader.readRegion(startSec, endSec)
        if (decoded == null && !streamReaderIsMedia3 && (copy?.complete == true || resolved != null)) {
            // Platform decoder failed mid-file (common on hi-res FLAC/WAV/ALAC); retry via Media3 + FFmpeg.
            TrackLog.w(TAG, "karaoke StereoStreamReader failed on chunk=$chunkIdx for ${item.id}; retrying with Media3")
            closeStreamReader()
            val retrySource = if (copy?.complete == true) copy.open() else null
            val fallbackReader = openMedia3Fallback(item, decodeFrom, copy, retrySource, resolved)
            if (fallbackReader != null) {
                streamReader = fallbackReader
                streamReaderId = item.id
                streamReaderUri = uriText
                streamReaderComplete = true
                streamReaderIsMedia3 = true
                decoded = fallbackReader.readRegion(startSec, endSec)
            }
        }
        if (decoded == null) {
            closeStreamReader()
            val reason = "Audio decode failed"
            lastFailureNote = reason
            TrackLog.w(TAG, "karaoke readRegion null for ${item.id} chunk=$chunkIdx start=$startSec reader=${reader.describe()} complete=$effectiveComplete")
            if (effectiveComplete) {
                failedChunks.add(chunkIdx)
                if (!hasChunkAt(playheadSec)) status = Status.Failed(reason)
            } else if (!hasChunkAt(playheadSec)) {
                status = Status.Preparing("Buffering audio…")
            }
            return false
        }
        val (pcm, realStart) = decoded
        if (loggedReaderForId != item.id) {
            loggedReaderForId = item.id
            TrackLog.d(TAG, "karaoke decoder for ${item.id}: ${streamReader?.describe() ?: reader.describe()} rate=${pcm.sampleRate.toInt()}Hz")
        }
        val rawLeft = resampleToModelRate(item.id, pcm.left, pcm.sampleRate) ?: run {
            val reason = "Resampler unavailable (${pcm.sampleRate.toInt()} Hz)"
            lastFailureNote = reason
            TrackLog.w(TAG, "karaoke resample failed for ${item.id} rate=${pcm.sampleRate} size=${pcm.left.size}")
            if (!hasChunkAt(playheadSec)) status = Status.Failed(reason)
            failedChunks.add(chunkIdx)
            return false
        }
        val rawRight = resampleToModelRate(item.id, pcm.right, pcm.sampleRate) ?: run {
            val reason = "Resampler unavailable (${pcm.sampleRate.toInt()} Hz)"
            lastFailureNote = reason
            if (!hasChunkAt(playheadSec)) status = Status.Failed(reason)
            failedChunks.add(chunkIdx)
            return false
        }

        val skipL = kotlin.math.round((startSec - realStart) * MODEL_RATE).toLong()
        val inL = FloatArray(chunkLen)
        val inR = FloatArray(chunkLen)
        val valid: Int
        if (skipL >= 0L) {
            if (skipL >= rawLeft.size.toLong()) {
                valid = 0
            } else {
                val skip = skipL.toInt()
                val avail = (rawLeft.size - skip).coerceAtLeast(0)
                valid = minOf(avail, chunkLen)
                if (valid > 0) {
                    rawLeft.copyInto(inL, 0, skip, skip + valid)
                    rawRight.copyInto(inR, 0, skip, skip + valid)
                }
            }
        } else {
            val padL = (-skipL).coerceAtMost(chunkLen.toLong())
            if (padL >= chunkLen.toLong()) {
                // Timestamp mismatch would fill the entire chunk with zeros and mute playback.
                TrackLog.w(
                    TAG,
                    "karaoke timestamp mismatch for ${item.id} chunk=$chunkIdx start=$startSec " +
                        "realStart=$realStart rawSize=${rawLeft.size} reader=${reader.describe()}",
                )
                lastFailureNote = "Audio timestamp mismatch"
                closeStreamReader()
                failedChunks.add(chunkIdx)
                if (!hasChunkAt(playheadSec)) status = Status.Failed("Audio timestamp mismatch")
                return false
            }
            val pad = padL.toInt()
            val copyCount = minOf(rawLeft.size, chunkLen - pad)
            if (copyCount > 0) {
                rawLeft.copyInto(inL, pad, 0, copyCount)
                rawRight.copyInto(inR, pad, 0, copyCount)
            }
            valid = if (copyCount > 0) pad + copyCount else 0
        }

        val wanted = if (item.durationSeconds > 0) {
            minOf(chunkLen, ((item.durationSeconds - startSec) * MODEL_RATE).toInt().coerceAtLeast(0))
        } else {
            chunkLen
        }
        if (!effectiveComplete && valid < wanted * 0.96) {
            closeStreamReader()
            if (!hasChunkAt(playheadSec)) {
                status = Status.Preparing("Buffering audio…")
            }
            return false
        }
        if (valid <= 0) {
            failedChunks.add(chunkIdx)
            return false
        }

        val started = System.currentTimeMillis()

        val gain = codec.analyze(inL, inR, valid, specBuf)
        val result = activeModule.forward(EValue.from(tensor))
        val outTensor = result.firstOrNull()?.toTensor() ?: run {
            failedChunks.add(chunkIdx)
            return false
        }
        if (outTensor.dtype() != DType.FLOAT) {
            failedChunks.add(chunkIdx)
            return false
        }
        val raw = outTensor.getRawDataBuffer() as? FloatBuffer
        val outSpec = raw?.takeIf { it.isDirect } ?: run {
            val fb = fallbackBuf ?: ByteBuffer
                .allocateDirect(specBuf.capacity() * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .also { fallbackBuf = it }
            fb.clear()
            outTensor.copyDataInto(fb)
            fb
        }

        val vocL = FloatArray(chunkLen)
        val vocR = FloatArray(chunkLen)
        codec.synthesize(outSpec, gain, vocL, vocR)

        // Compute exact accompaniment = mix - vocals on the exact same aligned buffer.
        // Save both as Int16 so mixing `accomp + vocal * level` has ZERO phase shift / double vocals.
        val outAccomp = ShortArray(step * 2)
        val outVocal = ShortArray(step * 2)
        val copyLen = minOf(step, valid)
        val prevTail = if (fade > 0 && chunkIdx > 0) tails[chunkIdx - 1] else null
        for (i in 0 until copyLen) {
            val accL = inL[i] - vocL[i]
            val accR = inR[i] - vocR[i]
            val vL = vocL[i]
            val vR = vocR[i]
            val finalAccL: Float
            val finalAccR: Float
            val finalVocL: Float
            val finalVocR: Float
            if (prevTail != null && i < fade && i * 2 + 1 < prevTail.accomp.size) {
                val alpha = (i + 1f) / (fade + 1f)
                val keep = 1f - alpha
                finalAccL = prevTail.accomp[i * 2] * INV_SHORT * keep + accL * alpha
                finalAccR = prevTail.accomp[i * 2 + 1] * INV_SHORT * keep + accR * alpha
                finalVocL = prevTail.vocal[i * 2] * INV_SHORT * keep + vL * alpha
                finalVocR = prevTail.vocal[i * 2 + 1] * INV_SHORT * keep + vR * alpha
            } else {
                finalAccL = accL
                finalAccR = accR
                finalVocL = vL
                finalVocR = vR
            }
            outAccomp[i * 2] = (finalAccL.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
            outAccomp[i * 2 + 1] = (finalAccR.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
            outVocal[i * 2] = (finalVocL.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
            outVocal[i * 2 + 1] = (finalVocR.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
        }
        if (fade > 0 && valid > step) {
            val tailLen = minOf(fade, valid - step)
            val tailAcc = ShortArray(tailLen * 2)
            val tailVoc = ShortArray(tailLen * 2)
            for (i in 0 until tailLen) {
                val idx = step + i
                tailAcc[i * 2] = ((inL[idx] - vocL[idx]).coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                tailAcc[i * 2 + 1] = ((inR[idx] - vocR[idx]).coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                tailVoc[i * 2] = (vocL[idx].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                tailVoc[i * 2 + 1] = (vocR[idx].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
            }
            if (currentId == item.id) {
                tails[chunkIdx] = StemTail(tailAcc, tailVoc)
            }
        }
        if (currentId == item.id) {
            chunks[chunkIdx] = StemChunk(outAccomp, outVocal)
        }
        val elapsed = System.currentTimeMillis() - started
        val audioSec = valid.toDouble() / MODEL_RATE
        if (chunkIdx == 0) {
            var peak = 0f
            for (i in 0 until valid step 16) {
                val a = kotlin.math.abs(inL[i])
                val b = kotlin.math.abs(inR[i])
                if (a > peak) peak = a
                if (b > peak) peak = b
            }
            TrackLog.d(
                TAG,
                "karaoke chunk 0 for ${item.id}: realStart=${"%.3f".format(realStart)}s " +
                    "valid=$valid peak=${"%.3f".format(peak)} ${elapsed}ms",
            )
        }
        Log.i(TAG, "Chunk $chunkIdx (${"%.1f".format(audioSec)}s) took ${elapsed}ms (${"%.2f".format(audioSec * 1000.0 / elapsed.coerceAtLeast(1))}x RT)")
        return true
    }

    private fun resampleToModelRate(trackId: String, samples: FloatArray, inputRate: Double): FloatArray? {
        if (samples.isEmpty() || inputRate <= 0.0) return null
        if (kotlin.math.abs(inputRate - MODEL_RATE.toDouble()) < 1e-6) return samples
        MelSpectrogram.resample(samples, inputRate, MODEL_RATE.toDouble())?.let { return it }
        if (loggedResamplerFallbackForId != trackId) {
            loggedResamplerFallbackForId = trackId
            TrackLog.w(
                TAG,
                "karaoke using NvsResampler fallback for $trackId rate=${inputRate.toInt()}Hz " +
                    "size=${samples.size} nativeAvailable=${MelSpectrogram.available}",
            )
        }
        return NvsResampler.resample(samples, inputRate, MODEL_RATE.toDouble()).takeIf { it.isNotEmpty() }
    }

    private class Copy(val complete: Boolean, val isLocal: Boolean, val open: () -> MediaDataSource?)

    private fun copyOf(uri: Uri): Copy? {
        if (LocalAudioSource.isLocal(uri)) return Copy(complete = true, isLocal = true) { LocalAudioSource.open(resolver, uri) }
        // Downloaded offline tracks keep a `bitchord://watch?v=<id>` queue URI and are
        // served by LocalFirstDataSource straight from disk, bypassing AudioCache completely.
        if (uri.scheme == "bitchord" && uri.authority == "watch" &&
            uri.getQueryParameter(QualityUpgrade.MARKER) == null
        ) {
            val videoId = uri.getQueryParameter("v")
            val local = videoId?.let(Downloads::localPlaybackUri)
            if (local != null) {
                return Copy(complete = true, isLocal = true) { LocalAudioSource.open(resolver, local) }
            }
        }
        val key = AudioCache.cacheKeyOf(uri)
        val rendition = AudioCache.renditionsOf(uri).firstOrNull { it.key == key } ?: return null
        return Copy(rendition.isComplete, isLocal = false) { AudioCache.renditionDataSource(uri, rendition) }
    }

    companion object {
        private const val TAG = "NvsVocalEngine"
        private const val MODEL_RATE = 44100
        private const val INFER_THREADS = 2
        private const val OVERLAP_FRACTION = 0.06
        private const val LOOKAHEAD_CHUNKS = 4
        private const val POLL_MS = 250L
        private const val IDLE_MS = 600L
        private const val CACHE_WAIT_WARN_MS = 4_000L
        private const val INV_SHORT = 1f / 32767f
    }
}

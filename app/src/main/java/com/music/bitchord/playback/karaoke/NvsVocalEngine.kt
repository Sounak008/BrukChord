package com.music.bitchord.playback.karaoke

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.util.Log
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.LocalAudioSource
import com.music.bitchord.playback.smart.MelSpectrogram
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
        data object Preparing : Status
        data object Ready : Status
        data class Failed(val reason: String) : Status
    }

    private val resolver = context.applicationContext.contentResolver
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    @Volatile private var currentId: String? = null
    @Volatile private var currentItem: Item? = null
    @Volatile private var playheadSec: Double = 0.0
    @Volatile private var status: Status = Status.Off
    @Volatile private var paused = false

    private var spec: NvsModels.Spec = NvsModels.activeSpec()
    private var module: Module? = null
    private var moduleFile: String? = null
    private var stft: NvsStft? = null
    private var inputBuf: FloatBuffer? = null
    private var fallbackBuf: FloatBuffer? = null
    private var inputTensor: Tensor? = null
    private var chunkStepSamples = 0
    private var fadeSamples = 0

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
        if (currentId != item.id) {
            chunks.clear()
            tails.clear()
            failedChunks.clear()
            currentId = item.id
            currentItem = item
            status = Status.Preparing
            Log.i(TAG, "Following new track ${item.id} (${item.durationSeconds}s)")
        } else {
            currentItem = item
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
    }

    /** Frees every cached chunk and unloads the ExecuTorch model. */
    fun stop() {
        paused = true
        job?.cancel()
        job = null
        currentId = null
        currentItem = null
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
                status = Status.Preparing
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

                val targetChunk = pickNextChunk(item)
                if (targetChunk == null) {
                    if (hasChunkAt(playheadSec)) status = Status.Ready
                    delay(IDLE_MS)
                    continue
                }

                val produced = runChunk(item, targetChunk)
                if (produced) {
                    if (hasChunkAt(playheadSec)) status = Status.Ready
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
            stft = codec
            inputBuf = direct
            inputTensor = tensor
            fadeSamples = (targetSpec.chunkSamples * OVERLAP_FRACTION).toInt().coerceAtLeast(0)
            chunkStepSamples = targetSpec.chunkSamples - fadeSamples
            Log.i(TAG, "Loaded ExecuTorch ${targetSpec.id}: chunk=${targetSpec.chunkSamples} step=$chunkStepSamples fade=$fadeSamples")
            true
        }.getOrElse { err ->
            Log.e(TAG, "Failed loading ExecuTorch model ${targetSpec.id}", err)
            status = Status.Failed("Model error: ${err.message ?: err.javaClass.simpleName}")
            false
        }
    }

    private fun releaseModule() {
        runCatching { module?.destroy() }
        module = null
        moduleFile = null
        stft = null
        inputBuf = null
        fallbackBuf = null
        inputTensor = null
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
        // Decode slightly early so compressed Opus/AAC packet seeking still covers startSec cleanly,
        // then align sample 0 strictly to startSec using realStart.
        val decodeFrom = (startSec - 0.5).coerceAtLeast(0.0)
        val endSec = startSec + chunkLen.toDouble() / MODEL_RATE
        val copy = copyOf(item.uri) ?: return false

        val decoded = copy.open()?.use { AudioDecoder.decodeRegionStereo(it, decodeFrom, endSec) }
            ?: run {
                if (copy.complete) failedChunks.add(chunkIdx)
                return false
            }
        val (pcm, realStart) = decoded
        val rawLeft = MelSpectrogram.resample(pcm.left, pcm.sampleRate.toDouble(), MODEL_RATE.toDouble()) ?: return false
        val rawRight = MelSpectrogram.resample(pcm.right, pcm.sampleRate.toDouble(), MODEL_RATE.toDouble()) ?: return false

        val skip = ((startSec - realStart) * MODEL_RATE).roundToInt()
        val inL = FloatArray(chunkLen)
        val inR = FloatArray(chunkLen)
        val valid: Int
        if (skip >= 0) {
            val avail = (rawLeft.size - skip).coerceAtLeast(0)
            valid = minOf(avail, chunkLen)
            if (valid > 0) {
                rawLeft.copyInto(inL, 0, skip, skip + valid)
                rawRight.copyInto(inR, 0, skip, skip + valid)
            }
        } else {
            val pad = (-skip).coerceAtMost(chunkLen)
            val copyCount = minOf(rawLeft.size, chunkLen - pad)
            if (copyCount > 0) {
                rawLeft.copyInto(inL, pad, 0, copyCount)
                rawRight.copyInto(inR, pad, 0, copyCount)
            }
            valid = pad + copyCount
        }

        val wanted = if (item.durationSeconds > 0) {
            minOf(chunkLen, ((item.durationSeconds - startSec) * MODEL_RATE).toInt().coerceAtLeast(0))
        } else {
            chunkLen
        }
        if (!copy.complete && valid < wanted * 0.96) return false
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
        Log.i(TAG, "Chunk $chunkIdx (${"%.1f".format(audioSec)}s) took ${elapsed}ms (${"%.2f".format(audioSec * 1000.0 / elapsed.coerceAtLeast(1))}x RT)")
        return true
    }

    private class Copy(val complete: Boolean, val open: () -> MediaDataSource?)

    private fun copyOf(uri: Uri): Copy? {
        if (LocalAudioSource.isLocal(uri)) return Copy(complete = true) { LocalAudioSource.open(resolver, uri) }
        val key = AudioCache.cacheKeyOf(uri)
        val rendition = AudioCache.renditionsOf(uri).firstOrNull { it.key == key } ?: return null
        return Copy(rendition.isComplete) { AudioCache.renditionDataSource(uri, rendition) }
    }

    companion object {
        private const val TAG = "NvsVocalEngine"
        private const val MODEL_RATE = 44100
        private const val INFER_THREADS = 2
        private const val OVERLAP_FRACTION = 0.06
        private const val LOOKAHEAD_CHUNKS = 4
        private const val POLL_MS = 250L
        private const val IDLE_MS = 600L
        private const val INV_SHORT = 1f / 32767f
    }
}

package com.music.bitchord.playback.karaoke

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.util.Log
import com.music.bitchord.playback.AudioCache
import com.music.bitchord.playback.karaoke.TrackMasks.Result
import com.music.bitchord.playback.karaoke.VocalTrackMasks.VocalResult
import com.music.bitchord.playback.smart.AudioDecoder
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.playback.smart.LocalAudioSource
import com.music.bitchord.playback.smart.MelSpectrogram
import com.music.bitchord.playback.smart.VocalSpectrogram
import com.music.bitchord.playback.smart.VocalTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Background mask runner for Karaoke's two engines:
 * - 4-stem mode ([follow]): [StemSeparator] (`stems_scnet_q8.onnx`) on 5 GB+ devices.
 * - Lightweight vocal-only mode ([followVocal]): [VocalTracker.mask] (`vocals_umxhq_int8.onnx`)
 *   with automatic fallback to real-time Mid-Side DSP center cut if ONNX is unavailable, offline,
 *   or too slow on low-end phones.
 */
class KaraokeMasks(context: Context) {
    data class Item(val id: String, val uri: Uri, val durationSeconds: Double)

    private val resolver = context.applicationContext.contentResolver
    private val separator = StemSeparator(
        modelPath = { AutomixModels.path(AutomixModels.STEMS) },
        threads = 2,
    )
    private val vocalTracker = VocalTracker(
        modelPath = { AutomixModels.path(AutomixModels.VOCALS) },
        inferenceThreads = { 1 },
    )
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var order: List<Pair<String, TrackMasks>> = emptyList()
    private var vocalOrder: List<Pair<String, VocalTrackMasks>> = emptyList()
    private var job: Job? = null

    /** True while the active Karaoke model is still downloading. */
    @Volatile var awaitingModel = false
        private set

    /** 4-stem masks for [current] and [next]; clears any vocal-only masks. */
    @Synchronized
    fun follow(current: Item?, next: Item?): Pair<TrackMasks?, TrackMasks?> {
        vocalOrder = emptyList()
        val held = order.toMap()
        order = listOfNotNull(current, next).distinctBy { it.id }.map { item ->
            item.id to (held[item.id] ?: TrackMasks { index -> window(item, index) })
        }
        ensureWorker()
        val byId = order.toMap()
        return current?.let { byId[it.id] } to next?.let { byId[it.id] }
    }

    /** Lightweight vocal-only masks for [current] and [next]; clears any 4-stem masks. */
    @Synchronized
    fun followVocal(current: Item?, next: Item?): Pair<VocalTrackMasks?, VocalTrackMasks?> {
        order = emptyList()
        val held = vocalOrder.toMap()
        vocalOrder = listOfNotNull(current, next).distinctBy { it.id }.map { item ->
            item.id to (held[item.id] ?: VocalTrackMasks { index -> vocalWindow(item, index) })
        }
        ensureWorker()
        val byId = vocalOrder.toMap()
        return current?.let { byId[it.id] } to next?.let { byId[it.id] }
    }

    private fun ensureWorker() {
        if (job?.isActive != true) {
            job = scope.launch {
                while (isActive) {
                    val (fourStemTracks, vocalTracks) = synchronized(this@KaraokeMasks) {
                        order.map { it.second } to vocalOrder.map { it.second }
                    }
                    if (fourStemTracks.isEmpty() && vocalTracks.isEmpty()) break
                    val workedFour = fourStemTracks.any { it.step() }
                    val workedVocal = vocalTracks.any { it.step() }
                    if (!workedFour && !workedVocal) delay(IDLE_MS)
                }
            }
        }
    }

    /** Karaoke is off: stop working and let every mask and model session go. */
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        order = emptyList()
        vocalOrder = emptyList()
        awaitingModel = false
        scope.launch {
            separator.close()
            vocalTracker.release()
        }
    }

    private fun window(item: Item, index: Int): Result {
        val start = index * TrackMasks.STEP_SECONDS
        if (item.durationSeconds > 0 && start >= item.durationSeconds) return Result.PastEnd
        if (runCatching { AutomixModels.path(AutomixModels.STEMS) }.isFailure) {
            awaitingModel = true
            AutomixModels.downloadKaraoke(fourStem = true)
            return Result.NotYet
        }
        awaitingModel = false
        val copy = copyOf(item.uri) ?: return Result.NotYet
        val began = System.currentTimeMillis()
        val end = start + WINDOW_SECONDS
        val decoded = copy.open()?.use { AudioDecoder.decodeRegionStereo(it, start, end) }
            ?: return if (!copy.complete) Result.NotYet else if (index > 0) Result.PastEnd else Result.Failed
        val (pcm, realStart) = decoded
        val left = MelSpectrogram.resample(pcm.left, pcm.sampleRate, TrackMasks.MODEL_RATE) ?: return Result.Failed
        val right = MelSpectrogram.resample(pcm.right, pcm.sampleRate, TrackMasks.MODEL_RATE) ?: return Result.Failed
        val wanted = ((minOf(end, item.durationSeconds.takeIf { it > 0 } ?: end) - realStart) *
            TrackMasks.MODEL_RATE).toInt()
        if (!copy.complete && left.size < wanted * 0.98) return Result.NotYet
        val samples = minOf(left.size, StemSeparator.SEGMENT_SAMPLES)
        if (samples == 0) return if (index > 0) Result.PastEnd else Result.Failed
        val result = separator.separate(left.copyOf(samples), right.copyOf(samples))
            ?: return Result.Failed.also { Log.w(TAG, "No stems for ${item.id} window $index") }
        if (samples >= StemSeparator.SEGMENT_SAMPLES * 0.9 &&
            KaraokeDevice.record(TrackMasks.STEP_SECONDS, System.currentTimeMillis() - began) ==
            KaraokeDevice.Verdict.TooSlow
        ) {
            AutomixModels.deleteKaraoke()
            return Result.Failed
        }
        return Result.Ready(TrackMasks.Window(realStart, result.stems))
    }

    private fun vocalWindow(item: Item, index: Int): VocalResult {
        val start = index * VocalTrackMasks.STEP_SECONDS
        if (item.durationSeconds > 0 && start >= item.durationSeconds) return VocalResult.PastEnd
        if (!KaraokeDevice.mayRunVocalModel ||
            KaraokeDevice.vocalVerdict.value == KaraokeDevice.Verdict.TooSlow
        ) {
            awaitingModel = false
            return VocalResult.Fallback
        }
        if (!AutomixModels.isDownloaded(AutomixModels.VOCALS)) {
            if (AutomixModels.state.value is AutomixModels.State.Failed) {
                awaitingModel = false
                return VocalResult.Fallback
            }
            awaitingModel = true
            AutomixModels.downloadKaraoke(fourStem = false)
            return VocalResult.NotYet
        }
        awaitingModel = false
        val copy = copyOf(item.uri) ?: return VocalResult.NotYet
        val began = System.currentTimeMillis()
        val end = start + VOCAL_WINDOW_SECONDS
        val decoded = copy.open()?.use { AudioDecoder.decodeRegionStereo(it, start, end) }
            ?: return if (!copy.complete) VocalResult.NotYet else if (index > 0) VocalResult.PastEnd else VocalResult.Fallback
        val (pcm, realStart) = decoded
        val resampledL = MelSpectrogram.resample(pcm.left, pcm.sampleRate, VocalSpectrogram.sampleRate)
            ?: return VocalResult.Fallback
        val resampledR = MelSpectrogram.resample(pcm.right, pcm.sampleRate, VocalSpectrogram.sampleRate)
            ?: return VocalResult.Fallback
        val wanted = ((minOf(end, item.durationSeconds.takeIf { it > 0 } ?: end) - realStart) *
            VocalSpectrogram.sampleRate).toInt()
        if (!copy.complete && resampledL.size < wanted * 0.95) return VocalResult.NotYet
        if (resampledL.isEmpty()) return if (index > 0) VocalResult.PastEnd else VocalResult.Fallback
        val vocalMask = vocalTracker.mask(resampledL, resampledR, VocalSpectrogram.sampleRate)
            ?: return VocalResult.Fallback
        if (resampledL.size >= VocalSpectrogram.sampleRate * VocalTrackMasks.STEP_SECONDS * 0.85 &&
            KaraokeDevice.recordVocal(VocalTrackMasks.STEP_SECONDS, System.currentTimeMillis() - began) ==
            KaraokeDevice.Verdict.TooSlow
        ) {
            return VocalResult.Fallback
        }
        return VocalResult.Ready(VocalTrackMasks.Window(realStart, vocalMask))
    }

    private class Copy(val complete: Boolean, val open: () -> MediaDataSource?)

    private fun copyOf(uri: Uri): Copy? {
        if (LocalAudioSource.isLocal(uri)) return Copy(complete = true) { LocalAudioSource.open(resolver, uri) }
        val key = AudioCache.cacheKeyOf(uri)
        val rendition = AudioCache.renditionsOf(uri).firstOrNull { it.key == key } ?: return null
        return Copy(rendition.isComplete) { AudioCache.renditionDataSource(uri, rendition) }
    }

    companion object {
        private const val TAG = "KaraokeMasks"
        private const val IDLE_MS = 250L
        private const val WINDOW_SECONDS = StemSeparator.SEGMENT_SECONDS
        private const val VOCAL_WINDOW_SECONDS = 21.0
    }
}

package com.music.bitchord.playback

import androidx.media3.common.C
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.karaoke.StemCut
import com.music.bitchord.playback.karaoke.StemSeparator

/** One track's stems; see [com.music.bitchord.playback.karaoke.KaraokeMasks]. */
fun interface KaraokeMaskSource {
    /**
     * Fills [into] with each stem's share of every bin ([StemSeparator.STEMS] runs of
     * [StemSeparator.BINS]) for [channel] of the frame centred on [trackSample] of a
     * [sampleRate] stream, or returns false while that part isn't ready.
     */
    fun sharesAt(trackSample: Long, sampleRate: Int, channel: Int, into: FloatArray): Boolean
}

/** One track's phase-locked accompaniment + vocal waveform; see [com.music.bitchord.playback.karaoke.NvsVocalEngine]. */
fun interface KaraokeVocalSource {
    /**
     * Writes `[left, right]` phase-locked mixed sample (`accompaniment + vocal * vocalLevel`)
     * at [trackSample] of a [sampleRate] stream into [outPair].
     */
    fun sampleMixed(trackSample: Long, sampleRate: Int, vocalLevel: Float, outPair: FloatArray): Boolean
}

/**
 * Karaoke's stage of the [com.music.bitchord.playback.audio.DspChain]: drums, bass, other
 * and vocals each set to their own level ([StemCut]), first in the chain so the cut works on
 * the track as decoded.
 *
 * When a [KaraokeVocalSource] is attached (BrukChord's ExecuTorch `neri-vocal-separation`
 * backend), playback subtracts the exact neural vocal waveform directly with zero extra
 * latency (`out = mix - vocal * (1 - vocalLevel)`), keeping centered electric guitars intact
 * and cutting high-frequency falsetto cleanly.
 */
class KaraokeProcessor {
    @Volatile var enabled = false

    /** Neural waveform vocal source (preferred over STFT mask / DSP). */
    @Volatile var vocalSource: KaraokeVocalSource? = null

    /** The sliders, in [StemSeparator]'s stem order: 1 as recorded, 0 as much out as the stems find. */
    @Volatile var levels: FloatArray = FloatArray(StemSeparator.STEMS) { 1f }

    /** Track time of the next block, in µs, or [C.TIME_UNSET] when the sink can't say. */
    var blockTrackUs = C.TIME_UNSET

    @Volatile private var current: KaraokeMaskSource? = null
    @Volatile private var upcoming: KaraokeMaskSource? = null
    @Volatile private var pastBoundary = false

    private var sampleRate = 0
    private var channels = 0
    private var cut: StemCut? = null
    private var appliedCut = 0f
    private val vocalPair = FloatArray(2)
    private var fed = 0L
    private var trackOffset = 0L
    private var scratch = FloatArray(0)

    /** Whether the last block went through the cut (false on a mono stream, or one the chain never sees). */
    @Volatile var running = false
        private set

    /** How far behind the input the output runs; 0 while not cutting or using waveform subtraction. */
    val latencyUs: Long
        get() = if (vocalSource == null && cut != null && sampleRate > 0) {
            StemCut.LATENCY * 1_000_000L / sampleRate
        } else {
            0L
        }

    /** The playing track's masks and the next one's. Called on every track change. */
    fun setSources(current: KaraokeMaskSource?, upcoming: KaraokeMaskSource?) {
        this.current = current
        this.upcoming = upcoming
        pastBoundary = false
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        channels = channelCount
        cut = null
    }

    fun process(block: AudioBlock) {
        val frames = block.frameCount
        if (!enabled || channels != 2 || sampleRate <= 0 || frames == 0) {
            cut = null
            appliedCut = 0f
            running = false
            return
        }
        running = true
        // Rounded: block times are whole µs, and truncating would jitter the mapping by a sample.
        if (blockTrackUs != C.TIME_UNSET) trackOffset = (blockTrackUs * sampleRate + 500_000L) / 1_000_000L - fed

        val vSource = vocalSource
        if (vSource != null) {
            cut = null
            val targetVocal = levels[StemSeparator.VOCALS].coerceIn(0f, 1f)
            val samples = block.samples
            val sr = sampleRate
            val offset = trackOffset
            for (i in 0 until frames) {
                val sampleIdx = fed + i + offset
                val hasMixed = targetVocal < 0.999f && sampleIdx >= 0 &&
                    vSource.sampleMixed(sampleIdx, sr, targetVocal, vocalPair)
                val goal = if (hasMixed) 1f else 0f
                appliedCut += (goal - appliedCut) * VOCAL_GLIDE
                if (hasMixed && appliedCut > 0.0005f) {
                    val base = i * 2
                    val dry = 1f - appliedCut
                    samples[base] = samples[base] * dry + vocalPair[0] * appliedCut
                    samples[base + 1] = samples[base + 1] * dry + vocalPair[1] * appliedCut
                }
            }
            fed += frames
            return
        }

        val active = cut ?: StemCut().also {
            cut = it
            fed = 0
        }
        levels.copyInto(active.levels)
        if (scratch.size < frames * 2) scratch = FloatArray(frames * 2)
        block.samples.copyInto(scratch, 0, 0, frames * 2)
        val source = if (pastBoundary) upcoming else current
        val offset = trackOffset
        active.process(scratch, frames, block.samples) { centre, channel, into ->
            val sample = centre + offset
            source != null && sample >= 0 && source.sharesAt(sample, sampleRate, channel, into)
        }
        fed += frames
    }

    /** A new track has begun gaplessly on this sink. */
    fun onStreamBoundary() {
        pastBoundary = true
    }

    /** A seek or a skip: the audio starts again, and the service's current track is the one playing. */
    fun flush() {
        cut?.reset()
        appliedCut = 0f
        fed = 0
        pastBoundary = false
    }

    fun reset() {
        cut = null
        appliedCut = 0f
        running = false
        sampleRate = 0
        channels = 0
    }

    companion object {
        /** ~15 ms smoothing ramp at 44.1 kHz to prevent clicks on chunk edges or slider drags. */
        private const val VOCAL_GLIDE = 0.003f
    }
}

package com.music.bitchord.playback

import androidx.media3.common.C
import com.music.bitchord.playback.audio.AudioBlock
import com.music.bitchord.playback.karaoke.StemCut
import com.music.bitchord.playback.karaoke.StemSeparator
import com.music.bitchord.playback.karaoke.VocalCut

/** One track's stems; see [com.music.bitchord.playback.karaoke.KaraokeMasks]. */
fun interface KaraokeMaskSource {
    /**
     * Fills [into] with each stem's share of every bin ([StemSeparator.STEMS] runs of
     * [StemSeparator.BINS]) for [channel] of the frame centred on [trackSample] of a
     * [sampleRate] stream, or returns false while that part isn't ready.
     */
    fun sharesAt(trackSample: Long, sampleRate: Int, channel: Int, into: FloatArray): Boolean
}

/** One track's vocal-only mask; see [com.music.bitchord.playback.karaoke.VocalTrackMasks]. */
fun interface KaraokeVocalMaskSource {
    fun vocalMaskAt(trackSample: Long, sampleRate: Int, channel: Int, into: FloatArray): Boolean
}

/**
 * Karaoke's stage of the [com.music.bitchord.playback.audio.DspChain], supporting both:
 * - Lightweight vocal-only mode ([fourStemMode] == false): uses [VocalCut] with [VocalTracker] masks
 *   or automatic real-time Mid-Side center-channel DSP fallback ([allowCenterFallback]).
 * - 4-stem mode ([fourStemMode] == true): uses [StemCut] with [StemSeparator] masks.
 *
 * Both cuts share identical 4096-sample STFT latency, so latency reporting stays consistent.
 */
class KaraokeProcessor {
    @Volatile var enabled = false

    /** True for 4-stem separation ([StemCut]); false for lightweight vocal-only ([VocalCut]). */
    @Volatile var fourStemMode = true

    /** Allow [VocalCut] to run real-time stereo center-channel vocal suppression when no mask is ready. */
    @Volatile var allowCenterFallback = false

    /** The sliders, in [StemSeparator]'s stem order: 1 as recorded, 0 cut. */
    @Volatile var levels: FloatArray = FloatArray(StemSeparator.STEMS) { 1f }

    /** Track time of the next block, in µs, or [C.TIME_UNSET] when the sink can't say. */
    var blockTrackUs = C.TIME_UNSET

    @Volatile private var current: KaraokeMaskSource? = null
    @Volatile private var upcoming: KaraokeMaskSource? = null
    @Volatile private var vocalCurrent: KaraokeVocalMaskSource? = null
    @Volatile private var vocalUpcoming: KaraokeVocalMaskSource? = null
    @Volatile private var pastBoundary = false

    private var sampleRate = 0
    private var channels = 0
    private var cut: StemCut? = null
    private var vocalCut: VocalCut? = null
    private var fed = 0L
    private var trackOffset = 0L
    private var scratch = FloatArray(0)

    /** Whether the last block went through the cut (false on a mono stream, or one the chain never sees). */
    @Volatile var running = false
        private set

    /** How far behind the input the output runs; 0 while not cutting. */
    val latencyUs: Long
        get() = if ((cut != null || vocalCut != null) && sampleRate > 0) {
            StemCut.LATENCY * 1_000_000L / sampleRate
        } else {
            0L
        }

    /** The playing track's masks and the next one's (4-stem). Called on every track change. */
    fun setSources(current: KaraokeMaskSource?, upcoming: KaraokeMaskSource?) {
        this.current = current
        this.upcoming = upcoming
        pastBoundary = false
    }

    /** The playing track's vocal masks and the next one's (vocal-only mode). */
    fun setVocalSources(current: KaraokeVocalMaskSource?, upcoming: KaraokeVocalMaskSource?) {
        this.vocalCurrent = current
        this.vocalUpcoming = upcoming
        pastBoundary = false
    }

    fun configure(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        channels = channelCount
        cut = null
        vocalCut = null
    }

    fun process(block: AudioBlock) {
        val frames = block.frameCount
        if (!enabled || channels != 2 || sampleRate <= 0 || frames == 0) {
            cut = null
            vocalCut = null
            running = false
            return
        }
        running = true
        if (scratch.size < frames * 2) scratch = FloatArray(frames * 2)
        block.samples.copyInto(scratch, 0, 0, frames * 2)
        if (blockTrackUs != C.TIME_UNSET) trackOffset = (blockTrackUs * sampleRate + 500_000L) / 1_000_000L - fed
        val offset = trackOffset

        if (fourStemMode) {
            vocalCut = null
            val active = cut ?: StemCut().also {
                cut = it
                fed = 0
            }
            levels.copyInto(active.levels)
            val source = if (pastBoundary) upcoming else current
            active.process(scratch, frames, block.samples) { centre, channel, into ->
                val sample = centre + offset
                source != null && sample >= 0 && source.sharesAt(sample, sampleRate, channel, into)
            }
        } else {
            cut = null
            val active = vocalCut ?: VocalCut().also {
                vocalCut = it
                fed = 0
            }
            active.level = levels[StemSeparator.VOCALS]
            active.centerFallback = allowCenterFallback
            active.sampleRateHz = sampleRate
            val source = if (pastBoundary) vocalUpcoming else vocalCurrent
            active.process(scratch, frames, block.samples) { centre, channel, into ->
                val sample = centre + offset
                source != null && sample >= 0 && source.vocalMaskAt(sample, sampleRate, channel, into)
            }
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
        vocalCut?.reset()
        fed = 0
        pastBoundary = false
    }

    fun reset() {
        cut = null
        vocalCut = null
        running = false
        sampleRate = 0
        channels = 0
    }
}

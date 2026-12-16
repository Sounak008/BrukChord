package com.music.bitchord.playback.karaoke

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.playback.smart.VocalSpectrogram
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Capability and runtime benchmark verdicts for Karaoke's two engines:
 *
 * 1. Lightweight vocal-only mode (default): runs `vocals_umxhq_int8.onnx` (~9 MB) via
 *    [VocalTracker.mask], with automatic real-time Mid-Side center-channel DSP fallback on low-end
 *    or 32-bit devices or if ONNX inference falls behind, so default Karaoke works on all phones.
 * 2. Optional 4-stem mode ([AppSettings.karaokeFourStem]): runs `stems_scnet_q8.onnx` (~26.8 MB)
 *    with a 5 GB RAM cap ([MIN_FOUR_STEM_MEMORY_BYTES]) and runtime speed verification ([record]).
 */
object KaraokeDevice {
    enum class Verdict { Unknown, Capable, TooSlow }

    private val _verdict = MutableStateFlow(Verdict.Unknown)
    val verdict: StateFlow<Verdict> = _verdict.asStateFlow()

    private val _vocalVerdict = MutableStateFlow(Verdict.Unknown)
    val vocalVerdict: StateFlow<Verdict> = _vocalVerdict.asStateFlow()

    private val _fourStemUnsupported = MutableStateFlow(false)
    val fourStemUnsupported: StateFlow<Boolean> = _fourStemUnsupported.asStateFlow()

    /** Out of reach for the currently active engine: always false in lightweight vocal-only mode. */
    private val _unsupported = MutableStateFlow(false)
    val unsupported: StateFlow<Boolean> = _unsupported.asStateFlow()

    /** Always true: default vocal-only mode uses lightweight ONNX or automatic DSP fallback. */
    @Volatile var mayRun = true
        private set

    /** Whether this 5 GB+ 64-bit phone may attempt optional 4-stem separation. */
    @Volatile var fourStemMayRun = false
        private set

    /** Whether lightweight ONNX vocal separation may run (otherwise DSP center cut runs). */
    @Volatile var mayRunVocalModel = false
        private set

    private var prefs: SharedPreferences? = null

    fun install(context: Context) {
        val manager = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { manager?.getMemoryInfo(it) }
        val cores = Runtime.getRuntime().availableProcessors()
        val has64Bit = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        mayRun = true
        mayRunVocalModel = manager != null && !manager.isLowRamDevice && has64Bit && VocalSpectrogram.available
        fourStemMayRun = manager != null &&
            !manager.isLowRamDevice &&
            memory.totalMem >= MIN_FOUR_STEM_MEMORY_BYTES &&
            cores >= MIN_FOUR_STEM_CORES &&
            has64Bit
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { prefs = it }
        val fourStemTimed = stored.getInt(KEY_VERSION, -1) == BuildConfig.VERSION_CODE &&
            stored.getString(KEY_MODEL, null) == AutomixModels.STEMS.fileName
        _verdict.value = if (fourStemTimed) {
            Verdict.entries.getOrNull(stored.getInt(KEY_VERDICT, 0)) ?: Verdict.Unknown
        } else {
            Verdict.Unknown
        }
        val vocalTimed = stored.getInt(KEY_VOCAL_VERSION, -1) == BuildConfig.VERSION_CODE &&
            stored.getString(KEY_VOCAL_MODEL, null) == AutomixModels.VOCALS.fileName
        _vocalVerdict.value = if (vocalTimed) {
            Verdict.entries.getOrNull(stored.getInt(KEY_VOCAL_VERDICT, 0)) ?: Verdict.Unknown
        } else {
            Verdict.Unknown
        }
        refreshUnsupported()
        Log.i(
            TAG,
            "memory ${memory.totalMem / 1_000_000} MB, $cores cores, 64bit=$has64Bit: " +
                "vocalModel=$mayRunVocalModel (${_vocalVerdict.value}), fourStem=$fourStemMayRun (${_verdict.value})",
        )
    }

    fun refreshUnsupported() {
        val fourStemBlocked = !fourStemMayRun || _verdict.value == Verdict.TooSlow
        _fourStemUnsupported.value = fourStemBlocked
        _unsupported.value = AppSettings.karaokeFourStem.value && fourStemBlocked
    }

    /** First full 4-stem window timing: [audioSeconds] prepared in [millis]. */
    fun record(audioSeconds: Double, millis: Long): Verdict {
        if (_verdict.value != Verdict.Unknown) return _verdict.value
        val speed = audioSeconds * 1000.0 / millis.coerceAtLeast(1)
        val verdict = if (speed >= MIN_FOUR_STEM_SPEED) Verdict.Capable else Verdict.TooSlow
        Log.i(TAG, "4-stem separated ${"%.1f".format(audioSeconds)} s in $millis ms (${"%.2f".format(speed)}x): $verdict")
        _verdict.value = verdict
        refreshUnsupported()
        prefs?.edit()
            ?.putInt(KEY_VERDICT, verdict.ordinal)
            ?.putInt(KEY_VERSION, BuildConfig.VERSION_CODE)
            ?.putString(KEY_MODEL, AutomixModels.STEMS.fileName)
            ?.apply()
        return verdict
    }

    /** First full lightweight vocal window timing; TooSlow drops gracefully to DSP fallback. */
    fun recordVocal(audioSeconds: Double, millis: Long): Verdict {
        if (_vocalVerdict.value != Verdict.Unknown) return _vocalVerdict.value
        val speed = audioSeconds * 1000.0 / millis.coerceAtLeast(1)
        val verdict = if (speed >= MIN_VOCAL_SPEED) Verdict.Capable else Verdict.TooSlow
        Log.i(TAG, "vocal model separated ${"%.1f".format(audioSeconds)} s in $millis ms (${"%.2f".format(speed)}x): $verdict")
        _vocalVerdict.value = verdict
        prefs?.edit()
            ?.putInt(KEY_VOCAL_VERDICT, verdict.ordinal)
            ?.putInt(KEY_VOCAL_VERSION, BuildConfig.VERSION_CODE)
            ?.putString(KEY_VOCAL_MODEL, AutomixModels.VOCALS.fileName)
            ?.apply()
        return verdict
    }

    private const val TAG = "KaraokeDevice"
    private const val PREFS = "karaoke_device"
    private const val KEY_VERDICT = "verdict"
    private const val KEY_VERSION = "version"
    private const val KEY_MODEL = "model"
    private const val KEY_VOCAL_VERDICT = "vocal_verdict"
    private const val KEY_VOCAL_VERSION = "vocal_version"
    private const val KEY_VOCAL_MODEL = "vocal_model"

    /** A 5 GB device reports ~4.5+ GB after kernel/GPU reservations; blocks <=4 GB RAM devices cleanly. */
    private const val MIN_FOUR_STEM_MEMORY_BYTES = 4_500_000_000L
    private const val MIN_FOUR_STEM_CORES = 6
    private const val MIN_FOUR_STEM_SPEED = 1.4
    private const val MIN_VOCAL_SPEED = 1.1
}

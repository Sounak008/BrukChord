package com.music.bitchord.playback.karaoke

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.music.bitchord.data.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Manages the `cwuom/neri-vocal-separation` ExecuTorch `.pte` models
 * (published at `vocal-separation-v4` of NeriPlayer):
 *  - [ULTRA] (`nvs-p-v5.pte`, 104.2 MB): pruned Mel-Band RoFormer, **10.90 dB** Vocal SDR
 *  - [STANDARD] (`nvs-m-v1.pte`, 25.4 MB): fast band-split Conv+Attention, **7.69 dB** Vocal SDR
 */
object NvsModels {
    data class Spec(
        val id: String,
        val fileName: String,
        val url: String,
        val bytes: Long,
        val sha256: String,
        val sampleRate: Int,
        val nFft: Int,
        val hop: Int,
        val bins: Int,
        val frames: Int,
    ) {
        val chunkSamples: Int get() = (frames - 1) * hop
    }

    private const val RELEASE_BASE =
        "https://github.com/cwuom/NeriPlayer/releases/download/vocal-separation-v4/"

    val STANDARD = Spec(
        id = "nvs-m-v1",
        fileName = "nvs-m-v1.pte",
        url = "${RELEASE_BASE}nvs-m-v1.pte",
        bytes = 26_636_672L,
        sha256 = "ec4d847ff9dd4ec3f5d56d9dcb8f80bfca0de9ff04e52a5d8a39749a9a28e756",
        sampleRate = 44100,
        nFft = 4096,
        hop = 1024,
        bins = 2048,
        frames = 256,
    )

    val ULTRA = Spec(
        id = "nvs-p-v5",
        fileName = "nvs-p-v5.pte",
        url = "${RELEASE_BASE}nvs-p-v5.pte",
        bytes = 109_215_552L,
        sha256 = "a2237ef7d292945c6da89a76433feba6029e7d1e0f925a2eeb1472e68ae4dfa2",
        sampleRate = 44100,
        nFft = 2048,
        hop = 441,
        bins = 1024,
        frames = 768,
    )

    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Downloading(val spec: Spec, val percent: Int) : DownloadState
        data class Ready(val spec: Spec, val file: File) : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    @Volatile private var filesDir: File? = null
    @Volatile private var preferred: Spec = STANDARD
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val downloadClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    fun install(context: Context) {
        val dir = File(context.applicationContext.filesDir, "nvs_models").also { it.mkdirs() }
        val am = context.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val is64Bit = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        // Default to STANDARD (nvs-m-v1.pte, 25.4 MB, 4.61 GMAC/s, 115 MB RAM, 7.69 dB SDR):
        // 4x smaller download and ~11x faster per-chunk inference than ULTRA (nvs-p-v5.pte,
        // 104 MB, 50.7 GMAC/s), so karaoke starts fast on every phone without choking CPU.
        val picked = STANDARD
        synchronized(lock) {
            filesDir = dir
            preferred = picked
            val existing = fileFor(picked)
            if (existing != null && existing.length() == picked.bytes) {
                _state.value = DownloadState.Ready(picked, existing)
            }
        }
        Log.i(TAG, "Installed NvsModels: selected=${picked.id} (${picked.bytes / 1_048_576} MB, 64bit=$is64Bit, ram=${mem.totalMem / 1_048_576} MB)")
    }

    fun activeSpec(): Spec = preferred

    fun readyFile(spec: Spec = preferred): File? {
        val f = fileFor(spec) ?: return null
        val ok = f.exists() && f.isFile && f.length() == spec.bytes
        if (!ok && (_state.value as? DownloadState.Ready)?.spec?.id == spec.id) {
            _state.value = DownloadState.Idle
        }
        return f.takeIf { ok }
    }

    /** Bytes currently occupied on disk by downloaded NVS karaoke models. */
    val presentBytes: Long
        get() = listOf(STANDARD, ULTRA).sumOf { fileFor(it)?.takeIf(File::exists)?.length() ?: 0L }

    /** Cancels any active download and deletes every downloaded NVS karaoke model. */
    fun delete() {
        synchronized(lock) {
            job?.cancel()
            job = null
            val dir = filesDir
            if (dir != null && dir.exists()) {
                dir.listFiles()?.forEach { f ->
                    if (f.name.endsWith(".pte") || f.name.endsWith(".part")) f.delete()
                }
            }
            _state.value = DownloadState.Idle
        }
        Log.i(TAG, "Deleted NVS karaoke models")
    }

    /** Ensures [spec] is downloaded; returns immediately if already running or present. */
    fun ensureDownloaded(spec: Spec = preferred) {
        val existing = readyFile(spec)
        if (existing != null) {
            _state.value = DownloadState.Ready(spec, existing)
            return
        }
        synchronized(lock) {
            if (filesDir == null || job?.isActive == true) return
            _state.value = DownloadState.Downloading(spec, 0)
            job = scope.launch {
                runCatching { download(spec) }
                    .onSuccess { file ->
                        _state.value = DownloadState.Ready(spec, file)
                        Log.i(TAG, "Model ready: ${spec.fileName}")
                    }
                    .onFailure { err ->
                        val msg = err.message ?: err.javaClass.simpleName
                        Log.w(TAG, "Model download failed for ${spec.fileName}", err)
                        _state.value = DownloadState.Failed(msg)
                    }
            }
        }
    }

    private fun fileFor(spec: Spec): File? = filesDir?.let { File(it, spec.fileName) }

    private fun download(spec: Spec): File {
        val target = fileFor(spec) ?: throw IOException("NvsModels not initialized")
        val part = File(target.parentFile, "${spec.fileName}.part")
        val request = Request.Builder().url(spec.url).build()
        Log.i(TAG, "Downloading ${spec.url}")
        downloadClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body
            val digest = MessageDigest.getInstance("SHA-256")
            var read = 0L
            var lastPct = -1
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        read += n
                        if (read > spec.bytes) throw IOException("File larger than expected")
                        val pct = ((read * 100L) / spec.bytes).toInt().coerceIn(0, 99)
                        if (pct != lastPct) {
                            lastPct = pct
                            _state.value = DownloadState.Downloading(spec, pct)
                        }
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (read != spec.bytes || sha != spec.sha256) {
                part.delete()
                throw IOException("SHA-256 mismatch ($read bytes)")
            }
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.delete()
            throw IOException("Could not save ${spec.fileName}")
        }
        return target
    }

    private const val TAG = "NvsModels"
}

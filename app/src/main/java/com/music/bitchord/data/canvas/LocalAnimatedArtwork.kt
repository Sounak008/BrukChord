package com.music.bitchord.data.canvas

import com.music.bitchord.data.model.Song
import java.io.File
import java.net.URI
import java.util.Locale

/**
 * Resolves locally stored animated artwork alongside downloaded or local audio files.
 *
 * Supports the conventions used by:
 * - https://artwork.m8tec.top/ (`<album>_artwork_square.(mp4|webp)` and `<album>_artwork_tall.(mp4|webp)`)
 * - https://github.com/m8tec/animated-artwork-downloader (`cover.webp`, `cover-tall.webp`, plus `.mp4`)
 * - Per-track sidecars (`<track_stem>.(mp4|webp)`, `<track_stem>-tall.(mp4|webp)`) and common folder names
 *   (`cover`, `artwork`, `folder`, `canvas`).
 *
 * Static `.webp` covers are skipped via [isAnimatedWebp] so non-animated album art never masks
 * real animated artwork or still-image rendering.
 */
object LocalAnimatedArtwork {

    private val VIDEO_EXTENSIONS = listOf("mp4", "m4v", "mov")
    private val SQUARE_STEMS = listOf("cover", "artwork", "folder", "canvas")
    private val TALL_STEMS = listOf("cover-tall", "artwork-tall", "folder-tall", "canvas-tall")

    /**
     * Finds local animated artwork for [song], or null if none is present beside its file.
     * Callers check this before any internet lookup so local animated files are always preferred.
     */
    fun find(song: Song): CanvasArtwork? {
        val audioFile = resolveAudioFile(song) ?: return null
        val dir = audioFile.parentFile ?: return null
        if (!dir.isDirectory) return null

        val stem = audioFile.nameWithoutExtension
        val albumPrefix = song.albumName?.trim()?.takeIf { it.isNotEmpty() }?.let(::sanitizeFileName)

        val squareFile = findSquareFile(dir, stem, albumPrefix)
        val tallFile = findTallFile(dir, stem, albumPrefix)
        if (squareFile == null && tallFile == null) return null

        val squareUri = squareFile?.toUriString()
        val tallUri = tallFile?.toUriString()
        return CanvasArtwork(
            url = squareUri ?: tallUri!!,
            fallbackUrl = tallUri?.takeIf { squareUri != null && it != squareUri },
            title = song.title,
            artist = song.artist,
            album = song.albumName,
            source = CanvasSource.OTHER,
            portraitUrl = tallUri,
        )
    }

    internal fun findSquareFile(dir: File, trackStem: String, albumPrefix: String?): File? {
        val exactNames = buildList {
            for (ext in VIDEO_EXTENSIONS) add("$trackStem.$ext")
            add("$trackStem.webp")
            add("${trackStem}_artwork_square.mp4")
            add("${trackStem}_artwork_square.webp")
            if (albumPrefix != null) {
                add("${albumPrefix}_artwork_square.mp4")
                add("${albumPrefix}_artwork_square.webp")
            }
            for (name in SQUARE_STEMS) {
                for (ext in VIDEO_EXTENSIONS) add("$name.$ext")
                add("$name.webp")
            }
        }
        firstValidCandidate(dir, exactNames)?.let { return it }

        val entries = dir.listFiles()?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
        // Case-insensitive exact match for Navidrome / m8tec defaults and artwork.m8tec.top downloads.
        val lowerMap = entries.filter { it.isFile }.associateBy { it.name.lowercase(Locale.ROOT) }
        for (name in exactNames) {
            lowerMap[name.lowercase(Locale.ROOT)]?.takeIf(::isSupportedAnimatedFile)?.let { return it }
        }
        return entries.firstOrNull { file ->
            if (!file.isFile) return@firstOrNull false
            val lower = file.name.lowercase(Locale.ROOT)
            (lower.contains("_artwork_square.") || lower.contains("artwork_square")) &&
                isSupportedAnimatedFile(file)
        }
    }

    internal fun findTallFile(dir: File, trackStem: String, albumPrefix: String?): File? {
        val exactNames = buildList {
            for (ext in VIDEO_EXTENSIONS) add("$trackStem-tall.$ext")
            add("$trackStem-tall.webp")
            add("${trackStem}_artwork_tall.mp4")
            add("${trackStem}_artwork_tall.webp")
            if (albumPrefix != null) {
                add("${albumPrefix}_artwork_tall.mp4")
                add("${albumPrefix}_artwork_tall.webp")
            }
            for (name in TALL_STEMS) {
                for (ext in VIDEO_EXTENSIONS) add("$name.$ext")
                add("$name.webp")
            }
        }
        firstValidCandidate(dir, exactNames)?.let { return it }

        val entries = dir.listFiles()?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
        val lowerMap = entries.filter { it.isFile }.associateBy { it.name.lowercase(Locale.ROOT) }
        for (name in exactNames) {
            lowerMap[name.lowercase(Locale.ROOT)]?.takeIf(::isSupportedAnimatedFile)?.let { return it }
        }
        return entries.firstOrNull { file ->
            if (!file.isFile) return@firstOrNull false
            val lower = file.name.lowercase(Locale.ROOT)
            (lower.contains("_artwork_tall.") || lower.contains("artwork_tall")) &&
                isSupportedAnimatedFile(file)
        }
    }

    private fun firstValidCandidate(dir: File, names: List<String>): File? {
        for (name in names) {
            val candidate = File(dir, name)
            if (candidate.isFile && isSupportedAnimatedFile(candidate)) return candidate
        }
        return null
    }

    private fun isSupportedAnimatedFile(file: File): Boolean {
        if (!file.canRead() || file.length() <= 0L) return false
        val ext = file.extension.lowercase(Locale.ROOT)
        return when {
            ext in VIDEO_EXTENSIONS -> true
            ext == "webp" -> isAnimatedWebp(file)
            else -> false
        }
    }

    /**
     * Checks the RIFF/WebP container header for animation (`VP8X` animation bit or `ANIM` chunk)
     * so static `.webp` cover images are not mistaken for animated artwork.
     */
    internal fun isAnimatedWebp(file: File): Boolean {
        val buf = ByteArray(256)
        val read = runCatching {
            file.inputStream().use { it.read(buf) }
        }.getOrDefault(0)
        if (read < 16) return false
        return isAnimatedWebp(buf.copyOf(read))
    }

    internal fun isAnimatedWebp(bytes: ByteArray): Boolean {
        if (bytes.size < 16) return false
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) return false
        if (bytes[8] != 'W'.code.toByte() || bytes[9] != 'E'.code.toByte() ||
            bytes[10] != 'B'.code.toByte() || bytes[11] != 'P'.code.toByte()
        ) return false

        var offset = 12
        while (offset + 8 <= bytes.size) {
            val fourCc = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = ((bytes[offset + 4].toInt() and 0xFF)) or
                ((bytes[offset + 5].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 6].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 7].toInt() and 0xFF) shl 24)
            if (fourCc == "ANIM") return true
            if (fourCc == "VP8X" && offset + 9 <= bytes.size) {
                val flags = bytes[offset + 8].toInt() and 0xFF
                if ((flags and 0x02) != 0) return true
            }
            if (chunkSize < 0) break
            val padded = chunkSize + (chunkSize and 1)
            val next = offset.toLong() + 8L + padded.toLong()
            if (next <= offset || next > bytes.size) break
            offset = next.toInt()
        }
        return false
    }

    internal fun sanitizeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "artwork" }

    private fun resolveAudioFile(song: Song): File? {
        song.localPath?.takeIf { it.isNotBlank() }?.let { path ->
            return File(path)
        }
        val uriStr = song.localUri ?: return null
        if (uriStr.startsWith("file://", ignoreCase = true)) {
            return runCatching { File(URI(uriStr)) }.getOrNull()
        }
        return null
    }

    private fun File.toUriString(): String = toURI().toASCIIString()
}

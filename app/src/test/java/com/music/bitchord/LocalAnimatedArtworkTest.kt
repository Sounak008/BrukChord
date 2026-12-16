package com.music.bitchord

import com.music.bitchord.data.canvas.CanvasRepository
import com.music.bitchord.data.canvas.LocalAnimatedArtwork
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalAnimatedArtworkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun animatedWebpBytes(): ByteArray = byteArrayOf(
        'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
        24, 0, 0, 0,
        'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
        'V'.code.toByte(), 'P'.code.toByte(), '8'.code.toByte(), 'X'.code.toByte(),
        10, 0, 0, 0,
        0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    )

    private fun staticWebpBytes(): ByteArray = byteArrayOf(
        'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
        24, 0, 0, 0,
        'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
        'V'.code.toByte(), 'P'.code.toByte(), '8'.code.toByte(), 'X'.code.toByte(),
        10, 0, 0, 0,
        0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    )

    @Test
    fun `isAnimatedWebp distinguishes animated and static webp headers`() {
        assertTrue(LocalAnimatedArtwork.isAnimatedWebp(animatedWebpBytes()))
        assertFalse(LocalAnimatedArtwork.isAnimatedWebp(staticWebpBytes()))
        assertFalse(LocalAnimatedArtwork.isAnimatedWebp(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `detects m8tec cover webp and cover-tall webp in album folder`() {
        val dir = tempFolder.newFolder("Plastic Beach")
        val audio = File(dir, "01 On Melancholy Hill.flac").apply { writeBytes(byteArrayOf(0)) }
        val square = File(dir, "cover.webp").apply { writeBytes(animatedWebpBytes()) }
        val tall = File(dir, "cover-tall.webp").apply { writeBytes(animatedWebpBytes()) }

        val song = Song(
            videoId = "yt_123",
            title = "On Melancholy Hill",
            artist = "Gorillaz",
            albumName = "Plastic Beach",
            thumbnailUrl = null,
            fromAutoplay = false,
            localUri = "content://media/external/audio/media/42",
            localPath = audio.absolutePath,
        )

        val art = LocalAnimatedArtwork.find(song)
        assertNotNull(art)
        assertTrue(art!!.url.endsWith(square.name))
        assertTrue(art.portraitUrl!!.endsWith(tall.name))
    }

    @Test
    fun `ignores static cover webp and picks artwork m8tec top mp4 files`() {
        val dir = tempFolder.newFolder("Album")
        val audio = File(dir, "02 Track.m4a").apply { writeBytes(byteArrayOf(0)) }
        File(dir, "cover.webp").apply { writeBytes(staticWebpBytes()) }
        val m8tecSquare = File(dir, "My Album_artwork_square.mp4").apply { writeBytes(byteArrayOf(0, 0, 0, 1)) }
        val m8tecTall = File(dir, "My Album_artwork_tall.mp4").apply { writeBytes(byteArrayOf(0, 0, 0, 2)) }

        val song = Song(
            videoId = "yt_456",
            title = "Track",
            artist = "Artist",
            albumName = "My Album",
            thumbnailUrl = null,
            fromAutoplay = false,
            localPath = audio.absolutePath,
        )

        val art = LocalAnimatedArtwork.find(song)
        assertNotNull(art)
        assertEquals(m8tecSquare.toURI().toASCIIString(), art!!.url)
        assertEquals(m8tecTall.toURI().toASCIIString(), art.portraitUrl)
    }

    @Test
    fun `per-track mp4 sidecar takes priority and CanvasRepository prefers local over internet`() {
        val dir = tempFolder.newFolder("Mixed")
        val audio = File(dir, "03 Special.mp3").apply { writeBytes(byteArrayOf(0)) }
        File(dir, "cover.mp4").apply { writeBytes(byteArrayOf(1)) }
        val trackMp4 = File(dir, "03 Special.mp4").apply { writeBytes(byteArrayOf(2)) }

        val song = Song(
            videoId = "non_empty_remote_id",
            title = "Special",
            artist = "Artist",
            thumbnailUrl = null,
            fromAutoplay = false,
            localUri = "content://media/external/audio/media/99",
            localPath = audio.absolutePath,
        )

        val art = runBlocking { CanvasRepository.canvasFor(song) }
        assertNotNull(art)
        assertTrue(art!!.url.startsWith("file:"))
        assertEquals(trackMp4.toURI().toASCIIString(), art.url)
        assertNotNull(CanvasRepository.cached(song))
    }

    @Test
    fun `returns null when folder only has static webp and no video`() {
        val dir = tempFolder.newFolder("StaticOnly")
        val audio = File(dir, "song.flac").apply { writeBytes(byteArrayOf(0)) }
        File(dir, "cover.webp").apply { writeBytes(staticWebpBytes()) }

        val song = Song(
            videoId = "",
            title = "Song",
            artist = "Artist",
            thumbnailUrl = null,
            fromAutoplay = false,
            localPath = audio.absolutePath,
        )

        assertNull(LocalAnimatedArtwork.find(song))
    }
}

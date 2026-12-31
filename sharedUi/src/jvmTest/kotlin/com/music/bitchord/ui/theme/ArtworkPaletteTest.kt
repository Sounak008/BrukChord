package com.music.bitchord.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Test

class ArtworkPaletteTest {
    @Test
    fun grayscaleDoesNotAcquireTheDefaultRedHue() {
        assertEquals(0f, adaptedArtworkSaturation(0f, minimum = 0.20f, maximum = 0.62f), 0f)
        assertEquals(0f, adaptedArtworkSaturation(0f, minimum = 0.55f, maximum = 1f), 0f)
    }

    @Test
    fun nearlyNeutralArtworkKeepsItsSubtleSaturation() {
        assertEquals(0.08f, adaptedArtworkSaturation(0.08f, minimum = 0.20f, maximum = 0.62f), 0f)
    }

    @Test
    fun genuinelyChromaticArtworkIsStillStrengthenedAndCapped() {
        assertEquals(0.55f, adaptedArtworkSaturation(0.25f, minimum = 0.55f, maximum = 1f), 0f)
        assertEquals(0.62f, adaptedArtworkSaturation(0.90f, minimum = 0.20f, maximum = 0.62f), 0f)
    }

    @Test
    fun averageTwoColorsComputesMidpointPerChannel() {
        val avg = averageTwoColors(0xFF0A1E32.toInt(), 0xFF926EB3.toInt())
        assertEquals((0x0A + 0x92) / 2, (avg.red * 255f).toInt())
        assertEquals((0x1E + 0x6E) / 2, (avg.green * 255f).toInt())
        assertEquals((0x32 + 0xB3) / 2, (avg.blue * 255f).toInt())
    }

    @Test
    fun averageTopTwoSwatchesSkipsNearDuplicateGradientSwatch() {
        val navy = 0xFF0A1E32.toInt()
        val slightlyLighterNavy = 0xFF0E2438.toInt()
        val lavender = 0xFF926EB3.toInt()
        val avg = averageTopTwoSwatches(listOf(navy, slightlyLighterNavy, lavender))
        val expected = averageTwoColors(navy, lavender)
        assertEquals(expected, avg)
    }

    @Test
    fun averageTopTwoSwatchesHandlesSingleColorAndMonochromeFallback() {
        val only = 0xFF336699.toInt()
        assertEquals(averageTwoColors(only, only), averageTopTwoSwatches(listOf(only)))

        val a = 0xFF101010.toInt()
        val b = 0xFF141414.toInt()
        assertEquals(averageTwoColors(a, b), averageTopTwoSwatches(listOf(a, b)))
    }

}

package com.music.bitchord

import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.karaoke.KaraokeDevice
import com.music.bitchord.playback.smart.AutomixModels
import com.music.bitchord.ui.screens.HomeRedesignSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRedesignDefaultsTest {

    @Test
    fun `speed dial and home redesign appearance toggles default to disabled`() {
        assertFalse(AppSettings.homeSpeedDial.value)
        assertFalse(AppSettings.showHomeChips.value)
        assertFalse(AppSettings.homeRedesignHeadings.value)
        assertFalse(AppSettings.customizeHomeEnabled.value)
        assertFalse(HomeRedesignSettings.showChips.value)
        assertFalse(HomeRedesignSettings.largeHeadings.value)
        assertFalse(HomeRedesignSettings.customizeLayout.value)
    }

    @Test
    fun `brukchord custom playback and artist circle defaults remain intact`() {
        assertTrue(AppSettings.autoReplaceVideoWithAudio.value)
        assertFalse(AppSettings.artistCirclesPersonallyListened.value)
    }

    @Test
    fun `karaoke defaults to lightweight mode with optional 4-stem disabled`() {
        assertFalse(AppSettings.karaokeFeature.value)
        assertFalse(AppSettings.karaokeFourStem.value)
        assertTrue(KaraokeDevice.mayRun)
        assertEquals(AutomixModels.VOCALS.fileName, "vocals_umxhq_int8.onnx")
        assertEquals(AutomixModels.STEMS.fileName, "stems_scnet_q8.onnx")
    }
}

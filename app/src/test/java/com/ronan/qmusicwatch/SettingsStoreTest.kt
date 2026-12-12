package com.ronan.qmusicwatch

import com.ronan.qmusicwatch.data.normalizeLyricAlignment
import com.ronan.qmusicwatch.data.normalizeUiSize
import com.ronan.qmusicwatch.data.SettingsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class SettingsStoreTest {
    @Test fun rotaryVolumeControlDefaultsToEnabledForExistingInstalls() {
        assertTrue(SettingsSnapshot().rotaryVolumeEnabled)
        assertFalse(SettingsSnapshot().rotaryReversed)
        assertFalse(SettingsSnapshot().rotaryVolumeKeysScroll)
    }

    @Test fun uiSizeDefaultsToCompactAndAcceptsOnlySupportedModes() {
        assertEquals("compact", normalizeUiSize(null))
        assertEquals("compact", normalizeUiSize("compact"))
        assertEquals("standard", normalizeUiSize("standard"))
        assertEquals("large", normalizeUiSize("large"))
        assertEquals("compact", normalizeUiSize("phone"))
    }

    @Test fun lyricAlignmentAcceptsOnlySupportedModes() {
        assertEquals("left", normalizeLyricAlignment(null))
        assertEquals("left", normalizeLyricAlignment("left"))
        assertEquals("center", normalizeLyricAlignment("center"))
        assertEquals("left", normalizeLyricAlignment("invalid"))
    }

    @Test fun lyricFeatherScalesWithTextButNeverExceedsThePhysicalLimit() {
        assertEquals(0f, lyricFeatherWidth(0f, 26f))
        assertEquals(10f, lyricFeatherWidth(100f, 26f))
        assertEquals(26f, lyricFeatherWidth(600f, 26f))
    }

    @Test fun lyricCandidateUsesTheLineClosestToViewportCenter() {
        val items = listOf(
            Triple(7, 20, 40),
            Triple(8, 80, 40),
            Triple(9, 140, 40),
        )

        assertEquals(8, lyricIndexClosestToCenter(0, 220, items))
        assertEquals(-1, lyricIndexClosestToCenter(0, 0, items))
    }

    @Test fun lyricScrollOffsetAccountsForPaddedViewportStart() {
        assertEquals(-210, lyricCenterScrollOffset(viewportStart = 0, viewportEnd = 480, itemSize = 60))
        assertEquals(-18, lyricCenterScrollOffset(viewportStart = -189, viewportEnd = 291, itemSize = 66))
        assertEquals(0, lyricCenterScrollOffset(viewportStart = -207, viewportEnd = 273, itemSize = 66))
        assertEquals(0, lyricCenterScrollOffset(viewportStart = 0, viewportEnd = 0, itemSize = 60))
    }

    @Test fun partialTranslationNeverLeavesAnEmptyLine() {
        assertEquals(true to false, lyricLayers(false, true, false))
        assertEquals(false to true, lyricLayers(false, true, true))
        assertEquals(true to true, lyricLayers(true, true, true))
    }

    @Test fun lyricTimeUsesOfficialTwoDigitMinuteFormat() {
        assertEquals("00:03", lyricTime(3_000))
        assertEquals("12:05", lyricTime(725_000))
        assertEquals("00:00", lyricTime(-1))
    }
}

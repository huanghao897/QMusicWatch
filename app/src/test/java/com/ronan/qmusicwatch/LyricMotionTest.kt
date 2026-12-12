package com.ronan.qmusicwatch

import com.ronan.qmusicwatch.ui.*
import org.junit.Assert.*
import org.junit.Test

class LyricMotionTest {
    @Test fun focusAndOpacityAreSymmetricAndContinuousAcrossLines() {
        for (mode in listOf("soft", "strong", "off")) {
            val motion = LyricMotion.resolve(mode, false)
            var previous = 1f
            for (y in 0..120) {
                val focus = motion.focus(y.toFloat(), 36f)
                assertEquals(focus, motion.focus(-y.toFloat(), 36f), .001f)
                val alpha = motion.opacity(focus, y.toFloat(), 240f)
                assertTrue(alpha in 0f..previous)
                assertTrue(previous - alpha < .04f)
                previous = alpha
            }
        }
    }

    @Test fun pausedSamplesCannotRunPastTheNextTickAndReducedModesNeverStartAFrameClock() {
        assertEquals(500L, projectedLyricTime(500L, -34L))
        assertEquals(700L, projectedLyricTime(500L, 900L))
        assertTrue(LyricMotion.resolve("soft", false).continuous)
        assertFalse(LyricMotion.resolve("strong", true).continuous)
        assertFalse(LyricMotion.resolve("off", false).continuous)
        assertEquals(0, LyricMotion.resolve("off", false).duration)
    }

    @Test fun roundDisplayKeepsEveryVisibleCornerWithinTheArc() {
        for (diameter in listOf(192f, 240f, 320f)) {
            for (distance in 0 until diameter.toInt() / 2) {
                val width = diameter - 32f
                val scale = lyricChordScale(distance.toFloat(), 44f, width, diameter)
                if (scale == 0f) continue
                val x = width * scale / 2
                val y = distance + 22 * scale
                assertTrue(x * x + y * y <= diameter * diameter / 4 + .01f)
            }
        }
    }
}

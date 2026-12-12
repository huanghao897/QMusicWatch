package com.ronan.qmusicwatch

import android.app.Application
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.ronan.qmusicwatch.lyrics.LyricLine
import com.ronan.qmusicwatch.ui.QMusicWatchTheme
import com.ronan.qmusicwatch.ui.WatchLyrics
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [24, 35], qualifiers = "w240dp-h240dp-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class WatchLyricsRobolectricTest {
    @get:Rule val compose = createComposeRule()
    private val sample = mutableLongStateOf(0)
    private val rotary = mutableIntStateOf(0)
    private val lock = mutableStateOf(false)
    private val lines = List(15) { LyricLine(it * 2_000L, "原文 $it", if (it % 3 == 1) "译文 $it" else null) }
    private var seek = -1L
    private var revealed = false

    private fun render(centered: Boolean = true, original: Boolean = true, offset: Long = 0L) {
        compose.setContent {
            QMusicWatchTheme("compact", false) {
                WatchLyrics(
                    lines, sample, false, rememberLazyListState(), rotary.intValue, lock.value,
                    onReveal = { revealed = true }, onSeek = { seek = it }, onRetry = {},
                    centered = centered, showOriginal = original, offset = offset,
                )
            }
        }
    }

    private fun assertCentered(index: Int) {
        val center = compose.onRoot().fetchSemanticsNode().boundsInRoot.center
        val row = compose.onNodeWithText("原文 $index").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(center.y, row.center.y, 2f)
        assertEquals(center.x, row.center.x, 2f)
        assertTrue("Hidden time labels must not reserve width", row.width >= center.x * 1.6f)
    }

    @Test fun firstBilingualAndLastLineReachTheVisualCenter() {
        render()
        listOf(0, 1, 2, 13, 14, 0).forEach { index ->
            compose.runOnIdle { sample.longValue = lines[index].timeMs }
            assertCentered(index)
        }
    }

    @Test @Config(qualifiers = "w192dp-h192dp-round-xhdpi")
    fun smallRoundWatchCentersMixedRowsAndRetainsTheLyricsWidth() {
        sample.longValue = 22_000
        render()
        assertCentered(11)
        compose.runOnIdle { sample.longValue = 26_000 }
        assertCentered(13)
    }

    @Test fun leftAlignedTapNeverSeeksButLongPressAppliesTimingOffset() {
        render(centered = false, offset = 500)
        compose.onNodeWithText("原文 1").performClick()
        assertTrue(revealed)
        assertEquals(-1L, seek)
        compose.onNodeWithText("原文 1").performTouchInput { longClick() }
        assertEquals(1_500L, seek)
        compose.runOnIdle { lock.value = true }
        compose.onNodeWithText("原文 1").assertHasNoClickAction()
    }

    @Test fun translationOnlyFallsBackPerLineWhenLyricsArePartiallyTranslated() {
        render(original = false)
        compose.onNodeWithText("原文 0").assertIsDisplayed()
        compose.onNodeWithText("译文 1").assertIsDisplayed()
        compose.onNodeWithText("原文 1").assertDoesNotExist()
    }

    @Test fun manualBrowseKeepsSingingLineSelectedAndCanGlideBackWithoutSeeking() {
        render()
        assertCentered(0)
        compose.runOnIdle { rotary.intValue++ }
        compose.onNodeWithText("原文 0").assertIsSelected()
        compose.onNode(hasScrollAction()).performScrollToIndex(10)
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("回到当前").performClick()
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithText("原文 0").assertDoesNotExist()
        compose.mainClock.autoAdvance = true
        assertCentered(0)
        assertEquals(-1L, seek)
    }

    @Test fun crownScrubReturnsToCurrentLineAfterThreeSecondsWithoutSeeking() {
        render()
        assertCentered(0)
        compose.onNode(hasScrollAction()).performScrollToIndex(4)
        compose.waitForIdle()
        compose.runOnIdle { rotary.intValue++ }
        compose.waitForIdle()
        compose.onNodeWithText("00:08").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { sample.longValue = 4_000 }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("00:08").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(2_600)
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("00:08").assertDoesNotExist()
        assertCentered(2)
        assertEquals(-1L, seek)
    }
}

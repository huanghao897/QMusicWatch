package com.ronan.qmusicwatch

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.ronan.qmusicwatch.model.Track
import com.ronan.qmusicwatch.ui.QMusicWatchTheme
import com.ronan.qmusicwatch.ui.WatchQueue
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
class WatchQueueRobolectricTest {
    @get:Rule val compose = createComposeRule()
    private val initial = List(32) { Track(it.toString(), "Song $it", listOf("Band $it")) }
    private val tracks = mutableStateOf(initial)
    private val changes = mutableListOf<Pair<Int, Int>>()
    private var play = -1
    private var removed = -1

    private fun show(filtering: Boolean = false) {
        val filter = mutableStateOf(filtering)
        compose.setContent {
            QMusicWatchTheme("compact", false) {
                WatchQueue(tracks.value, 1, filter.value, { filter.value = false }, {}, {},
                    { play = it }, { removed = it }) { source, from, to ->
                    assertEquals(tracks.value, source)
                    changes += from to to
                    tracks.value = movedQueue(source, from, to)
                }
            }
        }
    }

    private fun handle(index: Int): Offset =
        compose.onAllNodesWithContentDescription("拖动排序", useUnmergedTree = true)[index]
            .fetchSemanticsNode().boundsInRoot.center

    @Test fun browsingCanScrollWithoutMovingOrPlaying() {
        show()
        compose.onNodeWithContentDescription("拖动排序").assertDoesNotExist()
        compose.onRoot().performTouchInput { swipeUp() }
        assertEquals(initial, tracks.value)
        assertTrue(changes.isEmpty())
        assertEquals(-1, play)
    }

    @Test fun dragAcrossRowsThenReverseCommitsOnlyTheFinalPosition() {
        show()
        compose.onNodeWithText("排序").performClick()
        val first = handle(0)
        val second = handle(1)
        val third = handle(2)
        compose.onRoot().performTouchInput {
            down(first)
            moveTo(third, 64)
            moveTo(second, 64)
            up()
        }
        compose.waitForIdle()
        assertEquals(listOf(0 to 1), changes)
        assertEquals(movedQueue(initial, 0, 1), tracks.value)
        assertEquals(-1, play)
    }

    @Test fun cancellationDoesNotCommitAndANewDragStillWorks() {
        show()
        compose.onNodeWithText("排序").performClick()
        val first = handle(0)
        val third = handle(2)
        compose.onRoot().performTouchInput { down(first); moveTo(third, 64); cancel() }
        compose.waitForIdle()
        assertTrue(changes.isEmpty())
        compose.onRoot().performTouchInput { down(third); moveTo(first, 64); up() }
        compose.waitForIdle()
        assertEquals(listOf(2 to 0), changes)
        assertEquals(movedQueue(initial, 2, 0), tracks.value)
    }

    @Test @Config(qualifiers = "w240dp-h240dp-round-xhdpi")
    fun holdingNearEdgeScrollsBeyondOriginalViewport() {
        show()
        compose.onNodeWithText("排序").performClick()
        val first = handle(0)
        compose.mainClock.autoAdvance = false
        try {
            compose.onRoot().performTouchInput {
                down(first)
                moveTo(Offset(first.x, height * .84f), 64)
            }
            // Let the down/move and subsequent lazy layout complete before the next frame.
            repeat(30) {
                compose.mainClock.advanceTimeBy(40)
                compose.waitForIdle()
            }
            compose.onNodeWithText("第 ", substring = true).assertIsDisplayed()
            assertTrue(changes.isEmpty())
            compose.onRoot().performTouchInput { up() }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        assertEquals(1, changes.size)
        val (from, to) = changes.single()
        assertEquals(0, from)
        assertTrue("drag stopped at $to", to >= 5)
        assertEquals(movedQueue(initial, from, to), tracks.value)
    }

    @Test @Config(qualifiers = "w192dp-h192dp-round-xhdpi")
    fun preciseMoveUsesTheSelectedTrackInsteadOfStartingIt() {
        show()
        compose.onNodeWithText("排序").performClick()
        compose.onNodeWithText("Song 1").performClick()
        compose.onNodeWithText("上移").assertIsDisplayed().performClick()
        assertEquals(listOf(1 to 0), changes)
        assertEquals(-1, play)
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithContentDescription("拖动排序").assertDoesNotExist()
    }

    @Test fun searchResultsKeepOriginalIndicesAndNeverExposeReorder() {
        show(filtering = true)
        compose.onNode(hasSetTextAction()).performTextInput("Band 19")
        compose.onNodeWithText("Song 19").performClick()
        assertEquals(19, play)
        compose.onNodeWithText("排序").assertDoesNotExist()
        compose.onNodeWithContentDescription("歌曲操作").performClick()
        compose.onNodeWithText("上移").assertDoesNotExist()
        compose.onNodeWithText("移出队列").performClick()
        assertEquals(19, removed)
        assertTrue(changes.isEmpty())
    }
}

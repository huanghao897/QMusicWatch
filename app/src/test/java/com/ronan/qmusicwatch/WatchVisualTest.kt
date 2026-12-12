package com.ronan.qmusicwatch

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.ronan.qmusicwatch.lyrics.LyricLine
import com.ronan.qmusicwatch.model.Track
import com.ronan.qmusicwatch.ui.*
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w240dp-h240dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WatchVisualTest {
    @get:Rule val compose = createComposeRule()

    @Test fun square() = render("square")

    @Test @Config(qualifiers = "w240dp-h240dp-round-xhdpi")
    fun round() = render("round")

    @Test @Config(qualifiers = "w192dp-h192dp-round-xhdpi")
    fun small() = render("small")

    // Optional: capture the real draw path at 32ms increments while only supplying
    // player samples every 192ms. The normal run just checks a complete line change.
    @Test @Config(qualifiers = "w240dp-h240dp-round-xhdpi")
    fun playbackAdvancesAndSettles() {
        val lines = listOf(
            "星光落在海面", "月亮也有它的停顿", "听潮声慢慢靠近",
            "把晚风写进歌里", "留一盏灯给远去的船", "我们的明天还很长", "沿着海岸等天亮",
            "再听一遍风的回声", "晚安  明天见",
        ).mapIndexed { i, s -> LyricLine(i * 2_100L, s) }
        val position = mutableLongStateOf(4_300L)
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            QMusicWatchTheme("compact", false) {
                WatchLyrics(lines, position, true, rememberLazyListState(), 0, false, {}, {}, {}, centered = true)
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        val frames = System.getenv("QMUSIC_LYRIC_PREVIEW") == "1"
        val frameCount = if (frames) 207 else 87
        val output = File("build/reports/watch-previews/motion")
        if (frames) output.mkdirs()
        repeat(frameCount) { i ->
            if (i % 6 == 0) compose.runOnIdle { position.longValue = 4_500L + i * 32L }
            compose.mainClock.advanceTimeBy(32)
            compose.waitForIdle()
            if (frames) {
                val frame = compose.runOnIdle {
                    Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                        view.draw(Canvas(it))
                    }
                }
                output.resolve("$i.png").outputStream().use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
                frame.recycle()
            }
        }
        compose.mainClock.autoAdvance = true
        val row = compose.onNodeWithText(lines[if (frames) 5 else 3].text).fetchSemanticsNode()
        assertTrue(kotlin.math.abs(row.boundsInRoot.center.y - view.height * .5f) < 2f)
    }

    private fun render(shape: String) {
        val lines = listOf(
            "别急着去追问",
            "月亮也有它的停顿",
            "听潮声慢慢靠近",
            "把晚风写进歌里",
            "留一盏灯给远去的船",
            "我们的明天还很长",
            "沿着海岸等天亮",
        ).mapIndexed { i, s -> LyricLine(i * 4000L, s) }
        val scene = mutableIntStateOf(0)
        val position = mutableLongStateOf(14_180L)
        val duration = mutableLongStateOf(208_000L)
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            QMusicWatchTheme("compact", false) {
                BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
                    val round = LocalWatchDimensions.current.isRound
                    val inset = if (round) maxWidth * .15f else 3.dp
                    when (scene.intValue) {
                        0, 1, 2 -> {
                            val translated = lines.toMutableList().apply {
                                this[3] = LyricLine(12000L, "Write the evening breeze", "把晚风写进歌里")
                            }
                            WatchLyrics(
                                if (scene.intValue == 2) translated else lines,
                                position, false, rememberLazyListState(), 0, false, {}, {}, {},
                                centered = scene.intValue > 0,
                            )
                        }
                        4 -> {
                            val d = LocalWatchDimensions.current
                            CompositionLocalProvider(LocalCurrentTrackId provides "first") {
                                WatchLazyColumn(
                                    Modifier.fillMaxSize().padding(horizontal = d.screenPadding).padding(top = d.topSafeInset),
                                    contentPadding = PaddingValues(top = 4.dp, bottom = 14.dp),
                                    verticalArrangement = Arrangement.spacedBy(d.itemSpacing),
                                ) {
                                    item { WatchHomeHeader {} }
                                    item { WatchSectionHeader("每日推荐", action = "换一换") }
                                    item { WatchTrackTile(Track("first", "晚风来信", listOf("海岸线计划")), null, true, {}, {}) }
                                    item { WatchTrackTile(Track("second", "晴日航线", listOf("白昼车站")), null, false, {}, {}) }
                                }
                            }
                        }
                        else -> {
                            WatchPlayerFace(
                                "晚风来信", "海岸线计划", lines, 0, position, duration,
                                true, false, false, {}, {}, {},
                            ) { PlayerQuickActions(true, {}, {}, {}, {}) }
                            WatchIconButton(Icons.AutoMirrored.Filled.ArrowBack, "返回",
                                Modifier.align(Alignment.TopStart).padding(start = inset, top = inset).size(30.dp),
                                containerColor = Color.Transparent, onClick = {})
                            WatchPageIndicator(rememberPagerState { 2 }, Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp))
                        }
                    }
                }
            }
        }
        listOf("left", "center", "translation", "player", "home").forEachIndexed { i, name ->
            compose.runOnIdle { scene.intValue = i }
            compose.waitForIdle()
            val bitmap = compose.runOnIdle {
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                    view.draw(Canvas(it))
                }
            }
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            assertTrue("No legible foreground on $shape/$name", pixels.count { android.graphics.Color.green(it) > 150 } > 100)
            val path = File("build/reports/watch-previews/$shape-$name.png")
            path.parentFile?.mkdirs()
            path.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
    }
}

package com.ronan.qmusicwatch

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import com.ronan.qmusicwatch.model.Track
import com.ronan.qmusicwatch.playback.DeviceVolumeState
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
class WatchStudioVisualTest {
    @get:Rule val compose = createComposeRule()

    @Test fun square() = render("square")

    @Test @Config(qualifiers = "w240dp-h240dp-round-xhdpi")
    fun round() = render("round")

    @Test @Config(qualifiers = "w192dp-h192dp-round-xhdpi")
    fun small() = render("small")

    private fun render(shape: String) {
        val names = listOf("云层之上", "晚风来信", "同一片海", "飞行日记", "黄昏渡口", "留在秋天")
        val tracks = names.mapIndexed { i, title -> Track("id$i", title, listOf(if (i % 2 == 0) "白昼车站" else "海岸线计划")) }
        val scene = mutableStateOf("queue")
        lateinit var view: View
        var round = false
        compose.setContent {
            view = LocalView.current
            QMusicWatchTheme("compact", false) {
                val d = LocalWatchDimensions.current
                round = d.isRound
                Box(Modifier.fillMaxSize().background(Color.Black).watchBackdrop(true)) {
                    when (scene.value) {
                        "queue", "sort" -> WatchQueue(tracks, 1, false, {}, {}, {}, {}, {}, { _, _, _ -> })
                        "volume" -> WatchVolumeContent(DeviceVolumeState(7, 12), { true }, {})
                        else -> WatchLazyColumn(
                            Modifier.fillMaxSize().padding(horizontal = d.screenPadding).padding(top = d.topSafeInset),
                            contentPadding = PaddingValues(bottom = 40.dp),
                            verticalArrangement = Arrangement.spacedBy(d.itemSpacing),
                        ) {
                            when (scene.value) {
                                "collection" -> {
                                    item { WatchCollectionHeader("夜航精选", 96, null, true, {}, {}, {}) }
                                    items(4) { WatchTrackTile(tracks[it], null, it == 1, {}, {}) }
                                }
                                "settings" -> {
                                    item { WatchPageTitle("播放设置", {}) }
                                    item { WatchPreference("默认音质", "SQ · 无损品质", Icons.Default.GraphicEq) {} }
                                    item { WatchPreference("表冠音量", null, Icons.Default.Tune, checked = true) {} }
                                    item { WatchPreference("耳机提醒", null, Icons.Default.Headphones, checked = false) {} }
                                    item { WatchPreference("定时关闭", null, Icons.Default.Timer) {} }
                                }
                                else -> {
                                    item { WatchHomeHeader {} }
                                    item { WatchSectionHeader("每日推荐", action = "换一换") }
                                    items(4) { WatchTrackTile(tracks[it], null, it == 1, {}, {}) }
                                }
                            }
                        }
                    }
                }
            }
        }
        for (name in listOf("queue", "sort", "collection", "volume", "settings", "home")) {
            compose.runOnIdle { scene.value = name }
            when (name) {
                "sort" -> {
                    compose.onNodeWithText("排序").performClick()
                    compose.onNodeWithText("完成").assertIsDisplayed()
                }
                "collection" -> {
                    compose.onNodeWithText("播放全部").assertIsDisplayed()
                    compose.onNodeWithContentDescription("全部缓存").assertIsDisplayed()
                }
                "home" -> compose.onNodeWithContentDescription("搜索音乐").assertIsDisplayed()
            }
            compose.waitForIdle()
            val bitmap = compose.runOnIdle {
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                    val canvas = Canvas(it)
                    if (round) canvas.clipPath(Path().apply {
                        addCircle(view.width / 2f, view.height / 2f, minOf(view.width, view.height) / 2f, Path.Direction.CW)
                    })
                    view.draw(canvas)
                }
            }
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            assertTrue("Missing foreground on $shape/$name", pixels.count { android.graphics.Color.green(it) > 150 } > 100)
            val path = File("build/reports/watch-previews/studio-$shape-$name.png")
            path.parentFile?.mkdirs()
            path.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
        }
    }
}

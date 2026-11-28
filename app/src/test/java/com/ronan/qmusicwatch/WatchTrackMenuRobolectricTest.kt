package com.ronan.qmusicwatch

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.ViewModelStore
import com.ronan.qmusicwatch.model.MusicCollection
import com.ronan.qmusicwatch.model.Track
import com.ronan.qmusicwatch.network.ControlPlaneClient
import com.ronan.qmusicwatch.ui.QMusicWatchTheme
import com.ronan.qmusicwatch.update.UpdateManager
import java.io.IOException
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = QMusicApplication::class, sdk = [24, 35], qualifiers = "w240dp-h240dp-round-xhdpi",
    shadows = [SettingsTestServiceBinding::class])
@LooperMode(LooperMode.Mode.PAUSED)
class WatchTrackMenuRobolectricTest {
    @get:Rule val compose = createComposeRule()

    @Test fun realSongMoreButtonOpensAFullScreenMenuAndTheLastActionWorks() {
        val app = RuntimeEnvironment.getApplication() as QMusicApplication
        val offline = OkHttpClient.Builder().addInterceptor { throw IOException("offline fixture") }.build()
        app.api.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(app.api, offline)
        app.controlPlane = ControlPlaneClient(http = offline)
        app.updates = UpdateManager(app, app.controlPlane)
        val vm = AppViewModel(app)
        val store = ViewModelStore().apply { put("track-menu", vm) }
        try {
            compose.setContent {
                QMusicWatchTheme("large", true) {
                    TrackRow(Track("test-track", "测试歌曲"), vm,
                        playlists = listOf(MusicCollection("123", "测试歌单", owned = true)))
                }
            }
            val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
            compose.onNodeWithContentDescription("更多").performClick()
            val dialog = compose.onNode(isDialog()).fetchSemanticsNode().boundsInRoot
            assertEquals(screen.width, dialog.width, 1f)
            assertEquals(screen.height, dialog.height, 1f)
            compose.onNode(hasScrollAction()).performScrollToNode(hasText("加入我的歌单"))
            compose.onNodeWithText("加入我的歌单").assertIsDisplayed().performClick()
            compose.onNodeWithText("测试歌单").assertIsDisplayed()
        } finally {
            store.clear()
            app.playback.release()
            app.db.close()
        }
    }
}

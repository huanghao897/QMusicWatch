package com.ronan.qmusicwatch

import com.ronan.qmusicwatch.model.Track
import com.ronan.qmusicwatch.model.PlaybackSnapshot
import com.ronan.qmusicwatch.model.belongsToAccount
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import android.view.KeyEvent
import com.ronan.qmusicwatch.playback.mediaButtonSkipDelta
import com.ronan.qmusicwatch.download.canResumePartialDownload
import com.ronan.qmusicwatch.model.QUALITY_LEGACY_UNKNOWN
import com.ronan.qmusicwatch.model.qualityShortLabel
import com.ronan.qmusicwatch.ui.queueEdgeVelocity
import com.ronan.qmusicwatch.ui.queueTargetIndex
import com.ronan.qmusicwatch.ui.stableQueueEntries

class QueueTest {
    @Test fun partialDownloadCannotMixDifferentQualityFiles() {
        assertEquals(true, canResumePartialDownload("320", "hq"))
        assertEquals(false, canResumePartialDownload("hq", "sq"))
        assertEquals(false, canResumePartialDownload(null, "standard"))
        assertEquals(false, canResumePartialDownload(QUALITY_LEGACY_UNKNOWN, "standard"))
        assertEquals("旧缓存", qualityShortLabel(QUALITY_LEGACY_UNKNOWN))
    }

    @Test fun headsetNextAndPreviousKeysMapToQueueDirections() {
        assertEquals(1, mediaButtonSkipDelta(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(-1, mediaButtonSkipDelta(KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        assertEquals(null, mediaButtonSkipDelta(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
    }
    @Test fun autoScrollAcceleratesOnlyAtTheEdges() {
        assertEquals(-6f, queueEdgeVelocity(-1f, 480, 72f))
        assertEquals(0f, queueEdgeVelocity(240f, 480, 72f))
        assertEquals(6f, queueEdgeVelocity(480f, 480, 72f))
        assertEquals(1.5f, queueEdgeVelocity(444f, 480, 72f))
    }

    @Test fun crossingRowsAndReversingAlwaysUsesTheStartingOrder() {
        val start = listOf("a", "b", "c", "d", "e")
        assertEquals(listOf("b", "c", "d", "a", "e"), movedQueue(start, 0, 3))
        assertEquals(listOf("b", "a", "c", "d", "e"), movedQueue(start, 0, 1))
        assertEquals(start, movedQueue(start, 0, 0))
        assertEquals(listOf("e", "a", "b", "c", "d"), movedQueue(start, 4, 0))
    }

    @Test fun queueUiKeysStayUniqueWhenTheSameTrackAppearsTwice() {
        val entries = stableQueueEntries(listOf(Track("a", "A"), Track("a", "A again"), Track("b", "B")))
        assertEquals(listOf("a#0", "a#1", "b#0"), entries.map { it.stableKey })
        assertEquals(
            listOf("a#1", "b#0", "a#0"),
            movedQueue(entries, 0, 2).map { it.stableKey },
        )
    }

    @Test fun selectedImportAddsOnlyCheckedTracksWithoutDuplicates() {
        val a = Track("a", "A"); val b = Track("b", "B"); val c = Track("c", "C")
        assertEquals(listOf("a", "c"), mergeSelectedQueue(listOf(a), listOf(a, b, c), setOf("a", "c")).map(Track::id))
    }

    @Test fun onlyOwnedPlaylistsWithWritableDirectoryCanReceiveTracks() {
        val owned = com.ronan.qmusicwatch.model.MusicCollection("a", "我的", directoryId = "100", owned = true)
        val collected = com.ronan.qmusicwatch.model.MusicCollection("b", "收藏", directoryId = "200", owned = false)
        val missingDirectory = com.ronan.qmusicwatch.model.MusicCollection("c", "无目录", owned = true)
        assertEquals(listOf("a"), writablePlaylists(listOf(owned, collected, missingDirectory)).map { it.id })
    }
    @Test fun insertsNextWithoutDuplicatingTrack() {
        val a = Track("a", "A")
        val b = Track("b", "B")
        val c = Track("c", "C")
        assertEquals(listOf("a", "c", "b"), insertNext(listOf(a, b, c), "a", c).map { it.id })
        assertEquals(listOf("c"), insertNext(emptyList(), null, c).map { it.id })
    }

    @Test fun resolvesPlaybackModes() {
        assertEquals(1, nextQueueIndex(3, 0, 1, "sequential", false))
        assertEquals(-1, nextQueueIndex(3, 2, 1, "sequential", true))
        assertEquals(0, nextQueueIndex(3, 2, 1, "loop_all", true))
        assertEquals(2, nextQueueIndex(3, 2, 1, "repeat_one", true))
        assertEquals(0, nextQueueIndex(3, 2, 1, "shuffle", true))
    }

    @Test fun shuffledQueueIsAStableRoundAndSurvivesRestoreAndGoingBack() {
        val songs = (0..18).map { Track("s$it", "Song $it") }
        val random = kotlin.random.Random(17)
        val first = QueueOrder(songs).inMode("shuffle", "s7", random)
        assertEquals("s7", first.tracks.first().id)
        assertEquals(songs.toSet(), first.tracks.toSet())
        assertEquals(first, first.inMode("shuffle", "s5", random))
        val saved = PlaybackSnapshot(queue = first.tracks, shuffle = first.shuffle)
        val restored = Json.decodeFromString<PlaybackSnapshot>(Json.encodeToString(saved))
        var order = QueueOrder(restored.queue, restored.shuffle)
        repeat(4) {
            val previous = order
            for (i in 0..songs.lastIndex) {
                assertEquals(i, order.step(order.tracks[(i + 1) % songs.size].id, -1, "shuffle", false, random)
                    ?.index ?: -1)
                val next = order.step(order.tracks[i].id, 1, "shuffle", true, random)!!
                if (i < songs.lastIndex) {
                    assertEquals(i + 1, next.index)
                    assertEquals(order, next.order)
                } else order = next.order
            }
            assertEquals(songs.toSet(), order.tracks.toSet())
            assertEquals(songs.size, order.tracks.size)
            assertEquals(false, previous.tracks.last() == order.tracks.first())
            val back = order.step(order.tracks.first().id, -1, "shuffle", false, random)!!
            assertEquals(previous.tracks, back.order.tracks)
            assertEquals(order.tracks, back.order.step(previous.tracks.last().id, 1, "shuffle", false, random)!!.order.tracks)
        }
        assertEquals(songs, order.inMode("sequential", "s4").tracks)
    }

    @Test fun dropTargetUsesMeasuredCentersAndIgnoresBoundaryJitter() {
        assertEquals(2, queueTargetIndex(61f, 2, 30f, 3, 90f, 5f))
        assertEquals(3, queueTargetIndex(66f, 2, 30f, 3, 90f, 5f))
        assertEquals(6, queueTargetIndex(283f, 2, 30f, 6, 270f, 5f))
        assertEquals(2, queueTargetIndex(29f, 6, 270f, 2, 30f, 5f))
    }

    @Test fun profileCacheRefreshesOnlyWhenMissingWrongAccountOrExpired() {
        val now = 2_000_000_000_000L
        val fresh = com.ronan.qmusicwatch.model.CachedUserProfile("1", com.ronan.qmusicwatch.model.UserProfile(displayName = "Ronan", isVip = true, vipExpireAt = now / 1000 + 86_400), now - 100L * 24 * 60 * 60 * 1000)
        assertEquals(false, profileCacheNeedsRefresh(fresh, "1", now))
        assertEquals(true, profileCacheNeedsRefresh(fresh, "2", now))
        assertEquals(false, profileCacheNeedsRefresh(fresh.copy(profile = fresh.profile.copy(isVip = null)), "1", now))
        assertEquals(true, profileCacheNeedsRefresh(fresh.copy(profile = fresh.profile.copy(vipExpireAt = now / 1000)), "1", now))
        assertEquals(false, profileCacheNeedsRefresh(fresh.copy(profile = fresh.profile.copy(isVip = false, vipExpireAt = now / 1000)), "1", now))
    }

    @Test fun dailyRecommendationWrapsWithoutGrowingPastCount() {
        assertEquals(listOf(4, 5, 1), dailyBatch(listOf(1, 2, 3, 4, 5), 3, 3))
        assertEquals(listOf(1, 2), dailyBatch(listOf(1, 2), 0, 10))
    }

    @Test fun downloadProgressShowsKnownTotalAndSafeFallback() {
        assertEquals("1.0 / 4.0 MB · 25%", downloadProgressSummary(1L * 1024 * 1024, 4L * 1024 * 1024))
        assertEquals("2.0 MB", downloadProgressSummary(2L * 1024 * 1024, -1))
        assertEquals("4.0 / 4.0 MB · 100%", downloadProgressSummary(9L * 1024 * 1024, 4L * 1024 * 1024))
    }

    @Test fun qualityDowngradeUsesOfficialTierNames() {
        assertEquals("SQ · 无损品质不可用，已自动使用HQ · 高品质", qualityFallbackMessage("sq", "hq"))
        assertEquals(null, qualityFallbackMessage("standard", "128"))
        assertEquals(null, qualityFallbackMessage("hq", "320"))
    }

    @Test fun playbackSnapshotKeepsQueueDirectionAndReadsOldSnapshots() {
        val json = Json { ignoreUnknownKeys = true }
        val snapshot = PlaybackSnapshot(Track("a", "A"), listOf(Track("a", "A")), 12_345, queueReversed = true)
        assertEquals(true, json.decodeFromString<PlaybackSnapshot>(json.encodeToString(snapshot)).queueReversed)
        assertEquals(false, json.decodeFromString<PlaybackSnapshot>("""{"positionMs":99}""").queueReversed)
    }

    @Test fun playbackSnapshotOnlyBelongsToItsAccount() {
        val snapshot = PlaybackSnapshot(track = Track("a", "A"), ownerAccountId = "account-a")
        assertEquals(true, snapshot.belongsToAccount("account-a"))
        assertEquals(false, snapshot.belongsToAccount("account-b"))
        assertEquals(false, PlaybackSnapshot(track = Track("a", "A")).belongsToAccount("account-a"))
    }
}

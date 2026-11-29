package com.ronan.qmusicwatch

import com.ronan.qmusicwatch.data.mergeRecent
import com.ronan.qmusicwatch.model.Track
import org.junit.Assert.assertEquals
import org.junit.Test

class RecentMergerTest {
    @Test fun newestWinsAndUntimedCloudAppends() {
        val merged = mergeRecent(listOf(Track("a", "A", playedAt = 1_760_000_020_123L)),
            listOf(Track("a", "old", playedAt = 1_760_000_010L), Track("b", "B")))
        assertEquals(listOf("a", "b"), merged.map { it.id })
        assertEquals("A", merged.first().title)
    }

    @Test fun normalizesComparableTimesAndLeavesUntimedCloudInServerOrder() {
        val now = 1_760_001_000_000L
        val local = listOf(Track("shared", "Local", playedAt = 1_760_000_000_123L), Track("local", "Local", playedAt = 1_760_000_000_124L))
        val cloud = listOf(
            Track("unknown1", "First", playedAt = 12),
            Track("shared", "Newer", playedAt = 1_760_000_005L),
            Track("unknown2", "Second", playedAt = Long.MAX_VALUE),
            Track("local", "Untimed duplicate"),
        )
        val merged = mergeRecent(local, cloud, now)
        assertEquals(listOf("shared", "local", "unknown1", "unknown2"), merged.map(Track::id))
        assertEquals("Newer", merged.first().title)
        assertEquals(listOf(1_760_000_005_000L, 1_760_000_000_124L, null, null), merged.map(Track::playedAt))
    }
}


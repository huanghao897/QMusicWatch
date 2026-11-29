package com.ronan.qmusicwatch.data

import com.ronan.qmusicwatch.model.Track
import com.ronan.qmusicwatch.model.normalizeEpochSeconds

internal fun recentTimestampMillis(value: Long?, nowMillis: Long): Long? {
    val seconds = normalizeEpochSeconds(value) ?: return null
    // QQ Music launched after 2000; small counters and future times aren't comparable history.
    if (seconds !in 946_684_800L..(nowMillis / 1_000L + 300L)) return null
    return value?.takeIf { it in 946_684_800_000L..(nowMillis + 300_000L) } ?: seconds * 1_000L
}

fun mergeRecent(local: List<Track>, cloud: List<Track>, nowMillis: Long = System.currentTimeMillis()): List<Track> {
    val combined = (local + cloud).map { it.copy(playedAt = recentTimestampMillis(it.playedAt, nowMillis)) }
    val timed = combined.filter { it.playedAt != null }.sortedByDescending(Track::playedAt)
    return (timed + combined.filter { it.playedAt == null }).distinctBy(Track::id)
}


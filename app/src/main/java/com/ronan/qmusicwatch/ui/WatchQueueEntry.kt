package com.ronan.qmusicwatch.ui

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.Immutable
import kotlin.math.abs
import com.ronan.qmusicwatch.model.Track

@Immutable
data class WatchQueueEntry(
    val stableKey: String,
    val track: Track,
)

internal fun stableQueueEntries(tracks: List<Track>): List<WatchQueueEntry> {
    val occurrences = mutableMapOf<String, Int>()
    return tracks.map { track ->
        val occurrence = occurrences.getOrDefault(track.id, 0)
        occurrences[track.id] = occurrence + 1
        WatchQueueEntry("${track.id}#$occurrence", track)
    }
}

/** Lazy offsets start after contentPadding; touch coordinates start at the screen edge. */
internal fun LazyListLayoutInfo.queueTarget(center: Float, previous: Int, tolerance: Float): Int {
    val point = center + viewportStartOffset
    val closest = visibleItemsInfo.minByOrNull { abs(it.offset + it.size * .5f - point) }
        ?: return previous
    val old = visibleItemsInfo.firstOrNull { it.index == previous } ?: return closest.index
    return queueTargetIndex(
        point, previous, old.offset + old.size * .5f,
        closest.index, closest.offset + closest.size * .5f, tolerance,
    )
}

internal fun queueTargetIndex(
    point: Float, previous: Int, oldCenter: Float, nearest: Int, newCenter: Float, tolerance: Float,
): Int = if (abs(newCenter - point) + tolerance < abs(oldCenter - point)) nearest else previous

/** Signed speed in rows per second, ramped up towards the edge. */
internal fun queueEdgeVelocity(y: Float, height: Int, band: Float): Float {
    if (height <= 0 || band <= 0f) return 0f
    val extent = minOf(band, height / 3f)
    val depth = (1f - minOf(y, height - y) / extent).coerceIn(0f, 1f)
    return depth * depth * if (y < height * .5f) -6f else 6f
}

package com.ronan.qmusicwatch.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import com.ronan.qmusicwatch.movedQueue
import kotlinx.coroutines.isActive

@Stable
internal class QueueDrag(val from: Int, private val grabOffset: Float, val height: Int) {
    var finger by mutableFloatStateOf(0f)
    var destination by mutableIntStateOf(from)
    val center get() = finger - grabOffset
}

/** Keep the pointer owner outside lazy items so recycling the source row cannot end a drag. */
@Stable
internal class QueueReorder(
    private val source: List<WatchQueueEntry>,
    private val list: LazyListState,
    private val tolerance: Float,
    private val edgeInset: Int,
    private val onCross: () -> Unit,
) {
    var preview by mutableStateOf(source)
        private set
    var drag by mutableStateOf<QueueDrag?>(null)
        private set

    fun start(y: Float): Boolean {
        val layout = list.layoutInfo
        val point = y + layout.viewportStartOffset
        val item = layout.visibleItemsInfo.firstOrNull {
            point >= it.offset && point < it.offset + it.size
        } ?: return false
        if (source.getOrNull(item.index)?.stableKey != item.key) return false
        drag = QueueDrag(item.index, point - item.offset - item.size / 2f, item.size).also { it.finger = y }
        return true
    }

    val usableHeight: Int get() = list.layoutInfo.viewportSize.height - edgeInset

    // The gap, position label and floating row must always refer to the same point.
    fun floatingCenter(active: QueueDrag): Float {
        val half = active.height / 2f
        return active.center.coerceIn(half, maxOf(half, usableHeight - half))
    }

    fun update(y: Float) {
        val active = drag ?: return
        active.finger = y
        val next = list.layoutInfo.queueTarget(floatingCenter(active), active.destination, tolerance)
        if (next == active.destination || next !in source.indices) return
        // LazyColumn normally pins the first item's key after an insertion.
        // During a reorder the viewport must stay still, even when that key moves.
        if (minOf(next, active.destination) <= list.firstVisibleItemIndex) {
            list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        }
        active.destination = next
        preview = movedQueue(source, active.from, next)
        onCross()
    }

    fun finish(commit: Boolean, onMove: (Int, Int) -> Unit) {
        val active = drag ?: return
        drag = null
        if (!commit || active.from == active.destination) {
            if (minOf(active.from, active.destination) <= list.firstVisibleItemIndex && active.destination != active.from) {
                list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
            }
            preview = source
        } else {
            onMove(active.from, active.destination)
        }
    }
}

/** This strip only exists in the explicit sorting mode. The rest of the list scrolls normally. */
internal fun Modifier.queueGrip(
    reorder: QueueReorder,
    onLift: () -> Unit,
    onMove: (Int, Int) -> Unit,
) = pointerInput(reorder) {
    awaitEachGesture {
        val down = awaitFirstDown()
        val first = awaitVerticalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
            ?: return@awaitEachGesture
        if (!reorder.start(down.position.y)) return@awaitEachGesture
        var released = false
        try {
            onLift()
            reorder.update(first.position.y)
            released = verticalDrag(first.id) { change ->
                change.consume()
                reorder.update(change.position.y)
            }
        } finally {
            reorder.finish(released, onMove)
        }
    }
}

@Composable
internal fun QueueEdgeScroll(list: LazyListState, reorder: QueueReorder) {
    val active = reorder.drag ?: return
    LaunchedEffect(active) {
        var last = withFrameMillis { it }
        while (isActive && reorder.drag === active) {
            val now = withFrameMillis { it }
            val speed = queueEdgeVelocity(active.finger, reorder.usableHeight, active.height * .85f)
            val dt = (now - last).coerceIn(0L, 40L) / 1_000f
            last = now
            if (speed != 0f && list.scrollBy(speed * active.height * dt) != 0f) {
                reorder.update(active.finger)
            }
        }
    }
}

package com.ronan.qmusicwatch.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ronan.qmusicwatch.WatchActionRow
import com.ronan.qmusicwatch.model.Track
import kotlin.math.roundToInt

private val GripWidth = 42.dp

@Composable
internal fun WatchQueue(
    tracks: List<Track>,
    currentIndex: Int,
    filtering: Boolean,
    onCloseFilter: () -> Unit,
    onMenu: () -> Unit,
    onBack: () -> Unit,
    onPlay: (Int) -> Unit,
    onRemove: (Int) -> Unit,
    onMove: (List<Track>, Int, Int) -> Unit,
) {
    val d = LocalWatchDimensions.current
    val screen = LocalWatchScreenBounds.current
    val haptics = LocalHapticFeedback.current
    val original = remember(tracks) { stableQueueEntries(tracks) }
    var editing by remember { mutableStateOf(false) }
    var selected by remember(tracks) { mutableIntStateOf(-1) }
    var query by remember(filtering) { mutableStateOf("") }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (currentIndex - 1).coerceAtLeast(0))
    val sensitivity = with(LocalDensity.current) { 4.dp.toPx() }
    // On the right-hand grip the round display ends before the bottom of the window.
    val edgeInset = with(LocalDensity.current) { if (d.isRound) (screen.height * .16f).roundToPx() else 0 }
    val reorder = remember(original, list, sensitivity, editing, edgeInset) {
        QueueReorder(original, list, sensitivity, edgeInset) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }
    val drag = reorder.drag
    val filtered = remember(original, query) {
        if (query.isBlank()) null else original.indices.filter { index ->
            val track = original[index].track
            track.title.contains(query, true) || track.artists.any { it.contains(query, true) }
        }
    }
    val rows = reorder.preview
    val currentKey = original.getOrNull(currentIndex)?.stableKey
    val focus = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    fun back() {
        when {
            filtering -> onCloseFilter()
            editing -> editing = false
            else -> onBack()
        }
    }
    BackHandler(editing || filtering) { back() }
    LaunchedEffect(filtering, query) {
        if (filtering) {
            if (query.isEmpty()) requester.requestFocus()
            list.scrollToItem(0)
        }
    }

    // A single lightweight toolbar replaces a permanently visible second search row.
    val rowHeight = maxOf(42.dp, d.trackRowHeight - 3.dp)
    val smallRound = d.isRound && screen.width < 220.dp
    val side = if (d.isRound) screen.width * .09f else d.screenPadding
    val bottom = if (d.isRound) screen.height * .18f else 6.dp
    val head = if (d.isRound) screen.height * .11f else 3.dp
    Column(Modifier.fillMaxSize().padding(top = head)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = if (d.isRound) screen.width * .105f else 4.dp)
                .height(40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WatchIconButton(Icons.AutoMirrored.Filled.ArrowBack, "返回",
                containerColor = Color.Transparent, buttonSize = 36.dp, onClick = ::back)
            if (filtering) {
                WatchSearchField(query, { query = it }, "筛选歌曲",
                    Modifier.weight(1f).focusRequester(requester), heightOverride = 34.dp,
                    onSearch = { focus.clearFocus() })
            } else {
                Text(
                    when {
                        drag != null -> "第 ${drag.destination + 1} 首"
                        editing -> "调整顺序"
                        smallRound -> "队列"
                        else -> "队列 · ${tracks.size}"
                    },
                    Modifier.weight(1f), color = WatchTextPrimary, fontWeight = FontWeight.SemiBold,
                    fontSize = if (smallRound) 14.sp else 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (tracks.size > 1 || editing) {
                    Box(
                        Modifier.width(40.dp).fillMaxHeight().clip(RoundedCornerShape(13.dp))
                            .clickable { editing = !editing },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(if (editing) "完成" else "排序", color = WatchAccent,
                            fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1)
                    }
                }
                if (!editing) WatchIconButton(
                    Icons.Default.MoreHoriz, "播放列表操作",
                    containerColor = Color.Transparent, buttonSize = 36.dp, onClick = onMenu,
                )
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = side).clipToBounds()) {
            QueueEdgeScroll(list, reorder)
            WatchLazyColumn(
                Modifier.fillMaxSize(), state = list, rotaryEnabled = drag == null,
                contentPadding = PaddingValues(top = 3.dp, bottom = bottom),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(
                    count = filtered?.size ?: rows.size,
                    key = { slot -> rows[filtered?.get(slot) ?: slot].stableKey },
                ) { slot ->
                    val index = filtered?.get(slot) ?: slot
                    val entry = rows[index]
                    if (drag != null && index == drag.destination) {
                        Box(Modifier.fillMaxWidth().height(rowHeight)
                            .clip(RoundedCornerShape(14.dp)).background(WatchAccent.copy(alpha = .075f)))
                    } else {
                        QueueRow(
                            entry.track, index, entry.stableKey == currentKey, editing, false,
                            Modifier.animateItem(fadeInSpec = null, placementSpec = tween(145), fadeOutSpec = tween(120))
                                .height(rowHeight),
                            onClick = { if (editing) selected = index else onPlay(index) },
                            onMore = { selected = index },
                        )
                    }
                }
            }
            if (rows.isEmpty() || filtered?.isEmpty() == true) {
                Text(if (rows.isEmpty()) "播放列表为空" else "没有匹配的歌曲",
                    Modifier.align(Alignment.Center), color = WatchTextSecondary, fontSize = 13.sp)
            }
            if (editing) {
                Box(Modifier.align(Alignment.CenterEnd).width(GripWidth).fillMaxHeight().queueGrip(
                    reorder,
                    onLift = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                    onMove = { from, to -> onMove(tracks, from, to) },
                ))
            }
            if (drag != null) {
                QueueRow(
                    original[drag.from].track, drag.destination, drag.from == currentIndex,
                    editing = true, lifted = true,
                    modifier = Modifier.offset {
                        IntOffset(0, (reorder.floatingCenter(drag) - drag.height / 2f).roundToInt())
                    }.height(rowHeight),
                    onClick = {}, onMore = {},
                )
            }
        }
    }
    val chosen = original.getOrNull(selected) ?: return
    val index = selected
    fun move(to: Int) {
        onMove(tracks, index, to)
        selected = -1
    }
    WatchSelectionDialog(chosen.track.title, onDismissRequest = { selected = -1 }) {
        if (!filtering) {
            if (index > 0) item { WatchActionRow(Icons.Default.ArrowUpward, "上移") { move(index - 1) } }
            if (index < original.lastIndex) item { WatchActionRow(Icons.Default.ArrowDownward, "下移") { move(index + 1) } }
            if (index > 0) item { WatchActionRow(Icons.Default.VerticalAlignTop, "移到顶部") { move(0) } }
            if (index < original.lastIndex) item { WatchActionRow(Icons.Default.VerticalAlignBottom, "移到底部") { move(original.lastIndex) } }
        }
        item {
            WatchActionRow(Icons.Default.RemoveCircleOutline, "移出队列", MaterialTheme.colorScheme.error) {
                onRemove(index)
                selected = -1
            }
        }
    }
}

@Composable
private fun QueueRow(
    track: Track,
    index: Int,
    current: Boolean,
    editing: Boolean,
    lifted: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
    onMore: () -> Unit,
) {
    val d = LocalWatchDimensions.current
    val active = current || lifted
    val detail = track.artists.joinToString(" / ")
    val fill by animateColorAsState(when {
        lifted -> Color(0xFF224760)
        current -> Color(0xFF11212E)
        else -> Color.Transparent
    }, tween(150), label = "queueTint")
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(if (d.isRound) 18.dp else 13.dp))
            .background(fill).then(if (lifted) Modifier else Modifier
                .watchPress(interaction).clickable(interaction, LocalIndication.current, onClick = onClick)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(32.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
            if (current) SoundMark(Modifier.size(16.dp, 14.dp), false)
            else Text((index + 1).toString(), color = if (lifted) WatchAccent else WatchTextSecondary,
                fontSize = 10.sp, maxLines = 1)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(track.title, color = if (active) WatchAccent else WatchTextPrimary,
                fontSize = d.bodySp.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, color = WatchTextSecondary, fontSize = d.secondarySp.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (editing) {
            Canvas(Modifier.width(GripWidth).fillMaxHeight().semantics { contentDescription = "拖动排序" }) {
                for (x in listOf(-1, 1)) for (y in -1..1) {
                    drawCircle(if (lifted) WatchAccent else WatchTextSecondary, 1.35.dp.toPx(),
                        center + Offset(x * 2.6.dp.toPx(), y * 5.1.dp.toPx()))
                }
            }
        } else {
            WatchIconButton(Icons.Default.MoreHoriz, "歌曲操作", tint = WatchTextSecondary,
                containerColor = Color.Transparent, buttonSize = GripWidth, onClick = onMore)
        }
    }
}

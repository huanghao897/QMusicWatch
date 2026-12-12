package com.ronan.qmusicwatch.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ronan.qmusicwatch.*
import com.ronan.qmusicwatch.lyrics.LyricLine
import com.ronan.qmusicwatch.lyrics.activeLyricIndex
import com.ronan.qmusicwatch.lyrics.lyricRenderProgress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlin.math.abs

private val Glide = CubicBezierEasing(.22f, .64f, .22f, 1f)

@Composable
private fun rememberLyricClock(sample: LongState, interpolate: Boolean): LongState {
    if (!interpolate) return sample
    val clock = remember(sample) { mutableLongStateOf(sample.longValue) }
    LaunchedEffect(sample) {
        snapshotFlow { sample.longValue }.collectLatest { position ->
            clock.longValue = position
            val start = withFrameMillis { it }
            do {
                val elapsed = withFrameMillis { it - start }
                clock.longValue = projectedLyricTime(position, elapsed)
            } while (elapsed < PLAYBACK_SAMPLE_MS)
        }
    }
    return clock
}

private suspend fun LazyListState.followLine(index: Int, height: Int, duration: Int) {
    val layout = snapshotFlow { layoutInfo }.first { it.viewportSize.height > 0 && it.totalItemsCount > index }
    val visible = layout.visibleItemsInfo.firstOrNull { it.index == index }
    val target = -lyricCenterScrollOffset(layout.viewportStartOffset, layout.viewportEndOffset, height)
    if (visible == null) {
        // LazyList resolves variable-height translated rows while animating and
        // bounds the work on very long jumps. Only initial layout / motion-off snaps.
        if (duration == 0) scrollToItem(index, -target)
        else animateScrollToItem(index, -target)
        return
    }
    val distance = (visible.offset - target).toFloat()
    if (abs(distance) < 1f) return
    if (duration == 0) scrollBy(distance)
    else animateScrollBy(distance, tween(duration, easing = Glide))
}

@Composable
internal fun WatchLyrics(
    lines: List<LyricLine>,
    position: LongState,
    playing: Boolean,
    list: LazyListState,
    rotaryTick: Int,
    locked: Boolean,
    onReveal: () -> Unit,
    onSeek: (Long) -> Unit,
    onRetry: () -> Unit,
    centered: Boolean = false,
    lyricSize: String = "normal",
    showOriginal: Boolean = true,
    showTranslation: Boolean = true,
    offset: Long = 0L,
    animation: String = "soft",
    lowPower: Boolean = false,
) {
    if (lines.isEmpty()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(Icons.Default.MusicNote, null, Modifier.size(30.dp), tint = WatchAccent)
            Text("暂无歌词", color = WatchTextSecondary, fontSize = 14.sp)
            TextButton(onRetry) { Text("重新加载") }
        }
        return
    }
    val dimensions = LocalWatchDimensions.current
    val round = dimensions.isRound
    val firstTimed = remember(lines) { lines.indexOfFirst { it.timeMs >= 0 } }
    val timed = firstTimed >= 0
    val motion = remember(animation, lowPower) { LyricMotion.resolve(animation, lowPower) }
    val clock = rememberLyricClock(position, playing && timed && motion.continuous)
    val active by remember(lines, clock, offset) {
        derivedStateOf { activeLyricIndex(lines, clock.longValue + offset) }
    }
    val haptics = LocalHapticFeedback.current
    val measurer = rememberTextMeasurer(cacheSize = 24)
    val dragged by list.interactionSource.collectIsDraggedAsState()
    var settledTick by remember(list) { mutableIntStateOf(rotaryTick) }
    var browsing by remember(list) { mutableStateOf(false) }
    val manual = timed && !locked && (dragged || browsing || rotaryTick != settledTick)
    LaunchedEffect(dragged, rotaryTick, locked, browsing) {
        if (!manual) {
            settledTick = rotaryTick
            browsing = false
        } else if (dragged) {
            browsing = true
        } else {
            snapshotFlow { list.isScrollInProgress }.first { !it }
            delay(3_000)
            settledTick = rotaryTick
            browsing = false
        }
    }
    val nearest by remember(list) {
        derivedStateOf {
            val layout = list.layoutInfo
            lyricIndexClosestToCenter(
                layout.viewportStartOffset, layout.viewportEndOffset,
                layout.visibleItemsInfo.map { Triple(it.index, it.offset, it.size) },
            )
        }
    }
    val target = if (active >= 0) active else firstTimed
    val focus = if (manual) nearest else target
    val mainSp = when (lyricSize) { "small" -> 16f; "large" -> 21f; else -> 18f }
    val subSp = (mainSp * .70f).coerceAtLeast(11f)
    val density = LocalDensity.current
    val row = maxOf(dimensions.lyricRowHeight, with(density) { (mainSp * 1.32f).sp.toDp() } + 8.dp)
    val paired = maxOf(row + 8.dp, with(density) { ((mainSp + subSp) * 1.32f).sp.toDp() } + 7.dp)
    fun rowHeight(line: LyricLine) =
        if (showOriginal && showTranslation && !line.translation.isNullOrBlank()) paired else row

    val pureBlack = MaterialTheme.colorScheme.background == Color.Black
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().background(Color.Black)) {
        val viewport = constraints.maxHeight
        val diameter = minOf(constraints.maxWidth, viewport).toFloat()
        val edge = if (round) 16.dp else 11.dp
        val top = if (timed) (maxHeight - rowHeight(lines.first())) / 2 else maxHeight * .18f
        val bottom = if (timed) (maxHeight - rowHeight(lines.last())) / 2 else maxHeight * .18f
        val targetHeight = if (timed) with(density) { rowHeight(lines[target]).roundToPx() } else 0
        var laidOut by remember(list, viewport) { mutableStateOf(false) }
        LaunchedEffect(list, target, manual, viewport, targetHeight, top, bottom, motion) {
            if (timed && !manual) {
                list.followLine(target, targetHeight, if (laidOut) motion.duration else 0)
                laidOut = true
            }
        }
        if (timed && !pureBlack && !lowPower) {
            Spacer(Modifier.matchParentSize().drawWithCache {
                val glow = Brush.radialGradient(
                    listOf(WatchAccent.copy(alpha = .105f), Color.Transparent),
                    radius = diameter * .54f,
                )
                onDrawBehind { drawRect(glow) }
            })
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().pointerInput(onReveal, locked) {
                if (!locked) detectTapGestures { onReveal() }
            },
            state = list, userScrollEnabled = !locked, overscrollEffect = null,
            contentPadding = PaddingValues(
                start = edge, end = edge, top = top.coerceAtLeast(0.dp), bottom = bottom.coerceAtLeast(0.dp),
            ),
        ) {
            items(lines.size) { index ->
                val line = lines[index]
                val (original, translated) = lyricLayers(showOriginal, showTranslation, !line.translation.isNullOrBlank())
                val translation = line.translation?.takeIf { translated }
                val primary = if (original) line.text else translation ?: line.text
                val next = lines.getOrNull(index + 1)?.timeMs ?: (line.timeMs + 4_000)
                val singing = timed && index == active
                val action = if (line.timeMs >= 0) Modifier.combinedClickable(
                    onClick = onReveal, onLongClickLabel = "跳转到 ${lyricTime(line.timeMs)}",
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        browsing = false
                        settledTick = rotaryTick
                        onSeek((line.timeMs - offset).coerceAtLeast(0L))
                    },
                ) else Modifier.clickable(onClick = onReveal)
                Column(
                    Modifier.fillMaxWidth().height(rowHeight(line))
                        .then(if (locked) Modifier else action)
                        .semantics { selected = singing }
                        .graphicsLayer {
                            val layout = list.layoutInfo
                            val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
                                ?: return@graphicsLayer
                            val distance = item.offset + item.size / 2f -
                                (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
                            val intensity = if (timed) motion.focus(distance, item.size.toFloat()) else 1f
                            val zoom = motion.restingScale + (1f - motion.restingScale) * intensity
                            val limit = if (round) lyricChordScale(distance, size.height, size.width, diameter) else 1f
                            val scale = minOf(zoom, limit)
                            transformOrigin = TransformOrigin(if (centered) .5f else 0f, .5f)
                            if (!centered) translationX = (1f - limit) * size.width * .5f
                            scaleX = scale
                            scaleY = scale
                            alpha = if (singing) 1f else motion.opacity(intensity, distance, viewport.toFloat())
                        },
                    verticalArrangement = Arrangement.Center,
                ) {
                    LyricText(
                        primary, measurer, mainSp, centered,
                        releaseMs = if (motion.continuous) motion.duration else 0,
                        progress = if (singing) ({
                            if (manual || animation == "off") 1f
                            else lyricRenderProgress(line, clock.longValue + offset, next)
                        }) else null,
                    )
                    if (showOriginal && translation != null) {
                        Spacer(Modifier.height(1.dp))
                        LyricText(translation, measurer, subSp, centered, secondary = true)
                    }
                }
            }
        }
        // The fade covers the list, never the watch controls or the current line.
        Spacer(Modifier.matchParentSize().drawWithCache {
            val shade = Brush.verticalGradient(
                0f to Color.Black, .21f to Color.Transparent,
                .79f to Color.Transparent, 1f to Color.Black,
            )
            onDrawBehind { drawRect(shade) }
        })
        val time = lines.getOrNull(focus)?.timeMs ?: -1L
        AnimatedVisibility(
            visible = manual && time >= 0,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (round) maxHeight * .13f else 7.dp),
            enter = fadeIn(tween(120)), exit = fadeOut(tween(100)),
        ) {
            Row(
                Modifier.heightIn(min = 32.dp).background(Color(0xFF152533), CircleShape)
                    .clickable(onClickLabel = "回到当前歌词") {
                        browsing = false
                        settledTick = rotaryTick
                    }.padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(lyricTime(time), color = WatchTextSecondary, fontSize = 10.sp, maxLines = 1)
                Text("回到当前", color = WatchAccent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

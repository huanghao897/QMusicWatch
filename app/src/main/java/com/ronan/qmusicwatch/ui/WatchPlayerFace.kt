package com.ronan.qmusicwatch.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ronan.qmusicwatch.lyricTime
import com.ronan.qmusicwatch.lyrics.LyricLine
import com.ronan.qmusicwatch.lyrics.activeLyricIndex
import kotlin.math.sin

/** Two stops joined by a short, deforming capsule that follows the swipe, not just the page index. */
@Composable
internal fun WatchPageIndicator(pager: PagerState, modifier: Modifier = Modifier) {
    Canvas(modifier.size(24.dp, 4.dp)) {
        val p = (pager.currentPage + pager.currentPageOffsetFraction).coerceIn(0f, 1f)
        val radius = size.height / 2
        drawCircle(WatchDivider, radius, Offset(radius, radius))
        drawCircle(WatchDivider, radius, Offset(size.width - radius, radius))
        val travel = size.width - 13.dp.toPx()
        val left = travel * p * p
        val right = size.width - travel * (1f - p) * (1f - p)
        drawRoundRect(WatchAccent, Offset(left, 0f), Size(right - left, size.height), CornerRadius(radius))
    }
}

@Composable
internal fun SoundMark(modifier: Modifier, animate: Boolean) {
    val phase = if (animate) rememberInfiniteTransition(label = "sound").animateFloat(
        0f, 6.2831855f,
        infiniteRepeatable(tween(1_800, easing = LinearEasing)),
        label = "soundPhase",
    ) else null
    val levels = remember { floatArrayOf(.30f, .73f, 1f, .52f, .23f) }
    Canvas(modifier) {
        val step = size.width / levels.size
        val stroke = step * .55f
        levels.forEachIndexed { i, height ->
            val pulse = phase?.let { .62f + .36f * sin(it.value * (i % 2 + 1) + i * 1.65f) } ?: height
            val amplitude = pulse * (size.height - stroke) / 2
            val x = step * (i + .5f)
            drawLine(WatchAccent, Offset(x, center.y - amplitude), Offset(x, center.y + amplitude), stroke, StrokeCap.Round)
        }
    }
}

@Composable
internal fun WatchPlayerFace(
    title: String, artists: String, lyrics: List<LyricLine>, lyricOffset: Long,
    position: LongState, duration: LongState,
    playing: Boolean, loading: Boolean, lowPower: Boolean,
    onPrevious: () -> Unit, onNext: () -> Unit, onPlayPause: () -> Unit,
    actions: @Composable () -> Unit,
) {
    val round = LocalWatchDimensions.current.isRound
    val preview by remember(lyrics, position, lyricOffset) {
        derivedStateOf {
            val index = activeLyricIndex(lyrics, position.longValue + lyricOffset)
            (lyrics.getOrNull(index) ?: lyrics.firstOrNull())?.text.orEmpty()
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth, maxHeight, 300.dp)
        val small = side < 220.dp
        // Keep both text lines clear of the floating back target on a round dial.
        val titleWidth = if (round) maxOf(side * .70f - 60.dp, side * .36f) else side * .74f
        val density = LocalDensity.current
        // Keep the transport and footer reachable even with system magnification.
        val heading = with(density) {
            val preferred = if (small) 16.sp else if (side <= 260.dp) 19.sp else 21.sp
            minOf(preferred.toDp(), side * .088f).toSp()
        }
        val byline = with(density) {
            minOf((if (small) 10.sp else 12.sp).toDp(), side * .056f).toSp()
        }
        val gap = when { small -> 2.dp; side <= 260.dp -> 7.dp; else -> 12.dp }
        Column(
            Modifier.width(side).padding(bottom = if (round) 5.dp else 0.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                title, Modifier.widthIn(max = titleWidth)
                    .then(if (lowPower) Modifier else Modifier.basicMarquee(iterations = 2, initialDelayMillis = 1_500)),
                color = WatchTextPrimary, fontSize = heading, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                artists, Modifier.widthIn(max = titleWidth),
                color = WatchTextSecondary, fontSize = byline, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(gap))
            val measurer = rememberTextMeasurer()
            AnimatedContent(
                targetState = preview,
                transitionSpec = {
                    val ms = if (lowPower) 0 else 220
                    (fadeIn(tween(ms)) + slideInVertically(tween(ms)) { it / 3 }) togetherWith
                        (fadeOut(tween(ms / 2)) + slideOutVertically(tween(ms)) { -it / 3 })
                },
                modifier = Modifier.width(side * (if (round) .80f else .9f))
                    .height(if (small) 16.dp else 20.dp).clipToBounds(),
                contentAlignment = Alignment.Center,
                label = "playerLine",
            ) { line ->
                if (line.isNotBlank()) LyricText(line, measurer, if (small) 11f else 13f, true, secondary = true)
            }
            Spacer(Modifier.height(gap))
            PlayerTransport(
                modifier = Modifier.height(if (small) 58.dp else 66.dp),
                position = position, duration = duration, playing = playing,
                loading = loading, lowPower = lowPower, onPrevious = onPrevious,
                onNext = onNext, onPlayPause = onPlayPause,
            )
            Spacer(Modifier.height(gap * .5f))
            Box(Modifier.width(if (round) minOf(side * .70f, 168.dp) else 168.dp)) {
                actions()
            }
        }
    }
}

@Composable
private fun PlayerTransport(
    modifier: Modifier, position: LongState, duration: LongState, playing: Boolean, loading: Boolean,
    lowPower: Boolean, onPrevious: () -> Unit, onNext: () -> Unit, onPlayPause: () -> Unit,
) {
    val total = duration.longValue.coerceAtLeast(1L)
    val elapsed = position.longValue.coerceIn(0L, total)
    ExpressivePlayerControls(
        playing = playing, loading = loading, progress = elapsed.toFloat() / total,
        accent = WatchAccent, animateShape = !lowPower, modifier = modifier,
        onPrevious = onPrevious, onPlayPause = onPlayPause, onNext = onNext,
    )
    val timeFont = with(LocalDensity.current) { minOf(10.sp.toDp(), 12.dp).toSp() }
    Row(
        Modifier.width(147.dp).height(16.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(lyricTime(elapsed), color = WatchTextSecondary, fontSize = timeFont, maxLines = 1)
        SoundMark(Modifier.size(17.dp, 10.dp), animate = playing && !lowPower)
        Text(lyricTime(total), color = WatchTextSecondary, fontSize = timeFont, maxLines = 1)
    }
}

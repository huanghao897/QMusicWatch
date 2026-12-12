package com.ronan.qmusicwatch.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlin.math.asin

/** Use the physical display arc, not a smaller card inset from the screen edge. */
private class RoundMiniPlayerShape(private val screen: WatchScreenBounds) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val displayHeight = with(density) { screen.height.toPx() }
        val radius = minOf(size.width, displayHeight) / 2f
        if (radius <= 0f) return Outline.Rectangle(Rect.Zero)
        val centreX = size.width / 2f
        val centreY = size.height - displayHeight / 2f
        val angle = Math.toDegrees(asin((-centreY / radius).coerceIn(-1f, 1f)).toDouble()).toFloat()
        val circle = Rect(centreX - radius, centreY - radius, centreX + radius, centreY + radius)
        return Outline.Generic(Path().apply {
            arcTo(circle, angle, 180f - 2f * angle, forceMoveTo = true)
            close()
        })
    }
}

@Composable
internal fun WatchMiniPlayerContent(
    title: String,
    preview: String,
    artwork: Any?,
    playing: Boolean,
    onPlayPause: () -> Unit,
    onOpen: () -> Unit,
) {
    val dimensions = LocalWatchDimensions.current
    val screen = LocalWatchScreenBounds.current
    val round = dimensions.isRound
    val height = dimensions.miniPlayerHeight
    val rowHeight = dimensions.touchTarget
    val roundWidth = roundWatchContentWidth(screen, screen.height - height, screen.height - height + rowHeight)
    val shape = if (round) remember(screen) { RoundMiniPlayerShape(screen) } else RectangleShape
    val backdrop = remember { Brush.horizontalGradient(listOf(Color(0xFF20303B), Color(0xFF151C22))) }
    Surface(
        modifier = Modifier.fillMaxWidth().height(height),
        shape = shape,
        color = WatchSurfaceRaised,
        tonalElevation = 0.dp,
    ) {
        Box(Modifier.fillMaxSize().background(backdrop).clickable(onClick = onOpen)) {
            Row(
                modifier = if (round) Modifier.align(Alignment.TopCenter).width(roundWidth).height(rowHeight)
                    else Modifier.align(Alignment.Center).fillMaxWidth().height(rowHeight).padding(horizontal = dimensions.screenPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AsyncImage(
                    model = artwork,
                    contentDescription = "当前歌曲封面",
                    modifier = Modifier.size(if (round) rowHeight * .6f else dimensions.artworkSize)
                        .clip(CircleShape).background(WatchSurface),
                    contentScale = ContentScale.Crop,
                )
                Spacer(Modifier.width(if (round) 4.dp else 7.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontSize = if (round) 10.sp else dimensions.bodySp.sp, fontWeight = FontWeight.SemiBold)
                    AnimatedContent(
                        targetState = preview,
                        transitionSpec = {
                            (fadeIn(tween(170)) + slideInVertically(tween(170)) { it / 3 }) togetherWith
                                (fadeOut(tween(120)) + slideOutVertically(tween(160)) { -it / 3 })
                        },
                        label = "miniLyric",
                    ) {
                        Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            fontSize = if (round) 8.sp else dimensions.secondarySp.sp, color = WatchTextSecondary)
                    }
                }
                WatchIconButton(
                    if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                    if (playing) "暂停" else "播放",
                    tint = WatchAccent,
                    buttonSize = rowHeight,
                    containerColor = Color.Transparent,
                    onClick = onPlayPause,
                )
            }
        }
    }
}

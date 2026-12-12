package com.ronan.qmusicwatch.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun Modifier.watchPress(source: MutableInteractionSource, compressed: Float = .965f): Modifier {
    val pressed by source.collectIsPressedAsState()
    val zoom = animateFloatAsState(
        if (pressed) compressed else 1f, tween(if (pressed) 80 else 165), label = "watchPress",
    )
    return graphicsLayer { scaleX = zoom.value; scaleY = zoom.value }
}

@Composable
internal fun WatchHomeHeader(onSearch: () -> Unit) {
    val d = LocalWatchDimensions.current
    val screen = LocalWatchScreenBounds.current
    val narrow = screen.width < 220.dp
    val width = if (d.isRound) screen.width * (if (narrow) .66f else .60f) else screen.width
    Row(
        Modifier.fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).width(width)
            .heightIn(min = d.touchTarget).padding(horizontal = if (d.isRound) 0.dp else 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SoundMark(Modifier.size(20.dp, 17.dp), animate = false)
        Text("QMusic", modifier = Modifier.weight(1f), color = WatchTextPrimary,
            fontSize = d.titleSp.coerceAtMost(if (narrow) 15f else 17f).sp, fontWeight = FontWeight.Bold,
            maxLines = 1, letterSpacing = (-.55).sp)
        WatchIconButton(Icons.Default.Search, "搜索音乐", tint = WatchAccent,
            containerColor = if (d.isRound) Color.Transparent else StudioSurface, buttonSize = 38.dp, onClick = onSearch)
    }
}

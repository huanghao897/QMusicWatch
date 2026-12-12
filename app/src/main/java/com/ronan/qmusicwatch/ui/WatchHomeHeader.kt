package com.ronan.qmusicwatch.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    val source = remember { MutableInteractionSource() }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SoundMark(Modifier.size(19.dp, 17.dp), animate = false)
            Text("QMusic", color = WatchTextPrimary, fontSize = d.titleSp.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.55).sp)
        }
        Spacer(Modifier.height(d.itemSpacing))
        Surface(
            onClick = onSearch,
            interactionSource = source,
            modifier = Modifier.fillMaxWidth().height(d.searchHeight).watchPress(source),
            color = WatchSurface,
            shape = CircleShape,
            border = BorderStroke(1.dp, WatchAccent.copy(alpha = .15f)),
        ) {
            Row(
                Modifier.fillMaxSize().padding(horizontal = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Search, null, Modifier.size(d.iconSize), tint = WatchAccent)
                Text("搜索音乐", color = WatchTextPrimary, fontSize = d.bodySp.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

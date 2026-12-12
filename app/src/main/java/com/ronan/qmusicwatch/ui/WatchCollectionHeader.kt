package com.ronan.qmusicwatch.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

@Composable
internal fun CollectionCover(artwork: Any?, modifier: Modifier = Modifier) {
    Box(modifier.clip(RoundedCornerShape(24)).background(StudioSurface)) {
        Canvas(Modifier.matchParentSize()) {
            drawRect(Brush.linearGradient(listOf(Color(0xFF305B76), Color(0xFF111927))))
            val r = size.minDimension * .39f
            drawCircle(Color(0xFF091420), r)
            for (i in 5..8) drawCircle(WatchAccent.copy(alpha = .16f), r * i / 9f, style = Stroke(1f))
            drawCircle(WatchAccent, r * .37f)
            drawCircle(StudioSurface, r * .10f)
        }
        if (artwork != null) AsyncImage(artwork, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
internal fun WatchCollectionHeader(
    title: String,
    count: Int?,
    artwork: Any?,
    hasTracks: Boolean,
    onBack: () -> Unit,
    onPlay: () -> Unit,
    onCache: () -> Unit,
) {
    val d = LocalWatchDimensions.current
    val small = LocalWatchScreenBounds.current.width < 220.dp
    Column(Modifier.fillMaxWidth().padding(top = if (d.isRound) 7.dp else 2.dp, bottom = 6.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(end = if (d.isRound) 9.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WatchIconButton(Icons.AutoMirrored.Filled.ArrowBack, "返回", containerColor = Color.Transparent,
                buttonSize = 36.dp, onClick = onBack)
            CollectionCover(artwork, Modifier.size(if (small) 35.dp else 43.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = if (small) 14.sp else 16.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, color = WatchTextPrimary)
                if (count != null) Text(collectionCountLabel(count), color = StudioMuted, fontSize = d.secondarySp.sp)
            }
        }
        if (hasTracks) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp, end = 4.dp).height(40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                val shape = RoundedCornerShape(if (d.isRound) 20.dp else 14.dp)
                Surface(
                    onClick = onPlay, modifier = Modifier.weight(1f).fillMaxHeight(), shape = shape,
                    color = WatchAccent, contentColor = Color(0xFF082133),
                ) {
                    Row(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterVertically) {
                        Icon(Icons.Default.PlayArrow, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(3.dp))
                        Text("播放全部", fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
                Surface(onClick = onCache, modifier = Modifier.size(40.dp), shape = shape, color = StudioSurface) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Download, "全部缓存", Modifier.size(20.dp), tint = WatchAccent)
                    }
                }
            }
        }
    }
}

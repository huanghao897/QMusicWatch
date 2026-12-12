package com.ronan.qmusicwatch.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.ronan.qmusicwatch.model.Track

internal val LocalCurrentTrackId = compositionLocalOf<String?> { null }

@Composable
internal fun WatchTrackTile(
    track: Track, artwork: Any?, liked: Boolean, onPlay: () -> Unit, onMore: () -> Unit,
) {
    val d = LocalWatchDimensions.current
    val interaction = remember { MutableInteractionSource() }
    val current = track.id == LocalCurrentTrackId.current
    val surface = animateColorAsState(
        if (current) StudioSelection else Color.Transparent, tween(200), label = "trackSurface",
    )
    Surface(
        onClick = onPlay, interactionSource = interaction,
        modifier = Modifier.fillMaxWidth().height(d.trackRowHeight).watchPress(interaction),
        shape = RoundedCornerShape(if (d.isRound) 16.dp else 12.dp), color = surface.value,
    ) {
        Row(
            Modifier.fillMaxSize().padding(start = 5.dp, end = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(d.artworkSize)) {
                Box(Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(StudioSurface), contentAlignment = Alignment.Center) {
                    if (!current) Icon(Icons.Default.MusicNote, null, Modifier.size(d.iconSize), tint = WatchTextSecondary)
                    if (artwork != null) AsyncImage(
                        model = artwork, contentDescription = null,
                        modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    )
                    if (current) {
                        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .57f)))
                        SoundMark(Modifier.size(17.dp, 15.dp), animate = false)
                    }
                }
                if (liked) {
                    Icon(Icons.Default.Favorite, "已喜欢", Modifier.align(Alignment.BottomEnd)
                        .size(14.dp).background(if (current) StudioSelection else Color.Black, CircleShape).padding(1.5.dp), tint = WatchLike)
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(track.title, Modifier.weight(1f, fill = false), color = WatchTextPrimary, fontSize = d.bodySp.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (track.requiresVip) {
                        Spacer(Modifier.width(4.dp))
                        Text("VIP", color = WatchVip, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Text(track.artists.joinToString(" / "), color = WatchTextSecondary,
                    fontSize = d.secondarySp.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            WatchIconButton(Icons.Default.MoreHoriz, "更多", tint = WatchTextSecondary,
                containerColor = Color.Transparent, onClick = onMore)
        }
    }
}

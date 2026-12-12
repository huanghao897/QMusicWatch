package com.ronan.qmusicwatch.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val StudioSurface = Color(0xFF141B21)
internal val StudioSelection = Color(0xFF162B3C)
internal val StudioMuted = Color(0xFF97A5B1)

/** A cool light at the top of the window, with the lower reading area kept black. */
internal fun Modifier.watchBackdrop(enabled: Boolean) = if (!enabled) this else drawWithCache {
    val wash = Brush.radialGradient(
        listOf(Color(0xFF102738), Color.Transparent),
        center = Offset(size.width * .33f, -size.height * .20f),
        radius = minOf(size.width, size.height) * .79f,
    )
    onDrawBehind { drawRect(wash) }
}

internal fun Modifier.watchHairline(start: Dp) = drawWithCache {
    val inset = start.toPx()
    val rule = Brush.horizontalGradient(
        listOf(Color.White.copy(alpha = .10f), Color.White.copy(alpha = .025f)),
        startX = inset, endX = size.width.coerceAtLeast(inset + 1f),
    )
    onDrawBehind {
        if (size.width > inset) drawLine(rule, Offset(inset, size.height - 1f), Offset(size.width, size.height - 1f))
    }
}

@Composable
internal fun WatchPageTitle(
    title: String,
    onBack: () -> Unit,
    action: String? = null,
    onAction: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val d = LocalWatchDimensions.current
    val small = LocalWatchScreenBounds.current.width < 220.dp
    val margin = when {
        !d.isRound -> 0.dp
        small -> 5.dp
        else -> 13.dp
    }
    Row(
        modifier.fillMaxWidth().padding(horizontal = margin).heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WatchIconButton(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = WatchTextPrimary,
            containerColor = Color.Transparent, buttonSize = 36.dp, onClick = onBack)
        Text(
            title, Modifier.weight(1f),
            color = WatchTextPrimary, fontSize = (if (small) 14f else 16f).sp,
            fontWeight = FontWeight.Bold, textAlign = if (d.isRound) TextAlign.Center else TextAlign.Start,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (action != null) {
            WatchIconButton(Icons.Default.Add, action, tint = WatchAccent,
                containerColor = Color.Transparent, buttonSize = 36.dp, onClick = onAction)
        } else if (d.isRound) Spacer(Modifier.width(36.dp))
    }
}

@Composable
internal fun WatchPreference(
    title: String,
    subtitle: String?,
    icon: ImageVector,
    tint: Color = WatchAccent,
    checked: Boolean? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val d = LocalWatchDimensions.current
    val compact = LocalWatchScreenBounds.current.width < 210.dp
    val hit = if (checked == null) {
        Modifier.clickable(interaction, LocalIndication.current, role = Role.Button, onClick = onClick)
    } else {
        Modifier.toggleable(checked, interaction, LocalIndication.current, role = Role.Switch) { onClick() }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = d.trackRowHeight)
            .watchHairline(if (compact) 32.dp else 38.dp)
            .watchPress(interaction).clip(RoundedCornerShape(12.dp)).then(hit)
            .padding(horizontal = if (compact) 4.dp else 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(19.dp), tint = tint)
        Spacer(Modifier.width(if (compact) 7.dp else 11.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = WatchTextPrimary, fontWeight = FontWeight.Medium,
                fontSize = d.bodySp.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) Text(subtitle, color = StudioMuted,
                fontSize = d.secondarySp.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(3.dp))
        if (checked == null) {
            Icon(Icons.Default.ChevronRight, null, Modifier.size(16.dp), tint = StudioMuted.copy(alpha = .65f))
        } else {
            // One switch semantics node and a full-width hit area, even on a 192dp dial.
            val fill = animateColorAsState(if (checked) WatchAccent else WatchDivider, tween(160), label = "switchTrack")
            val fraction = animateFloatAsState(if (checked) 1f else 0f, tween(180), label = "switchKnob")
            Canvas(Modifier.size(30.dp, 18.dp)) {
                val r = size.height * .5f
                drawRoundRect(fill.value, cornerRadius = CornerRadius(r))
                drawCircle(if (checked) Color(0xFF0D2839) else WatchTextPrimary, r - 2.5.dp.toPx(),
                    Offset(r + fraction.value * (size.width - 2f * r), r))
            }
        }
    }
}

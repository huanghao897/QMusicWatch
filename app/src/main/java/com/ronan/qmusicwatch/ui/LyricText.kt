package com.ronan.qmusicwatch.ui

import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Shader
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ronan.qmusicwatch.fitSingleLineFontSp
import com.ronan.qmusicwatch.lyricFeatherWidth

/**
 * A single measured paragraph. The playback clock is only read inside the draw
 * phase; neither the text nor the lazy list needs to be composed on every frame.
 */
@Composable
internal fun LyricText(
    value: String,
    measurer: TextMeasurer,
    requestedSp: Float,
    centered: Boolean,
    secondary: Boolean = false,
    releaseMs: Int = 0,
    progress: (() -> Float)? = null,
) {
    val ink = if (secondary) Color(0xFFB2C6D7) else WatchTextPrimary
    // Let the previous line's blue ink dissolve as it moves out of focus.
    val trailingInk = if (releaseMs > 0) animateColorAsState(
        if (progress == null) ink else WatchAccent,
        tween(if (progress == null) releaseMs else 0), label = "lyricRelease",
    ) else null
    val lineHeight = with(LocalDensity.current) { (requestedSp * 1.32f).sp.toDp() }
    Box(
        Modifier.fillMaxWidth().height(lineHeight)
            .semantics { text = AnnotatedString(value) }
            .drawWithCache {
                val style = TextStyle(
                    fontSize = requestedSp.sp,
                    fontWeight = if (secondary) FontWeight.Medium else FontWeight.Bold,
                )
                val layout = measurer.measure(value, style, softWrap = false, maxLines = 1)
                val width = layout.size.width.coerceAtLeast(1).toFloat()
                val fit = fitSingleLineFontSp(requestedSp, width, size.width) / requestedSp
                val fitScale = minOf(fit, size.height / layout.size.height.coerceAtLeast(1))
                val overflow = (width * fitScale - size.width).coerceAtLeast(0f)
                val leading = if (centered) ((size.width - width * fitScale) / 2f).coerceAtLeast(0f) else 0f
                val top = (size.height - layout.size.height * fitScale) * .5f
                val matrix = Matrix()
                val feather = lyricFeatherWidth(width, 13.dp.toPx())
                val gradient = if (progress == null) null else LinearGradient(
                    -feather, 0f, feather, 0f,
                    intArrayOf(WatchAccent.toArgb(), Color(0xFFBFEAFF).toArgb(), ink.toArgb()),
                    floatArrayOf(0f, .48f, 1f), Shader.TileMode.CLAMP,
                )
                val brush = gradient?.let { ShaderBrush(it) }
                onDrawBehind {
                    val fraction = progress?.invoke()?.coerceIn(0f, 1f) ?: 0f
                    // QRC uses UTF-16 character offsets, not equal-width cells. Interpolate
                    // actual advances so a narrow space and a wide glyph take the right room.
                    val cursor = if (fraction <= 0f || fraction >= 1f) width * fraction else {
                        val index = fraction * value.length
                        val i = index.toInt().coerceAtMost(value.lastIndex)
                        val from = layout.getHorizontalPosition(i, true)
                        val to = layout.getHorizontalPosition(i + 1, true)
                        from + (to - from) * (index - i)
                    }
                    // Only lines too long even at the minimum size need to pan.
                    val pan = (cursor * fitScale - size.width * .5f).coerceIn(0f, overflow)
                    clipRect {
                        withTransform({
                            translate(leading - pan, top)
                            scale(fitScale, fitScale, Offset.Zero)
                        }) {
                            if (brush == null || fraction <= 0f) {
                                drawText(layout, color = if (progress == null) trailingInk?.value ?: ink else ink)
                            } else if (fraction >= 1f) {
                                drawText(layout, color = WatchAccent)
                            } else {
                                matrix.setTranslate(cursor, 0f)
                                gradient.setLocalMatrix(matrix)
                                drawText(layout, brush = brush)
                            }
                        }
                    }
                }
            },
    )
}

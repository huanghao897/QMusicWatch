package com.ronan.qmusicwatch.ui

import androidx.compose.runtime.Immutable
import kotlin.math.abs
import kotlin.math.sqrt

/** A shared focal plane for touch, crown and playback. Distance is in screen pixels. */
@Immutable
internal data class LyricMotion(
    val duration: Int,
    val restingScale: Float,
    val restingAlpha: Float,
    val continuous: Boolean,
) {
    fun focus(distance: Float, row: Float): Float {
        val t = (1f - abs(distance) / (row * 1.15f).coerceAtLeast(1f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun opacity(focus: Float, distance: Float, viewport: Float): Float {
        val edge = (abs(distance) * 2f / viewport.coerceAtLeast(1f)).coerceIn(0f, 1f)
        return (restingAlpha + (1f - restingAlpha) * focus) * (1f - edge * edge * .80f)
    }

    companion object {
        fun resolve(mode: String, lowPower: Boolean) = when {
            mode == "off" -> LyricMotion(0, .80f, .64f, false)
            lowPower -> LyricMotion(150, .80f, .60f, false)
            mode == "strong" -> LyricMotion(390, .73f, .52f, true)
            else -> LyricMotion(310, .79f, .63f, true)
        }
    }
}

/** Fit the entire transformed row, including its translation, inside the round display. */
internal fun lyricChordScale(distance: Float, rowHeight: Float, width: Float, diameter: Float): Float {
    val radius = diameter * .5f
    val y = abs(distance) + rowHeight * .5f
    val chord = 2f * sqrt((radius * radius - y * y).coerceAtLeast(0f))
    return (chord / width.coerceAtLeast(1f)).coerceIn(0f, 1f)
}

// Limit the forward estimate to a single sampling interval. A delayed controller
// or buffering transition must never let the lyric clock run on its own.
internal const val PLAYBACK_SAMPLE_MS = 200L
internal fun projectedLyricTime(sample: Long, elapsed: Long) =
    sample + elapsed.coerceIn(0L, PLAYBACK_SAMPLE_MS)

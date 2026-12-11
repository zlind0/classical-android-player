package com.aurora.music.ui.player

import android.graphics.Matrix
import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal class CoverFlowProjection(private val side: Float) {
    private val halfSide = side / 2f
    private val unit = side / 400f
    private val transform = Matrix()
    private val values = FloatArray(9)

    fun matrix(distance: Float): Matrix {
        val depth = abs(distance)
        val x = if (depth < 1f) distance * 250f
            else (250f + (depth - 1f) * 100f) * (if (distance < 0f) -1f else 1f)
        val angle = -distance.coerceIn(-0.5f, 0.5f) * RADIANS_PER_CARD
        val cosine = if (depth >= 0.5f) SIDE_COSINE else cos(angle)
        val sine = when {
            distance >= 0.5f -> -SIDE_SINE
            distance <= -0.5f -> SIDE_SINE
            else -> sin(angle)
        }

        // In centered coordinates, project (x * unit + u * cos, v) by dividing
        // through the shared perspective denominator. Populate the matrix directly.
        values[0] = cosine
        values[2] = x * unit
        values[4] = 1f
        values[6] = sine / (1000f * unit)
        values[8] = 1f + minOf(depth * 400f, 200f) / 1000f
        transform.setValues(values)
        transform.preTranslate(-halfSide, -halfSide)
        transform.postTranslate(halfSide, halfSide)
        return transform
    }

    fun contains(distance: Float, point: Offset): Boolean {
        val inverse = Matrix()
        if (!matrix(distance).invert(inverse)) return false
        val local = floatArrayOf(point.x, point.y)
        inverse.mapPoints(local)
        return local[0] in 0f..side && local[1] in 0f..side
    }

    companion object {
        private val RADIANS_PER_CARD = Math.toRadians(100.0).toFloat()
        private val SIDE_COSINE = cos(0.5f * RADIANS_PER_CARD)
        private val SIDE_SINE = sin(0.5f * RADIANS_PER_CARD)

        fun visibleDistance(viewportWidth: Float, side: Float): Float {
            // For distance >= 1, the inner edge has constant depth and rotation.
            // Allow a pixel for the difference between ideal and integer layout centers.
            val halfViewport = (viewportWidth / 2f + 1f) / (side / 400f)
            val innerEdgeDenominator = 1.2f + 0.2f * SIDE_SINE
            val edgeDistance = 1f +
                (halfViewport * innerEdgeDenominator + 200f * SIDE_COSINE - 250f) / 100f
            return edgeDistance.coerceAtLeast(1f)
        }
    }
}

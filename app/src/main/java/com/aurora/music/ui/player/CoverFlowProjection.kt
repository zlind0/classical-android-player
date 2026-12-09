package com.aurora.music.ui.player

import android.graphics.Matrix
import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** The React track uses one CSS perspective plane for translation, depth and rotation. */
internal class CoverFlowProjection(
    distance: Float,
    private val side: Float,
) {
    private val unit = side / 400f
    private val x = if (abs(distance) < 1f) distance * 250f
        else (if (distance < 0f) -1f else 1f) * (250f + (abs(distance) - 1f) * 100f)
    private val z = -minOf(abs(distance) * 400f, 200f)
    private val theta = Math.toRadians((-distance.coerceIn(-0.5f, 0.5f) * 100f).toDouble())
    private val cosine = cos(theta).toFloat()
    private val sine = sin(theta).toFloat()

    fun matrix(height: Float): Matrix {
        val source = floatArrayOf(0f, 0f, side, 0f, side, height, 0f, height)
        val projected = source.copyOf()
        for (i in projected.indices step 2) {
            val u = source[i] - side / 2
            val v = source[i + 1] - side / 2
            val scale = 1000f / (1000f - z + u / unit * sine)
            projected[i] = side / 2 + (x * unit + u * cosine) * scale
            projected[i + 1] = side / 2 + v * scale
        }
        return Matrix().apply { setPolyToPoly(source, 0, projected, 0, 4) }
    }

    fun contains(point: Offset): Boolean {
        val inverse = Matrix()
        if (!matrix(side).invert(inverse)) return false
        val local = floatArrayOf(point.x, point.y)
        inverse.mapPoints(local)
        return local[0] in 0f..side && local[1] in 0f..side
    }
}

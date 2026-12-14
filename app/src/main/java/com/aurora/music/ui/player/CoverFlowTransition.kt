package com.aurora.music.ui.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot

internal class CoverFlowPortraitFrame(private val layer: GraphicsLayer) {
    private var pageOrigin = Offset.Zero
    private var coverInRoot = Rect.Zero

    val coverBounds: Rect get() = coverInRoot.translate(-pageOrigin)
    val ready: Boolean get() = layer.size.width > 0 && coverBounds.width > 0

    fun setPage(coordinates: LayoutCoordinates) {
        pageOrigin = coordinates.positionInRoot()
    }

    fun setCover(coordinates: LayoutCoordinates) {
        coverInRoot = Rect(coordinates.positionInRoot(), androidx.compose.ui.geometry.Size(
            coordinates.size.width.toFloat(), coordinates.size.height.toFloat(),
        ))
    }

    fun capture(): Modifier = Modifier.drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }

    @Composable
    fun AnimateIntoLandscape(quarterTurns: Int, progress: Float, side: Float, centerY: Float) {
        if (!ready || progress >= 1f) return
        Canvas(Modifier.fillMaxSize()) {
            val cover = coverBounds
            val oldCenter = Offset(layer.size.width / 2f, layer.size.height / 2f)
            val angle = quarterTurns * -90f
            val start = cover.center - oldCenter
            val rotatedStart = if (angle < 0f) Offset(start.y, -start.x) else Offset(-start.y, start.x)
            val target = Offset(center.x, centerY)
            val position = lerp(center + rotatedStart, target, progress)
            val opacity = (1f - progress / 0.7f).coerceAtLeast(0f)
            if (opacity > 0f) {
                val canvas = drawContext.canvas
                canvas.saveLayer(Rect(Offset.Zero, size), Paint().apply { alpha = opacity })
                translate(center.x - oldCenter.x, center.y - oldCenter.y) {
                    rotate(angle, oldCenter) {
                        clipRect(cover.left, cover.top, cover.right, cover.bottom, ClipOp.Difference) {
                            drawLayer(layer)
                        }
                    }
                }
                canvas.restore()
            }
            val coverScale = 1f + (side / cover.width - 1f) * progress
            translate(position.x - cover.center.x, position.y - cover.center.y) {
                rotate(angle * (1f - progress), cover.center) {
                    scale(coverScale, coverScale, cover.center) {
                        clipRect(cover.left, cover.top, cover.right, cover.bottom) {
                            drawLayer(layer)
                        }
                    }
                }
            }
        }
    }
}

// Record only the artwork so the seek bar stays with the landscape controls.
internal class CoverFlowSideArtwork(private val layer: GraphicsLayer) {
    private var origin = Offset.Zero

    fun capture(): Modifier = Modifier.onGloballyPositioned {
        origin = it.positionInRoot()
    }.drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }

    fun transition(): CoverFlowSideTransition? =
        if (layer.size.width > 0) CoverFlowSideTransition(layer, origin) else null
}

internal class CoverFlowSideTransition(
    val layer: GraphicsLayer,
    private val origin: Offset,
) {
    val progress = Animatable(0f)
    private val motion: Float get() = FastOutSlowInEasing.transform(progress.value)
    val backgroundAlpha: Float get() = 1f - motion
    val flying by derivedStateOf { progress.value < 1f }
    val albumAlpha by derivedStateOf {
        FastOutSlowInEasing.transform(((progress.value - 0.1f) / 0.9f).coerceIn(0f, 1f))
    }

    // Exit uses the live card. The sidebar layer may no longer have drawable content.
    val sideCenter: Offset get() = origin + Offset(sideSize / 2f, sideSize / 2f)
    val sideSize = layer.size.width.toFloat()

    @Composable
    fun AnimateCover(side: Float) {
        var viewport by remember { mutableStateOf(Offset.Zero) }
        Canvas(
            Modifier.fillMaxSize().onGloballyPositioned { viewport = it.positionInRoot() },
        ) {
            val half = layer.size.width / 2f
            val position = lerp(origin - viewport + Offset(half, half), center, motion)
            val zoom = 1f + (side / layer.size.width - 1f) * motion
            translate(position.x - half, position.y - half) {
                scale(zoom, zoom, Offset(half, half)) { drawLayer(layer) }
            }
        }
    }
}

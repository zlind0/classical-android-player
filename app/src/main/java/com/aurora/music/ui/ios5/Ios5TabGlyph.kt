package com.aurora.music.ui.ios5

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import com.aurora.music.navigation.Ios5Routes

/** A 34 × 28 viewport leaves room for the microphone and the sound waves. */
@Composable
internal fun Ios5TabGlyph(route: String, selected: Boolean, height: Dp) {
    Canvas(Modifier.size(height * (34f / 28f), height)) {
        val factor = minOf(size.width / 34f, size.height / 28f)
        translate(center.x - 14f * factor, center.y - 14f * factor) {
            scale(factor, pivot = Offset.Zero) {
                drawGlyph(route, selected)
            }
        }
    }
}

private fun DrawScope.drawGlyph(route: String, selected: Boolean) {
    val ink = Brush.verticalGradient(
        0f to if (selected) Ios5Colors.TabIconOnTop else Ios5Colors.TabIconOffTop,
        0.48f to if (selected) Color(0xFF86D4FF) else Color(0xFF939393),
        0.50f to if (selected) Color(0xFF00A5E9) else Color(0xFF707070),
        1f to if (selected) Ios5Colors.TabIconOnBottom else Ios5Colors.TabIconOffBottom,
        endY = 27f,
    )
    when (route) {
        Ios5Routes.MORE -> for (x in listOf(4f, 14f, 24f)) drawCircle(ink, 3.6f, Offset(x, 14f))
        Ios5Routes.HOME -> drawPath(Path().apply {
            moveTo(0f, 13f); lineTo(14f, 1f); lineTo(21f, 7f)
            lineTo(21f, 3f); lineTo(24f, 3f); lineTo(24f, 10f)
            lineTo(28f, 13f); lineTo(24f, 13f); lineTo(24f, 26f)
            lineTo(17f, 26f); lineTo(17f, 17f); lineTo(11f, 17f)
            lineTo(11f, 26f); lineTo(4f, 26f); lineTo(4f, 13f); close()
        }, ink)
        Ios5Routes.ARTISTS -> drawSinger(ink)
        Ios5Routes.EBOOKS -> drawBook(ink, audio = false)
        Ios5Routes.AUDIOBOOKS -> drawBook(ink, audio = true)
        Ios5Routes.SETTINGS -> drawPath(settingsGear, ink)
        else -> {
            drawRect(ink, Offset(6f, 4f), Size(16f, 20f))
            for (x in listOf(0f, 24f)) drawRect(ink, Offset(x, 6f), Size(4f, 16f))
        }
    }
}

// A single silhouette keeps the gloss level across all eight rounded teeth.
private val settingsGear = android.graphics.Path().apply {
    val turn = android.graphics.Matrix().apply { setRotate(45f, 14f, 14f) }
    repeat(8) {
        addRoundRect(11.5f, 1f, 16.5f, 6f, 1.4f, 1.4f, android.graphics.Path.Direction.CW)
        transform(turn)
    }
    addCircle(14f, 14f, 10.5f, android.graphics.Path.Direction.CW)
    addCircle(14f, 14f, 4.8f, android.graphics.Path.Direction.CCW)
}.asComposePath()

private fun DrawScope.drawSinger(ink: Brush) {
    // Profile facing left. Keep the open mouth and chin clear of the microphone.
    drawPath(Path().apply {
        moveTo(13f, 27f)
        quadraticTo(13.2f, 24f, 15f, 22f)
        quadraticTo(13.6f, 19.4f, 15.4f, 18.2f)
        quadraticTo(16.1f, 16.5f, 14f, 16.1f)
        lineTo(12.2f, 15.6f)
        quadraticTo(10.3f, 14.9f, 11.9f, 13.3f)
        lineTo(12.7f, 12.6f)
        lineTo(11.5f, 10.5f)
        lineTo(12.3f, 9.1f)
        lineTo(11.1f, 7.8f)
        lineTo(13.2f, 6.2f)
        cubicTo(16f, 0.1f, 22f, -0.8f, 25.7f, 4.2f)
        cubicTo(28.8f, 8.4f, 27f, 12.8f, 24.7f, 15.5f)
        lineTo(25f, 17.4f)
        quadraticTo(30f, 20.5f, 31f, 27f)
        close()
    }, ink)
    drawPath(Path().apply {
        moveTo(-3f, 13.5f)
        lineTo(7.4f, 10.3f)
        lineTo(8f, 12.5f)
        lineTo(3.3f, 14.3f)
        lineTo(2.8f, 16f)
        lineTo(2.8f, 27f)
        lineTo(1.4f, 27f)
        lineTo(1.4f, 16f)
        lineTo(0.3f, 15f)
        lineTo(-3f, 15.5f)
        close()
    }, ink)
    drawCircle(ink, 1.9f, Offset(7.8f, 11.3f))
}

private fun DrawScope.drawBook(ink: Brush, audio: Boolean) {
    // Shift the spine slightly left to optically centre the book with its speaker.
    translate(left = if (audio) -1.6f else 0f) {
        for (side in listOf(-1f, 1f)) {
            scale(side, 1f, pivot = Offset(14f, 14f)) {
                val speakerPage = audio && side > 0f
                drawPath(Path().apply {
                    moveTo(14.7f, 5.3f)
                    quadraticTo(19f, 2.2f, 25.3f, 2.4f)
                    quadraticTo(26f, 2.4f, 26f, 3.2f)
                    if (speakerPage) {
                        // Cut the horn out of the page so the tab highlight shows through.
                        lineTo(26f, 6.4f)
                        quadraticTo(25f, 5.2f, 23.5f, 6.4f)
                        lineTo(20f, 9.4f)
                        lineTo(18.2f, 9.4f)
                        quadraticTo(16.2f, 9.4f, 16.2f, 11.4f)
                        lineTo(16.2f, 14.8f)
                        quadraticTo(16.2f, 16.8f, 18.2f, 16.8f)
                        lineTo(20f, 16.8f)
                        lineTo(23.5f, 19.8f)
                        quadraticTo(25f, 21f, 26f, 19.8f)
                    }
                    lineTo(26f, 21.1f)
                    quadraticTo(19.2f, 21f, 14.7f, 23.7f)
                    close()
                }, ink)
                drawPath(Path().apply {
                    moveTo(14f, 25.9f)
                    quadraticTo(15.7f, 25.9f, 17f, 24.5f)
                    lineTo(27.5f, 24.5f)
                    quadraticTo(28.7f, 24.5f, 28.7f, 23.3f)
                    lineTo(28.7f, if (speakerPage) 19.5f else 5.6f)
                }, ink, style = Stroke(1.4f, cap = StrokeCap.Round))
            }
        }
        if (audio) {
            drawPath(Path().apply {
                moveTo(17.5f, 10.8f)
                lineTo(20.5f, 10.8f)
                lineTo(25f, 7.1f)
                lineTo(25f, 19.1f)
                lineTo(20.5f, 15.4f)
                lineTo(17.5f, 15.4f)
                close()
            }, ink)
            for (radius in listOf(3.6f, 6.6f)) {
                drawArc(
                    ink, -44f, 88f, false,
                    Offset(24.8f - radius, 13.1f - radius), Size(radius * 2, radius * 2),
                    style = Stroke(1.6f, cap = StrokeCap.Round),
                )
            }
        }
    }
}

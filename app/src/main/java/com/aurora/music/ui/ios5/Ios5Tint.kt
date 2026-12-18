package com.aurora.music.ui.ios5

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** Optional palette for a page and its inline controls. */
class Ios5Tint(
    val primary: Color,
    val secondary: Color,
    val accent: Color,
    val surface: Color,
    val divider: Color,
    @DrawableRes val barTexture: Int,
    val button: Brush,
    val active: Brush,
    val destructive: Brush,
    val search: Brush,
)

internal val LocalIos5Tint = staticCompositionLocalOf<Ios5Tint?> { null }

/** Fit the full height of the material and repeat it horizontally without stretching the grain. */
@Composable
internal fun Modifier.navBarTexture(tint: Ios5Tint?): Modifier {
    if (tint == null) return this
    val tile = ImageBitmap.imageResource(tint.barTexture)
    return drawBehind {
        val height = size.height.roundToInt()
        val width = (size.height * tile.width / tile.height).roundToInt().coerceAtLeast(1)
        for (x in 0 until size.width.roundToInt() step width) {
            val span = minOf(width, size.width.roundToInt() - x)
            drawImage(
                tile,
                srcSize = IntSize((tile.width * span / width).coerceAtLeast(1), tile.height),
                dstOffset = IntOffset(x, 0),
                dstSize = IntSize(span, height),
            )
        }
    }
}

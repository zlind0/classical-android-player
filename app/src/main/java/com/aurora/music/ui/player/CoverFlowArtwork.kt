package com.aurora.music.ui.player

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LightingColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Scale
import coil.size.Size
import coil.transform.Transformation
import com.aurora.music.R
import com.aurora.music.data.CoverFlowAlbum
import com.aurora.music.ui.components.Artwork
import kotlin.math.roundToInt

private val coverShadeFilters = Array<LightingColorFilter?>(52) { shade ->
    if (shade == 0) null else {
        val brightness = 255 - shade
        LightingColorFilter(android.graphics.Color.rgb(brightness, brightness, brightness), 0)
    }
}

@Composable
internal fun CoverFlowArtwork(
    album: CoverFlowAlbum,
    side: Dp,
    imageSize: Int,
    shadeOpacity: State<Float>,
    onClick: () -> Unit,
    entryArtwork: GraphicsLayer? = null,
) {
    val context = LocalContext.current
    val url = album.artworkUrl
    val borderWidth = with(LocalDensity.current) { 1.dp.toPx() }
    val request = remember(context, url, imageSize, borderWidth) {
        ImageRequest.Builder(context)
            .data(url.takeIf { it.isNotBlank() })
            .size(imageSize)
            .scale(Scale.FILL)
            .transformations(CoverFlowTexture(imageSize, borderWidth))
            .apply {
                if (url.startsWith("archive-cover://")) diskCachePolicy(CachePolicy.DISABLED)
            }
            .build()
    }
    val painter = rememberAsyncImagePainter(request)
    val placeholder = ImageBitmap.imageResource(R.drawable.default_cover)
    val modifier = Modifier.size(side).semantics {
        contentDescription = album.title
        role = Role.Button
        onClick {
            onClick()
            true
        }
    }

    val drawable = (painter.state as? AsyncImagePainter.State.Success)?.result?.drawable
    if (entryArtwork != null && drawable == null && painter.state !is AsyncImagePainter.State.Error) {
        // Keep the moving cover in place until Coil finishes the rounded album texture.
        Box(modifier.drawBehind {
            scale(size.width / entryArtwork.size.width, pivot = Offset.Zero) { drawLayer(entryArtwork) }
        })
    } else if (drawable != null && drawable !is BitmapDrawable) {
        Artwork(url, album.tracks.first().accent, modifier, avatarCorner = side * 0.03f)
    } else {
        val bitmap = (drawable as? BitmapDrawable)?.bitmap ?: placeholder.asAndroidBitmap()
        Box(modifier.drawWithCache {
            val destination = RectF(0f, 0f, size.width, size.height)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val corner = size.width * 0.03f
            val placeholderPaint = if (drawable == null) {
                roundedArtworkPaint(bitmap, size.width, size.height)
            } else null
            onDrawBehind {
                val shade = (shadeOpacity.value * 255).roundToInt().coerceIn(coverShadeFilters.indices)
                val filter = coverShadeFilters[shade]
                val canvas = drawContext.canvas.nativeCanvas
                if (placeholderPaint == null) {
                    paint.colorFilter = filter
                    canvas.drawBitmap(bitmap, null, destination, paint)
                } else {
                    placeholderPaint.colorFilter = filter
                    canvas.drawRoundRect(destination, corner, corner, placeholderPaint)
                }
            }
        })
    }
}


/** Rasterize antialiased corners and the border once on Coil's worker dispatcher. */
private class CoverFlowTexture(
    private val side: Int,
    private val borderWidth: Float,
) : Transformation {
    override val cacheKey = "CoverFlowTexture:$side:$borderWidth"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val edge = side.toFloat()
        val texture = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(texture)
        val corner = edge * 0.03f
        canvas.drawRoundRect(0f, 0f, edge, edge, corner, corner, roundedArtworkPaint(input, edge, edge))

        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x1affffff
            style = Paint.Style.STROKE
            strokeWidth = borderWidth
        }
        val inset = borderWidth / 2
        val innerCorner = (corner - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(inset, inset, edge - inset, edge - inset, innerCorner, innerCorner, border)
        return texture
    }
}

private fun roundedArtworkPaint(bitmap: Bitmap, width: Float, height: Float): Paint {
    val scale = maxOf(width / bitmap.width, height / bitmap.height)
    val artwork = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    artwork.setLocalMatrix(Matrix().apply {
        setScale(scale, scale)
        postTranslate((width - bitmap.width * scale) / 2, (height - bitmap.height * scale) / 2)
    })
    return Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { shader = artwork }
}

package com.aurora.music.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import com.aurora.music.R

internal val ArtworkCorner = 8.dp

@Composable
fun Artwork(
    url: String,
    accent: Color,
    modifier: Modifier = Modifier,
    avatarCorner: Dp? = null,
    contentScale: ContentScale = ContentScale.Crop,
    fullQuality: Boolean = false,
    placeholderRes: Int = R.drawable.default_cover,
) {
    val shape = RoundedCornerShape(avatarCorner ?: ArtworkCorner)
    // 无封面：统一默认图（打包的 webp），色块不再出现。
    // 曾经加载失败的 URI 会被记住，后面直接给默认图，不再发第二次请求。
    if (url.isBlank() || failedArtwork.contains(url)) {
        Image(
            painter = painterResource(placeholderRes),
            contentDescription = null,
            contentScale = contentScale,
            modifier = modifier.clip(shape),
        )
        return
    }
    Box(
        modifier = modifier.clip(shape),
        contentAlignment = Alignment.Center,
    ) {
        val isArchiveCover = url.startsWith("archive-cover://")
        SubcomposeAsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(url)
                .crossfade(true)
                .apply {
                    if (isArchiveCover) diskCachePolicy(coil.request.CachePolicy.DISABLED)
                    if (fullQuality) size(coil.size.Size.ORIGINAL)
                }
                .build(),
            contentDescription = null,
            contentScale = contentScale,
            modifier = Modifier.fillMaxSize(),
            loading = {
                Image(
                    painter = painterResource(placeholderRes),
                    contentDescription = null,
                    contentScale = contentScale,
                    modifier = Modifier.fillMaxSize(),
                )
            },
            error = {
                // 纯内存标记，不触发重组；下次直接走上面的默认图分支
                failedArtwork.add(url)
                Image(
                    painter = painterResource(placeholderRes),
                    contentDescription = null,
                    contentScale = contentScale,
                    modifier = Modifier.fillMaxSize(),
                )
            },
        )
    }
}

/** 解不出来的封面 URI 黑名单（进程内有效）：SD 卡短暂不可用时可能误伤，重启 App 恢复。 */
private val failedArtwork: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

fun formatTime(totalSec: Int): String {
    val safe = totalSec.coerceAtLeast(0)
    val m = safe / 60
    val s = safe % 60
    return "%d:%02d".format(m, s)
}

fun formatTime(totalSec: Float): String = formatTime(totalSec.toInt())

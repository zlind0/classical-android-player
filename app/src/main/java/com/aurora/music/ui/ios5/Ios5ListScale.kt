package com.aurora.music.ui.ios5

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.staticCompositionLocalOf

internal val Ios5SongTitleSize = 15.sp
internal val Ios5SongDurationSize = 13.sp

internal val LocalListTextScale = staticCompositionLocalOf { 1f }

/**
 * 只放大子树里的 sp 文本（含 lineHeight），不改变 dp 尺寸。
 * 用在列表行、正在播放元数据这类需要“更大字体”的区域，避免把图标、
 * 封面、开关、滑杆等控件一起放大。
 */
@Composable
fun ScaledListText(content: @Composable () -> Unit) {
    val scale = LocalListTextScale.current
    if (scale <= 1.001f) {
        content()
        return
    }
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, density.fontScale * scale),
        content = content,
    )
}

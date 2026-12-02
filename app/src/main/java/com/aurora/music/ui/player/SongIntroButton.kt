package com.aurora.music.ui.player

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aurora.music.data.SongIntroMode
import com.aurora.music.data.SongIntroRingState
import com.aurora.music.data.SongIntroState
import com.aurora.music.data.resolveIntroRingState

/** 与 `Icons.Outlined.HelpOutline`（24×24 视口）完全一致的内部问号路径，不含外圆。 */
private val HelpQuestionMarkOnly: ImageVector by lazy {
    ImageVector.Builder(
        name = "HelpQuestionMarkOnly",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            // 底部圆点
            moveTo(11f, 18f)
            horizontalLineToRelative(2f)
            verticalLineToRelative(-2f)
            horizontalLineToRelative(-2f)
            verticalLineToRelative(2f)
            close()
            // 问号弯钩
            moveTo(12f, 6f)
            curveToRelative(-2.21f, 0f, -4f, 1.79f, -4f, 4f)
            horizontalLineToRelative(2f)
            curveToRelative(0f, -1.1f, 0.9f, -2f, 2f, -2f)
            reflectiveCurveToRelative(2f, 0.9f, 2f, 2f)
            curveToRelative(0f, 2f, -3f, 1.75f, -3f, 5f)
            horizontalLineToRelative(2f)
            curveToRelative(0f, -2.25f, 3f, -2.5f, 3f, -5f)
            curveToRelative(0f, -2.21f, -1.79f, -4f, -4f, -4f)
            close()
        }
    }.build()
}

/** 置于问号右下侧、外圈内部的“1”字角标（24×24 视口）。 */
private val HelpOnceDigitOne: ImageVector by lazy {
    ImageVector.Builder(
        name = "HelpOnceDigitOne",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(16.8f, 17.5f)
            lineTo(16.8f, 12.8f)
            lineTo(15.6f, 12.8f)
            lineTo(14.5f, 13.6f)
            lineTo(14.5f, 14.4f)
            lineTo(15.6f, 14.0f)
            lineTo(15.6f, 17.5f)
            close()
        }
    }.build()
}

/**
 * 歌曲介绍三态按钮：
 * - OFF：静态带圈问号（原样）
 * - ONCE：同形蓝色问号 + 右下角数字 1；请求中旋转外圈，请求完成至朗读结束保持完整圆圈
 * - ALWAYS_ON：同形蓝色问号（无 ON）；当前或下一首请求中旋转外圈，朗读中或下一首已缓存保持完整圆圈，否则无外圈
 */
@Composable
fun SongIntroButton(
    state: SongIntroState,
    onClick: () -> Unit,
    idleColor: Color,
    modifier: Modifier = Modifier,
    activeColor: Color = Color(0xFF0A60D6),
    iconSize: Dp = 22.dp,
    showRipple: Boolean = true,
) {
    val ringState = resolveIntroRingState(state)
    val desc = when (state.mode) {
        SongIntroMode.OFF -> "歌曲介绍"
        SongIntroMode.ONCE -> if (state.requesting) {
            "正在请求单次介绍，点击开启常开"
        } else {
            "正在播报单次介绍，点击开启常开"
        }
        SongIntroMode.ALWAYS_ON -> when (ringState) {
            SongIntroRingState.SPINNING -> "介绍常开：正在请求介绍，点击关闭"
            SongIntroRingState.SOLID -> "介绍常开：介绍已就绪或播报中，点击关闭"
            SongIntroRingState.NONE -> "介绍常开，点击关闭"
        }
    }
    val clickModifier = if (showRipple) {
        modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onClick)
    } else {
        modifier.clip(CircleShape).clickable(
            indication = null,
            interactionSource = remember { MutableInteractionSource() },
            role = Role.Button,
            onClick = onClick,
        )
    }
    Box(
        modifier = clickModifier.semantics { contentDescription = desc },
        contentAlignment = Alignment.Center,
    ) {
        if (state.mode == SongIntroMode.OFF) {
            Icon(
                imageVector = Icons.Outlined.HelpOutline,
                contentDescription = null,
                tint = idleColor,
                modifier = Modifier.size(iconSize),
            )
        } else {
            Box(Modifier.size(iconSize), contentAlignment = Alignment.Center) {
                when (ringState) {
                    SongIntroRingState.SPINNING -> {
                        val spin = rememberInfiniteTransition(label = "introSpin")
                        val angle by spin.animateFloat(
                            initialValue = 0f,
                            targetValue = 360f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(durationMillis = 1100, easing = LinearEasing),
                                repeatMode = RepeatMode.Restart,
                            ),
                            label = "introSpinAngle",
                        )
                        Canvas(Modifier.fillMaxSize()) {
                            val dim = size.minDimension
                            val ringRadius = dim * (9f / 24f)
                            val strokePx = dim * (2f / 24f)
                            val arcTopLeft = Offset(center.x - ringRadius, center.y - ringRadius)
                            val arcSize = Size(ringRadius * 2f, ringRadius * 2f)
                            drawCircle(
                                color = activeColor.copy(alpha = 0.22f),
                                radius = ringRadius,
                                style = Stroke(width = strokePx),
                            )
                            drawArc(
                                color = activeColor,
                                startAngle = angle - 90f,
                                sweepAngle = 250f,
                                useCenter = false,
                                topLeft = arcTopLeft,
                                size = arcSize,
                                style = Stroke(width = strokePx, cap = StrokeCap.Round),
                            )
                        }
                    }
                    SongIntroRingState.SOLID -> {
                        Canvas(Modifier.fillMaxSize()) {
                            val dim = size.minDimension
                            val ringRadius = dim * (9f / 24f)
                            val strokePx = dim * (2f / 24f)
                            drawCircle(
                                color = activeColor,
                                radius = ringRadius,
                                style = Stroke(width = strokePx),
                            )
                        }
                    }
                    SongIntroRingState.NONE -> Unit
                }
                Icon(
                    imageVector = HelpQuestionMarkOnly,
                    contentDescription = null,
                    tint = activeColor,
                    modifier = Modifier.fillMaxSize(),
                )
                if (state.mode == SongIntroMode.ONCE) {
                    Icon(
                        imageVector = HelpOnceDigitOne,
                        contentDescription = null,
                        tint = activeColor,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

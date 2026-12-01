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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.music.data.SongIntroMode
import com.aurora.music.data.SongIntroState

/**
 * 歌曲介绍三态按钮：
 * - OFF：静态带圈问号
 * - ONCE：问号 + 旋转外圈（一次性介绍进行中）
 * - ALWAYS_ON：无外圈，显示 ? ON（介绍常开）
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
    val desc = when (state.mode) {
        SongIntroMode.OFF -> "歌曲介绍"
        SongIntroMode.ONCE -> "正在介绍，点击开启常开"
        SongIntroMode.ALWAYS_ON -> "介绍常开，点击关闭"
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
        when (state.mode) {
            SongIntroMode.OFF -> {
                Icon(
                    imageVector = Icons.Outlined.HelpOutline,
                    contentDescription = null,
                    tint = idleColor,
                    modifier = Modifier.size(iconSize),
                )
            }
            SongIntroMode.ONCE -> {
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
                Box(Modifier.size(iconSize), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxSize()) {
                        val strokePx = (size.minDimension * 0.095f).coerceAtLeast(1.6f)
                        drawCircle(
                            color = activeColor.copy(alpha = 0.22f),
                            style = Stroke(width = strokePx),
                        )
                        drawArc(
                            color = activeColor,
                            startAngle = angle - 90f,
                            sweepAngle = 250f,
                            useCenter = false,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round),
                        )
                    }
                    Text(
                        text = "?",
                        color = activeColor,
                        fontSize = (iconSize.value * 0.56f).sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = (iconSize.value * 0.56f).sp,
                    )
                }
            }
            SongIntroMode.ALWAYS_ON -> {
                val alpha = if (state.busy) {
                    val pulse = rememberInfiniteTransition(label = "introOnPulse")
                    val p by pulse.animateFloat(
                        initialValue = 1f,
                        targetValue = 0.45f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(durationMillis = 700, easing = LinearEasing),
                            repeatMode = RepeatMode.Reverse,
                        ),
                        label = "introOnPulseAlpha",
                    )
                    p
                } else {
                    1f
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "?",
                        color = activeColor.copy(alpha = alpha),
                        fontSize = (iconSize.value * 0.68f).sp,
                        fontWeight = FontWeight.ExtraBold,
                        lineHeight = (iconSize.value * 0.68f).sp,
                    )
                    Spacer(Modifier.width(1.dp))
                    Text(
                        text = "ON",
                        color = activeColor.copy(alpha = alpha),
                        fontSize = (iconSize.value * 0.36f).sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.3).sp,
                        lineHeight = (iconSize.value * 0.36f).sp,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

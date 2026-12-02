package com.aurora.music.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.DrivingMode
import com.aurora.music.data.DspMeters
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 自动弱音增强快捷按钮：老音响音量旋钮造型。
 *
 * - 实心圆 + 靠近圆周的旋钮点，位置与设置页“弱音抬升”指示实时同源
 *   （读同一个 `container.dspMeters.driveBoostDb`）：
 *   8 点钟 = +0 dB，4 点钟 = 当前预设的 maxBoost。
 * - 外围 4 点逆时针包到 8 点的 240° 弧（即旋钮行程范围）。
 * - 圆心字母 A 表示已开启；关闭时整体灰色且不画字母，旋钮归到 8 点钟。
 * - 点击只切换开关，档位仍由设置页决定。
 */
@Composable
fun AutoQuietButton(
    mode: Int,
    maxBoostDb: Float,
    onClick: () -> Unit,
    idleColor: Color,
    modifier: Modifier = Modifier,
    activeColor: Color = Color(0xFF0A60D6),
    iconSize: Dp = 26.dp,
    showRipple: Boolean = true,
) {
    val active = mode != DrivingMode.OFF
    val tint = if (active) activeColor else idleColor
    val desc = if (active) {
        "自动弱音增强：${DrivingMode.label(mode)}，点击关闭"
    } else {
        "自动弱音增强：关闭，点击开启"
    }
    val appContext = LocalContext.current.applicationContext
    val boostFlow = remember(appContext) {
        (appContext as? AuroraApplication)?.container?.dspMeters ?: MutableStateFlow(DspMeters())
    }
    val meters by boostFlow.collectAsStateWithLifecycle()
    val boostDb = if (active) meters.driveBoostDb.coerceAtLeast(0f) else 0f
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
        Canvas(Modifier.size(iconSize)) {
            val full = this.size
            val dim = full.minDimension
            val center = Offset(full.width / 2f, full.height / 2f)
            val ringRadius = dim * 0.455f
            val ringStroke = (dim * 0.075f).coerceAtLeast(1.2f)
            // 4 点钟 (30°) 逆时针扫到 8 点钟 (150°)，与 8 点→4 点顺时针的旋钮行程同一条弧。
            drawArc(
                color = tint,
                startAngle = 30f,
                sweepAngle = -240f,
                useCenter = false,
                topLeft = Offset(center.x - ringRadius, center.y - ringRadius),
                size = Size(ringRadius * 2f, ringRadius * 2f),
                style = Stroke(width = ringStroke, cap = StrokeCap.Round),
            )
            val discRadius = dim * 0.35f
            drawCircle(color = tint, radius = discRadius, center = center)
            val progress = (boostDb / maxBoostDb.coerceAtLeast(0.1f)).coerceIn(0f, 1f)
            val angle = Math.toRadians((150f + 240f * progress).toDouble())
            val knobDistance = dim * 0.25f
            drawCircle(
                color = Color.White,
                radius = (dim * 0.062f).coerceAtLeast(0.9f),
                center = Offset(
                    center.x + (knobDistance * cos(angle)).toFloat(),
                    center.y + (knobDistance * sin(angle)).toFloat(),
                ),
            )
        }
        if (active) {
            Text(
                text = "A",
                color = Color.White,
                fontSize = (iconSize.value * 0.34f).sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.2).sp,
                lineHeight = (iconSize.value * 0.34f).sp,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

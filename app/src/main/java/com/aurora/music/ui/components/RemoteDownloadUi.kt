package com.aurora.music.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.cast.RemoteDownloadManager
import com.aurora.music.data.cast.RemoteDownloadStatus
import com.aurora.music.data.cast.RemoteDownloadUi
import com.aurora.music.ui.ios5.LocalIos5Tint
import com.aurora.music.ui.ios5.Ios5Colors
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** 右滑露出下载按钮时，行内容左端图标按这个比例淡出。 */
val LocalIos5SwipeReveal = compositionLocalOf { 0f }

/** 当前行的下载状态（由 [Ios5SwipeRow] 提供给状态图标）。 */
val LocalRemoteDownloadState = compositionLocalOf { RemoteDownloadUi() }

/** 当前条目是否通过公网中继访问；true 时用云图标代替局域网 Wi-Fi 图标。 */
val LocalRemoteRelay = compositionLocalOf { false }

/**
 * 当前条目“正在打开/缓冲”的进度（0..1），null 表示没有打开动作。
 * 中继云图标用它做顺时针上色；下载进度仍然统一使用圆环。
 */
val LocalRemoteOpenProgress = compositionLocalOf<Float?> { null }

/**
 * 当前远端条目是否可用（设备在线，或条目本身已下载）。
 * 行组件读取它来变灰并禁止点击；默认 true，本地条目不受影响。
 */
val LocalRemoteAvailable = compositionLocalOf { true }

/**
 * 远程条目的左侧状态图标：
 * - 局域网：未下载 = 深色 iOS5 Wi-Fi，下载中 = 进度环，已下载 = 蓝色勾；
 * - 公网中继：浅色空心云，下载中按顺时针把线框染深，完成后整朵云为深色线框。
 * 右滑时会淡出，把位置让给蓝色下载按钮。
 */
@Composable
fun Ios5RemoteStatusIcon(modifier: Modifier = Modifier) {
    val state = LocalRemoteDownloadState.current
    val relay = LocalRemoteRelay.current
    val openProgress = LocalRemoteOpenProgress.current
    val reveal = LocalIos5SwipeReveal.current
    val a = (1f - reveal).coerceIn(0f, 1f)
    when {
        // 用户显式下载：无论局域网还是中继，都用统一的圆环进度。
        state.status == RemoteDownloadStatus.DOWNLOADING -> Ios5DownloadRing(
            progress = state.progress,
            diameter = 16.dp,
            color = LocalIos5Tint.current?.accent ?: Ios5Colors.IosBlue,
            modifier = modifier.alpha(a),
        )

        state.status == RemoteDownloadStatus.DOWNLOADED -> Icon(
            Icons.Filled.Check,
            "已下载",
            tint = LocalIos5Tint.current?.accent ?: Ios5Colors.IosBlue,
            modifier = modifier.size(16.dp).alpha(a),
        )

        // 中继：空闲是浅色空心云；点击打开文件后按缓冲进度顺时针染深。
        relay -> Ios5CloudIcon(
            progress = openProgress ?: 0f,
            completed = (openProgress ?: 0f) >= 1f,
            modifier = modifier.alpha(a),
        )

        else -> Ios5WifiIcon(modifier.alpha(a))
    }
}

/** 圆环进度：蓝色底环 + 白色/蓝色已完成弧，填满一圈表示下载完毕。 */
@Composable
fun Ios5DownloadRing(
    progress: Float,
    diameter: Dp,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier.size(diameter)) {
        val stroke = size.minDimension * 0.16f
        val inset = stroke / 2f
        drawCircle(
            color = color.copy(alpha = 0.28f),
            radius = (size.minDimension - stroke) / 2f,
            style = Stroke(width = stroke),
        )
        drawArc(
            color = color,
            startAngle = -90f,
            sweepAngle = 360f * progress.coerceIn(0f, 1f),
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(size.width - stroke, size.height - stroke),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}

/**
 * iOS5 左右滑动操作行：
 * - 向右拖：内容右移，左侧露出蓝色“下载”按钮；点击后按钮原位变成进度环；
 * - 向左拖：内容左移，右侧露出红色“删除”按钮；
 * - 行框架（分组卡片）保持不变，只有内容层平移。
 */
@Composable
fun Ios5SwipeRow(
    state: RemoteDownloadUi,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    allowDownload: Boolean = true,
    downloadLabel: String = "下载",
    transparent: Boolean = false,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val actionWidth = 78.dp
    val actionPx = with(density) { actionWidth.toPx() }.coerceAtLeast(1f)
    val canDownload = allowDownload && state.status != RemoteDownloadStatus.DOWNLOADED
    val canDelete = state.status == RemoteDownloadStatus.DOWNLOADED
    val maxLeft = if (canDelete) actionPx else 0f
    val maxRight = if (canDownload) actionPx else 0f
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()

    // 下载完成 → 自动收回，露出标题左侧的勾。
    LaunchedEffect(state.status) {
        if (state.status == RemoteDownloadStatus.DOWNLOADED && offset.value != 0f) {
            offset.animateTo(0f, tween(180))
        }
    }
    LaunchedEffect(canDownload, canDelete) {
        val v = offset.value
        if ((v > 0f && !canDownload) || (v < 0f && !canDelete)) offset.animateTo(0f, tween(160))
    }

    Box(modifier.fillMaxWidth().clipToBounds()) {
        // 底层操作按钮：左侧下载，右侧删除。
        Row(Modifier.matchParentSize().then(
            if (!transparent) Modifier else Modifier.drawWithContent {
                val dx = offset.value
                if (dx > 0f) clipRect(right = dx) { this@drawWithContent.drawContent() }
                if (dx < 0f) clipRect(left = size.width + dx) { this@drawWithContent.drawContent() }
            }
        )) {
            if (canDownload) {
                Box(
                    Modifier.fillMaxHeight().width(actionWidth)
                        .background(LocalIos5Tint.current?.active ?: Ios5Colors.buttonBlueBrush)
                        .clickable(enabled = state.status == RemoteDownloadStatus.IDLE) { onDownload() },
                    contentAlignment = Alignment.Center,
                ) {
                    when (state.status) {
                        RemoteDownloadStatus.DOWNLOADING -> Ios5DownloadRing(
                            progress = state.progress,
                            diameter = 30.dp,
                            color = Color.White,
                        )

                        else -> Text(
                            downloadLabel,
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            style = androidx.compose.ui.text.TextStyle(
                                shadow = androidx.compose.ui.graphics.Shadow(
                                    color = Color.Black.copy(alpha = 0.55f),
                                    offset = Offset(0f, 1f),
                                ),
                            ),
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            if (canDelete) {
                Box(
                    Modifier.fillMaxHeight().width(actionWidth)
                        .background(LocalIos5Tint.current?.destructive ?: Ios5Colors.buttonRedBrush)
                        .clickable { onDelete() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "删除",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        style = androidx.compose.ui.text.TextStyle(
                            shadow = androidx.compose.ui.graphics.Shadow(
                                color = Color.Black.copy(alpha = 0.55f),
                                offset = Offset(0f, 1f),
                            ),
                        ),
                    )
                }
            }
        }

        // 上层内容：水平平移；竖直滚动交给 LazyColumn。
        Box(
            Modifier.offset { IntOffset(offset.value.roundToInt(), 0) }
                .fillMaxWidth()
                .background(if (transparent) Color.Transparent else LocalIos5Tint.current?.surface ?: Ios5Colors.CellBg)
                .pointerInput(canDownload, canDelete, actionPx) {
                    if (!canDownload && !canDelete) return@pointerInput
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val target = (offset.value + dragAmount).coerceIn(-maxLeft, maxRight)
                            scope.launch { offset.snapTo(target) }
                        },
                        onDragEnd = {
                            val target = when {
                                offset.value > actionPx / 2f -> maxRight
                                offset.value < -actionPx / 2f -> -maxLeft
                                else -> 0f
                            }
                            scope.launch { offset.animateTo(target, tween(180)) }
                        },
                        onDragCancel = {
                            scope.launch { offset.animateTo(0f, tween(160)) }
                        },
                    )
                },
        ) {
            CompositionLocalProvider(
                LocalRemoteDownloadState provides state,
                LocalIos5SwipeReveal provides (offset.value / actionPx).coerceIn(0f, 1f),
            ) {
                content()
            }
        }
    }
}

/**
 * 带下载状态/删除动作的远程行。调用方只需要给 kind + 设备 + 远端 key，
 * 下载完成/删除后状态由 [RemoteDownloadManager] 统一推给所有同名条目。
 */
@Composable
fun RemoteDownloadSwipeRow(
    kind: String,
    deviceId: String,
    remoteKey: String,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
    remoteOnline: Boolean = true,
    /** 只读条目（例如只有 file id 的缓存书）仍可点击，但不出现在下载动作里。 */
    allowDownload: Boolean? = null,
    transparent: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as AuroraApplication).container
    val downloads = container.remoteDownloads
    val all by downloads.ui.collectAsStateWithLifecycle()
    val state = all[downloads.stateKey(kind, deviceId, remoteKey)] ?: RemoteDownloadUi()
    // 订阅集合而不是读 isRelayDevice()：后者是普通函数，切换传输后 Compose 不会重组。
    val relayDevices by container.remoteLibrary.relayDevices.collectAsStateWithLifecycle()
    val relay = deviceId in relayDevices
    // 设备离线时未下载的条目变灰禁点；已下载条目仍可离线使用/删除。
    val enabled = remoteOnline || state.status == RemoteDownloadStatus.DOWNLOADED
    CompositionLocalProvider(LocalRemoteAvailable provides enabled, LocalRemoteRelay provides relay) {
        Ios5SwipeRow(
            state = state,
            onDownload = onDownload,
            onDelete = { downloads.delete(kind, deviceId, remoteKey) },
            modifier = modifier,
            allowDownload = allowDownload ?: remoteOnline,
            transparent = transparent,
            content = content,
        )
    }
}

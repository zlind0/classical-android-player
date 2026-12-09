package com.aurora.music.ui.ios5

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.data.siri.SiriPhase
import com.aurora.music.data.siri.SiriSession
import com.aurora.music.data.siri.SiriState

@Composable
internal fun siriMicrophoneAction(session: SiriSession): () -> Unit {
    val context = LocalContext.current
    val activity = context as? Activity
    val permission = Manifest.permission.RECORD_AUDIO
    var dialog by remember { mutableIntStateOf(0) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) session.activate()
        else if (activity != null && !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)) dialog = 2
    }
    if (dialog != 0) {
        val openSettings = dialog == 2
        AlertDialog(
            onDismissRequest = { dialog = 0 },
            title = { Text("Siri 麦克风权限") },
            text = { Text("允许使用麦克风后，Siri 才能听到你的请求。") },
            confirmButton = {
                TextButton(onClick = {
                    dialog = 0
                    if (openSettings) context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)))
                    else request.launch(permission)
                }) { Text(if (openSettings) "打开设置" else "继续") }
            },
            dismissButton = { TextButton(onClick = { dialog = 0 }) { Text("取消") } },
        )
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, session) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) session.close()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            session.close()
        }
    }
    return {
        when {
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED -> session.activate()
            activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, permission) -> dialog = 1
            else -> request.launch(permission)
        }
    }
}

@Composable
internal fun SiriOrb(
    phase: SiriPhase,
    level: Float,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val intensity by animateFloatAsState(if (phase == SiriPhase.LISTENING) level else 0f,
        animationSpec = tween(100), label = "microphone level")
    val angle = if (phase == SiriPhase.THINKING) {
        val transition = rememberInfiniteTransition(label = "Siri thinking")
        val rotation by transition.animateFloat(0f, 360f,
            infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart), label = "ring")
        rotation
    } else 0f
    val description = when (phase) {
        SiriPhase.LISTENING -> "结束录音"
        SiriPhase.THINKING -> "Siri 正在思考"
        SiriPhase.SPEAKING -> "Siri 正在朗读"
        SiriPhase.READY -> "Siri"
    }
    Canvas(modifier.clip(CircleShape).semantics { contentDescription = description }.clickable(
        enabled = phase == SiriPhase.READY || phase == SiriPhase.LISTENING, role = Role.Button, onClick = onClick,
    )) {
        val r = size.minDimension / 2
        drawCircle(Color(0xFF0B0A10), r)
        drawCircle(Brush.linearGradient(listOf(Color(0xFFF2EBFF), Color(0xFF6D627C),
            Color(0xFF191923), Color(0xFFCDCAD6))), r * .94f)
        drawCircle(Color(0xFF14121D), r * .84f)
        drawCircle(Brush.linearGradient(listOf(Color(0xFFD8D1E4), Color(0xFF363343),
            Color(0xFFB8AFC8), Color(0xFF4E485B))), r * .77f)
        drawCircle(Color(0xFF877C99), r * .65f, style = Stroke(r * .015f))
        if (phase == SiriPhase.THINKING) {
            rotate(angle) {
                drawArc(Brush.sweepGradient(listOf(Color.Transparent, Color(0xFF9E53F4),
                    Color(0xFFF3D7FF), Color.Transparent), center), 0f, 360f, false,
                    center - Offset(r * .87f, r * .87f), Size(r * 1.74f, r * 1.74f),
                    style = Stroke(r * .12f))
            }
        }
        val x = center.x
        val y = center.y
        val ink = Color(0xFF21192B)
        val capsule = Offset(x - r * .19f, y - r * .43f)
        drawRoundRect(ink, capsule, Size(r * .38f, r * .64f), CornerRadius(r * .19f))
        val light = if (phase == SiriPhase.LISTENING) (.20f + intensity * .8f) else .28f
        drawRoundRect(Brush.verticalGradient(listOf(Color(0xFF443155), Color(0xFFE6A4FF).copy(alpha = light),
            Color(0xFF8D36EC)), startY = y - r * .40f, endY = y + r * .18f),
            capsule + Offset(r * .035f, r * .035f), Size(r * .31f, r * .57f), CornerRadius(r * .16f))
        val rows = (2 + intensity * 5f).toInt()
        for (row in 0 until rows) for (column in -1..1) {
            drawCircle(Color(0xFFF6CDFF).copy(alpha = light), r * .025f,
                Offset(x + column * r * .086f, y + r * (.10f - row * .064f)))
        }
        drawArc(ink, 0f, 180f, false, Offset(x - r * .29f, y - r * .15f), Size(r * .58f, r * .56f),
            style = Stroke(r * .065f, cap = StrokeCap.Round))
        drawLine(ink, Offset(x, y + r * .14f), Offset(x, y + r * .42f), r * .064f, StrokeCap.Round)
        drawLine(ink, Offset(x - r * .18f, y + r * .42f), Offset(x + r * .18f, y + r * .42f),
            r * .064f, StrokeCap.Round)
    }
}

@Composable
internal fun SiriLayer(
    session: SiriSession,
    screenHeight: Dp,
    launch: () -> Unit,
    content: @Composable (Dp) -> Unit,
) {
    val state by session.state.collectAsStateWithLifecycle()
    val density = LocalDensity.current
    var textHeight by remember { mutableIntStateOf(0) }
    var fullScreen by remember { mutableStateOf(false) }
    val desired = (with(density) { textHeight.toDp() } + 114.dp).coerceAtLeast(188.dp)
    LaunchedEffect(state.visible, desired, screenHeight) {
        if (!state.visible) {
            fullScreen = false
            textHeight = 0
        } else if (desired >= screenHeight * .8f) fullScreen = true
    }
    val height by animateDpAsState(
        if (!state.visible) 0.dp else if (fullScreen) screenHeight else desired.coerceAtMost(screenHeight),
        tween(280), label = "Siri panel",
    )
    content(height)
    if (state.visible || height > 0.dp) {
        Box(Modifier.fillMaxWidth().height(screenHeight)) {
            if (state.visible && !fullScreen) {
                Box(Modifier.fillMaxWidth().height((screenHeight - height).coerceAtLeast(0.dp))
                    .background(Color.Black.copy(alpha = .38f))
                    .clickable(onClickLabel = "关闭 Siri", onClick = session::close))
            }
            if (height > 0.dp) {
                SiriTranscript(state, session, fullScreen, launch,
                    Modifier.align(Alignment.BottomCenter).height(height)) { textHeight = it }
            }
        }
    }
    if (state.visible) BackHandler(onBack = session::close)
}

@Composable
private fun SiriTranscript(
    state: SiriState,
    session: SiriSession,
    fullScreen: Boolean,
    launch: () -> Unit,
    modifier: Modifier,
    measure: (Int) -> Unit,
) {
    val level by session.level.collectAsStateWithLifecycle()
    val scroll = rememberScrollState()
    LaunchedEffect(state.lines.size, fullScreen) {
        if (scroll.maxValue != Int.MAX_VALUE) scroll.animateScrollTo(scroll.maxValue)
    }
    Column(modifier.fillMaxWidth().background(Brush.verticalGradient(
        listOf(Color(0xFF292530), Color(0xFF18151E), Color(0xFF0E0C12))))
        .then(if (fullScreen) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
        .windowInsetsPadding(WindowInsets.navigationBars).padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (fullScreen) {
            Text("关闭", color = Color(0xFFDED0F3), modifier = Modifier.align(Alignment.End)
                .clickable(onClick = session::close).padding(12.dp))
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)
            .onSizeChanged { measure(it.height) }.padding(top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.lines.isEmpty()) Text("想听点什么？", color = Color.White, fontSize = 20.sp)
            for (line in state.lines) {
                Text(line.text, color = when {
                    line.activity -> Color(0xFFAAA4AE)
                    line.user -> Color(0xFFD9C3F4)
                    else -> Color.White
                }, fontSize = if (line.activity) 12.sp else 17.sp,
                    modifier = Modifier.align(if (line.user) Alignment.End else Alignment.Start))
            }
        }
        val orbSize by animateDpAsState(if (state.phase == SiriPhase.LISTENING) 78.dp else 69.dp,
            tween(220), label = "Siri microphone")
        SiriOrb(state.phase, level, Modifier.size(orbSize), onClick = launch)
        Spacer(Modifier.height(4.dp))
    }
}

package com.aurora.music.ui.ios5

import android.Manifest
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.R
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
        ScaledListText {
            Ios5Dialog(onDismiss = { dialog = 0 }) {
                Ios5ConfirmDialog(
                    title = "Siri 麦克风权限",
                    message = "允许使用麦克风后，Siri 才能听到你的请求。",
                    confirmText = if (openSettings) "打开设置" else "继续",
                    onCancel = { dialog = 0 },
                    onConfirm = {
                        dialog = 0
                        if (openSettings) context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)))
                        else request.launch(permission)
                    },
                )
            }
        }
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

internal val SiriButtonSize = 62.dp
internal val SiriButtonLeftMargin = SiriButtonSize / 2

@Composable
private fun SiriOrb(
    session: SiriSession,
    state: SiriState,
    modifier: Modifier,
    scale: State<Float>,
    idleShade: State<Float>,
    onClick: () -> Unit,
) {
    val level by session.level.collectAsStateWithLifecycle()
    val intensity = animateFloatAsState(
        targetValue = level,
        animationSpec = tween(90),
        label = "microphone level",
    )
    val angle = if (state.phase == SiriPhase.THINKING) {
        rememberInfiniteTransition(label = "Siri thinking").animateFloat(
            0f, 360f, infiniteRepeatable(tween(1250, easing = LinearEasing), RepeatMode.Restart),
            label = "ring",
        )
    } else null
    val pulse = if (state.phase == SiriPhase.SPEAKING) {
        rememberInfiniteTransition(label = "Siri speaking").animateFloat(
            .24f, 1f, infiniteRepeatable(tween(720), RepeatMode.Reverse), label = "voice ring",
        )
    } else null
    val action by rememberUpdatedState(onClick)
    val hold = state.visible && state.holdMode
    val description = if (hold) "按住说话，松开发送" else when (state.phase) {
        SiriPhase.LISTENING -> if (state.listening) "正在监听，轻点提交" else "正在启动麦克风"
        SiriPhase.THINKING -> "Siri 正在思考，点击打断"
        SiriPhase.SPEAKING -> "Siri 正在朗读，点击打断"
        SiriPhase.READY -> if (state.visible) "轻点开始监听" else "Siri"
    }
    val reference = ImageBitmap.imageResource(R.drawable.siri_button_reference)
    Canvas(
        modifier.size(SiriButtonSize)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            }
            .clip(CircleShape)
            .semantics {
                contentDescription = description
                role = Role.Button
                if (!hold) this.onClick { action(); true }
            }
            .pointerInput(session) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val initial = session.state.value
                    if (initial.visible && !initial.holdMode) {
                        waitForUpOrCancellation()?.let { up ->
                            up.consume()
                            action()
                        }
                    } else {
                        if (!initial.visible) action()
                        if (session.state.value.visible) {
                            session.hold(true)
                            try {
                                // Follow the original finger even outside the moving orb.
                                while (true) {
                                    val finger = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                                        ?: break
                                    finger.consume()
                                    if (!finger.pressed) break
                                }
                            } finally {
                                session.hold(false)
                            }
                        }
                    }
                }
            },
    ) {
        // Sample only the metal disc in the supplied reference.
        drawImage(
            reference,
            srcOffset = IntOffset(208, 201),
            srcSize = IntSize(672, 672),
            dstSize = IntSize(size.width.toInt(), size.height.toInt()),
        )
        val r = size.minDimension / 2f
        drawSiriMicrophone(r, if (state.listening) .18f + .82f * intensity.value else 0f)
        drawRect(Color.Black.copy(alpha = idleShade.value))
        val track = .90f * r
        val ringWidth = Stroke(.041f * r)
        if (state.listening && state.phase == SiriPhase.LISTENING) {
            drawCircle(Color(0xFFAA64FA), radius = track, style = ringWidth)
        } else if (pulse != null) {
            drawCircle(Color(0xFFAA64FA).copy(alpha = pulse.value), radius = track, style = ringWidth)
        } else if (angle != null) {
            rotate(angle.value) {
                drawCircle(
                    brush = Brush.sweepGradient(
                        0f to Color.Transparent,
                        .59f to Color.Transparent,
                        .82f to Color(0xC3944FFF),
                        .93f to Color(0xFFF2DAFF),
                        1f to Color.Transparent,
                        center = center,
                    ),
                    radius = track,
                    style = ringWidth,
                )
            }
        }
    }
}

private fun DrawScope.drawSiriMicrophone(radius: Float, level: Float) {
    val rim = Rect(
        center.x - .232f * radius, center.y - .695f * radius,
        center.x + .232f * radius, center.y + .235f * radius,
    )
    drawRoundRect(
        color = Color(0xFF111015),
        topLeft = rim.topLeft,
        size = rim.size,
        cornerRadius = CornerRadius(rim.width / 2),
    )
    val glass = rim.deflate(.016f * radius)
    val silhouette = Path().apply {
        addRoundRect(RoundRect(glass, CornerRadius(glass.width / 2)))
    }
    clipPath(silhouette) {
        drawRect(
            Brush.verticalGradient(
                listOf(Color(0xFF16141D), Color(0xFF08070E), Color(0xFF1C1525)),
                startY = glass.top,
                endY = glass.bottom,
            ),
            topLeft = glass.topLeft,
            size = glass.size,
        )

        val rows = 15
        val spacing = .066f * radius
        val pitch = .054f * radius
        val bulbRadius = .028f * radius
        for (row in 0 until rows) {
            val brightness = (level * rows - row).coerceIn(0f, 1f)
            val y = glass.bottom - .055f * radius - row * pitch
            val count = if (row % 2 == 0) 5 else 6
            for (column in 0 until count) {
                val bulb = Offset(center.x + (column - (count - 1) / 2f) * spacing, y)
                drawCircle(Color(0xFF26222D), bulbRadius, bulb)
                if (brightness > 0f) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            0f to Color(0xFFFFECFF).copy(alpha = brightness),
                            .48f to Color(0xFFE5A0FF).copy(alpha = brightness),
                            .74f to Color(0xFF923BEB).copy(alpha = brightness * .85f),
                            1f to Color(0x00923BEB),
                            center = bulb,
                            radius = bulbRadius * 1.45f,
                        ),
                        radius = bulbRadius * 1.45f,
                        center = bulb,
                    )
                }
            }
        }

        val reflection = Path().apply {
            moveTo(glass.left, glass.top)
            lineTo(glass.right, glass.top)
            lineTo(glass.left, glass.top + glass.height * .79f)
            close()
        }
        drawPath(
            reflection,
            Brush.verticalGradient(
                listOf(Color(0xFFBBBBBB).copy(alpha = .78f), Color.Transparent),
                startY = glass.top,
                endY = glass.top + glass.height * .72f,
            ),
        )
    }
    drawPath(
        silhouette,
        Brush.verticalGradient(
            listOf(Color(0xFFCFCCD2), Color(0xFF49424E), Color(0xFF504358)),
            startY = glass.top,
            endY = glass.bottom,
        ),
        style = Stroke(.008f * radius),
    )
}

@Composable
internal fun SiriLayer(
    session: SiriSession,
    screenHeight: Dp,
    microphoneOnLeft: Boolean,
    buttonBottom: Dp,
    tabVisible: Boolean,
    launch: () -> Unit,
    content: @Composable (lift: Dp) -> Unit,
) {
    val state by session.state.collectAsStateWithLifecycle()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val buttonClearance = buttonBottom - navBottom + SiriButtonSize + 12.dp
    val density = LocalDensity.current
    var transcriptHeight by remember(state.visible) { mutableIntStateOf(0) }
    val availableHeight = (screenHeight - navBottom).coerceAtLeast(0.dp)
    val minimumLift = minOf(188.dp, availableHeight * .62f)
    val desiredLift = maxOf(minimumLift, with(density) { transcriptHeight.toDp() } + buttonClearance + 24.dp)
    val fullScreen = state.visible && desiredLift + navBottom >= screenHeight * .8f
    val lift by animateDpAsState(
        targetValue = when {
            !state.visible -> 0.dp
            fullScreen -> availableHeight
            else -> desiredLift.coerceAtMost(availableHeight)
        },
        animationSpec = tween(280),
        label = "Siri panel lift",
    )
    val shade by animateFloatAsState(if (state.visible) .27f else 0f, tween(280), label = "Siri backdrop")
    val scale = animateFloatAsState(
        targetValue = if (state.visible) 1.12f else 1f,
        animationSpec = tween(220),
        label = "Siri activation",
    )
    val idleShade = animateFloatAsState(
        targetValue = if (state.visible) 0f else .30f,
        animationSpec = tween(220),
        label = "Siri idle shade",
    )
    val panelShowing = state.visible || lift > 0.dp
    content(lift)
    if (panelShowing) {
        val panelHeight = (lift + navBottom).coerceAtMost(screenHeight)
        Box(Modifier.fillMaxWidth().height(screenHeight)) {
            Box(
                Modifier.fillMaxWidth().height(screenHeight - panelHeight)
                    .background(Color.Black.copy(alpha = shade))
                    .clickable(onClickLabel = "关闭 Siri", onClick = session::close),
            )
            SiriTranscript(
                state,
                buttonClearance = buttonClearance,
                fullScreen = fullScreen,
                onClose = session::close,
                modifier = Modifier.align(Alignment.BottomCenter).height(panelHeight),
                onTranscriptHeightChanged = { transcriptHeight = it },
            )
        }
    }
    // Keep one input node under the finger while the page lifts.
    if (tabVisible || panelShowing) {
        Box(
            Modifier.fillMaxWidth().height(screenHeight)
                .absolutePadding(
                    left = if (microphoneOnLeft) SiriButtonLeftMargin else 0.dp,
                    bottom = buttonBottom,
                ),
            contentAlignment = if (microphoneOnLeft) AbsoluteAlignment.BottomLeft else Alignment.BottomCenter,
        ) {
            SiriOrb(session, state, Modifier, scale, idleShade, onClick = launch)
        }
    }
    if (state.visible) BackHandler(onBack = session::close)
}

@Composable
private fun SiriTranscript(
    state: SiriState,
    buttonClearance: Dp,
    fullScreen: Boolean,
    onClose: () -> Unit,
    modifier: Modifier,
    onTranscriptHeightChanged: (Int) -> Unit,
) {
    val scale = LocalListTextScale.current
    val scroll = rememberScrollState()
    LaunchedEffect(state.lines.size, fullScreen) {
        // If content is still being measured, wait for the actual scroll range.
        androidx.compose.runtime.snapshotFlow { scroll.maxValue }
            .collect { max -> if (max != Int.MAX_VALUE) scroll.scrollTo(max) }
    }
    Column(
        modifier.fillMaxWidth().background(Brush.verticalGradient(
            listOf(Color(0xFF292530), Color(0xFF18151E), Color(0xFF0E0C12))))
            .then(if (fullScreen) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = buttonClearance),
    ) {
        if (fullScreen) {
            Ios5RedCloseButton(
                contentDescription = "关闭 Siri",
                onClick = onClose,
                modifier = Modifier.align(Alignment.End),
            )
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(scroll)
                .onSizeChanged { onTranscriptHeightChanged(it.height) },
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.lines.isEmpty() && state.visible) {
                Text(
                    if (state.holdMode) "按住麦克风说话，松开发送" else "想听点什么？",
                    color = Color.White, fontSize = 20.sp * scale, fontFamily = Ios5Sans,
                )
            }
            for (line in state.lines) {
                if (line.user) {
                    Box(
                        Modifier.align(Alignment.End).fillMaxWidth(.84f),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        SiriUserBubble(line.text, scale)
                    }
                } else {
                    Text(
                        line.text,
                        color = if (line.activity) Color(0xFFAAA4AE) else Color.White,
                        fontSize = (if (line.activity) 12.sp else 17.sp) * scale,
                        lineHeight = (if (line.activity) 16.sp else 21.sp) * scale,
                    )
                }
            }
        }
    }
}

@Composable
private fun SiriUserBubble(text: String, scale: Float) {
    val outlineInset = .75.dp
    val tailWidth = 7.dp
    val shadowInset = 1.5.dp
    val baseLineHeight = 20.sp
    val lineHeight = baseLineHeight * scale
    val density = LocalDensity.current
    val baseDensity = Density(density.density, fontScale = 1f)
    val textStyle = LocalTextStyle.current.copy(
        fontFamily = Ios5Sans,
        fontSize = 17.sp,
        lineHeight = baseLineHeight,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
    )
    val textMeasurer = rememberTextMeasurer()
    val singleLineHeight = textMeasurer.measure(
        text = text,
        style = textStyle,
        softWrap = false,
        maxLines = 1,
        density = baseDensity,
    ).size.height
    val singleLineBubbleHeight = with(baseDensity) {
        singleLineHeight + 2 * (baseLineHeight / 4f).toDp().roundToPx() +
            outlineInset.roundToPx() + shadowInset.roundToPx()
    }
    val contentPadding = with(density) { (lineHeight / 4f).toDp() }
    // The visible glyphs of the iOS 5 font sit below the center of its line box.
    val glyphOffset = with(density) { (2.sp * scale).toDp() }
    Text(
        text,
        color = Color.Black,
        fontSize = 17.sp * scale,
        lineHeight = lineHeight,
        style = textStyle,
        modifier = Modifier
            .drawWithCache {
                val left = outlineInset.toPx()
                val top = outlineInset.toPx()
                val right = size.width - tailWidth.toPx()
                val bottom = size.height - shadowInset.toPx()
                val height = bottom - top
                val radius = minOf(13.dp.toPx(), height / 2f, (right - left) / 2f)
                val tailTip = size.width - outlineInset.toPx()
                val tailBase = right - radius * .51f
                val outline = Path().apply {
                    moveTo(left + radius, top)
                    lineTo(right - radius, top)
                    cubicTo(right - radius * .45f, top, right, top + radius * .45f, right, top + radius)
                    lineTo(right, bottom - radius * .88f)
                    cubicTo(right, bottom - radius * .48f, right + 1.5.dp.toPx(), bottom - .9.dp.toPx(), tailTip, bottom)
                    cubicTo(tailTip - 3.dp.toPx(), bottom, tailBase + 1.dp.toPx(), bottom - .65.dp.toPx(),
                        tailBase, bottom - 1.4.dp.toPx())
                    cubicTo(tailBase - 2.dp.toPx(), bottom, right - radius, bottom, right - radius - 1.dp.toPx(), bottom)
                    lineTo(left + radius, bottom)
                    cubicTo(left + radius * .45f, bottom, left, bottom - radius * .45f, left, bottom - radius)
                    lineTo(left, top + radius)
                    cubicTo(left, top + radius * .45f, left + radius * .45f, top, left + radius, top)
                    close()
                }
                val referenceHeight = minOf(height, singleLineBubbleHeight - top - shadowInset.toPx())
                val referenceFraction = referenceHeight / height
                // Keep both halves of the single-line gradient and repeat its midpoint in between.
                val midpointColor = Color(0xFFB499DA)
                val fill = Brush.verticalGradient(
                    0f to Color(0xFFE9DFF7),
                    .19f * referenceFraction to Color(0xFFD3BCEE),
                    .44f * referenceFraction to Color(0xFFB69BDB),
                    .50f * referenceFraction to midpointColor,
                    (1f - .50f * referenceFraction) to midpointColor,
                    (1f - .42f * referenceFraction) to Color(0xFFB297D8),
                    (1f - .20f * referenceFraction) to Color(0xFFC6AEE8),
                    1f to Color(0xFFEADFFA),
                    startY = top,
                    endY = bottom,
                )
                val capInset = 6.dp.toPx()
                val capTop = top + 1.dp.toPx()
                val capHeight = minOf(14.dp.toPx(), referenceHeight * .46f)
                val gloss = Brush.verticalGradient(
                    0f to Color(0xFFF8F1FF),
                    .22f to Color(0xFFE9DAFA),
                    1f to Color(0xFFD1BAEF),
                    startY = capTop,
                    endY = capTop + capHeight,
                )
                val stroke = Stroke(.9.dp.toPx())
                onDrawBehind {
                    translate(top = .85.dp.toPx()) {
                        drawPath(outline, Color.Black.copy(alpha = .30f))
                    }
                    drawPath(outline, fill)
                    clipPath(outline) {
                        drawRoundRect(
                            gloss,
                            topLeft = Offset(left + capInset, capTop),
                            size = Size(right - left - 2 * capInset, capHeight),
                            cornerRadius = CornerRadius(capHeight / 2),
                            alpha = 0.8f
                        )
                    }
                    drawPath(outline, Color(0xFF79648F), style = stroke)
                }
            }
            .padding(start = outlineInset, top = outlineInset, end = tailWidth, bottom = shadowInset)
            .padding(contentPadding)
            .offset(y = -glyphOffset),
    )
}

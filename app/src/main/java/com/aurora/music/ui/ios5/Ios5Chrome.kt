package com.aurora.music.ui.ios5

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.progressSemantics
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.music.navigation.LocalNavEntryScope
import kotlin.math.roundToInt
import kotlin.random.Random
import com.aurora.music.ui.components.LocalRemoteAvailable
import com.aurora.music.model.Song
import com.aurora.music.ui.songtranslation.LocalSongTranslation
import com.aurora.music.ui.songtranslation.translatedSong
import com.aurora.music.ui.songtranslation.translatedText
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.navigation.Ios5Tab
import com.aurora.music.navigation.ios5Tabs
import com.aurora.music.ui.components.Artwork
import androidx.compose.ui.res.stringResource
import com.aurora.music.R
import com.aurora.music.ui.components.formatTime
import kotlinx.coroutines.launch

/** Full-screen linen backdrop every iOS5 page sits on. */
@Composable
fun Ios5Backdrop(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(Ios5Colors.linenBrush)) { content() }
}

@Composable
internal fun Ios5RedCloseButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier.size(36.dp)
            .clip(CircleShape)
            .background(Ios5Colors.buttonRedBrush)
            .border(1.dp, Color.Black.copy(alpha = 0.55f), CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Filled.Close,
            contentDescription,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

// 横向合并顶栏的上报通道：主区页面的 Ios5NavBar 把标题/返回/搜索交出来，App 拼整条栏。
data class TopBarSpec(
    val title: String,
    val onBack: (() -> Unit)? = null,
    val backLabel: String? = null,
    val onSearch: (() -> Unit)? = null,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val onTranslate: (() -> Unit)? = null,
    val translateActive: Boolean = false,
    val translating: Boolean = false,
    val tint: Ios5Tint? = null,
)

class TopBarHost {
    var spec by mutableStateOf<TopBarSpec?>(null)
}

val LocalTopBarHost = compositionLocalOf<TopBarHost?> { null }

/**
 * 页面切换时导航栏的金属底不参与滑动/淡出：由 App 在页面之外静态绘制，
 * 页面里的 [Ios5NavBar] 只画标题和按钮。覆盖层（阅读器、队列等）不受影响，仍自绘底。
 */
val LocalStaticNavBar = compositionLocalOf { false }

/** 导航栏金属底 + 底部 1dp 分隔线，位置与 [Ios5NavBar] 完全一致。 */
@Composable
fun Ios5NavBarBackdrop(modifier: Modifier = Modifier) {
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    Column(modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth()
                .drawBehind { drawNavBarGradient() }
                .padding(top = topInset)
                .height(Ios5Dimens.NavHeight),
        )
        Box(Modifier.fillMaxWidth().height(1.dp).background(Ios5Colors.BarBottomShadow))
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawNavBarGradient() {
    val navH = Ios5Dimens.NavHeight.toPx()
    val navTop = (size.height - navH).coerceAtLeast(0f)
    // Keep system indicators legible on their own black strip.
    if (navTop > 0f) drawRect(Color.Black, size = Size(size.width, navTop))
    drawRect(
        Brush.verticalGradient(
            0f to Ios5Colors.BarTop, 0.495f to Ios5Colors.BarUpper,
            0.50f to Ios5Colors.BarLower, 1f to Ios5Colors.BarBottom,
            startY = navTop, endY = size.height,
        ),
        topLeft = Offset(0f, navTop), size = Size(size.width, navH),
    )
    drawLine(Color(0x55FFFFFF), Offset(0f, navTop), Offset(size.width, navTop), 1.dp.toPx())
}

/**
 * Brushed-metal navigation bar (PSD "bar top", 44pt). Centered title, pointed
 * iOS5 back button carrying the previous screen's title, and right-side bar keys.
 */
@Composable
fun Ios5NavBar(
    title: String,
    onBack: (() -> Unit)? = null,
    backLabel: String? = null,
    onSearch: (() -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    /** 音乐页默认显示；电子书等非音乐搜索页传 false。 */
    showTranslate: Boolean = true,
) {
    val translation = LocalSongTranslation.current
    val showTranslateKey = showTranslate && onSearch != null && translation != null
    val translationEnabled = if (showTranslateKey) {
        translation!!.enabled.collectAsStateWithLifecycle().value
    } else {
        false
    }
    val translating = if (showTranslateKey) {
        translation!!.busy.collectAsStateWithLifecycle().value
    } else {
        false
    }
    val translateAction = if (showTranslateKey) ({ translation!!.toggle() }) else null

    val entryScope = LocalNavEntryScope.current
    if (entryScope != null && backLabel == null) {
        LaunchedEffect(title, entryScope.entryId) {
            entryScope.onTitleChanged(title)
        }
    }
    val resolvedBackLabel = backLabel
        ?: entryScope?.previousTitle?.takeIf { it.isNotBlank() }
        ?: "返回"

    // 横向合并模式：自己不上栏，把标题/返回/搜索上报给 App 顶整条栏统一渲染
    val tint = LocalIos5Tint.current
    val host = LocalTopBarHost.current
    if (host != null) {
        SideEffect {
            host.spec = TopBarSpec(
                title,
                onBack,
                resolvedBackLabel,
                onSearch,
                actionLabel,
                onAction,
                onTranslate = translateAction,
                translateActive = translationEnabled,
                translating = translating,
                tint = tint,
            )
        }
        return
    }
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val density = LocalDensity.current
    val titleShadowY = with(density) { -1.dp.toPx() }
    // 页面切换时金属底由 App 静态绘制（LocalStaticNavBar），这里只画标题和按钮
    val staticBackdrop = LocalStaticNavBar.current && tint == null
    Column(Modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth()
                .then(when {
                    tint != null -> Modifier.background(Color.Black)
                    staticBackdrop -> Modifier
                    else -> Modifier.drawBehind { drawNavBarGradient() }
                })
                .padding(top = topInset)
                .navBarTexture(tint)
                .height(Ios5Dimens.NavHeight),
        ) {
            Ios5NavBarLayout(
                modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp),
                left = if (onBack != null) ({
                    Ios5BackButton(label = resolvedBackLabel, onClick = onBack)
                }) else null,
                title = {
                    Text(
                        title,
                        color = Color.White,
                        fontSize = Ios5Type.NavTitle,
                        fontWeight = FontWeight.Bold,
                        fontFamily = Ios5Sans,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        style = TextStyle(
                            shadow = Shadow(
                                color = Color.Black.copy(alpha = 0.40f),
                                offset = Offset(0f, titleShadowY),
                            ),
                        ),
                    )
                },
                right = if ((actionLabel != null && onAction != null) || onSearch != null || translateAction != null) ({
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (actionLabel != null && onAction != null) {
                            Ios5BarKey(onClick = onAction) {
                                Ios5BarButtonText(actionLabel)
                            }
                        }
                        if (translateAction != null) {
                            if (actionLabel != null && onAction != null) Spacer(Modifier.width(6.dp))
                            Ios5BarKey(onClick = translateAction, horizontalPadding = 8.dp) {
                                if (translating) {
                                    Ios5Spinner(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = Color.White,
                                    )
                                } else {
                                    Icon(
                                        Icons.Filled.Translate,
                                        "翻译",
                                        tint = if (translationEnabled) Color(0xFF9BD4FF) else Color.White,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                            }
                        }
                        if (onSearch != null) {
                            if ((actionLabel != null && onAction != null) || translateAction != null) {
                                Spacer(Modifier.width(6.dp))
                            }
                            Ios5BarKey(onClick = onSearch, horizontalPadding = 8.dp) {
                                Icon(Icons.Filled.Search, "搜索", tint = Color.White, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }) else null,
            )
        }
        // 1dp dark bottom keyline (PSD layer 535)；静态金属底模式下由 App 那边画
        Box(
            Modifier.fillMaxWidth().height(1.dp)
                .then(if (staticBackdrop) Modifier else Modifier.background(tint?.primary ?: Ios5Colors.BarBottomShadow)),
        )
    }
}

/**
 * iOS5 导航栏三段式布局：标题优先绝对居中，同时受左右按钮宽度挤压而不重叠。
 */
@Composable
fun Ios5NavBarLayout(
    modifier: Modifier = Modifier,
    left: (@Composable () -> Unit)?,
    title: @Composable () -> Unit,
    right: (@Composable () -> Unit)?,
) {
    val gapPx = with(LocalDensity.current) { 6.dp.roundToPx() }
    val minSidePx = with(LocalDensity.current) { 56.dp.roundToPx() }
    Layout(
        modifier = modifier,
        content = {
            if (left != null) Box(Modifier.layoutId("left")) { left() }
            Box(Modifier.layoutId("title")) { title() }
            if (right != null) Box(Modifier.layoutId("right")) { right() }
        },
    ) { measurables, constraints ->
        val barW = constraints.maxWidth
        val barH = constraints.maxHeight
        val maxSide = (barW * 0.36f).roundToInt().coerceAtLeast(minSidePx).coerceAtMost(barW)
        val sideConstraints = Constraints(maxWidth = maxSide, maxHeight = barH)

        val leftPlaceable = measurables.firstOrNull { it.layoutId == "left" }?.measure(sideConstraints)
        val rightPlaceable = measurables.firstOrNull { it.layoutId == "right" }?.measure(sideConstraints)
        val leftUsed = if (leftPlaceable != null) leftPlaceable.width + gapPx else 0
        val rightUsed = if (rightPlaceable != null) rightPlaceable.width + gapPx else 0

        val titleMaxW = (barW - leftUsed - rightUsed).coerceAtLeast(0)
        val titlePlaceable = measurables.first { it.layoutId == "title" }
            .measure(Constraints(maxWidth = titleMaxW, maxHeight = barH))

        layout(barW, barH) {
            leftPlaceable?.placeRelative(0, (barH - leftPlaceable.height) / 2)
            rightPlaceable?.placeRelative(barW - rightPlaceable.width, (barH - rightPlaceable.height) / 2)

            val desiredX = (barW - titlePlaceable.width) / 2
            val minX = leftUsed
            val maxX = (barW - rightUsed - titlePlaceable.width).coerceAtLeast(minX)
            val titleX = desiredX.coerceIn(minX, maxX)
            titlePlaceable.placeRelative(titleX, (barH - titlePlaceable.height) / 2)
        }
    }
}

@Composable
fun Ios5BarButtonText(text: String) {
    val shadowY = with(LocalDensity.current) { -0.5.dp.toPx() }
    Text(
        text,
        color = Color.White,
        fontSize = Ios5Type.BarButton,
        fontWeight = FontWeight.Bold,
        fontFamily = Ios5Sans,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            shadow = Shadow(
                color = Color.Black.copy(alpha = 0.60f),
                offset = Offset(0f, shadowY),
            ),
        ),
    )
}

private data class BarButtonPalette(
    val fill: Brush,
    val border: Brush,
    val highlightAlpha: Float,
)

private fun barButtonPalette(dark: Boolean, pressed: Boolean, tint: Ios5Tint?): BarButtonPalette = when {
    tint != null -> BarButtonPalette(
        fill = if (pressed) tint.active else tint.button,
        border = androidx.compose.ui.graphics.SolidColor(tint.primary),
        highlightAlpha = if (pressed) 0.10f else 0.20f,
    )
    dark && pressed -> BarButtonPalette(
        fill = Ios5Colors.barButtonDarkPressedBrush,
        border = Ios5Colors.barButtonDarkBorderBrush,
        highlightAlpha = 0.16f,
    )
    dark -> BarButtonPalette(
        fill = Ios5Colors.barButtonDarkBrush,
        border = Ios5Colors.barButtonDarkBorderBrush,
        highlightAlpha = 0.22f,
    )
    pressed -> BarButtonPalette(
        fill = Ios5Colors.barButtonPressedBrush,
        border = Ios5Colors.barButtonBorderBrush,
        highlightAlpha = 0.35f,
    )
    else -> BarButtonPalette(
        fill = Ios5Colors.barButtonBrush,
        border = Ios5Colors.barButtonBorderBrush,
        highlightAlpha = 0.48f,
    )
}

/**
 * PSD Layer 545 箭头返回按钮矢量轮廓：
 * 左侧尖角宽约 25.09px@2x，右侧圆角 R5（10px@2x），形体高度 58.03px@2x（29dp）。
 */
private fun buildIos5BackPath(width: Float, height: Float): Path {
    val s = height / 58.03f
    val r = (10f * s).coerceAtMost(width * 0.4f)
    val startX = (25.09f * s).coerceAtMost(width - r)
    val endFlatX = (25.26f * s).coerceAtMost(width - r)
    return Path().apply {
        moveTo(startX, 0f)
        lineTo(width - r, 0f)
        cubicTo(width - r + 5.52f * s, 0f, width, 4.48f * s, width, r)
        lineTo(width, height - r)
        cubicTo(width, height - r + 5.53f * s, width - r + 5.52f * s, height, width - r, height)
        lineTo(endFlatX, height)
        cubicTo(
            (23.76f * s).coerceAtMost(endFlatX),
            height,
            (21.43f * s).coerceAtMost(endFlatX),
            height - 1.31f * s,
            (17.10f * s).coerceAtMost(endFlatX),
            height - 6.33f * s,
        )
        lineTo(0f, height * 0.5f)
        lineTo((15.26f * s).coerceAtMost(startX), 8.33f * s)
        cubicTo(
            (20.93f * s).coerceAtMost(startX),
            0.65f * s,
            (23.93f * s).coerceAtMost(startX),
            0f,
            startX,
            0f,
        )
        close()
    }
}

private val Ios5BackButtonShape = GenericShape { size, _ ->
    addPath(buildIos5BackPath(size.width, size.height))
}

/**
 * PSD 1:1 复刻的 iOS5 尖角返回按钮：含底部白高光外描、4 段蓝灰光泽渐变、顶部/斜边内阴影及内边框。
 *
 * [iconOnly] 时不再显示文字，只在同样的尖角键里画一个白色左箭头（播放页用），
 * 按钮形状、高光和边框保持不变。
 */
@Composable
fun Ios5BackButton(
    label: String = "",
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dark: Boolean = false,
    iconOnly: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val palette = barButtonPalette(dark, pressed, LocalIos5Tint.current)
    Box(
        modifier = modifier
            .height(Ios5Dimens.BarButtonOuterHeight)
            .defaultMinSize(minWidth = 50.dp)
            .drawBehind {
                val shapeH = (size.height - 1.dp.toPx()).coerceAtLeast(1f)
                val path = buildIos5BackPath(size.width, shapeH)
                val highlightY = 0.75.dp.toPx()
                translate(top = highlightY) {
                    drawPath(path, Color.White.copy(alpha = palette.highlightAlpha))
                }
                clipPath(path) {
                    drawRect(brush = palette.fill, size = Size(size.width, shapeH))
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.40f),
                            0.11f to Color.Black.copy(alpha = 0.10f),
                            0.22f to Color.Transparent,
                            startY = 0f,
                            endY = shapeH,
                        ),
                        size = Size(size.width, shapeH),
                    )
                    translate(top = 1.dp.toPx()) {
                        drawPath(
                            path = path,
                            color = Color.Black.copy(alpha = 0.35f),
                            style = Stroke(width = 1.5.dp.toPx()),
                        )
                    }
                    drawPath(
                        path = path,
                        brush = palette.border,
                        style = Stroke(width = 1.8.dp.toPx()),
                    )
                }
            },
        contentAlignment = Alignment.TopStart,
    ) {
        Box(
            Modifier.height(Ios5Dimens.BarButtonHeight)
                .defaultMinSize(minWidth = 50.dp)
                .clip(Ios5BackButtonShape)
                .then(
                    if (iconOnly) Modifier.semantics { contentDescription = "返回" } else Modifier
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(
                    // 图标模式左右对称，箭头在整枚按钮里居中（含左侧尖角）
                    start = if (iconOnly) 6.dp else 15.dp,
                    end = if (iconOnly) 6.dp else 9.dp,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (iconOnly) Ios5BackArrow() else Ios5BarButtonText(label)
        }
    }
}

/** 粗杆左箭头（白色填充）：杆高约 40%，尖头占左侧 46%，和 PSD 里的返回箭头同比例。 */
@Composable
private fun Ios5BackArrow(
    tint: Color = Color.White,
    width: Dp = 18.dp,
    height: Dp = 15.dp,
) {
    Canvas(Modifier.size(width, height)) {
        val w = size.width
        val h = size.height
        val headW = w * 0.46f
        val shaftTop = h * 0.30f
        val shaftBottom = h * 0.70f
        val path = Path().apply {
            moveTo(0f, h * 0.5f)
            lineTo(headW, 0f)
            lineTo(headW, shaftTop)
            lineTo(w, shaftTop)
            lineTo(w, shaftBottom)
            lineTo(headW, shaftBottom)
            lineTo(headW, h)
            close()
        }
        drawPath(path, tint)
        // 细描边让转角略圆，避免小尺寸下箭头边缘发毛
        drawPath(
            path = path,
            color = tint,
            style = Stroke(width = 1.dp.toPx(), join = StrokeJoin.Round),
        )
    }
}

/** Grey-blue glossy key used for search / action in the bar (PSD Layer 541). */
@Composable
fun Ios5BarKey(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    dark: Boolean = false,
    horizontalPadding: Dp = 10.dp,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val palette = barButtonPalette(dark, pressed, LocalIos5Tint.current)
    val shape = RoundedCornerShape(Ios5Dimens.CornerButton)
    Box(
        modifier = modifier
            .height(Ios5Dimens.BarButtonOuterHeight)
            .drawBehind {
                val shapeH = (size.height - 1.dp.toPx()).coerceAtLeast(1f)
                val r = Ios5Dimens.CornerButton.toPx()
                val path = Path().apply {
                    addRoundRect(RoundRect(0f, 0f, size.width, shapeH, CornerRadius(r, r)))
                }
                translate(top = 0.75.dp.toPx()) {
                    drawPath(path, Color.White.copy(alpha = palette.highlightAlpha))
                }
                clipPath(path) {
                    drawRect(brush = palette.fill, size = Size(size.width, shapeH))
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.40f),
                            0.11f to Color.Black.copy(alpha = 0.10f),
                            0.22f to Color.Transparent,
                            startY = 0f,
                            endY = shapeH,
                        ),
                        size = Size(size.width, shapeH),
                    )
                    drawPath(
                        path = path,
                        brush = palette.border,
                        style = Stroke(width = 1.8.dp.toPx()),
                    )
                }
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            Modifier.height(Ios5Dimens.BarButtonHeight)
                .clip(shape)
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(horizontal = horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            content = content,
        )
    }
}

private val coverFlowTab = Ios5Tab("cover_flow", "Cover Flow")
private val coverFlowTabs = ios5Tabs.take(1) + coverFlowTab + ios5Tabs.drop(1)

/** Icon painted with a vertical gradient (iOS5 tab glyphs). */
@Composable
fun Ios5GradientIcon(
    icon: ImageVector,
    contentDescription: String?,
    top: Color,
    bottom: Color,
    size: Dp,
) {
    Box(
        Modifier.size(size)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(brush = Brush.verticalGradient(0f to top, 1f to bottom), blendMode = BlendMode.SrcIn)
            },
    ) {
        Icon(icon, contentDescription, tint = Color.Black, modifier = Modifier.fillMaxSize())
    }
}

/**
 * Opaque iOS5 tab bar (PSD 644x101, 49pt). Solid gradient drawn into the system
 * nav area; icons use the PSD grey / blue gradients.
 */
@Composable
fun Ios5TabBar(
    currentRoute: String?,
    onNavigate: (String) -> Unit,
    showTopDivider: Boolean = true,
    microphoneOnLeft: Boolean = false,
    onOpenCoverFlow: (() -> Unit)? = null,
) {
    val tabs = if (onOpenCoverFlow == null) ios5Tabs else coverFlowTabs
    // The portrait strip shares its width with the central Siri button.
    val glyphHeight = when {
        microphoneOnLeft -> 28.dp
        LocalConfiguration.current.screenWidthDp < 360 -> 22.dp
        else -> 24.dp
    }
    Column(Modifier.fillMaxWidth()) {
        if (showTopDivider) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.35f)))
        }
        Row(
            Modifier.fillMaxWidth().height(Ios5Dimens.TabHeight).background(Ios5Colors.tabBrush)
                .absolutePadding(left = if (microphoneOnLeft) SiriButtonLeftMargin + SiriButtonSize else 0.dp),
        ) {
            tabs.forEachIndexed { index, tab ->
                if (!microphoneOnLeft && index == tabs.size / 2) {
                    Spacer(Modifier.width(SiriButtonSize))
                }
                val selected = currentRoute == tab.route
                Box(
                    Modifier.weight(1f).fillMaxSize()
                        .drawBehind {
                            if (selected) {
                                val ix = 3.dp.toPx()
                                val iy = 2.dp.toPx()
                                drawRoundRect(
                                    color = Color.White.copy(alpha = 0.16f),
                                    topLeft = Offset(ix, iy),
                                    size = Size(size.width - ix * 2, size.height - iy * 2),
                                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(5.dp.toPx()),
                                )
                            }
                        }
                        .selectable(selected = selected, role = androidx.compose.ui.semantics.Role.Tab) {
                            if (tab.route == coverFlowTab.route) onOpenCoverFlow?.invoke()
                            else onNavigate(tab.route)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Ios5TabGlyph(tab.route, selected, glyphHeight)
                        Spacer(Modifier.height(if (microphoneOnLeft) 2.dp else 4.dp))
                        Text(
                            tab.label,
                            fontSize = Ios5Type.TabLabel,
                            lineHeight = 12.sp,
                            maxLines = 1,
                            fontFamily = Ios5Sans,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) Color.White else Ios5Colors.TabLabelOff,
                            style = androidx.compose.ui.text.TextStyle(
                                shadow = androidx.compose.ui.graphics.Shadow(
                                    color = Color.Black.copy(alpha = 0.75f),
                                    offset = Offset(0f, 1f),
                                ),
                            ),
                        )
                    }
                }
            }
        }
    }
}

/** Rounded grouped list card (PSD "Tables"): #F7F7F7 fill, 1px #ABABAB keyline. */
@Composable
fun Ios5Group(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.fillMaxWidth()
            .shadow(1.dp, RoundedCornerShape(Ios5Dimens.CornerGroup))
            .clip(RoundedCornerShape(Ios5Dimens.CornerGroup))
            .background(LocalIos5Tint.current?.surface ?: Ios5Colors.CellBg)
            .border(1.dp, LocalIos5Tint.current?.divider ?: Ios5Colors.CellDivider, RoundedCornerShape(Ios5Dimens.CornerGroup)),
        content = content,
    )
}

@Composable
fun Ios5SectionTitle(text: String) {
    Text(
        text,
        color = LocalIos5Tint.current?.primary ?: Ios5Colors.TableHeaderInk,
        fontSize = Ios5Type.SectionTitle,
        fontWeight = FontWeight.Bold,
        fontFamily = Ios5Sans,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        style = androidx.compose.ui.text.TextStyle(
            shadow = androidx.compose.ui.graphics.Shadow(
                color = Color.White.copy(alpha = 0.85f),
                offset = Offset(0f, 1f),
            ),
        ),
    )
}

/**
 * 可折叠的二级分组标题：整行可点，右侧带数量与展开/收起箭头。
 * 收起时只留标题，展开后由调用方把子项追加到列表里。
 */
@Composable
fun Ios5CollapsibleSectionTitle(
    text: String,
    expanded: Boolean,
    count: String = "",
    onToggle: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(start = 20.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            color = LocalIos5Tint.current?.primary ?: Ios5Colors.TableHeaderInk,
            fontSize = Ios5Type.SectionTitle,
            fontWeight = FontWeight.Bold,
            fontFamily = Ios5Sans,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
            style = androidx.compose.ui.text.TextStyle(
                shadow = androidx.compose.ui.graphics.Shadow(
                    color = Color.White.copy(alpha = 0.85f),
                    offset = Offset(0f, 1f),
                ),
            ),
        )
        if (count.isNotBlank()) {
            Text(
                count,
                color = LocalIos5Tint.current?.primary ?: Ios5Colors.TableHeaderInk,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = Ios5Sans,
            )
            Spacer(Modifier.width(6.dp))
        }
        Icon(
            if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = if (expanded) "收起" else "展开",
            tint = LocalIos5Tint.current?.primary ?: Ios5Colors.TableHeaderInk,
            modifier = Modifier.size(20.dp),
        )
    }
}

data class Ios5HeaderAction(
    val text: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
    val danger: Boolean = false,
    val enabled: Boolean = true,
)

/**
 * 分组标题行：左侧标题，右侧一排浅色小按钮。
 */
@Composable
fun Ios5ActionsHeader(
    title: String,
    actions: List<Ios5HeaderAction>,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            color = LocalIos5Tint.current?.primary ?: Ios5Colors.TableHeaderInk,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
            style = androidx.compose.ui.text.TextStyle(
                shadow = androidx.compose.ui.graphics.Shadow(
                    color = Color.White.copy(alpha = 0.85f),
                    offset = Offset(0f, 1f),
                ),
            ),
        )
        actions.forEachIndexed { i, a ->
            if (i > 0) Spacer(Modifier.width(8.dp))
            Ios5MiniButton(text = a.text, icon = a.icon, onClick = a.onClick, danger = a.danger, enabled = a.enabled)
        }
    }
}

/** Compact light gloss key used in group headers. */
@Composable
fun Ios5MiniButton(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
    val ink = if (danger) Color(0xFFC03232) else Color(0xFF3E444D)
    val shape = RoundedCornerShape(6.dp)
    Row(
        Modifier.clip(shape)
            .background(
                Brush.verticalGradient(
                    0f to Color.White,
                    0.48f to Color(0xFFEAECEF),
                    0.50f to Color(0xFFD0D4DB),
                    1f to Color(0xFFE0E3E7),
                ),
            )
            .border(1.dp, Color(0xFF9AA0A8), shape)
            .alpha(if (enabled) 1f else 0.45f)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = ink, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(text, color = ink, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** Grey disclosure chevron with square ends and a 3pt stroke. */
@Composable
fun Ios5Chevron(modifier: Modifier = Modifier, color: Color = Ios5Colors.Chevron) {
    Canvas(modifier.size(width = 10.dp, height = 13.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 3.dp.toPx()
        drawPath(
            Path().apply {
                moveTo(w * 0.15f, h * 0.08f)
                lineTo(w * 0.85f, h * 0.5f)
                lineTo(w * 0.15f, h * 0.92f)
            },
            color = color,
            style = Stroke(width = stroke),
        )
    }
}

/** A row inside an [Ios5Group]. Pass null for a read-only row without a disclosure arrow. */
@Composable
fun Ios5Cell(
    title: String,
    subtitle: String = "",
    count: String = "",
    showChevron: Boolean = true,
    onClick: (() -> Unit)?,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    titleMaxLines: Int = 1,
    subtitleMaxLines: Int = 1,
) {
    val available = LocalRemoteAvailable.current
    val interaction = remember { MutableInteractionSource() }
    val currentPageId = LocalCurrentPageId.current
    var destination by remember { mutableStateOf<String?>(null) }
    val pressedHighlight = cellHighlight(interaction)
    val highlight = if (destination != null && destination == currentPageId?.invoke()) 1f else pressedHighlight
    val selection = LocalIos5Tint.current?.active ?: cellSelection
    fun ink(color: Color) = androidx.compose.ui.graphics.lerp(color, Color.White, highlight)
    val clickModifier = if (onClick == null) Modifier else {
        Modifier.clickable(interaction, indication = null, enabled = available) {
            val before = currentPageId?.invoke()
            onClick()
            destination = currentPageId?.invoke()?.takeIf { it != before }
        }
    }
    ScaledListText {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = Ios5Dimens.CellHeight)
                .drawBehind { if (highlight > 0f) drawRect(selection, alpha = highlight) }
                .alpha(if (available) 1f else 0.45f)
                .then(clickModifier)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leading?.invoke()
            if (leading != null) Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                // iOS5 列表主标题统一粗体（cell textLabel = Helvetica-Bold）
                Text(
                    title,
                    color = ink(LocalIos5Tint.current?.primary ?: Ios5Colors.TextPrimary),
                    fontSize = Ios5Type.CellTitle, lineHeight = 21.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = Ios5Sans,
                    maxLines = titleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        color = ink(LocalIos5Tint.current?.secondary ?: Ios5Colors.TextSecondary),
                        fontSize = Ios5Type.CellDetail, lineHeight = 18.sp,
                        fontFamily = Ios5Sans,
                        maxLines = subtitleMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (count.isNotBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(count, color = ink(LocalIos5Tint.current?.accent ?: Ios5Colors.IosBlue), fontSize = Ios5Type.CellTitle, fontFamily = Ios5Sans)
                if (showChevron && onClick != null) Spacer(Modifier.width(6.dp))
            }
            trailing?.invoke()
            if (showChevron && onClick != null) Ios5Chevron(color = ink(Ios5Colors.Chevron))
        }
    }
}

/**
 * 音乐元数据行：标题/副标题走懒翻译。设置页仍用 [Ios5Cell]，不会被误翻。
 */
@Composable
fun Ios5MusicCell(
    title: String,
    subtitle: String = "",
    count: String = "",
    showChevron: Boolean = true,
    onClick: () -> Unit,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    titleMaxLines: Int = 1,
) {
    Ios5Cell(
        title = translatedText(title),
        subtitle = translatedText(subtitle),
        count = count,
        showChevron = showChevron,
        onClick = onClick,
        leading = leading,
        trailing = trailing,
        titleMaxLines = titleMaxLines,
    )
}

/**
 * 集合行右侧的骰子：点击直接在这个集合里开始随机阅读。
 * 点数是随机的（每次进入组合/行被回收重建时重新掷）。
 */
@Composable
fun Ios5DiceButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val face = remember { Random.nextInt(1, 7) }
    Box(
        modifier
            .size(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val tint = LocalIos5Tint.current?.accent ?: Ios5Colors.IosBlue
        Canvas(Modifier.size(21.dp)) {
            val side = size.minDimension
            val stroke = side * 0.09f
            val corner = side * 0.2f
            drawRoundRect(
                color = tint,
                topLeft = Offset(stroke / 2, stroke / 2),
                size = Size(side - stroke, side - stroke),
                cornerRadius = CornerRadius(corner, corner),
                style = Stroke(width = stroke),
            )
            val pipR = side * 0.075f
            fun pip(x: Float, y: Float) {
                drawCircle(tint, radius = pipR, center = Offset(side * x, side * y))
            }
            val q1 = 0.28f
            val q2 = 0.5f
            val q3 = 0.72f
            when (face) {
                1 -> pip(q2, q2)
                2 -> { pip(q1, q1); pip(q3, q3) }
                3 -> { pip(q1, q1); pip(q2, q2); pip(q3, q3) }
                4 -> { pip(q1, q1); pip(q3, q1); pip(q1, q3); pip(q3, q3) }
                5 -> { pip(q1, q1); pip(q3, q1); pip(q2, q2); pip(q1, q3); pip(q3, q3) }
                else -> {
                    pip(q1, q1); pip(q3, q1)
                    pip(q1, q2); pip(q3, q2)
                    pip(q1, q3); pip(q3, q3)
                }
            }
        }
    }
}

/** 集合行右侧：书数在上、骰子在下。 */
@Composable
fun Ios5RandomCollectionTrailing(
    count: Int,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "$count",
            color = LocalIos5Tint.current?.secondary ?: Ios5Colors.TextSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
        Ios5DiceButton(onClick = onClick)
    }
}

@Composable
fun Ios5CellDivider(startInset: Dp = 0.dp) {
    Box(Modifier.fillMaxWidth().padding(start = startInset).height(1.dp).background(LocalIos5Tint.current?.divider ?: Ios5Colors.CellDivider))
}

/**
 * Per-row card chrome for virtualized grouped lists.
 */
private fun Modifier.ios5RowChrome(isFirst: Boolean, isLast: Boolean, tint: Ios5Tint?): Modifier {
    val shape = RoundedCornerShape(
        topStart = if (isFirst) Ios5Dimens.CornerGroup else 0.dp,
        topEnd = if (isFirst) Ios5Dimens.CornerGroup else 0.dp,
        bottomStart = if (isLast) Ios5Dimens.CornerGroup else 0.dp,
        bottomEnd = if (isLast) Ios5Dimens.CornerGroup else 0.dp,
    )
    return this
        .clip(shape)
        .background(tint?.surface ?: Ios5Colors.CellBg)
        .drawWithContent {
            drawContent()
            val stroke = 1.dp.toPx()
            val r = Ios5Dimens.CornerGroup.toPx()
            val c = tint?.divider ?: Ios5Colors.CellDivider
            val top = if (isFirst) r else 0f
            val bottom = if (isLast) size.height - r else size.height
            drawLine(c, Offset(stroke / 2, top), Offset(stroke / 2, bottom), stroke)
            drawLine(c, Offset(size.width - stroke / 2, top), Offset(size.width - stroke / 2, bottom), stroke)
            if (isFirst) {
                drawLine(c, Offset(r, stroke / 2), Offset(size.width - r, stroke / 2), stroke)
                drawArc(c, 180f, 90f, false, Offset(0f, 0f), Size(r * 2, r * 2), style = Stroke(stroke))
                drawArc(c, 270f, 90f, false, Offset(size.width - r * 2, 0f), Size(r * 2, r * 2), style = Stroke(stroke))
            }
            if (isLast) {
                val y = size.height - stroke / 2
                drawLine(c, Offset(r, y), Offset(size.width - r, y), stroke)
                drawArc(c, 90f, 90f, false, Offset(0f, size.height - r * 2), Size(r * 2, r * 2), style = Stroke(stroke))
                drawArc(c, 0f, 90f, false, Offset(size.width - r * 2, size.height - r * 2), Size(r * 2, r * 2), style = Stroke(stroke))
            }
        }
}

/**
 * Virtualized grouped rows: same look as [Ios5Group], each row its own lazy item.
 */
fun <T> LazyListScope.ios5Rows(
    data: List<T>,
    key: ((T) -> Any)? = null,
    dividers: Boolean = true,
    topInset: Dp = 0.dp,
    bottomInset: Dp = 0.dp,
    row: @Composable (index: Int, item: T) -> Unit,
) {
    items(data.size, key = key?.let { k -> { i: Int -> k(data[i]) } }) { i ->
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                .then(if (i == 0 && topInset > 0.dp) Modifier.padding(top = topInset) else Modifier)
                .then(if (i == data.size - 1 && bottomInset > 0.dp) Modifier.padding(bottom = bottomInset) else Modifier)
                .ios5RowChrome(isFirst = i == 0, isLast = i == data.size - 1, tint = LocalIos5Tint.current),
        ) {
            if (dividers && i > 0) Ios5CellDivider()
            row(i, data[i])
        }
    }
}

/** Glossy blue iOS5 button (PSD "Button (Blue)" 61x30.5pt, R5). */
@Composable
fun Ios5GlossButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    Ios5SmallButton(text = text, onClick = onClick, modifier = modifier, icon = icon, tone = Ios5ButtonTone.Blue)
}

enum class Ios5ButtonTone { Blue, Grey, Red, Black }

/**
 * Standard glossy iOS5 button, 30pt tall, R5. Gradient + white outer glow +
 * black 2px inset shadow, exactly as the PSD bar/standard buttons.
 */
@Composable
fun Ios5SmallButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    tone: Ios5ButtonTone = Ios5ButtonTone.Grey,
    /** 自定义前置图标（例如投屏遥控器的 < > 手绘 chevron）。 */
    leading: (@Composable () -> Unit)? = null,
) {
    val brush = when (tone) {
        Ios5ButtonTone.Blue -> LocalIos5Tint.current?.active ?: Ios5Colors.buttonBlueBrush
        Ios5ButtonTone.Grey -> LocalIos5Tint.current?.button ?: Ios5Colors.buttonGreyBrush
        Ios5ButtonTone.Red -> LocalIos5Tint.current?.destructive ?: Ios5Colors.buttonRedBrush
        Ios5ButtonTone.Black -> Ios5Colors.buttonBlackBrush
    }
    val shape = RoundedCornerShape(Ios5Dimens.CornerButton)
    Row(
        modifier.height(Ios5Dimens.BarButtonHeight)
            .clip(shape)
            .background(brush)
            .border(1.dp, Color.Black.copy(alpha = 0.45f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (leading != null) {
            leading()
        }
        if (icon != null) {
            Icon(icon, null, tint = Color.White, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
        }
        if (text.isNotEmpty()) {
            Text(
                text,
                color = Color.White,
                fontSize = Ios5Type.Button,
                fontWeight = FontWeight.Bold,
                fontFamily = Ios5Sans,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = androidx.compose.ui.text.TextStyle(
                    shadow = androidx.compose.ui.graphics.Shadow(
                        color = Color.Black.copy(alpha = 0.6f),
                        offset = Offset(0f, 1f),
                    ),
                ),
            )
        }
    }
}

enum class Ios5LargeTone { Light, Dark, Green, Red }

/** Large iOS5 action button (PSD 558x93 @2x = 279x46.5pt), R10 with #464951 edge. */
@Composable
fun Ios5LargeButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tone: Ios5LargeTone = Ios5LargeTone.Light,
) {
    val brush = when (tone) {
        Ios5LargeTone.Light -> Ios5Colors.largeLightBrush
        Ios5LargeTone.Dark -> Ios5Colors.largeDarkBrush
        Ios5LargeTone.Green -> Ios5Colors.largeGreenBrush
        Ios5LargeTone.Red -> Ios5Colors.largeRedBrush
    }
    val ink = when (tone) {
        Ios5LargeTone.Light -> Color.Black
        else -> Color.White
    }
    val shape = RoundedCornerShape(Ios5Dimens.CornerLarge)
    Box(
        modifier.fillMaxWidth().height(46.dp)
            .clip(shape)
            .background(Ios5Colors.LargeEdge)
            .padding(3.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(brush)
            .border(1.dp, Ios5Colors.LargeEdge, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = ink,
            fontSize = Ios5Type.LargeButton,
            fontWeight = FontWeight.Bold,
            fontFamily = Ios5Sans,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = androidx.compose.ui.text.TextStyle(
                shadow = androidx.compose.ui.graphics.Shadow(
                    color = if (ink == Color.Black) Color.White.copy(alpha = 0.4f) else Color.Black.copy(alpha = 0.4f),
                    offset = Offset(0f, 1f),
                ),
            ),
        )
    }
}

/** iOS5 grey search bar (PSD 644x91): silver bar + white pill field. */
@Composable
fun Ios5SearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "搜索",
) {
    val tint = LocalIos5Tint.current
    Row(
        modifier.fillMaxWidth().background(tint?.search ?: Ios5Colors.greyBarBrush)
            .drawBehind {
                drawLine(tint?.divider ?: Color(0xFF96A4AF), Offset(0f, size.height), Offset(size.width, size.height), 2.dp.toPx())
            }.padding(horizontal = 7.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).height(31.dp)
                .clip(RoundedCornerShape(Ios5Dimens.CornerSearchField))
                .background(tint?.surface ?: Color.White)
                .drawBehind {
                    // inner top shadow, as in the PSD field
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.18f),
                            0.17f to Color.Transparent,
                        ),
                    )
                }
                .border(0.5.dp, Color(0x50838A92), RoundedCornerShape(Ios5Dimens.CornerSearchField))
                .padding(start = 8.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Search, null, tint = tint?.secondary ?: Ios5Colors.SearchIcon, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            androidx.compose.foundation.text.BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(
                    color = tint?.primary ?: Color.Black,
                    fontSize = Ios5Type.Search,
                    fontFamily = Ios5Sans,
                ),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(tint?.accent ?: Ios5Colors.IosBlueBright),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    Box {
                        if (value.isEmpty()) {
                            Text(
                                placeholder,
                                color = tint?.secondary ?: Ios5Colors.SearchPlaceholder,
                                fontSize = Ios5Type.Search,
                                fontFamily = Ios5Sans,
                            )
                        }
                        inner()
                    }
                },
            )
            if (value.isNotEmpty()) {
                Box(
                    Modifier.size(31.dp).clickable { onValueChange("") },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Close, "清除搜索", tint = Color.White,
                        modifier = Modifier.size(20.dp).background(tint?.secondary ?: Color(0xFFAAAAAA), CircleShape).padding(2.dp),
                    )
                }
            }
        }
    }
}

/**
 * iOS5 alert dialog (PSD 554x301): navy panel, gloss top, two grey gradient keys.
 */
@Composable
fun Ios5AlertDialog(
    title: String,
    message: String,
    confirmText: String,
    onConfirm: () -> Unit,
    dismissText: String?,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: (@Composable () -> Unit)? = null,
) {
    val scale = remember { androidx.compose.animation.core.Animatable(0.78f) }
    LaunchedEffect(scale) {
        scale.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.48f, stiffness = 480f))
    }
    Box(
        modifier
            .width(276.dp)
            .graphicsLayer { scaleX = scale.value; scaleY = scale.value }
            .shadow(8.dp, RoundedCornerShape(Ios5Dimens.CornerDialog))
            .border(2.dp, Color(0xCCFFFFFF), RoundedCornerShape(Ios5Dimens.CornerDialog))
            .clip(RoundedCornerShape(Ios5Dimens.CornerDialog))
            .background(Ios5Colors.AlertBg)
            .drawBehind {
                // The alert highlight dips from 20pt at the rim to 30pt in the middle.
                val rim = 20.dp.toPx()
                val gloss = Path().apply {
                    lineTo(size.width, 0f)
                    lineTo(size.width, rim)
                    quadraticTo(size.width / 2f, rim * 2f, 0f, rim)
                    close()
                }
                drawPath(gloss, Brush.verticalGradient(
                    0f to Ios5Colors.AlertGlossTop, 1f to Color(0xFF303B59), endY = rim * 1.5f,
                ))
            },
    ) {
        Column(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 10.dp)) {
            Text(
                title,
                color = Color.White,
                fontSize = Ios5Type.AlertTitle,
                fontWeight = FontWeight.Bold,
                fontFamily = Ios5Sans,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                style = androidx.compose.ui.text.TextStyle(
                    shadow = Shadow(Color.Black.copy(alpha = 0.8f), Offset(0f, -1f)),
                ),
            )
            if (message.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    message,
                    color = Color.White,
                    fontSize = Ios5Type.AlertBody,
                    fontFamily = Ios5Sans,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    style = androidx.compose.ui.text.TextStyle(
                        shadow = androidx.compose.ui.graphics.Shadow(Color.Black.copy(alpha = 0.8f), Offset(0f, 1f)),
                    ),
                )
            }
            if (content != null) {
                Spacer(Modifier.height(12.dp))
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { content() }
            }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (dismissText != null) {
                    Ios5AlertKey(dismissText, Ios5Colors.alertCancelBrush, Modifier.weight(1f)) { onDismiss?.invoke() }
                    Spacer(Modifier.width(10.dp))
                }
                Ios5AlertKey(confirmText, Ios5Colors.alertOkBrush, Modifier.weight(1f), onConfirm)
            }
        }
    }
}

/** iOS5 confirm dialog with two keys (Cancel + OK). */
@Composable
fun Ios5ConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    cancelText: String = "取消",
) {
    Ios5AlertDialog(
        title = title,
        message = message,
        confirmText = confirmText,
        onConfirm = onConfirm,
        dismissText = cancelText,
        onDismiss = onCancel,
    )
}

/** iOS5 dialog with a single-line text input (create / rename). */
@Composable
fun Ios5ConfirmTextInput(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    placeholder: String = "",
    cancelText: String = "取消",
) {
    Ios5AlertDialog(
        title = title,
        message = "",
        confirmText = confirmText,
        onConfirm = onConfirm,
        dismissText = cancelText,
        onDismiss = onCancel,
        content = {
            Box(
                Modifier.fillMaxWidth().height(32.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color.White)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                androidx.compose.foundation.text.BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = Color.Black,
                        fontSize = Ios5Type.CellTitle,
                        fontFamily = Ios5Sans,
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(Ios5Colors.IosBlueBright),
                    modifier = Modifier.fillMaxWidth(),
                    decorationBox = { inner ->
                        Box {
                            if (value.isEmpty() && placeholder.isNotEmpty()) {
                                Text(placeholder, color = Ios5Colors.SearchPlaceholder, fontSize = 14.sp)
                            }
                            inner()
                        }
                    },
                )
            }
        },
    )
}

/** Modal host for iOS5 dialogs: transparent platform window + tap-outside scrim. */
@Composable
fun Ios5Dialog(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier.fillMaxSize()
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

@Composable
private fun Ios5AlertKey(text: String, brush: Brush, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Ios5Dimens.CornerButton)
    Box(
        modifier.height(40.dp).clip(shape).background(brush)
            .border(1.dp, Color.Black.copy(alpha = 0.5f), shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = Color.White,
            fontSize = Ios5Type.AlertButton,
            fontWeight = FontWeight.Bold,
            fontFamily = Ios5Sans,
            maxLines = 1,
            style = androidx.compose.ui.text.TextStyle(
                shadow = androidx.compose.ui.graphics.Shadow(Color.Black.copy(alpha = 0.8f), Offset(0f, 1f)),
            ),
        )
    }
}

/** iOS5 blue progress bar (PSD "loading bar (bottom)" base + progress). */
@Composable
fun Ios5ProgressBar(progress: Float, modifier: Modifier = Modifier) {
    BoxWithConstraints(
        modifier.fillMaxWidth().height(12.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(Ios5Colors.progressTrackBrush)
            .border(1.dp, Color(0xFF1D2B44), RoundedCornerShape(3.dp)),
    ) {
        val f = progress.coerceIn(0f, 1f)
        val fillW = maxWidth * f
        Box(
            Modifier.height(10.dp).width(fillW).padding(start = 1.dp, top = 1.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Ios5Colors.progressFillBrush),
        )
    }
}

/** iOS5 indeterminate loading bar (activity-style sliding fill). */
@Composable
fun Ios5IndeterminateBar(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "ios5indet")
    val x by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
        label = "ios5indetX",
    )
    BoxWithConstraints(
        modifier.fillMaxWidth().height(12.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(Ios5Colors.progressTrackBrush)
            .border(1.dp, Color(0xFF1D2B44), RoundedCornerShape(3.dp)),
    ) {
        val barW = maxWidth * 0.35f
        val start = (maxWidth + barW) * x - barW
        Box(
            Modifier.offset(x = start).height(10.dp).width(barW).padding(top = 1.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Ios5Colors.progressFillBrush),
        )
    }
}

/** Track row used across browse/detail/search lists. */
@Composable
fun Ios5SongRow(
    song: Song,
    isCurrent: Boolean,
    isPlaying: Boolean,
    showArtwork: Boolean = true,
    showSubtitle: Boolean = true,
    rowTitle: String = song.title,
    remote: Boolean = false,
    /** 远程曲目正在等待首批数据时，云图标显示的缓冲进度；null = 未在打开。 */
    openProgress: Float? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val remoteAvailable = LocalRemoteAvailable.current
    val display = if (showSubtitle) {
        translatedSong(song)
    } else {
        song.copy(title = translatedText(rowTitle))
    }
    val available = song.available && remoteAvailable
    val tap = remember { PlaybackTap() }
    val highlight = tap.highlight()
    fun ink(color: Color) = androidx.compose.ui.graphics.lerp(color, Color.White, highlight)
    ScaledListText {
        Row(
            modifier.fillMaxWidth()
                .audioActions(song.title, available, { tap.play(onClick) }, isSong = true, interaction = tap.interaction) { it.share(song) }
                .drawBehind { if (highlight > 0f) drawRect(cellSelection, alpha = highlight) }
                .alpha(if (available) 1f else 0.45f)
                .padding(horizontal = 12.dp, vertical = 5.dp)
                .heightIn(min = Ios5Dimens.CellHeight),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (remote) {
                androidx.compose.runtime.CompositionLocalProvider(
                    com.aurora.music.ui.components.LocalRemoteOpenProgress provides openProgress,
                ) {
                    com.aurora.music.ui.components.Ios5RemoteStatusIcon()
                }
                Spacer(Modifier.width(8.dp))
            }
            if (showArtwork) {
                Artwork(song.artworkUrl, song.accent, Modifier.size(42.dp))
                Spacer(Modifier.width(10.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    display.title.ifBlank { "未知曲目" },
                    color = ink(if (isCurrent) Ios5Colors.IosBlue else Ios5Colors.TextPrimary),
                    fontSize = Ios5SongTitleSize, lineHeight = 20.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = Ios5Sans,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showSubtitle) {
                    val sub = listOf(display.artist, display.album).filter { it.isNotBlank() }.joinToString(" — ")
                    if (sub.isNotBlank()) {
                        Text(sub, color = ink(Ios5Colors.TextSecondary), fontSize = 13.sp, lineHeight = 17.sp, fontFamily = Ios5Sans, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            if (isCurrent && isPlaying) {
                Text("▶", color = ink(Ios5Colors.IosBlue), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(6.dp))
            }
            Text(formatTime(song.durationSec), color = ink(Ios5Colors.TextSecondary), fontSize = Ios5SongDurationSize)
        }
    }
}

// A quick tap in a LazyColumn can deliver press and release in the same frame.
// Start the hold on a confirmed click so scrolling and long presses never trigger it.
private class PlaybackTap {
    val interaction = MutableInteractionSource()
    var token by mutableStateOf<Any?>(null)

    fun play(action: () -> Unit) {
        token = Any()
        action()
    }

    @Composable
    fun highlight(): Float {
        val tap = token
        if (tap != null) LaunchedEffect(tap) {
            kotlinx.coroutines.delay(140)
            if (token === tap) token = null
        }
        return cellHighlight(interaction, held = tap != null)
    }
}

@Composable
internal fun Ios5CompositionRow(
    title: String,
    hasCurrent: Boolean,
    open: Boolean,
    onPlay: () -> Unit,
    onToggle: () -> Unit,
    remote: Boolean = false,
    playable: Boolean = true,
) {
    val tap = remember { PlaybackTap() }
    val highlight = tap.highlight()
    fun ink(color: Color) = androidx.compose.ui.graphics.lerp(color, Color.White, highlight)
    ScaledListText {
        Row(
            Modifier.fillMaxWidth()
                .alpha(if (playable) 1f else 0.45f)
                .drawBehind { if (highlight > 0f) drawRect(cellSelection, alpha = highlight) }
                .clickable(tap.interaction, indication = null, enabled = playable) { tap.play(onPlay) }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (remote) {
                com.aurora.music.ui.components.Ios5RemoteStatusIcon()
                Spacer(Modifier.width(8.dp))
            }
            Text(
                translatedText(title),
                color = ink(if (hasCurrent) Ios5Colors.IosBlue else Ios5Colors.TextPrimary),
                fontFamily = Ios5Sans, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            Icon(
                if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                if (open) "收起" else "展开",
                tint = ink(Ios5Colors.TextSecondary),
                modifier = Modifier.size(40.dp).clip(RoundedCornerShape(20.dp))
                    .clickable(onClick = onToggle).padding(8.dp),
            )
        }
    }
}

@Composable
fun Ios5Loading() {
    Row(
        Modifier.fillMaxWidth().padding(32.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        Ios5Spinner(Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.browse_loading),
            color = LocalIos5Tint.current?.secondary ?: Ios5Colors.TextSecondary,
            fontSize = 14.sp,
        )
    }
}

/**
 * iOS5 滑杆（PSD youtube controls）：上下光泽分段蓝槽 + 白银槽 + 球面斜光镀铬旋钮。
 */
@Composable
fun Ios5Slider(
    value: Float,
    onValueChange: (Float) -> Unit,
    range: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    onValueChangeFinished: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    var dragFrac by remember { mutableFloatStateOf(0f) }
    val shown = if (dragging) {
        dragFrac * (range.endInclusive - range.start) + range.start
    } else {
        value
    }
    val frac = ((shown - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f)

    fun snap(v: Float): Float {
        if (steps <= 0) return v.coerceIn(range.start, range.endInclusive)
        val n = steps + 1
        val tick = ((v - range.start) / (range.endInclusive - range.start) * n).roundToInt().coerceIn(0, n)
        return range.start + (range.endInclusive - range.start) * tick / n
    }

    BoxWithConstraints(
        modifier.fillMaxWidth().height(if (compact) 24.dp else 30.dp),
    ) {
        val density = LocalDensity.current
        val thumbD = if (compact) 18.dp else Ios5Dimens.SliderThumb
        val trackH = if (compact) 8.dp else Ios5Dimens.SliderTrack
        val thumbPx = with(density) { thumbD.toPx() }
        val wPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val centerX = thumbPx / 2 + frac * (wPx - thumbPx)
        Box(
            Modifier.fillMaxSize()
                .pointerInput(range, steps, wPx) {
                    detectTapGestures { offset ->
                        val f = (offset.x / size.width).coerceIn(0f, 1f)
                        onValueChange(snap(range.start + (range.endInclusive - range.start) * f))
                        onValueChangeFinished()
                    }
                }
                .draggable(
                    state = rememberDraggableState { delta ->
                        val nf = (dragFrac + delta / wPx).coerceIn(0f, 1f)
                        dragFrac = nf
                        onValueChange(range.start + (range.endInclusive - range.start) * nf)
                    },
                    orientation = Orientation.Horizontal,
                    onDragStarted = {
                        dragging = true
                        dragFrac = frac
                    },
                    onDragStopped = {
                        dragging = false
                        val release = snap(range.start + (range.endInclusive - range.start) * dragFrac)
                        scope.launch {
                            onValueChange(release)
                            onValueChangeFinished()
                        }
                    },
                ),
        ) {
            // 槽：Canvas 高度必须严格等于 trackH，让 sliderTrackBrush / sliderFillBrush 的 0.50 光泽分界准确落在轨道正中
            Canvas(
                Modifier.align(Alignment.CenterStart)
                    .fillMaxWidth()
                    .height(trackH),
            ) {
                val r = size.height / 2f
                val pillPath = Path().apply {
                    addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(r, r)))
                }
                val borderStroke = 1.5.dp.toPx()
                clipPath(pillPath) {
                    drawRect(brush = Ios5Colors.sliderTrackBrush)
                    drawPath(
                        path = pillPath,
                        color = Color(0xFF8E8E8E).copy(alpha = 0.70f),
                        style = Stroke(width = borderStroke),
                    )
                    if (centerX > 1f) {
                        clipRect(right = centerX.coerceAtMost(size.width)) {
                            drawRect(brush = Ios5Colors.sliderFillBrush)
                            drawPath(
                                path = pillPath,
                                brush = Brush.verticalGradient(
                                    0f to Color(0xFF4E8AD5).copy(alpha = 0.65f),
                                    1f to Color(0xFF1A4E9E).copy(alpha = 0.65f),
                                ),
                                style = Stroke(width = borderStroke),
                            )
                        }
                    }
                }
            }
            // 圆钮：不用硬件 clip(CircleShape) / shadow() 以免在深色界面产生锯齿白边，改用离屏抗锯齿遮罩 + 解析径向阴影
            val thumbPad = if (compact) 3.dp else 4.dp
            val padPx = with(density) { thumbPad.toPx() }
            Box(
                Modifier.align(Alignment.CenterStart)
                    .offset { IntOffset((centerX - thumbPx / 2 - padPx).roundToInt(), 0) }
                    .size(thumbD + thumbPad * 2),
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    drawIos5SliderThumbOuter(radius = thumbPx / 2f, shadowSpread = padPx)
                }
                Canvas(
                    Modifier.fillMaxSize()
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
                ) {
                    drawIos5SliderThumbInner(radius = thumbPx / 2f)
                }
            }
        }
    }
}

private fun DrawScope.drawIos5SliderThumbOuter(radius: Float, shadowSpread: Float) {
    val shadowCenter = Offset(center.x, center.y + 0.375.dp.toPx())
    val shadowRadius = radius + shadowSpread * 0.5f
    val rimFrac = (radius / shadowRadius).coerceIn(0.5f, 0.95f)
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color.Black.copy(alpha = 0.24f),
            rimFrac to Color.Black.copy(alpha = 0.20f),
            (rimFrac + (1f - rimFrac) * 0.45f) to Color.Black.copy(alpha = 0.08f),
            1f to Color.Transparent,
            center = shadowCenter,
            radius = shadowRadius,
        ),
        center = shadowCenter,
        radius = shadowRadius,
    )
    drawCircle(
        brush = Brush.verticalGradient(
            0f to Color(0xFF9A9A9A),
            1f to Color(0xFF5C5C5C),
            startY = center.y - radius,
            endY = center.y + radius,
        ),
        radius = radius,
    )
    drawCircle(
        color = Color.Black.copy(alpha = 0.22f),
        radius = radius,
        style = Stroke(width = 0.5.dp.toPx()),
    )
}

private fun DrawScope.drawIos5SliderThumbInner(radius: Float) {
    val borderW = 0.85.dp.toPx()
    val innerR = (radius - borderW).coerceAtLeast(1f)
    val r = innerR
    val cx = center.x
    val cy = center.y

    // 1) 上半部白瓷球面径向底色，同时建立离屏层的精确抗锯齿圆形 alpha 蒙版
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color(0xFFFCFCFC),
            0.55f to Color(0xFFF2F2F2),
            0.85f to Color(0xFFD4D4D4),
            1f to Color(0xFFB8B8B8),
            center = Offset(cx - 0.18f * r, cy - 0.22f * r),
            radius = 1.35f * r,
        ),
        radius = innerR,
    )

    // 2) 右下弧形镀铬反射区与柔和斜向暗折（通过 SrcAtop 严格限制在底圆 alpha 内）
    val startPt = Offset(cx - 0.85f * r, cy + 0.60f * r)
    val ctrlPt = Offset(cx - 0.08f * r, cy - 0.20f * r)
    val endPt = Offset(cx + 0.88f * r, cy - 0.45f * r)
    val lowerRightPath = Path().apply {
        moveTo(startPt.x, startPt.y)
        quadraticTo(ctrlPt.x, ctrlPt.y, endPt.x, endPt.y)
        lineTo(cx + 1.2f * r, cy - 0.45f * r)
        lineTo(cx + 1.2f * r, cy + 1.2f * r)
        lineTo(cx - 1.2f * r, cy + 1.2f * r)
        close()
    }
    val horizonCurve = Path().apply {
        moveTo(startPt.x, startPt.y)
        quadraticTo(ctrlPt.x, ctrlPt.y, endPt.x, endPt.y)
    }
    clipPath(lowerRightPath) {
        drawRect(
            brush = Brush.linearGradient(
                0f to Color(0xFF808080),
                0.18f to Color(0xFFA2A2A2),
                0.50f to Color(0xFFCCCCCC),
                0.78f to Color(0xFFF0F0F0),
                0.94f to Color(0xFFFAFAFA),
                1f to Color(0xFFDCDCDC),
                start = Offset(cx - 0.10f * r, cy - 0.18f * r),
                end = Offset(cx + 0.12f * r, cy + 0.88f * r),
            ),
            blendMode = BlendMode.SrcAtop,
        )
        drawPath(
            path = horizonCurve,
            brush = Brush.linearGradient(
                0f to Color(0xFF5A5A5A),
                1f to Color(0xFF929292),
                start = Offset(cx - 0.72f * r, cy + 0.55f * r),
                end = Offset(cx + 0.75f * r, cy - 0.38f * r),
            ),
            alpha = 0.72f,
            style = Stroke(width = r * 0.18f),
            blendMode = BlendMode.SrcAtop,
        )
        drawPath(
            path = horizonCurve,
            brush = Brush.linearGradient(
                0f to Color(0xFF4E4E4E),
                1f to Color(0xFF828282),
                start = Offset(cx - 0.72f * r, cy + 0.55f * r),
                end = Offset(cx + 0.75f * r, cy - 0.38f * r),
            ),
            alpha = 0.72f,
            style = Stroke(width = r * 0.07f),
            blendMode = BlendMode.SrcAtop,
        )
    }

    // 3) 内圈高光金属环
    val rimW = r * 0.14f
    drawCircle(
        brush = Brush.verticalGradient(
            0f to Color(0xFFEBEBEB).copy(alpha = 0.50f),
            1f to Color(0xFFD6D6D6).copy(alpha = 0.50f),
            startY = cy - r,
            endY = cy + r,
        ),
        radius = r - rimW / 2f,
        style = Stroke(width = rimW),
        blendMode = BlendMode.SrcAtop,
    )
}

@Composable
fun Ios5Empty(hint: String) {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(
            hint, color = LocalIos5Tint.current?.primary ?: Ios5Colors.TableHeaderInk, fontSize = 15.sp, textAlign = TextAlign.Center,
            style = TextStyle(shadow = Shadow(Color(0xCCFFFFFF), Offset(0f, 1f))),
        )
    }
}

@Composable
internal fun Ios5Notice(data: androidx.compose.material3.SnackbarData) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier.padding(horizontal = 24.dp)
            .shadow(4.dp, shape).clip(shape)
            .background(Ios5Colors.popoverBrush)
            .border(1.dp, Color(0x66000000), shape)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            data.visuals.message, color = Color.White, fontFamily = Ios5Sans,
            fontWeight = FontWeight.Bold, fontSize = 15.sp, textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f, fill = false),
        )
        data.visuals.actionLabel?.let { label ->
            Spacer(Modifier.width(12.dp))
            Ios5BarKey(onClick = data::performAction) { Ios5BarButtonText(label) }
        }
    }
}

internal val cellSelection = Brush.verticalGradient(
    0f to Color(0xFF058CFF), 1f to Color(0xFF015DE6),
)

@Composable
internal fun cellHighlight(interaction: MutableInteractionSource, held: Boolean = false): Float {
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val active = held || pressed || focused
    val strength by androidx.compose.animation.core.animateFloatAsState(
        if (active) 1f else 0f, tween(if (active) 0 else 180), label = "Cell highlight",
    )
    // Even a zero-duration tween can publish its value a frame after the play indicator.
    // Paint the confirmed tap immediately and keep the animation for the fade-out.
    return if (held) 1f else strength
}

/** Stepped twelve-spoke activity indicator. Only the draw phase reads the animation. */
@Composable
fun Ios5Spinner(
    modifier: Modifier = Modifier,
    color: Color = LocalIos5Tint.current?.secondary ?: Ios5Colors.TextSecondary,
    strokeWidth: Dp = 3.dp,
) {
    val phase = rememberInfiniteTransition(label = "Activity").animateFloat(
        initialValue = 0f, targetValue = 12f,
        animationSpec = infiniteRepeatable(tween(1000, easing = LinearEasing)),
        label = "Spoke",
    )
    Canvas(modifier.size(32.dp).progressSemantics()) {
        val radius = size.minDimension / 2f
        val stroke = minOf(strokeWidth.toPx(), radius * 0.22f)
        repeat(12) { i ->
            rotate(30f * (phase.value.toInt() - i)) {
                drawLine(
                    color.copy(alpha = color.alpha * (1f - i * 0.075f)),
                    Offset(center.x, center.y - radius * 0.51f),
                    Offset(center.x, center.y - radius + stroke / 2f),
                    strokeWidth = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round,
                )
            }
        }
    }
}

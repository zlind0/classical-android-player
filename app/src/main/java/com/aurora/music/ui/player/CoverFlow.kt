package com.aurora.music.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.aurora.music.data.AppContainer
import com.aurora.music.data.CoverFlowAlbum
import com.aurora.music.data.LibrarySource
import com.aurora.music.data.cast.RemoteDeviceLibrary
import com.aurora.music.data.coverFlowStartIndex
import com.aurora.music.data.loadCoverFlowAlbums
import com.aurora.music.model.Song
import com.aurora.music.ui.components.TrackArtwork
import com.aurora.music.ui.ios5.Ios5Sans
import com.aurora.music.ui.ios5.Ios5SongTitleSize
import com.aurora.music.ui.ios5.Ios5Spinner
import com.aurora.music.ui.ios5.ScaledListText
import com.aurora.music.ui.songtranslation.translatedText
import com.aurora.music.viewmodel.PlayerUiState
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class CoverFlowEntry(
    val source: LibrarySource,
    val remote: RemoteDeviceLibrary?,
    val song: Song?,
    // Zero denotes the horizontal Tab entry, which has no portrait transition.
    val quarterTurns: Int = 0,
)

@Composable
internal fun CoverFlow(
    entry: CoverFlowEntry,
    portrait: CoverFlowPortraitFrame,
    sideTransition: CoverFlowSideTransition?,
    exitProgress: Animatable<Float, AnimationVector1D>,
    container: AppContainer,
    player: PlayerUiState,
    onClose: () -> Unit,
    onPlay: (List<Song>, Int) -> Unit,
) {
    val context = LocalContext.current
    var library by remember(entry) { mutableStateOf<List<CoverFlowAlbum>?>(null) }
    var failed by remember(entry) { mutableStateOf(false) }
    var initialIndex by remember(entry) { mutableStateOf(-1) }
    var active by remember(entry) { mutableStateOf(0) }
    var target by remember(entry) { mutableFloatStateOf(0f) }
    val scroll = remember(entry) { Animatable(0f) }
    val position = scroll.asState()
    var flipped by remember { mutableStateOf(false) }
    var closing by remember(entry) { mutableStateOf(false) }
    var viewportCenter by remember { mutableStateOf(Offset.Zero) }
    val returningCard = closing && sideTransition != null && !sideTransition.flying && !library.isNullOrEmpty()

    LaunchedEffect(entry) {
        try {
            val loaded = loadCoverFlowAlbums(context.applicationContext, container, entry.source, entry.remote)
            val index = coverFlowStartIndex(loaded, entry.song)
            // Snap before publishing the cards so layout and hit-testing start at the same index.
            scroll.snapTo(index.toFloat())
            initialIndex = index
            active = index
            target = index.toFloat()
            library = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }

    var entrance by remember(entry) { mutableFloatStateOf(if (entry.quarterTurns == 0) 1f else 0f) }
    LaunchedEffect(entry, closing) {
        if (closing) {
            if (returningCard) {
                exitProgress.animateTo(1f, tween(460, easing = FastOutSlowInEasing))
            } else if (sideTransition != null && !failed && library?.isEmpty() != true) {
                // Reverse from the current frame even if Back interrupted the entrance.
                val duration = (460 * sideTransition.progress.value).roundToInt()
                sideTransition.progress.animateTo(0f, tween(duration, easing = LinearEasing))
            } else {
                // No side artwork or no album to return.
                exitProgress.animateTo(1f, tween(300))
            }
            onClose()
        } else if (sideTransition != null) {
            sideTransition.progress.animateTo(1f, tween(680, easing = LinearEasing))
        } else if (entry.quarterTurns != 0) {
            withFrameNanos { }
            animate(0f, 1f, animationSpec = tween(520, easing = FastOutSlowInEasing)) { value, _ ->
                entrance = value
            }
        }
    }
    val flip by animateFloatAsState(
        if (flipped) 180f else 0f,
        tween(360, easing = FastOutSlowInEasing),
        label = "coverFlowFlip",
    )
    // Motion's unit-mass spring uses k = 150 and c = 30.
    val scrollSpring = remember {
        spring<Float>(dampingRatio = 1.2247449f, stiffness = 150f, visibilityThreshold = 0.001f)
    }
    LaunchedEffect(scroll, closing) {
        if (closing) return@LaunchedEffect
        snapshotFlow { target }.collect { destination ->
            if (scroll.targetValue != destination) {
                launch { scroll.animateTo(destination, scrollSpring) }
            }
        }
    }
    fun back() {
        if (closing) return
        if (flipped) {
            flipped = false
            return
        }
        closing = true
    }
    BackHandler { back() }

    BoxWithConstraints(
        Modifier.fillMaxSize().clipToBounds()
            .onGloballyPositioned {
                viewportCenter = it.positionInRoot() + Offset(it.size.width / 2f, it.size.height / 2f)
            }
            .graphicsLayer { alpha = if (returningCard) 1f else 1f - exitProgress.value }
            .then(if (sideTransition == null) Modifier.background(Color.Black) else Modifier)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            ),
    ) {
        val density = LocalDensity.current
        val side = minOf(maxHeight * 0.683f, maxWidth * 0.78f, 400.dp)
        val centerGap = side * (250f / 400f)
        val dragStride = with(density) { (centerGap * 0.8f).toPx().coerceAtLeast(1f) }
        val cards = library.orEmpty()
        val lastIndex = cards.lastIndex.coerceAtLeast(0)
        // Depth order changes only when the scroll position crosses a whole or half index.
        val depthBucket by remember(position, lastIndex) {
            derivedStateOf {
                floor(position.value.coerceIn(0f, lastIndex.toFloat()) * 2f).toInt()
            }
        }
        val selected = ((depthBucket + 1) / 2).coerceAtMost(lastIndex)
        val flipShowsTracks by remember { derivedStateOf { flip >= 90f } }
        val flipAtRest by remember { derivedStateOf { flip == 0f } }
        val focused = cards.getOrNull(active)
        val showEntryCover = entrance < 1f && portrait.ready && entry.quarterTurns != 0
        val flying = sideTransition?.flying == true
        val sideOpacity = if (returningCard) 1f - exitProgress.value else sideTransition?.albumAlpha
            ?: ((entrance - 0.65f) / 0.35f).coerceIn(0f, 1f)

        val sidePx = with(density) { side.roundToPx().coerceAtLeast(1).toFloat() }
        val viewportWidth = with(density) { maxWidth.toPx() }
        val visibleDistance = CoverFlowProjection.visibleDistance(viewportWidth, sidePx)
        val radius = ceil(visibleDistance).toInt() + 1
        val start = (selected - radius).coerceAtLeast(0)
        val end = (selected + radius).coerceAtMost(cards.lastIndex)
        val tapCard = rememberUpdatedState<(Int) -> Unit> { index ->
            if (index == active && abs(index - position.value) < 0.02f) flipped = true
            else {
                active = index
                target = index.toFloat()
            }
        }
        val hitCard by rememberUpdatedState<(Offset, Offset) -> Int?> { point, center ->
            val local = point - center + Offset(sidePx / 2, sidePx / 2)
            val scrollPosition = position.value
            val projection = CoverFlowProjection(sidePx)
            (start..end).sortedBy { abs(it - scrollPosition) }.firstOrNull {
                val distance = it - scrollPosition
                abs(distance) <= visibleDistance && projection.contains(distance, local)
            }
        }
        val gesturesEnabled = cards.isNotEmpty() && flipAtRest && entrance == 1f && !flying && !closing

        Box(
            Modifier.fillMaxSize().pointerInput(gesturesEnabled, flipped, cards.size, dragStride, sidePx) {
                if (flipped) {
                    fun outsideCover(point: Offset): Boolean =
                        abs(point.x - size.width / 2f) > sidePx / 2f ||
                            abs(point.y - size.height / 2f) > sidePx / 2f

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (outsideCover(down.position)) {
                            val up = waitForUpOrCancellation()
                            if (up != null && outsideCover(up.position)) {
                                up.consume()
                                flipped = false
                            }
                        }
                    }
                    return@pointerInput
                }
                if (!gesturesEnabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val threshold = 3.dp.toPx()
                    var dragging = false
                    var previous = down.position
                    val history = ArrayDeque<Pair<Long, Float>>()
                    history.addLast(down.uptimeMillis to down.position.x)
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        if (!change.pressed) {
                            if (dragging) {
                                val last = history.last()
                                val first = history.first()
                                val elapsed = (last.first - first.first) / 1000f
                                val velocity = if (elapsed > 0f && change.uptimeMillis - last.first <= 100) {
                                    ((last.second - first.second) / elapsed).toDp().value
                                } else 0f
                                active = (target - velocity * 0.002f).roundToInt().coerceIn(0, cards.lastIndex)
                                target = active.toFloat()
                            } else {
                                hitCard(change.position, Offset(size.width / 2f, size.height / 2f))?.let(tapCard.value)
                            }
                            change.consume()
                            break
                        }
                        if (!dragging && abs(change.position.x - down.position.x) >= threshold) dragging = true
                        if (dragging) {
                            target -= (change.position.x - previous.x) / dragStride
                            previous = change.position
                            history.addLast(change.uptimeMillis to change.position.x)
                            while (history.size > 2 && change.uptimeMillis - history.elementAt(1).first >= 100) {
                                history.removeFirst()
                            }
                            change.consume()
                        }
                    }
                    if (dragging) target = active.toFloat()
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            for (index in start..end) {
                val album = cards[index]
                key(album.albumId, album.tracks.first().id) {
                    val centerCard = index == selected
                    val showingBack = centerCard && flipShowsTracks
                    val opacity = when {
                        centerCard && (showEntryCover || flying) -> 0f
                        centerCard -> 1f
                        else -> sideOpacity
                    }
                    val returning = centerCard && returningCard
                    val animationLayer = if (returning) {
                        Modifier.graphicsLayer {
                            val progress = exitProgress.value
                            val delta = sideTransition.sideCenter - viewportCenter
                            translationX = delta.x * progress
                            translationY = delta.y * progress
                            scaleX = 1f + (sideTransition.sideSize / sidePx - 1f) * progress
                            scaleY = scaleX
                            rotationY = flip
                            // Reveal the live sidebar only at the destination, even after a track change.
                            alpha = ((1f - progress) / 0.12f).coerceIn(0f, 1f)
                        }
                    } else if ((centerCard && !flipAtRest) || (opacity > 0f && opacity < 1f)) {
                        Modifier.graphicsLayer {
                            rotationY = if (centerCard) flip else 0f
                            alpha = opacity
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        }
                    } else {
                        Modifier
                    }
                    Box(
                        Modifier.zIndex(-abs(index - (depthBucket + 0.5f) / 2f)).size(side)
                            .then(animationLayer)
                            .drawWithCache {
                                val projection = CoverFlowProjection(sidePx)
                                onDrawWithContent {
                                    if (centerCard && flip != 0f && opacity > 0f) {
                                        drawContent()
                                    } else if (opacity > 0f) {
                                        val distance = (index - position.value) *
                                            (if (returning) 1f - exitProgress.value else 1f)
                                        if (abs(distance) <= visibleDistance) {
                                            val canvas = drawContext.canvas.nativeCanvas
                                            val checkpoint = canvas.save()
                                            canvas.concat(projection.matrix(distance))
                                            drawContent()
                                            canvas.restoreToCount(checkpoint)
                                        }
                                    }
                                }
                            },
                    ) {
                        if (showingBack) {
                            CoverFlowTracks(
                                album, entry, container, player, side,
                                Modifier.graphicsLayer { rotationY = 180f },
                                onPlay,
                            )
                        } else {
                            val shade = remember(index, position) {
                                derivedStateOf {
                                    abs(index - position.value).coerceAtMost(1f) * 0.20f
                                }
                            }
                            val onClick = remember(index, tapCard, gesturesEnabled) {
                                { if (gesturesEnabled) tapCard.value(index) }
                            }
                            CoverFlowArtwork(
                                album, side, sidePx.toInt(), shade, onClick,
                                entryArtwork = if (index == initialIndex) sideTransition?.layer else null,
                            )
                        }
                    }
                }
            }

            if (!flying && cards.isEmpty() && !showEntryCover && library == null && !failed) {
                val song = entry.song
                if (song != null) {
                    if (sideTransition == null) TrackArtwork(song, Modifier.size(side))
                    Ios5Spinner(
                        Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(12.dp).size(20.dp),
                        color = Color.White,
                        strokeWidth = 2.dp,
                    )
                } else {
                    Ios5Spinner(color = Color.White)
                }
            } else if (!flying && (library?.isEmpty() == true || failed)) {
                Text(if (failed) "无法载入资料库" else "当前资料库没有专辑", color = Color.White)
            }
        }
        if (flying || (library == null && !failed)) {
            sideTransition?.AnimateCover(sidePx)
        }
        if (showEntryCover) {
            with(density) {
                portrait.AnimateIntoLandscape(
                    entry.quarterTurns, entrance, side.toPx(), (maxHeight / 2).toPx(),
                )
            }
        }

        Box(Modifier.fillMaxSize().safeDrawingPadding().alpha(sideOpacity)) {
            IconButton(onClick = ::back, modifier = Modifier.align(Alignment.TopStart)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, if (flipped) "返回封面" else "关闭 Cover Flow", tint = Color.White)
            }
            val title = focused?.title ?: entry.song?.album.orEmpty()
            val artist = focused?.artist ?: entry.song?.artist.orEmpty()
            Column(
                Modifier.align(Alignment.BottomCenter).padding(horizontal = 48.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ScaledListText {
                    Text(
                        translatedText(artist),
                        color = Color.White,
                        fontSize = Ios5SongTitleSize,
                        fontFamily = Ios5Sans,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        translatedText(title),
                        color = Color.White,
                        fontSize = Ios5SongTitleSize,
                        fontFamily = Ios5Sans,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

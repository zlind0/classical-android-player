package com.aurora.music.ui.player

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Airplay
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.FormatListNumbered
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import com.aurora.music.ui.ios5.Ios5Spinner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.data.LibrarySource
import com.aurora.music.data.DrivingMode
import com.aurora.music.data.SongIntroState
import com.aurora.music.data.cast.CastContentType
import com.aurora.music.data.fileAlbumKey
import com.aurora.music.data.lookupMergedTitle
import com.aurora.music.data.mergeEnabledFor
import com.aurora.music.model.Song
import com.aurora.music.ui.songtranslation.LocalSongTranslation
import com.aurora.music.ui.songtranslation.translatedSong
import com.aurora.music.ui.songtranslation.translatedText
import com.aurora.music.ui.cast.CastPickerCard
import com.aurora.music.ui.components.MarqueeText
import com.aurora.music.ui.components.TrackArtwork
import com.aurora.music.ui.components.formatTime
import com.aurora.music.ui.ios5.Ios5BackButton
import com.aurora.music.ui.ios5.Ios5BarKey
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5RedCloseButton
import com.aurora.music.ui.ios5.Ios5Sans
import com.aurora.music.ui.ios5.Ios5Slider
import com.aurora.music.ui.ios5.Ios5SliderRow
import com.aurora.music.ui.ios5.LocalListTextScale
import com.aurora.music.viewmodel.PlayerUiState
import com.aurora.music.viewmodel.RepeatMode
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private val iPodBlack = Brush.verticalGradient(
    0f to Color(0xFF3D434C),
    1f to Color(0xFF14161B),
)
private val iPodGray = Brush.verticalGradient(
    0f to Color(0xFFE8EAEE),
    1f to Color(0xFFC6CBD3),
)

// ---------------- Mini 条（Tab 栏上方常驻，点按翻转进播放页） ----------------

@Composable
fun Ios5MiniStrip(
    state: PlayerUiState,
    onExpand: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
) {
    val song = state.current
    val display = translatedSong(song)
    Row(
        Modifier.fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    0f to Color(0xFFFFFFFF), 0.03f to Color(0xFFEFF2F5),
                    0.49f to Color(0xFFDFE4E9), 0.51f to Color(0xFFD5DBE1),
                    0.98f to Color(0xFFC2CCD4), 1f to Color(0xFF8795A1),
                ),
            )
            .clickable(onClick = onExpand)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackArtwork(
            song,
            Modifier.size(38.dp),
            placeholderRes = if (state.abookId != null) R.drawable.audiobook else R.drawable.default_cover,
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                display.title.ifBlank { "未在播放" },
                fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold,
                color = Color(0xFF1A1D22), maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontFamily = Ios5Sans,
            )
            val sub = listOf(display.artist, display.album).filter { it.isNotBlank() }.joinToString(" — ")
            if (sub.isNotBlank()) {
                Text(
                    sub, fontSize = 11.sp, lineHeight = 13.sp, color = Color(0xFF6B7280),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = Ios5Sans,
                )
            }
        }
        val key = Modifier.size(44.dp).clip(CircleShape)
        Ios5PlayPauseIcon(
            playing = state.isPlaying,
            color = Ios5Colors.IosBlue,
            modifier = key.clickable(role = Role.Button, onClick = onTogglePlay)
                .semantics { contentDescription = if (state.isPlaying) "暂停" else "播放" }
                .padding(12.dp),
        )
        Ios5SkipIcon(
            forward = true,
            color = Ios5Colors.IosBlue,
            modifier = key.clickable(role = Role.Button, onClick = onNext)
                .semantics { contentDescription = "下一首" }.padding(10.dp),
        )
    }
}

// ---------------- iPod 式整页播放器（翻转进入） ----------------

// 合并标题共用逻辑：竖屏整页与横向侧栏都查同一份预计算表
@Composable
fun rememberMergedTitle(song: Song): Pair<String, String>? {
    val context = LocalContext.current
    val container = (context.applicationContext as AuroraApplication).container
    val source by container.librarySource.collectAsStateWithLifecycle(initialValue = LibrarySource.MEDIastore)
    val roots by container.musicRoots.roots.collectAsStateWithLifecycle(initialValue = emptyList())
    val libMerges by container.localLibrary.albumMerges.collectAsStateWithLifecycle()
    val fileMerges by container.musicRoots.fileMerges.collectAsStateWithLifecycle()
    val remoteLibraries by container.remoteLibrary.libraries.collectAsStateWithLifecycle()
    var result by remember(song.id) { mutableStateOf<Pair<String, String>?>(null) }
    LaunchedEffect(song.id, song.albumId, song.album, libMerges, fileMerges, roots, source, remoteLibraries) {
        result = if (song.id.startsWith("remote:")) {
            container.remoteLibrary.mergedTitleForSong(song.id)
        } else if (song.id.startsWith("file:") || source == LibrarySource.FILE) {
            val albumId = song.albumId.ifBlank {
                container.musicRoots.songsByIds(listOf(song.id))[song.id]?.albumId
                    ?: song.album.takeIf { it.isNotBlank() }?.let { fileAlbumKey(it) }.orEmpty()
            }
            if (albumId.isBlank()) null else {
                val tracks = container.musicRoots.browseAlbumSongs(albumId)
                if (tracks.isEmpty() || !mergeEnabledFor(roots, tracks)) null
                else lookupMergedTitle(fileMerges[albumId], tracks, song.id)
            }
        } else {
            val albumId = song.albumId.ifBlank {
                container.localLibrary.songsByIds(listOf(song.id))[song.id]?.albumId
                    ?: song.album.takeIf { it.isNotBlank() }?.let { fileAlbumKey(it) }.orEmpty()
            }
            if (albumId.isBlank()) null else {
                val tracks = container.localLibrary.browseAlbumSongs(albumId)
                if (tracks.isEmpty()) null
                else lookupMergedTitle(libMerges[albumId], tracks, song.id)
            }
        }
    }
    return result
}

internal fun Modifier.openCurrentAlbumOnClick(onClick: (() -> Unit)?): Modifier =
    if (onClick == null) this else clickable(onClickLabel = "打开专辑", role = Role.Button, onClick = onClick)

/**
 * 播放页顶栏：艺人名绝对居中于整屏，左右按钮各自贴边。
 *
 * 原来的 Row + weight(1f) 会让艺人名落在返回键和队列键之间的剩余空间里居中，
 * 而两侧按钮宽度不同（返回键带文字、队列键是图标），名字因此整体偏移。
 * 这里用 Layout 量出两侧按钮的实际宽度，取较宽者作为对称留白，
 * 再把艺人名放在整栏正中间：既不会被按钮压住，也始终对准屏幕中线。
 */
@Composable
private fun Ios5PlayerTopBar(
    artist: String,
    onCollapse: () -> Unit,
    onOpenCurrentAlbum: (() -> Unit)?,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit,
) {
    val metaScale = LocalListTextScale.current
    val gapPx = with(LocalDensity.current) { 6.dp.roundToPx() }
    Layout(
        modifier = modifier,
        content = {
            Box(Modifier.layoutId("back")) {
                Ios5BackButton(iconOnly = true, onClick = onCollapse, dark = true)
            }
            Box(
                Modifier.layoutId("artist")
                    .openCurrentAlbumOnClick(onOpenCurrentAlbum),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    artist.ifBlank { " " },
                    color = Color(0xFF9AA0AB),
                    fontSize = (13f * metaScale).sp,
                    lineHeight = (16f * metaScale).sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = Ios5Sans,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                )
            }
            Box(Modifier.layoutId("trailing")) { trailing() }
        },
    ) { measurables, constraints ->
        val barW = constraints.maxWidth
        val barH = constraints.maxHeight
        // 侧键最宽不超过整栏 36%（和导航栏 Ios5NavBarLayout 的上限一致），
        // 否则长返回文字会把中间的艺人名挤没
        val maxSide = (barW * 0.36f).roundToInt().coerceAtLeast(0)
        val sideConstraints = Constraints(maxWidth = maxSide, maxHeight = barH)
        val backPlaceable = measurables.first { it.layoutId == "back" }.measure(sideConstraints)
        val trailingPlaceable = measurables.first { it.layoutId == "trailing" }.measure(sideConstraints)
        // 两侧取较宽者对称预留，保证艺人名的中点正好是整栏中点
        val sideReserve = maxOf(backPlaceable.width, trailingPlaceable.width) + gapPx
        val artistWidth = (barW - sideReserve * 2).coerceAtLeast(0)
        val artistPlaceable = measurables.first { it.layoutId == "artist" }.measure(
            Constraints(
                minWidth = if (onOpenCurrentAlbum == null) 0 else artistWidth,
                maxWidth = artistWidth,
                maxHeight = barH,
            ),
        )
        layout(barW, barH) {
            backPlaceable.placeRelative(0, (barH - backPlaceable.height) / 2)
            trailingPlaceable.placeRelative(barW - trailingPlaceable.width, (barH - trailingPlaceable.height) / 2)
            artistPlaceable.placeRelative((barW - artistPlaceable.width) / 2, (barH - artistPlaceable.height) / 2)
        }
    }
}

@Composable
fun Ios5PlayerPage(
    state: PlayerUiState,
    onCollapse: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Float) -> Unit,
    onToggleLike: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onOpenQueue: () -> Unit,
    introState: SongIntroState = SongIntroState(),
    onIntroClick: () -> Unit = {},
    driveMode: Int = DrivingMode.OFF,
    driveMaxBoostDb: Float = 20f,
    onToggleDriveMode: () -> Unit = {},
    /** MUSIC 用完整控制；POD/AIRPLAY 接收只保留问号/月亮和音量，右上角变成退出投屏。 */
    mode: NowPlayingMode = NowPlayingMode.MUSIC,
    /** 接收模式底部居中的灰色来源说明。 */
    sourceCaption: String = "",
    onExitCast: (() -> Unit)? = null,
    onSeekFinished: (() -> Unit)? = null,
    onOpenCurrentAlbum: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    artworkModifier: Modifier = Modifier,
) {
    val song = state.current
    val context = LocalContext.current
    // 本机播放的进度在 PlayerViewModel.progress 里每 200ms 更新一次；接收模式用接收端的 state。
    val ui = if (mode.isReceive) state else state.withLiveProgress()

    // 黑顶栏下状态栏图标切白，离开还原。
    // 【永久要求，不得修改】导航栏必须保持透明，绝不能给导航栏刷黑/刷白或加任何遮罩：
    // 下方播放控制（黑底栏）要自然过渡、一直铺到屏幕最底边（含导航条区域）。
    DisposableEffect(Unit) {
        val window = (context as Activity).window
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val prevStatus = controller.isAppearanceLightStatusBars
        controller.isAppearanceLightStatusBars = false
        onDispose { controller.isAppearanceLightStatusBars = prevStatus }
    }

    val audio = remember {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    val volMax = remember { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var volume by remember { mutableFloatStateOf(audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()) }
    LaunchedEffect(state.hasTrack) {
        volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
    }

    val remaining = (ui.durationSec - ui.positionSec.toInt()).coerceAtLeast(0)
    val posLabel = if (mode == NowPlayingMode.AIRPLAY_RECEIVE) {
        translatedText(song.album.ifBlank { "AirPlay" })
    } else {
        "${state.currentIndex + 1} of ${state.queue.size.coerceAtLeast(1)}"
    }

    // 合并标题：扫描预计算表 + 内存曲目表同步查出，无 IO、无协程、无分词；
    // 两栈各查各的表（MEDIastore 查 localLibrary，FILE 查 musicRoots），永不串台
    val merged = if (mode == NowPlayingMode.MUSIC) rememberMergedTitle(song) else null

    // 睡眠定时（全局后台，与电子书选项页共用）：月亮键开气泡设定
    val container = (context.applicationContext as AuroraApplication).container
    val sleepState by container.sleepTimer.timer.collectAsStateWithLifecycle()
    var sleepBubble by remember { mutableStateOf(false) }
    BackHandler(sleepBubble) { sleepBubble = false }
    // 投屏气泡：airplay 键长按弹出（网址 + 页面风格）
    var castBubble by remember { mutableStateOf(false) }
    BackHandler(castBubble) { castBubble = false }

    BoxWithConstraints(
        // 根吃掉所有点按：背景不挡触摸，没有这层，点封面会漏到后面内容面的列表行上导致切歌。
        // 根背景用黑底渐变的末端色：灰条/底栏的 dp 预算和真实内容高度有 1~6dp 漂移，
        // 万一最底下露出一条缝，也是黑的，不会像原来那样露出一道白边。
        modifier.fillMaxSize().background(Color(0xFF14161B))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = {},
            ),
    ) {
        // 精确分配：三块最小高度先留出来，封面取能放下的最大正方形，
        // 剩下的 leftover 才是真富余，40% 给顶栏（三等分），60% 给底栏。
        // 等式恒成立：top + gray + cover + bottom = H，永远不溢出不留缝
        // 标题区高度锁定：单行/大小标题两行共用同一固定区域，不随 merged 变化，
        // 其他区域（封面/灰条/底栏）仍按 leftover 自适应，不固定。
        val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        // 标题文本区固定高度：从艺人行(44→36)与底部空隙(8→4)省出 12dp 全给标题区，
        // 单/双行共用同一高度，标题栏不随 merged 变化。36(艺人行) + 46(标题区) + 4 + 1(分割线) = 87
        val metaScale = LocalListTextScale.current
        val topBarH = (36f * metaScale).dp
        val titleAreaH = (46f * metaScale).dp
        val topBase = statusTop + topBarH + titleAreaH + 4.dp + 1.dp
        val compact = maxHeight - topBase - navBottom < 420.dp
        val grayBase = if (compact) 90.dp else 100.dp
        // 底栏最小高度必须和它真正的内容一致：上内边距 8 + 走带行 72 + 间隔 12 + 音量行 52
        // + 下内边距 18 = 162，再加 1dp 分割线。原来写 144 会少 19dp，而 Column 是"最后一个
        // 子项吃掉缺口"，被压扁的就是音量行里的 52dp airplay 键（图标只剩十几 dp）。
        // 来源说明按字体实际行高（sp→dp 随系统字体缩放变化）预留，避免固定 18dp 在
        // 大字体或字体自带上下留白时把最后一行压出底栏，看起来像被削掉了脚。
        val captionPadTop = 2.dp
        val captionPadBottom = 4.dp
        val captionBlockH = if (mode.isReceive) {
            with(LocalDensity.current) { 14.sp.toDp() } + captionPadTop + captionPadBottom + 4.dp
        } else 0.dp
        // Short displays retain a 52dp AirPlay target and a full-width volume slider.
        val transportHeight = if (compact) 52.dp else 72.dp
        val transportGap = if (compact) 0.dp else 12.dp
        val topPad = if (compact) 2.dp else 8.dp
        val bottomPad = if (compact) 2.dp else 18.dp
        val bottomBase = topPad + transportHeight + transportGap + 52.dp + bottomPad + 2.dp + navBottom + captionBlockH
        val coverSide = minOf(maxWidth, maxHeight - topBase - grayBase - bottomBase).coerceAtLeast(0.dp)
        val leftover = (maxHeight - topBase - grayBase - coverSide - bottomBase).coerceAtLeast(0.dp)
        val topExtra = leftover * 0.4f
        val bottomExtra = leftover - topExtra
        val third = topExtra / 3f
        Column(Modifier.fillMaxSize()) {
        // 黑顶栏：返回 | 艺人 | 队列 + 标题区（合并时大/小标题两行占标题位）
        Column(
            Modifier.fillMaxWidth()
                .background(iPodBlack)
                .padding(top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + third),
        ) {
            // 第一行：返回 | 艺人 | 队列/退出投屏（艺人名按整屏中线居中，不受两侧按钮宽度影响）
            Ios5PlayerTopBar(
                artist = translatedText(song.artist),
                onOpenCurrentAlbum = onOpenCurrentAlbum,
                onCollapse = onCollapse,
                modifier = Modifier.fillMaxWidth().height(topBarH + third).padding(horizontal = 8.dp),
            ) {
                if (mode.isReceive) {
                    Ios5RedCloseButton(contentDescription = "退出投屏", onClick = { onExitCast?.invoke() })
                } else {
                    val translation = LocalSongTranslation.current
                    if (translation != null) {
                        val translationEnabled by translation.enabled.collectAsStateWithLifecycle()
                        val translating by translation.busy.collectAsStateWithLifecycle()
                        Ios5BarKey(
                            onClick = { translation.toggle() },
                            dark = true,
                            horizontalPadding = 8.dp,
                        ) {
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
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Spacer(Modifier.width(6.dp))
                    }
                    Ios5BarKey(onClick = onOpenQueue, dark = true, horizontalPadding = 8.dp) {
                        Icon(Icons.AutoMirrored.Filled.QueueMusic, "队列", tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                }
            }
            // 标题区：固定高度锁定区域，单行时垂直居中，两行时压缩塞进同一空间。
            // 只优化原来标题的空间：艺人行/底边距不动，两行靠压行高+去间距塞下。
            Box(
                Modifier.fillMaxWidth().height(titleAreaH)
                    .openCurrentAlbumOnClick(onOpenCurrentAlbum)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (merged != null) {
                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        MarqueeText(
                            translatedText(merged.first),
                            color = Color.White,
                            fontSize = (15f * metaScale).sp, lineHeight = (19f * metaScale).sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = Ios5Sans,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(2.dp))
                        MarqueeText(
                            translatedText(merged.second.ifBlank { song.title }),
                            color = Color(0xFFB9BEC7),
                            fontSize = (12f * metaScale).sp, lineHeight = (16f * metaScale).sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = Ios5Sans,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    MarqueeText(
                        translatedText(song.title.ifBlank { "未在播放" }),
                        color = Color.White, fontSize = (19f * metaScale).sp, lineHeight = (22f * metaScale).sp,
                        fontWeight = FontWeight.Bold, fontFamily = Ios5Sans,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(Modifier.height(4.dp + third))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color.Black))
        }

        // 灰条： scrub + 序号 + 循环/喜欢/随机（上松下紧）
        Column(
            Modifier.fillMaxWidth().background(iPodGray).padding(horizontal = 12.dp)
                .padding(top = if (compact) 4.dp else 10.dp, bottom = if (compact) 2.dp else 6.dp),
        ) {
            Text(
                posLabel,
                color = Color(0xFF6B7280), fontSize = 11.sp, lineHeight = 13.sp,
                fontWeight = FontWeight.Bold, fontFamily = Ios5Sans,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    formatTime(ui.positionSec.toInt()),
                    color = Color(0xFF3E444D), fontSize = 12.sp,
                    fontWeight = FontWeight.Bold, fontFamily = Ios5Sans,
                    modifier = Modifier.width(44.dp),
                )
                Ios5Slider(
                    value = ui.progress.coerceIn(0f, 1f),
                    onValueChange = onSeek,
                    modifier = Modifier.weight(1f),
                    compact = true,
                    onValueChangeFinished = { onSeekFinished?.invoke() },
                )
                Text(
                    "-${formatTime(remaining)}",
                    color = Color(0xFF3E444D), fontSize = 12.sp,
                    fontWeight = FontWeight.Bold, fontFamily = Ios5Sans,
                    textAlign = TextAlign.End, modifier = Modifier.width(44.dp),
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                if (!mode.isReceive) {
                    Icon(
                        when (state.repeat) {
                            RepeatMode.ONE -> Icons.Filled.RepeatOne
                            else -> Icons.Filled.Repeat
                        },
                        "循环",
                        tint = if (state.repeat == RepeatMode.OFF) Color(0xFF6B7280) else Color(0xFF0A60D6),
                        modifier = Modifier.size(40.dp).clip(CircleShape)
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = onCycleRepeat,
                            ).padding(9.dp),
                    )
                }
                SongIntroButton(
                    state = introState,
                    onClick = onIntroClick,
                    idleColor = Color(0xFF6B7280),
                    modifier = Modifier.size(40.dp),
                    iconSize = 22.dp,
                    showRipple = false,
                )
                AutoQuietButton(
                    mode = driveMode,
                    maxBoostDb = driveMaxBoostDb,
                    onClick = onToggleDriveMode,
                    idleColor = Color(0xFF6B7280),
                    modifier = Modifier.size(40.dp),
                    iconSize = 26.dp,
                    showRipple = false,
                )
                if (!mode.isReceive) {
                    Icon(
                        if (state.isCurrentLiked) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                        "喜欢",
                        tint = if (state.isCurrentLiked) Color(0xFFD63A3A) else Color(0xFF6B7280),
                        modifier = Modifier.size(40.dp).clip(CircleShape)
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = onToggleLike,
                            ).padding(9.dp),
                    )
                    Icon(
                        Icons.Filled.Shuffle, "随机",
                        tint = if (state.shuffle) Color(0xFF0A60D6) else Color(0xFF6B7280),
                        modifier = Modifier.size(40.dp).clip(CircleShape)
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = onToggleShuffle,
                            ).padding(9.dp),
                    )
                }
                Icon(
                    Icons.Filled.Bedtime, "睡眠定时",
                    tint = if (sleepState != null) Color(0xFF0A60D6) else Color(0xFF6B7280),
                    modifier = Modifier.size(40.dp).clip(CircleShape)
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() },
                            onClick = { sleepBubble = true },
                        ).padding(9.dp),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF9AA0A8)))

        // 巨型封面：能铺满就铺满全宽，矮屏自动缩小，始终正方形居中裁切
        Box(
            Modifier.fillMaxWidth().height(coverSide),
            contentAlignment = Alignment.Center,
        ) {
            TrackArtwork(
                song,
                artworkModifier.size(coverSide),
                fullQuality = true,
            )
        }

        // 黑底：走带键 + 音量，控件收拢居中。
        // 【永久要求，不得修改】底部播放控制必须自然过渡、一直铺到屏幕最底边（含透明导航条区域）：
        // 用 weight(1f) 吃掉所有剩余高度，而不是只按 bottomBase 的估算值定高。
        // 灰条/底栏真实内容高度和 dp 预算有几 dp 漂移，不铺满就会在屏幕最底下露一条缝。
        // 音量行左隙 / 音量与投屏隙 / 投屏与右隙 三者等宽（原最宽右隙 29.5dp * 1.2 = 35.4dp）
        val airplayVisualInset = 9.5.dp
        val volumeGap = 35.4.dp
        val airplayEdgeGap = volumeGap - airplayVisualInset
        Column(
            Modifier.fillMaxWidth().weight(1f).background(iPodBlack)
                .padding(
                    top = topPad + bottomExtra / 2,
                    bottom = bottomPad + navBottom + bottomExtra / 2,
                ),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                Box(
                    Modifier.size(width = 56.dp, height = 52.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onPrevious)
                        .semantics {
                            contentDescription = "上一首"
                            role = Role.Button
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Ios5SkipIcon(
                        forward = false,
                        modifier = Modifier.size(width = 36.dp, height = 25.5.dp),
                    )
                }
                Box(
                    Modifier.size(transportHeight)
                        .clip(CircleShape)
                        .clickable(onClick = onTogglePlay)
                        .semantics {
                            contentDescription = if (state.isPlaying) "暂停" else "播放"
                            role = Role.Button
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Ios5PlayPauseIcon(
                        playing = state.isPlaying,
                        modifier = Modifier
                            .size(width = 34.dp, height = 30.5.dp)
                            .padding(start = if (state.isPlaying) 0.dp else 1.5.dp),
                    )
                }
                Box(
                    Modifier.size(width = 56.dp, height = 52.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onNext)
                        .semantics {
                            contentDescription = "下一首"
                            role = Role.Button
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Ios5SkipIcon(
                        forward = true,
                        modifier = Modifier.size(width = 36.dp, height = 25.5.dp),
                    )
                }
            }
            Spacer(Modifier.height(transportGap))
            // 音量条：最右侧是投屏 airplay 键，常驻显示（网页没连上时也要能看到/长按拿网址）。
            // 点亮（蓝）= 声音由网页出（手机本地静音）；灰 = 手机自己播或还没有网页连上。
            // 行高锁定 52dp：接收端模式（remoteMode）没有 airplay 键，Slider 自身只有 30dp，
            // 不锁高的话整条底栏会比 bottomBase 算的矮 22dp，底部露出一条浅色缝。
            val castState by container.ebookCast.state.collectAsStateWithLifecycle()
            val castPrefs by container.ebookPrefs.castPrefs.collectAsStateWithLifecycle()
            val sender by container.ebookCast.senderState.collectAsStateWithLifecycle()
            val castAudio = castPrefs.musicOnCast(true)
            val castConnected = castState.clientsConnected
            // 网页投屏出声：音量条控制网页端的前置放大。
            val castingWeb = !mode.isReceive && castAudio && castConnected
            val deviceCasting = sender.device != null && sender.connected
            // 设备投屏同样走前置放大：发送端只改远端播放器内的增益，不碰远端系统音量；
            // 本地音乐和远程音乐都经同一条 /state → 接收端 ExoPlayer 的路径生效。
            val gainControl = castingWeb || (!mode.isReceive && deviceCasting)
            var preamp by remember(castPrefs.webPreamp) {
                mutableFloatStateOf(castPrefs.webPreamp.coerceIn(0f, 1f))
            }
            // 投屏出声结束、音量条回到系统音量：重新读一次真实系统音量，别显示旧值
            LaunchedEffect(gainControl) {
                if (!gainControl) volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
            }
            Row(
                Modifier.fillMaxWidth()
                    .height(52.dp)
                    .padding(start = volumeGap, end = if (mode.isReceive) volumeGap else airplayEdgeGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (gainControl) {
                    Ios5Slider(
                        value = preamp,
                        onValueChange = { preamp = it },
                        range = 0f..1f,
                        steps = 19,
                        onValueChangeFinished = { container.ebookPrefs.setCastPreamp(preamp) },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Ios5Slider(
                        value = volume,
                        onValueChange = {
                            volume = it
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, it.roundToInt(), 0)
                        },
                        range = 0f..volMax.toFloat(),
                        steps = volMax - 1,
                        modifier = Modifier.weight(1f),
                    )
                }
                // 和上一首/下一首同尺寸。点按/长按都打开投屏选择卡（本机 / 浏览器 / 附近设备）。
                // 接收端模式没有投屏键：这台设备正在播别人的内容，避免误开本地投屏。
                if (!mode.isReceive) {
                    Spacer(Modifier.width(airplayEdgeGap))
                    Icon(
                        Icons.Filled.Airplay,
                        when {
                            deviceCasting -> "正在投屏到 ${sender.device?.name}"
                            sender.device != null && sender.waiting -> "等待 ${sender.device?.name} 接受"
                            castingWeb -> "网页投屏出声中"
                            !castConnected -> "投屏：选择设备或查看网页地址"
                            else -> "选择投屏目标"
                        },
                        tint = if (deviceCasting || castingWeb) Color(0xFF3B8CFA) else Color(0xFF9AA0AB),
                        modifier = Modifier.size(52.dp).clip(CircleShape)
                            .pointerInput(mode) {
                                detectTapGestures(
                                    onTap = { castBubble = true },
                                    onLongPress = { castBubble = true },
                                )
                            }.padding(8.dp),
                    )
                }
            }
            if (mode.isReceive && sourceCaption.isNotBlank()) {
                Text(
                    sourceCaption,
                    color = Color(0xFF8E9299),
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = Ios5Sans,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(top = captionPadTop, bottom = captionPadBottom),
                )
            }
        }
    }
        // 睡眠定时气泡（与电子书选项页同一后台）：根 Box 的直接子级，盖住整页；罩层点外部关闭
        if (sleepBubble) {
            SleepBubble(onDismiss = { sleepBubble = false })
        }
        // 投屏气泡（airplay 键长按）：同样盖住整页，点外部关闭
        if (castBubble) {
            CastBubble(onDismiss = { castBubble = false })
        }
    }
}

// ---- 投屏气泡（播放页 airplay 键）----
// 本机 / 浏览器 / 局域网里发现的设备，三选一；点设备即把音乐投过去（对方弹接受界面）。
// 页面风格与电子书投屏共用同一份设置（EbookPrefs.castPrefs.theme），改哪边两边都跟着变。

@Composable
internal fun CastBubble(onDismiss: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomEnd,
    ) {
        Column(
            // 贴在音量条上方，右边与走带键对齐；平板上别拉得太宽
            Modifier.padding(end = 12.dp, bottom = 200.dp)
                .widthIn(max = 380.dp).fillMaxWidth(0.88f)
                .clip(RoundedCornerShape(14.dp)).background(Color.White)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                )
                .padding(vertical = 10.dp),
        ) {
            CastPickerCard(
                contentType = CastContentType.MUSIC,
                onDismiss = onDismiss,
            )
        }
    }
}

// ---- 睡眠定时气泡：倒计时滑块（电子书选项页同款档位）+ 定时停止 + 剩余分:秒 ----
// 同一全局后台（container.sleepTimer），两边后设的生效、两边显示同一剩余。

@Composable
internal fun SleepBubble(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as AuroraApplication).container
    val sleep = container.sleepTimer
    val timer by sleep.timer.collectAsStateWithLifecycle()
    var nowMs by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(timer) {
        if (timer == null) return@LaunchedEffect
        while (true) {
            delay(1_000)
            nowMs = android.os.SystemClock.elapsedRealtime()
        }
    }
    val remainText = remember(timer, nowMs) {
        val t = timer ?: return@remember "未设置"
        val ms = (t.deadlineElapsed - nowMs).coerceAtLeast(0)
        "%d:%02d".format(ms / 60_000, (ms % 60_000) / 1_000)
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.fillMaxWidth(0.88f)
                .clip(RoundedCornerShape(14.dp)).background(Color.White)
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                )
                .padding(horizontal = 4.dp, vertical = 8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "睡眠定时", color = Color.Black, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text(remainText, color = Color(0xFF0A60D6), fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            val countOptions = listOf(0, 5, 10, 20, 30, 45, 60, 90, 120, 240)
            val selIdx = timer?.totalMinutes?.let { countOptions.indexOf(it) }?.takeIf { it >= 0 } ?: 0
            var draftIdx by remember(timer) { mutableFloatStateOf(selIdx.toFloat()) }
            val draftInt = draftIdx.toInt().coerceIn(countOptions.indices)
            Ios5SliderRow(
                title = "倒计时",
                valueLabel = if (draftInt == 0) "关闭" else "${countOptions[draftInt]}分钟",
                value = draftIdx,
                range = 0f..(countOptions.size - 1).toFloat(),
                steps = countOptions.size - 2,
                onValueChange = { draftIdx = it },
                onValueChangeFinished = {
                    val m = countOptions[draftIdx.toInt().coerceIn(countOptions.indices)]
                    if (m == 0) sleep.cancel() else sleep.setMinutes(m)
                },
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("定时停止", color = Color.Black, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text(
                        timer?.clockLabel?.let { "$it（读完当前再停）" } ?: "未设置",
                        color = Color(0xFF8E8E93), fontSize = 13.sp,
                    )
                }
                Text(
                    "设置", color = Color(0xFF0A60D6), fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable {
                        val c = java.util.Calendar.getInstance()
                        android.app.TimePickerDialog(
                            context,
                            { _, h, m -> sleep.setAt(h, m) },
                            c.get(java.util.Calendar.HOUR_OF_DAY),
                            c.get(java.util.Calendar.MINUTE),
                            true,
                        ).show()
                    }.padding(8.dp),
                )
            }
            if (timer != null) {
                Box(
                    Modifier.fillMaxWidth()
                        .clickable(onClick = { sleep.cancel() })
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("关闭定时", color = Color(0xFFD63A3A), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/**
 * iOS5 走带切歌图标（PSD youtube controls #667 'start' / #668 'end'，62.0 x 43.92）：
 * 竖条 + 两枚紧贴的锐角双三角，带 PSD 上方 0.5dp 暗影。
 */
@Composable
private fun Ios5SkipIcon(
    forward: Boolean,
    modifier: Modifier = Modifier,
    color: Color = Color.White,
) {
    Canvas(modifier) {
        val vw = 62f
        val vh = 43.92f
        val s = minOf(size.width / vw, size.height / vh)
        val ox = (size.width - vw * s) / 2f
        val oy = (size.height - vh * s) / 2f
        val path = Path().apply {
            fun addTri(tipX: Float, baseX: Float) {
                moveTo(ox + tipX * s, oy + 21.96f * s)
                lineTo(ox + baseX * s, oy)
                lineTo(ox + baseX * s, oy + vh * s)
                close()
            }
            fun addBar(x0: Float, x1: Float) {
                moveTo(ox + x0 * s, oy)
                lineTo(ox + x1 * s, oy)
                lineTo(ox + x1 * s, oy + vh * s)
                lineTo(ox + x0 * s, oy + vh * s)
                close()
            }
            addBar(0f, 8f)
            addTri(12.25f, 36.08f)
            addTri(38.17f, 62f)
        }
        val shadowDy = -0.5.dp.toPx()
        val shadowColor = Color.Black.copy(alpha = 0.50f)
        if (forward) {
            withTransform({ scale(-1f, 1f, center) }) {
                translate(top = shadowDy) { drawPath(path, shadowColor) }
                drawPath(path, color)
            }
        } else {
            translate(top = shadowDy) { drawPath(path, shadowColor) }
            drawPath(path, color)
        }
    }
}

/**
 * iOS5 走带播放/暂停图标（PSD youtube controls #669 'play'，57.92 x 52.08）：
 * 锐角直角三角播放键 / 双锐角竖条暂停键，带 PSD 上方 0.5dp 暗影。
 */
@Composable
private fun Ios5PlayPauseIcon(
    playing: Boolean,
    modifier: Modifier = Modifier,
    color: Color = Color.White,
) {
    Canvas(modifier) {
        val vw = 57.92f
        val vh = 52.08f
        val s = minOf(size.width / vw, size.height / vh)
        val ox = (size.width - vw * s) / 2f
        val oy = (size.height - vh * s) / 2f
        val path = Path().apply {
            if (playing) {
                fun addBar(x0: Float, x1: Float) {
                    moveTo(ox + x0 * s, oy)
                    lineTo(ox + x1 * s, oy)
                    lineTo(ox + x1 * s, oy + vh * s)
                    lineTo(ox + x0 * s, oy + vh * s)
                    close()
                }
                addBar(5.96f, 21.96f)
                addBar(35.96f, 51.96f)
            } else {
                moveTo(ox, oy)
                lineTo(ox, oy + vh * s)
                lineTo(ox + vw * s, oy + 26.04f * s)
                close()
            }
        }
        translate(top = -0.5.dp.toPx()) {
            drawPath(path, Color.Black.copy(alpha = 0.50f))
        }
        drawPath(path, color)
    }
}

// 横向固定侧栏的宽度；内部封面按剩余高度自适应，上下紧凑无富余分配
private val LandscapeSideWidth = 340.dp

// ---------------- 横向侧边播放面板（固定宽度，内容上下紧凑） ----------------
// 面板只有进度 + 封面；标题搬进顶部整条栏，走带键拼进底部整条栏，空间尽量让给封面。

@Composable
fun Ios5LandscapeSidePlayer(
    state: PlayerUiState,
    onSeek: (Float) -> Unit,
    modifier: Modifier = Modifier,
    // 调用方按中部可用高度传入，保证封面永远正方形（宽 = 高）
    panelWidth: Dp = LandscapeSideWidth,
    mode: NowPlayingMode = NowPlayingMode.MUSIC,
    onSpeedClick: (() -> Unit)? = null,
    onVolumeClick: (() -> Unit)? = null,
    caption: String = "",
    artworkModifier: Modifier = Modifier,
) {
    val song = state.current
    // 横屏侧栏在本机播放时进度取 200ms 的 progress flow；投屏接收用接收端 state 的位置。
    val ui = if (mode.isReceive) state else state.withLiveProgress()
    val remaining = (ui.durationSec - ui.positionSec.toInt()).coerceAtLeast(0)
    // 右侧系统三按钮控制条不穿透：面板右边缘预留手势/按键区
    val layoutDir = LocalLayoutDirection.current
    val navEnd = WindowInsets.navigationBars.asPaddingValues().calculateEndPadding(layoutDir)

    BoxWithConstraints(
        // 根宽 = 内容panelWidth + 右侧系统键区：内容区与顶/底栏对齐，三条分割线同 x
        modifier.width(panelWidth + navEnd).fillMaxHeight().background(Color.Black)
            .padding(end = navEnd),
    ) {
        // 封面刚好正方形铺满面板宽度；进度条半透明浮在封面底部，不占高度
        val coverSide = minOf(maxWidth, maxHeight).coerceAtLeast(0.dp)
        Column(Modifier.fillMaxSize()) {
            if (coverSide > 0.dp) {
                Box(
                    Modifier.fillMaxWidth().height(coverSide),
                    contentAlignment = Alignment.Center,
                ) {
                    TrackArtwork(
                        song,
                        Modifier.size(coverSide).then(artworkModifier),
                        fullQuality = true,
                        placeholderRes = if (mode == NowPlayingMode.AUDIOBOOK) R.drawable.audiobook else R.drawable.default_cover,
                    )
                    if (mode.isReceive && caption.isNotBlank()) {
                        Text(
                            caption,
                            color = Color(0xFFB8BDC6),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = Ios5Sans,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                                .background(Color(0xFF14161B).copy(alpha = 0.55f))
                                .padding(vertical = 3.dp),
                        )
                    }
                    Row(
                        Modifier.align(Alignment.TopCenter).fillMaxWidth()
                            .background(Color(0xFF14161B).copy(alpha = 0.62f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (mode == NowPlayingMode.AUDIOBOOK) {
                            LandscapeScrubIcon(Icons.Filled.Speed, "速度", onSpeedClick)
                        }
                        Text(
                            formatTime(ui.positionSec.toInt()),
                            color = Color(0xFFD7DAE0), fontSize = 11.sp,
                            fontWeight = FontWeight.Bold, fontFamily = Ios5Sans,
                            modifier = Modifier.width(36.dp),
                        )
                        Ios5Slider(
                            value = ui.progress.coerceIn(0f, 1f),
                            onValueChange = onSeek,
                            modifier = Modifier.weight(1f),
                            compact = true,
                        )
                        Text(
                            "-${formatTime(remaining)}",
                            color = Color(0xFFD7DAE0), fontSize = 11.sp,
                            fontWeight = FontWeight.Bold, fontFamily = Ios5Sans,
                            textAlign = TextAlign.End, modifier = Modifier.width(36.dp),
                        )
                        if (mode == NowPlayingMode.AUDIOBOOK) {
                            LandscapeScrubIcon(Icons.Filled.VolumeUp, "音量", onVolumeClick)
                        }
                    }
                }
            } else {
                // 高度极端不足时退化为普通进度条，保证可操作
                Row(
                    Modifier.fillMaxWidth().background(Color(0xFF14161B).copy(alpha = 0.62f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (mode == NowPlayingMode.AUDIOBOOK) {
                        LandscapeScrubIcon(Icons.Filled.Speed, "速度", onSpeedClick)
                    }
                    Text(
                        formatTime(ui.positionSec.toInt()),
                        color = Color(0xFFD7DAE0), fontSize = 11.sp,
                        fontWeight = FontWeight.Bold, fontFamily = Ios5Sans,
                        modifier = Modifier.width(36.dp),
                    )
                    Ios5Slider(
                        value = ui.progress.coerceIn(0f, 1f),
                        onValueChange = onSeek,
                        modifier = Modifier.weight(1f),
                        compact = true,
                    )
                    Text(
                        "-${formatTime(remaining)}",
                        color = Color(0xFFD7DAE0), fontSize = 11.sp,
                        fontWeight = FontWeight.Bold, fontFamily = Ios5Sans,
                        textAlign = TextAlign.End, modifier = Modifier.width(36.dp),
                    )
                    if (mode == NowPlayingMode.AUDIOBOOK) {
                        LandscapeScrubIcon(Icons.Filled.VolumeUp, "音量", onVolumeClick)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun LandscapeScrubIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: (() -> Unit)?,
) {
    Icon(
        icon,
        description,
        tint = Color(0xFFD7DAE0),
        modifier = Modifier.size(24.dp).clip(CircleShape)
            .clickable(enabled = onClick != null) { onClick?.invoke() }
            .padding(3.dp),
    )
}

// 横向底部整条栏右侧的走带键：喜欢在上一首左侧垂直居中，循环/随机在下一首右侧上下排列
//
// 走带键核心（横屏底栏与后台悬浮窗共用，保证同构）：悬浮窗按窗口边长传 scale 等比缩放图标。
@Composable
fun Ios5TransportControls(
    isPlaying: Boolean,
    shuffle: Boolean,
    repeat: RepeatMode,
    isLiked: Boolean,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onToggleLike: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    modifier: Modifier = Modifier,
    scale: Float = 1f,
    // 横屏底栏铺开整宽五组均分；悬浮窗居中紧凑
    spread: Boolean = false,
    introState: SongIntroState = SongIntroState(),
    // null = 不显示介绍键（后台悬浮窗）
    onIntroClick: (() -> Unit)? = null,
    driveMode: Int = DrivingMode.OFF,
    driveMaxBoostDb: Float = 20f,
    // null = 不显示自动弱音增强旋钮（后台悬浮窗）
    onToggleDriveMode: (() -> Unit)? = null,
) {
    Row(
        if (spread) modifier.fillMaxWidth() else modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (spread) Arrangement.SpaceEvenly else Arrangement.Center,
    ) {
        Icon(
            if (isLiked) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
            "喜欢",
            tint = if (isLiked) Color(0xFFD63A3A) else Color(0xFF8E8E93),
            modifier = Modifier.size(28.dp * scale).clip(CircleShape).clickable(onClick = onToggleLike).padding(4.dp * scale),
        )
        if (!spread) Spacer(Modifier.width(2.dp * scale))
        onIntroClick?.let { cb ->
            SongIntroButton(
                state = introState,
                onClick = cb,
                idleColor = Color(0xFF8E8E93),
                modifier = Modifier.size(30.dp * scale),
                iconSize = 20.dp * scale,
            )
            if (!spread) Spacer(Modifier.width(2.dp * scale))
        }
        onToggleDriveMode?.let { cb ->
            AutoQuietButton(
                mode = driveMode,
                maxBoostDb = driveMaxBoostDb,
                onClick = cb,
                idleColor = Color(0xFF8E8E93),
                modifier = Modifier.size(34.dp * scale),
                iconSize = 26.dp * scale,
            )
            if (!spread) Spacer(Modifier.width(2.dp * scale))
        }
        Icon(
            Icons.Filled.SkipPrevious, "上一首", tint = Color.White,
            modifier = Modifier.size(36.dp * scale).clip(CircleShape).clickable(onClick = onPrevious).padding(6.dp * scale),
        )
        Icon(
            if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            if (isPlaying) "暂停" else "播放", tint = Color.White,
            modifier = Modifier.size(48.dp * scale).clip(CircleShape).clickable(onClick = onTogglePlay).padding(6.dp * scale),
        )
        Icon(
            Icons.Filled.SkipNext, "下一首", tint = Color.White,
            modifier = Modifier.size(36.dp * scale).clip(CircleShape).clickable(onClick = onNext).padding(6.dp * scale),
        )
        if (!spread) Spacer(Modifier.width(2.dp * scale))
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                when (repeat) {
                    RepeatMode.ONE -> Icons.Filled.RepeatOne
                    else -> Icons.Filled.Repeat
                },
                "循环",
                tint = if (repeat == RepeatMode.OFF) Color(0xFF8E8E93) else Color(0xFF0A60D6),
                modifier = Modifier.size(22.dp * scale).clip(CircleShape)
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = onCycleRepeat,
                    ).padding(3.dp * scale),
            )
            Icon(
                Icons.Filled.Shuffle, "随机",
                tint = if (shuffle) Color(0xFF0A60D6) else Color(0xFF8E8E93),
                modifier = Modifier.size(22.dp * scale).clip(CircleShape)
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = onToggleShuffle,
                    ).padding(3.dp * scale),
            )
        }
    }
}

@Composable
fun Ios5LandscapeTransport(
    state: PlayerUiState,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onToggleLike: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    modifier: Modifier = Modifier,
    introState: SongIntroState = SongIntroState(),
    onIntroClick: (() -> Unit)? = null,
    driveMode: Int = DrivingMode.OFF,
    driveMaxBoostDb: Float = 20f,
    onToggleDriveMode: (() -> Unit)? = null,
) {
    Ios5TransportControls(
        isPlaying = state.isPlaying,
        shuffle = state.shuffle,
        repeat = state.repeat,
        isLiked = state.isCurrentLiked,
        onTogglePlay = onTogglePlay,
        onNext = onNext,
        onPrevious = onPrevious,
        onToggleLike = onToggleLike,
        onToggleShuffle = onToggleShuffle,
        onCycleRepeat = onCycleRepeat,
        modifier = modifier,
        spread = true,
        introState = introState,
        onIntroClick = onIntroClick,
        driveMode = driveMode,
        driveMaxBoostDb = driveMaxBoostDb,
        onToggleDriveMode = onToggleDriveMode,
    )
}

/** 横屏有声书底栏：后退步长 | 播放暂停 | 章节 | 前进步长。 */
@Composable
fun Ios5LandscapeAudiobookTransport(
    state: PlayerUiState,
    stepSeconds: Int,
    onSeekBy: (Int) -> Unit,
    onTogglePlay: () -> Unit,
    onChapters: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape)
                .clickable { onSeekBy(-stepSeconds) },
            contentAlignment = Alignment.Center,
        ) {
            SeekCircleIcon(seconds = stepSeconds, forward = false, modifier = Modifier.size(36.dp))
        }
        AbookPlayPauseIcon(
            playing = state.isPlaying,
            modifier = Modifier.size(50.dp).clip(CircleShape)
                .clickable(onClick = onTogglePlay).padding(7.dp),
        )
        Icon(
            Icons.Outlined.FormatListNumbered,
            "章节",
            tint = Color.White,
            modifier = Modifier.size(44.dp).clip(CircleShape)
                .clickable(onClick = onChapters).padding(7.dp),
        )
        Box(
            Modifier.size(44.dp).clip(CircleShape)
                .clickable { onSeekBy(stepSeconds) },
            contentAlignment = Alignment.Center,
        ) {
            SeekCircleIcon(seconds = stepSeconds, forward = true, modifier = Modifier.size(36.dp))
        }
    }
}

/** 横屏投屏接收底栏：问号 | 上一首 | 播放暂停 | 下一首 | 月亮。 */
@Composable
fun Ios5LandscapeCastTransport(
    state: PlayerUiState,
    introState: SongIntroState,
    onIntroClick: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSleep: () -> Unit,
    modifier: Modifier = Modifier,
    canNext: Boolean = true,
    canPrevious: Boolean = true,
    driveMode: Int = DrivingMode.OFF,
    driveMaxBoostDb: Float = 20f,
    onToggleDriveMode: () -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        SongIntroButton(
            state = introState,
            onClick = onIntroClick,
            idleColor = Color(0xFF8E8E93),
            modifier = Modifier.size(36.dp),
            iconSize = 24.dp,
        )
        AutoQuietButton(
            mode = driveMode,
            maxBoostDb = driveMaxBoostDb,
            onClick = onToggleDriveMode,
            idleColor = Color(0xFF8E8E93),
            modifier = Modifier.size(40.dp),
            iconSize = 28.dp,
        )
        Icon(
            Icons.Filled.SkipPrevious,
            "上一首",
            tint = if (canPrevious) Color.White else Color(0xFF5A5F66),
            modifier = Modifier.size(40.dp).clip(CircleShape)
                .clickable(enabled = canPrevious, onClick = onPrevious).padding(6.dp),
        )
        Icon(
            if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            if (state.isPlaying) "暂停" else "播放",
            tint = Color.White,
            modifier = Modifier.size(50.dp).clip(CircleShape)
                .clickable(onClick = onTogglePlay).padding(6.dp),
        )
        Icon(
            Icons.Filled.SkipNext,
            "下一首",
            tint = if (canNext) Color.White else Color(0xFF5A5F66),
            modifier = Modifier.size(40.dp).clip(CircleShape)
                .clickable(enabled = canNext, onClick = onNext).padding(6.dp),
        )
        Icon(
            Icons.Filled.Bedtime,
            "睡眠定时",
            tint = Color(0xFF8E8E93),
            modifier = Modifier.size(36.dp).clip(CircleShape).clickable(onClick = onSleep).padding(6.dp),
        )
    }
}

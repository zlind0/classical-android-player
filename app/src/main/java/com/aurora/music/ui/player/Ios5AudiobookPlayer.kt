package com.aurora.music.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.outlined.FormatListNumbered
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.data.audiobook.AudiobookBook
import com.aurora.music.data.AiTaskId
import com.aurora.music.data.AiTaskPrefs
import com.aurora.music.data.AiTranslationMode
import com.aurora.music.data.OnlineLlmConfig
import com.aurora.music.data.llm.FallbackBackend
import com.aurora.music.data.llm.LineTranslationSession
import com.aurora.music.data.llm.LlmGenerationPrefs
import com.aurora.music.data.llm.LocalAudioBackend
import com.aurora.music.data.llm.LocalTextBackend
import com.aurora.music.data.llm.OnlineAudioBackend
import com.aurora.music.data.llm.OnlineTextBackend
import com.aurora.music.data.llm.TranslationBackend
import com.aurora.music.data.llm.TranslationController
import com.aurora.music.data.llm.TranslationSession
import com.aurora.music.data.llm.TranslationStatus
import com.aurora.music.data.llm.TranslationUiMemory
import com.aurora.music.data.llm.TranslationUiState
import com.aurora.music.ui.components.MarqueeText
import com.aurora.music.ui.components.TrackArtwork
import com.aurora.music.ui.components.formatTime
import com.aurora.music.ui.ios5.Ios5BackButton
import com.aurora.music.ui.ios5.Ios5BarKey
import com.aurora.music.ui.ios5.Ios5Sans
import com.aurora.music.ui.ios5.Ios5Slider
import com.aurora.music.ui.ios5.Ios5SliderRow
import com.aurora.music.ui.ios5.Ios5Switch
import com.aurora.music.ui.ios5.ScaledListText
import com.aurora.music.ui.theme.LocalListTextScale
import com.aurora.music.viewmodel.PlayerUiState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

private val iPodBlack = Brush.verticalGradient(
    0f to Color(0xFF3D434C),
    1f to Color(0xFF14161B),
)
private val iPodGray = Brush.verticalGradient(
    0f to Color(0xFFE8EAEE),
    1f to Color(0xFFC6CBD3),
)

// ---------------- 有声书整页播放器（iPod 壳 + 有声书走带键） ----------------
// 灰条 5 键：速度 / 介绍 / 音量 / 音乐共存 / 睡眠；
// 黑底走带 2 行 3 列：上一章 | 章节选择 | 下一章 / 后退N秒 | 播放暂停 | 前进N秒。
/** 文字翻译估算「一行字幕大约几秒」，用来把 ASR 预读窗口撑到能装下译文缓冲 + 下一批。 */
private const val LINE_SEC_ESTIMATE = 8

@Composable
fun Ios5AudiobookPlayerPage(
    state: PlayerUiState,
    book: AudiobookBook,
    allowMix: Boolean,
    onCollapse: () -> Unit,
    /** 返回键上的文字：收起播放页后露出的那个页面的标题。 */
    backLabel: String = "返回",
    onTogglePlay: () -> Unit,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onSeekChapter: (Int) -> Unit,
    onSeekBy: (Int) -> Unit,
    onSeek: (Float) -> Unit,
    onSpeed: (Float) -> Unit,
    onGain: (Float) -> Unit,
    onToggleMix: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenSubtitleSettings: () -> Unit = {},
    onOpenMultimodalSettings: () -> Unit = {},
    /** 远程书离线时：未缓存的章节显示灰色（true = 可选中）。 */
    chapterAvailable: (Int) -> Boolean = { true },
) {
    val song = state.current
    // 进度来自 200ms 一拍的 progress flow；state.positionSec 只在切歌/恢复时写入。
    val ui = state.withLiveProgress()
    var bubble by remember { mutableStateOf<AbookBubble?>(null) }

    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val appCtx = LocalContext.current.applicationContext
    val abookPrefs by container.settingsStore.audiobookPrefs.collectAsStateWithLifecycle(
        initialValue = com.aurora.music.data.SettingsStore.AudiobookPrefs(),
    )
    // 用 null 表示「DataStore 还没吐出第一份设置」：这时不要建会话。
    // 之前用 SubtitlePrefs() 当 initialValue，modelId 是空串，pickUsable("") 会退到
    // 目录里第一个已安装模型（SenseVoice），于是每次进播放页都白加载一次 239 MB 的
    // 模型，等真正的 modelId（比如 whisper-small）到了再销毁重建。
    val subPrefsState by container.settingsStore.subtitlePrefs.collectAsStateWithLifecycle(
        initialValue = null,
    )
    val subPrefs = subPrefsState ?: com.aurora.music.data.SettingsStore.SubtitlePrefs()
    val modelStates by container.asrModels.states.collectAsStateWithLifecycle()
    val activeSubModel = remember(subPrefsState?.modelId, modelStates) {
        subPrefsState?.let { container.asrModels.pickUsable(it.modelId) }
    }
    var showSubs by rememberSaveable {
        mutableStateOf(com.aurora.music.data.subtitle.SubtitleUiMemory.overlayOpen)
    }
    // 本地大模型（LiteRT-LM）只在 API 24+ 的 64 位设备上可用；低版本 / 32 位机型
    // 隐藏翻译入口，避免点开后拉起 :llm 进程直接崩掉。
    val llmSupported = com.aurora.music.data.llm.LlmCapability.isSupported
    var showTranslate by rememberSaveable {
        mutableStateOf(TranslationUiMemory.open)
    }
    // 「暂停直到第一句翻译完毕」：点开翻译后暂停播放，等当前块翻译完再自动继续。
    // 不放进 rememberSaveable：页面重建时不自动恢复播放，避免状态对不上。
    var pauseGate by remember { mutableStateOf(false) }
    LaunchedEffect(subPrefs.enabled) {
        if (!subPrefs.enabled) showSubs = false
    }
    val chapter = book.chapters.getOrNull(state.currentIndex)
    // 远程书的章节路径在未下载时是远端设备上的绝对路径。字幕/翻译直接用
    // MediaExtractor 打开 chapter.path，不经过播放器的 URI 解析，所以这种章节
    // 开转写只会得到「无法读取章节音频」；先按本地文件是否存在判断能否转写。
    val chapterAudioMissing = remember(chapter?.path) {
        chapter != null && !java.io.File(chapter.path).isFile
    }
    val chapterPlayable = chapter != null && !chapterAudioMissing

    val llmPrefs by container.settingsStore.multimodalPrefs.collectAsStateWithLifecycle(
        initialValue = com.aurora.music.data.SettingsStore.MultimodalPrefs(),
    )
    val llmStates by container.llmModels.states.collectAsStateWithLifecycle()
    val activeLlm = remember(llmPrefs.modelId, llmStates) {
        container.llmModels.pickUsable(llmPrefs.modelId)
    }
    // null = DataStore 还没吐出第一份设置。不能用 AiTaskPrefs() 当 initialValue：
    // 它默认是「直接听音频」，会在真实设置到达前先建一个音频后端并开始推理。
    val translateTaskState by container.settingsStore.aiTaskPrefs(AiTaskId.AUDIOBOOK_TRANSLATION)
        .collectAsStateWithLifecycle(initialValue = null)
    val translateTask = translateTaskState ?: AiTaskPrefs()
    val subtitleTask by container.settingsStore.aiTaskPrefs(AiTaskId.AUDIOBOOK_SUBTITLE)
        .collectAsStateWithLifecycle(initialValue = AiTaskPrefs())
    val onlineConfigs by container.settingsStore.onlineLlmConfigs
        .collectAsStateWithLifecycle(initialValue = listOf(OnlineLlmConfig.default()))
    val localContexts by container.settingsStore.localLlmContextTokens
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    // 是否至少有一条能真正跑翻译的后端（本地或在线）；点开翻译时的「先暂停」用它判断，
    // 不能只看本地模型——只配在线模型时同样应该暂停等第一句。
    val translationReady = translateTaskState != null &&
        ((translateTask.localEnabled && activeLlm != null) ||
            (translateTask.onlineEnabled && translateTask.resolveOnline(onlineConfigs) != null))
    // 「调试信息」是有声书翻译自己的开关：诊断日志和翻译层底部的模型 / 切片信息都由它控制。
    LaunchedEffect(translateTask.debugInfo) {
        com.aurora.music.data.llm.LlmDebug.enabled = translateTask.debugInfo
    }

    // 字幕和翻译共用同一份「已解码 PCM」：翻译按 VAD 边界切块时直接从这里取，
    // 不再为每一段重新 seek + 新建 MediaCodec。
    val pcmWindow = remember(book.id, chapter?.key) {
        com.aurora.music.data.subtitle.DecodedPcmWindow()
    }
    val sliceStore = remember(book.id, chapter?.key) {
        chapter?.let { com.aurora.music.data.llm.AudioSliceStore(it) }
    }
    // 已完成的切块 + 译文，独立 SQLite 文件；清缓存 = 删这个文件。
    val translationStore = remember(book.id, chapter?.key) {
        chapter?.let {
            com.aurora.music.data.llm.TranslationStore(appCtx, book.id, it.key)
        }
    }

    // 翻译需要 ASR 给出的句级边界；字幕层没开也照样在后台转写。
    // 字幕只有本地离线 ASR 一条链路，不看 AiTaskPrefs.localEnabled（那个开关只对
    // 大模型任务有意义，字幕页已经不提供）；是否提供字幕由 SubtitlePrefs.enabled 决定。
    val captionsOn = (showSubs || showTranslate) && chapterPlayable
    // 翻译只能在 ASR 已经识别出来的句子范围内提前翻，所以开着翻译时让字幕的
    // 提前识别量至少追上「提前翻译时间」（多留 30 秒给 VAD 收尾和句子闭合）。
    // 文字翻译没有时间窗：只要「后续」低于一批就继续翻，所以 ASR 窗口要装得下
    // 「缓冲区一批 + 下一批」，否则译文永远追不上播放位置。
    val asrLookAhead = if (showTranslate) {
        if (translateTask.effectiveMode == AiTranslationMode.ASR_TEXT) {
            maxOf(
                subtitleTask.lookAheadSec,
                translateTask.linesPerRequest * LINE_SEC_ESTIMATE * 2,
            ).coerceAtMost(300)
        } else {
            maxOf(subtitleTask.lookAheadSec, translateTask.preTranslateSec + 30)
        }
    } else {
        subtitleTask.lookAheadSec
    }
    val subSession = remember(
        book.id, chapter?.key, captionsOn, activeSubModel?.id, asrLookAhead, subtitleTask.threads,
    ) {
        if (!captionsOn || activeSubModel == null || !chapterPlayable) null
        else com.aurora.music.data.subtitle.SubtitleSession(
            context = appCtx,
            store = container.subtitleStore,
            models = container.asrModels,
            spec = activeSubModel,
            bookId = book.id,
            chapter = chapter,
            lookAheadSec = asrLookAhead,
            threads = subtitleTask.threads,
            pcmWindow = pcmWindow,
        )
    }
    LaunchedEffect(subSession) { subSession?.start() }
    DisposableEffect(subSession) {
        onDispose { subSession?.close() }
    }
    LaunchedEffect(subSession, ui.positionSec) {
        subSession?.update(ui.positionSec.toInt())
    }
    val emptySubState = remember { MutableStateFlow(com.aurora.music.data.subtitle.SubtitleSession.UiState()) }
    val subState by (subSession?.state ?: emptySubState).collectAsStateWithLifecycle(
        com.aurora.music.data.subtitle.SubtitleSession.UiState(),
    )

    val subStateRef = rememberUpdatedState(subState)
    val translationBackend = remember(
        showTranslate, translateTaskState, activeLlm?.id, onlineConfigs, localContexts,
        llmPrefs.contextTokens, llmPrefs.useGpu,
    ) {
        val task = translateTaskState
        if (!showTranslate || task == null) null else {
            val spec = activeLlm
            val localPrefs = spec?.let {
                LlmGenerationPrefs(
                    maxOutputTokens = task.maxTokens,
                    contextTokens = localContexts[it.id] ?: llmPrefs.contextTokens,
                    temperature = task.temperature,
                    useGpu = llmPrefs.useGpu,
                )
            }
            val online = task.resolveOnline(onlineConfigs)
            val local = if (task.localEnabled && spec != null && localPrefs != null) {
                if (task.effectiveMode == AiTranslationMode.ASR_TEXT) {
                    LocalTextBackend(container.llmClient, spec, localPrefs)
                } else {
                    LocalAudioBackend(container.llmClient, spec, localPrefs)
                }
            } else null
            val remote = if (task.onlineEnabled && online != null) {
                if (task.effectiveMode == AiTranslationMode.ASR_TEXT) {
                    OnlineTextBackend(appCtx, container.onlineLlm, online, task.maxTokens, task.temperature)
                } else {
                    OnlineAudioBackend(appCtx, container.onlineLlm, online, task.maxTokens, task.temperature)
                }
            } else null
            when {
                task.preferOnline && remote != null ->
                    if (local != null) FallbackBackend(remote, local) else remote
                local != null -> if (remote != null) FallbackBackend(local, remote) else local
                remote != null -> remote
                else -> null
            }
        }
    }
    val contextLabel = remember(book.title, chapter?.title) {
        listOfNotNull(book.title, chapter?.title)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
    }
    // 两种翻译模式完全独立：按设置里的 effectiveMode 二选一。
    val translationController: TranslationController? = remember(
        translationBackend, translateTaskState, book.id, chapter?.key, chapterAudioMissing,
        activeSubModel?.id,
        translateTask.effectiveMode, translateTask.targetAudioSec, translateTask.targetLanguage,
        translateTask.preTranslateSec, translateTask.linesPerRequest, translateTask.lineCharLimit,
        translateTask.pauseUntilFirst, contextLabel,
    ) {
        val task = translateTaskState
        val backend = translationBackend
        if (backend == null || task == null || activeSubModel == null || !chapterPlayable) null
        else if (task.effectiveMode == AiTranslationMode.ASR_TEXT) {
            LineTranslationSession(
                cuesProvider = { subStateRef.value.cues },
                backend = backend,
                targetLanguage = task.targetLanguage,
                linesPerRequest = task.linesPerRequest,
                charLimit = task.lineCharLimit,
                subtitleStore = container.subtitleStore,
                bookId = book.id,
                chapterKey = chapter.key,
                atEndProvider = { subStateRef.value.atEnd },
                processedUntilProvider = { subStateRef.value.processedUntil },
                log = container.translationLog,
                contextLabel = contextLabel,
            )
        } else {
            TranslationSession(
                cuesProvider = { subStateRef.value.cues },
                backend = backend,
                targetAudioSec = task.targetAudioSec,
                targetLanguage = task.targetLanguage,
                preTranslateSec = task.preTranslateSec,
                // 打开翻译层时如果已经进入「暂停等第一句」，落地块要直接开翻而不是跳过。
                translateCurrentOnStart = pauseGate && task.pauseUntilFirst,
                slices = sliceStore!!,
                pcmWindow = pcmWindow,
                processedUntilProvider = { subStateRef.value.processedUntil },
                atEndProvider = { subStateRef.value.atEnd },
                store = translationStore,
                log = container.translationLog,
                contextLabel = contextLabel,
            )
        }
    }
    LaunchedEffect(translationController) { translationController?.start() }
    DisposableEffect(translationController) {
        onDispose { translationController?.close() }
    }
    // 翻译层留在界面上时模型常驻内存（翻译请求之间不卸载）；
    // 只有关掉翻译层或切出 App 满 30 秒，LlmClient 才释放引擎。
    val translationActive = translationController != null && translationBackend?.usesLocalModel == true
    DisposableEffect(translationActive) {
        container.llmClient.setTranslationActive(translationActive)
        onDispose { container.llmClient.setTranslationActive(false) }
    }
    LaunchedEffect(translationController, ui.positionSec) {
        translationController?.update(ui.positionSec)
    }
    val emptyTranslationState = remember { MutableStateFlow(TranslationUiState()) }
    val translationState by (translationController?.state ?: emptyTranslationState)
        .collectAsStateWithLifecycle(TranslationUiState())

    // 自动续播时要读最新的播放状态，不能用 effect 启动时的快照。
    val isPlayingNow by rememberUpdatedState(state.isPlaying)
    // 「暂停直到第一句翻译完毕」：当前块 / 当前行 READY（或失败）后自动继续播放。
    // 先等刚才那次暂停真正生效，避免两次 onTogglePlay 互相抵消。
    LaunchedEffect(pauseGate, translationState.status) {
        if (!pauseGate) return@LaunchedEffect
        if (translationState.status != TranslationStatus.READY &&
            translationState.status != TranslationStatus.ERROR
        ) {
            return@LaunchedEffect
        }
        while (isPlayingNow) kotlinx.coroutines.delay(50)
        pauseGate = false
        onTogglePlay()
    }
    // 兜底：整章没有可翻译的句子等情况永远不会 READY，最多等 90 秒就继续播放。
    LaunchedEffect(pauseGate) {
        if (!pauseGate) return@LaunchedEffect
        kotlinx.coroutines.delay(90_000)
        if (pauseGate) {
            pauseGate = false
            if (!isPlayingNow) onTogglePlay()
        }
    }

    val step = abookPrefs.seekSec

    val remaining = (ui.durationSec - ui.positionSec.toInt()).coerceAtLeast(0)
    val chapterLabel = "第 ${state.currentIndex + 1} 章 / 共 ${book.chapterCount} 章"

    val context = LocalContext.current
    // 黑顶栏下状态栏图标切白、导航栏刷黑，离开还原（与音乐页同规则）
    DisposableEffect(Unit) {
        val window = (context as android.app.Activity).window
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val prevStatus = controller.isAppearanceLightStatusBars
        val prevNav = controller.isAppearanceLightNavigationBars
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        window.navigationBarColor = android.graphics.Color.BLACK
        onDispose {
            controller.isAppearanceLightStatusBars = prevStatus
            controller.isAppearanceLightNavigationBars = prevNav
            // 全局导航条恒透明（底部 chrome 直接铺到底）：还原透明，
            // 不再还原成进入时可能残留的系统白色遮罩。
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
    }

    // 高度分配：顶栏/灰条/黑底全部包内容，封面区高度恒等于宽度（正方形区域）；
    // 黑底 weight 吃掉所有剩余（内容居中，面积自由长大）——总高度恒等于屏幕，不留缝
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color(0xFFF4F4F6))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = {},
            ),
    ) {
        val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val metaScale = LocalListTextScale.current
        val topBarH = (36f * metaScale).dp
        val titleAreaH = (46f * metaScale).dp
        // 顶栏高度随元数据字号增长，灰条预留 100，黑底内容 174（固定控件区）；
        // 这些只决定封面缩小的时机，不参与等式——等式由 weight 保证
        val coverSide = minOf(
            maxWidth,
            maxHeight - statusTop - topBarH - titleAreaH - 4.dp - 1.dp - 100.dp - 174.dp - navBottom,
        ).coerceAtLeast(0.dp)
        // 返回键最宽不超过整栏 36%（和导航栏 Ios5NavBarLayout 的侧键上限一致）
        val backMaxWidth = maxWidth * 0.36f
        Column(Modifier.fillMaxSize()) {
            // 黑顶栏：返回 | 书名 | 队列 + 章节标题区
            Column(
                Modifier.fillMaxWidth()
                    .background(iPodBlack)
                    .padding(top = statusTop),
            ) {
                Row(
                    Modifier.fillMaxWidth().height(topBarH).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Ios5BackButton(
                        label = backLabel,
                        onClick = onCollapse,
                        modifier = Modifier.widthIn(max = backMaxWidth),
                        dark = true,
                    )
                    Text(
                        book.displayTitle.ifBlank { " " },
                        color = Color(0xFF9AA0AB),
                        fontSize = (13f * metaScale).sp,
                        lineHeight = (16f * metaScale).sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = Ios5Sans,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                    )
                    Ios5BarKey(onClick = onOpenQueue, dark = true, horizontalPadding = 8.dp) {
                        Icon(Icons.AutoMirrored.Filled.QueueMusic, "队列", tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                }
                Box(
                    Modifier.fillMaxWidth().height(titleAreaH).padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    MarqueeText(
                        song.title.ifBlank { "未在播放" },
                        color = Color.White, fontSize = (19f * metaScale).sp, lineHeight = (22f * metaScale).sp,
                        fontWeight = FontWeight.Bold, fontFamily = Ios5Sans,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Color.Black))
            }

            // 灰条：章节序号 + 进度 + 5 键
            Column(
                Modifier.fillMaxWidth().background(iPodGray).padding(horizontal = 12.dp).padding(top = 10.dp, bottom = 6.dp),
            ) {
                Text(
                    chapterLabel,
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
                    // 速度
                    Icon(
                        Icons.Filled.Speed, "速度",
                        tint = if (state.abookSpeed != 1f) Color(0xFF0A60D6) else Color(0xFF6B7280),
                        modifier = Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape)
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = { bubble = AbookBubble.SPEED },
                            ).padding(9.dp),
                    )
                    // 字幕（离线 ASR）：点一下用 80% 黑遮罩盖住封面显示上/本/下三行
                    if (subPrefs.enabled) {
                        Icon(
                            if (showSubs) Icons.Filled.Subtitles else Icons.Outlined.Subtitles,
                            "字幕",
                            tint = if (showSubs) Color(0xFF0A60D6) else Color(0xFF6B7280),
                            modifier = Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape)
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() },
                                    onClick = {
                                        showSubs = !showSubs
                                        com.aurora.music.data.subtitle.SubtitleUiMemory.overlayOpen = showSubs
                                    },
                                ).padding(9.dp),
                        )
                    } else {
                        Spacer(Modifier.size(40.dp))
                    }
                    // 翻译（多模态大模型）：字幕右侧的「文A」，点开在封面区显示译文。
                    // 低版本 / 32 位设备没有 LiteRT-LM，占位保证图标排列不变。
                    if (llmSupported || translateTask.onlineEnabled) {
                        Icon(
                            Icons.Filled.Translate,
                            "翻译",
                            tint = if (showTranslate) Color(0xFF0A60D6) else Color(0xFF6B7280),
                            modifier = Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape)
                                .clickable(
                                    indication = null,
                                    interactionSource = remember { MutableInteractionSource() },
                                    onClick = {
                                        val turningOn = !showTranslate
                                        showTranslate = turningOn
                                        TranslationUiMemory.open = showTranslate
                                        if (!turningOn) {
                                            // 关掉翻译层：之前若因为它暂停过，恢复播放。
                                            if (pauseGate) {
                                                pauseGate = false
                                                if (!state.isPlaying) onTogglePlay()
                                            }
                                        } else if (translateTask.pauseUntilFirst &&
                                            state.isPlaying &&
                                            translationReady &&
                                            activeSubModel != null &&
                                            chapter != null
                                        ) {
                                            // 正常播放时点开翻译：先暂停，等当前这一句翻译完再继续。
                                            pauseGate = true
                                            onTogglePlay()
                                        }
                                    },
                                ).padding(9.dp),
                        )
                    } else {
                        Spacer(Modifier.size(40.dp))
                    }
                    // 音量（本书增益）
                    Icon(
                        Icons.Filled.VolumeUp, "音量",
                        tint = if (state.abookGain != 1f) Color(0xFF0A60D6) else Color(0xFF6B7280),
                        modifier = Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape)
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = { bubble = AbookBubble.GAIN },
                            ).padding(9.dp),
                    )
                    // 音乐共存
                    Icon(
                        Icons.Filled.MusicNote, "音乐共存",
                        tint = if (allowMix) Color(0xFF0A60D6) else Color(0xFF6B7280),
                        modifier = Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape)
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = onToggleMix,
                            ).padding(9.dp),
                    )
                    // 睡眠定时
                    val sleepState by container.sleepTimer.timer.collectAsStateWithLifecycle()
                    Icon(
                        Icons.Filled.Bedtime, "睡眠定时",
                        tint = if (sleepState != null) Color(0xFF0A60D6) else Color(0xFF6B7280),
                        modifier = Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape)
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = { bubble = AbookBubble.SLEEP },
                            ).padding(9.dp),
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF9AA0A8)))

            // 封面区：高度恒等于宽度（正方形区域，全幅顶满灰条与黑底之间）；
            // 矮屏兜底 coverSide 缩小，区域仍是正方形
            Box(
                Modifier.fillMaxWidth().height(coverSide),
                contentAlignment = Alignment.Center,
            ) {
                if (coverSide > 0.dp) {
                    Box(Modifier.size(coverSide)) {
                        TrackArtwork(
                            song,
                            Modifier.fillMaxSize(),
                            corner = 0.dp,
                            fullQuality = true,
                            placeholderRes = R.drawable.audiobook,
                        )
                        if (showTranslate) {
                            AudiobookTranslationOverlay(
                                state = translationState,
                                modelTitle = translationBackend?.modelTitle
                                    ?: activeLlm?.shortTitle ?: "未选模型",
                                // 只配在线模型时 activeLlm 为 null，但在线后端仍然可用。
                                hasModel = translateTaskState == null || translationReady,
                                hasAsr = activeSubModel != null && chapterPlayable,
                                unavailableReason = when {
                                    chapter == null -> "当前章节没有本地音频文件，无法翻译。"
                                    chapterAudioMissing -> "当前章节的音频不在本机，请先下载后再翻译。"
                                    else -> ""
                                },
                                asrError = if (subState.status ==
                                    com.aurora.music.data.subtitle.SubtitleSession.Status.ERROR
                                ) subState.message else "",
                                debug = translateTask.debugInfo,
                                autoFontScale = translateTask.autoFontScale,
                                onOpenSettings = onOpenMultimodalSettings,
                                onOpenSubtitleSettings = onOpenSubtitleSettings,
                            )
                        } else if (showSubs) {
                            AudiobookSubtitleOverlay(
                                sub = subState,
                                positionSec = ui.positionSec,
                                lookAheadSec = subPrefs.lookAheadSec,
                                modelTitle = activeSubModel?.title?.substringBefore("（") ?: "未选模型",
                                hasModel = activeSubModel != null && chapterPlayable,
                                unavailableReason = when {
                                    chapter == null -> "当前章节没有本地音频文件，无法生成字幕。"
                                    chapterAudioMissing -> "当前章节的音频不在本机，请先下载后再生成字幕。"
                                    else -> ""
                                },
                                onOpenSettings = onOpenSubtitleSettings,
                            )
                        }
                    }
                }
            }

            // 黑底：weight 吃掉封面之外的全部剩余（面积自由长大），内容垂直居中
            Column(
                Modifier.weight(1f).fillMaxWidth().background(iPodBlack).padding(horizontal = 20.dp)
                    .padding(
                        top = 8.dp,
                        bottom = 18.dp + navBottom,
                    ),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    AbookCellButton(onClick = onPrevChapter) {
                        Icon(Icons.Filled.SkipPrevious, "上一章", tint = Color.White, modifier = Modifier.size(30.dp))
                    }
                    AbookCellButton(onClick = { bubble = AbookBubble.CHAPTERS }) {
                        Icon(Icons.Outlined.FormatListNumbered, "章节选择", tint = Color.White, modifier = Modifier.size(30.dp))
                    }
                    AbookCellButton(onClick = onNextChapter) {
                        Icon(Icons.Filled.SkipNext, "下一章", tint = Color.White, modifier = Modifier.size(30.dp))
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    AbookCellButton(onClick = { onSeekBy(-step) }) {
                        SeekCircleIcon(seconds = step, forward = false, modifier = Modifier.size(54.dp))
                    }
                    AbookPlayPauseIcon(
                        playing = state.isPlaying,
                        modifier = Modifier.size(72.dp).clip(androidx.compose.foundation.shape.CircleShape)
                            .clickable {
                                // 用户自己按了播放：取消「等第一句」的自动续播，避免再被暂停。
                                pauseGate = false
                                onTogglePlay()
                            }
                            .padding(10.dp),
                    )
                    AbookCellButton(onClick = { onSeekBy(step) }) {
                        SeekCircleIcon(seconds = step, forward = true, modifier = Modifier.size(54.dp))
                    }
                }
            }
        }
        // 气泡
        when (bubble) {
            AbookBubble.SPEED -> SpeedBubble(
                speed = state.abookSpeed,
                onSpeed = onSpeed,
                onDismiss = { bubble = null },
            )
            AbookBubble.GAIN -> GainBubble(
                gain = state.abookGain,
                onGain = onGain,
                onDismiss = { bubble = null },
            )
            AbookBubble.CHAPTERS -> ChapterBubble(
                book = book,
                currentIndex = state.currentIndex,
                chapterAvailable = chapterAvailable,
                onSelect = { onSeekChapter(it); bubble = null },
                onDismiss = { bubble = null },
            )
            AbookBubble.SLEEP -> SleepBubble(onDismiss = { bubble = null })
            null -> {}
        }
    }
}

internal enum class AbookBubble { SPEED, GAIN, CHAPTERS, SLEEP }

@Composable
private fun AbookCellButton(
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        Modifier.width(96.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        contentAlignment = Alignment.Center,
        content = { content() },
    )
}

// ---- 速度气泡：0.5..4x step 0.25（不变调） ----
@Composable
internal fun SpeedBubble(
    speed: Float,
    onSpeed: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(speed) { mutableFloatStateOf(speed) }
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
                    "速度（不变调）", color = Color.Black, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text("${"%.2f".format(draft)}x", color = Color(0xFF0A60D6), fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            Ios5SliderRow(
                title = "变速",
                valueLabel = "${"%.2f".format(draft)}x",
                value = draft,
                range = 0.5f..4f,
                // 0.5..4 step0.25 = 15 档 → steps=13
                steps = 13,
                onValueChange = { draft = (it / 0.25f).roundToInt() * 0.25f },
                onValueChangeFinished = { onSpeed(draft) },
            )
            Box(
                Modifier.fillMaxWidth()
                    .clickable(onClick = { onSpeed(1f) })
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("恢复 1.00x", color = Color(0xFF0A60D6), fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

// ---- 音量气泡：本书增益 + 与其他应用共存/压低设置 ----
@Composable
internal fun GainBubble(
    gain: Float,
    onGain: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val prefs by container.settingsStore.audiobookPrefs.collectAsStateWithLifecycle(
        initialValue = com.aurora.music.data.SettingsStore.AudiobookPrefs(),
    )
    val scope = rememberCoroutineScope()
    var draft by remember(gain) { mutableFloatStateOf(gain) }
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
                    "本书音量", color = Color.Black, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text("${(draft * 100).roundToInt()}%", color = Color(0xFF0A60D6), fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            Ios5SliderRow(
                title = "增益",
                valueLabel = "${(draft * 100).roundToInt()}%",
                value = draft,
                range = 0.5f..2f,
                // 0.5..2 step0.05 = 31 档 → steps=29
                steps = 29,
                onValueChange = { draft = (it / 0.05f).roundToInt() * 0.05f },
                onValueChangeFinished = { onGain(draft) },
            )
            Box(
                Modifier.fillMaxWidth()
                    .clickable(onClick = { onGain(1f) })
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("恢复 100%", color = Color(0xFF0A60D6), fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFFD9DCE1)))
            GainSwitchRow(
                title = "允许其他 App 播放音乐",
                subtitle = "开：其他应用可同时出声；关：听书独占音频焦点",
                checked = prefs.allowMix,
                onCheckedChange = { v -> scope.launch { container.settingsStore.setAbookAllowMix(v) } },
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFFD9DCE1)))
            GainSwitchRow(
                title = "压低其他 App 的音量",
                subtitle = if (prefs.allowMix) "共存时把站外音量压低" else "需先打开音乐共存",
                checked = prefs.duckOthers && prefs.allowMix,
                enabled = prefs.allowMix,
                onCheckedChange = { v -> scope.launch { container.settingsStore.setAbookDuckOthers(v) } },
            )
        }
    }
}

@Composable
private fun GainSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (enabled) Color.Black else Color(0xFF8E8E93),
                fontSize = 15.sp, fontWeight = FontWeight.Bold,
            )
            Text(subtitle, color = Color(0xFF8E8E93), fontSize = 12.sp)
        }
        Spacer(Modifier.width(10.dp))
        Ios5Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

// ---- 章节选择气泡 ----
@Composable
internal fun ChapterBubble(
    book: AudiobookBook,
    currentIndex: Int,
    chapterAvailable: (Int) -> Boolean = { true },
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    // 在播章节默认居中：列表高度按当前屏幕取（横屏也不会超出），行高约 39。
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val listH = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.66f)
        .dp.coerceIn(180.dp, 540.dp)
    androidx.compose.runtime.LaunchedEffect(book.id, listH) {
        val safe = currentIndex.coerceIn(0, (book.chapterCount - 1).coerceAtLeast(0))
        val centerOffset = with(density) { (-(listH / 2 - 20.dp)).roundToPx() }
        listState.scrollToItem(safe, centerOffset)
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
                    "章节（${book.chapterCount}）", color = Color.Black, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                if (book.skippedCount > 0) {
                    Text(
                        "跳过 ${book.skippedCount} 章", color = Color(0xFF8E8E93), fontSize = 13.sp,
                    )
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().height(listH),
            ) {
                itemsIndexed(book.chapters, key = { i, c -> "$i:${c.path}" }) { i, c ->
                    val available = chapterAvailable(i)
                    ScaledListText {
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(enabled = available) { onSelect(i) }
                                .background(if (i == currentIndex) Color(0xFF0A60D6).copy(alpha = 0.12f) else Color.Transparent)
                                .padding(horizontal = 16.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${i + 1}",
                                color = when {
                                    !available -> Color(0xFFC7C7CC)
                                    i == currentIndex -> Color(0xFF0A60D6)
                                    else -> Color(0xFF8E8E93)
                                },
                                fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.width(32.dp),
                            )
                            Text(
                                c.displayTitle,
                                color = when {
                                    !available -> Color(0xFFB0B0B5)
                                    i == currentIndex -> Color(0xFF0A60D6)
                                    else -> Color.Black
                                },
                                fontSize = 15.sp, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (c.durationSec > 0) {
                                Text(
                                    formatTime(c.durationSec),
                                    color = if (available) Color(0xFF8E8E93) else Color(0xFFC7C7CC),
                                    fontSize = 13.sp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

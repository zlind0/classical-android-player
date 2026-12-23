package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.AppContainer
import com.aurora.music.data.AiTaskCatalog
import com.aurora.music.data.AiTaskId
import com.aurora.music.data.AiTaskPrefs
import com.aurora.music.data.AiTranslationMode
import com.aurora.music.data.MAX_OUTPUT_TOKENS_LIMIT
import com.aurora.music.data.OnlineLlmConfig
import com.aurora.music.data.SettingsStore
import com.aurora.music.data.SongIntroPrefs
import com.aurora.music.data.UnifiedTtsPrefs
import com.aurora.music.data.llm.BulkTranslationStack
import com.aurora.music.data.llm.TranslationCache
import com.aurora.music.data.llm.localBulkPlan
import com.aurora.music.data.llm.model.LocalModelItem
import com.aurora.music.data.llm.model.LocalModelState
import com.aurora.music.data.llm.remoteBulkPlan
import com.aurora.music.data.mapMergeRows
import com.aurora.music.data.mergeEnabledFor
import com.aurora.music.data.albumTrackComparator
import com.aurora.music.data.siri.SiriMemory
import com.aurora.music.data.siri.limitSiriMemory
import com.aurora.music.ui.ios5.Ios5Input
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5ButtonTone
import com.aurora.music.ui.ios5.Ios5Cell
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5NavRow
import com.aurora.music.ui.ios5.Ios5ProgressBar
import com.aurora.music.ui.ios5.Ios5SegmentRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5SliderRow
import com.aurora.music.ui.ios5.Ios5SmallButton
import com.aurora.music.ui.ios5.Ios5StaticText
import com.aurora.music.ui.ios5.Ios5SwitchRow
import com.aurora.music.ui.ios5.Ios5TextRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 多行副标题的设置行；Ios5Cell 的副标题只有一行，模型列表放不下。 */
@Composable
private fun AiNavRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Ios5Colors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            if (subtitle.isNotBlank()) {
                Text(subtitle, color = Ios5Colors.TextSecondary, fontSize = 12.sp, lineHeight = 16.sp)
            }
        }
        trailing?.invoke()
    }
}

private fun installedModelSummary(items: List<LocalModelItem>): String {
    val names = items
        .filter { it.state is LocalModelState.Installed }
        .map { it.title.substringBefore("（") }
    return if (names.isEmpty()) "尚未下载模型" else names.joinToString("、")
}

private fun onlineSummary(configs: List<OnlineLlmConfig>): String {
    val configured = configs.filter { it.configured }
    if (configured.isEmpty()) return "未配置"
    val default = configured.firstOrNull { it.isDefault } ?: configured.first()
    val extra = if (configured.size > 1) "，另有 ${configured.size - 1} 个配置" else ""
    return "已配置 ${default.name} · ${default.model}$extra"
}

private fun taskSummary(prefs: AiTaskPrefs, placeholder: Boolean, taskId: String = ""): String {
    if (placeholder) return "预留配置口子，功能稍后接入"
    // 字幕只跑本地离线 ASR，不参与本地 / 在线大模型的路由，别显示成「仅本地模型」。
    if (taskId == AiTaskId.AUDIOBOOK_SUBTITLE) return "本地离线语音识别"
    val where = when {
        prefs.localEnabled && prefs.onlineEnabled && prefs.preferOnline -> "在线优先，失败降级本地"
        prefs.localEnabled && prefs.onlineEnabled -> "本地优先，失败可转在线"
        prefs.localEnabled -> "仅本地模型"
        prefs.onlineEnabled -> "仅在线模型"
        else -> "未启用任何模型"
    }
    // 翻译任务额外显示「读字幕 / 听音频」，方便一眼确认模式是否真的切换了。
    return if (taskId == AiTaskId.AUDIOBOOK_TRANSLATION) {
        AiTranslationMode.label(prefs.effectiveMode) + "；" + where
    } else {
        where
    }
}

/** 设置 → AI智能。模型管理与任务配置的总入口。 */
@Composable
fun AiSettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onOpenLocal: () -> Unit,
    onOpenOnline: () -> Unit,
    onOpenTask: (String) -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val configs by container.settingsStore.onlineLlmConfigs
        .collectAsStateWithLifecycle(initialValue = listOf(OnlineLlmConfig.default()))
    val tasks by container.settingsStore.aiTasks.collectAsStateWithLifecycle(initialValue = emptyMap())
    // 下载完成 / 删除后要刷新「已下载模型型号」副标题。
    val localModels by container.localModels.items.collectAsStateWithLifecycle()

    Ios5SettingsPage(title = "AI智能", onBack = onBack) {
        ios5Section("模型管理") {
            AiNavRow("本地模型", installedModelSummary(localModels), onOpenLocal)
            Ios5CellDivider()
            AiNavRow("在线大模型", onlineSummary(configs), onOpenOnline)
        }
        ios5Section("模型配置") {
            AiTaskCatalog.entries.forEachIndexed { index, entry ->
                if (index > 0) Ios5CellDivider()
                AiNavRow(
                    title = entry.title,
                    subtitle = taskSummary(tasks[entry.id] ?: AiTaskPrefs(), entry.placeholder, entry.id),
                    onClick = { onOpenTask(entry.id) },
                )
            }
        }
        ios5FootNote("模型管理只负责下载与连接；本地模型页统一管理生成模型和语音识别模型。每个任务单独选择用本地还是在线模型。在线优先时，网络不可用或连接超时会自动降级到本地模型。有声书字幕固定使用本地语音识别模型。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

/** 旧入口：现在指向统一模型页。 */
@Composable
fun LocalLlmSettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
) {
    LocalModelsScreen(
        contentPadding = contentPadding,
        onBack = onBack,
        section = LocalModelSection.ALL,
    )
}

/** 在线大模型：默认配置 + 从默认配置衍生的多个命名配置。 */
@Composable
fun OnlineLlmSettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onEdit: (String) -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val configs by container.settingsStore.onlineLlmConfigs
        .collectAsStateWithLifecycle(initialValue = listOf(OnlineLlmConfig.default()))
    val scope = rememberCoroutineScope()

    Ios5SettingsPage(title = "在线大模型", onBack = onBack) {
        ios5Section("配置") {
            configs.forEachIndexed { index, cfg ->
                if (index > 0) Ios5CellDivider()
                AiNavRow(
                    title = cfg.name,
                    subtitle = if (cfg.configured) {
                        "${cfg.endpoint} · ${cfg.model}"
                    } else {
                        "未配置，点击填写 endpoint / API Key / 模型"
                    },
                    onClick = { onEdit(cfg.id) },
                    trailing = {
                        if (!cfg.isDefault) {
                            Ios5SmallButton(
                                text = "删除",
                                tone = Ios5ButtonTone.Grey,
                                onClick = { scope.launch { container.settingsStore.deleteOnlineLlmConfig(cfg.id) } },
                            )
                        }
                    },
                )
            }
        }
        ios5Section("衍生配置") {
            Ios5ActionRow(
                title = "从默认配置新建一个配置",
                onClick = {
                    scope.launch {
                        val id = container.settingsStore.addOnlineLlmConfig(
                            OnlineLlmConfig.DEFAULT_ID,
                            "配置 ${configs.size}",
                        )
                        onEdit(id)
                    }
                },
            )
            Ios5StaticText("新配置会复制默认配置的 endpoint / API Key / 模型，再单独命名。每条任务都可以选不同的配置。")
        }
        ios5FootNote("在线端点使用 OpenAI 兼容协议：填到 /v1 即可。API Key 可以留空，适合局域网里的 Ollama / LM Studio 等无鉴权服务。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

/** 单条在线配置：命名、endpoint、API Key、模型，以及测试 / 拉取模型列表。 */
@Composable
fun OnlineLlmEditScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    configId: String,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    // 不能用带空字段的「默认配置」当初始值：默认配置的 id 也是 default，
    // remember(cfg.id) 会先用空字段初始化文本框，DataStore 真正加载后不再刷新。
    val configs: List<OnlineLlmConfig>? by container.settingsStore.onlineLlmConfigs
        .collectAsStateWithLifecycle(initialValue = null)
    val cfg = configs?.firstOrNull { it.id == configId }
    if (cfg == null) {
        Ios5SettingsPage(title = "在线配置", onBack = onBack) {
            ios5Section("配置") {
                Ios5StaticText(if (configs == null) "正在读取配置…" else "这条配置已被删除。")
            }
        }
        return
    }
    val scope = rememberCoroutineScope()
    var name by remember(cfg.id) { mutableStateOf(cfg.name) }
    var endpoint by remember(cfg.id) { mutableStateOf(cfg.endpoint) }
    var apiKey by remember(cfg.id) { mutableStateOf(cfg.apiKey) }
    var model by remember(cfg.id) { mutableStateOf(cfg.model) }
    var testing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var models by remember { mutableStateOf<List<String>?>(null) }
    var fetching by remember { mutableStateOf(false) }
    var expandedGroups by com.aurora.music.ui.rememberEntryExpandedState("ai_online_model_groups")

    // 当前模型所在分组默认展开，再次进入页面不用重新找。
    LaunchedEffect(models, model) {
        onlineModelGroupOf(model)?.let { group ->
            if (group !in expandedGroups) expandedGroups = expandedGroups + group
        }
    }

    fun save(transform: (OnlineLlmConfig) -> OnlineLlmConfig) {
        scope.launch { container.settingsStore.updateOnlineLlmConfig(cfg.id, transform) }
    }

    Ios5SettingsPage(title = cfg.name, onBack = onBack) {
        ios5Section("连接") {
            if (cfg.isDefault) {
                Ios5StaticText("配置名称：默认配置（固定名称，可从这里衍生新配置）")
            } else {
                Ios5TextRow(
                    title = "配置名称",
                    value = name,
                    placeholder = "例如：家里的 Ollama",
                    onValueChange = { name = it; save { c -> c.copy(name = it) } },
                )
            }
            Ios5CellDivider()
            Ios5TextRow(
                title = "接口地址",
                value = endpoint,
                placeholder = "https://api.openai.com/v1",
                onValueChange = { endpoint = it; save { c -> c.copy(endpoint = it.trim().trimEnd('/')) } },
            )
            Ios5CellDivider()
            Ios5TextRow(
                title = "API Key",
                value = apiKey,
                placeholder = "sk-…（本地无鉴权可留空）",
                onValueChange = { apiKey = it; save { c -> c.copy(apiKey = it.trim()) } },
            )
            Ios5CellDivider()
            Ios5TextRow(
                title = "模型",
                value = model,
                placeholder = "例如 gpt-4o-mini 或 qwen2.5:7b",
                onValueChange = { model = it; save { c -> c.copy(model = it.trim()) } },
            )
        }

        ios5Section("测试") {
            Ios5ActionRow(
                title = when {
                    testing -> "正在测试连接…"
                    else -> "测试连接"
                },
                onClick = {
                    if (testing) return@Ios5ActionRow
                    testing = true
                    message = ""
                    scope.launch {
                        container.onlineLlm.ping(endpoint.trim(), apiKey.trim(), model.trim())
                            .onSuccess { message = "连接正常：$it" }
                            .onFailure { message = "连接失败：${it.message}" }
                        testing = false
                    }
                },
            )
            Ios5CellDivider()
            Ios5ActionRow(
                title = when {
                    fetching -> "正在获取模型列表…"
                    models == null -> "获取端点中的模型列表"
                    else -> "重新获取模型列表"
                },
                onClick = {
                    if (fetching) return@Ios5ActionRow
                    fetching = true
                    message = ""
                    scope.launch {
                        container.onlineLlm.models(endpoint.trim(), apiKey.trim())
                            .onSuccess { models = it.sorted() }
                            .onFailure { message = "获取失败：${it.message}" }
                        fetching = false
                    }
                },
            )
            if (message.isNotBlank()) {
                Ios5CellDivider()
                Ios5StaticText(message)
            }
        }

        models?.let { list ->
            onlineModelPickerSection(
                models = list,
                selected = model,
                expandedGroups = expandedGroups,
                onToggleGroup = { name ->
                    expandedGroups = if (name in expandedGroups) {
                        expandedGroups - name
                    } else {
                        expandedGroups + name
                    }
                },
                onSelect = { id ->
                    model = id
                    save { c -> c.copy(model = id) }
                },
            )
        }
        ios5FootNote("修改会立即保存。在线调用失败（断网、超时、HTTP 错误）时，任务配置里勾选了本地模型的会自动降级。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

/** 旧入口：语音识别模型。统一模型页只展示 ASR 部分。 */
@Composable
fun AsrModelSettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
) {
    LocalModelsScreen(
        contentPadding = contentPadding,
        onBack = onBack,
        section = LocalModelSection.SPEECH_TO_TEXT,
    )
}

/**
 * 单个 AI 任务的配置页：本地 / 在线开关、优先顺序、在线配置、max token、
 * temperature，以及任务专属参数。
 */
@Composable
fun AiTaskSettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    taskId: String,
    onOpenPrompt: () -> Unit = {},
    onOpenVoice: () -> Unit = {},
    onOpenLog: () -> Unit = {},
    onOpenCache: () -> Unit = {},
    onOpenAppleMusic: () -> Unit = {},
    onOpenTranslationLog: () -> Unit = {},
    onOpenSongTranslationEntries: () -> Unit = {},
    onOpenSongTranslationLog: () -> Unit = {},
    onOpenSiriHistory: () -> Unit = {},
) {
    val context = LocalContext.current
    val container = (context.applicationContext as AuroraApplication).container
    val entry = AiTaskCatalog.entry(taskId)
    val prefs by container.settingsStore.aiTaskPrefs(taskId)
        .collectAsStateWithLifecycle(initialValue = AiTaskPrefs())
    val configs by container.settingsStore.onlineLlmConfigs
        .collectAsStateWithLifecycle(initialValue = listOf(OnlineLlmConfig.default()))
    val mm by container.settingsStore.multimodalPrefs.collectAsStateWithLifecycle(
        initialValue = SettingsStore.MultimodalPrefs(),
    )
    val llmStates by container.llmModels.states.collectAsStateWithLifecycle()
    val activeLlm = remember(mm.modelId, llmStates) { container.llmModels.pickUsable(mm.modelId) }
    val subPrefs by container.settingsStore.subtitlePrefs.collectAsStateWithLifecycle(
        initialValue = SettingsStore.SubtitlePrefs(),
    )
    val asrStates by container.asrModels.states.collectAsStateWithLifecycle()
    val activeAsr = remember(subPrefs.modelId, asrStates) { container.asrModels.pickUsable(subPrefs.modelId) }
    val ttsPrefs by container.settingsStore.unifiedTts.collectAsStateWithLifecycle(
        initialValue = UnifiedTtsPrefs(),
    )
    val introPrefs by container.settingsStore.songIntroPrefs.collectAsStateWithLifecycle(
        initialValue = SongIntroPrefs(),
    )
    val introCacheStats by container.songIntroCache.stats.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    fun save(next: AiTaskPrefs) = scope.launch { container.settingsStore.setAiTask(taskId, next) }

    Ios5SettingsPage(title = entry.title, onBack = onBack) {
        if (taskId == AiTaskId.SONG_INTRO) {
            ios5Section("Apple Music") {
                Ios5NavRow(
                    title = "Apple Music 连接",
                    subtitle = "自动介绍开关 / 当前播放状态",
                    onClick = onOpenAppleMusic,
                )
            }
        }
        if (taskId == AiTaskId.SIRI) {
            ios5Section("Siri") {
                Ios5SliderRow(
                    title = "每轮最多曲库查询",
                    valueLabel = prefs.maxLibrarySteps.toString(),
                    value = prefs.maxLibrarySteps.toFloat(),
                    range = 1f..50f,
                    steps = 48,
                    onValueChangeFinished = {},
                    onValueChange = { save(prefs.copy(maxLibrarySteps = it.roundToInt())) },
                )
                Ios5CellDivider()
                Ios5SwitchRow(
                    title = "调试信息",
                    subtitle = "保留最近 20 次对话及录音。关闭时删除调试记录和录音，保留短期记忆。",
                    checked = prefs.debugInfo,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            if (!enabled) container.siriHistory.setEnabled(false)
                            container.settingsStore.setAiTask(taskId, prefs.copy(debugInfo = enabled))
                        }
                    },
                )
                Ios5CellDivider()
                Ios5SegmentRow(
                    title = "播报工具调用提示",
                    options = listOf("全关", "由 AI 决定", "全开"),
                    selected = prefs.siriToolHintMode.ordinal,
                    onSelect = { save(prefs.copy(siriToolHintMode = com.aurora.music.data.SiriToolHintMode.entries[it])) },
                )
                Ios5CellDivider()
                Ios5SegmentRow(
                    title = "说话方式",
                    options = listOf("按住说话", "单次监听"),
                    selected = prefs.siriListeningMode.ordinal,
                    onSelect = { save(prefs.copy(siriListeningMode = com.aurora.music.data.SiriListeningMode.entries[it])) },
                )
                Ios5CellDivider()
                Ios5SwitchRow(
                    title = "说话时暂停音乐",
                    checked = prefs.siriPauseMusicWhileListening,
                    onCheckedChange = { save(prefs.copy(siriPauseMusicWhileListening = it)) },
                )
                Ios5CellDivider()
                Ios5SwitchRow(
                    title = "播报时降低音乐音量",
                    checked = prefs.siriDuckMusicWhileSpeaking,
                    onCheckedChange = { save(prefs.copy(siriDuckMusicWhileSpeaking = it)) },
                )
                Ios5CellDivider()
                AiNavRow("调试记录与曲库导出", "", onOpenSiriHistory)
            }
            ios5Section("短期记忆") { SiriMemorySettings(container.settingsStore) }
            ios5FootNote("本次打开期间，Siri 会参考最近 20 次工具调用。重新打开后只保留约 200 字的摘要。摘要随设置备份，使用在线模型时会发送给该模型。")
            ios5Section("语音") {
                Ios5StaticText("语音识别跟随「本地模型」中的选择。")
                Ios5CellDivider()
                val voices = com.aurora.music.tts.MsVoices.ALL
                Ios5SegmentRow(
                    title = "内置语音",
                    options = voices.map { it.showName },
                    selected = voices.indexOfFirst { it.code == prefs.siriVoice }.coerceAtLeast(0),
                    onSelect = { save(prefs.copy(siriVoice = voices[it].code)) },
                )
                Ios5CellDivider()
                Ios5SliderRow(
                    title = "语速",
                    valueLabel = String.format(java.util.Locale.ROOT, "%.2f×", prefs.siriRate),
                    value = prefs.siriRate,
                    range = 0.5f..2f,
                    steps = 29,
                    onValueChangeFinished = {},
                    onValueChange = { save(prefs.copy(siriRate = it)) },
                )
            }
        }
        if (entry.placeholder) {
            ios5Section("状态") {
                Ios5StaticText("这个任务的配置口子已经留好，功能会在后续版本接入。下面的模型与推理参数会被保存。")
            }
        }

        // 字幕是纯本地离线 ASR（sherpa-onnx），没有 LLM 参与，所以不显示
        // 「运行位置 / 在线配置 / 推理参数」这些只对大模型有意义的项。
        //
        // TODO(在线 ASR)：以后在这里接入在线语音识别——恢复本段 UI（在线端点、
        //  优先顺序、失败降级），由 prefs.onlineEnabled / preferOnline 决定走本地
        //  sherpa-onnx 还是在线 ASR，并在 SubtitleSession 里加对应的在线识别后端。
        if (taskId != AiTaskId.AUDIOBOOK_SUBTITLE) {
            ios5Section("运行位置") {
                Ios5SwitchRow(
                    title = "允许本地模型",
                    subtitle = if (activeLlm != null) "当前：${activeLlm.title}" else "还没有可用的本地模型",
                    checked = prefs.localEnabled,
                    onCheckedChange = { save(prefs.copy(localEnabled = it)) },
                )
                Ios5CellDivider()
                Ios5SwitchRow(
                    title = "允许在线模型",
                    subtitle = if (configs.any { it.configured }) "已配置 ${configs.count { it.configured }} 条在线配置" else "还没有配置在线端点",
                    checked = prefs.onlineEnabled,
                    onCheckedChange = { save(prefs.copy(onlineEnabled = it)) },
                )
                if (prefs.localEnabled && prefs.onlineEnabled) {
                    Ios5CellDivider()
                    Ios5SegmentRow(
                        title = "优先使用",
                        options = listOf("本地模型", "在线模型"),
                        selected = if (prefs.preferOnline) 1 else 0,
                        onSelect = { save(prefs.copy(preferOnline = it == 1)) },
                    )
                    Ios5StaticText(
                        if (prefs.preferOnline) "在线优先：断网、连接超时或请求失败时自动降级到本地模型。"
                        else "本地优先：本地模型失败时再尝试在线模型。",
                    )
                }
            }

            if (prefs.onlineEnabled) {
                ios5Section("在线配置") {
                    configs.forEachIndexed { index, cfg ->
                        if (index > 0) Ios5CellDivider()
                        com.aurora.music.ui.ios5.Ios5CheckRow(
                            title = cfg.name,
                            subtitle = if (cfg.configured) "${cfg.model} · ${cfg.endpoint}" else "未配置",
                            checked = prefs.onlineConfigId == cfg.id,
                            onClick = { save(prefs.copy(onlineConfigId = cfg.id)) },
                        )
                    }
                    if (!configs.any { it.configured }) {
                        Ios5CellDivider()
                        Ios5StaticText("请先到「模型管理 → 在线大模型」填写 endpoint、API Key 和模型。")
                    }
                }
            }

            ios5Section("推理参数") {
                Ios5SliderRow(
                    title = "最大输出 token",
                    valueLabel = "${prefs.maxTokens}",
                    value = prefs.maxTokens.toFloat(),
                    range = 64f..MAX_OUTPUT_TOKENS_LIMIT.toFloat(),
                    steps = 1560,
                    onValueChangeFinished = {},
                    onValueChange = { v ->
                        val rounded = if (v >= MAX_OUTPUT_TOKENS_LIMIT - 32) {
                            MAX_OUTPUT_TOKENS_LIMIT
                        } else {
                            (v / 64).roundToInt() * 64
                        }
                        save(prefs.copy(maxTokens = rounded.coerceIn(64, MAX_OUTPUT_TOKENS_LIMIT)))
                    },
                )
                Ios5CellDivider()
                Ios5SliderRow(
                    title = "采样温度",
                    valueLabel = String.format("%.1f", prefs.temperature),
                    value = prefs.temperature,
                    range = 0f..1.5f,
                    steps = 14,
                    onValueChangeFinished = {},
                    onValueChange = { v -> save(prefs.copy(temperature = (v * 10).roundToInt() / 10f)) },
                )
            }
        }

        when (taskId) {
            AiTaskId.AUDIOBOOK_SUBTITLE -> {
                ios5Section("字幕") {
                    Ios5SwitchRow(
                        title = "播放页显示字幕按钮",
                        subtitle = "关掉后播放页隐藏字幕键，也不再后台转写",
                        checked = subPrefs.enabled,
                        onCheckedChange = { scope.launch { container.settingsStore.setSubtitleEnabled(it) } },
                    )
                    Ios5CellDivider()
                    Ios5SliderRow(
                        title = "提前识别量",
                        valueLabel = "${prefs.lookAheadSec} 秒",
                        value = prefs.lookAheadSec.toFloat(),
                        range = 20f..300f,
                        steps = 13,
                        onValueChangeFinished = {},
                        onValueChange = { v ->
                            val sec = (v / 20).roundToInt() * 20
                            save(prefs.copy(lookAheadSec = sec))
                            scope.launch { container.settingsStore.setSubtitleLookAhead(sec) }
                        },
                    )
                    Ios5CellDivider()
                    Ios5SliderRow(
                        title = "识别线程",
                        valueLabel = "${prefs.threads} 线程",
                        value = prefs.threads.toFloat(),
                        range = 1f..4f,
                        steps = 2,
                        onValueChangeFinished = {},
                        onValueChange = { v ->
                            val n = v.roundToInt()
                            save(prefs.copy(threads = n))
                            scope.launch { container.settingsStore.setSubtitleThreads(n) }
                        },
                    )
                    Ios5CellDivider()
                    Ios5StaticText(
                        if (activeAsr != null) "本地 ASR：${activeAsr.title}（${activeAsr.sizeMb} MB）"
                        else "还没有可用的 ASR 模型，请先到「模型管理 → 本地模型」下载。",
                    )
                }
                subtitleCacheSection(container)
                ios5FootNote("字幕识别使用本地语音识别模型（sherpa-onnx），不经过大模型，也不联网。")
            }

            AiTaskId.AUDIOBOOK_TRANSLATION -> {
                ios5Section("翻译方式") {
                    Ios5SegmentRow(
                        title = "音频来源",
                        options = listOf("多模态直接听音频", "读取字幕文字"),
                        selected = if (prefs.effectiveMode == AiTranslationMode.ASR_TEXT) 1 else 0,
                        onSelect = {
                            save(
                                prefs.copy(
                                    translationMode = if (it == 1) AiTranslationMode.ASR_TEXT else AiTranslationMode.DIRECT_AUDIO,
                                ),
                            )
                        },
                    )
                    Ios5StaticText(
                        if (prefs.effectiveMode == AiTranslationMode.ASR_TEXT) {
                            "先用本地 ASR 生成字幕文字，再把文字交给本地或在线大模型翻译；更省算力，但会受 ASR 准确度影响。"
                        } else {
                            "把一段音频直接交给多模态大模型做 ASR + 翻译；质量更稳，但需要本地多模态模型或支持音频输入的在线模型。"
                        },
                    )
                    Ios5StaticText("在线模型如果不支持音频输入（例如普通文本模型），请选「读取字幕文字」；否则请求会失败并尝试降级。")
                }

                if (prefs.effectiveMode == AiTranslationMode.DIRECT_AUDIO) {
                    ios5Section("音频分段") {
                        Ios5SliderRow(
                            title = "目标翻译时长",
                            valueLabel = "${prefs.targetAudioSec} 秒 / 段",
                            value = prefs.targetAudioSec.toFloat(),
                            range = 5f..30f,
                            steps = 4,
                            onValueChangeFinished = {},
                            onValueChange = { v -> save(prefs.copy(targetAudioSec = (v / 5).roundToInt() * 5)) },
                        )
                    }
                } else {
                    ios5Section("字幕批量") {
                        Ios5SliderRow(
                            title = "每次请求行数",
                            valueLabel = "${prefs.linesPerRequest} 行 / 次",
                            value = prefs.linesPerRequest.toFloat(),
                            range = 4f..24f,
                            steps = 19,
                            onValueChangeFinished = {},
                            onValueChange = { v -> save(prefs.copy(linesPerRequest = v.roundToInt())) },
                        )
                        Ios5CellDivider()
                        Ios5SliderRow(
                            title = "每次请求字符上限",
                            valueLabel = "${prefs.lineCharLimit} 字",
                            value = prefs.lineCharLimit.toFloat(),
                            range = 200f..4000f,
                            steps = 37,
                            onValueChangeFinished = {},
                            onValueChange = { v ->
                                save(prefs.copy(lineCharLimit = (v / 100).roundToInt() * 100))
                            },
                        )
                        Ios5CellDivider()
                        Ios5StaticText("凑够设定行数才发请求（章节结尾或字符上限除外）；当前行还没译完时先显示原文。")
                        Ios5StaticText("文字译文存在字幕缓存里，清除字幕会一起清掉。")
                    }
                }

                ios5Section("预翻译") {
                    Ios5SliderRow(
                        title = "提前翻译时间",
                        valueLabel = "${prefs.preTranslateSec} 秒",
                        value = prefs.preTranslateSec.toFloat(),
                        range = 20f..120f,
                        steps = 9,
                        onValueChangeFinished = {},
                        onValueChange = { v -> save(prefs.copy(preTranslateSec = (v / 10).roundToInt() * 10)) },
                    )
                    if (prefs.effectiveMode == AiTranslationMode.ASR_TEXT) {
                        Ios5StaticText("文字模式下，只有批次第一行在这个时间窗内才会开始；凑够行数仍会一次发完。")
                    }
                    Ios5CellDivider()
                    Ios5SwitchRow(
                        title = "暂停直到第一句翻译完毕",
                        subtitle = "点开翻译后先暂停；播放位置所在的那一句翻译完成后自动继续。",
                        checked = prefs.pauseUntilFirst,
                        onCheckedChange = { save(prefs.copy(pauseUntilFirst = it)) },
                    )
                }

                ios5Section("目标语言") {
                    LanguageRows(
                        current = prefs.targetLanguage,
                        onSelect = { save(prefs.copy(targetLanguage = it)) },
                    )
                }

                ios5Section("显示") {
                    Ios5SliderRow(
                        title = "自动增大字体",
                        valueLabel = "${prefs.autoFontScale}%",
                        value = prefs.autoFontScale.toFloat(),
                        range = 100f..300f,
                        steps = 19,
                        onValueChangeFinished = {},
                        onValueChange = { v ->
                            save(prefs.copy(autoFontScale = (v / 10).roundToInt() * 10))
                        },
                    )
                    Ios5StaticText(
                        "读取字幕文字时，屏幕上下各 20% 留给上一句 / 下一句，当前句在中间区域里" +
                            "自动放大到能完整放下的最大字号。100% 保持默认字号。",
                    )
                }

                ios5Section("本地模型") {
                    Ios5StaticText(
                        if (activeLlm != null) "当前本地模型：${activeLlm.title}（${activeLlm.sizeGb}）"
                        else "还没有可用的本地多模态模型；在线优先时不影响使用，但无法降级。",
                    )
                }
                ios5Section("记录") {
                    AiNavRow(
                        title = "翻译记录",
                        subtitle = "最近 20 次请求、使用的模型与结果",
                        onClick = onOpenTranslationLog,
                    )
                }
                ios5Section("调试") {
                    Ios5SwitchRow(
                        title = "调试信息",
                        subtitle = "打开后在播放页翻译层底部显示模型状态、当前段和下一段的起止时间与进度，同时输出诊断日志。",
                        checked = prefs.debugInfo,
                        onCheckedChange = { save(prefs.copy(debugInfo = it)) },
                    )
                }
                if (prefs.effectiveMode == AiTranslationMode.ASR_TEXT) {
                    textTranslationCacheSection(container)
                }
                translationCacheSection(container)
            }

            AiTaskId.SONG_NAME_TRANSLATION -> {
                ios5Section("翻译模式") {
                    val translationOn by container.songTranslation.enabled.collectAsStateWithLifecycle()
                    Ios5SwitchRow(
                        title = "在曲库显示译文",
                        subtitle = "也可以点曲库右上角的 文A 切换；关闭后立即恢复原文。没有模型也能打开，已缓存的译文照常显示。",
                        checked = translationOn,
                        onCheckedChange = {
                            scope.launch { container.settingsStore.setSongTranslationEnabled(it) }
                        },
                    )
                }

                ios5Section("整库翻译") {
                    val bulk by container.songTranslation.bulk.collectAsStateWithLifecycle()
                    val remoteLibs by container.remoteLibrary.libraries.collectAsStateWithLifecycle()
                    val musicLibs = remember(remoteLibs) {
                        remoteLibs.filter { it.hasMusic }.sortedBy { it.deviceName }
                    }
                    Ios5StaticText(
                        "把曲库里所有艺人、专辑、大标题、小标题都过一遍；已经翻译过的自动跳过，" +
                            "大标题和小标题都齐了就把完整标题拼好写进缓存。会同时打开“在曲库显示译文”。",
                    )
                    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Ios5SmallButton(
                            text = "翻译本地曲库全部元数据",
                            onClick = {
                                if (bulk?.running == true) return@Ios5SmallButton
                                scope.launch {
                                    val lib = container.localLibrary
                                    val roots = container.musicRoots
                                    val plan = withContext(Dispatchers.Default) {
                                        localBulkPlan(
                                            "本地曲库",
                                            listOf(
                                                BulkTranslationStack(
                                                    songs = lib.songs,
                                                    order = albumTrackComparator(pathFirst = false),
                                                ) { albumId, tracks ->
                                                    lib.albumMerges.value[albumId]?.let { rows ->
                                                        mapMergeRows(rows, tracks)
                                                    }
                                                },
                                                BulkTranslationStack(
                                                    songs = roots.songs,
                                                    order = albumTrackComparator(pathFirst = true),
                                                ) { albumId, tracks ->
                                                    val rows = roots.fileMerges.value[albumId]
                                                    if (rows != null && mergeEnabledFor(roots.roots.value, tracks)) {
                                                        mapMergeRows(rows, tracks)
                                                    } else {
                                                        null
                                                    }
                                                },
                                            ),
                                        )
                                    }
                                    container.songTranslation.startBulk(plan)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            tone = Ios5ButtonTone.Blue,
                        )
                    }
                    if (musicLibs.isEmpty()) {
                        Ios5CellDivider()
                        Ios5StaticText("还没有发现在线曲库；同一局域网或中继里的设备同步完成后会出现在这里。")
                    } else {
                        musicLibs.forEach { remote ->
                            Ios5CellDivider()
                            Ios5Cell(
                                title = "翻译 ${remote.deviceName}",
                                subtitle = "${remote.songs.size} 首${remote.statusSuffix}",
                                onClick = {
                                    if (bulk?.running == true) return@Ios5Cell
                                    scope.launch {
                                        val plan = withContext(Dispatchers.Default) {
                                            remoteBulkPlan(
                                                label = remote.deviceName,
                                                library = remote,
                                                rowsOf = { album -> container.remoteLibrary.albumRowsFor(remote.deviceId, album) },
                                            )
                                        }
                                        container.songTranslation.startBulk(plan)
                                    }
                                },
                            )
                        }
                    }
                    val job = bulk
                    if (job != null) {
                        Ios5CellDivider()
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                                Ios5ProgressBar(
                                    progress = if (job.total <= 0) 1f else job.done.toFloat() / job.total,
                                )
                            }
                            Ios5StaticText(
                                buildString {
                                    append(job.label).append("：")
                                    if (job.total == 0) {
                                        append("没有需要翻译的条目（曲库尚未就绪时也可能为空）")
                                    } else {
                                        append(job.done).append(" / ").append(job.total).append(" 条")
                                        when {
                                            job.running -> append("，正在翻译…")
                                            job.waitingForModel -> append("，等待可用模型（已缓存的条目仍会显示）")
                                            job.done < job.total -> append("，部分条目未完成，可以再点一次重试")
                                            else -> append("，已完成")
                                        }
                                    }
                                },
                            )
                            if (job.running || job.done < job.total) {
                                Box(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Ios5SmallButton(
                                        text = "停止",
                                        onClick = { container.songTranslation.cancelBulk() },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }

                ios5Section("批量翻译") {
                    Ios5SliderRow(
                        title = "本地模型每批",
                        valueLabel = "${prefs.localBatchSize} 条",
                        value = prefs.localBatchSize.toFloat(),
                        range = 5f..20f,
                        steps = 14,
                        onValueChangeFinished = {},
                        onValueChange = { v ->
                            save(prefs.copy(localBatchSize = v.roundToInt().coerceIn(5, 20)))
                        },
                    )
                    Ios5CellDivider()
                    Ios5SliderRow(
                        title = "在线模型每批",
                        valueLabel = "${prefs.onlineBatchSize} 条",
                        value = prefs.onlineBatchSize.toFloat(),
                        range = 50f..200f,
                        steps = 14,
                        onValueChangeFinished = {},
                        onValueChange = { v ->
                            save(prefs.copy(onlineBatchSize = (v / 10).roundToInt() * 10))
                        },
                    )
                    Ios5StaticText(
                        "批量越大请求越少，但单次失败会影响更多条目。本地模型建议 5–20 条，" +
                            "在线模型建议 50–200 条；本地引擎一次只跑一批，在线最多 3 批并行。",
                    )
                }

                ios5Section("目标语言") {
                    LanguageRows(
                        current = prefs.targetLanguage,
                        onSelect = { save(prefs.copy(targetLanguage = it)) },
                    )
                }

                ios5Section("翻译缓存") {
                    val cached by container.songTranslation.translations
                        .collectAsStateWithLifecycle()
                    Ios5StaticText(
                        if (cached.isEmpty()) "还没有翻译结果。打开曲库右上角的 文A 后，屏幕上的元数据会自动翻译。"
                        else "已缓存 ${cached.size} 条原文 → 译文（当前目标语言）。",
                    )
                    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Ios5SmallButton(
                            text = "清空所有翻译结果",
                            onClick = { scope.launch { container.songTranslation.clearAll() } },
                            modifier = Modifier.fillMaxWidth(),
                            tone = Ios5ButtonTone.Red,
                        )
                    }
                    Ios5CellDivider()
                    AiNavRow(
                        title = "查看所有翻译对照",
                        subtitle = "按字母序浏览；长按查看、编辑或删除",
                        onClick = onOpenSongTranslationEntries,
                    )
                }

                ios5Section("局域网同步") {
                    val lanSync by container.settingsStore.songTranslationLanSync
                        .collectAsStateWithLifecycle(initialValue = true)
                    val syncStatus by container.translationLanSync.status
                        .collectAsStateWithLifecycle()
                    Ios5SwitchRow(
                        title = "和其他设备同步译文",
                        subtitle = "同一局域网里的 nostalgiaPod 会自动补齐翻译缓存；同一条原文冲突时永远保留本机译文。",
                        checked = lanSync,
                        onCheckedChange = {
                            scope.launch { container.settingsStore.setSongTranslationLanSync(it) }
                        },
                    )
                    if (lanSync) {
                        Ios5StaticText(
                            when {
                                syncStatus.peerName.isBlank() ->
                                    "本机 ${syncStatus.localCount} 条 · 还没有发现其他设备。"
                                syncStatus.lastSyncAt <= 0L ->
                                    "本机 ${syncStatus.localCount} 条 · 已发现 ${syncStatus.peerName}" +
                                        "（${syncStatus.peerCount} 条），等待合并。"
                                syncStatus.lastImported <= 0 ->
                                    "本机 ${syncStatus.localCount} 条 · 已和 ${syncStatus.lastDevice}" +
                                        " 核对过，没有需要补的条目。"
                                else ->
                                    "本机 ${syncStatus.localCount} 条 · 最近从 ${syncStatus.lastDevice}" +
                                        " 导入了 ${syncStatus.lastImported} 条。"
                            },
                        )
                    }
                }

                ios5Section("记录") {
                    AiNavRow(
                        title = "翻译历史",
                        subtitle = "每次大模型的请求、回包与错误",
                        onClick = onOpenSongTranslationLog,
                    )
                }

                ios5Section("本地模型") {
                    Ios5StaticText(
                        if (activeLlm != null) "当前本地模型：${activeLlm.title}（${activeLlm.sizeGb}）"
                        else "还没有可用的本地模型；在线优先时不影响使用，但无法降级。",
                    )
                }
                ios5FootNote(
                    "翻译模式开关在曲库右上角的 文A 键。平时只翻译当前屏幕上真正出现的元数据，" +
                        "未命中缓存的先显示原文，译文到达后原地替换；想一次性翻完整个曲库用上面的整库翻译。" +
                        "正在播放界面（播放页、Mini 条、横屏顶栏、队列、浮窗）默认保持原文，" +
                        "可在上面的「翻译正在播放界面」里单独打开；系统通知和桌面小部件始终使用原始元数据。",
                )
            }

            AiTaskId.SONG_INTRO -> {
                ios5Section("歌曲介绍") {
                    AiNavRow("系统提示词", "自定义输出规范与作品、乐章提示词", onOpenPrompt)
                    Ios5CellDivider()
                    AiNavRow("语音引擎与音色", "朗读解说词用的 TTS", onOpenVoice)
                    Ios5CellDivider()
                    AiNavRow("解说记录", "最近生成的解说与错误", onOpenLog)
                    Ios5CellDivider()
                    Ios5SliderRow(
                        title = "语速",
                        valueLabel = String.format("%.2f", ttsPrefs.rate) + "x",
                        value = ttsPrefs.rate,
                        range = 0.5f..2.0f,
                        steps = 15,
                        onValueChangeFinished = {},
                        onValueChange = { scope.launch { container.settingsStore.setIntroTtsRate(it) } },
                    )
                }
                songIntroEnhancedSections(
                    container = container,
                    prefs = introPrefs,
                    cacheStats = introCacheStats,
                    scope = scope,
                    onOpenCache = onOpenCache,
                )

                ios5Section("局域网同步") {
                    val lanSync by container.settingsStore.introLanSync
                        .collectAsStateWithLifecycle(initialValue = true)
                    val syncStatus by container.introCacheSync.status
                        .collectAsStateWithLifecycle()
                    Ios5SwitchRow(
                        title = "和其他设备同步解说缓存",
                        subtitle = "同一局域网里的 nostalgiaPod 会自动补齐歌曲介绍缓存；同一条介绍冲突时永远保留本机内容。",
                        checked = lanSync,
                        onCheckedChange = {
                            scope.launch { container.settingsStore.setIntroLanSync(it) }
                        },
                    )
                    if (lanSync) {
                        Ios5StaticText(
                            when {
                                syncStatus.peerName.isBlank() ->
                                    "本机 ${syncStatus.localCount} 条（详细 ${syncStatus.localDetailed} / " +
                                        "简略 ${syncStatus.localBrief}）· 还没有发现其他设备。"
                                syncStatus.lastSyncAt <= 0L ->
                                    "本机 ${syncStatus.localCount} 条 · 已发现 ${syncStatus.peerName}" +
                                        "（${syncStatus.peerCount} 条），等待合并。"
                                syncStatus.lastImported <= 0 ->
                                    "本机 ${syncStatus.localCount} 条 · 已和 ${syncStatus.lastDevice}" +
                                        " 核对过，没有需要补的条目。"
                                else ->
                                    "本机 ${syncStatus.localCount} 条 · 最近从 ${syncStatus.lastDevice}" +
                                        " 导入了 ${syncStatus.lastImported} 条。"
                            },
                        )
                    }
                }

                ios5Section("本地模型") {
                    Ios5StaticText(
                        if (activeLlm != null) "当前本地模型：${activeLlm.title}（${activeLlm.sizeGb}）"
                        else "还没有可用的本地多模态模型；本地生成需要先下载 Gemma 4。",
                    )
                }
            }

            else -> {
                ios5Section("说明") {
                    Ios5StaticText("这个任务的模型选择和推理参数已经保存；接入功能后直接读取这里的配置。")
                }
            }
        }

        ios5FootNote("每项任务的开关、优先级和参数互相独立。在线优先时，网络不可用、连接超时或请求失败会自动降级到本地模型。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.subtitleCacheSection(container: AppContainer) {
    ios5Section("字幕缓存") {
        var bytes by remember { mutableIntStateOf(container.subtitleStore.bytes().toInt()) }
        var chapters by remember { mutableIntStateOf(container.subtitleStore.chapterCount()) }
        Ios5StaticText(
            if (chapters == 0) "还没有生成过字幕。"
            else "已生成 $chapters 章，占用 ${bytes / 1024 / 1024} MB（含字幕与逐行译文）。",
        )
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Ios5SmallButton(
                text = "清除全部字幕与文字翻译",
                onClick = {
                    container.subtitleStore.clearAll()
                    bytes = container.subtitleStore.bytes().toInt()
                    chapters = container.subtitleStore.chapterCount()
                },
                modifier = Modifier.fillMaxWidth(),
                tone = Ios5ButtonTone.Red,
            )
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.textTranslationCacheSection(container: AppContainer) {
    ios5Section("文字翻译缓存") {
        val scope = rememberCoroutineScope()
        var cleared by remember { mutableIntStateOf(-1) }
        Ios5StaticText(
            if (cleared >= 0) "已清除 $cleared 章的文字翻译，字幕保留。"
            else "逐行译文和字幕存在一起；换模型不会重译，换目标语言会重译并覆盖。" +
                "清掉后下次播放会重新翻译，字幕不用重新识别。",
        )
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Ios5SmallButton(
                text = "清除文字翻译（保留字幕）",
                onClick = {
                    scope.launch {
                        cleared = withContext(Dispatchers.IO) {
                            container.subtitleStore.clearAllTranslations()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                tone = Ios5ButtonTone.Red,
            )
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.translationCacheSection(container: AppContainer) {
    ios5Section("音频翻译缓存") {
        val context = LocalContext.current
        var bytes by remember { mutableIntStateOf(TranslationCache.bytes(context).toInt()) }
        Ios5StaticText(
            if (bytes <= 0) "还没有翻译完成的音频块。"
            else "占用 ${(bytes / 1024).coerceAtLeast(1)} KB（仅「直接听音频」模式）。",
        )
        Ios5StaticText("换模型不会重译；换目标语言或手动清除才会重新生成。")
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Ios5SmallButton(
                text = "清除音频翻译缓存",
                onClick = {
                    TranslationCache.clear(context)
                    bytes = TranslationCache.bytes(context).toInt()
                },
                modifier = Modifier.fillMaxWidth(),
                tone = Ios5ButtonTone.Red,
            )
        }
    }
}

@Composable
private fun LanguageRows(current: String, onSelect: (String) -> Unit) {
    val options = listOf("简体中文", "繁體中文", "English", "日本語", "한국어")
    Column(Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, label ->
            if (index > 0) Ios5CellDivider()
            Row(
                Modifier.fillMaxWidth().clickable { onSelect(label) }.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, color = Ios5Colors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                if (current == label) {
                    Icon(Icons.Filled.Check, null, tint = Ios5Colors.IosBlue, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun SiriMemorySettings(store: SettingsStore) {
    val memory by store.siriMemory.collectAsStateWithLifecycle(initialValue = SiriMemory())
    val scope = rememberCoroutineScope()
    var draft by remember(memory) { mutableStateOf<String?>(null) }
    val editing = draft
    if (editing == null) {
        Ios5StaticText(memory.text.ifEmpty { "暂无记忆" })
        if (memory.updatedAt > 0) {
            val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(memory.updatedAt))
            Ios5StaticText("上次更新于 $date")
        }
        Ios5CellDivider()
        Ios5ActionRow("编辑记忆") { draft = memory.text }
    } else {
        Ios5Input(editing, { draft = it.limitSiriMemory() }, "输入短期记忆",
            Modifier.fillMaxWidth().padding(10.dp).height(148.dp), singleLine = false)
        Ios5ActionRow("保存") {
            scope.launch {
                store.setSiriMemory(editing)
                draft = null
            }
        }
        Ios5CellDivider()
        Ios5ActionRow("取消") { draft = null }
    }
    if (memory.text.isNotEmpty() && editing == null) {
        Ios5CellDivider()
        Ios5ActionRow("清空记忆", danger = true) { scope.launch { store.setSiriMemory("") } }
    }
}

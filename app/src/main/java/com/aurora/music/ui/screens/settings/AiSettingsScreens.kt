package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.clip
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
import com.aurora.music.data.OnlineLlmConfig
import com.aurora.music.data.SettingsStore
import com.aurora.music.data.UnifiedTtsPrefs
import com.aurora.music.data.llm.LlmDownloadSources
import com.aurora.music.data.llm.LlmModelCatalog
import com.aurora.music.data.llm.LlmModelSpec
import com.aurora.music.data.llm.LlmModelStore
import com.aurora.music.data.llm.TranslationCache
import com.aurora.music.data.subtitle.AsrModelCatalog
import com.aurora.music.data.subtitle.AsrModelSpec
import com.aurora.music.data.subtitle.AsrModelStore
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5ButtonTone
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Colors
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

private fun installedLocalSummary(container: com.aurora.music.data.AppContainer): String {
    val names = LlmModelCatalog.all.filter { container.llmModels.isInstalled(it) }
        .map { it.shortTitle }
    return if (names.isEmpty()) "尚未下载模型" else names.joinToString("、")
}

private fun installedAsrSummary(container: com.aurora.music.data.AppContainer): String {
    val names = AsrModelCatalog.all.filter { container.asrModels.isInstalled(it) }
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
    onOpenAsr: () -> Unit,
    onOpenTask: (String) -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val configs by container.settingsStore.onlineLlmConfigs
        .collectAsStateWithLifecycle(initialValue = listOf(OnlineLlmConfig.default()))
    val tasks by container.settingsStore.aiTasks.collectAsStateWithLifecycle(initialValue = emptyMap())
    // 下载完成 / 删除后要刷新「已下载模型型号」副标题。
    container.llmModels.states.collectAsStateWithLifecycle()
    container.asrModels.states.collectAsStateWithLifecycle()

    Ios5SettingsPage(title = "AI智能", onBack = onBack) {
        ios5Section("模型管理") {
            AiNavRow("本地多模态大模型", installedLocalSummary(container), onOpenLocal)
            Ios5CellDivider()
            AiNavRow("在线大模型", onlineSummary(configs), onOpenOnline)
            Ios5CellDivider()
            AiNavRow("语音转文字小模型", installedAsrSummary(container), onOpenAsr)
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
        ios5FootNote("模型管理只负责下载与连接；每个任务单独选择用本地还是在线模型。在线优先时，网络不可用或连接超时会自动降级到本地模型。有声书字幕是本地离线识别，固定使用「语音转文字小模型」。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

/** 本地多模态大模型：下载、选择、删除，以及每个模型单独的上下文大小。 */
@Composable
fun LocalLlmSettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    if (!com.aurora.music.data.llm.LlmCapability.isSupported) {
        Ios5SettingsPage(title = "本地多模态大模型", onBack = onBack) {
            ios5Section("本地大模型") {
                Ios5StaticText(com.aurora.music.data.llm.LlmCapability.unsupportedReason ?: "本机不支持本地大模型。")
            }
        }
        return
    }
    val prefs by container.settingsStore.multimodalPrefs.collectAsStateWithLifecycle(
        initialValue = SettingsStore.MultimodalPrefs(),
    )
    val states by container.llmModels.states.collectAsStateWithLifecycle()
    val contexts by container.settingsStore.localLlmContextTokens
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val scope = rememberCoroutineScope()
    val activeSpec = remember(prefs.modelId, states) { container.llmModels.pickUsable(prefs.modelId) }
    val installed = LlmModelCatalog.all.filter { container.llmModels.isInstalled(it) }

    Ios5SettingsPage(title = "本地多模态大模型", onBack = onBack) {
        ios5Section("模型") {
            Ios5StaticText(
                if (activeSpec != null) "当前使用：${activeSpec.title}（${activeSpec.sizeGb}）"
                else "还没有可用的模型。下载一个 Gemma 4 后才能在任务里启用本地模型。",
            )
            LlmModelCatalog.all.forEach { spec ->
                Ios5CellDivider()
                LlmModelRow(
                    spec = spec,
                    state = states[spec.id] ?: if (container.llmModels.isInstalled(spec)) {
                        LlmModelStore.ModelState.Installed
                    } else {
                        LlmModelStore.ModelState.NotInstalled
                    },
                    active = activeSpec?.id == spec.id,
                    onSelect = { scope.launch { container.settingsStore.setMultimodalModelId(spec.id) } },
                    onDownload = { container.llmModels.startDownload(spec, prefs.source) },
                    onCancel = { container.llmModels.cancel() },
                    onDelete = {
                        scope.launch {
                            container.llmModels.delete(spec)
                            if (prefs.modelId == spec.id) container.settingsStore.setMultimodalModelId("")
                        }
                    },
                )
            }
        }

        ios5Section("上下文大小") {
            if (installed.isEmpty()) {
                Ios5StaticText("下载模型后，可以在这里给每个模型单独设置上下文长度。")
            } else {
                installed.forEachIndexed { index, spec ->
                    if (index > 0) Ios5CellDivider()
                    val tokens = contexts[spec.id] ?: prefs.contextTokens
                    Ios5SliderRow(
                        title = spec.shortTitle,
                        valueLabel = "$tokens tokens",
                        value = tokens.toFloat(),
                        range = 2048f..32768f,
                        steps = 14,
                        onValueChangeFinished = {},
                        onValueChange = { v ->
                            scope.launch {
                                container.settingsStore.setLocalLlmContextTokens(
                                    spec.id,
                                    (v / 2048).roundToInt() * 2048,
                                )
                            }
                        },
                    )
                }
            }
            Ios5StaticText("上下文越大越占内存；加载后改这里会重新加载模型。任务里的最大输出 token 会自动受上下文限制。")
        }

        ios5Section("下载源") {
            LlmDownloadSources.all.forEach { src ->
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { scope.launch { container.settingsStore.setMultimodalSource(src.id) } }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(src.label, color = Ios5Colors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    if (prefs.source == src.id) {
                        Icon(Icons.Filled.Check, null, tint = Ios5Colors.IosBlue, modifier = Modifier.size(18.dp))
                    }
                }
                Ios5CellDivider()
            }
        }

        ios5Section("推理") {
            Ios5SwitchRow(
                title = "使用 GPU 加速",
                subtitle = "默认开启。部分 Adreno 机型的 Vulkan 驱动会直接把 :llm 进程带崩；真崩过一次后会暂时改用 CPU，重新开关本项即可再试 GPU。",
                checked = prefs.useGpu,
                onCheckedChange = { scope.launch { container.settingsStore.setMultimodalUseGpu(it) } },
            )
        }

        ios5Section("占用") {
            Ios5StaticText("已下载模型占用 ${String.format("%.1f", container.llmModels.installedBytes() / 1_000_000_000.0)} GB。模型只在本机推理，音频不会上传。")
        }
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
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

/** 语音转文字小模型：只负责下载 / 选择 / 删除 ASR 权重。 */
@Composable
fun AsrModelSettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val prefs by container.settingsStore.subtitlePrefs.collectAsStateWithLifecycle(
        initialValue = SettingsStore.SubtitlePrefs(),
    )
    val states by container.asrModels.states.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val activeSpec = remember(prefs.modelId, states) { container.asrModels.pickUsable(prefs.modelId) }

    Ios5SettingsPage(title = "语音转文字小模型", onBack = onBack) {
        ios5Section("模型") {
            Ios5StaticText(
                if (activeSpec != null) "当前使用：${activeSpec.title}（${activeSpec.sizeMb} MB）"
                else "还没有可用的模型。下载一个后才能生成字幕。",
            )
            AsrModelCatalog.all.forEach { spec ->
                Ios5CellDivider()
                AsrModelRow(
                    spec = spec,
                    state = states[spec.id] ?: if (container.asrModels.isInstalled(spec)) {
                        AsrModelStore.ModelState.Installed
                    } else {
                        AsrModelStore.ModelState.NotInstalled
                    },
                    active = activeSpec?.id == spec.id,
                    onSelect = { scope.launch { container.settingsStore.setSubtitleModelId(spec.id) } },
                    onDownload = { container.asrModels.startDownload(spec, prefs.source) },
                    onCancel = { container.asrModels.cancel() },
                    onDelete = {
                        scope.launch {
                            container.asrModels.delete(spec)
                            if (prefs.modelId == spec.id) container.settingsStore.setSubtitleModelId("")
                        }
                    },
                )
            }
        }

        ios5Section("下载源") {
            AsrModelStore.SOURCES.forEach { src ->
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { scope.launch { container.settingsStore.setSubtitleSource(src.id) } }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(src.label, color = Ios5Colors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    if (prefs.source == src.id) {
                        Icon(Icons.Filled.Check, null, tint = Ios5Colors.IosBlue, modifier = Modifier.size(18.dp))
                    }
                }
                Ios5CellDivider()
            }
        }
        ios5FootNote("字幕与翻译共用这份 ASR 结果。提前识别量、线程数在「模型配置 → 有声书字幕」里调整。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

@Composable
private fun AsrModelRow(
    spec: AsrModelSpec,
    state: AsrModelStore.ModelState,
    active: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val installed = state is AsrModelStore.ModelState.Installed
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(18.dp).clip(CircleShape)
                    .background(if (active) Ios5Colors.IosBlue else Ios5Colors.TextSecondary.copy(alpha = 0.25f))
                    .clickable(enabled = installed, onClick = onSelect),
                contentAlignment = Alignment.Center,
            ) {
                if (active) Icon(Icons.Filled.Check, null, tint = androidx.compose.ui.graphics.Color.White, modifier = Modifier.size(12.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(spec.title, color = Ios5Colors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text("${spec.sizeMb} MB · ${spec.languages}", color = Ios5Colors.TextSecondary, fontSize = 12.sp)
                Text(spec.note, color = Ios5Colors.TextSecondary, fontSize = 11.sp, lineHeight = 15.sp)
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            when (state) {
                is AsrModelStore.ModelState.Downloading -> {
                    val pct = if (state.totalBytes > 0) {
                        (state.doneBytes * 100 / state.totalBytes).coerceIn(0, 99)
                    } else 0
                    Text(
                        "$pct% · ${state.doneBytes / 1024 / 1024}/${state.totalBytes / 1024 / 1024} MB",
                        color = Ios5Colors.TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f),
                    )
                    Ios5SmallButton(text = "取消", onClick = onCancel, tone = Ios5ButtonTone.Grey)
                }
                is AsrModelStore.ModelState.Failed -> {
                    Text(state.message, color = Ios5Colors.TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Ios5SmallButton(text = "重试", onClick = onDownload, tone = Ios5ButtonTone.Blue)
                }
                is AsrModelStore.ModelState.Installed -> {
                    Text(
                        if (active) "使用中" else "已安装",
                        color = if (active) Ios5Colors.IosBlue else Ios5Colors.TextSecondary,
                        fontSize = 12.sp, modifier = Modifier.weight(1f),
                    )
                    Ios5SmallButton(text = "删除", onClick = onDelete, tone = Ios5ButtonTone.Grey)
                }
                else -> {
                    Spacer(Modifier.weight(1f))
                    Ios5SmallButton(text = "下载", onClick = onDownload, tone = Ios5ButtonTone.Blue)
                }
            }
        }
    }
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
    onOpenTranslationLog: () -> Unit = {},
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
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
    val scope = rememberCoroutineScope()
    fun save(next: AiTaskPrefs) = scope.launch { container.settingsStore.setAiTask(taskId, next) }

    Ios5SettingsPage(title = entry.title, onBack = onBack) {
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
                    range = 64f..8192f,
                    steps = 126,
                    onValueChangeFinished = {},
                    onValueChange = { v -> save(prefs.copy(maxTokens = (v / 64).roundToInt() * 64)) },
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
                        else "还没有可用的 ASR 模型，请先到「模型管理 → 语音转文字小模型」下载。",
                    )
                }
                subtitleCacheSection(container)
                ios5FootNote("字幕识别使用本地语音转文字小模型（sherpa-onnx），不经过大模型，也不联网。")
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

            AiTaskId.SONG_INTRO -> {
                ios5Section("歌曲介绍") {
                    AiNavRow("系统提示词", "自定义电台撰稿提示词", onOpenPrompt)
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
private fun LlmModelRow(
    spec: LlmModelSpec,
    state: LlmModelStore.ModelState,
    active: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val installed = state is LlmModelStore.ModelState.Installed
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(18.dp).clip(CircleShape)
                    .background(if (active) Ios5Colors.IosBlue else Ios5Colors.TextSecondary.copy(alpha = 0.25f))
                    .clickable(enabled = installed, onClick = onSelect),
                contentAlignment = Alignment.Center,
            ) {
                if (active) {
                    Icon(Icons.Filled.Check, null, tint = androidx.compose.ui.graphics.Color.White, modifier = Modifier.size(12.dp))
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(spec.title, color = Ios5Colors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text("${spec.sizeGb} · ${spec.minRamGb} GB 内存起步", color = Ios5Colors.TextSecondary, fontSize = 12.sp)
                Text(spec.note, color = Ios5Colors.TextSecondary, fontSize = 11.sp, lineHeight = 15.sp)
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            when (state) {
                is LlmModelStore.ModelState.Downloading -> {
                    val pct = if (state.totalBytes > 0) {
                        (state.doneBytes * 100 / state.totalBytes).coerceIn(0, 99)
                    } else 0
                    Text(
                        "$pct% · ${state.doneBytes / 1_000_000}/${state.totalBytes / 1_000_000} MB",
                        color = Ios5Colors.TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f),
                    )
                    Ios5SmallButton(text = "取消", onClick = onCancel, tone = Ios5ButtonTone.Grey)
                }
                is LlmModelStore.ModelState.Failed -> {
                    Text(state.message, color = Ios5Colors.TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Ios5SmallButton(text = "重试", onClick = onDownload, tone = Ios5ButtonTone.Blue)
                }
                is LlmModelStore.ModelState.Installed -> {
                    Text(
                        if (active) "使用中" else "已安装",
                        color = if (active) Ios5Colors.IosBlue else Ios5Colors.TextSecondary,
                        fontSize = 12.sp, modifier = Modifier.weight(1f),
                    )
                    Ios5SmallButton(text = "删除", onClick = onDelete, tone = Ios5ButtonTone.Grey)
                }
                else -> {
                    Spacer(Modifier.weight(1f))
                    Ios5SmallButton(text = "下载", onClick = onDownload, tone = Ios5ButtonTone.Blue)
                }
            }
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

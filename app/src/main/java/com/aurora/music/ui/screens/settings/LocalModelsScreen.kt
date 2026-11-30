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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.SettingsStore
import com.aurora.music.data.llm.LlmCapability
import com.aurora.music.data.llm.LlmDownloadSources
import com.aurora.music.data.llm.model.LocalDownloadSource
import com.aurora.music.data.llm.model.LocalModelItem
import com.aurora.music.data.llm.model.LocalModelState
import com.aurora.music.data.llm.model.LocalModelTask
import com.aurora.music.data.subtitle.AsrModelStore
import com.aurora.music.ui.ios5.Ios5ButtonTone
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5SliderRow
import com.aurora.music.ui.ios5.Ios5SmallButton
import com.aurora.music.ui.ios5.Ios5StaticText
import com.aurora.music.ui.ios5.Ios5SwitchRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** 统一模型管理页的展示范围；旧入口用它做深链定位。 */
enum class LocalModelSection {
    ALL,
    GENERATION,
    SPEECH_TO_TEXT,
}

/**
 * 本地模型统一管理页：生成模型（Gemma）和语音识别模型（SenseVoice / Whisper）
 * 共用一套列表、状态、下载源和删除操作。
 */
@Composable
fun LocalModelsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    section: LocalModelSection = LocalModelSection.ALL,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val items by container.localModels.items.collectAsStateWithLifecycle()
    val mm by container.settingsStore.multimodalPrefs.collectAsStateWithLifecycle(
        initialValue = SettingsStore.MultimodalPrefs(),
    )
    val subPrefs by container.settingsStore.subtitlePrefs.collectAsStateWithLifecycle(
        initialValue = SettingsStore.SubtitlePrefs(),
    )
    val contexts by container.settingsStore.localLlmContextTokens
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val scope = rememberCoroutineScope()

    // 存储目录迁移 / 外部删除后，Store 的 states 不一定变化；进入页面时重算一次。
    LaunchedEffect(Unit) { container.localModels.refresh() }

    val showGeneration = section != LocalModelSection.SPEECH_TO_TEXT
    val showSpeech = section != LocalModelSection.GENERATION
    val generationItems = items.filter { it.task == LocalModelTask.GENERATION }
    val speechItems = items.filter { it.task == LocalModelTask.SPEECH_TO_TEXT }
    val activeGeneration = container.localModels.pickUsable(LocalModelTask.GENERATION, mm.modelId)
    val activeSpeech = container.localModels.pickUsable(LocalModelTask.SPEECH_TO_TEXT, subPrefs.modelId)
    val title = when (section) {
        LocalModelSection.ALL -> "本地模型"
        LocalModelSection.GENERATION -> "生成模型"
        LocalModelSection.SPEECH_TO_TEXT -> "语音识别模型"
    }

    Ios5SettingsPage(title = title, onBack = onBack) {
        if (showGeneration) {
            ios5Section("生成模型") {
                if (!LlmCapability.isSupported) {
                    Ios5StaticText(LlmCapability.unsupportedReason ?: "本机不支持本地大模型。")
                } else {
                    Ios5StaticText(
                        if (activeGeneration != null) "当前使用：${activeGeneration.title}"
                        else "还没有可用的生成模型。下载后才能在有声书翻译、歌曲介绍里启用本地模型。",
                    )
                    generationItems.forEach { item ->
                        Ios5CellDivider()
                        LocalModelRow(
                            item = item,
                            active = activeGeneration?.key == item.key,
                            onSelect = {
                                scope.launch {
                                    container.settingsStore.setMultimodalModelId(item.rawId)
                                }
                            },
                            onDownload = { container.localModels.startDownload(item.key, mm.source) },
                            onCancel = { container.localModels.cancel(item.key) },
                            onDelete = {
                                scope.launch {
                                    container.localModels.delete(item.key)
                                    if (mm.modelId == item.rawId) {
                                        container.settingsStore.setMultimodalModelId("")
                                    }
                                }
                            },
                        )
                    }
                }
            }

            if (LlmCapability.isSupported) {
                sourceSection(
                    title = "生成模型下载源",
                    sources = LlmDownloadSources.all.map { LocalDownloadSource(it.id, it.label) },
                    selectedId = mm.source,
                    onSelect = { id -> scope.launch { container.settingsStore.setMultimodalSource(id) } },
                )
                generationContextSection(
                    installed = generationItems.filter { it.state is LocalModelState.Installed },
                    prefs = mm,
                    contexts = contexts,
                    onSet = { id, tokens ->
                        scope.launch { container.settingsStore.setLocalLlmContextTokens(id, tokens) }
                    },
                )
                ios5Section("推理") {
                    Ios5SwitchRow(
                        title = "使用 GPU 加速",
                        subtitle = "默认开启。部分 Adreno 机型的 Vulkan 驱动会直接把 :llm 进程带崩；真崩过一次后会暂时改用 CPU，重新开关本项即可再试 GPU。",
                        checked = mm.useGpu,
                        onCheckedChange = { scope.launch { container.settingsStore.setMultimodalUseGpu(it) } },
                    )
                }
            }
        }

        if (showSpeech) {
            ios5Section("语音识别模型") {
                Ios5StaticText(
                    if (activeSpeech != null) "当前使用：${activeSpeech.title}"
                    else "还没有可用的语音识别模型。下载后才能生成有声书字幕。",
                )
                speechItems.forEach { item ->
                    Ios5CellDivider()
                    LocalModelRow(
                        item = item,
                        active = activeSpeech?.key == item.key,
                        onSelect = {
                            scope.launch {
                                container.settingsStore.setSubtitleModelId(item.rawId)
                            }
                        },
                        onDownload = { container.localModels.startDownload(item.key, subPrefs.source) },
                        onCancel = { container.localModels.cancel(item.key) },
                        onDelete = {
                            scope.launch {
                                container.localModels.delete(item.key)
                                if (subPrefs.modelId == item.rawId) {
                                    container.settingsStore.setSubtitleModelId("")
                                }
                            }
                        },
                    )
                }
            }
            sourceSection(
                title = "语音识别模型下载源",
                sources = AsrModelStore.SOURCES.map { LocalDownloadSource(it.id, it.label) },
                selectedId = subPrefs.source,
                onSelect = { id -> scope.launch { container.settingsStore.setSubtitleSource(id) } },
            )
            ios5FootNote("字幕与翻译共用这份 ASR 结果。提前识别量、线程数在「模型配置 → 有声书字幕」里调整。")
        }

        ios5Section("占用") {
            Ios5StaticText(
                "已下载模型占用 ${formatModelBytes(container.localModels.installedBytes())}。" +
                    "模型只在本机推理，音频不会上传。",
            )
        }
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

private fun LazyListScope.sourceSection(
    title: String,
    sources: List<LocalDownloadSource>,
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    ios5Section(title) {
        sources.forEachIndexed { index, src ->
            if (index > 0) Ios5CellDivider()
            Row(
                Modifier.fillMaxWidth()
                    .clickable { onSelect(src.id) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    src.label,
                    color = Ios5Colors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                if (selectedId == src.id) {
                    Icon(
                        Icons.Filled.Check,
                        null,
                        tint = Ios5Colors.IosBlue,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

private fun LazyListScope.generationContextSection(
    installed: List<LocalModelItem>,
    prefs: SettingsStore.MultimodalPrefs,
    contexts: Map<String, Int>,
    onSet: (String, Int) -> Unit,
) {
    ios5Section("上下文大小") {
        if (installed.isEmpty()) {
            Ios5StaticText("下载模型后，可以在这里给每个模型单独设置上下文长度。")
        } else {
            installed.forEachIndexed { index, item ->
                if (index > 0) Ios5CellDivider()
                val tokens = contexts[item.rawId] ?: prefs.contextTokens
                Ios5SliderRow(
                    title = item.title.substringBefore("（"),
                    valueLabel = "$tokens tokens",
                    value = tokens.toFloat(),
                    range = 2048f..32768f,
                    steps = 14,
                    onValueChangeFinished = {},
                    onValueChange = { v ->
                        onSet(item.rawId, (v / 2048).roundToInt() * 2048)
                    },
                )
            }
        }
        Ios5StaticText("上下文越大越占内存；加载后改这里会重新加载模型。任务里的最大输出 token 会自动受上下文限制。")
    }
}

@Composable
private fun LocalModelRow(
    item: LocalModelItem,
    active: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val installed = item.state is LocalModelState.Installed
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(18.dp).clip(CircleShape)
                    .background(if (active) Ios5Colors.IosBlue else Ios5Colors.TextSecondary.copy(alpha = 0.25f))
                    .clickable(enabled = installed, onClick = onSelect),
                contentAlignment = Alignment.Center,
            ) {
                if (active) {
                    Icon(
                        Icons.Filled.Check,
                        null,
                        tint = androidx.compose.ui.graphics.Color.White,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    item.title,
                    color = Ios5Colors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    item.subtitle,
                    color = Ios5Colors.TextSecondary,
                    fontSize = 12.sp,
                )
                if (item.badges.isNotEmpty()) {
                    Text(
                        item.badges.joinToString(" · "),
                        color = Ios5Colors.IosBlue,
                        fontSize = 11.sp,
                    )
                }
                Text(
                    item.note,
                    color = Ios5Colors.TextSecondary,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (val state = item.state) {
                is LocalModelState.Downloading -> {
                    val pct = if (state.totalBytes > 0) {
                        (state.doneBytes * 100 / state.totalBytes).coerceIn(0, 99)
                    } else {
                        0
                    }
                    Text(
                        "$pct% · ${formatModelBytes(state.doneBytes)} / ${formatModelBytes(state.totalBytes)}",
                        color = Ios5Colors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Ios5SmallButton(text = "取消", onClick = onCancel, tone = Ios5ButtonTone.Grey)
                }

                is LocalModelState.Failed -> {
                    Text(
                        state.message,
                        color = Ios5Colors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Ios5SmallButton(text = "重试", onClick = onDownload, tone = Ios5ButtonTone.Blue)
                }

                LocalModelState.Installed -> {
                    Text(
                        if (active) "使用中" else "已安装",
                        color = if (active) Ios5Colors.IosBlue else Ios5Colors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Ios5SmallButton(text = "删除", onClick = onDelete, tone = Ios5ButtonTone.Grey)
                }

                LocalModelState.NotInstalled -> {
                    Spacer(Modifier.weight(1f))
                    Ios5SmallButton(text = "下载", onClick = onDownload, tone = Ios5ButtonTone.Blue)
                }
            }
        }
    }
}

private fun formatModelBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format("%.1f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> "${bytes / 1_000_000} MB"
    else -> "${(bytes / 1024).coerceAtLeast(1)} KB"
}

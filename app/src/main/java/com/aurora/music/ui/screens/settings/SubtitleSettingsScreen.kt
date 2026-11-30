package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.SettingsStore
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5ButtonTone
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5SliderRow
import com.aurora.music.ui.ios5.Ios5SmallButton
import com.aurora.music.ui.ios5.Ios5StaticText
import com.aurora.music.ui.ios5.Ios5SwitchRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * 设置 → 有声书设置 → 离线字幕。
 *
 * 运行时（sherpa-onnx）随 APK；模型权重按需下载（HF / hf-mirror），
 * 只保留一个"当前使用"的模型，其余可以随时删。
 */
@Composable
fun SubtitleSettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onOpenModels: () -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val prefs by container.settingsStore.subtitlePrefs.collectAsStateWithLifecycle(
        initialValue = SettingsStore.SubtitlePrefs(),
    )
    val states by container.asrModels.states.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val activeSpec = remember(prefs.modelId, states) { container.asrModels.pickUsable(prefs.modelId) }
    var cacheBytes by remember { mutableIntStateOf(container.subtitleStore.bytes().toInt()) }
    var cacheChapters by remember { mutableIntStateOf(container.subtitleStore.chapterCount()) }

    Ios5SettingsPage(title = "离线字幕", onBack = onBack) {
        ios5Section("字幕") {
            Ios5SwitchRow(
                title = "播放页显示字幕按钮",
                subtitle = "关掉后播放页隐藏字幕键，也不再后台转写",
                checked = prefs.enabled,
                onCheckedChange = { v -> scope.launch { container.settingsStore.setSubtitleEnabled(v) } },
            )
            Ios5CellDivider()
            Ios5SliderRow(
                title = "提前识别量",
                valueLabel = "${prefs.lookAheadSec} 秒",
                value = prefs.lookAheadSec.toFloat(),
                range = 20f..300f,
                // 20..300 step 20 → 15 个位置 → steps = 13
                steps = 13,
                onValueChangeFinished = {},
                onValueChange = { v ->
                    scope.launch {
                        container.settingsStore.setSubtitleLookAhead((v / 20).roundToInt() * 20)
                    }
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
                    scope.launch { container.settingsStore.setSubtitleThreads(v.roundToInt()) }
                },
            )
        }

        ios5Section("模型") {
            Ios5StaticText(
                if (activeSpec != null) "当前使用：${activeSpec.title}（${activeSpec.sizeMb} MB）"
                else "还没有可用的模型。",
            )
            Ios5CellDivider()
            Ios5ActionRow(title = "管理 / 选择语音识别模型", onClick = onOpenModels)
        }

        ios5Section("字幕缓存") {
            Ios5StaticText(
                if (cacheChapters == 0) "还没有生成过字幕。"
                else "已生成 $cacheChapters 章，占用 ${cacheBytes / 1024 / 1024} MB。"
            )
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Ios5SmallButton(
                    text = "清除全部字幕缓存",
                    onClick = {
                        container.subtitleStore.clearAll()
                        cacheBytes = container.subtitleStore.bytes().toInt()
                        cacheChapters = container.subtitleStore.chapterCount()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    tone = Ios5ButtonTone.Red,
                )
            }
        }
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

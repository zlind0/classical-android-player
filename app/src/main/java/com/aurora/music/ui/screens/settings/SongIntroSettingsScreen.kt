package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.AppContainer
import com.aurora.music.data.INTRO_REPEAT_INTERVAL_OPTIONS
import com.aurora.music.data.IntroColdStartMode
import com.aurora.music.data.SongIntroCacheDb
import com.aurora.music.data.SongIntroPrefs
import com.aurora.music.data.UnifiedTtsPrefs
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5Dialog
import com.aurora.music.ui.ios5.Ios5Group
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5CheckRow
import com.aurora.music.ui.ios5.Ios5NavRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5SliderRow
import com.aurora.music.ui.ios5.Ios5StaticText
import com.aurora.music.ui.ios5.Ios5SwitchRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun SongIntroSettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    confirm: (String) -> Unit = {},
    onOpenPrompt: () -> Unit = {},
    onOpenVoice: () -> Unit = {},
    onOpenLog: () -> Unit = {},
    onOpenCache: () -> Unit = {},
    onOpenModel: () -> Unit = {},
) {
    val context = LocalContext.current
    val container = remember { (context.applicationContext as AuroraApplication).container }
    val store = container.settingsStore
    val intro = container.songIntro
    val prefs by store.songIntroPrefs.collectAsStateWithLifecycle(initialValue = SongIntroPrefs())
    val ttsPrefs by store.unifiedTts.collectAsStateWithLifecycle(initialValue = UnifiedTtsPrefs())
    val logCount by container.songIntroLog.entries.collectAsStateWithLifecycle()
    val cacheStats by container.songIntroCache.stats.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    Ios5SettingsPage("歌曲介绍", onBack) {
        ios5Section("模型") {
            Ios5StaticText(
                "本地 / 在线模型与推理参数在「设置 → AI智能 → 模型配置 → 歌曲介绍」里调整。",
            )
        }

        ios5Section("提示词") {
            Ios5NavRow(
                title = "系统提示词",
                subtitle = if (prefs.promptCustomized) "已自定义，点击编辑" else "默认，点击编辑",
                onClick = onOpenPrompt,
            )
        }

        songIntroEnhancedSections(
            container = container,
            prefs = prefs,
            cacheStats = cacheStats,
            scope = scope,
            confirm = confirm,
            onOpenCache = onOpenCache,
        )

        ios5Section("语音") {
            Ios5SliderRow(
                title = "语速",
                valueLabel = String.format("%.2f", ttsPrefs.rate) + "x",
                value = ttsPrefs.rate,
                range = 0.5f..2.0f,
                steps = 15,
                onValueChange = { scope.launch { store.setIntroTtsRate(it) } },
            )
            Ios5CellDivider()
            Ios5NavRow(
                title = "语音引擎与音色",
                subtitle = ttsPrefs.voice.ifBlank {
                    if (ttsPrefs.engine == com.aurora.music.data.TTS_ENGINE_INTERNAL) "内置晓晓（默认）" else "系统默认"
                },
                onClick = onOpenVoice,
            )
            Ios5CellDivider()
            Ios5ActionRow(
                title = "试听当前语音",
                onClick = {
                    intro.testTts("这里是歌曲介绍试听。如果能听到这句话，说明语音与语速设置已经生效。")
                },
            )
        }

        ios5Section("记录") {
            Ios5NavRow(
                title = "解说记录",
                subtitle = if (logCount.isEmpty()) "暂无" else "最近 ${logCount.size} 条",
                onClick = onOpenLog,
            )
        }

        ios5FootNote("播放页循环与喜欢之间的问号即解说键：点一次开始一次性介绍（外圈旋转），播完自动关闭；进行中再点切换为常开（? ON），每次切入下一曲前先播介绍再放音乐；再点关闭。语速音调音色与电子书听书共用同一设置。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

internal fun LazyListScope.songIntroEnhancedSections(
    container: AppContainer,
    prefs: SongIntroPrefs,
    cacheStats: SongIntroCacheDb.CacheStats,
    scope: CoroutineScope,
    confirm: (String) -> Unit = {},
    onOpenCache: () -> Unit = {},
) {
    val store = container.settingsStore
    ios5Section("连播与乐章") {
        var choosingInterval by remember { mutableStateOf(false) }
        Ios5NavRow(
            title = "重复讲解避免间隔",
            subtitle = introRepeatIntervalLabel(prefs.repeatIntervalMinutes),
            onClick = { choosingInterval = true },
        )
        if (choosingInterval) {
            Ios5Dialog(onDismiss = { choosingInterval = false }) {
                Ios5Group(Modifier.padding(horizontal = 16.dp).width(280.dp)) {
                    Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                        Ios5StaticText("重复讲解避免间隔")
                        INTRO_REPEAT_INTERVAL_OPTIONS.forEach { minutes ->
                            Ios5CellDivider()
                            Ios5CheckRow(
                                title = introRepeatIntervalLabel(minutes),
                                checked = prefs.repeatIntervalMinutes == minutes,
                                onClick = {
                                    choosingInterval = false
                                    scope.launch { store.setIntroRepeatIntervalMinutes(minutes) }
                                },
                            )
                        }
                    }
                }
            }
        }
        Ios5CellDivider()
        Ios5SwitchRow(
            title = "大曲目中小乐章简略介绍",
            subtitle = "合并曲目生成作品分段与乐章讲解，间隔内跳过重复的作品分段",
            checked = prefs.briefMinorIntro,
            onCheckedChange = { scope.launch { store.setIntroBriefMinor(it) } },
        )
        Ios5CellDivider()
        Ios5SwitchRow(
            title = "手动切歌时仍然自动介绍",
            subtitle = "常开模式下手动切歌也立即先介绍；关闭则仅自然播完切歌时介绍",
            checked = prefs.autoIntroOnManualSkip,
            onCheckedChange = { scope.launch { store.setIntroAutoOnManualSkip(it) } },
        )
        Ios5CellDivider()
        Ios5SliderRow(
            title = "提前准备时间",
            valueLabel = "${prefs.prefetchLeadSec} 秒",
            value = prefs.prefetchLeadSec.toFloat(),
            range = 15f..120f,
            steps = 20,
            onValueChange = { v ->
                val sec = ((v / 5f).roundToInt() * 5).coerceIn(15, 120)
                scope.launch { store.setIntroPrefetchLeadSec(sec) }
            },
        )
    }

    ios5Section("冷启动（介绍尚未生成）") {
        Ios5CheckRow(
            title = "先播放，介绍就绪后插播",
            subtitle = "默认。新曲立即播放；介绍生成后暂停音乐播报，结束后继续",
            checked = prefs.coldStartMode == IntroColdStartMode.PLAY_THEN_INTRO,
            onClick = { scope.launch { store.setIntroColdStartMode(IntroColdStartMode.PLAY_THEN_INTRO) } },
        )
        Ios5CellDivider()
        Ios5CheckRow(
            title = "先报曲名，再等待介绍",
            subtitle = "仅在没有缓存、需要现场生成时先报曲名；有缓存则直接播介绍",
            checked = prefs.coldStartMode == IntroColdStartMode.TITLE_THEN_WAIT,
            onClick = { scope.launch { store.setIntroColdStartMode(IntroColdStartMode.TITLE_THEN_WAIT) } },
        )
        Ios5CellDivider()
        Ios5CheckRow(
            title = "等待介绍生成",
            subtitle = "新曲保持静音，介绍生成并播完后再开始播放",
            checked = prefs.coldStartMode == IntroColdStartMode.WAIT,
            onClick = { scope.launch { store.setIntroColdStartMode(IntroColdStartMode.WAIT) } },
        )
    }

    ios5Section("介绍缓存") {
        Ios5SwitchRow(
            title = "开启介绍缓存",
            subtitle = "按标题缓存介绍文本（作品进详细，乐章进简略）",
            checked = prefs.cacheEnabled,
            onCheckedChange = { scope.launch { store.setIntroCacheEnabled(it) } },
        )
        Ios5CellDivider()
        Ios5NavRow(
            title = "查看介绍缓存",
            subtitle = if (cacheStats.total == 0) "暂无已缓存介绍" else "共 ${cacheStats.total} 条（详细 ${cacheStats.detailed} 条 / 简略 ${cacheStats.brief} 条）",
            onClick = onOpenCache,
        )
        Ios5CellDivider()
        Ios5ActionRow(
            title = "清空介绍缓存",
            danger = true,
            onClick = {
                container.songIntro.onIntroCacheCleared()
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    container.songIntroCache.clearAll()
                }
                confirm("已清空介绍缓存")
            },
        )
    }
}

private fun introRepeatIntervalLabel(minutes: Int): String =
    if (minutes == 0) "0 分钟（允许重复）" else "$minutes 分钟"

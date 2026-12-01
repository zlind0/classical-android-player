package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.DEFAULT_SONG_INTRO_COMPOSITION_PROMPT
import com.aurora.music.data.DEFAULT_SONG_INTRO_MOVEMENT_PROMPT
import com.aurora.music.data.DEFAULT_SONG_INTRO_OUTPUT_SPEC
import com.aurora.music.data.SongIntroPrefs
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5TextRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.launch

@Composable
fun SongIntroPromptScreen(contentPadding: PaddingValues, onBack: () -> Unit) {
    val context = LocalContext.current
    val container = remember { (context.applicationContext as AuroraApplication).container }
    val store = container.settingsStore
    val prefs by store.songIntroPrefs.collectAsStateWithLifecycle(initialValue = SongIntroPrefs())
    val scope = rememberCoroutineScope()

    var outputSpec by remember(prefs) { mutableStateOf(prefs.outputSpecPrompt) }
    var composition by remember(prefs) { mutableStateOf(prefs.compositionPrompt) }
    var movement by remember(prefs) { mutableStateOf(prefs.movementPrompt) }

    Ios5SettingsPage("系统提示词", onBack) {
        ios5Section("输出规范（通用）") {
            Ios5TextRow(
                title = "输出规范",
                value = outputSpec,
                singleLine = false,
                onValueChange = { outputSpec = it; scope.launch { store.setIntroOutputSpecPrompt(it) } },
            )
            Ios5CellDivider()
            Ios5ActionRow(
                title = "恢复默认输出规范",
                onClick = {
                    outputSpec = DEFAULT_SONG_INTRO_OUTPUT_SPEC
                    scope.launch { store.setIntroOutputSpecPrompt(DEFAULT_SONG_INTRO_OUTPUT_SPEC) }
                },
            )
        }

        ios5Section("作品提示词") {
            Ios5TextRow(
                title = "作品导赏",
                value = composition,
                singleLine = false,
                onValueChange = { composition = it; scope.launch { store.setIntroCompositionPrompt(it) } },
            )
            Ios5CellDivider()
            Ios5ActionRow(
                title = "恢复默认作品提示词",
                onClick = {
                    composition = DEFAULT_SONG_INTRO_COMPOSITION_PROMPT
                    scope.launch { store.setIntroCompositionPrompt(DEFAULT_SONG_INTRO_COMPOSITION_PROMPT) }
                },
            )
        }

        ios5Section("乐章提示词") {
            Ios5TextRow(
                title = "乐章导赏",
                value = movement,
                singleLine = false,
                onValueChange = { movement = it; scope.launch { store.setIntroMovementPrompt(it) } },
            )
            Ios5CellDivider()
            Ios5ActionRow(
                title = "恢复默认乐章提示词",
                onClick = {
                    movement = DEFAULT_SONG_INTRO_MOVEMENT_PROMPT
                    scope.launch { store.setIntroMovementPrompt(DEFAULT_SONG_INTRO_MOVEMENT_PROMPT) }
                },
            )
        }

        ios5FootNote(
            "三段提示词会按顺序拼接：输出规范通用，作品与乐章提示词只在对应内容需要生成时才加入，" +
                "JSON 输出格式由应用自动追加。修改即时生效，下次点问号就用新提示词。",
        )
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

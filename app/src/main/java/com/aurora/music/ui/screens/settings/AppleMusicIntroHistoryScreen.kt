package com.aurora.music.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5ConfirmDialog
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5NavRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5StaticText
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun AppleMusicIntroHistoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val history = remember(context) { (context.applicationContext as AuroraApplication).container.appleMusicIntroHistory }
    val entries by history.entries.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf<Long?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }

    LaunchedEffect(history) {
        try {
            history.snapshot()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = "无法读取解说缓存"
        }
    }

    Ios5SettingsPage("Apple Music 解说缓存", onBack) {
        ios5Section("最近解说 · ${entries.size}/200") {
            Ios5ActionRow(title = "清空解说和主题", danger = true, onClick = { confirmClear = true })
        }
        message?.let { ios5FootNote(it) }
        if (entries.isEmpty() && message == null) item { Ios5Empty("暂无 Apple Music 解说") }
        for (entry in entries) {
            ios5Section(entry.track.label) {
                Ios5NavRow(
                    title = dateFormat.format(Date(entry.timeMs)) + if (entry.interrupted) " · 已中断" else "",
                    subtitle = if (expanded == entry.timeMs) "收起解说" else entry.text.lineSequence().firstOrNull().orEmpty(),
                    onClick = { expanded = if (expanded == entry.timeMs) null else entry.timeMs },
                )
                if (expanded == entry.timeMs) {
                    Ios5StaticText(entry.text)
                    if (entry.coveredTopics.isNotEmpty()) {
                        Ios5StaticText("本轮覆盖：${entry.coveredTopics.joinToString("、")}")
                    }
                }
            }
        }
    }

    if (confirmClear) {
        Ios5ConfirmDialog(
            title = "清空 Apple Music 解说缓存？",
            message = "已保存的解说和用于下一首的主题都会清空。",
            confirmText = "清空",
            onConfirm = {
                confirmClear = false
                scope.launch {
                    try {
                        history.clear()
                        message = null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        message = "无法清空解说缓存"
                    }
                }
            },
            onCancel = { confirmClear = false },
        )
    }
}

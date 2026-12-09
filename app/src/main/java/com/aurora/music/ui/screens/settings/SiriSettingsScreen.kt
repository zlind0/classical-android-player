package com.aurora.music.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.media.MediaPlayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5StaticText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.ui.ios5.Ios5NavRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SiriSettingsScreen(onBack: () -> Unit, confirm: (String) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as AuroraApplication).container
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val sessions by container.siriHistory.sessions.collectAsStateWithLifecycle()
    var selectedId by remember { mutableStateOf<String?>(null) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    DisposableEffect(player) {
        val current = player
        onDispose { current?.release() }
    }
    LaunchedEffect(sessions, selectedId) {
        if (sessions.none { it.id == selectedId }) {
            player = null
            selectedId = null
        }
    }
    val selected = sessions.firstOrNull { it.id == selectedId }
    fun playRecording(id: String, index: Int) {
        val file = container.siriHistory.audio(id, index)
        if (!file.isFile) return
        val next = MediaPlayer()
        try {
            next.setDataSource(file.absolutePath)
            next.setOnPreparedListener { if (player === it) it.start() }
            next.setOnCompletionListener { if (player === it) player = null }
            next.setOnErrorListener { media, _, _ ->
                if (player === media) player = null
                confirm("无法播放录音。")
                true
            }
            player = next
            next.prepareAsync()
        } catch (_: Exception) {
            if (player === next) player = null else next.release()
            confirm("无法播放录音。")
        }
    }
    val export = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.sqlite3"),
    ) { uri ->
        if (uri != null && !busy) {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { container.exportLocalMusicDatabase(uri) }
                    confirm(context.getString(R.string.siri_export_done))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    confirm(context.getString(R.string.msg_export_failed))
                } finally {
                    busy = false
                }
            }
        }
    }

    val description = stringResource(R.string.siri_export_description)
    Ios5SettingsPage(if (selected == null) "调试与导出" else "对话记录", {
        player = null
        if (selected == null) onBack() else selectedId = null
    }) {
        if (selected != null) {
            if (selected.recordings > 0) {
                ios5Section("录音") {
                    repeat(selected.recordings) { index ->
                        if (index > 0) Ios5CellDivider()
                        Ios5NavRow("录音 ${index + 1}", value = "") { playRecording(selected.id, index) }
                    }
                }
            }
            selected.events.forEach { event ->
                ios5Section(event.kind) { Ios5StaticText(event.text) }
            }
        } else {
            ios5Section("曲库") {
                Ios5NavRow(
                    if (busy) stringResource(R.string.siri_export_busy) else stringResource(R.string.siri_export),
                    value = "",
                ) {
                    if (!busy) export.launch("nostalgiaPod-music.sqlite")
                }
            }
            ios5FootNote(description)
            if (sessions.isNotEmpty()) {
                ios5Section("最近对话") {
                    sessions.forEachIndexed { index, session ->
                        if (index > 0) Ios5CellDivider()
                        val timestamp = DateFormat.getDateTimeInstance().format(Date(session.createdAt))
                        Ios5NavRow(timestamp, subtitle = session.events.firstOrNull { it.kind == "用户" }?.text.orEmpty(),
                            value = "") { selectedId = session.id }
                    }
                }
            }
        }
    }
}

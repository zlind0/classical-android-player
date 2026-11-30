package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.llm.SongTranslationLogEntry
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5Group
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.launch

/** 曲库翻译历史：最近 100 次真正提交给模型的请求。 */
@Composable
fun SongTranslationLogScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    confirm: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val container = remember { (context.applicationContext as AuroraApplication).container }
    val entries by container.songTranslationLog.entries.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    Ios5SettingsPage("翻译历史（${entries.size}）", onBack) {
        ios5Section("管理") {
            Ios5ActionRow(
                title = "清空全部记录",
                danger = true,
                onClick = {
                    scope.launch {
                        container.songTranslationLog.clear()
                        confirm("已清空")
                    }
                },
            )
        }
        if (entries.isEmpty()) {
            item { Ios5Empty("还没有翻译历史\n打开曲库右上角的 文A 翻几条试试") }
        } else {
            entries.forEach { entry -> item { SongTranslationLogCard(entry) } }
        }
        ios5FootNote("只保留最近 100 次；缓存命中不会产生记录。请求和回包 JSON 可展开查看。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

@Composable
private fun SongTranslationLogCard(e: SongTranslationLogEntry) {
    var expanded by remember(e.timeMs, e.requestJson) { mutableStateOf(false) }
    Ios5Group(Modifier.padding(horizontal = 12.dp).padding(top = 8.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                fmtSongLogTime(e.timeMs) + " · " + e.backend.ifBlank { "未知后端" },
                color = Ios5Colors.TextSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            val meta = buildString {
                if (e.model.isNotBlank()) append(e.model)
                if (e.targetLanguage.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(e.targetLanguage)
                }
                if (e.batchSize > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("${e.batchSize} 条")
                }
                if (e.parsedCount > 0) append(" · 成功 ${e.parsedCount}")
                if (e.durationMs > 0) append(" · 用时 ${"%.1f".format(e.durationMs / 1000.0)} 秒")
            }
            if (meta.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(meta, color = Color(0xFF8E8E93), fontSize = 11.sp, lineHeight = 15.sp)
            }
            Spacer(Modifier.height(6.dp))
            when {
                e.error.isNotBlank() -> Text(
                    "失败：${e.error}",
                    color = Color(0xFFD63A3A),
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                )
                e.parsedCount > 0 -> Text(
                    "已解析 ${e.parsedCount} 条译文",
                    color = Ios5Colors.TextPrimary,
                    fontSize = 14.sp,
                )
                else -> Text("（无结果）", color = Color(0xFF8E8E93), fontSize = 14.sp)
            }
            if (e.requestJson.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                SongLogJsonBlock("请求 JSON", e.requestJson, expanded)
            }
            if (e.responseJson.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                SongLogJsonBlock("回包 JSON", e.responseJson, expanded)
            }
            if (e.requestJson.isNotBlank() || e.responseJson.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    if (expanded) "收起" else "展开完整 JSON",
                    color = Ios5Colors.IosBlue,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clickable { expanded = !expanded },
                )
            }
        }
    }
}

@Composable
private fun SongLogJsonBlock(label: String, json: String, expanded: Boolean) {
    Text(label, color = Ios5Colors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    Text(
        json,
        color = Color(0xFF6B7280),
        fontSize = 11.sp,
        lineHeight = 15.sp,
        maxLines = if (expanded) Int.MAX_VALUE else 8,
        overflow = TextOverflow.Ellipsis,
    )
}

private fun fmtSongLogTime(ms: Long): String = runCatching {
    java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
        .withZone(java.time.ZoneId.systemDefault())
        .format(java.time.Instant.ofEpochMilli(ms))
}.getOrDefault("")

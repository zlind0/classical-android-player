package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.llm.TranslationLogEntry
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5Group
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.launch

/** 有声书翻译记录：最近 20 次真正提交过的请求，含模型、方式、原文与结果。 */
@Composable
fun TranslationLogScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    confirm: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val container = remember { (context.applicationContext as AuroraApplication).container }
    val entries by container.translationLog.entries.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    Ios5SettingsPage("翻译记录（${entries.size}）", onBack) {
        ios5Section("管理") {
            Ios5ActionRow(
                title = "清空全部记录",
                danger = true,
                onClick = {
                    scope.launch {
                        container.translationLog.clear()
                        confirm("已清空")
                    }
                },
            )
        }
        if (entries.isEmpty()) {
            item { Ios5Empty("还没有翻译记录\n播放有声书时点开「文A」翻一段试试") }
        } else {
            entries.forEach { e ->
                item { TranslationLogCard(e) }
            }
        }
        ios5FootNote("只保留最近 20 次；被切章、拖动进度取消的半截请求不记录。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }
}

@Composable
private fun TranslationLogCard(e: TranslationLogEntry) {
    Ios5Group(Modifier.padding(horizontal = 12.dp).padding(top = 8.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                fmtTime(e.timeMs) + " · " + e.model.ifBlank { "未知模型" } +
                    if (e.mode.isNotBlank()) " · ${e.mode}" else "",
                color = Ios5Colors.TextSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            val range = "${clock(e.startSec)}–${clock(e.endSec)}"
            val meta = buildString {
                append(range)
                if (e.lineCount > 0) append(" · ${e.lineCount} 行")
                if (e.durationMs > 0) append(" · 用时 ${"%.1f".format(e.durationMs / 1000.0)} 秒")
                if (e.context.isNotBlank()) append(" · ${e.context}")
            }
            Spacer(Modifier.height(3.dp))
            Text(
                meta,
                color = Color(0xFF8E8E93),
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
            if (e.source.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    // 直接听音频时，这段文字只是同一区间的 ASR 参考，模型并没有读它。
                    if (e.audioMode) "参考字幕：${e.source}" else "原文：${e.source}",
                    color = Color(0xFF6B7280),
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
            Spacer(Modifier.height(6.dp))
            when {
                e.error.isNotBlank() -> Text(
                    "失败：${e.error}",
                    color = Color(0xFFD63A3A),
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                )
                e.result.isNotBlank() -> Text(
                    e.result,
                    color = Ios5Colors.TextPrimary,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                )
                else -> Text(
                    "（无结果）",
                    color = Color(0xFF8E8E93),
                    fontSize = 14.sp,
                )
            }
            if (e.requestJson.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                JsonBlock("请求 JSON", e.requestJson)
            }
            if (e.responseJson.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                JsonBlock("回包 JSON", e.responseJson)
            }
        }
    }
}

@Composable
private fun JsonBlock(label: String, json: String) {
    Text(
        label,
        color = Ios5Colors.TextSecondary,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
    )
    Text(
        json,
        color = Color(0xFF6B7280),
        fontSize = 11.sp,
        lineHeight = 15.sp,
        maxLines = 10,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 章节内秒数 → m:ss。 */
private fun clock(sec: Double): String {
    val s = sec.toInt().coerceAtLeast(0)
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

private fun fmtTime(ms: Long): String = runCatching {
    java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
        .withZone(java.time.ZoneId.systemDefault())
        .format(java.time.Instant.ofEpochMilli(ms))
}.getOrDefault("")

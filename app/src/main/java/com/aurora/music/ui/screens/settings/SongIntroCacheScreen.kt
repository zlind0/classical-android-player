package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.IntroKind
import com.aurora.music.data.SongIntroCacheDb
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5Group
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5TextRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class CacheFilter(val label: String) {
    ALL("全部"),
    DETAILED("详细（作品）"),
    BRIEF("简略（乐章）"),
}

@Composable
fun SongIntroCacheScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    confirm: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val container = remember { (context.applicationContext as AuroraApplication).container }
    val db = container.songIntroCache
    val stats by db.stats.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var entries by remember { mutableStateOf<List<SongIntroCacheDb.Entry>>(emptyList()) }
    var filter by remember { mutableStateOf(CacheFilter.ALL) }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<SongIntroCacheDb.Entry?>(null) }
    var editText by remember { mutableStateOf("") }

    suspend fun reload() {
        entries = withContext(Dispatchers.IO) { runCatching { db.all() }.getOrDefault(emptyList()) }
    }

    LaunchedEffect(stats) { reload() }

    val filtered = remember(entries, filter, query) {
        val q = query.trim()
        entries.filter { e ->
            val kindOk = when (filter) {
                CacheFilter.ALL -> true
                CacheFilter.DETAILED -> e.kind == IntroKind.DETAILED
                CacheFilter.BRIEF -> e.kind == IntroKind.BRIEF
            }
            val queryOk = q.isEmpty() ||
                e.title.contains(q, ignoreCase = true) ||
                e.content.contains(q, ignoreCase = true)
            kindOk && queryOk
        }
    }

    Ios5SettingsPage("介绍缓存（${entries.size}）", onBack) {
        ios5Section("筛选与管理") {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CacheFilter.entries.forEach { f ->
                        val selected = f == filter
                        val count = when (f) {
                            CacheFilter.ALL -> entries.size
                            CacheFilter.DETAILED -> stats.detailed
                            CacheFilter.BRIEF -> stats.brief
                        }
                        Box(
                            Modifier.weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) Ios5Colors.IosBlue else Color(0xFFE5E7EB))
                                .clickable { filter = f }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "${f.label} $count",
                                color = if (selected) Color.White else Ios5Colors.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            Ios5CellDivider()
            Ios5TextRow(
                title = "搜索",
                value = query,
                placeholder = "按标题或介绍正文筛选",
                onValueChange = { query = it },
            )
            Ios5CellDivider()
            Ios5ActionRow(
                title = "清空全部介绍缓存",
                danger = true,
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        db.clearAll()
                        withContext(Dispatchers.Main) {
                            reload()
                            confirm("已清空介绍缓存")
                        }
                    }
                },
            )
        }

        if (filtered.isEmpty()) {
            item {
                Ios5Empty(
                    if (entries.isEmpty()) "暂无已缓存的介绍\n开启缓存并播放介绍后会自动写入这里"
                    else "没有匹配的缓存条目",
                )
            }
        } else {
            filtered.forEach { e ->
                item(key = "${e.kind.dbValue}:${e.title}") {
                    CacheEntryCard(
                        entry = e,
                        onClick = {
                            editing = e
                            editText = e.content
                        },
                    )
                }
            }
        }

        ios5FootNote("点击任意条目可查看、修改或删除单条缓存。作品/单曲存于详细（detailed），大曲目乐章存于简略（brief）。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }

    val current = editing
    if (current != null) {
        AlertDialog(
            onDismissRequest = { editing = null },
            title = {
                Text(
                    if (current.kind == IntroKind.DETAILED) "编辑作品介绍" else "编辑乐章介绍",
                )
            },
            text = {
                Column {
                    Text(
                        current.title,
                        color = Ios5Colors.TextSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 18.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = editText,
                        onValueChange = { editText = it },
                        label = { Text("介绍内容") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val text = editText.trim()
                        if (text.isNotEmpty()) {
                            scope.launch(Dispatchers.IO) {
                                db.update(current.title, current.kind, text)
                                withContext(Dispatchers.Main) {
                                    reload()
                                    editing = null
                                    confirm("已保存")
                                }
                            }
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                db.delete(current.title, current.kind)
                                withContext(Dispatchers.Main) {
                                    reload()
                                    editing = null
                                    confirm("已删除")
                                }
                            }
                        },
                    ) { Text("删除", color = Ios5Colors.BtnRedBottom) }
                    TextButton(onClick = { editing = null }) { Text("取消") }
                }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CacheEntryCard(
    entry: SongIntroCacheDb.Entry,
    onClick: () -> Unit,
) {
    val kindLabel = if (entry.kind == IntroKind.DETAILED) "详细 · 作品" else "简略 · 乐章"
    val meta = buildString {
        append(kindLabel)
        if (entry.model.isNotBlank()) append(" · ").append(entry.model)
        val t = fmtCacheTime(entry.updatedMs)
        if (t.isNotBlank()) append(" · ").append(t)
    }
    Ios5Group(Modifier.padding(horizontal = 12.dp).padding(top = 8.dp)) {
        Column(
            Modifier.fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                entry.title,
                color = Ios5Colors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 20.sp,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                meta,
                color = Ios5Colors.TextSecondary,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                entry.content,
                color = Ios5Colors.TextPrimary,
                fontSize = 14.sp,
                lineHeight = 19.sp,
            )
        }
    }
}

private fun fmtCacheTime(ms: Long): String = runCatching {
    if (ms <= 0L) return ""
    java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
        .withZone(java.time.ZoneId.systemDefault())
        .format(java.time.Instant.ofEpochMilli(ms))
}.getOrDefault("")

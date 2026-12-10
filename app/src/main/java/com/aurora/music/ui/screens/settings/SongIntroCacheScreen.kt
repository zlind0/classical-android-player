package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.IntroKind
import com.aurora.music.data.IntroSection
import com.aurora.music.data.decodeIntroSections
import com.aurora.music.data.encodeIntroSections
import com.aurora.music.data.SongIntroCacheDb
import com.aurora.music.ui.ios5.Ios5Dialog
import com.aurora.music.ui.ios5.Ios5AlertDialog
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Chevron
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5Group
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5TextRow
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SongIntroCacheScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    confirm: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val container = remember { (context.applicationContext as AuroraApplication).container }
    val db = container.songIntroCache
    val revision by db.revision.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var entries by remember { mutableStateOf<List<SongIntroCacheDb.Entry>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<SongIntroCacheDb.Entry?>(null) }
    var editText by remember { mutableStateOf("") }
    var editSections by remember { mutableStateOf<List<IntroSection>>(emptyList()) }

    suspend fun reload() {
        entries = withContext(Dispatchers.IO) { runCatching { db.all() }.getOrDefault(emptyList()) }
    }

    LaunchedEffect(revision) { reload() }

    val requests = remember(entries) { entries.filter { !it.requestId.isNullOrBlank() }.groupBy { it.requestId!! } }
    val legacyEntries = remember(entries) { entries.filter { it.requestId.isNullOrBlank() } }
    val search = query.trim()
    val visibleRequests = remember(requests, search) {
        requests.filterValues { rows -> rows.any { it.matchesSearch(search) } }
    }
    val visibleLegacy = remember(legacyEntries, search) { legacyEntries.filter { it.matchesSearch(search) } }

    fun edit(entry: SongIntroCacheDb.Entry) {
        editing = entry
        editText = entry.content
        editSections = if (entry.kind == IntroKind.DETAILED) decodeIntroSections(entry.content) else emptyList()
    }

    Ios5SettingsPage("介绍缓存", onBack) {
        ios5Section("筛选与管理") {
            Ios5TextRow(
                title = "搜索",
                value = query,
                placeholder = "按标题、正文或关键词筛选",
                onValueChange = { query = it },
            )
            Ios5CellDivider()
            Ios5ActionRow(
                title = "清空全部介绍缓存",
                danger = true,
                onClick = {
                    container.songIntro.onIntroCacheCleared()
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

        if (visibleRequests.isEmpty() && visibleLegacy.isEmpty()) {
            item {
                Ios5Empty(
                    if (entries.isEmpty()) "暂无已缓存的介绍\n开启缓存并播放介绍后会自动写入这里"
                    else "没有匹配的缓存条目",
                )
            }
        }

        visibleRequests.forEach { (id, rows) ->
            item(key = "request:$id") {
                val first = rows.first()
                val composition = rows.firstOrNull { it.kind == IntroKind.DETAILED }
                val movements = rows.filter { it.kind == IntroKind.BRIEF }
                    .sortedBy { it.movementIndex ?: Int.MAX_VALUE }
                val subtitle = listOfNotNull(
                    fmtCacheTime(first.updatedMs).takeIf { it.isNotBlank() },
                    "作品介绍".takeIf { composition != null },
                    "${movements.size} 个乐章".takeIf { movements.isNotEmpty() },
                ).joinToString(" · ")
                CollapsibleCacheCard(first.requestTitle?.takeIf { it.isNotBlank() } ?: first.title, subtitle) {
                    if (composition != null) {
                        CacheResult(composition, "作品介绍", onClick = { edit(composition) })
                    }
                    movements.forEach { movement ->
                        CacheResult(movement, movement.movementTitle.orEmpty().ifBlank { movement.title }) {
                            edit(movement)
                        }
                    }
                }
            }
        }

        if (visibleLegacy.isNotEmpty()) {
            item(key = "legacy") {
                CollapsibleCacheCard("旧版缓存", "${visibleLegacy.size} 条 · 无请求记录") {
                    visibleLegacy.forEach { entry ->
                        CacheResult(entry, entry.title, onClick = { edit(entry) })
                    }
                }
            }
        }

        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }

    val current = editing
    if (current != null) {
        Ios5Dialog(onDismiss = { editing = null }) {
            Ios5AlertDialog(
                title = if (current.kind == IntroKind.DETAILED) "编辑作品介绍" else "编辑乐章介绍",
                message = "",
                confirmText = "保存",
                onConfirm = {
                    val text = if (editSections.isEmpty()) {
                        editText.trim()
                    } else if (editSections.all { it.text.isNotBlank() }) {
                        encodeIntroSections(editSections.map { it.copy(text = it.text.trim()) })
                    } else {
                        confirm("每段介绍都需要填写正文")
                        return@Ios5AlertDialog
                    }
                    if (text.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) {
                            db.update(current.title, current.kind, text, current.identity)
                            withContext(Dispatchers.Main) {
                                reload()
                                editing = null
                                confirm("已保存")
                            }
                        }
                    }
                },
                dismissText = "取消",
                onDismiss = { editing = null },
                content = {
                    Ios5Group {
                        Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                            Text(
                                current.title,
                                color = Ios5Colors.TextSecondary,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp),
                            )
                            if (editSections.isEmpty()) {
                                Ios5TextRow(title = "介绍内容", value = editText, singleLine = false) {
                                    editText = it
                                }
                            } else {
                                editSections.forEachIndexed { index, section ->
                                    if (index > 0) Ios5CellDivider()
                                    Text(
                                        section.keyword?.let { "关键词 · $it" } ?: "无关键词",
                                        color = Ios5Colors.TextSecondary,
                                        fontSize = 12.sp,
                                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp),
                                    )
                                    Ios5TextRow(title = section.label(), value = section.text, singleLine = false) { text ->
                                        editSections = editSections.toMutableList().apply {
                                            set(index, section.copy(text = text))
                                        }
                                    }
                                }
                            }
                        }
                        Ios5CellDivider()
                        Ios5ActionRow("删除", danger = true) {
                            scope.launch(Dispatchers.IO) {
                                db.delete(current.title, current.kind, current.identity)
                                withContext(Dispatchers.Main) {
                                    reload()
                                    editing = null
                                    confirm("已删除")
                                }
                            }
                        }
                    }
                },
            )
        }
    }
}

private fun SongIntroCacheDb.Entry.matchesSearch(query: String): Boolean =
    query.isEmpty() || title.contains(query, ignoreCase = true) ||
        requestTitle?.contains(query, ignoreCase = true) == true ||
        movementTitle?.contains(query, ignoreCase = true) == true ||
        content.contains(query, ignoreCase = true)

private fun IntroSection.label(): String = when (type) {
    "era" -> "时代背景"
    "composer" -> "作曲家"
    "work_series" -> "作品系列"
    else -> type
}

@Composable
private fun CollapsibleCacheCard(title: String, subtitle: String, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Ios5Group(Modifier.padding(horizontal = 12.dp).padding(top = 8.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .semantics { stateDescription = if (expanded) "已展开" else "已折叠" }
                .clickable { expanded = !expanded }
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Ios5Colors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(subtitle, color = Ios5Colors.TextSecondary, fontSize = 12.sp)
            }
            Spacer(Modifier.width(12.dp))
            Ios5Chevron(Modifier.rotate(if (expanded) 90f else 0f))
        }
        if (expanded) content()
    }
}

@Composable
private fun CacheResult(entry: SongIntroCacheDb.Entry, title: String, onClick: () -> Unit) {
    val sections = remember(entry.content, entry.kind) {
        if (entry.kind == IntroKind.DETAILED) decodeIntroSections(entry.content) else emptyList()
    }
    Ios5CellDivider()
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(12.dp)) {
        Text(title, color = Ios5Colors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        if (sections.isEmpty()) {
            Text(entry.content, color = Ios5Colors.TextPrimary, fontSize = 14.sp, lineHeight = 19.sp)
        } else {
            for (section in sections) {
                Spacer(Modifier.height(8.dp))
                val keyword = section.keyword ?: "无关键词"
                Text("${section.label()} · $keyword", color = Ios5Colors.TextSecondary, fontSize = 12.sp)
                Text(section.text, color = Ios5Colors.TextPrimary, fontSize = 14.sp, lineHeight = 19.sp)
            }
        }
    }
}

private fun fmtCacheTime(ms: Long): String = runCatching {
    if (ms <= 0L) return ""
    java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
        .withZone(java.time.ZoneId.systemDefault())
        .format(java.time.Instant.ofEpochMilli(ms))
}.getOrDefault("")

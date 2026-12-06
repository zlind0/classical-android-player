package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.llm.SongTranslationDb
import com.aurora.music.ui.ios5.Ios5TextRow
import com.aurora.music.ui.ios5.Ios5Dialog
import com.aurora.music.ui.ios5.Ios5AlertDialog
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5Group
import com.aurora.music.ui.ios5.Ios5SectionTitle
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.ios5FootNote
import kotlinx.coroutines.launch

/** 所有原文 → 译文对照：按首字母分组，长按查看 / 编辑 / 删除。 */
@Composable
fun SongTranslationEntriesScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val container = remember { (context.applicationContext as AuroraApplication).container }
    val controller = container.songTranslation
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<SongTranslationDb.Entry>>(emptyList()) }
    var editing by remember { mutableStateOf<SongTranslationDb.Entry?>(null) }
    var editText by remember { mutableStateOf("") }
    val translations by controller.translations.collectAsStateWithLifecycle()
    val targetLanguage by controller.targetLanguage.collectAsStateWithLifecycle()

    LaunchedEffect(translations.size, targetLanguage) { entries = controller.allEntries() }

    Ios5SettingsPage("翻译对照（${entries.size}）", onBack) {
        if (entries.isEmpty()) {
            item { Ios5Empty("还没有翻译结果\n打开曲库右上角的 文A 后再回来看看") }
        } else {
            var lastGroup = ""
            entries.forEach { entry ->
                val group = groupLabel(entry.source)
                if (group != lastGroup) {
                    lastGroup = group
                    item(key = "h:$group") { Ios5SectionTitle(group) }
                }
                item(key = entry.source) {
                    EntryRow(
                        entry = entry,
                        onClick = {
                            editing = entry
                            editText = entry.translated
                        },
                    )
                }
            }
        }
        ios5FootNote("原文是缓存主键；修改译文只影响显示，不会改动音频文件标签。")
        item { Spacer(Modifier.height(contentPadding.calculateBottomPadding())) }
    }

    val current = editing
    if (current != null) {
        Ios5Dialog(onDismiss = { editing = null }) {
            Ios5AlertDialog(
                title = "编辑译文",
                message = "",
                confirmText = "保存",
                onConfirm = {
                    val text = editText.trim()
                    if (text.isNotEmpty()) {
                        scope.launch {
                            controller.updateTranslation(current.source, text)
                            entries = controller.allEntries()
                            editing = null
                        }
                    }
                },
                dismissText = "取消",
                onDismiss = { editing = null },
                content = {
                    Ios5Group {
                        Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                            Text(
                                current.source,
                                color = Ios5Colors.TextSecondary,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp),
                            )
                            Ios5TextRow(title = "译文", value = editText, singleLine = false) {
                                editText = it
                            }
                        }
                        Ios5CellDivider()
                        Ios5ActionRow("删除", danger = true) {
                            scope.launch {
                            controller.deleteTranslation(current.source)
                            entries = controller.allEntries()
                            editing = null
                        }
                        }
                    }
                },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(
    entry: SongTranslationDb.Entry,
    onClick: () -> Unit,
) {
    Ios5Group(Modifier.padding(horizontal = 12.dp, vertical = 3.dp)) {
        Column(
            Modifier.fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onClick)
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Text(
                entry.source,
                color = Ios5Colors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 20.sp,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                entry.translated,
                color = Ios5Colors.TextSecondary,
                fontSize = 14.sp,
                lineHeight = 19.sp,
            )
        }
    }
}

private fun groupLabel(source: String): String {
    val c = source.trim().firstOrNull()?.uppercaseChar() ?: return "其他"
    return when {
        c in 'A'..'Z' -> c.toString()
        c in '0'..'9' -> "0–9"
        else -> "其他"
    }
}

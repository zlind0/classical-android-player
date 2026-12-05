package com.aurora.music.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.ebook.EbookRoot
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5GlossButton
import com.aurora.music.ui.ios5.Ios5IndeterminateBar
import com.aurora.music.ui.ios5.Ios5MiniButton
import com.aurora.music.ui.ios5.Ios5NavRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5StaticText
import com.aurora.music.ui.ios5.Ios5SwitchRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// 电子书来源：复用音乐来源的同一套交互（权限先行 → 目录列表 → 添加/扫描/删除）。
// 只扫描 epub/mobi/azw/azw3；默认书架由外部打开自动写入，不在这里管理。
@Composable
fun EbookSourcesScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    confirm: (String) -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val roots by container.ebookStore.roots.collectAsStateWithLifecycle()
    val counts by container.ebookStore.counts.collectAsStateWithLifecycle()
    val progress by container.ebookStore.scanProgress.collectAsStateWithLifecycle()
    val archiveGroups by container.ebookArchives.groups.collectAsStateWithLifecycle()
    val deletedDirs by container.ebookArchives.deletedDirs.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf(false) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    val openArchiveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var mounted = 0
            var failed = 0
            uris.forEach { uri ->
                if (container.ebookArchives.mountContentUri(uri) != null) mounted++ else failed++
            }
            val msg = when {
                mounted > 0 && failed == 0 -> "已挂载 $mounted 个离线压缩书库分片"
                mounted > 0 -> "已挂载 $mounted 个分片，$failed 个未能识别"
                else -> "未挂载任何 .podbooks.db 压缩书库"
            }
            confirm(msg)
        }
    }

    val owner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumeTick++
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val ctx = LocalContext.current
    resumeTick
    val readOk = remember(resumeTick) { com.aurora.music.data.hasStorageRead(ctx) }
    val fullOk = remember(resumeTick) { com.aurora.music.data.canScanStorage(ctx) }
    val readLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { resumeTick++ }

    if (picking) {
        FolderPickerScreen(
            contentPadding = contentPadding,
            onBack = { picking = false },
            backLabel = "电子书来源",
            onPicked = { path, name, type ->
                scope.launch {
                    val added = container.ebookStore.addRoot(path, name, type)
                    if (added == null) {
                        confirm("这个目录已经在书库里了")
                    } else {
                        picking = false
                        confirm("已添加电子书目录")
                        scanJob?.cancel()
                        scanJob = scope.launch {
                            container.ebookScanner.scan(added) { container.ebookStore.scanProgress.value = it }
                            val n = container.ebookStore.booksOfRoot(added.id).size
                            confirm(if (n > 0) "找到 $n 本电子书" else "这个文件夹里没有电子书（epub/mobi/azw3）")
                        }
                    }
                }
            },
        )
        return
    }

    val bottomPad = contentPadding.calculateBottomPadding()
    val needPerm = !fullOk
    val showAllFilesRow = com.aurora.music.data.needsAllFilesRow()

    Ios5SettingsPage(title = "电子书来源", onBack = onBack) {
        if (needPerm) {
            ios5Section("需要所有文件访问权") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Ios5StaticText("浏览文件夹、扫描电子书需要所有文件访问权。")
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth()) {
                        if (!readOk) {
                            Ios5GlossButton(
                                text = "授予读取权限",
                                onClick = { readLauncher.launch(com.aurora.music.data.storageReadPermission()) },
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        if (showAllFilesRow) {
                            Ios5GlossButton(
                                text = "打开所有文件设置",
                                onClick = { com.aurora.music.data.openAllFilesSettings(ctx) },
                            )
                        }
                    }
                }
            }
        }
        if (roots.isEmpty()) {
            ios5Section("扫描目录") {
                Ios5StaticText("还没有添加目录。添加存放电子书的文件夹——内部存储、SD 卡或 USB，只会扫描这些地方。")
            }
        } else {
            roots.forEach { root ->
                val count = counts[root.id] ?: 0
                val active = progress.running && progress.rootId == root.id
                ios5Section(root.displayName) {
                    EbookRootCard(
                        root = root,
                        count = count,
                        scanning = if (active) "${progress.found} / ${progress.total} · ${progress.current}" else "",
                        indeterminate = active && progress.total <= 0,
                        onScan = {
                            scanJob?.cancel()
                            scanJob = scope.launch {
                                container.ebookScanner.scan(root) { container.ebookStore.scanProgress.value = it }
                                confirm("扫描完成")
                            }
                        },
                        onToggle = { v -> scope.launch { container.ebookStore.setRootEnabled(root.id, v) } },
                        onRemove = {
                            scanJob?.cancel()
                            scope.launch {
                                container.ebookStore.removeRoot(root.id)
                                confirm("已移除电子书目录")
                            }
                        },
                    )
                }
            }
        }
        ios5Section("添加电子书文件夹") {
            Ios5NavRow(title = "添加", subtitle = "内部存储、SD 卡或 USB", onClick = { picking = true })
        }
        ios5Section("离线压缩书库（.podbooks.db）") {
            if (archiveGroups.isEmpty()) {
                Ios5StaticText("还没有挂载离线压缩书库。可直接拷贝桌面端构建的 .podbooks.db 分片后导入，或通过局域网缓存。")
                Ios5CellDivider()
            } else {
                archiveGroups.forEach { group ->
                    val groupDeletedDirs = deletedDirs.filter { it.groupId == group.groupId }
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Text(
                            group.libraryName,
                            color = Ios5Colors.TextPrimary,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "${group.totalReadableBooks} 本可读 · ${group.shards.size} 分片 · ${formatArchiveSize(group.totalSizeBytes)}",
                            color = Ios5Colors.TextSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (groupDeletedDirs.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "已删除目录（可还原）",
                                color = Ios5Colors.TextSecondary,
                                fontSize = 12.sp,
                            )
                            groupDeletedDirs.forEach { d ->
                                Row(
                                    Modifier.fillMaxWidth().padding(top = 4.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                ) {
                                    Text(
                                        d.dirPath,
                                        color = Ios5Colors.TextPrimary,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Ios5MiniButton(
                                        text = "还原",
                                        icon = Icons.Filled.Restore,
                                        onClick = {
                                            scope.launch {
                                                container.ebookArchives.restoreDirectory(group.groupId, d.dirPath)
                                                confirm("已还原目录「${d.dirPath}」")
                                            }
                                        },
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Ios5MiniButton(
                            text = "移除",
                            icon = Icons.Filled.Delete,
                            onClick = {
                                scope.launch {
                                    container.ebookArchives.removeGroup(group.groupId, deleteLanFiles = true)
                                    confirm("已移除离线压缩书库")
                                }
                            },
                        )
                    }
                    Ios5CellDivider()
                }
            }
            Ios5NavRow(
                title = "添加压缩书库文件",
                subtitle = "选择一个或多个 .podbooks.db 分片",
                onClick = { openArchiveLauncher.launch(arrayOf("*/*")) },
            )
        }
        ios5FootNote("扫描只会进入上面的文件夹；用其他应用打开的 epub/mobi/azw3 会自动存入默认书架。")
        item { Spacer(Modifier.height(bottomPad)) }
    }
}

@Composable
private fun EbookRootCard(
    root: EbookRoot,
    count: Int,
    scanning: String,
    indeterminate: Boolean,
    onScan: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    val timeSuffix = if (root.lastScanTime > 0) " · " + runCatching {
        SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(root.lastScanTime))
    }.getOrDefault("") else ""
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Text(root.rootPath, color = Ios5Colors.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("$count 本$timeSuffix", color = Ios5Colors.TextSecondary, fontSize = 13.sp)
        }
        Ios5SwitchRow(
            title = root.displayName,
            subtitle = "",
            checked = root.enabled,
            onCheckedChange = onToggle,
        )
        if (scanning.isNotBlank() || indeterminate) {
            Ios5IndeterminateBar(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
            if (scanning.isNotBlank()) Ios5StaticText("扫描中…$scanning")
        }
        Ios5CellDivider()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                Ios5MiniButton("扫描", Icons.Filled.Refresh, onScan)
            }
            Spacer(Modifier.width(8.dp))
            androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                Ios5MiniButton("删除", Icons.Filled.Delete, onRemove, danger = true)
            }
        }
    }
}

private fun formatArchiveSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

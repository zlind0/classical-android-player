package com.aurora.music.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.data.LibrarySource
import com.aurora.music.data.MusicRoot
import com.aurora.music.data.ScanProgress
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5ConfirmDialog
import com.aurora.music.ui.ios5.Ios5GlossButton
import com.aurora.music.ui.ios5.Ios5MiniButton
import com.aurora.music.ui.ios5.Ios5NavRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5SliderRow
import com.aurora.music.ui.ios5.Ios5StaticText
import com.aurora.music.ui.ios5.Ios5SwitchRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import com.aurora.titlemerge.MERGE_NOISE_MAX_MAX
import com.aurora.titlemerge.MERGE_NOISE_MAX_MIN
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

// Classical fork v0.3 (plan §55-56): the user's scan roots. Only these
// directories (and their children) ever enter the library (plan §6).
@Composable
fun MusicSourcesScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onPlayRoot: (Long) -> Unit,
    confirm: (String) -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val source by container.librarySource.collectAsStateWithLifecycle(initialValue = LibrarySource.MEDIastore)
    val isFile = source == LibrarySource.FILE
    val roots by container.musicRoots.roots.collectAsStateWithLifecycle()
    val counts by container.musicRoots.trackCounts.collectAsStateWithLifecycle()
    val progress by container.musicRoots.progress.collectAsStateWithLifecycle()
    val mergeNoiseMax by container.musicRoots.mergeNoiseMax.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var picking by remember { mutableStateOf(false) }
    var confirmDeepRescan by remember { mutableStateOf(false) }
    var deepRescanningMs by remember { mutableStateOf(false) }
    // 扫描跑在 App 作用域的 LibraryScanManager 里（后台保活 + 断点续扫），
    // 界面只负责发指令和看进度，切出去不会取消。
    val scanManager = remember { container.scanManager }
    var wasRunning by remember { mutableStateOf(false) }
    LaunchedEffect(progress.running, progress.rootId) {
        if (wasRunning && !progress.running && progress.total > 0) {
            confirm(ctx.getString(R.string.msg_scan_finished))
        }
        wasRunning = progress.running
    }

    // re-check access when coming back from system settings
    val owner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumeTick++
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    resumeTick // recompute below on each resume
    val readOk = remember(resumeTick) { com.aurora.music.data.hasStorageRead(ctx) }
    val fullOk = remember(resumeTick) { com.aurora.music.data.canScanStorage(ctx) }
    val readLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { resumeTick++ }

    if (picking) {
        FolderPickerScreen(
            contentPadding = contentPadding,
            onBack = { picking = false },
            backLabel = stringResource(R.string.sources_title),
            onPicked = { path, name, type ->
                scope.launch {
                    val added = container.musicRoots.addRoot(path, name, type)
                    if (added == null) {
                        confirm(ctx.getString(R.string.msg_source_exists))
                    } else {
                        picking = false
                        confirm(ctx.getString(R.string.msg_source_added))
                        // 后台起扫：界面切走照常进行，通知栏看进度，扫完自动落库
                        scanManager.startScan(added)
                    }
                }
            },
        )
        return
    }

    val strTitle = stringResource(R.string.sources_title)
    val strSourceTitle = stringResource(R.string.sources_source_title)
    val strSourceFile = stringResource(R.string.sources_source_file)
    val strSourceFileSub = stringResource(R.string.sources_source_file_sub)
    val strSourceCurrent = stringResource(
        if (isFile) R.string.sources_source_current_file else R.string.sources_source_current_mediastore
    )
    val strResync = stringResource(R.string.sources_resync)
    val strResyncSub = stringResource(R.string.sources_resync_sub)
    val strDeepRescan = stringResource(R.string.sources_deep_rescan)
    val strDeepRescanSub = stringResource(R.string.sources_deep_rescan_sub)
    val strDeepRescanTitle = stringResource(R.string.sources_deep_rescan_confirm_title)
    val strDeepRescanMsg = stringResource(R.string.sources_deep_rescan_confirm_msg)
    val strDeepRescanStarted = stringResource(R.string.msg_deep_rescan_started)
    val strDeepRescanDone = stringResource(R.string.msg_deep_rescan_finished)
    val strFootnoteMs = stringResource(R.string.sources_footnote_mediastore)
    val strResyncDone = stringResource(R.string.msg_resync_finished)
    val strNeedReadTitle = stringResource(R.string.sources_need_read_title)
    val strNeedReadSub = stringResource(R.string.sources_need_read_sub)
    val strNeedFullTitle = stringResource(R.string.sources_need_full_title)
    val strNeedFullSub = stringResource(R.string.sources_need_full_sub)
    val strGrantRead = stringResource(R.string.sources_grant_read)
    val strOpenFull = stringResource(R.string.sources_open_full)
    val strScanRoots = stringResource(R.string.sources_scan_roots)
    val strEmptyHint = stringResource(R.string.sources_empty_hint)
    val strAdd = stringResource(R.string.sources_add)
    val strAddSub = stringResource(R.string.sources_add_sub)
    val strFootnote = stringResource(R.string.sources_footnote)
    val permTitle = if (!readOk) strNeedReadTitle else strNeedFullTitle
    val permSub = if (!readOk) strNeedReadSub else strNeedFullSub
    val showGrantRead = !readOk
    val showAllFilesRow = com.aurora.music.data.needsAllFilesRow()
    val bottomPad = contentPadding.calculateBottomPadding()

    Ios5SettingsPage(title = strTitle, onBack = onBack) {
        // 曲库来源总开关：两栈二选一，默认系统媒体库
        ios5Section(strSourceTitle) {
            Ios5SwitchRow(
                title = strSourceFile,
                subtitle = strSourceFileSub,
                checked = isFile,
                onCheckedChange = { v ->
                    scope.launch {
                        container.setLibrarySource(if (v) LibrarySource.FILE else LibrarySource.MEDIastore)
                    }
                },
            )
            Ios5CellDivider()
            Ios5StaticText(strSourceCurrent)
        }
        // plan §64: permission first — without it the picker lists nothing and scans find nothing
        // FILE 栈要所有文件访问；MEDIastore 栈只要音频读取权限
        val needPerm = if (isFile) !fullOk else !readOk
        if (needPerm) {
            ios5Section(permTitle) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Ios5StaticText(permSub)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth()) {
                        if (showGrantRead) {
                            Ios5GlossButton(text = strGrantRead, onClick = { readLauncher.launch(com.aurora.music.data.storageReadPermission()) })
                            Spacer(Modifier.width(8.dp))
                        }
                        if (showAllFilesRow) {
                            Ios5GlossButton(text = strOpenFull, onClick = { com.aurora.music.data.openAllFilesSettings(ctx) })
                        }
                    }
                }
            }
        }
        if (roots.isEmpty()) {
            ios5Section(strScanRoots) {
                Ios5StaticText(strEmptyHint)
            }
        } else if (isFile) {
            roots.forEach { root ->
                val count = counts[root.id] ?: 0
                val active = progress.running && progress.rootId == root.id
                ios5Section(root.displayName) {
                    RootCard(
                        root = root,
                        count = count,
                        progress = if (active) progress else null,
                        onPlay = { onPlayRoot(root.id) },
                        onScan = {
                            // 后台起扫：切出本界面不中断，进度条/通知栏同步展示
                            scanManager.startScan(root)
                        },
                        onToggle = { v -> scope.launch { container.musicRoots.setEnabled(root.id, v) } },
                        onMerge = { v -> scope.launch { container.musicRoots.setMergeTitles(root.id, v) } },
                        mergeNoiseMax = mergeNoiseMax,
                        onMergeNoiseMax = { v -> scope.launch { container.musicRoots.setMergeNoiseMax(v) } },
                        onRemove = {
                            scope.launch {
                                scanManager.dropRoot(root.id)
                                container.musicRoots.removeRoot(root.id)
                                confirm(ctx.getString(R.string.msg_source_removed))
                            }
                        },
                        onClean = {
                            scope.launch {
                                val n = container.musicRoots.cleanMissing(root.id)
                                confirm(if (n > 0) ctx.getString(R.string.msg_cleaned_n, n) else ctx.getString(R.string.msg_nothing_missing))
                            }
                        },
                    )
                }
            }
        }
        if (isFile) {
            ios5Section(strAdd) {
                Ios5NavRow(title = strAdd, subtitle = strAddSub, onClick = { picking = true })
                if (roots.isNotEmpty()) {
                    Ios5CellDivider()
                    Ios5NavRow(
                        title = strDeepRescan,
                        subtitle = strDeepRescanSub,
                        onClick = { confirmDeepRescan = true },
                    )
                }
            }
            ios5FootNote(strFootnote)
        } else {
            // MEDIastore 栈：文件目录/扫描/清理与它无关，只保留同步与深度重扫入口
            ios5Section(strResync) {
                Ios5StaticText(strResyncSub)
                Ios5CellDivider()
                Ios5NavRow(title = strResync, subtitle = "", onClick = {
                    scope.launch {
                        container.localLibrary.refresh()
                        container.notifyLibraryChanged()
                        confirm(strResyncDone)
                    }
                })
                Ios5CellDivider()
                Ios5NavRow(
                    title = strDeepRescan,
                    subtitle = strDeepRescanSub,
                    onClick = { if (!deepRescanningMs) confirmDeepRescan = true },
                )
            }
            ios5FootNote(strFootnoteMs)
        }
        item { Spacer(Modifier.height(bottomPad)) }
    }

    if (confirmDeepRescan) {
        Dialog(onDismissRequest = { confirmDeepRescan = false }) {
            Ios5ConfirmDialog(
                title = strDeepRescanTitle,
                message = strDeepRescanMsg,
                confirmText = strDeepRescan,
                onConfirm = {
                    confirmDeepRescan = false
                    if (isFile) {
                        confirm(strDeepRescanStarted)
                        scanManager.startDeepRescanAll(roots) {
                            container.notifyLibraryChanged()
                        }
                    } else {
                        deepRescanningMs = true
                        scope.launch {
                            try {
                                container.localLibrary.deepRescan()
                                container.notifyLibraryChanged()
                                confirm(strDeepRescanDone)
                            } finally {
                                deepRescanningMs = false
                            }
                        }
                    }
                },
                onCancel = { confirmDeepRescan = false },
            )
        }
    }
}

@Composable
private fun RootCard(
    root: MusicRoot,
    count: Int,
    progress: ScanProgress?,
    onPlay: () -> Unit,
    onScan: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onMerge: (Boolean) -> Unit,
    mergeNoiseMax: Int,
    onMergeNoiseMax: (Int) -> Unit,
    onRemove: () -> Unit,
    onClean: () -> Unit,
) {
    val strTracks = stringResource(R.string.sources_tracks, count)
    val strScanning = if (progress != null) {
        if (progress.total > 0) stringResource(R.string.sources_scanning, progress.found, progress.total, progress.current)
        else stringResource(R.string.sources_scanning_walk, progress.current)
    } else ""
    val strPlay = stringResource(R.string.sources_play)
    val strScan = stringResource(R.string.sources_scan)
    val strClean = stringResource(R.string.sources_clean)
    val strRemove = stringResource(R.string.sources_remove)
    val timeSuffix = if (root.lastScanTime > 0) " · " + fmtTime(root.lastScanTime) else ""
    var noiseSlider by remember(root.id) { mutableFloatStateOf(mergeNoiseMax.toFloat()) }
    LaunchedEffect(mergeNoiseMax) { noiseSlider = mergeNoiseMax.toFloat() }
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Text(root.rootPath, color = Ios5Colors.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(strTracks + timeSuffix, color = Ios5Colors.TextSecondary, fontSize = 13.sp)
        }
        Ios5SwitchRow(
            title = root.displayName,
            subtitle = "",
            checked = root.enabled,
            onCheckedChange = onToggle,
        )
        Ios5CellDivider()
        Ios5SwitchRow(
            title = stringResource(R.string.sources_merge),
            subtitle = stringResource(R.string.sources_merge_sub),
            checked = root.mergeTitles,
            onCheckedChange = onMerge,
        )
        Ios5CellDivider()
        Ios5SliderRow(
            title = stringResource(R.string.sources_merge_noise_max),
            valueLabel = noiseSlider.roundToInt().toString(),
            value = noiseSlider,
            range = MERGE_NOISE_MAX_MIN.toFloat()..MERGE_NOISE_MAX_MAX.toFloat(),
            steps = MERGE_NOISE_MAX_MAX - MERGE_NOISE_MAX_MIN - 1,
            onValueChange = { noiseSlider = it },
            onValueChangeFinished = { onMergeNoiseMax(noiseSlider.roundToInt()) },
        )
        if (progress != null) {
            // 总数已知后走确定性进度（found/total），遍历文件清单阶段总数未知则不定
            if (progress.total > 0) {
                LinearProgressIndicator(
                    progress = { (progress.found.toFloat() / progress.total).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp))
            }
            Ios5StaticText(strScanning)
        }
        Ios5CellDivider()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.weight(1f)) { Ios5MiniButton(strPlay, Icons.Filled.PlayArrow, onPlay) }
            Box(Modifier.weight(1f)) { Ios5MiniButton(strScan, Icons.Filled.Refresh, onScan) }
            Box(Modifier.weight(1f)) { Ios5MiniButton(strClean, Icons.Filled.CleaningServices, onClean) }
            Box(Modifier.weight(1f)) { Ios5MiniButton(strRemove, Icons.Filled.Delete, onRemove, danger = true) }
        }
    }
}

private fun fmtTime(ms: Long): String = runCatching {
    SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(ms))
}.getOrDefault("")

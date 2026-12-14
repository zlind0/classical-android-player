package com.aurora.music.ui.ebook

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.cast.ArchiveDownloadState
import com.aurora.music.data.cast.RemoteDeviceLibrary
import com.aurora.music.data.cast.RemoteDownloadKind
import com.aurora.music.data.cast.RemoteDownloadStatus
import com.aurora.music.data.cast.RemoteDownloadUi
import com.aurora.music.data.cast.RemoteEbookArchiveWire
import com.aurora.music.data.cast.RemoteEbookEntry
import com.aurora.music.data.cast.RemoteEbookRootWire
import com.aurora.music.data.cast.RemoteEbookWire
import com.aurora.music.ui.components.Ios5RemoteStatusIcon
import com.aurora.music.ui.components.Ios5SwipeRow
import com.aurora.music.ui.components.LocalRemoteAvailable
import com.aurora.music.ui.components.LocalRemoteOpenProgress
import com.aurora.music.ui.components.LocalRemoteRelay
import com.aurora.music.ui.components.RemoteDownloadSwipeRow
import com.aurora.music.ui.ios5.Ios5Cell
import com.aurora.music.ui.ios5.Ios5CollapsibleSectionTitle
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5GlossButton
import com.aurora.music.ui.ios5.Ios5NavBar
import com.aurora.music.ui.ios5.Ios5RandomCollectionTrailing
import com.aurora.music.ui.ios5.Ios5SearchBar
import com.aurora.music.ui.ios5.Ios5SectionTitle
import com.aurora.music.ui.ios5.Ios5SmallButton
import com.aurora.music.ui.ios5.ios5Rows
import com.aurora.music.ui.tabs.EbookRow
import com.aurora.music.ui.tabs.authorAndProgress
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.launch

/** 当前这次随机批次的临时保存记录：remotePath -> 默认书架本地路径（进程内，不落盘）。 */
private val randomSessionSaved = mutableStateMapOf<String, String>()
private val randomSessionSaving = mutableStateMapOf<String, Boolean>()

private fun randomSessionKey(deviceId: String, rootKey: String, batch: Long, path: String) =
    "$deviceId|$rootKey|$batch|$path"

private fun clearRandomSession(deviceId: String, rootKey: String) {
    val prefix = "$deviceId|$rootKey|"
    randomSessionSaved.keys.filter { it.startsWith(prefix) }.forEach { randomSessionSaved.remove(it) }
    randomSessionSaving.keys.filter { it.startsWith(prefix) }.forEach { randomSessionSaving.remove(it) }
}

/**
 * 远程电子书库：完全照搬本地“书库 → 目录 → 电子书”的浏览方式。
 * 顶层是对方设备的默认书架与各扫描根；文件夹按子路径即时聚合，点书直接下载打开。
 *
 * 如果对方在该书库启用了“快速扫描（随机取书）”，这里默认随机展示 20 本，并保留：
 * - 顶部重新随机与数量调整；
 * - 搜索（结果超过随机数量 2 倍时可换一批或全部展开）；
 * - 页面最底部的“历史随机”，避免错过上一批里的好书。
 * 随机结果会按设备 + 书库存盘，只有用户主动点“重新随机”才会变化。
 */
@Composable
fun RemoteEbookLibraryScreen(
    deviceId: String,
    rootKey: String,
    dirPath: String,
    title: String,
    /** 冷启动恢复远端页面时允许显示灰色缓存（设备还没核对完）。 */
    allowOffline: Boolean = false,
    onBack: () -> Unit,
    onOpenDir: (dir: String, title: String) -> Unit,
    onOpenBook: (RemoteEbookEntry) -> Unit,
    /** 随机书库内阅读：只记随机书库自己的最近阅读。 */
    onOpenRandomBook: (RemoteEbookEntry, rootKey: String) -> Unit = { entry, _ -> onOpenBook(entry) },
    /** 远程文件夹随机：整本下载到本地解析，池子限定在当前文件夹。 */
    onStartRandomDir: (
        deviceId: String,
        rootKey: String,
        key: String,
        poolPaths: List<String>,
    ) -> Unit = { _, _, _, _ -> },
    /** 随机书库保存/删除本地副本后的提示。 */
    onMessage: (String) -> Unit = {},
    onOpenExport: (path: String) -> Unit = {},
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val scope = rememberCoroutineScope()
    fun saveRandomCopy(book: RemoteEbookEntry, batch: Long) {
        val key = randomSessionKey(deviceId, rootKey, batch, book.remotePath)
        if (key in randomSessionSaved || randomSessionSaving[key] == true) return
        randomSessionSaving[key] = true
        scope.launch {
            val temp = container.remoteLibrary.fetchEbookFile(book)
            if (temp == null) {
                randomSessionSaving.remove(key)
                onMessage("无法从 ${book.deviceName} 下载这本书")
                return@launch
            }
            val name = book.remotePath.substringAfterLast('/')
            val saved = container.ebookStore.importShelfFile(temp, name)
            runCatching { temp.delete() }
            randomSessionSaving.remove(key)
            if (saved == null) {
                onMessage("保存到默认书架失败")
            } else {
                randomSessionSaved[key] = saved.path
                onMessage("已保存到默认书架：${saved.displayTitle}")
            }
        }
    }
    fun deleteRandomCopy(book: RemoteEbookEntry, batch: Long) {
        val key = randomSessionKey(deviceId, rootKey, batch, book.remotePath)
        val localPath = randomSessionSaved[key] ?: return
        scope.launch {
            container.ebookStore.deleteShelf(listOf(localPath))
            randomSessionSaved.remove(key)
            onMessage("已删除默认书架里的本地副本")
        }
    }
    val libraries by container.remoteLibrary.libraries.collectAsStateWithLifecycle()
    val cachedLibraries by container.remoteLibrary.cachedLibraries.collectAsStateWithLifecycle()
    val recents by container.remoteLibrary.ebookRecents.collectAsStateWithLifecycle()
    val randomStates by container.remoteLibrary.ebookRandoms.collectAsStateWithLifecycle()
    val randomHistory by container.remoteLibrary.ebookRandomHistory.collectAsStateWithLifecycle()
    val randomRecents by container.remoteLibrary.ebookRandomRecents.collectAsStateWithLifecycle()
    val recentLimit by container.ebookPrefs.recentLimit.collectAsStateWithLifecycle()
    val archiveShards by container.ebookArchives.shards.collectAsStateWithLifecycle()
    val archiveDownloads by container.remoteDownloads.archiveDownloads.collectAsStateWithLifecycle()
    val lib = (if (allowOffline) cachedLibraries else libraries).firstOrNull { it.deviceId == deviceId }
    val root = lib?.let { container.remoteLibrary.ebookRootsOf(it) }
        ?.firstOrNull { it.key == rootKey }
    val history = remember(randomHistory, deviceId, rootKey) {
        randomHistory["$deviceId|$rootKey"].orEmpty()
    }
    var openedHistoryAt by com.aurora.music.ui.rememberEntryLongState("history_at")
    val historyBatch = history.firstOrNull { it.createdAt == openedHistoryAt }
    BackHandler(enabled = historyBatch != null) { openedHistoryAt = 0L }

    val libTitle = title.ifBlank { root?.displayName ?: "电子书" }
    Column(Modifier.fillMaxSize()) {
        Ios5NavBar(
            title = when {
                historyBatch != null -> "历史随机 · ${randomTimeLabel(historyBatch.createdAt)}"
                else -> libTitle
            },
            backLabel = if (historyBatch != null) libTitle else null,
            onBack = {
                if (historyBatch != null) openedHistoryAt = 0L else onBack()
            },
        )
        if (lib == null || root == null ||
            (!root.fastScan && !lib.online && !allowOffline && !lib.hasDownloads)
        ) {
            Ios5Empty("这台设备的资料库暂时不可用")
            return@Column
        }
        val online = lib.online
        val currentDir = when {
            root.shelf -> ""
            root.key == "all" -> ""
            dirPath.isNotBlank() -> dirPath
            else -> root.rootPath
        }
        val bookWires = remember(lib, root, currentDir) {
            booksInDir(lib, root, currentDir)
        }
        val books = remember(lib, root, recents, currentDir, bookWires) {
            bookWires.map { b -> toEntry(lib, b, recents, container.remoteLibrary, container.remoteDownloads) }
                .sortedBy { it.displayTitle.lowercase() }
        }
        val wireByPath = remember(bookWires) { bookWires.associateBy { it.path } }
        val downloads = container.remoteDownloads
        val dirs = remember(lib, root, currentDir) {
            subDirs(lib, root, currentDir)
        }
        val listState = com.aurora.music.ui.rememberPersistentLazyListState(
            "remote_ebook:$deviceId:$rootKey:$currentDir",
        )

        // “快速扫描（随机取书）”只作用于书库根目录；进一步进入子目录时回到普通浏览。
        val randomMode = root.fastScan && !root.shelf && dirPath.isBlank()
        val poolWires = remember(lib, root) { booksInDir(lib, root, "") }
        val poolBooks = remember(lib, root, recents, poolWires) {
            poolWires.map { b -> toEntry(lib, b, recents, container.remoteLibrary, container.remoteDownloads) }
                .sortedBy { it.displayTitle.lowercase() }
        }
        val poolPaths = remember(poolWires) { poolWires.map { it.path } }
        val poolByPath = remember(poolBooks) { poolBooks.associateBy { it.remotePath } }
        val poolWireByPath = remember(poolWires) { poolWires.associateBy { it.path } }
        val randomState = randomStates["$deviceId|$rootKey"]
        val count = randomState?.count ?: 20

        var query by com.aurora.music.ui.rememberEntryStringState("query")
        var searchSeed by com.aurora.music.ui.rememberEntryIntState("search_seed")
        var searchExpanded by com.aurora.music.ui.rememberEntryBooleanState("search_expanded")
        var archivesExpanded by com.aurora.music.ui.rememberEntryBooleanState("archives_expanded")
        var remoteSearchResults by remember(deviceId, rootKey) {
            mutableStateOf<List<RemoteEbookEntry>>(emptyList())
        }
        var remoteRandomLoading by remember(deviceId, rootKey) { mutableStateOf(false) }

        // 快速扫描书库不再整表下发：首次进入/切换数量时向服务端要一批，
        // 已有结果只补元信息，保持上次看到的那批书不变。
        LaunchedEffect(
            deviceId, rootKey, randomMode, online, root?.fastScan,
            randomState?.paths, poolPaths, count,
        ) {
            if (!randomMode) return@LaunchedEffect
            if (root?.fastScan == true) {
                if (!online) return@LaunchedEffect
                val st = randomState
                if (st == null || st.paths.isEmpty()) {
                    remoteRandomLoading = true
                    val loaded = container.remoteLibrary.ensureRemoteEbookRandom(deviceId, rootKey, count)
                    remoteRandomLoading = false
                    // 老桌面端没有 /library/ebook/random：退回快照里的本地池。
                    if (loaded == null && poolPaths.isNotEmpty()) {
                        container.remoteLibrary.ensureEbookRandom(deviceId, rootKey, poolPaths)
                    }
                } else {
                    container.remoteLibrary.requestEbookDetails(deviceId, st.paths)
                }
            } else if (poolPaths.isNotEmpty()) {
                container.remoteLibrary.ensureEbookRandom(deviceId, rootKey, poolPaths)
            }
        }

        // 大书库搜索走服务端；普通书库仍用本地列表，避免小库也要等网络。
        LaunchedEffect(deviceId, rootKey, query, randomMode, online, root?.fastScan) {
            if (!randomMode || !online || root?.fastScan != true) return@LaunchedEffect
            val q = query.trim()
            if (q.isEmpty()) {
                remoteSearchResults = emptyList()
                return@LaunchedEffect
            }
            kotlinx.coroutines.delay(250)
            val books = container.remoteLibrary.searchEbooks(deviceId, rootKey, q)
            remoteSearchResults = if (books != null) {
                books
                    .map { b -> toEntry(lib, b, recents, container.remoteLibrary, container.remoteDownloads) }
                    .sortedBy { it.displayTitle.lowercase() }
            } else {
                // 老桌面端没有搜索接口：退回快照里的本地列表。
                poolBooks.filter {
                    it.displayTitle.contains(q, ignoreCase = true) ||
                        it.author.contains(q, ignoreCase = true)
                }
            }
        }

        // 随机历史的书不一定在当前批次里：进入页面时补齐它们的元信息。
        LaunchedEffect(deviceId, rootKey, randomRecents, online, root?.fastScan) {
            if (!online || root?.fastScan != true) return@LaunchedEffect
            container.remoteLibrary.requestEbookDetails(
                deviceId,
                randomRecents["$deviceId|$rootKey"].orEmpty().map { it.path },
            )
        }

        val randomBooks = remember(randomState?.paths, poolByPath) {
            randomState?.paths.orEmpty().mapNotNull { poolByPath[it] }
        }
        val searchResults = remember(query, poolBooks, remoteSearchResults, root.fastScan) {
            val q = query.trim()
            when {
                q.isBlank() -> emptyList()
                root.fastScan -> remoteSearchResults
                else -> poolBooks.filter {
                    it.displayTitle.contains(q, ignoreCase = true) ||
                        it.author.contains(q, ignoreCase = true)
                }
            }
        }
        val searchTruncated = randomMode && query.isNotBlank() &&
            searchResults.size > count * 2 && !searchExpanded
        val searchBooks = remember(searchResults, searchSeed, count, searchExpanded, searchTruncated) {
            if (searchTruncated) searchResults.shuffled(Random(searchSeed)).take(count)
            else searchResults
        }

        if (historyBatch != null && randomMode) {
            val historyBooks = remember(historyBatch, poolByPath, online) {
                if (online) historyBatch.paths.mapNotNull { poolByPath[it] } else emptyList()
            }
            LaunchedEffect(deviceId, historyBatch.createdAt, online, historyBatch.paths) {
                if (online && root.fastScan) {
                    container.remoteLibrary.requestEbookDetails(deviceId, historyBatch.paths)
                }
            }
            val historyListState = com.aurora.music.ui.rememberPersistentLazyListState(
                "remote_ebook_history:$deviceId:$rootKey:${historyBatch.createdAt}",
            )
            LazyColumn(
                state = historyListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                item {
                    Ios5SectionTitle(
                        "${randomTimeLabel(historyBatch.createdAt)} · ${if (online) historyBooks.size else historyBatch.paths.size} 本",
                    )
                }
                if (historyBooks.isEmpty()) {
                    item {
                        Ios5Empty(
                            if (!online) "设备离线，无法查看这一批书"
                            else "这一批书已经不在书库里了",
                        )
                    }
                } else {
                    val batchKey = historyBatch.createdAt
                    ios5Rows(historyBooks, key = { it.key }) { _, b ->
                        BookRow(
                            book = b,
                            lib = lib,
                            root = root,
                            wire = wireByPath[b.remotePath] ?: poolWireByPath[b.remotePath],
                            randomMode = true,
                            savedKey = randomSessionKey(deviceId, rootKey, batchKey, b.remotePath),
                            onOpen = { onOpenRandomBook(b, rootKey) },
                            onSave = { saveRandomCopy(b, batchKey) },
                            onDelete = { deleteRandomCopy(b, batchKey) },
                            onOpenExport = onOpenExport,
                            onMessage = onMessage,
                        )
                    }
                }
            }
            return@Column
        }

        if (randomMode && online) {
            Ios5SearchBar(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索书名 / 作者",
            )
            RandomControls(
                randomMode = true,
                count = count,
                searching = query.isNotBlank(),
                searchCount = searchResults.size,
                searchTruncated = searchTruncated,
                searchExpanded = searchExpanded,
                onCountChange = {
                    if (root.fastScan) {
                        scope.launch {
                            val previous = container.remoteLibrary.ebookRandomState(deviceId, rootKey)
                            val next = container.remoteLibrary.rerollRemoteEbookRandom(
                                deviceId, rootKey, it, pushHistory = false,
                            )
                            if ((next == null || next.updatedAt == previous?.updatedAt) &&
                                poolPaths.isNotEmpty()
                            ) {
                                container.remoteLibrary.rerollEbookRandom(deviceId, rootKey, poolPaths, it)
                            }
                        }
                    } else {
                        container.remoteLibrary.setEbookRandomCount(deviceId, rootKey, it, poolPaths)
                    }
                },
                onReroll = {
                    clearRandomSession(deviceId, rootKey)
                    if (root.fastScan) {
                        scope.launch {
                            val previous = container.remoteLibrary.ebookRandomState(deviceId, rootKey)
                            val next = container.remoteLibrary.rerollRemoteEbookRandom(deviceId, rootKey, count)
                            if ((next == null || next.updatedAt == previous?.updatedAt) &&
                                poolPaths.isNotEmpty()
                            ) {
                                container.remoteLibrary.rerollEbookRandom(deviceId, rootKey, poolPaths, count)
                            }
                        }
                    } else {
                        container.remoteLibrary.rerollEbookRandom(deviceId, rootKey, poolPaths)
                    }
                },
                onSearchReroll = { searchSeed += 1 },
                onToggleExpand = { searchExpanded = !searchExpanded },
            )
        }

        val showRandom = randomMode && (query.isBlank() || !online)
        val displayBooks = when {
            !randomMode -> books
            !online -> emptyList()
            query.isNotBlank() -> searchBooks
            else -> randomBooks
        }
        val randomRecentBooks = remember(
            randomRecents, deviceId, rootKey, recentLimit, poolByPath, showRandom, online,
        ) {
            if (!showRandom || !online) emptyList()
            else randomRecents["$deviceId|$rootKey"].orEmpty()
                .sortedByDescending { it.lastReadAt }
                .take(recentLimit)
                .mapNotNull { poolByPath[it.path] }
        }
        val batchKey = randomState?.updatedAt ?: 0L

        // 快速扫描书库：只为当前随机展示的这批书按需解析，不碰“全部展开”的海量结果。
        val warmDetails = randomMode && online && root.fastScan &&
            !(query.isNotBlank() && searchExpanded && searchResults.size > count * 2)
        LaunchedEffect(deviceId, warmDetails, displayBooks.map { it.remotePath }) {
            if (warmDetails) {
                container.remoteLibrary.requestEbookDetails(
                    deviceId,
                    displayBooks.map { it.remotePath },
                )
            }
        }

        val archives = remember(root) { root.archives.orEmpty().sortedBy { it.shardIndex } }
        val hasArchivesBanner = dirPath.isBlank() && archives.isNotEmpty()
        val downloadedShardIds = remember(archiveShards) {
            archiveShards.filter { File(it.filePath).isFile }.map { it.id }.toSet()
        }

        if (!randomMode && dirs.isEmpty() && books.isEmpty() && !hasArchivesBanner) {
            Ios5Empty("这个文件夹是空的")
        } else if (randomMode && online && poolBooks.isEmpty() && !hasArchivesBanner && !remoteRandomLoading) {
            Ios5Empty("这个书库是空的")
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                if (randomMode && !online) {
                    item { Ios5Empty("设备离线：随机书库需要在线连接") }
                }
                if (!randomMode && dirs.isNotEmpty()) {
                    item { Ios5SectionTitle("文件夹（${dirs.size}）") }
                    ios5Rows(dirs, key = { it.second }) { _, d ->
                        val dirBooks = remember(lib, root, d.second) {
                            booksUnderDir(lib, root, d.second)
                        }
                        RemoteDownloadSwipeRow(
                            kind = RemoteDownloadKind.EBOOK_FOLDER,
                            deviceId = lib.deviceId,
                            remoteKey = "${root.key}|${d.second}",
                            remoteOnline = lib.online ||
                                dirBooks.any { downloads.isEbookDownloaded(lib.deviceId, it.path) },
                            onDownload = {
                                downloads.downloadEbookFolder(
                                    lib.deviceId, lib.deviceName, lib.baseUrl, root, d.second, d.first, dirBooks,
                                )
                            },
                        ) {
                            Ios5Cell(
                                title = d.first,
                                showChevron = false,
                                onClick = { onOpenDir(d.second, d.first) },
                                leading = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Ios5RemoteStatusIcon()
                                        Spacer(Modifier.width(8.dp))
                                        Icon(
                                            Icons.Filled.Folder,
                                            null,
                                            tint = Ios5Colors.IosBlue,
                                            modifier = Modifier.size(40.dp),
                                        )
                                    }
                                },
                                trailing = {
                                    Ios5RandomCollectionTrailing(
                                        count = dirBooks.size,
                                        onClick = {
                                            onStartRandomDir(
                                                lib.deviceId,
                                                root.key,
                                                "${root.key}|${d.second}",
                                                dirBooks.map { it.path },
                                            )
                                        },
                                    )
                                },
                            )
                        }
                    }
                }

                if (displayBooks.isNotEmpty()) {
                    val section = when {
                        !randomMode -> "电子书（${displayBooks.size}）"
                        query.isNotBlank() -> "搜索结果（${searchResults.size}）" +
                            if (searchTruncated) " · 随机显示 ${displayBooks.size} 本" else ""
                        else -> {
                            val total = if (root.fastScan) {
                                root.bookCount.coerceAtLeast(displayBooks.size)
                            } else {
                                poolBooks.size
                            }
                            if (randomBooks.size < total) {
                                "随机电子书（${displayBooks.size} / $total）"
                            } else {
                                "随机电子书（${displayBooks.size}）"
                            }
                        }
                    }
                    item { Ios5SectionTitle(section) }
                    ios5Rows(displayBooks, key = { it.key }) { _, b ->
                        BookRow(
                            book = b,
                            lib = lib,
                            root = root,
                            wire = wireByPath[b.remotePath] ?: poolWireByPath[b.remotePath],
                            randomMode = randomMode,
                            savedKey = randomSessionKey(deviceId, rootKey, batchKey, b.remotePath),
                            onOpen = {
                                if (randomMode) onOpenRandomBook(b, rootKey)
                                else onOpenBook(b)
                            },
                            onSave = { saveRandomCopy(b, batchKey) },
                            onDelete = { deleteRandomCopy(b, batchKey) },
                            onOpenExport = onOpenExport,
                            onMessage = onMessage,
                        )
                    }
                } else if (!randomMode && dirs.isNotEmpty()) {
                    item { Ios5SectionTitle("电子书") }
                    item { Ios5Empty("这个目录下没有电子书") }
                } else if (randomMode && online && query.isNotBlank()) {
                    item { Ios5Empty("没有找到匹配的书") }
                }

                if (showRandom && randomRecentBooks.isNotEmpty()) {
                    item { Ios5SectionTitle("最近阅读（${randomRecentBooks.size}）") }
                    ios5Rows(randomRecentBooks, key = { "recent:${it.key}" }) { _, b ->
                        BookRow(
                            book = b,
                            lib = lib,
                            root = root,
                            wire = wireByPath[b.remotePath] ?: poolWireByPath[b.remotePath],
                            randomMode = true,
                            savedKey = randomSessionKey(deviceId, rootKey, batchKey, b.remotePath),
                            onOpen = { onOpenRandomBook(b, rootKey) },
                            onSave = { saveRandomCopy(b, batchKey) },
                            onDelete = { deleteRandomCopy(b, batchKey) },
                            onOpenExport = onOpenExport,
                            onMessage = onMessage,
                        )
                    }
                }

                if (showRandom && history.isNotEmpty()) {
                    item { Ios5SectionTitle("历史随机") }
                    ios5Rows(history, key = { "history:${it.createdAt}" }) { _, batch ->
                        val visible = batch.paths.count { poolByPath.containsKey(it) }
                        Ios5Cell(
                            title = randomTimeLabel(batch.createdAt),
                            subtitle = "$visible 本",
                            onClick = { openedHistoryAt = batch.createdAt },
                        )
                    }
                }

                // 离线压缩包放在页面最下方，收进可折叠的二级菜单，默认收起。
                if (hasArchivesBanner) {
                    item(key = "archive-header-${root.key}") {
                        Ios5CollapsibleSectionTitle(
                            text = "离线压缩包（.podbooks.db）",
                            expanded = archivesExpanded,
                            count = "${archives.size} 个分片",
                            onToggle = { archivesExpanded = !archivesExpanded },
                        )
                    }
                    if (archivesExpanded) {
                        item(key = "archive-summary-${root.key}") {
                            val allDone = archives.all { it.id in downloadedShardIds }
                            val anyDownloading = archives.any { archiveDownloads[it.id]?.downloading == true }
                            val totalBytes = archives.sumOf { it.sizeBytes }
                            val totalBooks = archives.sumOf { it.readableBooks.coerceAtLeast(it.bookCount) }
                            Ios5Cell(
                                title = "${archives.size} 个分片 · 共 $totalBooks 本",
                                subtitle = "总计 ${formatRemoteArchiveSize(totalBytes)} · 下载后支持完全离线阅读与随机取书",
                                showChevron = false,
                                onClick = {},
                                trailing = {
                                    when {
                                        allDone -> Text(
                                            "已全部缓存",
                                            color = Ios5Colors.IosBlue,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        online && !anyDownloading -> Ios5SmallButton(
                                            text = "全部缓存",
                                            onClick = {
                                                downloads.downloadAllEbookArchives(
                                                    lib.deviceId,
                                                    lib.baseUrl,
                                                    archives.filter { it.id !in downloadedShardIds },
                                                )
                                            },
                                        )
                                        anyDownloading -> Text(
                                            "下载中",
                                            color = Ios5Colors.IosBlue,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                },
                            )
                        }
                        ios5Rows(archives, key = { "arch:${it.id}" }) { _, arch ->
                            val isCached = arch.id in downloadedShardIds
                            val st = archiveDownloads[arch.id]
                            RemoteArchiveShardRow(
                                shard = arch,
                                cached = isCached,
                                state = st,
                                online = online,
                                onDownload = { downloads.downloadEbookArchiveShard(lib.deviceId, lib.baseUrl, arch) },
                                onCancel = { downloads.cancelEbookArchiveDownload(arch.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RandomControls(
    randomMode: Boolean,
    count: Int,
    searching: Boolean,
    searchCount: Int,
    searchTruncated: Boolean,
    searchExpanded: Boolean,
    onCountChange: (Int) -> Unit,
    onReroll: () -> Unit,
    onSearchReroll: () -> Unit,
    onToggleExpand: () -> Unit,
) {
    if (!randomMode) return
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            "每次 $count 本",
            color = Ios5Colors.TextSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
        Ios5SmallButton(
            text = "",
            onClick = { onCountChange(count - 10) },
            modifier = Modifier.width(44.dp),
            leading = { CastChevron(pointsLeft = true, size = 12.dp) },
        )
        Ios5SmallButton(
            text = "",
            onClick = { onCountChange(count + 10) },
            modifier = Modifier.width(44.dp),
            leading = { CastChevron(pointsLeft = false, size = 12.dp) },
        )
        if (searching) {
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (searchTruncated) {
                    Ios5GlossButton(text = "换一批", onClick = onSearchReroll)
                    Ios5SmallButton(
                        text = "全部展开 $searchCount 本",
                        onClick = onToggleExpand,
                    )
                } else if (searchExpanded && searchCount > count * 2) {
                    Ios5SmallButton(text = "收起", onClick = onToggleExpand)
                }
            }
        } else {
            // 右侧剩余宽度：只保留随机入口，点书即读。
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Ios5GlossButton(
                    text = "重新随机",
                    onClick = onReroll,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private fun randomTimeLabel(createdAt: Long): String =
    runCatching {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(createdAt))
    }.getOrDefault("")

@Composable
private fun BookRow(
    book: RemoteEbookEntry,
    lib: RemoteDeviceLibrary,
    root: RemoteEbookRootWire,
    wire: RemoteEbookWire?,
    randomMode: Boolean,
    savedKey: String,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onOpenExport: (String) -> Unit = {},
    onMessage: (String) -> Unit = {},
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val downloads = container.remoteDownloads
    val openProgress by container.remoteLibrary.openProgress.collectAsStateWithLifecycle()
    val bookOpenKey = container.remoteLibrary.ebookOpenKey(book.deviceId, book.remotePath)
    val bookOpen = openProgress[bookOpenKey]
    if (randomMode) {
        val savedPath = randomSessionSaved[savedKey]
        val saving = randomSessionSaving[savedKey] == true
        val state = RemoteDownloadUi(
            status = when {
                saving -> RemoteDownloadStatus.DOWNLOADING
                savedPath != null -> RemoteDownloadStatus.DOWNLOADED
                else -> RemoteDownloadStatus.IDLE
            },
            progress = if (savedPath != null) 1f else 0f,
        )
        CompositionLocalProvider(
            LocalRemoteAvailable provides (lib.online || savedPath != null),
            LocalRemoteRelay provides lib.relay,
        ) {
            Ios5SwipeRow(
                state = state,
                onDownload = onSave,
                onDelete = onDelete,
                allowDownload = lib.online,
                downloadLabel = "存书架",
            ) {
                CompositionLocalProvider(LocalRemoteOpenProgress provides bookOpen) {
                    EbookRow(
                        title = book.displayTitle,
                        subtitle = authorAndProgress(book.author, 0f),
                        coverPath = book.coverUrl,
                        accentKey = book.key,
                        remote = true,
                        onClick = onOpen,
                        trailing = { menuOpen ->
                            EbookMoreButton(
                                menuOpen,
                                path = book.localPath.ifBlank { book.remotePath },
                                onOpenExport = onOpenExport,
                                onMessage = onMessage,
                                remoteEntry = book,
                            )
                        },
                    )
                }
            }
        }
        return
    }
    RemoteDownloadSwipeRow(
        kind = RemoteDownloadKind.EBOOK,
        deviceId = book.deviceId,
        remoteKey = book.remotePath,
        remoteOnline = lib.online || downloads.isEbookDownloaded(lib.deviceId, book.remotePath),
        // 只有 file id 的缓存书可以打开，但暂不提供下载动作（路径不带格式后缀）。
        allowDownload = !(wire?.idOnly ?: false),
        onDownload = {
            if (wire != null && !wire.idOnly) {
                downloads.downloadEbook(
                    book.deviceId, book.deviceName, lib.baseUrl, wire, book.coverUrl, root,
                )
            }
        },
    ) {
        CompositionLocalProvider(LocalRemoteOpenProgress provides bookOpen) {
            EbookRow(
                title = book.displayTitle,
                subtitle = authorAndProgress(book.author, 0f),
                coverPath = book.coverUrl,
                accentKey = book.key,
                remote = true,
                onClick = onOpen,
                trailing = { menuOpen ->
                    EbookMoreButton(
                        menuOpen,
                        path = book.localPath.ifBlank { book.remotePath },
                        onOpenExport = onOpenExport,
                        onMessage = onMessage,
                        remoteEntry = book,
                    )
                },
            )
        }
    }
}

private fun toEntry(
    lib: RemoteDeviceLibrary,
    b: RemoteEbookWire,
    recents: List<RemoteEbookEntry>,
    remoteLibrary: com.aurora.music.data.cast.RemoteLibraryManager,
    downloads: com.aurora.music.data.cast.RemoteDownloadManager,
): RemoteEbookEntry {
    val cached = recents.firstOrNull {
        it.deviceId == lib.deviceId && it.remotePath == b.path
    }
    return RemoteEbookEntry(
        deviceId = lib.deviceId,
        deviceName = lib.deviceName,
        remotePath = b.path,
        title = b.title,
        author = b.author,
        coverUrl = remoteLibrary.ebookCoverUrl(lib, b.path, b.hasCover),
        size = b.size,
        localPath = downloads.localEbookPath(lib.deviceId, b.path) ?: cached?.localPath.orEmpty(),
        lastReadAt = cached?.lastReadAt ?: 0L,
        mime = b.mime,
    )
}

private fun booksInDir(
    lib: RemoteDeviceLibrary,
    root: RemoteEbookRootWire,
    dir: String,
): List<RemoteEbookWire> {
    if (root.key == "all") return lib.ebooks
    val scoped = lib.ebooks.filter { b ->
        when {
            root.shelf -> b.rootKey == "shelf" || (b.rootKey.isBlank() && b.path.contains("/ebooks/shelf/"))
            b.rootKey == root.key -> true
            b.rootKey.isBlank() && root.rootPath.isNotBlank() ->
                b.path == root.rootPath || b.path.startsWith(root.rootPath.trimEnd('/') + "/")
            else -> false
        }
    }
    if (root.shelf || dir.isBlank()) return scoped
    return scoped.filter { File(it.path).parent == dir }
}

/** 目录下载用：包含所有子目录里的书。 */
private fun booksUnderDir(
    lib: RemoteDeviceLibrary,
    root: RemoteEbookRootWire,
    dir: String,
): List<RemoteEbookWire> {
    if (dir.isBlank()) return emptyList()
    val prefix = dir.trimEnd('/') + "/"
    return booksInDir(lib, root, "").filter { it.path.startsWith(prefix) }
}

private fun subDirs(
    lib: RemoteDeviceLibrary,
    root: RemoteEbookRootWire,
    dir: String,
): List<Pair<String, String>> {
    if (root.key == "all" || root.shelf) return emptyList()
    val base = dir.ifBlank { root.rootPath }
    if (base.isBlank()) return emptyList()
    val prefix = base.trimEnd('/') + "/"
    return lib.ebooks.asSequence()
        .map { it.path }
        .filter { it.startsWith(prefix) }
        .mapNotNull { path ->
            val rest = path.removePrefix(prefix)
            val idx = rest.indexOf('/')
            if (idx <= 0) null else rest.substring(0, idx)
        }
        .distinct()
        .sortedBy { it.lowercase() }
        .map { name -> name to (prefix + name) }
        .toList()
}

@Composable
private fun RemoteArchiveShardRow(
    shard: RemoteEbookArchiveWire,
    cached: Boolean,
    state: ArchiveDownloadState?,
    online: Boolean,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
) {
    val pct = if (state != null && state.totalBytes > 0L) {
        ((state.downloadedBytes * 100.0) / state.totalBytes).toInt().coerceIn(0, 100)
    } else {
        0
    }
    val statusText = when {
        cached -> "已缓存到本地 · 可离线阅读"
        state?.downloading == true -> "下载中 $pct% (${formatRemoteArchiveSize(state.downloadedBytes)} / ${formatRemoteArchiveSize(state.totalBytes)})"
        state?.error != null -> "失败：${state.error}"
        else -> "${shard.readableBooks.coerceAtLeast(shard.bookCount)} 本 · ${formatRemoteArchiveSize(shard.sizeBytes)}"
    }
    Ios5Cell(
        title = shard.fileName.ifBlank { "分片 ${shard.shardIndex}/${shard.shardTotal}" },
        subtitle = statusText,
        showChevron = false,
        onClick = {},
        trailing = {
            when {
                cached -> Text(
                    "已缓存",
                    color = Ios5Colors.IosBlue,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
                state?.downloading == true -> Ios5SmallButton(
                    text = "取消",
                    onClick = onCancel,
                )
                online -> Ios5SmallButton(
                    text = if (state?.error != null) "重试" else "缓存",
                    onClick = onDownload,
                )
            }
        },
    )
}

private fun formatRemoteArchiveSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val mb = bytes / (1024.0 * 1024.0)
    if (mb < 1024.0) return String.format(Locale.US, "%.0f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

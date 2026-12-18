package com.aurora.music.ui.tabs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.cast.RemoteDownloadKind
import com.aurora.music.data.ebook.EBOOK_SHELF_ROOT_ID
import com.aurora.music.ui.components.RemoteDownloadSwipeRow
import com.aurora.music.ui.ebook.LocalShelfBook
import com.aurora.music.ui.ebook.ShelfColumn
import com.aurora.music.ui.ebook.shelfRows
import com.aurora.music.ui.ios5.Ios5Cell
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5Group
import com.aurora.music.ui.ios5.Ios5NavBar
import com.aurora.music.ui.ios5.Ios5RandomCollectionTrailing
import com.aurora.music.ui.ios5.Ios5SectionTitle
import com.aurora.music.ui.ios5.ios5Rows

// 电子书 Tab：顶部最近阅读（最近的在最上，条数由 设置 → 电子书设置 控制，5..20），
// 下面是书库入口：默认书架置顶，其次各文件夹按名称字母序。
@Composable
fun EbooksTab(
    onOpenShelf: () -> Unit,
    onOpenRoot: (rootId: Long, dir: String, title: String) -> Unit,
    onOpenBook: (path: String) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenExport: (path: String) -> Unit,
    onMessage: (String) -> Unit = {},
    onStartRandomShelf: () -> Unit = {},
    onStartRandomRoot: (rootId: Long, dir: String, title: String) -> Unit = { _, _, _ -> },
    remoteLibraries: List<com.aurora.music.data.cast.RemoteDeviceLibrary> = emptyList(),
    remoteRecents: List<com.aurora.music.data.cast.RemoteEbookEntry> = emptyList(),
    onOpenRemoteBook: (com.aurora.music.data.cast.RemoteEbookEntry) -> Unit = {},
    onStartRandomRemoteRoot: (deviceId: String, rootKey: String) -> Unit = { _, _ -> },
    onStartRandomRemotePool: (deviceId: String, rootKey: String, poolPaths: List<String>) -> Unit =
        { _, _, _ -> },
    onOpenRemoteRoot: (deviceId: String, rootKey: String, title: String) -> Unit = { _, _, _ -> },
    onOpenArchiveGroup: (groupId: String, title: String) -> Unit = { _, _ -> },
    onStartRandomArchiveGroup: (groupId: String) -> Unit = {},
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val recents = container.ebookStore.recents.collectAsStateWithLifecycle()
    val pinnedRecents = container.ebookStore.pinnedRecents.collectAsStateWithLifecycle()
    val recentLimit = container.ebookPrefs.recentLimit.collectAsStateWithLifecycle()
    val roots = container.ebookStore.roots.collectAsStateWithLifecycle()
    val counts = container.ebookStore.counts.collectAsStateWithLifecycle()
    val archiveGroups = container.ebookArchives.groups.collectAsStateWithLifecycle()
    val enabledRoots = roots.value.filter { it.enabled }.sortedBy { it.displayName.lowercase() }

    Column(Modifier.fillMaxSize()) {
        Ios5NavBar(title = "电子书", onSearch = onOpenSearch, showTranslate = false)
        ShelfColumn(
            state = com.aurora.music.ui.rememberPersistentLazyListState("tab:ebooks"),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) { shelf ->
            // 置顶书全部固定在顶部、不占 recentLimit 名额；最近阅读只含本地书与压缩书。
            val displayRecents = com.aurora.music.data.ebook.EbookRecentsPolicy.displayOrder(
                pinnedRecents.value,
                recents.value,
                recentLimit.value,
            )
            if (displayRecents.isNotEmpty()) {
                item { Ios5SectionTitle("最近阅读") }
                shelfRows(shelf, displayRecents, key = { it.path }) { b ->
                    LocalShelfBook(b, onOpenBook, onOpenExport, onMessage, recent = true)
                }
            }
            item { Ios5SectionTitle("书库") }
            item {
                Ios5Group(Modifier.padding(horizontal = 12.dp)) {
                    Ios5Cell(
                        title = "默认书架",
                        subtitle = "外部打开的电子书都存在这里",
                        showChevron = false,
                        onClick = onOpenShelf,
                        leading = {
                            Icon(Icons.Filled.Book, null, tint = Ios5Colors.IosBlue, modifier = Modifier.size(40.dp))
                        },
                        trailing = {
                            Ios5RandomCollectionTrailing(
                                count = counts.value[EBOOK_SHELF_ROOT_ID] ?: 0,
                                onClick = onStartRandomShelf,
                            )
                        },
                    )
                    enabledRoots.forEach { r ->
                        Ios5CellDivider()
                        Ios5Cell(
                            title = r.displayName,
                            subtitle = r.rootPath,
                            showChevron = false,
                            onClick = { onOpenRoot(r.id, r.rootPath, r.displayName) },
                            leading = {
                                Icon(Icons.Filled.Folder, null, tint = Ios5Colors.IosBlue, modifier = Modifier.size(40.dp))
                            },
                            trailing = {
                                Ios5RandomCollectionTrailing(
                                    count = counts.value[r.id] ?: 0,
                                    onClick = { onStartRandomRoot(r.id, r.rootPath, r.displayName) },
                                )
                            },
                        )
                    }
                    archiveGroups.value.forEach { g ->
                        Ios5CellDivider()
                        Ios5Cell(
                            title = g.libraryName,
                            subtitle = "离线压缩书库 · ${g.shards.size} 分片 · ${formatEbookArchiveSize(g.totalSizeBytes)}",
                            showChevron = false,
                            onClick = { onOpenArchiveGroup(g.groupId, g.libraryName) },
                            leading = {
                                Icon(Icons.Filled.Book, null, tint = Ios5Colors.IosBlue, modifier = Modifier.size(40.dp))
                            },
                            trailing = {
                                Ios5RandomCollectionTrailing(
                                    count = g.totalReadableBooks,
                                    onClick = { onStartRandomArchiveGroup(g.groupId) },
                                )
                            },
                        )
                    }
                }
            }
            remoteLibraries.filter { it.ebookRoots.isNotEmpty() }.forEach { lib ->
                val remoteTotal = container.remoteLibrary.ebookRootsOf(lib)
                    .sumOf { it.bookCount }
                    .takeIf { it > 0 } ?: lib.ebooks.size
                item(key = "remote-ebooks-${lib.deviceId}") {
                    Ios5SectionTitle("${lib.deviceName}${lib.statusSuffix} - 远程（$remoteTotal）")
                }
                val roots = container.remoteLibrary.ebookRootsOf(lib)
                ios5Rows(roots, key = { "r:${lib.deviceId}:${it.key}" }) { _, r ->
                    val rootBooks = remoteBooksInRoot(lib, r)
                    RemoteDownloadSwipeRow(
                        kind = RemoteDownloadKind.EBOOK_ROOT,
                        deviceId = lib.deviceId,
                        remoteKey = r.key,
                        remoteOnline = lib.online ||
                            rootBooks.any {
                                container.remoteDownloads.isEbookDownloaded(lib.deviceId, it.path)
                            },
                        onDownload = {
                            container.remoteDownloads.downloadEbookRoot(
                                lib.deviceId, lib.deviceName, lib.baseUrl, r, rootBooks,
                            )
                        },
                    ) {
                        Ios5Cell(
                            title = r.displayName.ifBlank { "电子书" },
                            subtitle = when {
                                r.shelf -> "外部打开的电子书都存在这里"
                                r.fastScan -> "快速扫描 · 随机取书 · ${r.rootPath}"
                                r.rootPath.isBlank() -> "${r.bookCount} 本 · 仅显示已缓存的书"
                                else -> r.rootPath
                            },
                            showChevron = false,
                            onClick = { onOpenRemoteRoot(lib.deviceId, r.key, r.displayName) },
                            leading = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    com.aurora.music.ui.components.Ios5RemoteStatusIcon()
                                    Spacer(Modifier.width(8.dp))
                                    Icon(
                                        if (r.shelf) Icons.Filled.Book else Icons.Filled.Folder,
                                        null,
                                        tint = Ios5Colors.IosBlue,
                                        modifier = Modifier.size(40.dp),
                                    )
                                }
                            },
                            trailing = if (lib.cacheOnly) {
                                null
                            } else {
                                {
                                    Ios5RandomCollectionTrailing(
                                        count = r.bookCount,
                                        onClick = {
                                            // 默认书架 / “全部”没有服务端 rootKey，直接把书单作为池子整本下载解析。
                                            if (r.shelf || r.key == "all") {
                                                onStartRandomRemotePool(
                                                    lib.deviceId,
                                                    if (r.shelf) "shelf" else "all",
                                                    remoteBooksInRoot(lib, r).map { it.path },
                                                )
                                            } else {
                                                onStartRandomRemoteRoot(lib.deviceId, r.key)
                                            }
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
            }
            if (displayRecents.isEmpty() && enabledRoots.isEmpty() && archiveGroups.value.isEmpty() && remoteLibraries.all { it.ebookRoots.isEmpty() }) {
                item { Ios5Empty("还没有电子书\n请到 设置 → 电子书来源 添加目录并扫描\n也可以用其他应用打开 epub/mobi/azw3 存入默认书架") }
            }
        }
    }
}

private fun remoteBooksInRoot(
    lib: com.aurora.music.data.cast.RemoteDeviceLibrary,
    root: com.aurora.music.data.cast.RemoteEbookRootWire,
): List<com.aurora.music.data.cast.RemoteEbookWire> {
    if (root.key == "all") return lib.ebooks
    return lib.ebooks.filter { b ->
        when {
            root.shelf -> b.rootKey == "shelf" || (b.rootKey.isBlank() && b.path.contains("/ebooks/shelf/"))
            b.rootKey == root.key -> true
            b.rootKey.isBlank() && root.rootPath.isNotBlank() ->
                b.path == root.rootPath || b.path.startsWith(root.rootPath.trimEnd('/') + "/")
            else -> false
        }
    }
}

private fun formatEbookArchiveSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val mb = bytes / (1024.0 * 1024.0)
    if (mb < 1024.0) return String.format(java.util.Locale.US, "%.0f MB", mb)
    return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
}

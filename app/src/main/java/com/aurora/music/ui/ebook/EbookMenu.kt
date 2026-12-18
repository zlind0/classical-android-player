package com.aurora.music.ui.ebook

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.aurora.music.AuroraApplication
import com.aurora.music.data.cast.RemoteEbookEntry
import com.aurora.music.data.ebook.archive.isArchiveBookPath
import com.aurora.music.ui.ios5.Ios5ArrowPopup
import com.aurora.music.ui.ios5.Ios5PopoverDivider
import com.aurora.music.ui.ios5.Ios5PopoverItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 长按书本时弹出的操作菜单。
 *
 * 菜单按书目类型与所在位置动态组合：
 * - 所有书：分享、转换为有声书；
 * - 压缩书：收藏 / 取消收藏；
 * - 云端书：下载 / 删除下载、入库；随机书：存入默认书架 / 删除书架副本；
 * - 最近阅读：置顶 / 取消置顶、删除阅读记录。
 */
@Composable
internal fun EbookMenu(
    menuOpen: androidx.compose.runtime.MutableState<Boolean>,
    path: String,
    onOpenExport: (path: String) -> Unit,
    onMessage: (String) -> Unit = {},
    /** 仅最近阅读里传 true：菜单里出现置顶/取消置顶。 */
    showPin: Boolean = false,
    pinned: Boolean = false,
    randomRecentRoot: String? = null,
    /** 云端书：用于入库 / 分享 / 转换为有声书。 */
    remoteEntry: RemoteEbookEntry? = null,
    randomMode: Boolean = false,
    copyAction: Pair<String, () -> Unit>? = null,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as AuroraApplication).container
    val scope = rememberCoroutineScope()
    // Keep the coroutine scope alive after dismissing the popup, but only
    // measure the anchor and subscribe to favorites while the menu is open.
    var open by menuOpen
    if (!open) return
    var anchor by remember { mutableStateOf<Rect?>(null) }
    Spacer(Modifier.fillMaxSize().onGloballyPositioned { anchor = it.boundsInWindow() })
    val rect = anchor ?: return

    val favorites by container.ebookArchives.favorites.collectAsStateWithLifecycle()
    val isArchive = isArchiveBookPath(path)
    val isFavorite = path in favorites

    val lifecycleOwner = LocalLifecycleOwner.current
    val items = buildList<Pair<String, () -> Unit>> {
        add("分享" to {
            onMessage("正在准备分享…")
            container.ebookShare.share(path, remoteEntry) { msg ->
                if (msg != null) onMessage(msg)
            }
        })
        add("转换为有声书" to {
            if (remoteEntry == null) {
                onOpenExport(path)
            } else {
                scope.launch {
                    val local = remoteDownloadsPath(container, remoteEntry)
                        ?: withContext(Dispatchers.IO) {
                            container.remoteLibrary.fetchEbookFile(remoteEntry)?.absolutePath
                        }
                    if (local == null) {
                        onMessage("无法下载这本书，暂时不能转换为有声书")
                    } else {
                        withContext(Dispatchers.Main) { onOpenExport(local) }
                    }
                }
            }
        })
        if (isArchive) {
            add((if (isFavorite) "取消收藏" else "收藏") to {
                scope.launch {
                    val wasFavorite = isFavorite
                    val now = container.ebookArchives.toggleFavorite(path)
                    onMessage(
                        when {
                            now -> "已收藏"
                            wasFavorite -> "已取消收藏"
                            else -> "收藏失败"
                        },
                    )
                }
            })
        }
        if (copyAction != null) add(copyAction)
        // 随机书的“存入默认书架”还会记录本批次的副本，避免再提供重复的入库入口。
        if (remoteEntry != null && !randomMode) {
            add("入库" to {
                scope.launch {
                    val source = withContext(Dispatchers.IO) {
                        remoteDownloadsPath(container, remoteEntry)
                            ?.let { java.io.File(it) }
                            ?: container.remoteLibrary.fetchEbookFile(remoteEntry)
                    }
                    if (source == null) {
                        onMessage("入库失败：原文件不可用")
                    } else {
                        val imported = withContext(Dispatchers.IO) {
                            container.ebookStore.importShelfFile(
                                source,
                                remoteEntry.remotePath.substringAfterLast('/'),
                            )
                        }
                        onMessage(if (imported != null) "已存入默认书架" else "入库失败")
                    }
                }
            })
        }
        if (showPin) {
            add((if (pinned) "取消置顶" else "置顶") to {
                scope.launch {
                    container.ebookStore.setPinned(path, !pinned)
                    onMessage(if (pinned) "已取消置顶" else "已置顶")
                }
            })
        }
        if (showPin || randomRecentRoot != null) {
            add("删除最近阅读及进度" to {
                // Removing the book disposes its own composition before the callback returns.
                lifecycleOwner.lifecycleScope.launch {
                    container.ebookTts.forgetReadingPosition(path)
                    container.ebookStore.removeRecent(path)
                    if (randomRecentRoot != null && remoteEntry != null) {
                        container.remoteLibrary.removeRandomEbookRecent(
                            remoteEntry.deviceId, randomRecentRoot, remoteEntry.remotePath,
                        )
                    }
                    onMessage("已移出最近阅读并清除进度")
                }
            })
        }
    }

    Ios5ArrowPopup(
        anchor = rect,
        onDismiss = { open = false },
        title = "电子书",
    ) {
        items.forEachIndexed { index, (label, action) ->
            if (index > 0) Ios5PopoverDivider()
            Ios5PopoverItem(
                text = label,
                onClick = {
                    open = false
                    action()
                },
            )
        }
    }
}

private fun remoteDownloadsPath(
    container: com.aurora.music.data.AppContainer,
    entry: RemoteEbookEntry,
): String? = container.remoteDownloads.localEbookPath(entry.deviceId, entry.remotePath)

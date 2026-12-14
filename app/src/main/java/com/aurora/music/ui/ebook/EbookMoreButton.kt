package com.aurora.music.ui.ebook

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.cast.RemoteEbookEntry
import com.aurora.music.data.ebook.archive.isArchiveBookPath
import com.aurora.music.ui.ios5.Ios5ArrowPopup
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5PopoverDivider
import com.aurora.music.ui.ios5.Ios5PopoverItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 所有电子书 Cell 右侧统一的灰色三点按钮。
 *
 * 菜单按书目类型与所在位置动态组合：
 * - 所有书：分享、转换为有声书；
 * - 压缩书：收藏 / 取消收藏；
 * - 云端书：入库；
 * - 最近阅读：置顶 / 取消置顶。
 */
@Composable
fun EbookMoreButton(
    menuOpen: androidx.compose.runtime.MutableState<Boolean>,
    path: String,
    onOpenExport: (path: String) -> Unit,
    onMessage: (String) -> Unit = {},
    /** 仅最近阅读里传 true：菜单里出现置顶/取消置顶。 */
    showPin: Boolean = false,
    pinned: Boolean = false,
    /** 云端书：用于入库 / 分享 / 转换为有声书。 */
    remoteEntry: RemoteEbookEntry? = null,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as AuroraApplication).container
    val scope = rememberCoroutineScope()
    val favorites by container.ebookArchives.favorites.collectAsStateWithLifecycle()
    val isArchive = isArchiveBookPath(path)
    val isFavorite = path in favorites
    var anchor by remember { mutableStateOf<Rect?>(null) }
    var open by menuOpen

    Box(
        Modifier
            .size(40.dp)
            .onGloballyPositioned { anchor = it.boundsInWindow() }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { open = true },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Filled.MoreHoriz,
            "更多",
            tint = Ios5Colors.TextSecondary,
            modifier = Modifier.size(22.dp),
        )
    }

    val rect = anchor
    if (!open || rect == null) return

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
        if (remoteEntry != null) {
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

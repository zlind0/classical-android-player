package com.aurora.music.ui.ebook

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.ebook.archive.ArchiveBookSummary
import com.aurora.music.data.ebook.archive.ArchiveSubDir
import com.aurora.music.ui.ios5.Ios5ButtonTone
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5GlossButton
import com.aurora.music.ui.ios5.Ios5Loading
import com.aurora.music.ui.ios5.Ios5NavBar
import com.aurora.music.ui.ios5.Ios5RandomCollectionTrailing
import com.aurora.music.ui.ios5.Ios5SearchBar
import com.aurora.music.ui.ios5.Ios5SectionTitle
import com.aurora.music.ui.ios5.Ios5SmallButton
import com.aurora.music.ui.ios5.ScaledListText
import com.aurora.music.ui.ios5.ios5Rows
import com.aurora.music.ui.tabs.EbookRow
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 离线压缩电子书库浏览页（直接查询只读 `.podbooks.db` 分片，零临时文件）。
 */
private enum class ArchiveBrowseMode { BROWSE, RANDOM, FAVORITES }

@Composable
fun ArchiveLibraryScreen(
    groupId: String,
    dirPath: String = "",
    title: String = "",
    onBack: () -> Unit,
    onOpenDir: (dirPath: String, title: String) -> Unit,
    onOpenBook: (bookPath: String) -> Unit,
    onStartRandom: (groupId: String, dirPath: String) -> Unit,
    onOpenExport: (path: String) -> Unit = {},
    onMessage: (String) -> Unit = {},
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val scope = rememberCoroutineScope()
    val groups by container.ebookArchives.groups.collectAsStateWithLifecycle()
    val group = remember(groups, groupId) { groups.firstOrNull { it.groupId == groupId } }

    var query by remember(groupId, dirPath) { mutableStateOf("") }
    var loading by remember(groupId, dirPath) { mutableStateOf(true) }
    var loadingMore by remember(groupId, dirPath) { mutableStateOf(false) }
    var dirs by remember(groupId, dirPath) { mutableStateOf<List<ArchiveSubDir>>(emptyList()) }
    var books by remember(groupId, dirPath) { mutableStateOf<List<ArchiveBookSummary>>(emptyList()) }
    var offset by remember(groupId, dirPath) { mutableIntStateOf(0) }
    var hasMore by remember(groupId, dirPath) { mutableStateOf(false) }
    var searchResults by remember(groupId) { mutableStateOf<List<ArchiveBookSummary>>(emptyList()) }
    var searching by remember(groupId) { mutableStateOf(false) }

    // 「目录浏览 / 随机选书 / 收藏的书」三态；模式和随机批次都按导航条目记忆。
    var browseModeOrdinal by com.aurora.music.ui.rememberEntryIntState("archive_browse_mode", 0)
    val browseMode = ArchiveBrowseMode.entries.getOrElse(browseModeOrdinal) { ArchiveBrowseMode.BROWSE }
    val randomMode = browseMode == ArchiveBrowseMode.RANDOM
    var randomCount by com.aurora.music.ui.rememberEntryIntState("archive_random_count", 20)
    var randomReload by remember(groupId, dirPath) { mutableIntStateOf(0) }
    var randomBooks by remember(groupId, dirPath) {
        mutableStateOf<List<ArchiveBookSummary>>(emptyList())
    }
    var randomLoading by remember(groupId, dirPath) { mutableStateOf(false) }
    var randomLoadedKey by remember(groupId, dirPath) { mutableStateOf("") }

    val favoritePaths by container.ebookArchives.favorites.collectAsStateWithLifecycle()
    val deletedDirs by container.ebookArchives.deletedDirs.collectAsStateWithLifecycle()
    var favoriteBooks by remember(groupId) { mutableStateOf<List<ArchiveBookSummary>>(emptyList()) }
    var favoritesLoading by remember(groupId) { mutableStateOf(false) }

    val pageSize = 60

    LaunchedEffect(groupId, dirPath, groups.size, deletedDirs) {
        loading = true
        val listing = container.ebookArchives.listDir(groupId, dirPath, limit = pageSize, offset = 0)
        dirs = listing.dirs
        books = listing.books
        offset = listing.books.size
        hasMore = listing.books.size >= pageSize
        loading = false
    }

    LaunchedEffect(groupId, query, deletedDirs) {
        val q = query.trim()
        if (q.isEmpty()) {
            searchResults = emptyList()
            searching = false
            return@LaunchedEffect
        }
        searching = true
        delay(200)
        searchResults = container.ebookArchives.search(groupId, q, limit = 100)
        searching = false
    }

    // 随机批次只在进入随机模式、改数量或点「重新随机」时取一次：
    // 在两种模式间来回切换不会重抽，从阅读页返回也保持同一批书。
    val randomKey = "$groupId|$dirPath|$randomCount|$randomReload|${deletedDirs.hashCode()}"
    LaunchedEffect(randomKey, randomMode) {
        if (!randomMode) return@LaunchedEffect
        if (randomLoadedKey == randomKey) return@LaunchedEffect
        randomLoading = true
        randomBooks = container.ebookArchives.randomBooks(groupId, dirPath, randomCount)
        randomLoadedKey = randomKey
        randomLoading = false
    }

    // 收藏列表随 favorites / 已挂载分片变化即时刷新：取消收藏后立刻从列表移除。
    LaunchedEffect(groupId, favoritePaths, browseMode, groups.size, deletedDirs) {
        if (browseMode != ArchiveBrowseMode.FAVORITES) return@LaunchedEffect
        favoritesLoading = true
        favoriteBooks = container.ebookArchives.favoriteBooks(groupId)
        favoritesLoading = false
    }

    val listState = com.aurora.music.ui.rememberPersistentLazyListState("archive_lib:$groupId:$dirPath")
    val pageTitle = title.ifBlank {
        dirPath.substringAfterLast('/').ifBlank { group?.libraryName ?: "离线压缩书库" }
    }

    Column(Modifier.fillMaxSize()) {
        Ios5NavBar(
            title = pageTitle,
            onBack = onBack,
            actionLabel = "随机阅读",
            onAction = { onStartRandom(groupId, dirPath) },
            showTranslate = false,
        )
        Ios5SearchBar(
            value = query,
            onValueChange = { query = it },
            placeholder = "搜索当前书库（书名 / 作者）",
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Ios5SmallButton(
                text = "目录浏览",
                onClick = { browseModeOrdinal = ArchiveBrowseMode.BROWSE.ordinal },
                tone = if (browseMode == ArchiveBrowseMode.BROWSE) Ios5ButtonTone.Blue else Ios5ButtonTone.Grey,
                modifier = Modifier.weight(1f),
            )
            Ios5SmallButton(
                text = "随机选书",
                onClick = { browseModeOrdinal = ArchiveBrowseMode.RANDOM.ordinal },
                tone = if (browseMode == ArchiveBrowseMode.RANDOM) Ios5ButtonTone.Blue else Ios5ButtonTone.Grey,
                modifier = Modifier.weight(1f),
            )
            Ios5SmallButton(
                text = "收藏的书",
                onClick = { browseModeOrdinal = ArchiveBrowseMode.FAVORITES.ordinal },
                tone = if (browseMode == ArchiveBrowseMode.FAVORITES) Ios5ButtonTone.Blue else Ios5ButtonTone.Grey,
                modifier = Modifier.weight(1f),
            )
        }
        if (randomMode && query.isBlank()) {
            ArchiveRandomControls(
                count = randomCount,
                onCountChange = { randomCount = it.coerceIn(10, 100) },
                onReroll = { randomReload += 1 },
            )
        }
        when {
            query.isNotBlank() -> {
                if (searching && searchResults.isEmpty()) {
                    Ios5Loading()
                } else if (searchResults.isEmpty()) {
                    Ios5Empty("没有找到匹配的书")
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 16.dp),
                    ) {
                        item { Ios5SectionTitle("搜索结果（${searchResults.size}）") }
                        ios5Rows(searchResults, key = { "${it.shardId}:${it.bookId}" }) { _, b ->
                            ArchiveBookRow(b = b, onOpen = { onOpenBook(b.bookPath) }, onOpenExport = onOpenExport, onMessage = onMessage)
                        }
                    }
                }
            }

            randomMode -> {
                when {
                    randomLoading && randomBooks.isEmpty() -> Ios5Loading()
                    randomBooks.isEmpty() -> {
                        Ios5Empty(
                            if (group == null) "该离线压缩书库未挂载或文件缺失"
                            else "这个书库还没有可随机阅读的书",
                        )
                    }
                    else -> {
                        val total = group?.totalReadableBooks ?: randomBooks.size
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 16.dp),
                        ) {
                            item {
                                Ios5SectionTitle(
                                    if (randomBooks.size < total) {
                                        "随机电子书（${randomBooks.size} / $total）"
                                    } else {
                                        "随机电子书（${randomBooks.size}）"
                                    },
                                )
                            }
                            ios5Rows(randomBooks, key = { "${it.shardId}:${it.bookId}" }) { _, b ->
                                ArchiveBookRow(
                                    b = b,
                                    onOpen = { onOpenBook(b.bookPath) },
                                    onOpenExport = onOpenExport,
                                    onMessage = onMessage,
                                )
                            }
                        }
                    }
                }
            }

            browseMode == ArchiveBrowseMode.FAVORITES -> {
                when {
                    favoritesLoading && favoriteBooks.isEmpty() -> Ios5Loading()
                    favoriteBooks.isEmpty() -> Ios5Empty(
                        "还没有收藏的书\n在随机阅读或书目菜单中点「收藏」即可加入",
                    )
                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 16.dp),
                        ) {
                            item { Ios5SectionTitle("收藏的书（${favoriteBooks.size}）") }
                            ios5Rows(favoriteBooks, key = { "${it.shardId}:${it.bookId}" }) { _, b ->
                                ArchiveBookRow(
                                    b = b,
                                    onOpen = { onOpenBook(b.bookPath) },
                                    onOpenExport = onOpenExport,
                                    onMessage = onMessage,
                                )
                            }
                        }
                    }
                }
            }

            loading -> Ios5Loading()

            dirs.isEmpty() && books.isEmpty() -> {
                Ios5Empty(if (group == null) "该离线压缩书库未挂载或文件缺失" else "这个目录下没有电子书")
            }

            else -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    if (dirs.isNotEmpty()) {
                        item { Ios5SectionTitle("文件夹（${dirs.size}）") }
                        ios5Rows(dirs, key = { it.dirPath }) { _, d ->
                            SwipeDeleteDirRow(
                                onDelete = {
                                    scope.launch {
                                        container.ebookArchives.deleteDirectory(groupId, d.dirPath)
                                        onMessage("已删除目录「${d.name}」，可在 设置 → 电子书来源 → 离线压缩书库 还原")
                                    }
                                },
                            ) {
                                ArchiveDirRow(
                                    dir = d,
                                    onClick = { onOpenDir(d.dirPath, d.name) },
                                    onRandom = { onStartRandom(groupId, d.dirPath) },
                                )
                            }
                        }
                    }
                    if (books.isNotEmpty()) {
                        item { Ios5SectionTitle("电子书（${books.size}${if (hasMore) "+" else ""}）") }
                        ios5Rows(books, key = { "${it.shardId}:${it.bookId}" }) { _, b ->
                            ArchiveBookRow(b = b, onOpen = { onOpenBook(b.bookPath) }, onOpenExport = onOpenExport, onMessage = onMessage)
                        }
                        if (hasMore) {
                            item(key = "load_more:$offset") {
                                LaunchedEffect(offset) {
                                    if (!loadingMore) {
                                        loadingMore = true
                                        val next = container.ebookArchives.listDir(
                                            groupId = groupId,
                                            dirPath = dirPath,
                                            limit = pageSize,
                                            offset = offset,
                                        )
                                        if (next.books.isNotEmpty()) {
                                            books = (books + next.books)
                                                .distinctBy { "${it.shardId}:${it.bookId}" }
                                            offset += next.books.size
                                            hasMore = next.books.size >= pageSize
                                        } else {
                                            hasMore = false
                                        }
                                        loadingMore = false
                                    }
                                }
                                Row(
                                    Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (loadingMore) {
                                        Ios5Loading()
                                    } else {
                                        Ios5GlossButton(
                                            text = "加载更多",
                                            onClick = {},
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArchiveRandomControls(
    count: Int,
    onCountChange: (Int) -> Unit,
    onReroll: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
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
        Ios5GlossButton(
            text = "重新随机",
            onClick = onReroll,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SwipeDeleteDirRow(
    onDelete: () -> Unit,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val actionWidth = 78.dp
    val actionPx = with(density) { actionWidth.toPx() }.coerceAtLeast(1f)
    val offset = remember { Animatable(0f) }
    var dragX by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()

    Box(Modifier.fillMaxWidth().clipToBounds()) {
        Row(Modifier.matchParentSize()) {
            Spacer(Modifier.weight(1f))
            Box(
                Modifier.fillMaxHeight().width(actionWidth)
                    .background(Ios5Colors.buttonRedBrush)
                    .clickable {
                        onDelete()
                        dragX = 0f
                        scope.launch { offset.animateTo(0f, tween(160)) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "删除",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Box(
            Modifier.fillMaxWidth()
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .background(Ios5Colors.CellBg)
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            dragX = (dragX + dragAmount).coerceIn(-actionPx, 0f)
                            scope.launch { offset.snapTo(dragX) }
                        },
                        onDragEnd = {
                            val target = if (dragX <= -actionPx / 2f) -actionPx else 0f
                            dragX = target
                            scope.launch { offset.animateTo(target, tween(180)) }
                        },
                        onDragCancel = {
                            dragX = 0f
                            scope.launch { offset.animateTo(0f, tween(160)) }
                        },
                    )
                },
        ) {
            content()
        }
    }
}

@Composable
private fun ArchiveDirRow(
    dir: ArchiveSubDir,
    onClick: () -> Unit,
    onRandom: () -> Unit,
) {
    ScaledListText {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Folder, null, tint = Ios5Colors.IosBlue, modifier = Modifier.size(40.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                dir.name.ifBlank { dir.dirPath },
                color = Ios5Colors.TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Ios5RandomCollectionTrailing(count = dir.bookCount, onClick = onRandom)
        }
    }
}

@Composable
private fun ArchiveBookRow(
    b: ArchiveBookSummary,
    onOpen: () -> Unit,
    onOpenExport: (String) -> Unit = {},
    onMessage: (String) -> Unit = {},
) {
    val formatTag = b.format.uppercase()
    val subtitle = buildString {
        if (b.author.isNotBlank()) append(b.author)
        if (formatTag.isNotBlank()) {
            if (isNotEmpty()) append(" · ")
            append(formatTag)
        }
        if (b.readableChapters > 0) {
            if (isNotEmpty()) append(" · ")
            append("${b.readableChapters} 章")
        }
    }
    EbookRow(
        title = b.title,
        subtitle = subtitle,
        coverPath = b.coverUri,
        accentKey = b.bookPath,
        onClick = onOpen,
        trailing = { menuOpen ->
            EbookMoreButton(
                menuOpen,
                path = b.bookPath,
                onOpenExport = onOpenExport,
                onMessage = onMessage,
            )
        },
    )
}

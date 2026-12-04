package com.aurora.music.ui.ebook

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.ebook.archive.ArchiveBookSummary
import com.aurora.music.data.ebook.archive.ArchiveSubDir
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5GlossButton
import com.aurora.music.ui.ios5.Ios5Loading
import com.aurora.music.ui.ios5.Ios5NavBar
import com.aurora.music.ui.ios5.Ios5RandomCollectionTrailing
import com.aurora.music.ui.ios5.Ios5SearchBar
import com.aurora.music.ui.ios5.Ios5SectionTitle
import com.aurora.music.ui.ios5.ScaledListText
import com.aurora.music.ui.ios5.ios5Rows
import com.aurora.music.ui.tabs.EbookRow
import kotlinx.coroutines.delay

/**
 * 离线压缩电子书库浏览页（直接查询只读 `.podbooks.db` 分片，零临时文件）。
 */
@Composable
fun ArchiveLibraryScreen(
    groupId: String,
    dirPath: String = "",
    title: String = "",
    onBack: () -> Unit,
    onOpenDir: (dirPath: String, title: String) -> Unit,
    onOpenBook: (bookPath: String) -> Unit,
    onStartRandom: (groupId: String, dirPath: String) -> Unit,
) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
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

    val pageSize = 60

    LaunchedEffect(groupId, dirPath, groups.size) {
        loading = true
        val listing = container.ebookArchives.listDir(groupId, dirPath, limit = pageSize, offset = 0)
        dirs = listing.dirs
        books = listing.books
        offset = listing.books.size
        hasMore = listing.books.size >= pageSize
        loading = false
    }

    LaunchedEffect(groupId, query) {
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
                            ArchiveBookRow(b = b, onOpen = { onOpenBook(b.bookPath) })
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
                            ArchiveDirRow(
                                dir = d,
                                onClick = { onOpenDir(d.dirPath, d.name) },
                                onRandom = { onStartRandom(groupId, d.dirPath) },
                            )
                        }
                    }
                    if (books.isNotEmpty()) {
                        item { Ios5SectionTitle("电子书（${books.size}${if (hasMore) "+" else ""}）") }
                        ios5Rows(books, key = { "${it.shardId}:${it.bookId}" }) { _, b ->
                            ArchiveBookRow(b = b, onOpen = { onOpenBook(b.bookPath) })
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
    )
}

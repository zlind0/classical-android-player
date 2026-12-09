package com.aurora.music.ui.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.AlbumRow
import com.aurora.music.data.cast.RemoteAlbumGroup
import com.aurora.music.data.cast.RemoteDownloadKind
import com.aurora.music.data.cast.RemoteDownloadManager
import com.aurora.music.model.Song
import com.aurora.music.ui.components.Artwork
import com.aurora.music.ui.components.Ios5RemoteStatusIcon
import com.aurora.music.ui.components.LocalRemoteRelay
import com.aurora.music.ui.components.RemoteDownloadSwipeRow
import com.aurora.music.ui.ios5.Ios5ActionsHeader
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5MusicCell
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5Empty
import com.aurora.music.ui.ios5.Ios5Group
import com.aurora.music.ui.ios5.Ios5HeaderAction
import com.aurora.music.ui.ios5.Ios5NavBar
import com.aurora.music.ui.ios5.Ios5SectionTitle
import com.aurora.music.ui.ios5.Ios5SongRow
import com.aurora.music.ui.ios5.ScaledListText
import com.aurora.music.ui.ios5.ios5Rows
import com.aurora.music.ui.songtranslation.prefetchAlbumSongs
import com.aurora.music.ui.songtranslation.translatedText
import com.aurora.music.util.accentFor
import com.aurora.music.viewmodel.PlayerUiState

/**
 * 远程艺人/专辑详情：操作逻辑与本地详情一致——
 * 艺人 → 先专辑、再全部歌曲；点专辑 → 专曲目页（返回回到艺人）。
 */
@Composable
fun Ios5RemoteDetail(
    title: String,
    subtitle: String,
    deviceId: String,
    deviceName: String,
    songs: List<Song>,
    albums: List<RemoteAlbumGroup>,
    albumDetail: com.aurora.music.data.cast.RemoteLibraryManager.AlbumDetail? = null,
    artistSongCount: Int = 0,
    /** 远端当前是否在线；离线时缓存内容变灰不可点（已下载条目除外）。 */
    available: Boolean = true,
    player: PlayerUiState,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onOpenAlbum: (RemoteAlbumGroup) -> Unit = {},
    /** “所有歌曲”页：隐藏艺人头部卡片，只保留播放操作和曲目列表。 */
    isArtistSongs: Boolean = false,
    onOpenArtistSongs: () -> Unit = {},
    focusSongId: String? = null,
    onTrackFocused: () -> Unit = {},
) {
    val downloads = (LocalContext.current.applicationContext as AuroraApplication).container.remoteDownloads
    // 从专辑列表直接进来时 singleAlbum 就是当前专辑；从艺人页点专辑会导航到新的 album 路由。
    val album = albumDetail?.album
    val shownSongs = album?.songs ?: songs
    val shownTitle = album?.title ?: title
    val shownSubtitle = album?.artist?.ifBlank { subtitle } ?: subtitle
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    // 中继/局域网图标要订阅集合；直接调用 isRelayDevice() 不会触发重组。
    val relayDevices by container.remoteLibrary.relayDevices.collectAsStateWithLifecycle()
    val mergedRows = albumDetail?.rows.orEmpty()
    val songCount = if (album == null && !isArtistSongs) artistSongCount else shownSongs.size
    var expanded by com.aurora.music.ui.rememberEntryExpandedState("remote_merge")

    // 长列表/折叠组不依赖滚动：整张远程专辑一次入队。
    // 合并组只翻 major/minor，完整标题由控制器合成后落库。
    if (album != null || isArtistSongs) prefetchAlbumSongs(shownSongs, mergedRows)

    // 滚动位置按设备 + 实际对象区分，避免不同设备上的同名专辑/艺人互相串位置。
    val listStateKey = "remote_detail:$deviceId:" + when {
        album != null -> "album:${album.id}"
        isArtistSongs -> "artistSongs:${shownSongs.firstOrNull()?.artist.orEmpty()}"
        else -> "artist:$title"
    }
    Column(Modifier.fillMaxSize()) {
        Ios5NavBar(title = translatedText(shownTitle), onBack = onBack, onSearch = onSearch)
        if (songCount == 0) {
            Ios5Empty("这里没有歌曲")
        } else {
            val listState = com.aurora.music.ui.rememberPersistentLazyListState(listStateKey)
            val focusedChild = focusAlbumTrack(
                listState = listState,
                songId = focusSongId.takeIf { album != null },
                rows = mergedRows,
                firstTrackIndex = 2 + if (albums.isEmpty()) 0 else 1 + albums.size,
                groupKey = ::remoteCompositionKey,
                expandGroup = { expanded += it },
                onFocused = onTrackFocused,
            )
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                if (!isArtistSongs) item {
                    Spacer(Modifier.height(8.dp))
                    val headerArtist = if (album == null) {
                        container.remoteLibrary.libraries.value
                            .firstOrNull { it.deviceId == deviceId }
                            ?.artists?.firstOrNull { it.name == title }
                    } else {
                        null
                    }
                    val headerKind = when {
                        album != null -> RemoteDownloadKind.ALBUM
                        headerArtist != null -> RemoteDownloadKind.ARTIST
                        else -> null
                    }
                    val headerKey = album?.id ?: headerArtist?.name.orEmpty()
                    val headerRow: @Composable () -> Unit = {
                        val headerAvailable = com.aurora.music.ui.components.LocalRemoteAvailable.current
                        Row(
                            Modifier.fillMaxWidth()
                                .alpha(if (headerAvailable) 1f else 0.45f)
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Artwork(
                                (album?.artworkUrl ?: albums.firstOrNull()?.artworkUrl).orEmpty(),
                                accentFor(shownTitle),
                                Modifier.size(84.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Ios5RemoteStatusIcon()
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        translatedText(shownTitle.ifBlank { "远程资料库" }),
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 18.sp,
                                        color = Ios5Colors.TextPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (shownSubtitle.isNotBlank()) {
                                    Text(
                                        translatedText(shownSubtitle),
                                        fontSize = 13.sp,
                                        color = Ios5Colors.TextSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    "$songCount 首",
                                    fontSize = 13.sp,
                                    color = Ios5Colors.TextSecondary,
                                )
                            }
                        }
                    }
                    Ios5Group(Modifier.padding(horizontal = 12.dp)) {
                        if (headerKind != null) {
                            RemoteDownloadSwipeRow(
                                kind = headerKind,
                                deviceId = deviceId,
                                remoteKey = headerKey,
                                remoteOnline = available,
                                onDownload = {
                                    if (album != null) {
                                        downloads.downloadAlbum(deviceId, deviceName, album)
                                    } else {
                                        headerArtist?.let {
                                            downloads.downloadArtist(deviceId, deviceName, it)
                                        }
                                    }
                                },
                                content = headerRow,
                            )
                        } else {
                            CompositionLocalProvider(
                                LocalRemoteRelay provides (deviceId in relayDevices),
                            ) {
                                headerRow()
                            }
                        }
                        if (headerArtist != null && songCount > 0) {
                            Ios5CellDivider()
                            Ios5MusicCell(
                                title = "所有歌曲",
                                count = "$songCount",
                                onClick = onOpenArtistSongs,
                            )
                        }
                    }
                }
                if (!isArtistSongs && album == null && albums.isNotEmpty()) {
                    item { Ios5SectionTitle("专辑（${albums.size}）") }
                    ios5Rows(albums, key = { it.id }) { _, a ->
                        RemoteDownloadSwipeRow(
                            kind = RemoteDownloadKind.ALBUM,
                            deviceId = deviceId,
                            remoteKey = a.id,
                            remoteOnline = available || a.songs.any { it.streamUrl.startsWith("file:") },
                            onDownload = { downloads.downloadAlbum(deviceId, deviceName, a) },
                        ) {
                            Ios5MusicCell(
                                title = a.title,
                                count = "${a.songs.size}",
                                onClick = { onOpenAlbum(a) },
                                titleMaxLines = 2,
                                leading = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Ios5RemoteStatusIcon()
                                        Spacer(Modifier.width(8.dp))
                                        Artwork(a.artworkUrl, accentFor(a.id), Modifier.size(44.dp))
                                    }
                                },
                            )
                        }
                    }
                }
                // 艺人页只保留“所有歌曲”入口，曲目列表挪到独立的 artistSongs 页。
                if (album != null || isArtistSongs) {
                    item {
                        Ios5ActionsHeader(
                            title = "歌曲（${shownSongs.size}）",
                            actions = listOf(
                                Ios5HeaderAction(
                                    text = "播放全部",
                                    icon = Icons.Filled.PlayArrow,
                                    enabled = available,
                                    onClick = { onPlaySongs(shownSongs, 0) },
                                ),
                                Ios5HeaderAction(
                                    text = "随机播放",
                                    icon = Icons.Filled.Shuffle,
                                    enabled = available,
                                    onClick = { onPlaySongs(shownSongs.shuffled(), 0) },
                                ),
                            ),
                        )
                    }
                    if (album != null && album.mergeTitles && mergedRows.isNotEmpty()) {
                        remoteMergedAlbumRows(
                            rows = mergedRows,
                            player = player,
                            expanded = expanded,
                            focusedChild = focusedChild,
                            onTrackFocused = onTrackFocused,
                            onToggle = { key ->
                                expanded = if (key in expanded) expanded - key else expanded + key
                            },
                            onPlayAt = { index -> onPlaySongs(album.songs, index) },
                            deviceId = deviceId,
                            deviceName = deviceName,
                            downloads = downloads,
                            available = available,
                            album = album,
                        )
                    } else {
                        ios5Rows(shownSongs, key = { it.id }) { i, s ->
                            RemoteDownloadSwipeRow(
                                kind = RemoteDownloadKind.TRACK,
                                deviceId = deviceId,
                                remoteKey = s.id,
                                remoteOnline = available || s.streamUrl.startsWith("file:"),
                                onDownload = { downloads.downloadSong(deviceId, deviceName, s) },
                            ) {
                                Ios5SongRow(
                                    s,
                                    s.id == player.current.id,
                                    player.isPlaying,
                                    remote = true,
                                    openProgress = s.bufferProgress(player),
                                ) {
                                    onPlaySongs(shownSongs, i)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 点击后到播放器真正可播之间的缓冲反馈；当前曲目越接近可播，云越深。 */
private fun Song.bufferProgress(player: PlayerUiState): Float? =
    if (id == player.current.id) {
        if (player.isBuffering) 0.9f else 1f
    } else {
        null
    }

/** 远程专辑的合并行：与本地专辑详情的“大标题可展开 + 小标题连播”一致。 */
private fun remoteCompositionKey(row: AlbumRow.Group): String =
    "rg:${row.items.first().index}:${row.major}"

private fun LazyListScope.remoteMergedAlbumRows(
    rows: List<AlbumRow>,
    player: PlayerUiState,
    expanded: Set<String>,
    focusedChild: String?,
    onTrackFocused: () -> Unit,
    onToggle: (String) -> Unit,
    onPlayAt: (Int) -> Unit,
    deviceId: String,
    deviceName: String,
    downloads: RemoteDownloadManager,
    available: Boolean,
    album: RemoteAlbumGroup,
) {
    var i = 0
    while (i < rows.size) {
        when (val row = rows[i]) {
            is AlbumRow.Group -> {
                val key = remoteCompositionKey(row)
                val open = key in expanded
                val hasCurrent = row.items.any { it.song.id == player.current.id }
                val rowPlayable = available || row.items.any { it.song.streamUrl.startsWith("file:") }
                val groupKey = "merged:${album.id}:${row.major}"
                val groupSongs = row.items.map { it.song }
                item(key = key) {
                    Ios5Group(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                        RemoteDownloadSwipeRow(
                            kind = RemoteDownloadKind.TRACK_GROUP,
                            deviceId = deviceId,
                            remoteKey = groupKey,
                            remoteOnline = rowPlayable,
                            onDownload = {
                                downloads.downloadTrackGroup(
                                    deviceId, deviceName, groupKey, row.major, album, groupSongs,
                                )
                            },
                        ) {
                            ScaledListText {
                                Row(
                                    Modifier.fillMaxWidth()
                                        .alpha(if (rowPlayable) 1f else 0.45f)
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Ios5RemoteStatusIcon()
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        translatedText(row.major),
                                        color = if (hasCurrent) Ios5Colors.IosBlue else Ios5Colors.TextPrimary,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                            .clickable(enabled = rowPlayable) { onPlayAt(row.items.first().index) },
                                    )
                                    Icon(
                                        if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                        if (open) "收起" else "展开",
                                        tint = Ios5Colors.TextSecondary,
                                        modifier = Modifier.size(40.dp)
                                            .clip(RoundedCornerShape(20.dp))
                                            .clickable { onToggle(key) }
                                            .padding(8.dp),
                                    )
                                }
                            }
                        }
                        if (open) {
                            Ios5CellDivider()
                            row.items.forEachIndexed { vi, sub ->
                                if (vi > 0) Ios5CellDivider()
                                val subSong = sub.song.copy(title = sub.minor.ifBlank { sub.song.title })
                                RemoteDownloadSwipeRow(
                                    kind = RemoteDownloadKind.TRACK,
                                    deviceId = deviceId,
                                    remoteKey = sub.song.id,
                                    remoteOnline = available || sub.song.streamUrl.startsWith("file:"),
                                    onDownload = { downloads.downloadSong(deviceId, deviceName, sub.song) },
                                ) {
                                    Ios5SongRow(
                                        subSong,
                                        sub.song.id == player.current.id,
                                        player.isPlaying,
                                        showArtwork = false,
                                        showSubtitle = false,
                                        remote = true,
                                        openProgress = sub.song.bufferProgress(player),
                                        modifier = albumTrackFocusModifier(
                                            focusedChild, sub.song.id, onTrackFocused,
                                        ),
                                    ) { onPlayAt(sub.index) }
                                }
                            }
                        }
                    }
                }
                i++
            }

            is AlbumRow.Single -> {
                var end = i
                while (end < rows.size && rows[end] is AlbumRow.Single) end++
                val run = rows.subList(i, end).map { it as AlbumRow.Single }
                ios5Rows(run, key = { "s:${it.song.id}" }) { _, single ->
                    RemoteDownloadSwipeRow(
                        kind = RemoteDownloadKind.TRACK,
                        deviceId = deviceId,
                        remoteKey = single.song.id,
                        remoteOnline = available || single.song.streamUrl.startsWith("file:"),
                        onDownload = { downloads.downloadSong(deviceId, deviceName, single.song) },
                    ) {
                        Ios5SongRow(
                            single.song,
                            single.song.id == player.current.id,
                            player.isPlaying,
                            showArtwork = false,
                            showSubtitle = false,
                            remote = true,
                            openProgress = single.song.bufferProgress(player),
                        ) { onPlayAt(single.index) }
                    }
                }
                i = end
            }
        }
    }
}

/** 空状态占位，避免远程路由冷启动恢复时闪黑。 */
@Composable
fun Ios5RemoteDetailEmpty(onBack: () -> Unit) {
    // 背景只铺内容区：导航栏的金属底由外层静态绘制
    Column(Modifier.fillMaxSize()) {
        Ios5NavBar(title = "远程资料库", onBack = onBack)
        Box(Modifier.fillMaxSize().background(Ios5Colors.CellBg)) {
            Ios5Empty("这台设备的资料库暂时不可用")
        }
    }
}

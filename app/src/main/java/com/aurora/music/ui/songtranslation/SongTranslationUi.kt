package com.aurora.music.ui.songtranslation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.data.AlbumRow
import com.aurora.music.data.ComposedTitle
import com.aurora.music.data.composedTitlesOf
import com.aurora.music.data.llm.SongTranslationController
import com.aurora.music.model.Song

/** 由 Ios5App 在顶层提供；设置页等没有翻译上下文的页面保持 null。 */
val LocalSongTranslation = compositionLocalOf<SongTranslationController?> { null }

/**
 * 当前组合是否允许显示曲名译文。
 *
 * 曲库、浏览、搜索等普通页面默认 true；正在播放相关的界面（整页播放器、
 * Mini 条、横屏顶栏、队列、后台浮窗）用 [NowPlayingTranslationScope] 包一层，
 * 跟随「在曲库显示译文」总开关。
 */
val LocalNowPlayingTranslationAllowed = compositionLocalOf { true }

/**
 * 当前组合是否只能读缓存、不能把文本送去翻译。
 *
 * 正在播放界面用它：投屏接收到的外部曲名可能在缓存里已有译文，这时照常显示；
 * 没命中时保持原文，绝不触发新的 AI 请求。
 */
val LocalSongTranslationCacheOnly = compositionLocalOf { false }

/**
 * 正在播放界面的翻译作用域：总开关打开时允许显示译文，但只读缓存，
 * 同时补上曲名翻译控制器。
 *
 * 后台浮窗不在 Ios5App 的组合树里，所以这里也提供 [LocalSongTranslation]；
 * 在 Activity 里重复提供同一控制器没有副作用。
 */
@Composable
fun NowPlayingTranslationScope(content: @Composable () -> Unit) {
    val app = LocalContext.current.applicationContext as? AuroraApplication
    val container = app?.container
    if (container == null) {
        CompositionLocalProvider(
            LocalNowPlayingTranslationAllowed provides true,
            LocalSongTranslationCacheOnly provides true,
            content = content,
        )
        return
    }
    // 浮窗的 ComposeView 生命周期由自定义 owner 接管，这里不依赖
    // collectAsStateWithLifecycle，避免窗口刚挂上时找不到 LifecycleOwner。
    val allowed by container.songTranslation.enabled.collectAsState(initial = false)
    CompositionLocalProvider(
        LocalSongTranslation provides container.songTranslation,
        LocalNowPlayingTranslationAllowed provides allowed,
        LocalSongTranslationCacheOnly provides true,
        content = content,
    )
}

/**
 * 懒翻译：组合到这段文字时才入队；未命中时先返回原文，译文到达后自动重组。
 *
 * 组合式标题只有已经被 lib-titlemerge 拆成 major/minor 的地方才分别调用本函数；
 * 普通 `Song.title` 不再按冒号猜测拆分。
 */
@Composable
fun translatedText(text: String): String {
    if (!LocalNowPlayingTranslationAllowed.current) return text
    val controller = LocalSongTranslation.current ?: return text
    val enabled by controller.enabled.collectAsStateWithLifecycle()
    val translations by controller.translations.collectAsStateWithLifecycle()
    val targetLanguage by controller.targetLanguage.collectAsStateWithLifecycle()
    val cacheReady by controller.cacheReady.collectAsStateWithLifecycle()
    val key = text.trim()
    if (!enabled || !cacheReady || key.isEmpty() || key.none { it.isLetter() }) return text
    if (!LocalSongTranslationCacheOnly.current) {
        LaunchedEffect(key, targetLanguage, cacheReady) { controller.enqueue(listOf(key)) }
    }
    return translations[key] ?: text
}

/**
 * 整页预取：长列表不依赖滚动，数据一到位就把所有将要展示的文本入队。
 *
 * 折叠组里的小标题、还没滚到的行都不会进入组合，所以不能只靠 [translatedText]。
 * 过滤规则与 [translatedText] 保持一致；控制器自己会去重、分批。
 */
@Composable
fun prefetchTranslations(texts: Collection<String>) {
    if (!LocalNowPlayingTranslationAllowed.current) return
    // 正在播放界面只读缓存：预取在这里意味着整屏入队，不能做。
    if (LocalSongTranslationCacheOnly.current) return
    val controller = LocalSongTranslation.current ?: return
    val enabled by controller.enabled.collectAsStateWithLifecycle()
    val cacheReady by controller.cacheReady.collectAsStateWithLifecycle()
    val targetLanguage by controller.targetLanguage.collectAsStateWithLifecycle()
    if (!enabled || !cacheReady) return
    val keys = remember(texts, targetLanguage) {
        texts.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= 300 && it.any { c -> c.isLetter() } }
            .distinct()
            .toList()
    }
    LaunchedEffect(keys, targetLanguage, cacheReady) {
        if (keys.isNotEmpty()) controller.enqueue(keys)
    }
}

/** 整组歌曲：标题、艺人、专辑一次入队（不依赖行是否可见）。 */
@Composable
fun prefetchSongs(songs: Collection<Song>) {
    prefetchTranslations(
        remember(songs) { songs.flatMap { listOf(it.title, it.artist, it.album) } },
    )
}

/**
 * 专辑详情整页预取：合并组只翻 major / minor，并把两者登记成“完整标题的译文来源”，
 * 完整标题本身不再单独发请求。非合并行（单曲、未开合并的专辑）照旧翻完整标题。
 */
@Composable
fun prefetchAlbumSongs(songs: Collection<Song>, rows: List<AlbumRow>) {
    val texts = remember(songs, rows) {
        val out = LinkedHashSet<String>()
        songs.forEach { out += listOf(it.artist, it.album) }
        if (rows.isEmpty()) {
            // 艺人全部歌曲等没有合并表的场景：照旧翻完整标题。
            songs.forEach { out += it.title }
        }
        rows.forEach { row ->
            when (row) {
                is AlbumRow.Single -> out += row.song.title
                is AlbumRow.Group -> row.items.forEach { item ->
                    out += row.major
                    // 极端情况下 minor 为空（引擎理论上不会），退回整标题，别漏翻。
                    if (item.minor.isBlank()) out += item.song.title else out += item.minor
                }
            }
        }
        out.toList()
    }
    prefetchTranslations(texts)
    registerComposedTitles(remember(rows) { composedTitlesOf(rows) })
}

/**
 * 登记合并组：完整标题 → (major, minor)。控制器在两个部分都翻好后合成完整标题译文并落库。
 * 队列、阅读器音乐面板等已经有合并行的地方直接调用即可。
 */
@Composable
fun registerComposedTitles(titles: Collection<ComposedTitle>) {
    if (!LocalNowPlayingTranslationAllowed.current) return
    if (LocalSongTranslationCacheOnly.current) return
    val controller = LocalSongTranslation.current ?: return
    val enabled by controller.enabled.collectAsStateWithLifecycle()
    val cacheReady by controller.cacheReady.collectAsStateWithLifecycle()
    val targetLanguage by controller.targetLanguage.collectAsStateWithLifecycle()
    if (!enabled || !cacheReady) return
    val composed = remember(titles, targetLanguage) { titles.toList() }
    LaunchedEffect(composed, targetLanguage, cacheReady) {
        composed.forEach { controller.enqueueComposedTitle(it.full, it.major, it.minor) }
    }
}

/** 歌曲行统一入口：标题、艺人、专辑各自作为独立元素。 */
@Composable
fun translatedSong(song: Song): Song {
    val title = translatedText(song.title)
    val artist = translatedText(song.artist)
    val album = translatedText(song.album)
    if (title == song.title && artist == song.artist && album == song.album) {
        return song
    }
    return song.copy(title = title, artist = artist, album = album)
}

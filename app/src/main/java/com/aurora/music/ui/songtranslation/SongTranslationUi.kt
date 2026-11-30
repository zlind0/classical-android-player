package com.aurora.music.ui.songtranslation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.data.llm.SongTranslationController
import com.aurora.music.model.Song

/** 由 Ios5App 在顶层提供；设置页等没有翻译上下文的页面保持 null。 */
val LocalSongTranslation = compositionLocalOf<SongTranslationController?> { null }

/**
 * 懒翻译：组合到这段文字时才入队；未命中时先返回原文，译文到达后自动重组。
 *
 * 组合式标题只有已经被 lib-titlemerge 拆成 major/minor 的地方才分别调用本函数；
 * 普通 `Song.title` 不再按冒号猜测拆分。
 */
@Composable
fun translatedText(text: String): String {
    val controller = LocalSongTranslation.current ?: return text
    val enabled by controller.enabled.collectAsStateWithLifecycle()
    val translations by controller.translations.collectAsStateWithLifecycle()
    val targetLanguage by controller.targetLanguage.collectAsStateWithLifecycle()
    val cacheReady by controller.cacheReady.collectAsStateWithLifecycle()
    val key = text.trim()
    if (!enabled || !cacheReady || key.isEmpty() || key.none { it.isLetter() }) return text
    LaunchedEffect(key, targetLanguage, cacheReady) { controller.enqueue(listOf(key)) }
    return translations[key] ?: text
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

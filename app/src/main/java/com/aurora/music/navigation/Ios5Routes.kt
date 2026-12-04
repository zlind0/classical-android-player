package com.aurora.music.navigation

import android.net.Uri

/**
 * iOS5 rewrite navigation map. Five iOS-style tabs; browsing pages hang off
 * MORE; search is not a tab (opened from the magnifier on browse pages);
 * the player is an overlay, not a route.
 */
object Ios5Routes {
    // ---- five tabs ----
    const val HOME = "ios5_home"
    /** 歌单不再占 Tab 位（收进“更多”），路由保留给“更多”里的入口和分享链接。 */
    const val PLAYLISTS = "ios5_playlists"
    /** 短视频 Tab：桌面端共享的视频目录。 */
    const val VIDEOS = "ios5_videos"
    const val ARTISTS = "ios5_artists"
    const val EBOOKS = "ios5_ebooks"
    const val AUDIOBOOKS = "ios5_audiobooks"
    const val MORE = "ios5_more"
    const val SETTINGS = "ios5_settings"

    // ---- MORE browse pages ----
    const val MORE_SONGS = "ios5_more_songs"
    const val MORE_ALBUMS = "ios5_more_albums"
    const val MORE_GENRES = "ios5_more_genres"
    const val MORE_COMPOSERS = "ios5_more_composers"
    const val MORE_FOLDERS = "ios5_more_folders"

    /** 视频文件浏览器（每进一层目录压一个新路由，返回键自然回上一层）。 */
    const val VIDEO_BROWSE = "ios5_video_browse?device={device}&root={root}&dir={dir}&title={title}"
    fun videoBrowse(device: String, root: String, dir: String = "", title: String = "") =
        "ios5_video_browse?device=${Uri.encode(device)}&root=${Uri.encode(root)}" +
            "&dir=${Uri.encode(dir)}&title=${Uri.encode(title)}"

    /** 局域网艺人/专辑的曲目页（内容来自 RemoteLibraryManager，不经过本地 repository）。 */
    const val REMOTE_GROUP =
        "ios5_remote_group?device={device}&kind={kind}&key={key}&title={title}&subtitle={subtitle}"
    fun remoteGroup(
        device: String,
        kind: String,
        key: String,
        title: String = "",
        subtitle: String = "",
    ) = "ios5_remote_group?device=${Uri.encode(device)}&kind=${Uri.encode(kind)}&key=${Uri.encode(key)}" +
        "&title=${Uri.encode(title)}&subtitle=${Uri.encode(subtitle)}"
    const val FOLDER = "ios5_folder?fid={fid}&title={title}"
    fun folder(fid: String = "", title: String = "") =
        "ios5_folder?fid=${Uri.encode(fid)}&title=${Uri.encode(title)}"

    // ---- unified detail (album / artist / playlist / smart / liked / genre / composer) ----
    const val DETAIL = "ios5_detail/{kind}/{id}/{title}"
    fun detail(kind: String, id: String, title: String = "") =
        "ios5_detail/${Uri.encode(kind)}/${Uri.encode(id)}/${Uri.encode(title)}"

    // ---- 电子书 ----
    const val EBOOK_LIB = "ios5_ebook_lib?shelf={shelf}&rootId={rootId}&rpath={rpath}&dir={dir}&title={title}"
    fun ebookLib(
        shelf: Boolean = false,
        rootId: Long = 0L,
        rootPath: String = "",
        dir: String = "",
        title: String = "",
    ) = "ios5_ebook_lib?shelf=$shelf&rootId=$rootId&rpath=${Uri.encode(rootPath)}&dir=${Uri.encode(dir)}&title=${Uri.encode(title)}"
    const val EBOOK_SEARCH = "ios5_ebook_search"
    const val REMOTE_EBOOK_LIB =
        "ios5_remote_ebook_lib?device={device}&root={root}&dir={dir}&title={title}"
    fun remoteEbookLib(device: String, root: String, dir: String = "", title: String = "") =
        "ios5_remote_ebook_lib?device=${Uri.encode(device)}&root=${Uri.encode(root)}&dir=${Uri.encode(dir)}&title=${Uri.encode(title)}"
    const val ARCHIVE_EBOOK_LIB =
        "ios5_archive_ebook_lib?group={group}&dir={dir}&title={title}"
    fun archiveEbookLib(group: String, dir: String = "", title: String = "") =
        "ios5_archive_ebook_lib?group=${Uri.encode(group)}&dir=${Uri.encode(dir)}&title=${Uri.encode(title)}"
    const val EBOOK_READER = "ebook_reader?epath={epath}"
    fun ebookReader(path: String) = "ebook_reader?epath=${Uri.encode(path)}"
    const val EBOOK_EXPORT = "ebook_export?epath={epath}"
    fun ebookExport(path: String) = "ebook_export?epath=${Uri.encode(path)}"

    // ---- search (scope = songs|albums|genres|composers|all) ----
    const val SEARCH = "ios5_search?scope={scope}"
    fun search(scope: String = "all") = "ios5_search?scope=${Uri.encode(scope)}"

    // ---- settings sub-pages (reuse existing screen files, string values kept stable) ----
    const val SETTINGS_APPEARANCE = "settings_appearance"
    const val SETTINGS_PLAYBACK = "settings_playback"
    const val SETTINGS_EQ = "settings_eq"
    const val SETTINGS_STORAGE = "settings_storage"
    const val SETTINGS_GESTURES = "settings_gestures"
    const val SETTINGS_INTEGRATIONS = "settings_integrations"
    const val SETTINGS_AIRPLAY_DIAGNOSTICS = "settings_airplay_diagnostics"
    const val SETTINGS_RELAY = "settings_relay"
    const val SETTINGS_ABOUT = "settings_about"
    const val SETTINGS_VISUALIZER = "settings_visualizer"
    const val SETTINGS_SONIC = "settings_sonic"
    const val SETTINGS_PERMISSIONS = "settings_permissions"
    const val SETTINGS_BACKUP = "settings_backup"
    const val SETTINGS_SOURCES = "settings_sources"
    const val SETTINGS_EBOOK_SOURCES = "settings_ebook_sources"
    const val SETTINGS_EBOOK = "settings_ebook"
    const val SETTINGS_AUDIOBOOK_SOURCES = "settings_audiobook_sources"
    const val SETTINGS_AUDIOBOOK = "settings_audiobook"
    const val SETTINGS_AUDIOBOOK_SUBTITLES = "settings_audiobook_subtitles"
    const val SETTINGS_MULTIMODAL = "settings_multimodal"
    const val SETTINGS_INTRO = "settings_intro"
    const val SETTINGS_INTRO_MODEL = "settings_intro_model"
    const val SETTINGS_INTRO_PROMPT = "settings_intro_prompt"
    const val SETTINGS_INTRO_VOICE = "settings_intro_voice"
    const val SETTINGS_INTRO_LOG = "settings_intro_log"
    const val SETTINGS_INTRO_CACHE = "settings_intro_cache"

    // ---- AI 智能 ----
    const val SETTINGS_AI = "settings_ai"
    const val SETTINGS_AI_LOCAL = "settings_ai_local"
    const val SETTINGS_AI_ONLINE = "settings_ai_online"
    const val SETTINGS_AI_ONLINE_EDIT = "settings_ai_online_edit"
    fun aiOnlineEdit(id: String) = "$SETTINGS_AI_ONLINE_EDIT?configId=${Uri.encode(id)}"
    const val SETTINGS_AI_ASR = "settings_ai_asr"
    const val SETTINGS_AI_TASK = "settings_ai_task"
    const val SETTINGS_AI_TRANSLATION_LOG = "settings_ai_translation_log"
    const val SETTINGS_AI_SONG_TRANSLATION_ENTRIES = "settings_ai_song_translation_entries"
    const val SETTINGS_AI_SONG_TRANSLATION_LOG = "settings_ai_song_translation_log"
    fun aiTask(taskId: String) = "$SETTINGS_AI_TASK?task=${Uri.encode(taskId)}"

    // ---- library tools (folded into Settings, were drawer/top-level entries) ----
    const val HISTORY = "history"
    const val STATS = "stats"
    const val DUPLICATES = "duplicates"
    const val SMART_EDIT = "smart_edit?id={id}"
    fun smartEdit(id: String = "") = "smart_edit?id=${Uri.encode(id)}"
    const val TAG_EDIT = "tag_edit/{songId}"
    fun tagEdit(songId: String) = "tag_edit/${Uri.encode(songId)}"
}

data class Ios5Tab(
    val route: String,
    val label: String,
)

val ios5Tabs = listOf(
    Ios5Tab(Ios5Routes.HOME, "首页"),
    Ios5Tab(Ios5Routes.VIDEOS, "视频"),
    Ios5Tab(Ios5Routes.ARTISTS, "艺人"),
    Ios5Tab(Ios5Routes.EBOOKS, "电子书"),
    Ios5Tab(Ios5Routes.AUDIOBOOKS, "有声书"),
    Ios5Tab(Ios5Routes.MORE, "更多"),
    Ios5Tab(Ios5Routes.SETTINGS, "设置"),
)

val ios5TabRoutes: Set<String> = ios5Tabs.map { it.route }.toSet()

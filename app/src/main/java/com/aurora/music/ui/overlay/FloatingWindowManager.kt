package com.aurora.music.ui.overlay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.aurora.music.AuroraApplication
import com.aurora.music.MainActivity
import com.aurora.music.data.FloatingPrefs
import com.aurora.music.data.MusicRepository
import com.aurora.music.data.SettingsStore
import com.aurora.music.model.Song
import com.aurora.music.playback.PlaybackService
import com.aurora.music.ui.songtranslation.NowPlayingTranslationScope
import com.aurora.music.viewmodel.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 后台方形悬浮窗管理：切后台弹、无曲目/无权限/本次已关闭则不弹，回前台藏。
 *
 * 状态直连 PlaybackService（独立 MediaController，Activity 销毁也不受影响）；
 * 大小/位置只在放手回调里写 DataStore，手势过程中只调 WindowManager。
 */
class FloatingWindowManager(
    private val app: Context,
    private val settings: SettingsStore,
    private val repository: MusicRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val container by lazy { (app as AuroraApplication).container }
    private val wm: WindowManager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density: Float get() = app.resources.displayMetrics.density

    private val _ui = MutableStateFlow(FloatingUiState())
    private val _sizeDp = MutableStateFlow(FloatingPrefs().sizeDp)
    private val _pinch = MutableStateFlow(true)

    @Volatile private var inBackground = false
    @Volatile private var dismissed = false
    private var view: ComposeView? = null
    private var owner: OverlayLifecycleOwner? = null
    private var params: WindowManager.LayoutParams? = null
    private var controller: MediaController? = null
    private var lastPrefs = FloatingPrefs()
    private var liveSizePx = 0
    private var lastSongId = ""
    /** 上一次看到的投屏接收态：只在 有↔无 变化时重试挂窗，避免轮询每 700ms 触发。 */
    private var lastReceiveActive = false

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            syncState()
        }

        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            syncState()
        }
    }

    init {
        scope.launch {
            // 双播/停书粘滞时音乐状态不走会话 player，跟随服务快照刷新（标题/播放态/随机循环）。
            container.musicState.collect { if (view != null) syncState() }
        }
        scope.launch {
            // 统一控制层：书在播时悬浮窗中间显示当前朗读句。
            container.unifiedState.collect { us ->
                _ui.update {
                    it.copy(
                        bookActive = us.book.playing && container.receiveNowPlaying.snapshot() == null,
                        bookSentence = us.bookSentence,
                        bookCover = us.bookCover,
                    )
                }
                if (view != null) syncState()
            }
        }
        scope.launch {
            // 投屏接收同样是「正在播放」：开始/结束/切歌/暂停都刷新悬浮窗。
            container.castReceiver.state.collect { onReceiveChanged() }
        }
        scope.launch {
            container.castHub.state.collect { onReceiveChanged() }
        }
        scope.launch {
            container.songIntro.state.collect { s ->
                _ui.update { it.copy(introState = s) }
            }
        }
        scope.launch {
            // 后台点问号时 App 内 snackbar 看不见，改用 Toast 反馈失败原因。
            container.songIntro.events.collect { msg ->
                if (inBackground) {
                    runCatching {
                        android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        scope.launch {
            settings.floatingPrefs.collect { prefs ->
                val prev = lastPrefs
                lastPrefs = prefs
                _pinch.value = prefs.pinchZoom
                _sizeDp.value = prefs.sizeDp
                if (view != null) {
                    // 设置页改了大小 → 实时跟随（只调窗口，不回写）
                    if (prefs.sizeDp != prev.sizeDp) applySize(dpToPx(prefs.sizeDp))
                    if (!prefs.enabled) hide()
                } else if (prefs.enabled && inBackground) {
                    maybeShow()
                }
            }
        }
    }

    fun onAppBackgrounded() {
        android.util.Log.d("FloatingWindow", "onAppBackgrounded")
        inBackground = true
        maybeShow()
    }

    fun onAppForegrounded() {
        android.util.Log.d("FloatingWindow", "onAppForegrounded")
        inBackground = false
        dismissed = false
        hide()
    }

    /** 左上叉：仅本次后台隐藏，不动设置开关（回前台后 dismissed 重置）。 */
    private fun close() {
        dismissed = true
        hide()
    }

    private fun maybeShow() {
        android.util.Log.d(
            "FloatingWindow",
            "maybeShow: bg=$inBackground visible=${view != null} dismissed=$dismissed",
        )
        if (!inBackground || view != null || dismissed) return
        scope.launch {
            val prefs = settings.floatingPrefs.first()
            lastPrefs = prefs
            android.util.Log.d(
                "FloatingWindow",
                "maybeShow: prefs enabled=${prefs.enabled} size=${prefs.sizeDp} overlay=${canDrawOverlays(app)}",
            )
            if (!inBackground || view != null || dismissed) return@launch
            if (!prefs.enabled || !canDrawOverlays(app)) return@launch
            // 投屏接收（Pod/AirPlay 音频）本身就是「正在播放」，不需要本机会话控制器。
            val receiving = container.receiveNowPlaying.snapshot() != null
            val c = if (receiving) controller else ensureController()
            android.util.Log.d(
                "FloatingWindow",
                "maybeShow: receiving=$receiving controller=${c != null} items=${c?.mediaItemCount} cur=${c?.currentMediaItem?.mediaId}",
            )
            if (!inBackground || view != null || dismissed) return@launch
            if (!receiving && c == null) return@launch
            // 以站内音乐 player 为准：停书粘滞时会话时间线是书，别把电子书当成正在播的歌。
            // 音乐已卸载但书在播时仍显示（背景用书封面）。
            val us = container.unifiedState.value
            if (!receiving && container.musicState.value.mediaId.isBlank() && !us.book.playing) return@launch
            show(prefs)
        }
    }

    private suspend fun ensureController(): MediaController? = withContext(Dispatchers.Main.immediate) {
        controller?.let { return@withContext it }
        try {
            withTimeout(4000) {
                suspendCancellableCoroutine { cont ->
                    val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
                    val future = MediaController.Builder(app, token).buildAsync()
                    future.addListener({
                        try {
                            val c = future.get()
                            c.addListener(listener)
                            controller = c
                            syncState()
                            if (cont.isActive) cont.resume(c)
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resumeWithException(e)
                        }
                    }, ContextCompat.getMainExecutor(app))
                    cont.invokeOnCancellation { runCatching { future.cancel(true) } }
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun onReceiveChanged() {
        val active = container.receiveNowPlaying.snapshot() != null
        val changed = active != lastReceiveActive
        lastReceiveActive = active
        if (view != null) syncState()
        else if (inBackground && changed) maybeShow()
    }

    private fun syncState() {
        // 投屏接收优先：Pod/AirPlay 音频是当前的「正在播放」，封面/信息/走带键都跟它走。
        val receive = container.receiveNowPlaying.snapshot()
        if (receive != null) {
            val repeat = when (receive.repeat.uppercase()) {
                "ONE" -> RepeatMode.ONE
                "ALL" -> RepeatMode.ALL
                else -> RepeatMode.OFF
            }
            _ui.update {
                it.copy(
                    title = receive.title.ifBlank { receive.source.label },
                    artist = receive.artist.ifBlank { receive.senderName },
                    artUri = receive.artUri,
                    isPlaying = receive.isPlaying,
                    shuffle = receive.shuffle,
                    repeat = repeat,
                    liked = receive.liked,
                    hasTrack = true,
                    bookActive = false,
                    bookSentence = "",
                )
            }
            // 远程曲目不在本地库；切歌时中断正在进行的介绍，避免背景播报和远端新曲错位。
            if (receive.id != lastSongId) {
                lastSongId = receive.id
                container.songIntro.onSongChanged(receive.id)
            }
            return
        }
        val c = controller
        if (c == null) {
            // 投屏结束后控制器还没建（接收路径不依赖它）：先关窗，再按本机
            // 音乐/听书是否仍在播放决定是否重新挂窗。
            if (view != null) hide()
            if (inBackground) maybeShow()
            return
        }
        // 双播/停书粘滞时会话 player 是 UnifiedPlayer（书），音乐信息以服务快照为准。
        val ms = container.musicState.value
        val us = container.unifiedState.value
        val fromMusic = ms.mediaId.isNotBlank()
        val item = c.currentMediaItem
        // 后台时队列被清空且书也没在播 → 关窗
        if (!fromMusic && item == null && !us.book.playing && view != null) {
            hide()
            return
        }
        val md = item?.mediaMetadata
        // 音乐卸载后仍保留最后一首的元数据（UnifiedState），悬浮窗继续显示专辑封面。
        val useMusicMeta = fromMusic || us.musicTitle.isNotBlank()
        val repeat = when (
            if (fromMusic) ms.repeatMode
            else if (useMusicMeta) Player.REPEAT_MODE_OFF
            else c.repeatMode
        ) {
            Player.REPEAT_MODE_ONE -> RepeatMode.ONE
            Player.REPEAT_MODE_ALL -> RepeatMode.ALL
            else -> RepeatMode.OFF
        }
        val id = if (fromMusic) ms.mediaId else item?.mediaId.orEmpty()
        _ui.update {
            it.copy(
                title = if (useMusicMeta) (if (fromMusic) ms.title else us.musicTitle)
                else md?.title?.toString().orEmpty(),
                artist = if (useMusicMeta) (if (fromMusic) ms.artist else us.musicArtist)
                else md?.artist?.toString().orEmpty(),
                artUri = if (useMusicMeta) (if (fromMusic) ms.artUri else us.musicArtUri)
                else us.bookCover.ifBlank { md?.artworkUri?.toString().orEmpty() },
                isPlaying = if (fromMusic) ms.playing else us.music.playing,
                shuffle = if (fromMusic) ms.shuffle else false,
                repeat = repeat,
                hasTrack = fromMusic || item != null || us.book.playing,
                bookActive = us.book.playing,
                bookSentence = us.bookSentence,
                bookCover = us.bookCover,
            )
        }
        if (id != lastSongId) {
            lastSongId = id
        }
    }

    private fun show(prefs: FloatingPrefs) {
        if (view != null) return
        // 挂窗之前先把当前来源（本机音乐/听书或投屏接收）刷进 UI 状态，避免首帧是上一首。
        syncState()
        _ui.update { it.copy(introState = container.songIntro.state.value) }
        val sizePx = clampPx(dpToPx(prefs.sizeDp))
        liveSizePx = sizePx
        _sizeDp.value = sizePx / density
        _pinch.value = prefs.pinchZoom
        val (sw, sh) = screenSize()
        var x = prefs.posX
        var y = prefs.posY
        if (x == FloatingPrefs.UNPLACED || y == FloatingPrefs.UNPLACED) {
            x = (sw - sizePx - (16 * density).toInt()).coerceAtLeast(0)
            y = (sh / 2 - sizePx / 2).coerceAtLeast(0)
        }
        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE,
            // 窗外触摸穿透 + 不抢按键焦点（返回键等留给底层应用），窗内按钮触摸不受影响
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x.coerceIn(0, (sw - sizePx).coerceAtLeast(0))
            this.y = y.coerceIn(0, (sh - sizePx).coerceAtLeast(0))
        }
        params = lp
        val o = OverlayLifecycleOwner()
        val v = ComposeView(app).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val st by _ui.collectAsState()
                val sz by _sizeDp.collectAsState()
                val pinch by _pinch.collectAsState()
                NowPlayingTranslationScope {
                    FloatingWindowContent(
                        state = st,
                        sizeDp = sz.dp,
                        pinchEnabled = pinch,
                        onClose = { close() },
                        onReturnToApp = { returnToApp() },
                        onDrag = { dx, dy -> moveBy(dx, dy) },
                        onDragEnd = { persistPosition() },
                        onZoom = { factor -> zoomBy(factor) },
                        onZoomEnd = { persistSize() },
                        onTogglePlay = { togglePlay() },
                        onNext = { next() },
                        onPrevious = { prev() },
                        onIntroClick = { toggleIntro() },
                    )
                }
            }
        }
        // 先挂 owner 再 create/add：自检失败直接放弃，避免 attach 后异步崩
        if (!ViewTreeLifecycle.set(v, o)) {
            runCatching { o.destroy() }
            params = null
            return
        }
        o.create()
        val added = runCatching { wm.addView(v, lp) }.isSuccess
        if (!added) {
            runCatching { o.destroy() }
            params = null
            return
        }
        o.resume()
        view = v
        owner = o
    }

    private fun hide() {
        val v = view ?: return
        view = null
        params = null
        runCatching { wm.removeView(v) }
        runCatching { owner?.destroy() }
        owner = null
    }

    // ---- 手势 live 更新（只调 WindowManager，不写设置） ----

    private fun moveBy(dxPx: Float, dyPx: Float) {
        val v = view ?: return
        val lp = params ?: return
        val (sw, sh) = screenSize()
        lp.x = (lp.x + dxPx).toInt().coerceIn(0, (sw - lp.width).coerceAtLeast(0))
        lp.y = (lp.y + dyPx).toInt().coerceIn(0, (sh - lp.height).coerceAtLeast(0))
        runCatching { wm.updateViewLayout(v, lp) }
    }

    private fun zoomBy(factor: Float) {
        applySize((liveSizePx * factor).toInt())
    }

    /** 以中心为锚点改尺寸，钳制到 [200dp, 0.8×短边]。 */
    private fun applySize(px: Int) {
        val v = view ?: return
        val lp = params ?: return
        val next = clampPx(px)
        if (next == liveSizePx) return
        val cx = lp.x + liveSizePx / 2
        val cy = lp.y + liveSizePx / 2
        liveSizePx = next
        lp.width = next
        lp.height = next
        val (sw, sh) = screenSize()
        lp.x = (cx - next / 2).coerceIn(0, (sw - next).coerceAtLeast(0))
        lp.y = (cy - next / 2).coerceIn(0, (sh - next).coerceAtLeast(0))
        _sizeDp.value = next / density
        runCatching { wm.updateViewLayout(v, lp) }
    }

    // ---- 放手持久化（IO 线程写 DataStore） ----

    private fun persistPosition() {
        val lp = params ?: return
        val x = lp.x
        val y = lp.y
        android.util.Log.d("FloatingWindow", "persist pos=($x,$y)")
        scope.launch(Dispatchers.IO) { runCatching { settings.setFloatingPosition(x, y) } }
    }

    private fun persistSize() {
        val size = _sizeDp.value
        android.util.Log.d("FloatingWindow", "persist size=${size}dp")
        scope.launch(Dispatchers.IO) { runCatching { settings.setFloatingSize(size) } }
    }

    // ---- 播放控制 ----

    private fun togglePlay() {
        val receive = container.receiveNowPlaying
        if (receive.snapshot() != null) {
            receive.togglePlay()
            return
        }
        val c = controller ?: return
        // 与音乐选项卡同一语义：只动音乐，不停朗读（双播时书继续读）。
        c.sendCustomCommand(
            SessionCommand(PlaybackService.CMD_MUSIC_TOGGLE, Bundle.EMPTY),
            Bundle.EMPTY,
        )
    }

    private fun prev() {
        val receive = container.receiveNowPlaying
        if (receive.snapshot() != null) {
            receive.previous()
            return
        }
        // 只动站内音乐：双播时会话 player 是书，直接 seekToPrevious 会跳朗读段落。
        controller?.sendCustomCommand(
            SessionCommand(PlaybackService.CMD_MUSIC_PREV, Bundle.EMPTY),
            Bundle.EMPTY,
        )
    }

    private fun next() {
        val receive = container.receiveNowPlaying
        if (receive.snapshot() != null) {
            receive.next()
            return
        }
        controller?.sendCustomCommand(
            SessionCommand(PlaybackService.CMD_MUSIC_NEXT, Bundle.EMPTY),
            Bundle.EMPTY,
        )
    }

    /**
     * 问号：三态切换（OFF → 一次性 → 常开 → OFF）。
     * 本机曲目优先从库里取完整元数据（专辑/流派等），取不到再用播放快照兜底。
     */
    private fun toggleIntro() {
        val intro = container.songIntro
        val mode = intro.state.value.mode
        if (mode != com.aurora.music.data.SongIntroMode.OFF) {
            intro.toggle(Song("", "", "", "", "", 0))
            return
        }
        val receive = container.receiveNowPlaying.snapshot()
        if (receive != null) {
            intro.toggle(
                Song(
                    id = receive.id,
                    title = receive.title.ifBlank { receive.source.label },
                    artist = receive.artist.ifBlank { receive.senderName },
                    album = receive.album,
                    artworkUrl = receive.artUri,
                    durationSec = (receive.durationMs / 1000L).toInt().coerceAtLeast(0),
                ),
            )
            return
        }
        val ms = container.musicState.value
        if (ms.mediaId.isBlank()) return
        scope.launch {
            val song = withContext(Dispatchers.IO) {
                runCatching { repository.songFor(ms.mediaId) }.getOrNull()
            } ?: Song(
                id = ms.mediaId,
                title = ms.title,
                artist = ms.artist,
                album = "",
                artworkUrl = ms.artUri,
                durationSec = 0,
            )
            intro.toggle(song)
        }
    }

    private fun returnToApp() {
        val intent = Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { app.startActivity(intent) }
    }

    // ---- 尺寸换算 ----

    private fun screenSize(): Pair<Int, Int> {
        val dm = app.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun maxSizePx(): Int {
        val (w, h) = screenSize()
        return (minOf(w, h) * FloatingPrefs.MAX_SCREEN_FRACTION).toInt()
    }

    private fun minSizePx(): Int = (FloatingPrefs.MIN_SIZE_DP * density).toInt()

    private fun clampPx(px: Int): Int = px.coerceIn(minSizePx(), maxSizePx().coerceAtLeast(minSizePx()))

    private fun dpToPx(dp: Float): Int = (dp * density).toInt()

    private class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
        private val registry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)
        private val store = ViewModelStore()
        fun create() {
            savedStateController.performAttach()
            savedStateController.performRestore(null)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        }
        fun resume() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        fun destroy() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            runCatching { store.clear() }
        }
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
        override val viewModelStore: ViewModelStore get() = store
    }

    /**
     * 等价于 ViewTreeLifecycleOwner.set(view, owner)：ComposeView 靠这个驱动 composition。
     * lifecycle-runtime 是 KMP 分包产物，Kotlin 编译期只能看到 common 变体里的通用类，
     * Android 独有的 ViewTreeLifecycleOwner 引用不到（同包 LifecycleRegistry 等通用类正常），
     * 因此首选运行时反射调用官方方法（dex 里一定有，framework 也是这么调的），
     * 资源 tag 兜底（官方 set 内部就是这一套）。
     *
     * 返回 false = 按 framework 的 get 路径自检找不到 owner，调用方必须放弃挂窗，
     * 否则 attach 时在 traversal 线程异步崩（runCatching 包不住）。
     */
    private object ViewTreeLifecycle {
        private val lifecycleSet: java.lang.reflect.Method? = runCatching {
            Class.forName("androidx.lifecycle.ViewTreeLifecycleOwner")
                .getMethod("set", View::class.java, LifecycleOwner::class.java)
        }.getOrNull()
        private val lifecycleGet: java.lang.reflect.Method? = runCatching {
            Class.forName("androidx.lifecycle.ViewTreeLifecycleOwner")
                .getMethod("get", View::class.java)
        }.getOrNull()
        private val savedStateSet: java.lang.reflect.Method? = runCatching {
            Class.forName("androidx.savedstate.ViewTreeSavedStateRegistryOwner")
                .getMethod("set", View::class.java, SavedStateRegistryOwner::class.java)
        }.getOrNull()
        private val savedStateGet: java.lang.reflect.Method? = runCatching {
            Class.forName("androidx.savedstate.ViewTreeSavedStateRegistryOwner")
                .getMethod("get", View::class.java)
        }.getOrNull()
        private val vmStoreSet: java.lang.reflect.Method? = runCatching {
            Class.forName("androidx.lifecycle.ViewTreeViewModelStoreOwner")
                .getMethod("set", View::class.java, ViewModelStoreOwner::class.java)
        }.getOrNull()

        fun set(view: View, owner: OverlayLifecycleOwner): Boolean {
            runCatching { lifecycleSet?.invoke(null, view, owner) }
            runCatching { savedStateSet?.invoke(null, view, owner) }
            runCatching { vmStoreSet?.invoke(null, view, owner) }
            val id = runCatching {
                view.resources.getIdentifier("view_tree_lifecycle_owner", "id", view.context.packageName)
            }.getOrDefault(0)
            if (id != 0) runCatching { view.setTag(id, owner) }
            val okLifecycle = runCatching { lifecycleGet?.invoke(null, view) != null }.getOrDefault(false)
            val okSavedState = runCatching { savedStateGet?.invoke(null, view) != null }.getOrDefault(false)
            android.util.Log.d(
                "FloatingWindow",
                "attach owner: lifecycle=$okLifecycle(resId=$id) savedState=$okSavedState",
            )
            return okLifecycle && okSavedState
        }
    }
}

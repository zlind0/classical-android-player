package com.aurora.music.playback

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import com.aurora.music.AuroraApplication
import com.aurora.music.data.AppleMusicTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AppleMusicNotificationListener : NotificationListenerService() {
    private val manager by lazy { getSystemService(MediaSessionManager::class.java) }
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var settingsJob: Job? = null
    private var subscribed = false
    private var controller: MediaController? = null
    private var occurrence: Occurrence? = null
    private var playbackState: PlaybackState? = null
    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { if (subscribed) select(it.orEmpty()) }
    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publishCurrent()
        override fun onPlaybackStateChanged(state: PlaybackState?) = publishCurrent()
        override fun onSessionDestroyed() {
            select(runCatching { manager.getActiveSessions(component(this@AppleMusicNotificationListener)) }.getOrDefault(emptyList()))
        }
    }

    override fun onListenerConnected() {
        _connected.value = true
        settingsJob?.cancel()
        settingsJob = scope.launch {
            val store = (application as AuroraApplication).container.settingsStore
            combine(store.appleMusicIntroEnabled, previewRequests) { enabled, previews ->
                enabled || previews > 0
            }
                .distinctUntilChanged()
                .collectLatest { active ->
                    if (active && !subscribed) {
                        try {
                            manager.addOnActiveSessionsChangedListener(
                                sessionsChanged, component(this@AppleMusicNotificationListener), handler,
                            )
                            subscribed = true
                            select(manager.getActiveSessions(component(this@AppleMusicNotificationListener)))
                        } catch (_: SecurityException) {
                            unsubscribe()
                        }
                    } else if (!active) {
                        unsubscribe()
                    }
                }
        }
    }

    override fun onListenerDisconnected() {
        _connected.value = false
        settingsJob?.cancel()
        unsubscribe()
        // 部分 ROM（ColorOS / OriginOS）在进程被冻结或回收后会直接丢掉监听绑定，之后不再自动
        // 重绑，表现就是设置页长期停在“未连接”。这里主动请求系统重新绑定一次。
        requestRebind(this)
    }

    override fun onDestroy() {
        _connected.value = false
        scope.cancel()
        unsubscribe()
        super.onDestroy()
    }

    private fun unsubscribe() {
        if (subscribed) manager.removeOnActiveSessionsChangedListener(sessionsChanged)
        subscribed = false
        select(emptyList())
    }

    private fun select(sessions: List<MediaController>) {
        val appleMusicSessions = sessions.filter { it.packageName == APPLE_MUSIC }
        val next = appleMusicSessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: appleMusicSessions.firstOrNull()
        if (next?.sessionToken == controller?.sessionToken) return
        controller?.unregisterCallback(callback)
        controller = next
        occurrence = null
        playbackState = null
        next?.registerCallback(callback, handler)
        publishCurrent(attaching = true)
    }

    private fun publishCurrent(attaching: Boolean = false) {
        val active = controller
        publish(active?.metadata, active?.playbackState, attaching)
    }

    private fun publish(metadata: MediaMetadata?, state: PlaybackState?, attaching: Boolean = false) {
        val previousState = playbackState
        playbackState = state
        val title = metadata?.text(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        if (title.isBlank()) {
            _playback.value = null
            return
        }
        val track = AppleMusicTrack(
            title = title,
            artist = metadata?.text(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
            album = metadata?.text(MediaMetadata.METADATA_KEY_ALBUM).orEmpty(),
            composer = metadata?.text(MediaMetadata.METADATA_KEY_COMPOSER).orEmpty(),
        )
        val mediaId = metadata?.text(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty()
        val previous = occurrence
        val sameTrack = previous != null &&
            previous.track.title == track.title &&
            compatible(previous.track.artist, track.artist) &&
            compatible(previous.track.album, track.album) &&
            compatible(previous.mediaId, mediaId)
        val playing = state?.state == PlaybackState.STATE_PLAYING
        val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val repeated = sameTrack && playing && duration > 10_000 &&
            state.position in 0L..1_500L &&
            previousState?.state == PlaybackState.STATE_PLAYING &&
            previousState.position >= 0 &&
            previousState.position + (state.lastPositionUpdateTime - previousState.lastPositionUpdateTime)
                .coerceAtLeast(0) >= duration - 2_000
        val next = if (previous != null && sameTrack && !repeated) {
            previous.copy(track = track, mediaId = mediaId.ifBlank { previous.mediaId })
        } else {
            Occurrence(
                id = ++occurrenceSerial,
                track = track,
                mediaId = mediaId,
                // Connecting during an existing song should not play a late introduction.
                eligible = !attaching || state.positionNow() in 0L..8_000L,
            )
        }
        occurrence = next
        _playback.value = Playback(next.id, next.track, playing && next.eligible, state?.state ?: PlaybackState.STATE_NONE)
    }

    private fun PlaybackState?.positionNow(): Long {
        if (this == null || position < 0) return -1
        if (state != PlaybackState.STATE_PLAYING || lastPositionUpdateTime <= 0L) return position
        return position + ((SystemClock.elapsedRealtime() - lastPositionUpdateTime).coerceAtLeast(0) * playbackSpeed).toLong()
    }

    private fun MediaMetadata.text(key: String): String = getString(key).orEmpty().trim().take(300)

    private fun compatible(old: String, new: String) = old.isBlank() || new.isBlank() || old == new

    private data class Occurrence(val id: Long, val track: AppleMusicTrack, val mediaId: String, val eligible: Boolean)

    internal data class Playback(
        val id: Long,
        val track: AppleMusicTrack,
        val playing: Boolean,
        val state: Int = PlaybackState.STATE_NONE,
    )

    companion object {
        private const val APPLE_MUSIC = "com.apple.android.music"
        private const val TAG = "AppleMusicListener"
        private const val REBIND_MIN_INTERVAL_MS = 10_000L
        private var occurrenceSerial = 0L
        private var lastRebindAt = Long.MIN_VALUE / 2
        private val _playback = MutableStateFlow<Playback?>(null)
        internal val playback = _playback.asStateFlow()
        private val _connected = MutableStateFlow(false)
        internal val connected = _connected.asStateFlow()
        private val previewRequests = MutableStateFlow(0)

        /**
         * 设置页打开期间临时订阅媒体会话，这样即使自动介绍没开启也能看到
         * Apple Music 正在播放的内容。必须与 [setPreview] 成对调用。
         */
        internal fun setPreview(active: Boolean) {
            previewRequests.update { current ->
                if (active) current + 1 else (current - 1).coerceAtLeast(0)
            }
        }

        private fun component(context: Context) = ComponentName(context, AppleMusicNotificationListener::class.java)

        /**
         * 通知监听被系统单方面解绑后（进程被杀、装包更新、OEM 冻结后台进程），系统不会自己重绑。
         * 注意 requestRebind 只在“被主动解绑（snoozed）”状态才有效，直接调它是空操作，
         * 所以先 requestUnbind 让系统把监听标记为解绑，再 requestRebind 走一遍完整的 bind。
         * 请求带节流，避免权限刚变化时反复触发；未授权时直接跳过。
         */
        internal fun requestRebind(context: Context) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastRebindAt < REBIND_MIN_INTERVAL_MS) return
            if (!hasAccess(context)) return
            lastRebindAt = now
            val name = component(context)
            Log.d(TAG, "Rebinding notification listener")
            runCatching {
                if (Build.VERSION.SDK_INT >= 34) {
                    NotificationListenerService.requestUnbind(name)
                    NotificationListenerService.requestRebind(name)
                } else if (Build.VERSION.SDK_INT >= 24) {
                    NotificationListenerService.requestRebind(name)
                }
            }.onFailure { Log.w(TAG, "requestRebind failed", it) }
        }

        internal fun hasAccess(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= 27) {
                context.getSystemService(NotificationManager::class.java)
                    .isNotificationListenerAccessGranted(component(context))
            } else {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                    .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == component(context) }
            }
    }
}

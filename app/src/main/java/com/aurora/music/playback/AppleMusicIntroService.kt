package com.aurora.music.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aurora.music.AuroraApplication
import com.aurora.music.MainActivity
import com.aurora.music.data.APPLE_MUSIC_INTRO_PROMPT
import com.aurora.music.data.AppleMusicIntroEntry
import com.aurora.music.data.AppleMusicTrack
import com.aurora.music.data.parseAppleMusicIntroResponse
import com.aurora.music.tts.TtsOwner
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppleMusicIntroService : Service() {
    private val container get() = (application as AuroraApplication).container
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private var started = false
    private var handledId: Long? = null
    private val permissionObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (!AppleMusicNotificationListener.hasAccess(this@AppleMusicIntroService)) stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!started) {
            if (!promote()) {
                stopSelf()
                return START_NOT_STICKY
            }
            started = true
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor("enabled_notification_listeners"), false, permissionObserver,
            )
            scope.launch {
                container.settingsStore.appleMusicIntroEnabled.collectLatest { enabled ->
                    if (enabled && AppleMusicNotificationListener.hasAccess(this@AppleMusicIntroService)) {
                        observePlayback()
                    } else {
                        stopSelf()
                    }
                }
            }
        }
        if (intent?.action == ACTION_STOP) {
            scope.launch {
                container.settingsStore.setAppleMusicIntroEnabled(false)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (started) contentResolver.unregisterContentObserver(permissionObserver)
        scope.cancel()
        super.onDestroy()
    }

    private fun promote(): Boolean {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Apple Music 歌曲介绍", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 0, Intent(this, AppleMusicIntroService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Apple Music 歌曲介绍")
            .setContentText("正在监听 Apple Music 的换曲")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "关闭介绍", stop)
            .build()
        return try {
            startForeground(NOTIFICATION_ID, notification)
            true
        } catch (error: RuntimeException) {
            Log.w(TAG, "Cannot start Apple Music introduction service", error)
            false
        }
    }

    private suspend fun observePlayback() {
        val playback = AppleMusicNotificationListener.playback
        playback.distinctUntilChangedBy { it?.let { state -> state.id to state.playing } }.collectLatest { change ->
            if (change == null || !change.playing || change.id == handledId) return@collectLatest
            delay(350)
            val current = playback.value?.takeIf { it.playing && it.id == change.id } ?: return@collectLatest
            try {
                introduce(current.id, current.track)
                handledId = current.id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                handledId = current.id
                Log.w(TAG, "Apple Music introduction failed", error)
            }
        }
    }

    private suspend fun introduce(id: Long, track: AppleMusicTrack) {
        val generator = container.songIntro.resolveIntroGenerator()
            ?: error("请先配置歌曲介绍模型")
        val history = container.appleMusicIntroHistory
        val snapshot = history.snapshot()
        val input = Gson().toJson(mapOf(
            "track" to track,
            "previous_topics" to snapshot.topics,
        ))
        val response = generator.generate(APPLE_MUSIC_INTRO_PROMPT, input, ::parseAppleMusicIntroResponse)
        val completed = mutableListOf<String>()
        var finished = false
        val narrationJob = checkNotNull(currentCoroutineContext()[Job])
        val focus = DuckFocus { narrationJob.cancel() }
        try {
            val tts = container.ttsWorker
            val (prefs, _) = tts.resolvePrefs()
            for (section in response.sections) {
                val stream = tts.openStream(TtsOwner.INTRO)
                var playbackEnded = false
                try {
                    val audio = stream.append(section, prefs) {
                        val current = AppleMusicNotificationListener.playback.value
                        if (current?.id != id || !current.playing) throw CancellationException("Song changed")
                        handledId = id
                        focus.acquire()
                    }
                    stream.awaitPlayback()
                    playbackEnded = true
                    currentCoroutineContext().ensureActive()
                    check(stream.isAlive() && audio.totalMs > 0) { "语音合成失败" }
                    completed += section
                } finally {
                    if (!playbackEnded && stream.isAlive()) tts.stop(TtsOwner.INTRO)
                    stream.close()
                }
            }
            finished = true
        } finally {
            focus.release()
            if (completed.isNotEmpty()) {
                val entry = AppleMusicIntroEntry(
                    timeMs = System.currentTimeMillis(),
                    track = track,
                    text = completed.joinToString("\n\n"),
                    topics = if (finished) response.coveredTopics else emptyList(),
                    interrupted = !finished,
                )
                withContext(NonCancellable) { history.record(snapshot, entry) }
            }
        }
    }

    @Suppress("DEPRECATION")
    private inner class DuckFocus(onLoss: () -> Unit) {
        private val listener = AudioManager.OnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) onLoss()
        }
        private var held = false
        private var request: AudioFocusRequest? = null

        fun acquire() {
            if (held) return
            val result = if (Build.VERSION.SDK_INT >= 26) {
                val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                    .setOnAudioFocusChangeListener(listener, Handler(Looper.getMainLooper()))
                    .build()
                request = focusRequest
                audioManager.requestAudioFocus(focusRequest)
            } else {
                audioManager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
            held = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            check(held) { "Unable to acquire audio focus for Apple Music introduction" }
        }

        fun release() {
            if (!held) return
            if (Build.VERSION.SDK_INT >= 26) request?.let { audioManager.abandonAudioFocusRequest(it) }
            else audioManager.abandonAudioFocus(listener)
            held = false
        }
    }

    companion object {
        private const val CHANNEL = "apple_music_intro"
        private const val TAG = "AppleMusicIntro"
        private const val NOTIFICATION_ID = 5919
        private const val ACTION_STOP = "stop_apple_music_intro"

        internal fun refreshFromForeground(context: Context, enabled: Boolean) {
            val intent = Intent(context, AppleMusicIntroService::class.java)
            if (enabled && AppleMusicNotificationListener.hasAccess(context)) {
                try {
                    ContextCompat.startForegroundService(context, intent)
                } catch (error: IllegalStateException) {
                    Log.w(TAG, "Foreground start deferred", error)
                }
            } else {
                context.stopService(intent)
            }
        }
    }
}

package com.aurora.music.ui.screens.settings

import android.content.Intent
import android.media.session.PlaybackState
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.playback.AppleMusicIntroPhase
import com.aurora.music.playback.AppleMusicIntroService
import com.aurora.music.playback.AppleMusicIntroStatus
import com.aurora.music.playback.AppleMusicNotificationListener
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5NavRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5SwitchRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.launch

/**
 * Apple Music 连接：自动介绍开关、通知访问授权，以及实时展示当前拿到的
 * Apple Music 曲目和我们自己的介绍阶段。
 */
@Composable
fun AppleMusicConnectionScreen(
    onBack: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as AuroraApplication).container
    val store = container.settingsStore
    val scope = rememberCoroutineScope()

    val enabled by store.appleMusicIntroEnabled.collectAsStateWithLifecycle(initialValue = false)
    val playback by AppleMusicNotificationListener.playback.collectAsStateWithLifecycle()
    val listenerConnected by AppleMusicNotificationListener.connected.collectAsStateWithLifecycle()
    val status by AppleMusicIntroService.status.collectAsStateWithLifecycle()

    var notificationAccess by remember(context) {
        mutableStateOf(AppleMusicNotificationListener.hasAccess(context))
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        notificationAccess = AppleMusicNotificationListener.hasAccess(context)
        // 回到这个页面时如果监听已经掉了，顺手让系统重新绑一次，多数情况下能直接恢复。
        if (notificationAccess && !AppleMusicNotificationListener.connected.value) {
            AppleMusicNotificationListener.requestRebind(context)
        }
    }
    // 页面打开期间临时订阅媒体会话：即使自动介绍没开，也能看到正在播放的内容。
    DisposableEffect(Unit) {
        AppleMusicNotificationListener.setPreview(true)
        onDispose { AppleMusicNotificationListener.setPreview(false) }
    }

    val openNotificationAccess: () -> Unit = {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    Ios5SettingsPage("Apple Music 连接", onBack) {
        ios5Section("状态") {
            if (notificationAccess) {
                StatusRow("通知访问", "已授权")
            } else {
                Ios5NavRow(
                    title = "通知访问",
                    subtitle = "未授权，无法读取 Apple Music",
                    onClick = openNotificationAccess,
                )
            }
            Ios5CellDivider()
            StatusRow(
                title = "监听服务",
                value = when {
                    !notificationAccess -> "等待授权"
                    listenerConnected -> "已连接"
                    else -> "未连接（系统回收了通知监听，正在尝试重新连接）"
                },
            )
            if (notificationAccess && !listenerConnected) {
                Ios5CellDivider()
                Ios5NavRow(
                    title = "重新连接监听服务",
                    subtitle = "自动重连不生效时，去通知使用权里关闭再打开「Apple Music 歌曲介绍」",
                    onClick = openNotificationAccess,
                )
            }
            Ios5CellDivider()
            StatusRow(title = "当前播放", value = playbackText(playback))
            Ios5CellDivider()
            StatusRow(
                title = "介绍状态",
                value = statusText(
                    status = status,
                    enabled = enabled,
                    hasAccess = notificationAccess,
                ),
            )
        }
        ios5Section("自动介绍") {
            Ios5SwitchRow(
                title = "自动介绍 Apple Music",
                subtitle = "换曲后生成介绍，播报时压低音乐",
                checked = enabled,
                onCheckedChange = { next ->
                    scope.launch {
                        store.setAppleMusicIntroEnabled(next)
                        if (next && !notificationAccess) openNotificationAccess()
                    }
                },
            )
            if (enabled && !notificationAccess) {
                Ios5CellDivider()
                Ios5NavRow(
                    title = "授予通知访问权限",
                    subtitle = "用于获取 Apple Music 的歌曲信息和播放状态",
                    onClick = openNotificationAccess,
                )
            }
            Ios5CellDivider()
            Ios5NavRow(title = "解说缓存", onClick = onOpenHistory)
        }
        ios5FootNote("使用在线模型时，曲目信息和近期解说主题会发送给为歌曲介绍配置的模型。")
    }
}

@Composable
private fun StatusRow(title: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(
            title,
            color = Ios5Colors.TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            value,
            color = Ios5Colors.TextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

private fun playbackText(playback: AppleMusicNotificationListener.Playback?): String {
    if (playback == null) return "无会话（等待 Apple Music 播放）"
    val state = when (playback.state) {
        PlaybackState.STATE_PLAYING -> "正在播放"
        PlaybackState.STATE_PAUSED -> "已暂停"
        PlaybackState.STATE_BUFFERING -> "缓冲中"
        PlaybackState.STATE_CONNECTING -> "连接中"
        PlaybackState.STATE_STOPPED -> "已停止"
        PlaybackState.STATE_FAST_FORWARDING -> "快进中"
        PlaybackState.STATE_REWINDING -> "快退中"
        PlaybackState.STATE_SKIPPING_TO_NEXT,
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
        PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM,
        -> "切歌中"
        PlaybackState.STATE_ERROR -> "播放错误"
        else -> "未知状态"
    }
    return "$state · ${playback.track.label}"
}

private fun statusText(
    status: AppleMusicIntroStatus,
    enabled: Boolean,
    hasAccess: Boolean,
): String = when {
    !hasAccess -> "等待通知访问权限"
    !enabled -> "未开启（打开上方开关后开始监听）"
    status.phase == AppleMusicIntroPhase.IDLE -> "服务未运行"
    status.phase == AppleMusicIntroPhase.WAITING -> "闲置，等待 Apple Music 换曲"
    status.phase == AppleMusicIntroPhase.REQUESTING ->
        "正在请求介绍" + status.trackTitle.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
    status.phase == AppleMusicIntroPhase.SPEAKING ->
        "正在播报介绍" + status.trackTitle.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
    else -> "出错：" + status.message.ifBlank { "未知错误" }
}

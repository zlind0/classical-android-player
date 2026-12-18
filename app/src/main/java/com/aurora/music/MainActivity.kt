package com.aurora.music

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.LocalOverscrollConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.aurora.music.data.UiPrefs
import com.aurora.music.data.ebook.EbookDebugLog
import com.aurora.music.data.ebook.archive.isArchiveFile
import com.aurora.music.data.ebook.isEbookFile
import com.aurora.music.playback.AppleMusicIntroService
import com.aurora.music.ui.AuroraApp
import com.aurora.music.ui.ios5.Ios5Colors
import com.aurora.music.ui.ios5.Ios5PressIndication
import com.aurora.music.ui.ios5.Ios5Typography
import com.aurora.music.ui.ios5.LocalListTextScale
import kotlinx.coroutines.launch

private val MaterialControlColors = darkColorScheme(primary = Ios5Colors.IosBlueBright)

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.aurora.music.util.AppLocale.wrap(newBase))
    }

    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        EbookDebugLog.log(
            "ACT onCreate hasState=${savedInstanceState != null} " +
                "task=${taskId} instance=${System.identityHashCode(this)}",
        )
        // 应用默认使用浅色系统栏图标，阅读页和投屏页可以按各自背景覆盖。
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        super.onCreate(savedInstanceState)
        val container = (application as AuroraApplication).container
        handleRelayIntent(intent)
        handleEbookIntent(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                container.settingsStore.appleMusicIntroEnabled.collect { enabled ->
                    AppleMusicIntroService.refreshFromForeground(this@MainActivity, enabled)
                }
            }
        }
        setContent {
            val uiPrefs by container.settingsStore.uiPrefs.collectAsStateWithLifecycle(initialValue = UiPrefs())
            CompositionLocalProvider(LocalListTextScale provides uiPrefs.largeFontScale) {
                MaterialTheme(
                    colorScheme = MaterialControlColors,
                    typography = Ios5Typography,
                ) {
                    CompositionLocalProvider(
                        LocalIndication provides Ios5PressIndication,
                        LocalOverscrollConfiguration provides null,
                    ) {
                        AuroraApp()
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleRelayIntent(intent)
        handleEbookIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        EbookDebugLog.log("ACT onStart instance=${System.identityHashCode(this)}")
    }

    override fun onResume() {
        super.onResume()
        EbookDebugLog.log("ACT onResume instance=${System.identityHashCode(this)}")
    }

    override fun onPause() {
        EbookDebugLog.log(
            "ACT onPause instance=${System.identityHashCode(this)} " +
                "changingConfig=${isChangingConfigurations} finishing=${isFinishing}",
        )
        super.onPause()
    }

    override fun onStop() {
        EbookDebugLog.log(
            "ACT onStop instance=${System.identityHashCode(this)} " +
                "changingConfig=${isChangingConfigurations} finishing=${isFinishing}",
        )
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        EbookDebugLog.log("ACT onSaveInstanceState instance=${System.identityHashCode(this)}")
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        EbookDebugLog.log(
            "ACT onDestroy instance=${System.identityHashCode(this)} " +
                "changingConfig=${isChangingConfigurations} finishing=${isFinishing} destroyed=${isDestroyed}",
        )
        super.onDestroy()
    }

    /** 公网中继配对码：podrelay://pair?...（系统相机扫码后跳进来）。 */
    private fun handleRelayIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val data = intent.dataString ?: return
        if (!data.startsWith("podrelay://pair", ignoreCase = true)) return
        (application as AuroraApplication).container.relayService.acceptPairUri(data)
    }

    /** 文件关联打开 epub/mobi/azw/azw3 或 .podbooks.db：普通电子书拷入默认书架，压缩书库直接只读挂载。 */
    private fun handleEbookIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        if (uri.scheme.equals("podrelay", ignoreCase = true)) return
        val name = queryDisplayName(uri) ?: uri.lastPathSegment.orEmpty()
        val container = (application as AuroraApplication).container
        if (isArchiveFile(name)) {
            lifecycleScope.launch {
                val meta = container.ebookArchives.mountContentUri(uri)
                val msg = if (meta != null) {
                    "已挂载离线压缩书库：${meta.libraryName} (${meta.shardIndex}/${meta.shardTotal})"
                } else {
                    "挂载压缩书库失败：$name"
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (!isEbookFile(name)) {
            // 部分文件管理器不带扩展名/类型：仍尝试按内容导入，失败会在 UI 提示
        }
        container.ebookStore.handleOpenUri(uri, name.ifBlank { null })
    }

    private fun queryDisplayName(uri: android.net.Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
}

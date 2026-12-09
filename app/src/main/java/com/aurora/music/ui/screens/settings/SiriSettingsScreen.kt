package com.aurora.music.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.ui.ios5.Ios5NavRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SiriSettingsScreen(onBack: () -> Unit, confirm: (String) -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as AuroraApplication).container
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.sqlite3"),
    ) { uri ->
        if (uri != null && !busy) {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { container.exportLocalMusicDatabase(uri) }
                    confirm(context.getString(R.string.siri_export_done))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    confirm(context.getString(R.string.msg_export_failed))
                } finally {
                    busy = false
                }
            }
        }
    }

    val description = stringResource(R.string.siri_export_description)
    Ios5SettingsPage("Siri", onBack) {
        ios5Section("Siri") {
            Ios5NavRow(
                if (busy) stringResource(R.string.siri_export_busy) else stringResource(R.string.siri_export),
                value = "",
            ) {
                if (!busy) export.launch("nostalgiaPod-music.sqlite")
            }
        }
        ios5FootNote(description)
    }
}

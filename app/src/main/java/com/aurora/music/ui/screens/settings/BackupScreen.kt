package com.aurora.music.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5NavRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import com.aurora.music.util.AppLocale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Backup & restore: export settings + local playlists/likes + history to a JSON file, or import one. */
@Composable
fun BackupScreen(contentPadding: PaddingValues, onBack: () -> Unit, confirm: (String) -> Unit) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    // Hoisted: confirm() lambdas below run in non-composable coroutine scopes.
    val strExported = ctx.getString(R.string.backup_exported)
    val strRestored = ctx.getString(R.string.backup_restored)
    val strReadFailed = ctx.getString(R.string.backup_read_failed)
    val strTitle = stringResource(R.string.settings_backup)
    val strSection = stringResource(R.string.settings_backup)
    val strExport = stringResource(R.string.backup_export)
    val strExportSub = stringResource(R.string.backup_export_sub)
    val strRestore = stringResource(R.string.backup_restore)
    val strRestoreSub = stringResource(R.string.backup_restore_sub)
    val strNoAudioNote = stringResource(R.string.backup_no_audio_note)

    val strExportFailed = stringResource(R.string.msg_export_failed)
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null && !busy) scope.launch {
            busy = true
            try {
                withContext(Dispatchers.IO) {
                    val json = container.backupManager.export(System.currentTimeMillis())
                    checkNotNull(ctx.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                        it.write(json)
                    }
                }
                confirm(strExported)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                confirm(strExportFailed)
            } finally {
                busy = false
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) scope.launch {
            busy = true
            try {
                val previousLanguage = AppLocale.persistedTag(ctx)
                val restored = withContext(Dispatchers.IO) {
                    val json = checkNotNull(ctx.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
                    container.backupManager.import(json)
                }
                confirm(if (restored) strRestored else strReadFailed)
                val language = AppLocale.persistedTag(ctx)
                if (restored && language != previousLanguage) AppLocale.setTag(ctx, language)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                confirm(strReadFailed)
            } finally {
                busy = false
            }
        }
    }

    Ios5SettingsPage(strTitle, onBack) {
        ios5Section(strSection) {
            Ios5NavRow(strExport, subtitle = strExportSub, value = "") {
                if (!busy) exportLauncher.launch("nostalgiaPod-backup.json")
            }
            Ios5CellDivider()
            Ios5NavRow(strRestore, subtitle = strRestoreSub, value = "") {
                if (!busy) importLauncher.launch(arrayOf("*/*"))
            }
        }
        ios5FootNote(strNoAudioNote)
    }
}

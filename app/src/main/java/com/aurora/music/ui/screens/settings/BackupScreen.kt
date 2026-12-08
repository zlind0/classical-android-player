package com.aurora.music.ui.screens.settings

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.data.BackupLibraryDirectories
import com.aurora.music.data.BackupRestoreResult
import com.aurora.music.data.canScanStorage
import com.aurora.music.data.storageReadPermission
import com.aurora.music.ui.ios5.Ios5AlertDialog
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5Dialog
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
    var pendingBackup by rememberSaveable { mutableStateOf<String?>(null) }
    var configuredDirectories by rememberSaveable { mutableStateOf(false) }
    var directoryMessage by rememberSaveable { mutableStateOf(R.string.backup_directories_prompt) }
    var awaitingPermission by rememberSaveable { mutableStateOf(false) }
    var requestedLegacyPermission by rememberSaveable { mutableStateOf(false) }
    val activity = remember(ctx) {
        generateSequence(ctx) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()
    }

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
    fun restore(uri: Uri, restoreDirectories: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val previousLanguage = AppLocale.persistedTag(ctx)
                val result = withContext(Dispatchers.IO) {
                    val json = checkNotNull(ctx.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
                    container.backupManager.import(json, restoreDirectories)
                }
                when (result) {
                    BackupRestoreResult.RESTORED -> {
                        pendingBackup = null
                        confirm(strRestored)
                        val language = AppLocale.persistedTag(ctx)
                        if (language != previousLanguage) AppLocale.setTag(ctx, language)
                    }
                    BackupRestoreResult.INVALID -> {
                        pendingBackup = null
                        confirm(strReadFailed)
                    }
                    BackupRestoreResult.ACCESS_REQUIRED -> directoryMessage = R.string.backup_directories_permission_needed
                    BackupRestoreResult.DIRECTORIES_UNAVAILABLE -> directoryMessage = R.string.backup_directories_unavailable
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                pendingBackup = null
                confirm(strReadFailed)
            } finally {
                busy = false
            }
        }
    }

    fun onPermissionResult() {
        awaitingPermission = false
        val uri = pendingBackup?.let(Uri::parse) ?: return
        if (canScanStorage(ctx)) restore(uri, restoreDirectories = true)
        else directoryMessage = R.string.backup_directories_permission_needed
    }

    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onPermissionResult()
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        onPermissionResult()
    }

    fun restoreDirectories(uri: Uri) {
        if (!configuredDirectories || canScanStorage(ctx)) {
            restore(uri, restoreDirectories = true)
            return
        }
        awaitingPermission = true
        try {
            val packageUri = Uri.fromParts("package", ctx.packageName, null)
            if (Build.VERSION.SDK_INT >= 30) {
                val appSettings = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri)
                try {
                    settingsLauncher.launch(appSettings)
                } catch (_: android.content.ActivityNotFoundException) {
                    settingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            } else {
                val permission = storageReadPermission()
                val showRationale = activity?.let {
                    ActivityCompat.shouldShowRequestPermissionRationale(it, permission)
                } == true
                if (requestedLegacyPermission && !showRationale) {
                    settingsLauncher.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
                } else {
                    requestedLegacyPermission = true
                    permissionLauncher.launch(permission)
                }
            }
        } catch (_: Exception) {
            awaitingPermission = false
            directoryMessage = R.string.backup_directories_permission_needed
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) scope.launch {
            busy = true
            try {
                val directories = withContext(Dispatchers.IO) {
                    val json = checkNotNull(ctx.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
                    container.backupManager.libraryDirectories(json)
                }
                busy = false
                if (directories == BackupLibraryDirectories.ABSENT) {
                    restore(uri, restoreDirectories = false)
                } else {
                    pendingBackup = uri.toString()
                    configuredDirectories = directories == BackupLibraryDirectories.CONFIGURED
                    directoryMessage = if (configuredDirectories) R.string.backup_directories_prompt
                    else R.string.backup_directories_empty
                    requestedLegacyPermission = false
                }
            } catch (e: CancellationException) {
                busy = false
                throw e
            } catch (_: Exception) {
                busy = false
                confirm(strReadFailed)
            }
        }
    }

    val directoryBackup = pendingBackup?.let(Uri::parse)
    if (directoryBackup != null && !busy && !awaitingPermission) {
        val cancelRestore = { pendingBackup = null }
        Ios5Dialog(onDismiss = cancelRestore) {
            Ios5AlertDialog(
                title = stringResource(R.string.backup_directories_title),
                message = stringResource(directoryMessage),
                confirmText = stringResource(R.string.backup_directories_restore),
                onConfirm = { restoreDirectories(directoryBackup) },
                dismissText = stringResource(R.string.backup_directories_skip),
                onDismiss = { restore(directoryBackup, restoreDirectories = false) },
            )
        }
    }

    Ios5SettingsPage(strTitle, onBack) {
        ios5Section(strSection) {
            Ios5NavRow(strExport, subtitle = strExportSub, value = "") {
                if (!busy && pendingBackup == null) exportLauncher.launch("nostalgiaPod-backup.json")
            }
            Ios5CellDivider()
            Ios5NavRow(strRestore, subtitle = strRestoreSub, value = "") {
                if (!busy && pendingBackup == null) importLauncher.launch(arrayOf("*/*"))
            }
        }
        ios5FootNote(strNoAudioNote)
    }
}

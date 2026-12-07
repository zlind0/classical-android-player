package com.aurora.music.ui.screens.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.music.AuroraApplication
import com.aurora.music.R
import com.aurora.music.data.FloatingPrefs
import com.aurora.music.ui.overlay.canDrawOverlays
import com.aurora.music.ui.overlay.openOverlaySettings
import com.aurora.music.util.AppLocale
import com.aurora.music.data.UiPrefs
import com.aurora.music.ui.ios5.Ios5CellDivider
import com.aurora.music.ui.ios5.Ios5ActionRow
import com.aurora.music.ui.ios5.Ios5SegmentRow
import com.aurora.music.ui.ios5.Ios5SettingsPage
import com.aurora.music.ui.ios5.Ios5SliderRow
import com.aurora.music.ui.ios5.Ios5SwitchRow
import com.aurora.music.ui.ios5.ios5FootNote
import com.aurora.music.ui.ios5.ios5Section
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun AppearanceScreen(contentPadding: PaddingValues, onBack: () -> Unit) {
    val container = (LocalContext.current.applicationContext as AuroraApplication).container
    val store = container.settingsStore
    val prefs by store.uiPrefs.collectAsStateWithLifecycle(initialValue = UiPrefs())
    val floating by store.floatingPrefs.collectAsStateWithLifecycle(initialValue = FloatingPrefs())
    val haptics by store.haptics.collectAsStateWithLifecycle(initialValue = false)
    val scope = rememberCoroutineScope()
    val appCtx = LocalContext.current
    val cfg = LocalConfiguration.current
    // 悬浮窗上限 = 0.8×短边（dp），和窗口管理器的钳制同口径
    val floatingMaxDp = (minOf(cfg.screenWidthDp, cfg.screenHeightDp) * FloatingPrefs.MAX_SCREEN_FRACTION).coerceAtLeast(FloatingPrefs.MIN_SIZE_DP)
    // 从系统设置页授权回来时重读权限态
    val permOwner = LocalLifecycleOwner.current
    var permTick by remember { mutableIntStateOf(0) }
    DisposableEffect(permOwner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) permTick++ }
        permOwner.lifecycle.addObserver(obs)
        onDispose { permOwner.lifecycle.removeObserver(obs) }
    }
    val overlayOk = remember(permTick) { canDrawOverlays(appCtx) }
    val strTitle = stringResource(R.string.appearance_title)
    val strLangSection = stringResource(R.string.appearance_section_language)
    val strLangSub = stringResource(R.string.appearance_language_sub)
    val strDisplaySection = stringResource(R.string.appearance_section_display)
    val strLargerFontNote = stringResource(R.string.appearance_larger_font_note)
    val strFeedbackSection = stringResource(R.string.appearance_section_feedback)
    val strFloatingSection = stringResource(R.string.appearance_section_floating)
    val strFloatingSizeSub = stringResource(R.string.appearance_floating_size_sub)

    Ios5SettingsPage(strTitle, onBack) {
        ios5Section(strLangSection) {
            val ctx = LocalContext.current
            var langTag by remember { mutableStateOf(AppLocale.persistedTag(ctx)) }
            Ios5SegmentRow(
                stringResource(R.string.appearance_language),
                AppLocale.options.map { stringResource(AppLocale.displayName(it)) },
                AppLocale.options.indexOf(langTag).coerceAtLeast(0),
            ) { i ->
                langTag = AppLocale.options[i]
                AppLocale.setTag(ctx, langTag)
            }
        }
        ios5FootNote(strLangSub)

        ios5Section(strDisplaySection) {
            Ios5SwitchRow(title = stringResource(R.string.appearance_hide_status_landscape), subtitle = stringResource(R.string.appearance_hide_status_landscape_sub), checked = prefs.hideStatusBarLandscape) { v ->
                scope.launch { store.setHideStatusBarLandscape(v) }
            }
            Ios5CellDivider()
            Ios5SliderRow(
                stringResource(R.string.appearance_larger_font),
                "${(prefs.largeFontScale * 100).roundToInt()}%",
                prefs.largeFontScale,
                1f..2f,
                scaleText = false,
            ) { v ->
                scope.launch { store.setLargeFontScale(v) }
            }
        }
        ios5FootNote(strLargerFontNote)

        ios5Section(strFeedbackSection) {
            Ios5SwitchRow(
                title = stringResource(R.string.appearance_haptics),
                subtitle = stringResource(R.string.appearance_haptics_sub),
                checked = haptics,
            ) { enabled ->
                scope.launch { store.setHaptics(enabled) }
            }
        }

        ios5Section(strFloatingSection) {
            if (!overlayOk) {
                Ios5ActionRow(stringResource(R.string.appearance_floating_permission) + " · " + stringResource(R.string.appearance_floating_grant)) {
                    openOverlaySettings(appCtx)
                }
                Ios5CellDivider()
            }
            Ios5SwitchRow(title = stringResource(R.string.appearance_floating_enable), subtitle = stringResource(R.string.appearance_floating_enable_sub), checked = floating.enabled) { v ->
                scope.launch { store.setFloatingEnabled(v) }
            }
            Ios5CellDivider()
            Ios5SwitchRow(title = stringResource(R.string.appearance_floating_pinch), subtitle = stringResource(R.string.appearance_floating_pinch_sub), checked = floating.pinchZoom) { v ->
                scope.launch { store.setFloatingPinch(v) }
            }
            Ios5CellDivider()
            Ios5SliderRow(
                stringResource(R.string.appearance_floating_size),
                "${floating.sizeDp.roundToInt()}dp",
                floating.sizeDp.coerceIn(FloatingPrefs.MIN_SIZE_DP, floatingMaxDp),
                FloatingPrefs.MIN_SIZE_DP..floatingMaxDp,
            ) { v ->
                scope.launch { store.setFloatingSize(v) }
            }
        }
        ios5FootNote(strFloatingSizeSub)
    }
}

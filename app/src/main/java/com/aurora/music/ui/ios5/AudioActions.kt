package com.aurora.music.ui.ios5

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import com.aurora.music.AuroraApplication
import com.aurora.music.data.AudioShareManager

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun Modifier.audioActions(
    title: String,
    enabled: Boolean,
    onClick: () -> Unit,
    isSong: Boolean = false,
    interaction: MutableInteractionSource? = null,
    share: (AudioShareManager) -> Unit,
): Modifier {
    val context = LocalContext.current
    var anchor by remember { mutableStateOf(Rect.Zero) }
    var open by remember(title) { mutableStateOf(false) }
    if (open && enabled) {
        Ios5ArrowPopup(
            anchor = anchor,
            title = if (isSong) com.aurora.music.ui.songtranslation.translatedText(title) else title,
            expandTitle = isSong,
            onDismiss = { open = false },
        ) {
            Ios5PopoverItem(text = "分享", onClick = {
                open = false
                share((context.applicationContext as AuroraApplication).container.audioShare)
            })
        }
    }
    return onGloballyPositioned { anchor = it.boundsInWindow() }
        .combinedClickable(
            interactionSource = interaction,
            indication = if (interaction == null) Ios5PressIndication else null,
            enabled = enabled, onClick = onClick, onLongClick = { open = true },
        )
}

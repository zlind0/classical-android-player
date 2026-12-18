package com.aurora.music.ui.ebook

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import com.aurora.music.R
import com.aurora.music.ui.ios5.Ios5Sans
import com.aurora.music.ui.ios5.Ios5Tint
import com.aurora.music.ui.ios5.LocalIos5Tint

private fun matte(top: Long, bottom: Long) = Brush.verticalGradient(listOf(Color(top), Color(bottom)))

internal val shelfTint = Ios5Tint(
    primary = Color(0xff3f352e),
    secondary = Color(0xff6c6259),
    accent = Color(0xff695446),
    surface = Color(0xfff7f4ed),
    divider = Color(0xffc8bfb2),
    barTexture = R.drawable.ebook_leather,
    button = matte(0xff816e60, 0xff625146),
    active = matte(0xff514238, 0xff3c312b),
    destructive = matte(0xff995f4d, 0xff794636),
    search = matte(0xffe5dfd4, 0xffd7cfc2),
)

@Composable
internal fun EbookLibraryPage(content: @Composable ColumnScope.() -> Unit) {
    CompositionLocalProvider(LocalIos5Tint provides shelfTint) {
        ProvideTextStyle(TextStyle(fontFamily = Ios5Sans)) {
            Column(Modifier.fillMaxSize().background(Color(0xffeae4d9)), content = content)
        }
    }
}

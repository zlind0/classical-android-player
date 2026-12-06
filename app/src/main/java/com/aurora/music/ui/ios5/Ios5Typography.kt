package com.aurora.music.ui.ios5

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private fun textStyle(
    weight: FontWeight,
    size: Float,
    lineHeight: Float,
    letterSpacing: Float = 0f,
) = TextStyle(
    fontFamily = Ios5Sans,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = lineHeight.sp,
    letterSpacing = letterSpacing.sp,
)

internal val Ios5Typography = Typography(
    displayLarge = textStyle(FontWeight.Black, 40f, 46f, -0.5f),
    displayMedium = textStyle(FontWeight.Black, 32f, 38f, -0.5f),
    displaySmall = textStyle(FontWeight.Bold, 28f, 34f),
    headlineLarge = textStyle(FontWeight.Bold, 26f, 32f, -0.3f),
    headlineMedium = textStyle(FontWeight.Bold, 22f, 28f),
    headlineSmall = textStyle(FontWeight.Bold, 19f, 24f),
    titleLarge = textStyle(FontWeight.Bold, 18f, 24f),
    titleMedium = textStyle(FontWeight.Medium, 16f, 22f),
    titleSmall = textStyle(FontWeight.Medium, 14f, 20f),
    bodyLarge = textStyle(FontWeight.Normal, 16f, 24f),
    bodyMedium = textStyle(FontWeight.Normal, 14f, 20f),
    bodySmall = textStyle(FontWeight.Normal, 12f, 16f),
    labelLarge = textStyle(FontWeight.Medium, 14f, 18f),
    labelMedium = textStyle(FontWeight.Medium, 12f, 16f),
    labelSmall = textStyle(FontWeight.Medium, 11f, 14f, 0.5f),
)

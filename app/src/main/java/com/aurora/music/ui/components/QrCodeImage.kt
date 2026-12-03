package com.aurora.music.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * 用 ZXing 生成并直接画二维码，不依赖 Bitmap 或第三方图片库。
 * 内容变化时重新编码；空白内容或编码失败时不绘制。
 */
@Composable
fun QrCodeImage(
    text: String,
    modifier: Modifier = Modifier,
    size: Dp = 148.dp,
    foreground: Color = Color(0xFF1A1D22),
    background: Color = Color.White,
) {
    val matrix = remember(text) {
        if (text.isBlank()) {
            null
        } else {
            runCatching {
                QRCodeWriter().encode(
                    text,
                    BarcodeFormat.QR_CODE,
                    256,
                    256,
                    mapOf(
                        EncodeHintType.MARGIN to 2,
                        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                        EncodeHintType.CHARACTER_SET to "UTF-8",
                    ),
                )
            }.getOrNull()
        }
    }
    if (matrix == null) return
    Canvas(modifier.size(size).background(background)) {
        val modules = matrix.width
        if (modules <= 0) return@Canvas
        val cell = this.size.minDimension / modules
        for (y in 0 until modules) {
            for (x in 0 until modules) {
                if (matrix.get(x, y)) {
                    drawRect(
                        color = foreground,
                        topLeft = Offset(x * cell, y * cell),
                        size = Size(cell, cell),
                    )
                }
            }
        }
    }
}

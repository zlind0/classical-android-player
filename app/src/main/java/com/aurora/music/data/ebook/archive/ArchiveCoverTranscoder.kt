package com.aurora.music.data.ebook.archive

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import com.radzivon.bartoshyk.avif.coder.HeifCoder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * 离线压缩书库封面（AVIF）转外部 EPUB 阅读器可接受的 JPEG。
 * - 已是 JPEG/PNG：原样返回；
 * - API 31+：ImageDecoder；
 * - API 24–30：项目已有依赖 HeifCoder；
 * - API 23 或解码失败：返回 null，不阻断 EPUB 合成。
 */
object ArchiveCoverTranscoder {

    data class Result(val bytes: ByteArray, val extension: String)

    fun transcode(bytes: ByteArray?): Result? {
        if (bytes == null || bytes.isEmpty()) return null
        if (isJpeg(bytes)) return Result(bytes, "jpg")
        if (isPng(bytes)) return Result(bytes, "png")

        val bitmap = decode(bytes) ?: return null
        val out = ByteArrayOutputStream()
        val ok = runCatching {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        }.getOrDefault(false)
        runCatching { bitmap.recycle() }
        if (!ok || out.size() == 0) return null
        return Result(out.toByteArray(), "jpg")
    }

    private fun decode(bytes: ByteArray): Bitmap? = runCatching {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                ImageDecoder.decodeBitmap(source)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.N -> HeifCoder().decode(bytes)
            else -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    }.getOrNull()

    private fun isJpeg(b: ByteArray): Boolean =
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()

    private fun isPng(b: ByteArray): Boolean =
        b.size >= 8 &&
            b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte() &&
            b[4] == 0x0D.toByte() && b[5] == 0x0A.toByte() && b[6] == 0x1A.toByte() && b[7] == 0x0A.toByte()
}

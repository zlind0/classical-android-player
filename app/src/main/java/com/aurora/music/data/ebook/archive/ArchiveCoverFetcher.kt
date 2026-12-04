package com.aurora.music.data.ebook.archive

import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import com.radzivon.bartoshyk.avif.coder.HeifCoder
import okio.Buffer

/**
 * Coil Fetcher for `archive-cover://<shardId>/<coverHashHex>`.
 * Reads AVIF bytes straight from the read-only `.podbooks.db` into memory:
 * - API 31+: returns [SourceResult] so Android's native ImageDecoder decodes AVIF.
 * - API 24–30: decodes via `HeifCoder` (libavif/libdav1d) into a [BitmapDrawable].
 * - API 23: returns null so `Artwork` falls back cleanly to the default cover.
 * Zero disk cache or temp files are ever written.
 */
class ArchiveCoverFetcher(
    private val shardId: String,
    private val coverHashHex: String,
    private val manager: EbookArchiveManager,
    private val options: Options,
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val bytes = manager.loadCoverBytes(shardId, coverHashHex) ?: return null
        if (bytes.isEmpty()) return null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val buf = Buffer().write(bytes)
            return SourceResult(
                source = ImageSource(buf, options.context),
                mimeType = "image/avif",
                dataSource = DataSource.MEMORY,
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val bitmap = runCatching { HeifCoder().decode(bytes) }.getOrNull() ?: return null
            return DrawableResult(
                drawable = BitmapDrawable(options.context.resources, bitmap),
                isSampled = false,
                dataSource = DataSource.MEMORY,
            )
        }

        return null
    }

    class Factory(
        private val managerProvider: () -> EbookArchiveManager,
    ) : Fetcher.Factory<Uri> {
        override fun create(
            data: Uri,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher? {
            if (data.scheme != "archive-cover") return null
            val segments = data.pathSegments
            if (segments.size < 2) return null
            val shardId = segments[0].takeIf { it.isNotBlank() } ?: return null
            val coverHash = segments[1].takeIf { it.isNotBlank() } ?: return null
            return ArchiveCoverFetcher(shardId, coverHash, managerProvider(), options)
        }
    }
}

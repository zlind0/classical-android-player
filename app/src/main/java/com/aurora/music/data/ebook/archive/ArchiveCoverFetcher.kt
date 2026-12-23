package com.aurora.music.data.ebook.archive

import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import coil.ImageLoader
import coil.decode.DataSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.request.Options

/** Read archive AVIF covers directly from the shard without temporary files. */
class ArchiveCoverFetcher(
    private val shardId: String,
    private val coverHashHex: String,
    private val manager: EbookArchiveManager,
    private val options: Options,
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val bytes = manager.loadCoverBytes(shardId, coverHashHex) ?: return null
        val bitmap = ArchiveCoverTranscoder.decodeAvif(bytes) ?: return null
        return DrawableResult(
            drawable = BitmapDrawable(options.context.resources, bitmap),
            isSampled = false,
            dataSource = DataSource.MEMORY,
        )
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

package com.aurora.music.data.siri

internal data class SiriQueueInsert(
    val insertAt: Int,
    val replaceRemainder: Boolean,
    val remainingIds: List<String>,
)

internal fun planSiriQueueInsert(
    queue: List<String>,
    currentIndex: Int,
    requiredEnd: Int?,
    followsAlbum: Boolean,
    currentComposition: Set<String>,
    queued: List<String>,
    albumTail: List<String>,
): SiriQueueInsert {
    var insertAt = requiredEnd ?: currentIndex + 1
    if (requiredEnd == null) {
        while (insertAt < queue.size && queue[insertAt] in currentComposition) insertAt++
    }
    val remainder = if (followsAlbum) albumTail else queue.drop(insertAt)
    return SiriQueueInsert(insertAt, followsAlbum, queued + remainder)
}

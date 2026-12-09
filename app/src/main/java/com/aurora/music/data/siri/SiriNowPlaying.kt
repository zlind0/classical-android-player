package com.aurora.music.data.siri

import androidx.compose.ui.graphics.toArgb
import com.aurora.music.viewmodel.PlayerUiState
import java.util.Locale
import java.util.UUID

internal fun siriNowPlayingResult(source: String, player: PlayerUiState): Map<String, Any> {
    if (!player.hasTrack) return mapOf("has_track" to false)

    val song = player.current
    // Keep file-based IDs stable without exposing the filesystem path embedded in them.
    val trackId = if (song.id.startsWith("file:")) {
        "file:" + UUID.nameUUIDFromBytes(song.id.toByteArray())
    } else {
        song.id
    }
    val track = mapOf(
        "track_id" to trackId,
        "title" to song.title,
        "artist" to song.artist,
        "artist_id" to song.artistId,
        "album" to song.album,
        "album_id" to song.albumId,
        "composer" to song.composer,
        "genre" to song.genre,
        "disc_number" to song.discNumber,
        "track_number" to song.trackNumber,
        "duration_sec" to song.durationSec,
        "liked" to (player.isCurrentLiked || song.liked),
        "explicit" to song.explicit,
        "play_count" to song.playCount,
        "date_added_epoch_sec" to song.dateAddedSec,
        "has_artwork" to song.artworkUrl.isNotBlank(),
        "airplay_placeholder" to song.airplayPlaceholder,
        "accent_argb" to song.accent.toArgb().toUInt().toString(16).padStart(8, '0'),
        "file_extension" to song.suffix,
        "codec_mime" to song.codecMime,
        "bitrate_kbps" to song.bitrateKbps,
        "sample_rate_hz" to song.sampleRateHz,
        "bit_depth" to song.bitDepth,
        "replay_gain_track_db" to song.replayGainTrack,
        "replay_gain_album_db" to song.replayGainAlbum,
        "available" to song.available,
        "clip_start_ms" to song.clipStartMs,
        "clip_end_ms" to song.clipEndMs,
        "bpm" to player.bpm,
        "key" to player.keyName,
        "camelot" to player.camelot,
    )
    val playback = linkedMapOf<String, Any>(
        "source" to source.lowercase(Locale.ROOT),
        "is_playing" to player.isPlaying,
        "is_buffering" to player.isBuffering,
        "position_sec" to player.positionSec,
        "queue_index" to player.currentIndex,
        "queue_size" to player.queue.size,
        "shuffle" to player.shuffle,
        "repeat" to player.repeat.name.lowercase(Locale.ROOT),
        "speed" to player.speed,
        "pitch" to player.pitch,
        "match_pitch" to player.matchPitch,
    )
    player.abookId?.let { id ->
        playback["audiobook_id"] = id
        playback["audiobook_speed"] = player.abookSpeed
        playback["audiobook_gain"] = player.abookGain
    }
    return mapOf("has_track" to true, "track" to track, "playback" to playback)
}

package com.marco.mlplayer.automix

/** I due tipi di LastWave che il motore di AutoMix si aspetta. */
enum class MediaType { SONG, PODCAST_EPISODE }

data class PlayableTrack(
    val title: String,
    val artist: String,
    val album: String? = null,
    val artworkUrl: String? = null,
    val videoId: String? = null,
    val durationMs: Long? = null,
    val mediaType: MediaType = MediaType.SONG,
    val trackNumber: Int? = null,
)

package io.github.kid141252010.fantastic.data

/** Podcast IDs are catalogue resources, not music album/artist IDs. */
data class NeteasePodcast(
    val id: String,
    val name: String,
    val cover: String = "",
    val description: String = "",
    val creator: String = "",
    val programCount: Long = 0,
    val category: String = "",
)

data class NeteasePodcastSearchPage(val podcasts: List<NeteasePodcast>, val nextOffset: Int?)

data class NeteasePodcastEpisode(
    val id: String,
    val name: String,
    val description: String = "",
    val cover: String = "",
    val creator: String = "",
    val durationMs: Long = 0,
    val createTime: Long = 0,
    val serialNumber: Int = 0,
    val podcast: NeteasePodcast? = null,
    val mainSong: NeteaseSong? = null,
) {
    fun toTrack(): Track? {
        val song = mainSong ?: return null
        return song.toTrack().copy(
            title = name,
            artist = creator.ifBlank { podcast?.creator.orEmpty() },
            album = podcast?.name.orEmpty(),
            artworkTemplate = cover.ifBlank { podcast?.cover.orEmpty() }.ifBlank { null },
            durationMs = durationMs.takeIf { it > 0 } ?: song.durationMs,
            artistId = "",
            albumId = "",
            artistArtworkTemplate = null,
            albumArtist = "",
            discNumber = 0,
            trackNumber = serialNumber,
            neteaseProgramId = id,
            neteaseRadioId = podcast?.id,
        )
    }
}

data class NeteasePodcastEpisodePage(val episodes: List<NeteasePodcastEpisode>, val more: Boolean)

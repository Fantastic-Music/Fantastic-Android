package io.github.kid141252010.fantastic.data

/** One complete, owner-checked playlist. Never a substitute for an account-wide sync. */
internal class QqPlaylistSnapshot(
    private val playlist: OnlineLibraryResource,
    private val songs: List<OnlineLibraryResource>,
    private val liked: Boolean,
) {
    val mids: Set<String> = songs.mapTo(hashSetOf()) { it.remoteId }

    // Song management accepts a numeric catalog ID too; playlist writes always use MIDs.
    fun containsSong(id: String): Boolean = if (id.toLongOrNull() != null) songs.any { it.writeId == id } else id in mids

    fun mergeInto(old: OnlineLibraryAccountSnapshot): OnlineLibraryAccountSnapshot {
        require(old.account.source == Source.QQ)
        val now = System.currentTimeMillis()
        val id = playlist.remoteId
        val resources = old.resources.associateByTo(linkedMapOf()) { it.key }
        val occurrences = ArrayList<OnlinePlaylistOccurrence>(old.occurrences.size)
        val removed = hashSetOf<String>()
        for (entry in old.occurrences) {
            if (entry.playlistId != id) occurrences += entry
            else if (entry.songId !in mids) removed += entry.songId
        }
        val unreferenced = removed.toMutableSet()
        if (removed.isNotEmpty()) occurrences.forEach { unreferenced.remove(it.songId) }
        val orphanAlbums = hashSetOf<String>()
        val orphanArtists = hashSetOf<String>()
        for (mid in removed) {
            val song = resources["Song:$mid"] ?: continue
            val album = resources["Album:${song.albumId}"]
            val albumMember = song.libraryMember && album?.favorite == true && album.state == OnlineResourceState.Present
            val favorite = !liked && song.favorite
            if (liked) orphanArtists.addAll(song.artistIds)
            if (mid in unreferenced && !albumMember && !favorite) {
                resources.remove(song.key)
                if (song.albumId.isNotEmpty()) orphanAlbums += song.albumId
            } else if (liked) {
                resources[song.key] = song.copy(favorite = false, libraryMember = albumMember)
            }
        }
        val previous = resources[playlist.key]
        resources[playlist.key] = playlist.copy(observedAtMs = previous?.observedAtMs ?: now,
            favorite = playlist.favorite || previous?.favorite == true)
        for ((position, song) in songs.withIndex()) {
            occurrences += OnlinePlaylistOccurrence(id, "$id:$position", song.remoteId, position)
            val existing = resources[song.key]
            if (!liked && existing != null) continue
            val previousAlbum = existing?.takeIf { it.libraryMember }?.let { resources["Album:${it.albumId}"] }
                ?.takeIf { it.favorite && it.state == OnlineResourceState.Present }
            val updated = song.copy(
                albumId = previousAlbum?.remoteId ?: song.albumId.ifBlank { existing?.albumId.orEmpty() },
                album = previousAlbum?.title?.takeIf { it.isNotBlank() } ?: song.album.ifBlank { existing?.album.orEmpty() },
                libraryMember = previousAlbum != null,
                observedAtMs = existing?.takeIf { it.favorite || previousAlbum != null }?.observedAtMs?.takeIf { it > 0 } ?: now,
            )
            resources[song.key] = updated
            resources.addQqSongCredits(updated, now)
        }
        // Only prune derived credits of removed rows, never unrelated cards or collected albums.
        if (orphanAlbums.isNotEmpty() || orphanArtists.isNotEmpty()) {
            for (resource in resources.values) if (resource.kind == OnlineResourceKind.Song) {
                orphanAlbums.remove(resource.albumId)
                if (resource.favorite) resource.artistIds.forEach { orphanArtists.remove(it) }
            }
            for (album in orphanAlbums) {
                val card = resources["Album:$album"] ?: continue
                if (!card.favorite && !card.libraryMember) resources.remove(card.key)
            }
            for (artist in orphanArtists) resources.remove("Artist:$artist")
        }
        return old.copy(resources = resources.values.toList(), occurrences = occurrences)
    }
}

internal fun MutableMap<String, OnlineLibraryResource>.addQqSongCredits(song: OnlineLibraryResource, observedAtMs: Long = 0) {
    if (song.favorite) {
        for ((index, id) in song.artistIds.withIndex()) {
            val artist = OnlineLibraryResource(OnlineResourceKind.Artist, id, title = song.artistNames[index],
                artwork = "https://y.gtimg.cn/music/photo_new/T001R300x300M000$id.jpg", observedAtMs = observedAtMs)
            putIfAbsent(artist.key, artist)
        }
    }
    if (song.albumId.isNotEmpty() && song.album.isNotBlank()) {
        val album = OnlineLibraryResource(OnlineResourceKind.Album, song.albumId, title = song.album,
            artist = song.artist, artistId = song.artistId, artwork = song.artwork,
            artistIds = song.artistIds, artistNames = song.artistNames, observedAtMs = observedAtMs)
        putIfAbsent(album.key, album)
    }
}

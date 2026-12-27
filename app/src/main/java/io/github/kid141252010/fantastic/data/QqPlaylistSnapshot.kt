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
        val resources = old.resources.asSequence()
            .filterNot { it.kind == OnlineResourceKind.Album && !it.favorite }
            .associateByTo(linkedMapOf()) { it.key }
        val occurrences = ArrayList<OnlinePlaylistOccurrence>(old.occurrences.size)
        val removed = hashSetOf<String>()
        for (entry in old.occurrences) {
            if (entry.playlistId != id) occurrences += entry
            else if (entry.songId !in mids) removed += entry.songId
        }
        val unreferenced = removed.toMutableSet()
        if (removed.isNotEmpty()) occurrences.forEach { unreferenced.remove(it.songId) }
        val orphanArtists = hashSetOf<String>()
        for (mid in removed) {
            val song = resources["Song:$mid"] ?: continue
            // In QQ, both a like and an independently collected album confer membership.
            val member = if (liked) resources["Album:${song.albumId}"]?.favorite == true else song.libraryMember
            val favorite = !liked && song.favorite
            if (liked) orphanArtists.addAll(song.artistIds)
            if (mid in unreferenced && !member && !favorite) {
                resources.remove(song.key)
            } else if (liked) {
                resources[song.key] = song.copy(favorite = false, libraryMember = member)
            }
        }
        val previous = resources[playlist.key]
        resources[playlist.key] = playlist.copy(observedAtMs = previous?.observedAtMs ?: now,
            favorite = playlist.favorite || previous?.favorite == true)
        for ((position, song) in songs.withIndex()) {
            occurrences += OnlinePlaylistOccurrence(id, "$id:$position", song.remoteId, position)
            val existing = resources[song.key]
            if (!liked && existing != null) continue
            resources[song.key] = song.copy(observedAtMs = existing?.observedAtMs ?: now)
            resources.addQqLikedArtists(song, now)
        }
        if (orphanArtists.isNotEmpty()) {
            for (resource in resources.values) if (resource.kind == OnlineResourceKind.Song) {
                if (resource.favorite) resource.artistIds.forEach { orphanArtists.remove(it) }
            }
            for (artist in orphanArtists) resources.remove("Artist:$artist")
        }
        return old.copy(resources = resources.values.toList(), occurrences = occurrences)
    }
}

internal fun MutableMap<String, OnlineLibraryResource>.addQqLikedArtists(song: OnlineLibraryResource, observedAtMs: Long = 0) {
    if (!song.favorite) return
    for ((index, id) in song.artistIds.withIndex()) {
        val artist = OnlineLibraryResource(OnlineResourceKind.Artist, id, title = song.artistNames[index],
            artwork = "https://y.gtimg.cn/music/photo_new/T001R300x300M000$id.jpg", observedAtMs = observedAtMs)
        putIfAbsent(artist.key, artist)
    }
}

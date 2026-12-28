package io.github.kid141252010.fantastic.data

import io.github.kid141252010.fantastic.FantasticApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** Read-only projection of local entries and cached account-scoped platform libraries. */
internal class LibraryDisplay(app: FantasticApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val snapshot = combine(app.library.snapshot, app.onlineLibraryStore.snapshot,
        app.appleRuntime.state, app.providerAccounts.summaries, app.prefs.addPlaylistSongsState) { local, online, _, _, addPlaylistSongs ->
        val entries = LinkedHashMap<LibraryKey, LibraryEntry>()
        val playlists = LinkedHashMap<String, LibraryPlaylist>()
        val localSources = Source.entries.filterTo(hashSetOf(), app::canSaveLocally)
        local.items.forEach { if (it.key.source in localSources) entries[it.key] = it }
        if (localSources.isNotEmpty()) local.playlists.forEach { playlist ->
            val tracks = playlist.tracks.filter { it.hit.source in localSources }
            if (tracks.isNotEmpty() || playlist.tracks.isEmpty()) {
                playlists[playlist.id] = if (tracks.size == playlist.tracks.size) playlist else playlist.copy(tracks = tracks)
                if (addPlaylistSongs) tracks.forEach { member ->
                    if (member.hit.kind == "song") {
                        val key = LibraryKey(member.hit.source, "song", member.hit.id)
                        entries.putIfAbsent(key, LibraryEntry(member.hit, member.addedAt, playlistOnly = member.hit.source == Source.QQ))
                    }
                }
            }
        }

        for (source in Source.entries) {
            val account = app.onlineLibraryAdapter(source).currentAccount() ?: continue
            val stored = online.accounts.firstOrNull { it.account == account }
                ?: online.accounts.firstOrNull { it.account.sameAccount(account) }
                ?: continue
            val projection = stored.project(addPlaylistSongs)
            val songsByRemoteId = projection.songs.asSequence()
                .associateBy { it.remoteId }

            // QQ songs and the albums derived from them share templates. CatalogHit needs a URL;
            // leave the mirror and Track templates intact for playback at other sizes.
            val qqCovers = if (source == Source.QQ) HashMap<String, String>() else null
            fun OnlineLibraryResource.displayArtwork(): String? {
                val url = artwork ?: return null
                if (qqCovers == null || '{' !in url) return url
                return qqCovers.getOrPut(url) { url.replace("{w}", "500").replace("{h}", "500") }
            }

            for (resource in projection.resources) {
                val kind = when (resource.kind) {
                    OnlineResourceKind.Song -> "song"
                    OnlineResourceKind.Album -> "album"
                    OnlineResourceKind.Artist -> "artist"
                    OnlineResourceKind.Playlist -> continue
                }
                val id = if (source == Source.Apple) resource.catalogId else resource.catalogId ?: resource.remoteId
                if (id == null || !validCatalogId(source, kind, id)) continue
                val track = resource.toTrack(account)
                if (kind == "song" && track == null) continue
                val key = LibraryKey(source, kind, id)
                // A playlist and a library entry can carry different Apple IDs for the same catalog song.
                entries[key] = LibraryEntry(
                    CatalogHit(source, kind, id, resource.title, resource.artist, resource.displayArtwork(), track = track,
                        contentRating = resource.contentRating,
                        country = resource.country.normalizedAppleCountry() ?: account.storefront.normalizedAppleCountry()),
                    resource.observedAtMs,
                    favoriteAt = when {
                        resource.favorite -> resource.observedAtMs.takeIf { it > 0 } ?: System.currentTimeMillis()
                        else -> entries[key]?.favoriteAt ?: 0L
                    },
                    playlistOnly = resource.remoteId in projection.qqPlaylistOnlySongIds,
                )
            }

            projection.resources.asSequence().filter { it.kind == OnlineResourceKind.Playlist }.forEach { playlist ->
                val playlistTracks = projection.occurrences.asSequence()
                    .filter { it.playlistId == playlist.remoteId }
                    .sortedBy { it.position }
                    .mapNotNull { occurrence ->
                        val song = songsByRemoteId[occurrence.songId] ?: return@mapNotNull null
                        val playable = song.toTrack(account)
                        val id = playable?.id ?: (if (source == Source.Apple) song.catalogId else song.catalogId ?: song.remoteId)
                        if (id == null || !validCatalogId(source, "song", id)) return@mapNotNull null
                        val hit = CatalogHit(source, "song", id, song.title, song.artist, song.displayArtwork(),
                            track = playable, contentRating = song.contentRating,
                            country = song.country.normalizedAppleCountry() ?: account.storefront.normalizedAppleCountry())
                        LibraryPlaylistTrack(
                            uid = "${source.mediaPrefix}:${account.accountId}:${playlist.remoteId}:${occurrence.occurrenceId}",
                            addedAt = occurrence.addedAtMs.takeIf { it > 0 } ?: playlist.observedAtMs,
                            hit = hit,
                        )
                    }.toList()
                val id = "online.${source.mediaPrefix}.${account.accountId}.${playlist.remoteId}"
                playlists[id] = LibraryPlaylist(
                    id = id,
                    name = playlist.title,
                    description = "",
                    folderId = "",
                    favoriteAt = if (playlist.favorite) playlist.observedAtMs.takeIf { it > 0 } ?: System.currentTimeMillis() else 0,
                    createdAt = playlist.observedAtMs,
                    updatedAt = playlist.observedAtMs,
                    tracks = playlistTracks,
                    source = source,
                    accountId = account.accountId,
                    remoteId = playlist.remoteId,
                )
            }
        }
        local.copy(items = entries.values.toList(), playlists = playlists.values.toList(),
            folders = if (localSources.isEmpty()) emptyList() else local.folders)
    }.stateIn(scope, SharingStarted.Eagerly, MusicLibrarySnapshot())
}

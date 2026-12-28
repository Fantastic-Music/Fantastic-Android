package io.github.kid141252010.fantastic.data

import android.util.Log
import io.github.kid141252010.fantastic.FantasticApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

data class LibraryAlbumMetadata(
    val source: Source,
    val albumId: String,
    val albumArtist: String,
    val tracks: List<Track>,
    val trackCount: Int?,
    val country: String? = null,
    val artists: List<CatalogHit>? = null,
)

internal fun LibraryAlbumMetadata.matchesAlbum(source: Source, albumId: String, country: String?): Boolean =
    this.source == source && this.albumId == albumId && (source != Source.Apple || country != null && this.country == country)

private fun LibraryAlbumMetadata.needsQqAlbumOrder(): Boolean =
    source == Source.QQ && tracks.any { it.trackNumber <= 0 || it.discNumber <= 0 }

private fun Track.fillQqAlbumOrder(reference: Track): Track {
    val disc = discNumber.takeIf { it > 0 } ?: reference.discNumber
    val number = trackNumber.takeIf { it > 0 } ?: reference.trackNumber
    return if (disc == discNumber && number == trackNumber) this else copy(discNumber = disc, trackNumber = number)
}

/** Missing disc/track numbers are optional and must not prevent a complete album from opening. */
internal suspend fun FantasticApp.completeQqAlbumOrder(albumId: String, tracks: List<Track>): List<Track> {
    if (tracks.none { it.trackNumber <= 0 || it.discNumber <= 0 }) return tracks
    val server = prefs.serverState.value
    val account = qqAccount.currentAccount()
    fun requireCurrent() {
        if (prefs.serverState.value != server || qqAccount.currentAccount() != account) {
            throw CancellationException(BackendText.catalogServerChanged)
        }
    }
    val state = library.snapshot.first { !it.loading }
    requireCurrent()
    val references = HashMap<String, Track>()
    fun rememberOrder(track: Track) {
        if (track.source != Source.QQ || track.albumId != albumId || track.trackNumber <= 0 && track.discNumber <= 0) return
        val old = references[track.id]
        references[track.id] = old?.fillQqAlbumOrder(track) ?: track
    }
    state.albumMetadata.firstOrNull { it.source == Source.QQ && it.albumId == albumId }?.tracks?.forEach(::rememberOrder)
    state.items.forEach { entry ->
        if (entry.hit.source == Source.QQ) {
            if (entry.hit.kind == "song") entry.hit.track?.let(::rememberOrder)
            else if (entry.hit.kind == "album" && entry.hit.id == albumId) entry.albumTracks.forEach(::rememberOrder)
        }
    }
    val resolved = tracks.toMutableList()
    for (index in resolved.indices) references[resolved[index].id]?.let { resolved[index] = resolved[index].fillQqAlbumOrder(it) }
    if (resolved.none { it.trackNumber <= 0 || it.discNumber <= 0 }) return resolved
    // A fixed worker count bounds both requests and coroutines for large albums.
    coroutineScope {
        List(minOf(4, resolved.size)) { worker ->
            async {
                for (index in worker until resolved.size step 4) {
                    val track = resolved[index]
                    if (track.trackNumber > 0 && track.discNumber > 0) continue
                    requireCurrent()
                    val details = lookupLibraryMetadata(track) { qq.songTrack(track.id) } ?: continue
                    if (details.id == track.id && details.albumId == albumId) resolved[index] = track.fillQqAlbumOrder(details)
                }
            }
        }.awaitAll()
    }
    requireCurrent()
    return resolved
}

private fun FantasticApp.albumRequestCountry(source: Source, country: String?): String? = if (source == Source.Apple) {
    country.normalizedAppleCountry() ?: prefs.storefront.normalizedAppleCountry()
        ?: throw IllegalArgumentException(BackendText.appleCountryMissing)
} else null

private fun validAlbumArtistId(source: Source, id: String): Boolean =
    id.isNotBlank() && id != "0" && validCatalogId(source, "artist", id)

internal fun AppleCatalogResource.albumArtistHits(fallbackCountry: String?): List<CatalogHit> {
    val artists = relationships["artists"]?.data.orEmpty()
    fun valid(artist: AppleCatalogResource): Boolean = artist.type == "artists" && validAlbumArtistId(Source.Apple, artist.id)
    if (artists.firstOrNull()?.let(::valid) != true) return emptyList()
    val albumCountry = catalogCountry(fallbackCountry)
    return artists.asSequence().filter(::valid).distinctBy { it.id }.map { artist ->
        CatalogHit(Source.Apple, "artist", artist.id, artist.name.ifBlank { artist.id }, artwork = artist.artworkUrl(160),
            country = artist.catalogCountry(null) ?: albumCountry)
    }.toList()
}

internal fun albumArtistHits(source: Source, artists: List<NeteaseArtistCredit>): List<CatalogHit> {
    if (artists.firstOrNull()?.let { validAlbumArtistId(source, it.mid) } != true) return emptyList()
    return artists.asSequence().filter { validAlbumArtistId(source, it.mid) }.distinctBy { it.mid }.map { artist ->
        CatalogHit(source, "artist", artist.mid, artist.name.ifBlank { artist.mid }, artwork = artist.avatar.takeIf { it.isNotBlank() }
            ?.replace("{w}", "500")?.replace("{h}", "500")?.replace("{c}", "bb")?.replace("{f}", "jpg"))
    }.toList()
}

private suspend fun FantasticApp.loadLibraryAlbumMetadata(
    source: Source, albumId: String, requestCountry: String?,
): LibraryAlbumMetadata = when (source) {
    Source.Apple -> {
        val album = apple.entity(AppleCatalogApi.Entity.Album, albumId, storefront = requestCountry!!,
            params = mapOf("include" to "tracks,artists,record-labels"))
        require(album.id == albumId && album.type == "albums") { BackendText.albumWrong }
        val albumCountry = album.catalogCountry(requestCountry)
        require(albumCountry == requestCountry) { BackendText.albumCountryWrong }
        val resources = album.relationships["tracks"]?.data.orEmpty().toMutableList()
        var next = album.relationships["tracks"]?.next?.takeIf { it.isNotBlank() }
        val visited = mutableSetOf<String>()
        while (next != null) {
            check(visited.add(next)) { BackendText.albumPageRepeated }
            val page = apple.trackPage(next)
            val following = page.next?.takeIf { it.isNotBlank() }
            check(following !in visited) { BackendText.albumPageStalled }
            resources += page.data
            next = following
        }
        val tracks = resources.mapNotNull { it.toTrack(albumCountry) }.filter { it.albumId.isBlank() || it.albumId == albumId }.map { song ->
            song.copy(albumId = albumId, album = song.album.ifBlank { album.name },
                albumCountry = if (song.albumId == albumId && song.albumId != "0") song.albumCountry ?: album.catalogCountry(null)
                    else album.catalogCountry(null),
                albumContentRating = album.contentRating ?: song.albumContentRating,
                artist = song.artist.ifBlank { album.artist }, albumArtist = song.albumArtist.ifBlank { album.artist },
                artworkTemplate = song.artworkTemplate ?: (album.artwork?.get("url") as? JsonPrimitive)?.contentOrNull?.replace("{c}", "bb"))
        }
        LibraryAlbumMetadata(source, albumId, album.artist, tracks,
            (album.attributes["trackCount"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 0..100_000 }, albumCountry,
            album.albumArtistHits(requestCountry))
    }
    Source.QQ -> {
        val route = CatalogRoute()
        val first = qq.album(albumId, route)
        val album = first.album
        val artist = album.artists.joinToString(" / ") { it.name }
        val tracks = if (first.tracks.size.toLong() == first.total) first.tracks else buildList {
            addAll(first.tracks)
            while (size < first.total) addAll(qq.albumTracksPage(album, size, route))
        }
        LibraryAlbumMetadata(source, albumId, artist, completeQqAlbumOrder(albumId, tracks), first.total.libraryTrackCount(tracks.size),
            artists = albumArtistHits(source, album.artists))
    }
    Source.Netease -> {
        val response = netease.album(albumId)
        require(response.album.mid == albumId) { BackendText.albumWrong }
        val tracks = response.toLibraryTracks(albumId).filter { it.albumId == albumId }
        require(response.album.size == null || response.album.size == tracks.size.toLong()) { BackendText.albumTracksMismatch }
        LibraryAlbumMetadata(source, albumId, response.album.artists.joinToString(" / ") { it.name }, tracks,
            response.album.size.libraryTrackCount(response.songs.size), artists = albumArtistHits(source, response.album.artists))
    }
}

/** Explicit whole-album saves must not use the member-filtered reference cache. */
internal suspend fun FantasticApp.libraryAlbumForSave(hit: CatalogHit): LibraryAlbumMetadata {
    require(hit.kind == "album" && hit.id.isNotBlank() && hit.id != "0" && validCatalogId(hit.source, "album", hit.id)) {
        BackendText.albumIdMissing
    }
    val requestCountry = albumRequestCountry(hit.source, hit.country)
    return withContext(Dispatchers.IO) { loadLibraryAlbumMetadata(hit.source, hit.id, requestCountry) }
}

/** A complete provider response is reference metadata, never a request to add its members. */
internal suspend fun FantasticApp.libraryAlbumMetadata(source: Source, albumId: String, country: String?): LibraryAlbumMetadata = withContext(Dispatchers.IO) {
    require(albumId.isNotBlank() && albumId != "0") { BackendText.albumIdMissing }
    val requestCountry = albumRequestCountry(source, country)
    library.albumMetadataMutex.withLock {
        var expectedRevision: Long
        var loaded: LibraryAlbumMetadata
        do {
            val state = library.snapshot.first { !it.loading }
            val cached = state.albumMetadata.firstOrNull { it.matchesAlbum(source, albumId, requestCountry) }
            if (cached != null && !cached.needsQqAlbumOrder()) return@withLock cached
            expectedRevision = state.albumMetadataRevision(source, albumId)
            loaded = if (cached != null) cached.copy(tracks = completeQqAlbumOrder(albumId, cached.tracks))
                else loadLibraryAlbumMetadata(source, albumId, requestCountry)
            if (library.recordAlbumMetadata(loaded, expectedRevision)) {
                library.snapshot.first { current ->
                    current.albumMetadataRevision(source, albumId) != expectedRevision || current.albumMetadata.any {
                        it.matchesAlbum(source, albumId, requestCountry) && it.trackCount == loaded.trackCount
                    }
                }
            }
        } while (library.snapshot.value.albumMetadataRevision(source, albumId) != expectedRevision)
        loaded
    }
}

/** Older reference records acquire identities only when the album artist is requested. */
internal suspend fun FantasticApp.libraryAlbumArtists(source: Source, albumId: String, country: String?): List<CatalogHit> = withContext(Dispatchers.IO) {
    require(albumId.isNotBlank() && albumId != "0" && validCatalogId(source, "album", albumId)) { BackendText.albumIdMissing }
    val requestCountry = albumRequestCountry(source, country)
    library.albumMetadataMutex.withLock {
        val state = library.snapshot.first { !it.loading }
        state.albumMetadata.firstOrNull { it.matchesAlbum(source, albumId, requestCountry) }?.artists?.let { return@withLock it }
        val expectedRevision = state.albumMetadataRevision(source, albumId)
        val artists = when (source) {
            Source.Apple -> {
                val album = apple.entity(AppleCatalogApi.Entity.Album, albumId, storefront = requestCountry!!,
                    params = mapOf("include" to "artists"))
                require(album.id == albumId && album.type == "albums") { BackendText.albumWrong }
                require(album.catalogCountry(requestCountry) == requestCountry) { BackendText.albumCountryWrong }
                album.albumArtistHits(requestCountry)
            }
            Source.QQ -> {
                val album = qq.album(albumId).album
                albumArtistHits(source, album.artists)
            }
            Source.Netease -> {
                val album = netease.album(albumId).album
                require(album.mid == albumId) { BackendText.albumWrong }
                albumArtistHits(source, album.artists)
            }
        }
        if (library.snapshot.value.albumMetadataRevision(source, albumId) != expectedRevision) throw CancellationException("专辑资料库版本已变化")
        if (library.recordAlbumArtists(source, albumId, requestCountry, artists, expectedRevision)) {
            library.snapshot.first { current ->
                current.albumMetadataRevision(source, albumId) != expectedRevision || current.albumMetadata.any {
                    it.matchesAlbum(source, albumId, requestCountry) && it.artists != null
                }
            }
        }
        if (library.snapshot.value.albumMetadataRevision(source, albumId) != expectedRevision) throw CancellationException("专辑资料库版本已变化")
        artists
    }
}

/** The server preserves whole-album array order; it does not expose Netease disc numbers. */
internal fun NeteaseAlbumPage.toLibraryTracks(expectedAlbumId: String): List<Track> {
    require(expectedAlbumId.isNotBlank() && expectedAlbumId != "0" && album.mid == expectedAlbumId) { BackendText.albumWrong }
    val complete = album.size == songs.size.toLong()
    val occurrences = songs.groupingBy { it.id }.eachCount()
    val artist = album.artists.joinToString(" / ") { it.name }
    return songs.mapIndexed { index, song ->
        val track = song.toTrack()
        if (track.albumId.isNotBlank() && track.albumId != expectedAlbumId) track else track.copy(
            albumId = expectedAlbumId,
            album = track.album.ifBlank { album.name },
            artist = track.artist.ifBlank { artist },
            albumArtist = track.albumArtist.ifBlank { artist },
            artworkTemplate = track.artworkTemplate ?: album.cover.ifBlank { null },
            trackNumber = track.trackNumber.takeIf { it > 0 } ?: if (complete && track.id.isNotBlank() && occurrences[track.id] == 1) index + 1 else 0,
        )
    }
}

internal fun Long?.libraryTrackCount(returned: Int): Int? =
    this?.takeIf { it in 0..100_000L && (it != 0L || returned == 0) }?.toInt()

/** Preserve input positives and accept order only from the same source, song and album. */
internal suspend fun FantasticApp.librarySongHit(hit: CatalogHit, albumMetadata: LibraryAlbumMetadata? = null): CatalogHit {
    var track = hit.track ?: return hit
    if (hit.kind != "song" || hit.source != track.source || hit.id != track.id) return hit
    track = track.copy(country = if (track.source == Source.Apple) track.country.normalizedAppleCountry() ?: hit.country.normalizedAppleCountry() else null)

    fun applyAlbum(metadata: LibraryAlbumMetadata?) {
        if (metadata == null || metadata.source != track.source || metadata.albumId != track.albumId || track.albumId.isBlank() || track.albumId == "0" || !compatibleLibraryCountries(track.country, metadata.country)) return
        val reference = metadata.tracks.firstOrNull { it.source == track.source && it.albumId == track.albumId && it.id == track.id && compatibleLibraryCountries(track.country, it.country) } ?: return
        track = track.copy(
            album = track.album.ifBlank { reference.album },
            albumArtist = track.albumArtist.ifBlank { reference.albumArtist.ifBlank { metadata.albumArtist } },
            discNumber = track.discNumber.takeIf { it > 0 } ?: reference.discNumber,
            trackNumber = track.trackNumber.takeIf { it > 0 } ?: reference.trackNumber,
            contentRating = track.contentRating ?: reference.contentRating,
            albumContentRating = track.albumContentRating ?: reference.albumContentRating,
            country = track.country ?: reference.country,
        ).fillRelationCountriesFrom(reference)
    }

    applyAlbum(albumMetadata)
    val knownAlbum = track.albumId.isNotBlank() && track.albumId != "0"
    val knownOrder = track.trackNumber > 0 && (track.source == Source.Netease || track.discNumber > 0)
    if (track.albumArtist.isNotBlank() && knownAlbum && knownOrder && (track.source != Source.Apple || track.country != null)) {
        return hit.copy(track = track, country = track.country, contentRating = track.contentRating ?: hit.contentRating)
    }

    val details = if (track.source != Source.Netease || !knownAlbum) songMetadata(track, prefs.storefront) else null
    val albumId = track.albumId.takeUnless { it.isBlank() || it == "0" }
        ?: details?.albumId?.takeUnless { it.isBlank() || it == "0" }.orEmpty()
    val sameAlbum = details?.takeIf { albumId.isNotBlank() && albumId != "0" && it.albumId == albumId }
    track = track.copy(
        album = track.album.ifBlank { sameAlbum?.album.orEmpty() },
        albumId = albumId,
        albumCountry = if (track.albumId == albumId) track.albumCountry else details?.albumCountry,
        albumArtist = track.albumArtist.ifBlank { sameAlbum?.albumArtist.orEmpty() },
        discNumber = track.discNumber.takeIf { it > 0 } ?: sameAlbum?.discNumber ?: 0,
        trackNumber = track.trackNumber.takeIf { it > 0 } ?: sameAlbum?.trackNumber ?: 0,
        contentRating = track.contentRating ?: details?.contentRating,
        albumContentRating = track.albumContentRating ?: sameAlbum?.albumContentRating,
        country = details?.country ?: track.country,
    ).let { merged -> details?.let(merged::fillRelationCountriesFrom) ?: merged }
    val metadata = albumMetadata?.takeIf { it.source == track.source && it.albumId == albumId }
        ?: if (albumId.isNotBlank() && (track.albumArtist.isBlank() || (track.source == Source.Netease && track.trackNumber <= 0))) {
            lookupLibraryMetadata(track) { libraryAlbumMetadata(track.source, albumId, track.country) }
        } else null
    applyAlbum(metadata)
    return hit.copy(track = track, country = track.country, contentRating = track.contentRating ?: hit.contentRating)
}

internal suspend fun FantasticApp.songMetadata(track: Track, storefront: String): Track? = lookupLibraryMetadata(track) {
    when (track.source) {
        Source.Apple -> {
            val country = track.country.normalizedAppleCountry() ?: storefront
            apple.entity(AppleCatalogApi.Entity.Song, track.id, storefront = country,
                params = mapOf("include" to "albums,artists")).toTrack(country)
        }
        Source.QQ -> qq.songTrack(track.id)
        Source.Netease -> netease.song(track.id).song.toTrack()
    }
}?.takeIf { it.id == track.id && it.source == track.source && compatibleLibraryCountries(track.country, it.country) }

/** The download worker can reuse an album response, but must not save it as library membership. */
internal suspend fun FantasticApp.downloadAlbumMetadata(track: Track): LibraryAlbumMetadata? = lookupLibraryMetadata(track) {
    val id = track.albumId
    when (track.source) {
        Source.Apple -> null
        Source.QQ -> {
            // The first page includes album credits. Missing orders outside it use the single-song route.
            val page = qq.album(id)
            LibraryAlbumMetadata(track.source, id, page.album.artists.joinToString(" / ") { it.name }, page.tracks,
                page.total.libraryTrackCount(page.tracks.size))
        }
        Source.Netease -> loadLibraryAlbumMetadata(track.source, id, null)
    }
}

private suspend fun <T> lookupLibraryMetadata(track: Track, lookup: suspend () -> T): T? = try {
    lookup()
} catch (cancel: CancellationException) {
    throw cancel
} catch (error: Exception) {
    Log.w("FantasticCatalog", "${track.source} library metadata lookup failed: ${error.javaClass.simpleName}")
    null
}

internal fun compatibleLibraryCountries(first: String?, second: String?): Boolean =
    first.normalizedAppleCountry() == null || second.normalizedAppleCountry() == null || first.normalizedAppleCountry() == second.normalizedAppleCountry()

package io.github.kid141252010.fantastic.playback

import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.data.FantasticServerConfig
import io.github.kid141252010.fantastic.data.LibraryAlbumMetadata
import io.github.kid141252010.fantastic.data.OnlineAccountKey
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.compatibleLibraryCountries
import io.github.kid141252010.fantastic.data.downloadAlbumMetadata
import io.github.kid141252010.fantastic.data.matchesAlbum
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.songMetadata
import io.github.kid141252010.fantastic.data.validCatalogId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Track.hasAlbumId: Boolean
    get() = albumId.isNotBlank() && albumId != "0" && validCatalogId(source, "album", albumId)

private val Track.missingOrder: Boolean
    get() = trackNumber <= 0 || source != Source.Netease && discNumber <= 0

// No rating is a normal catalog result, not a reason to issue another request.
internal val Track.needsDownloadMetadata: Boolean
    get() = missingOrder || album.isBlank() || albumArtist.isBlank() || !hasAlbumId

/** Fill gaps only. Never rebind a file to another provider, account, storefront or edition. */
internal fun Track.fillDownloadMetadata(reference: Track): Track {
    if (this === reference || source != reference.source || id != reference.id ||
        !compatibleLibraryCountries(country, reference.country) || !compatibleLibraryCountries(albumCountry, reference.albumCountry) ||
        providerAccountId != null && reference.providerAccountId != null && providerAccountId != reference.providerAccountId) return this
    val known = hasAlbumId
    val supplied = reference.hasAlbumId
    if (known && supplied) {
        if (albumId != reference.albumId) return this
    } else if (album.isNotBlank() && reference.album.isNotBlank() && album != reference.album) return this

    val nextAlbumId = if (!known && supplied) reference.albumId else albumId
    val nextAlbum = album.ifBlank { reference.album }
    val nextArtist = albumArtist.ifBlank { reference.albumArtist }
    val nextDisc = if (discNumber <= 0 && reference.discNumber > 0) reference.discNumber else discNumber
    val nextNumber = if (trackNumber <= 0 && reference.trackNumber > 0) reference.trackNumber else trackNumber
    val rating = contentRating ?: reference.contentRating
    val albumRating = albumContentRating ?: reference.albumContentRating
    if (albumId == nextAlbumId && album == nextAlbum && albumArtist == nextArtist && discNumber == nextDisc &&
        trackNumber == nextNumber && contentRating == rating && albumContentRating == albumRating) return this
    return copy(albumId = nextAlbumId, album = nextAlbum, albumArtist = nextArtist,
        albumCountry = albumCountry ?: reference.albumCountry.takeIf { supplied },
        discNumber = nextDisc, trackNumber = nextNumber, contentRating = rating, albumContentRating = albumRating)
}

/** One optional lookup lane per download batch. Never writes catalog references into the library. */
internal class DownloadMetadata(private val app: FantasticApp) {
    private val albumLock = Mutex()
    private var lastAlbum: LibraryAlbumMetadata? = null
    private var lastAccount: OnlineAccountKey? = null
    private var lastServer: FantasticServerConfig? = null

    suspend fun resolve(input: Track, selection: OfflineDownloadSelection): Track {
        val source = input.source
        val country = if (source == Source.Apple) input.country.normalizedAppleCountry() ?: selection.storefront else null
        var track = input
        fun applyAlbum(album: LibraryAlbumMetadata) {
            val song = album.tracks.firstOrNull { it.id == input.id && it.albumId == album.albumId && it.source == source }
            if (song != null) track = track.fillDownloadMetadata(song)
            if (track.albumArtist.isBlank() && album.albumArtist.isNotBlank()) track = track.copy(albumArtist = album.albumArtist)
        }
        if (input.hasAlbumId) {
            app.library.snapshot.value.albumMetadata.firstOrNull { it.matchesAlbum(source, input.albumId, country) }?.let(::applyAlbum)
            if (!track.needsDownloadMetadata) return track
        }
        if (source == Source.Apple) {
            val reference = app.songMetadata(track, selection.storefront) ?: return track
            return if (compatibleLibraryCountries(country, reference.country)) track.fillDownloadMetadata(reference) else track
        }

        val provider = app.onlineLibraryAdapter(source)
        val account = provider.currentAccount()
        if (track.providerAccountId != null && track.providerAccountId != account?.accountId) return track
        fun current() = provider.currentAccount() == account && app.prefs.serverState.value == selection.server
        if (!current()) return track
        val lookupSongFirst = !track.hasAlbumId
        if (lookupSongFirst) app.songMetadata(track, selection.storefront)?.let { track = track.fillDownloadMetadata(it) }
        if (track.hasAlbumId && (track.albumArtist.isBlank() || track.album.isBlank() || source == Source.Netease && track.missingOrder)) {
            albumLock.withLock {
                if (!current()) return input
                val cached = lastAlbum?.takeIf { lastAccount == account && lastServer == selection.server && it.matchesAlbum(source, track.albumId, null) }
                val album = cached ?: app.downloadAlbumMetadata(track)?.also {
                    lastAlbum = it
                    lastAccount = account
                    lastServer = selection.server
                }
                if (album != null) applyAlbum(album)
            }
        }
        if (!lookupSongFirst && track.missingOrder && current()) {
            app.songMetadata(track, selection.storefront)?.let { track = track.fillDownloadMetadata(it) }
        }
        return if (current()) track else input
    }
}

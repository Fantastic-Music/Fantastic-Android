package io.github.kid141252010.fantastic.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import io.github.kid141252010.fantastic.data.ContentRating
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.normalizedAppleCountry
import io.github.kid141252010.fantastic.data.validCatalogId

internal const val KEY_ID = "fantastic.id"
internal const val KEY_SOURCE = "fantastic.source"
internal const val KEY_DURATION_MS = "fantastic.durationMs"
internal const val KEY_ARTIST_ID = "fantastic.artistId"
internal const val KEY_ALBUM_ID = "fantastic.albumId"
internal const val KEY_ARTWORK_TEMPLATE = "fantastic.artworkTemplate"
internal const val KEY_ARTIST_ARTWORK_TEMPLATE = "fantastic.artistArtworkTemplate"
internal const val KEY_ALBUM_ARTIST = "fantastic.albumArtist"
internal const val KEY_DISC_NUMBER = "fantastic.discNumber"
internal const val KEY_TRACK_NUMBER = "fantastic.trackNumber"
private const val KEY_CONTENT_RATING = "fantastic.contentRating"
private const val KEY_ALBUM_CONTENT_RATING = "fantastic.albumContentRating"
internal const val KEY_QUALITY = "fantastic.quality"
internal const val KEY_PLAYBACK_MESSAGE = "fantastic.playbackMessage"
internal const val KEY_SHUFFLE_START = "fantastic.shuffleStart"
internal const val KEY_QUEUE_INSERTION = "fantastic.queueInsertion"
internal const val KEY_QUEUE_SECTION = "fantastic.queueSection"
internal const val KEY_OCCURRENCE = "fantastic.occurrence"
internal const val KEY_COUNTRY = "fantastic.country"
internal const val KEY_ARTIST_COUNTRY = "fantastic.artistCountry"
internal const val KEY_ALBUM_COUNTRY = "fantastic.albumCountry"
internal const val KEY_PROVIDER_ACCOUNT_ID = "fantastic.providerAccountId"
internal const val KEY_OFFLINE_DOWNLOAD_FILE_ID = "fantastic.offlineDownloadFileId"
private const val KEY_NETEASE_RADIO_ID = "fantastic.neteaseRadioId"
private const val NETEASE_PROGRAM_PREFIX = "ncm:program:"

internal val Track.mediaId get() = if (source == Source.Netease && neteaseProgramId != null)
    "$NETEASE_PROGRAM_PREFIX$neteaseProgramId" else "${source.mediaPrefix}:$id"

internal fun Track.toQueueItem(
    quality: String? = null,
    shuffleStart: Boolean? = null,
    occurrence: Int? = null,
    queueInsertion: QueueInsertion? = null,
    offlineDownloadFileId: String? = null,
): MediaItem = MediaItem.Builder().setMediaId(mediaId).setMediaMetadata(MediaMetadata.Builder()
    .setTitle(title).setArtist(artist).setAlbumTitle(album)
    .setArtworkUri(artwork(600)?.let(Uri::parse))
    .setExtras(Bundle().apply {
        putString(KEY_ID, id)
        putString(KEY_SOURCE, source.name)
        putLong(KEY_DURATION_MS, durationMs)
        putString(KEY_ARTIST_ID, artistId)
        putString(KEY_ALBUM_ID, albumId)
        putString(KEY_ARTWORK_TEMPLATE, artworkTemplate.orEmpty())
        putString(KEY_ARTIST_ARTWORK_TEMPLATE, artistArtworkTemplate.orEmpty())
        putString(KEY_ALBUM_ARTIST, albumArtist)
        putInt(KEY_DISC_NUMBER, discNumber)
        putInt(KEY_TRACK_NUMBER, trackNumber)
        contentRating?.let { putString(KEY_CONTENT_RATING, it.name) }
        albumContentRating?.let { putString(KEY_ALBUM_CONTENT_RATING, it.name) }
        if (source == Source.Apple) country.normalizedAppleCountry()?.let { putString(KEY_COUNTRY, it) }
        if (source == Source.Apple && artistId != "0" && validCatalogId(source, "artist", artistId))
            artistCountry.normalizedAppleCountry()?.let { putString(KEY_ARTIST_COUNTRY, it) }
        if (source == Source.Apple && albumId != "0" && validCatalogId(source, "album", albumId))
            albumCountry.normalizedAppleCountry()?.let { putString(KEY_ALBUM_COUNTRY, it) }
        providerAccountId?.takeIf { source != Source.Apple && it.isNotBlank() }?.let { putString(KEY_PROVIDER_ACCOUNT_ID, it) }
        neteaseRadioId?.let { putString(KEY_NETEASE_RADIO_ID, it) }
        if (quality != null) putString(KEY_QUALITY, quality)
        if (shuffleStart != null) putBoolean(KEY_SHUFFLE_START, shuffleStart)
        if (occurrence != null) putInt(KEY_OCCURRENCE, occurrence)
        queueInsertion?.let { putString(KEY_QUEUE_INSERTION, it.mediaValue) }
        offlineDownloadFileId?.let { putString(KEY_OFFLINE_DOWNLOAD_FILE_ID, it) }
    }).build()).build()

internal fun MediaItem.toTrack(): Track? {
    val extras = mediaMetadata.extras
    val source = Source.entries.firstOrNull { mediaId.startsWith("${it.mediaPrefix}:") } ?: return null
    val programId = mediaId.takeIf { it.startsWith(NETEASE_PROGRAM_PREFIX) }
        ?.removePrefix(NETEASE_PROGRAM_PREFIX)
    if (programId != null && !source.validSongId(programId)) return null
    val id = if (programId == null) mediaId.substringAfter(':') else extras?.getString(KEY_ID) ?: return null
    if (!source.validSongId(id)) return null
    val artwork = extras?.getString(KEY_ARTWORK_TEMPLATE)?.takeIf { it.isNotBlank() }
        ?: mediaMetadata.artworkUri?.toString()
    val artistId = extras?.getString(KEY_ARTIST_ID).orEmpty()
    val albumId = extras?.getString(KEY_ALBUM_ID).orEmpty()
    return Track(
        id = id,
        source = source,
        title = mediaMetadata.title?.toString().orEmpty(),
        artist = mediaMetadata.artist?.toString().orEmpty(),
        album = mediaMetadata.albumTitle?.toString().orEmpty(),
        artworkTemplate = artwork,
        durationMs = extras?.getLong(KEY_DURATION_MS, 0)?.coerceAtLeast(0) ?: 0,
        artistId = artistId,
        albumId = albumId,
        artistArtworkTemplate = extras?.getString(KEY_ARTIST_ARTWORK_TEMPLATE)?.takeIf { it.isNotBlank() },
        albumArtist = extras?.getString(KEY_ALBUM_ARTIST).orEmpty(),
        discNumber = extras?.getInt(KEY_DISC_NUMBER, 0) ?: 0,
        trackNumber = extras?.getInt(KEY_TRACK_NUMBER, 0) ?: 0,
        contentRating = ContentRating.parse(extras?.getString(KEY_CONTENT_RATING)),
        albumContentRating = ContentRating.parse(extras?.getString(KEY_ALBUM_CONTENT_RATING)),
        country = if (source == Source.Apple) extras?.getString(KEY_COUNTRY).normalizedAppleCountry() else null,
        artistCountry = if (source == Source.Apple && artistId != "0" && validCatalogId(source, "artist", artistId))
            extras?.getString(KEY_ARTIST_COUNTRY).normalizedAppleCountry() else null,
        albumCountry = if (source == Source.Apple && albumId != "0" && validCatalogId(source, "album", albumId))
            extras?.getString(KEY_ALBUM_COUNTRY).normalizedAppleCountry() else null,
        providerAccountId = extras?.getString(KEY_PROVIDER_ACCOUNT_ID)?.takeIf { source != Source.Apple && it.isNotBlank() },
        neteaseProgramId = programId,
        neteaseRadioId = if (programId != null) extras?.getString(KEY_NETEASE_RADIO_ID)
            ?.takeIf(source::validSongId) else null,
    )
}

private val qqSongId = Regex("[0-9A-Za-z]{1,32}")
private val numericSongId = Regex("[1-9][0-9]{0,18}")
internal fun Source.validSongId(id: String): Boolean = when (this) {
    Source.QQ -> qqSongId.matches(id)
    Source.Apple, Source.Netease -> numericSongId.matches(id) && id.toLongOrNull() != null
}

internal val Source.qualities: List<io.github.kid141252010.fantastic.data.QualityOption> get() = when (this) {
    Source.QQ -> Prefs.QQ_QUALITIES
    Source.Netease -> Prefs.NETEASE_QUALITIES
    Source.Apple -> Prefs.APPLE_QUALITIES
}

internal fun Prefs.preferredQuality(source: Source): String = when (source) {
    Source.QQ -> qqQuality
    Source.Netease -> neteaseQuality
    Source.Apple -> appleQuality
}

internal fun Source.losslessFallback(quality: String): String? = when (this) {
    Source.QQ -> "SQ".takeIf { quality == "RS" }
    Source.Netease -> "lossless".takeIf { quality == "hires" }
    Source.Apple -> null
}

@UnstableApi
internal fun QueuedSong.nativeItem(baseUrl: String, quality: String, local: Uri?, requestId: String?): MediaItem {
    val base = track.toQueueItem(quality, offlineDownloadFileId = offlineDownloadFileId)
    val metadata = base.mediaMetadata.buildUpon()
        .setArtworkUri(if (local == null) track.artwork(600)?.let(Uri::parse) else null)
        .setExtras(Bundle(base.mediaMetadata.extras).apply {
            putInt(KEY_OCCURRENCE, uid)
        }).build()
    val uri = local ?: Uri.parse(baseUrl).buildUpon()
        .appendPath(track.source.mediaPrefix).appendPath("song").appendPath(track.id).appendPath("play")
        .appendQueryParameter("quality", quality).build()
    return MediaItem.Builder().setMediaId(track.mediaId).setUri(uri)
        .setCustomCacheKey(requestId).setMediaMetadata(metadata).build()
}

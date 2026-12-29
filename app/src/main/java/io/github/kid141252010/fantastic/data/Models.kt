package io.github.kid141252010.fantastic.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

@Serializable
enum class Source(val mediaPrefix: String) { Apple("apple"), QQ("qq"), Netease("ncm") }

internal fun String?.normalizedAppleCountry(): String? =
    this?.takeIf { it.length == 2 && it.all { char -> char in 'a'..'z' || char in 'A'..'Z' } }
        ?.lowercase(java.util.Locale.ROOT)

internal fun appendCatalogSubtitle(title: String, subtitle: String): String {
    val main = title.trim()
    val extra = subtitle.trim()
    return when {
        main.isEmpty() -> extra
        extra.isEmpty() || extra.equals(main, ignoreCase = true) || main.endsWith(" - $extra") -> main
        else -> "$main - $extra"
    }
}

@Serializable
enum class ContentRating {
    Explicit, Clean;

    companion object {
        internal fun parse(value: String?): ContentRating? =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

internal fun JsonObject.positiveIndex(key: String): Int =
    (this[key] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: 0

/** 队列中的歌曲或节目；节目的 id 仍是解析音频地址所用的主音轨 ID。 */
@Serializable
data class Track(
    val id: String,
    val source: Source,
    val title: String,
    val artist: String,
    val album: String,
    /** 带 {w}/{h} 占位符的封面模板。 */
    val artworkTemplate: String?,
    val durationMs: Long,
    val artistId: String = "",
    val albumId: String = "",
    /** 艺人头像模板；不得用专辑封面代替。 */
    val artistArtworkTemplate: String? = null,
    val albumArtist: String = "",
    val discNumber: Int = 0,
    val trackNumber: Int = 0,
    val country: String? = null,
    /** Non-secret provider account namespace for account-scoped recommendations and playback. */
    val providerAccountId: String? = null,
    /** Apple relation resource evidence; never the song or preference fallback. */
    val artistCountry: String? = null,
    val albumCountry: String? = null,
    val contentRating: ContentRating? = null,
    val albumContentRating: ContentRating? = null,
    val neteaseProgramId: String? = null,
    val neteaseRadioId: String? = null,
) {
    fun artwork(size: Int, preferAlpha: Boolean = false): String? {
        // QQ 封面只有固定几档尺寸，其他尺寸（如 600、120）返回 404；取不小于所需的最小一档
        val px = if (source == Source.QQ) QQ_ARTWORK_SIZES.firstOrNull { it >= size } ?: QQ_ARTWORK_SIZES.last() else size
        return artworkTemplate
            ?.replace("{w}", px.toString())
            ?.replace("{h}", px.toString())
            ?.replace("{f}", if (preferAlpha && source == Source.Apple) "webp" else "jpg")
    }

    fun artistArtwork(size: Int): String? = artistArtworkTemplate
        ?.replace("{w}", size.toString())
        ?.replace("{h}", size.toString())
        ?.replace("{f}", "jpg")

    private companion object {
        val QQ_ARTWORK_SIZES = listOf(90, 150, 300, 500, 800)
    }
}

fun NeteaseSong.toTrack() = Track(
    id = id,
    source = Source.Netease,
    title = appendCatalogSubtitle(name, subtitle),
    artist = artists.joinToString(" / ") { it.name },
    album = album,
    artworkTemplate = cover.ifBlank { null },
    durationMs = durationMs,
    artistId = artists.firstOrNull()?.mid.orEmpty(),
    albumId = albumMid,
    artistArtworkTemplate = artists.firstOrNull()?.avatar?.ifBlank { null },
    albumArtist = albumArtist,
    discNumber = discNumber.coerceAtLeast(0),
    trackNumber = trackNumber.coerceAtLeast(0),
)

// ---- QQ：/qq/search ----

@Serializable
data class QqArtist(val name: String = "", val mid: String = "", val avatar: String = "")

@Serializable
data class QqSongMeta(
    val trackNumber: Int = 0,
    val disc: Int = 0,
)

@Serializable
data class QqSong(
    val id: String,
    val name: String = "",
    val artists: List<QqArtist> = emptyList(),
    val album: String = "",
    val albumMid: String = "",
    val durationMs: Long = 0,
    val cover: String? = null,
    val vip: Boolean = false,
    val ttml: Boolean = false,
    val mv: String = "",
    val albumArtist: String = "",
    val discNumber: Int = 0,
    val trackNumber: Int = 0,
    val meta: QqSongMeta? = null,
    val subtitle: String = "",
) {
    fun toTrack() = Track(
        id = id,
        source = Source.QQ,
        title = appendCatalogSubtitle(name, subtitle),
        artist = artists.joinToString(" / ") { it.name },
        album = album,
        artworkTemplate = cover,
        durationMs = durationMs,
        artistId = artists.firstOrNull()?.mid.orEmpty(),
        albumId = albumMid,
        artistArtworkTemplate = artists.firstOrNull()?.let { artist ->
            artist.avatar.ifBlank { artist.mid.takeIf(String::isNotBlank)?.let { mid ->
                "https://y.gtimg.cn/music/photo_new/T001R{w}x{h}M000$mid.jpg"
            } }
        },
        albumArtist = albumArtist,
        discNumber = (meta?.disc?.takeIf { it > 0 } ?: discNumber).coerceAtLeast(0),
        trackNumber = (meta?.trackNumber?.takeIf { it > 0 } ?: trackNumber).coerceAtLeast(0),
    )
}


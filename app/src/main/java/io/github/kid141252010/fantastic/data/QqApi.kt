package io.github.kid141252010.fantastic.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder

/** QQ catalog transport; local session cookies are attached only to allowlisted QQ requests. */
class QqApi internal constructor(private val api: FantasticApi, private val prefs: Prefs, private val account: QqAccountClient) {
    data class Page(val items: List<JsonObject>, val nextOffset: Int?)
    internal class AlbumPage(val album: NeteaseAlbum, val tracks: List<Track>, val total: Long)

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    suspend fun hotSearches(): List<String> {
        val url = HttpUrl.Builder().scheme("https").host("c.y.qq.com")
            .addPathSegments("splcloud/fcgi-bin/gethotkey.fcg")
            .addQueryParameter("format", "json").addQueryParameter("inCharset", "utf-8")
            .addQueryParameter("outCharset", "utf-8").addQueryParameter("platform", "yqq.json").build()
        val root = getJson(Request.Builder().url(url).header("Accept", "application/json")
            .header("Referer", "https://y.qq.com/").get().build())
        root.requireSuccessCode()
        val data = root.objectAt("data")
        return data.arrayAt("hotkey").map { item ->
            item.objectValue().requiredText("k").trim()
        }
    }

    suspend fun search(query: String, type: String, limit: Int = 30, offset: Int = 0, route: CatalogRoute = CatalogRoute()): Page {
        require(type in setOf("song", "album", "artist", "playlist", "mv")) { BackendText.qqSearchKindInvalid }
        val pageSize = limit.coerceIn(1, 100)
        val pageOffset = offset.coerceIn(0, 10_000)
        val path = "/qq/search?" + params(mapOf("q" to query, "type" to type,
            "limit" to pageSize.toString(), "offset" to pageOffset.toString()))
        return catalog(path, route, direct = {
            val searchType = when (type) { "song" -> 0; "artist" -> 9; "album" -> 8; "mv" -> 12; else -> 6 }
            val url = HttpUrl.Builder().scheme("https").host("c.y.qq.com")
                .addPathSegments("soso/fcgi-bin/client_search_cp")
                .addQueryParameter("format", "json")
                .addQueryParameter("p", (pageOffset / pageSize + 1).toString())
                .addQueryParameter("n", pageSize.toString()).addQueryParameter("w", query)
                .addQueryParameter("t", searchType.toString()).build()
            val root = getJson(Request.Builder().url(url).header("Accept", "application/json")
                .header("Referer", "https://y.qq.com/").get().build())
            root.requireSuccessCode()
            val section = when (type) { "song" -> "song"; "artist" -> "singer"; "album" -> "album"; "playlist" -> "songlist"; else -> "mv" }
            val result = root.objectAt("data").objectAt(section)
            val rawRows = result.arrayAt("list")
            val rows = rawRows.subList(minOf(pageOffset % pageSize, rawRows.size), rawRows.size)
            val total = result.totalAt("totalnum")
            val items = rows.mapNotNull { normalizeSearchItem(type, it.objectValue()) }
            if (items.isEmpty() && (rows.isNotEmpty() || pageOffset < total)) throw IOException(BackendText.qqResponseInvalid)
            // This endpoint takes a page number; a filtered or short page must not replay itself.
            Page(items, ((pageOffset / pageSize + 1) * pageSize).takeIf { it < total })
        }, fallback = { root ->
            val key = when (type) { "song" -> "songs"; "artist" -> "artists"; "album" -> "albums"; "playlist" -> "playlists"; else -> "mvs" }
            val rows = root.arrayAt(key)
            val total = root.totalAt("total")
            if (rows.isEmpty() && pageOffset < total) throw IOException(BackendText.qqResponseInvalid)
            val idKey = when (type) { "song", "playlist" -> "id"; "mv" -> "vid"; else -> "mid" }
            Page(rows.map { item -> item.objectValue().also { row ->
                if (!validResultId(type, row.text(idKey))) throw IOException(BackendText.qqResponseInvalid)
                row.requiredText("name")
            } }, (pageOffset + rows.size).takeIf { it < total })
        })
    }

    private fun validResultId(type: String, id: String) = if (type == "playlist") {
        id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true
    } else validMid(id)

    private fun normalizeSearchItem(type: String, raw: JsonObject): JsonObject? {
        fun value(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
            (raw[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        }.orEmpty()
        val name = when (type) {
            "song" -> value("songname", "title", "name")
            "album" -> value("albumName", "albumname", "name", "title")
            "artist" -> value("singerName", "singername", "name", "title")
            "playlist" -> value("dissname", "name", "title")
            else -> value("mv_name", "title", "name")
        }
        if (name.isBlank()) return null
        val subtitle = value("subtitle", "subTitle", "sub_title", "songsubtitle", "albumSubtitle")
        return when (type) {
            "song" -> {
                val mid = value("songmid", "mid")
                if (!validMid(mid)) return null
                val singers = (raw["singer"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val album = raw["album"] as? JsonObject
                val albumMid = album?.text("mid").orEmpty().ifBlank { raw.text("albummid") }
                buildJsonObject {
                    put("id", mid); put("name", name)
                    put("artists", buildJsonArray { singers.forEach { singer -> add(buildJsonObject {
                        put("name", singer.text("name")); put("mid", singer.text("mid").takeIf(::validMid).orEmpty())
                    }) } })
                    put("album", album?.text("name").orEmpty().ifBlank { raw.text("albumname") }); put("albumMid", albumMid)
                    put("subtitle", subtitle)
                    put("durationMs", ((raw["interval"] as? JsonPrimitive)?.longOrNull ?: 0L) * 1000)
                    put("cover", albumMid.takeIf(String::isNotBlank)?.let {
                        "https://y.gtimg.cn/music/photo_new/T002R{w}x{h}M000$it.jpg"
                    }.orEmpty())
                }
            }
            "artist" -> value("singerMID", "singerMid", "singermid", "mid").takeIf(::validMid)?.let { id ->
                buildJsonObject { put("mid", id); put("name", name); put("avatar", publicArtwork(value("singerPic", "pic"))) }
            }
            "album" -> value("albumMID", "albumMid", "albummid", "mid").takeIf(::validMid)?.let { id ->
                buildJsonObject {
                    put("mid", id); put("name", name); put("artist", raw.text("singerName").ifBlank { raw.text("singername") })
                    put("subtitle", value("subtitle", "subTitle", "sub_title", "albumSubtitle"))
                    put("cover", publicArtwork(raw.text("albumPic")).ifBlank { "https://y.gtimg.cn/music/photo_new/T002R{w}x{h}M000$id.jpg" })
                }
            }
            "playlist" -> value("dissid", "id").takeIf { validResultId(type, it) }?.let { id ->
                buildJsonObject { put("id", id); put("name", name); put("creator", raw.text("creator")); put("cover", publicArtwork(raw.text("imgurl"))) }
            }
            else -> value("vid", "v_id", "mv_id").takeIf(::validMid)?.let { id ->
                buildJsonObject {
                    put("vid", id); put("name", name); put("artist", raw.text("singer_name"))
                    put("cover", publicArtwork(value("mv_pic_url", "picurl")))
                }
            }
        }
    }

    suspend fun suggest(query: String): JsonObject = catalog(
        "/qq/suggest?" + params(mapOf("q" to query)),
        direct = {
            val url = HttpUrl.Builder().scheme("https").host("c.y.qq.com")
                .addPathSegments("splcloud/fcgi-bin/smartbox_new.fcg")
                .addQueryParameter("key", query).addQueryParameter("format", "json")
                .addQueryParameter("inCharset", "utf-8").addQueryParameter("outCharset", "utf-8")
                .addQueryParameter("platform", "yqq.json").addQueryParameter("remoteplace", "txt.yqq.center").build()
            val root = getJson(Request.Builder().url(url).header("Accept", "application/json")
                .header("Referer", "https://y.qq.com/").get().build())
            root.requireSuccessCode()
            val data = root.objectAt("data")
            if (listOf("song", "singer", "album").none { it in data }) throw IOException(BackendText.qqResponseInvalid)
            fun items(section: String): List<JsonElement> =
                if (section in data) data.objectAt(section).arrayAt("itemlist") else emptyList()
            buildJsonObject {
                put("songs", JsonArray(items("song").map { item ->
                    val song = item.objectValue()
                    buildJsonObject {
                        put("mid", song.text("mid")); put("name", song.text("name")); put("artist", song.text("singer"))
                        put("album", song.text("album")); put("durationMs", 0)
                        put("subtitle", song.text("subtitle").ifBlank { song.text("subTitle") })
                    }
                }))
                put("artists", JsonArray(items("singer").map { item ->
                    val singer = item.objectValue()
                    buildJsonObject { put("mid", singer.text("mid")); put("name", singer.text("name")); put("avatar", publicArtwork(singer.text("pic"))) }
                }))
                put("albums", JsonArray(items("album").map { item ->
                    val album = item.objectValue()
                    buildJsonObject {
                        put("mid", album.text("mid")); put("name", album.text("name")); put("artist", album.text("singer"))
                        put("subtitle", album.text("subtitle").ifBlank { album.text("subTitle") }); put("cover", publicArtwork(album.text("pic")))
                    }
                }))
            }.validatedSuggestions()
        },
        fallback = { it.validatedSuggestions() },
    )

    private fun JsonObject.validatedSuggestions(): JsonObject = apply {
        for (section in listOf("songs", "artists", "albums")) arrayAt(section).forEach { item ->
            val row = item.objectValue()
            if (!validMid(row.text("mid"))) throw IOException(BackendText.qqResponseInvalid)
            row.requiredText("name")
        }
    }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    suspend fun song(id: String): JsonObject {
        val songMid = mid(id)
        return catalog("/qq/song/${enc(songMid)}", direct = {
            val data = official("req_0", "music.trackInfo.UniformRuleCtrl", "CgiGetTrackInfo",
                buildJsonObject {
                    put("ctx", 0); put("client", 1); put("ids", JsonArray(emptyList()))
                    put("types", JsonArray(listOf(JsonPrimitive(1)))); put("modify_stamp", JsonArray(emptyList()))
                    put("mids", JsonArray(listOf(JsonPrimitive(songMid)))); put("scene", 0); put("mnc", 0)
                }).objectAt("data")
            val track = data.arrayAt("tracks").singleOrNull { (it as? JsonObject)?.text("mid") == songMid }?.objectValue()
                ?: throw IOException(BackendText.qqResponseInvalid)
            songSummary(track)
        }, fallback = { root -> root.also {
            if (it.text("id") != songMid) throw IOException(BackendText.qqResponseInvalid)
            it.requiredText("name"); it.arrayAt("artists").forEach { artist -> artist.objectValue() }
        } })
    }

    internal suspend fun songTrack(id: String): Track = json.decodeFromJsonElement<QqSong>(song(id)).toTrack()

    internal suspend fun songCredits(id: String): List<SongCreditSection> {
        val songMid = mid(id)
        val payload = buildJsonObject {
            put("song_detail", buildJsonObject {
                put("module", "music.pf_song_detail_svr")
                put("method", "get_song_detail")
                put("param", buildJsonObject {
                    put("song_mid", songMid)
                    put("song_type", 0)
                })
            })
        }
        val url = HttpUrl.Builder().scheme("https").host("u.y.qq.com")
            .addPathSegments("cgi-bin/musicu.fcg")
            .addQueryParameter("data", payload.toString())
            .build()
        val request = Request.Builder().url(url).header("Accept", "application/json").get().build()
        val invalid = BackendText.qqCreditsResponseInvalid
        val root = try {
            getJson(request)
        } catch (error: InvalidJsonObject) {
            throw IOException(invalid, error)
        }
        val detail = root["song_detail"] as? JsonObject ?: throw IOException(invalid)
        val data = detail["data"] as? JsonObject ?: throw IOException(invalid)
        val returnedMid = ((data["track_info"] as? JsonObject)?.get("mid") as? JsonPrimitive)
            ?.takeIf { it.isString }?.content
        if (!root.hasSuccessCode() || !detail.hasSuccessCode() || returnedMid != songMid) {
            throw IOException(invalid)
        }
        val field = data["info"] ?: return emptyList()
        val info = field as? JsonArray ?: throw IOException(invalid)
        val entries = buildSet {
            for (item in info) {
                val row = item as? JsonObject ?: continue
                val label = (row["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                val role = songCreditRole(label) ?: continue
                val people = row["content"] as? JsonArray ?: continue
                val roles = listOf(role)
                for (person in people) {
                    val name = ((person as? JsonObject)?.get("value") as? JsonPrimitive)
                        ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    add(SongCredit(name, roles))
                }
            }
        }
        return if (entries.isEmpty()) emptyList() else listOf(SongCreditSection(null, entries.toList()))
    }

    internal suspend fun album(id: String, route: CatalogRoute = CatalogRoute()): AlbumPage {
        val albumMid = mid(id)
        return catalog("/qq/album/${enc(albumMid)}", route, direct = {
            val data = official("album", "music.musichallAlbum.AlbumInfoServer", "GetAlbumDetail",
                buildJsonObject { put("albumMId", albumMid) }).objectAt("data")
            val basic = data.objectAt("basicInfo")
            if (basic.text("albumMid") != albumMid) throw IOException(BackendText.albumWrong)
            val singerList = data.objectAt("singer").arrayAt("singerList")
            val (rows, total) = albumTrackRows(albumMid, 0)
            val album = NeteaseAlbum(
                mid = albumMid, name = basic.requiredText("albumName"),
                subtitle = basic.text("albumSubtitle").ifBlank { basic.text("subtitle") }.ifBlank { basic.text("subTitle") },
                cover = "https://y.gtimg.cn/music/photo_new/T002R800x800M000$albumMid.jpg",
                publishTime = dateMillis(basic.text("publishDate")), size = total,
                description = basic.text("desc"), artists = singerList.map {
                    val artist = it.objectValue()
                    NeteaseArtistCredit(artist.text("name").ifBlank { artist.text("title") }, artist.text("mid"))
                },
            )
            AlbumPage(album, albumTracks(album, rows), total)
        }, fallback = { root ->
            // Fantastic returns one complete album, not a cursor. Never refetch or slice it.
            val album = json.decodeFromJsonElement<NeteaseAlbum>(root.objectAt("album"))
            if (album.mid != albumMid || album.name.isBlank()) throw IOException(BackendText.albumWrong)
            val rows = root.arrayAt("songs")
            if (album.size != rows.size.toLong()) throw IOException(BackendText.albumTracksMismatch)
            AlbumPage(album, albumTracks(album, rows), rows.size.toLong())
        })
    }

    internal suspend fun albumTracksPage(album: NeteaseAlbum, offset: Int, route: CatalogRoute): List<Track> {
        if (offset !in 1..10_000) throw IOException(BackendText.albumPageStalled)
        val expected = identity()
        return route.read(prefs, account::currentAccount, direct = {
            withContext(expected) {
                val (rows, total) = albumTrackRows(album.mid, offset)
                if (album.size != total) throw IOException(BackendText.albumTracksMismatch)
                albumTracks(album, rows)
            }
        }, fallback = { throw IOException(BackendText.albumPageStalled) })
    }

    private suspend fun albumTrackRows(albumMid: String, start: Int): Pair<List<JsonObject>, Long> {
        val response = official("albumSongs", "music.musichallAlbum.AlbumSongList", "GetAlbumSongList",
            buildJsonObject { put("albumMid", albumMid); put("begin", start); put("num", 100) }).objectAt("data")
        val rows = response.arrayAt("songList")
        val total = response.totalAt("totalNum")
        if (rows.size > 100 || start.toLong() + rows.size > total || rows.isEmpty() && start < total) {
            throw IOException(BackendText.albumPageStalled)
        }
        return rows.map { songSummary(it.objectValue().objectAt("songInfo")) } to total
    }

    private fun albumTracks(album: NeteaseAlbum, rows: List<JsonElement>): List<Track> {
        val artist = album.artists.joinToString(" / ") { it.name }
        return rows.map { row ->
            val song = json.decodeFromJsonElement<QqSong>(row).toTrack()
            if (!validMid(song.id) || song.title.isBlank() || song.albumId.isNotBlank() && song.albumId != album.mid) {
                throw IOException(BackendText.albumTracksMismatch)
            }
            song.copy(albumId = album.mid, album = song.album.ifBlank { album.name },
                artist = song.artist.ifBlank { artist }, albumArtist = song.albumArtist.ifBlank { artist },
                artworkTemplate = song.artworkTemplate?.takeIf { it.isNotBlank() } ?: album.cover.ifBlank { null })
        }
    }

    suspend fun artistInfo(id: String, route: CatalogRoute = CatalogRoute()): JsonObject {
        val singerMid = mid(id)
        return catalog("/qq/artist/${enc(singerMid)}", route, direct = { directArtistInfo(singerMid) },
            fallback = { root -> buildJsonObject {
                val artist = root.objectAt("artist")
                if (artist.text("mid") != singerMid) throw IOException(BackendText.qqResponseInvalid)
                artist.requiredText("name")
                put("artist", artist)
            } })
    }

    private suspend fun directArtistInfo(singerMid: String): JsonObject {
        val header = official("singer", "music.UnifiedHomepage.UnifiedHomepageSrv", "GetHomepageHeader",
            buildJsonObject { put("SingerMid", singerMid) }).objectAt("data")
        val info = header["Info"] as? JsonObject ?: header
        val detail = info.objectAt("Singer")
        val base = info["BaseInfo"] as? JsonObject ?: detail
        val returned = detail.text("SingerMid").ifBlank { detail.text("singerMid") }.ifBlank { detail.text("singer_mid") }
            .ifBlank { base.text("SingerMid") }.ifBlank { base.text("Mid") }
        if (returned != singerMid) throw IOException(BackendText.qqResponseInvalid)
        val name = base.text("Name").ifBlank { detail.text("name") }.ifBlank { detail.text("singerName") }
            .ifBlank { detail.requiredText("SingerName") }
        return buildJsonObject {
            put("artist", buildJsonObject {
                put("mid", returned); put("name", name)
                put("avatar", publicArtwork(base.text("Avatar").ifBlank { detail.text("SingerPic") }))
                put("cover", publicArtwork(base.text("BackgroundImage")))
                put("briefDesc", detail.text("Desc")); put("description", detail.text("Desc"))
                put("transNames", JsonArray(emptyList()))
            })
        }
    }

    suspend fun artistSongs(id: String, limit: Int = 50, offset: Int = 0, route: CatalogRoute = CatalogRoute()): JsonObject {
        val singerMid = mid(id)
        val count = limit.coerceIn(1, 100)
        val start = offset.coerceIn(0, 10_000)
        return catalog("/qq/artist/${enc(singerMid)}/songs?${page(count, start)}", route, direct = {
            val response = official("artistSongs", "musichall.song_list_server", "GetSingerSongList",
                buildJsonObject { put("singerMid", singerMid); put("order", 5); put("number", count); put("begin", start) })
                .objectAt("data")
            val rows = response.arrayAt("songList")
            val total = response.totalAt("totalNum")
            if (rows.isEmpty() && start < total) throw IOException(BackendText.qqResponseInvalid)
            buildJsonObject {
                put("songs", JsonArray(rows.map { songSummary(it.objectValue().objectAt("songInfo")) }))
                put("total", total); put("more", start.toLong() + rows.size < total)
            }
        }, fallback = { root -> root.apply { arrayAt("songs"); totalAt("total"); booleanAt("more") } })
    }

    suspend fun artistAlbums(id: String, limit: Int = 30, offset: Int = 0, route: CatalogRoute = CatalogRoute()): JsonObject {
        val singerMid = mid(id)
        val count = limit.coerceIn(1, 100)
        val start = offset.coerceIn(0, 10_000)
        return catalog("/qq/artist/${enc(singerMid)}/albums?${page(count, start)}", route, direct = {
            val response = official("artistAlbums", "music.musichallAlbum.AlbumListServer", "GetAlbumList",
                buildJsonObject { put("singerMid", singerMid); put("order", 5); put("number", count); put("begin", start) })
                .objectAt("data")
            val rows = response.arrayAt("albumList")
            val total = response.totalAt("total")
            if (rows.isEmpty() && start < total) throw IOException(BackendText.qqResponseInvalid)
            buildJsonObject {
                put("albums", JsonArray(rows.map { item ->
                    val album = item.objectValue()
                    val albumMid = album.text("albumMID").ifEmpty { album.text("albumMid") }
                        .takeIf(::validMid) ?: throw IOException(BackendText.qqResponseInvalid)
                    buildJsonObject {
                        put("mid", albumMid); put("name", album.text("albumName").ifBlank { album.requiredText("name") })
                        put("subtitle", album.text("albumSubtitle").ifBlank { album.text("subtitle") })
                        put("cover", "https://y.gtimg.cn/music/photo_new/T002R800x800M000$albumMid.jpg")
                        put("publishTime", dateMillis(album.text("publishDate"))); put("size", album.long("totalNum"))
                        put("artists", JsonArray(listOf(buildJsonObject { put("mid", singerMid); put("name", album.text("singerName")) })))
                    }
                }))
                put("more", start.toLong() + rows.size < total)
            }
        }, fallback = { root -> root.apply { arrayAt("albums"); booleanAt("more") } })
    }

    suspend fun playlist(id: String, limit: Int = 100, offset: Int = 0, route: CatalogRoute = CatalogRoute()): JsonObject {
        val playlistId = mid(id)
        val numericId = playlistId.toLongOrNull()?.takeIf { it > 0 && it.toString() == playlistId }
            ?: throw IllegalArgumentException(BackendText.qqMediaIdInvalid)
        val count = limit.coerceIn(1, 100)
        val start = offset.coerceIn(0, 10_000)
        return catalog("/qq/playlist/${enc(playlistId)}?${page(count, start)}", route, direct = {
            val data = official("playlist", "music.srfDissInfo.DissInfo", "CgiGetDiss", buildJsonObject {
                put("disstid", numericId); put("dirid", 0); put("song_begin", start); put("song_num", count)
                put("tag", 1); put("userinfo", 1); put("orderlist", 1); put("onlysonglist", 0)
            }).objectAt("data")
            val info = data.objectAt("dirinfo")
            val returnedId = info.text("id").ifEmpty { info.text("tid") }.ifEmpty { info.text("dissid") }
            if (returnedId != playlistId) throw IOException(BackendText.qqResponseInvalid)
            val total = data.totalAt("total_song_num")
            val rows = data.arrayAt("songlist")
            if (rows.size > count || start.toLong() + rows.size > total ||
                data.totalAt("songlist_size") != rows.size.toLong() || rows.isEmpty() && start.toLong() < total) {
                throw IOException(BackendText.qqResponseInvalid)
            }
            val songs = rows.map { row ->
                val entry = row.objectValue()
                val song = entry["songInfo"] as? JsonObject ?: entry["data"] as? JsonObject ?: entry
                val numericSongId = song.text("id").ifEmpty { song.text("songid") }.toLongOrNull()
                if (numericSongId == null || numericSongId <= 0L) throw IOException(BackendText.qqResponseInvalid)
                val normalized = if (song["album"] is JsonObject && validMid(song.text("mid"))) songSummary(song)
                    else normalizeSearchItem("song", song) ?: throw IOException(BackendText.qqResponseInvalid)
                if (!validMid(normalized.text("id"))) throw IOException(BackendText.qqResponseInvalid)
                normalized
            }
            val creator = info["creator"] as? JsonObject
            buildJsonObject {
                put("playlist", buildJsonObject {
                    put("id", playlistId); put("name", info.text("title").ifBlank { info.text("dissname") }
                        .ifBlank { info.text("name") }.ifBlank { info.requiredText("dirName") })
                    put("cover", publicArtwork(info.text("picurl").ifEmpty { info.text("logo") }.ifEmpty { info.text("cover") }))
                    put("trackCount", total); put("description", info.text("desc").ifEmpty { info.text("description") })
                    put("creator", creator?.text("name").orEmpty().ifEmpty { creator?.text("nick").orEmpty() })
                    put("updateTime", (info["mtime"] as? JsonPrimitive)?.longOrNull?.times(1000L) ?: 0L)
                })
                put("songs", JsonArray(songs)); put("more", start.toLong() + rows.size < total)
            }
        }, fallback = { root -> root.apply {
            val info = this["playlist"] as? JsonObject
            if (info != null && info.text("id") != playlistId) throw IOException(BackendText.qqResponseInvalid)
            val songs = arrayAt("songs")
            songs.forEach { if (!validMid(it.objectValue().text("id"))) throw IOException(BackendText.qqResponseInvalid) }
            val more = booleanAt("more")
            if (songs.size > count || songs.isEmpty() && more) throw IOException(BackendText.qqResponseInvalid)
            if (info != null) {
                val total = info.totalAt("trackCount")
                if (total > 0 && (start.toLong() + songs.size > total || more != (start.toLong() + songs.size < total))) {
                    throw IOException(BackendText.qqResponseInvalid)
                }
            }
        } })
    }

    suspend fun musicVideo(id: String): JsonObject = getJson("/qq/mv/${mid(id)}").also {
        if (it.text("vid") != id) throw IOException(BackendText.qqResponseInvalid)
        it.requiredText("name")
    }

    fun playUrl(id: String, quality: String): String = api.qqPlayUrl(mid(id), quality)
    fun downloadUrl(id: String, quality: String): String = api.url("/qq/song/${mid(id)}/download?quality=${enc(quality)}")

    private suspend fun official(key: String, module: String, method: String, param: JsonObject): JsonObject {
        val payload = buildJsonObject {
            put("comm", buildJsonObject {
                put("ct", 11); put("cv", 13020508); put("v", 13020508); put("tmeAppID", "qqmusic")
                put("format", "json"); put("inCharset", "utf-8"); put("outCharset", "utf-8")
            })
            put(key, buildJsonObject { put("module", module); put("method", method); put("param", param) })
        }
        val url = HttpUrl.Builder().scheme("https").host("u.y.qq.com")
            .addPathSegments("cgi-bin/musicu.fcg").addQueryParameter("data", payload.toString()).build()
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .header("User-Agent", "QQMusic 21000508(android ${android.os.Build.VERSION.RELEASE})")
            .get().build()
        val root = getJson(request)
        root.requireSuccessCode()
        val result = root.objectAt(key)
        result.requireSuccessCode()
        (result["data"] as? JsonObject)?.let { data ->
            for (field in listOf("code", "subcode")) if (field in data) data.requireSuccessCode(field)
        }
        return result
    }

    private fun artistCredit(value: JsonObject) = buildJsonObject {
        val artistMid = value.text("mid")
        put("mid", artistMid)
        put("name", value.text("name").ifEmpty { value.text("title") })
        put("avatar", "https://y.gtimg.cn/music/photo_new/T001R300x300M000$artistMid.jpg")
    }

    private fun songSummary(value: JsonObject) = buildJsonObject {
        val songMid = value.requiredText("mid").takeIf(::validMid) ?: throw IOException(BackendText.qqResponseInvalid)
        val album = value["album"] as? JsonObject
        val albumMid = album?.text("mid")?.takeIf(::validMid).orEmpty()
        put("id", songMid)
        put("name", value.text("name").ifBlank { value.requiredText("title") })
        put("subtitle", value.text("subtitle").ifBlank { value.text("subTitle") }.ifBlank { value.text("songsubtitle") })
        put("artists", JsonArray(value.arrayAt("singer").map { artistCredit(it.objectValue()) }))
        put("album", album?.text("name").orEmpty().ifEmpty { album?.text("title").orEmpty() })
        put("albumMid", albumMid)
        put("durationMs", value.long("interval") * 1000L)
        if (albumMid.isNotBlank()) put("cover", "https://y.gtimg.cn/music/photo_new/T002R300x300M000$albumMid.jpg")
        put("vip", (value["pay"] as? JsonObject)?.long("pay_play")?.let { it > 0 } == true)
        put("mv", (value["mv"] as? JsonObject)?.text("vid").orEmpty())
        put("discNumber", value.long("index_cd"))
        put("trackNumber", value.long("index_album"))
    }

    private fun JsonObject.objectAt(key: String): JsonObject = this[key] as? JsonObject
        ?: throw IOException(BackendText.qqResponseInvalid)
    private fun JsonObject.arrayAt(key: String): JsonArray = this[key] as? JsonArray
        ?: throw IOException(BackendText.qqResponseInvalid)
    private fun dateMillis(value: String): Long = value.toLongOrNull() ?: runCatching {
        java.time.LocalDate.parse(value.take(10)).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
    }.getOrDefault(0L)
    private suspend fun getJson(path: String): JsonObject {
        val expected = identity()
        return parseObject(api.catalogText(path, expected.server)).also { requireCurrent(expected) }
    }

    private suspend fun getJson(request: Request): JsonObject {
        val expected = currentCoroutineContext()[RequestIdentity] ?: identity()
        requireCurrent(expected)
        val builder = request.newBuilder().removeHeader("Cookie")
        // An incomplete stored session is not an account change. Public reads can omit its cookies.
        account.catalogCookies(request.url)?.let { builder.header("Cookie", it) }
        requireCurrent(expected)
        val body = try {
            api.catalogClient.responseText(builder.build())
        } finally {
            currentCoroutineContext().ensureActive()
            requireCurrent(expected)
        }
        return parseObject(body).also { requireCurrent(expected) }
    }

    private fun parseObject(body: String): JsonObject {
        if (body.isBlank()) throw IOException(BackendText.qqHttpResponseEmpty(200))
        if (body.trimStart().startsWith('<')) throw CatalogRejected()
        return try {
            json.parseToJsonElement(body) as? JsonObject ?: throw InvalidJsonObject()
        } catch (error: SerializationException) {
            throw IOException(BackendText.qqResponseInvalid, error)
        } catch (error: IllegalArgumentException) {
            throw IOException(BackendText.qqResponseInvalid, error)
        }
    }

    private suspend fun <T> catalog(
        path: String,
        route: CatalogRoute = CatalogRoute(),
        direct: suspend () -> T,
        fallback: (JsonObject) -> T,
    ): T {
        val expected = currentCoroutineContext()[RequestIdentity] ?: identity()
        requireCurrent(expected)
        return try {
            route.read(prefs, account::currentAccount,
                direct = { withContext(expected) { direct() } },
                fallback = { config ->
                    requireCurrent(expected)
                    val root = parseObject(api.catalogText(path, config))
                    if ("code" in root) root.requireSuccessCode()
                    fallback(root)
                },
            )
        } finally {
            currentCoroutineContext().ensureActive()
            requireCurrent(expected)
        }
    }

    private class RequestIdentity(val server: FantasticServerConfig, val account: OnlineAccountKey?) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<RequestIdentity>
    }

    private fun identity() = RequestIdentity(prefs.serverState.value, account.currentAccount())

    private fun requireCurrent(expected: RequestIdentity) {
        if (prefs.serverState.value != expected.server || account.currentAccount() != expected.account) {
            throw CancellationException(BackendText.catalogServerChanged)
        }
    }

    private fun JsonObject.requireSuccessCode(key: String = "code") {
        val code = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?: throw IOException(BackendText.qqResponseInvalid)
        if (code != 0) throw CatalogRejected()
    }

    private fun validMid(value: String) = value != "0" && validCatalogId(Source.QQ, "song", value)

    private fun publicArtwork(value: String): String {
        val url = value.toHttpUrlOrNull() ?: return ""
        if (url.port != (if (url.isHttps) 443 else 80) || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            !(url.host == "qq.com" || url.host.endsWith(".qq.com") || url.host.endsWith(".gtimg.cn"))) return ""
        return url.newBuilder().scheme("https").port(443).build().toString()
    }

    private fun JsonElement.objectValue(): JsonObject =
        this as? JsonObject ?: throw IOException(BackendText.qqResponseInvalid)

    private fun JsonObject.requiredText(key: String): String = (this[key] as? JsonPrimitive)
        ?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank)
        ?: throw IOException(BackendText.qqResponseInvalid)

    private fun JsonObject.totalAt(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull
        ?.takeIf { it >= 0L } ?: throw IOException(BackendText.qqResponseInvalid)

    private fun JsonObject.booleanAt(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull
        ?: throw IOException(BackendText.qqResponseInvalid)

    private class InvalidJsonObject : IOException(BackendText.qqResponseInvalid)

    private fun JsonObject.hasSuccessCode(): Boolean =
        (this["code"] as? JsonPrimitive)?.let { !it.isString && it.intOrNull == 0 } == true

    private fun page(limit: Int, offset: Int) = params(mapOf("limit" to limit.coerceIn(1, 100).toString(), "offset" to offset.coerceIn(0, 10_000).toString()))
    private fun mid(value: String): String = value.takeIf(::validMid) ?: throw IllegalArgumentException(BackendText.qqMediaIdInvalid)
    private fun params(items: Map<String, String>) = items.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())
    private fun JsonObject.long(key: String): Long = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull ?: 0
}

package io.github.kid141252010.fantastic.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder

/** Native QQ Music catalog transport; account tokens remain server-side and are not needed for public search. */
class QqApi(private val api: FantasticApi) {
    data class Page(val items: List<JsonObject>, val total: Long, val more: Boolean)
    data class SearchResults(val songs: List<Track>, val groups: Map<String, Page>)

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    suspend fun hotSearches(): List<String> {
        val url = HttpUrl.Builder().scheme("https").host("c.y.qq.com")
            .addPathSegments("splcloud/fcgi-bin/gethotkey.fcg")
            .addQueryParameter("format", "json").addQueryParameter("inCharset", "utf-8")
            .addQueryParameter("outCharset", "utf-8").addQueryParameter("platform", "yqq.json").build()
        val root = getJson(Request.Builder().url(url).header("Accept", "application/json")
            .header("Referer", "https://y.qq.com/").get().build())
        val data = root["data"] as? JsonObject ?: throw IOException(BackendText.qqResponseInvalid)
        return (data["hotkey"] as? JsonArray).orEmpty().mapNotNull { item ->
            ((item as? JsonObject)?.get("k") as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotEmpty)
        }
    }

    suspend fun search(query: String, type: String, limit: Int = 30, offset: Int = 0): Page {
        require(type in setOf("song", "album", "artist", "playlist", "mv")) { BackendText.qqSearchKindInvalid }
        val pageSize = limit.coerceIn(1, 100)
        val pageOffset = offset.coerceIn(0, 10_000)
        val searchType = when (type) { "song" -> 0; "artist" -> 9; "album" -> 8; "mv" -> 12; else -> 6 }
        val url = HttpUrl.Builder().scheme("https").host("c.y.qq.com")
            .addPathSegments("soso/fcgi-bin/client_search_cp")
            .addQueryParameter("format", "json").addQueryParameter("p", (pageOffset / pageSize + 1).toString())
            .addQueryParameter("n", pageSize.toString()).addQueryParameter("w", query)
            .addQueryParameter("t", searchType.toString()).build()
        val root = getJson(Request.Builder().url(url).header("Accept", "application/json")
            .header("Referer", "https://y.qq.com/").get().build())
        val data = root["data"] as? JsonObject ?: throw IOException(BackendText.qqResponseInvalid)
        val section = when (type) { "song" -> "song"; "artist" -> "singer"; "album" -> "album"; "playlist" -> "songlist"; else -> "mv" }
        val result = data[section] as? JsonObject ?: return Page(emptyList(), 0, false)
        val rows = (result["list"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val total = (result["totalnum"] as? JsonPrimitive)?.longOrNull ?: rows.size.toLong()
        return Page(rows.mapNotNull { normalizeSearchItem(type, it) }, total, pageOffset + rows.size < total)
    }


    private fun normalizeSearchItem(type: String, raw: JsonObject): JsonObject? {
        fun value(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
            (raw[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        }.orEmpty()
        val name = value("songname", "albumName", "singerName", "dissname", "mv_name", "title", "name")
        val subtitle = value("subtitle", "subTitle", "sub_title", "songsubtitle", "albumSubtitle")
        return when (type) {
            "song" -> {
                val mid = value("songmid", "mid")
                if (mid.isEmpty()) return null
                val singers = (raw["singer"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val album = raw["album"] as? JsonObject
                val albumMid = album?.text("mid").orEmpty().ifBlank { raw.text("albummid") }
                buildJsonObject {
                    put("id", mid); put("name", name)
                    put("artists", buildJsonArray { singers.forEach { singer -> add(buildJsonObject {
                        put("name", singer.text("name")); put("mid", singer.text("mid").ifBlank { singer.text("id") })
                    }) } })
                    put("album", album?.text("name").orEmpty().ifBlank { raw.text("albumname") }); put("albumMid", albumMid)
                    put("subtitle", subtitle)
                    put("durationMs", ((raw["interval"] as? JsonPrimitive)?.longOrNull ?: 0L) * 1000)
                    put("cover", albumMid.takeIf(String::isNotBlank)?.let {
                        "https://y.gtimg.cn/music/photo_new/T002R{w}x{h}M000$it.jpg"
                    }.orEmpty())
                }
            }
            "artist" -> value("singerMID", "singerMid", "mid").takeIf(String::isNotBlank)?.let { id ->
                buildJsonObject { put("mid", id); put("name", name); put("avatar", raw.text("singerPic").ifBlank { raw.text("pic") }) }
            }
            "album" -> value("albumMID", "albumMid", "mid").takeIf(String::isNotBlank)?.let { id ->
                buildJsonObject {
                    put("mid", id); put("name", name); put("artist", raw.text("singerName"))
                    put("subtitle", value("subtitle", "subTitle", "sub_title", "albumSubtitle"))
                    put("cover", raw.text("albumPic").ifBlank { "https://y.gtimg.cn/music/photo_new/T002R{w}x{h}M000$id.jpg" })
                }
            }
            "playlist" -> value("dissid", "id").takeIf(String::isNotBlank)?.let { id ->
                buildJsonObject { put("id", id); put("name", name); put("creator", raw.text("creator")); put("cover", raw.text("imgurl")) }
            }
            else -> value("vid", "v_id", "mv_id").takeIf(String::isNotBlank)?.let { id ->
                buildJsonObject { put("vid", id); put("name", name); put("title", name); put("singer_name", raw.text("singer_name")); put("cover", raw.text("mv_pic_url").ifBlank { raw.text("picurl") }) }
            }
        }
    }

    suspend fun searchAll(query: String): SearchResults {
        val kinds = listOf("song" to 30, "artist" to 20, "album" to 20, "playlist" to 20, "mv" to 20)
        val groups = linkedMapOf<String, Page>()
        for ((kind, limit) in kinds) groups[kind] = search(query, kind, limit)
        val songs = groups["song"]?.items.orEmpty().mapNotNull { runCatching { json.decodeFromJsonElement<QqSong>(it).toTrack() }.getOrNull() }
        return SearchResults(songs, groups)
    }

    suspend fun suggest(query: String): JsonObject {
        val url = HttpUrl.Builder().scheme("https").host("c.y.qq.com")
            .addPathSegments("splcloud/fcgi-bin/smartbox_new.fcg")
            .addQueryParameter("key", query).addQueryParameter("format", "json")
            .addQueryParameter("inCharset", "utf-8").addQueryParameter("outCharset", "utf-8")
            .addQueryParameter("platform", "yqq.json").addQueryParameter("remoteplace", "txt.yqq.center").build()
        val root = getJson(Request.Builder().url(url).header("Accept", "application/json")
            .header("Referer", "https://y.qq.com/").get().build())
        val data = root["data"] as? JsonObject ?: return JsonObject(emptyMap())
        fun items(section: String) = (((data[section] as? JsonObject)?.get("itemlist")) as? JsonArray).orEmpty()
        return buildJsonObject {
            put("songs", buildJsonArray { items("song").forEach { item ->
                (item as? JsonObject)?.let { song -> add(buildJsonObject {
                    put("mid", song.text("mid")); put("name", song.text("name")); put("artist", song.text("singer"))
                    put("album", song.text("album")); put("durationMs", 0)
                    put("subtitle", song.text("subtitle").ifBlank { song.text("subTitle") })
                }) }
            } })
            put("artists", buildJsonArray { items("singer").forEach { item ->
                (item as? JsonObject)?.let { singer -> add(buildJsonObject {
                    put("mid", singer.text("mid")); put("name", singer.text("name")); put("avatar", singer.text("pic"))
                }) }
            } })
            put("albums", buildJsonArray { items("album").forEach { item ->
                (item as? JsonObject)?.let { album -> add(buildJsonObject {
                    put("mid", album.text("mid")); put("name", album.text("name")); put("artist", album.text("singer"))
                    put("subtitle", album.text("subtitle").ifBlank { album.text("subTitle") })
                    put("cover", album.text("pic"))
                }) }
            } })
        }
    }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

suspend fun song(id: String): JsonObject {
    val songMid = mid(id)
    val data = official("track", "music.trackInfo.UniformRuleCtrl", "CgiGetTrackInfo",
        buildJsonObject {
            put("ctx", 0); put("client", 1); put("ids", JsonArray(emptyList()))
            put("types", JsonArray(listOf(JsonPrimitive(1)))); put("modify_stamp", JsonArray(emptyList()))
            put("mids", JsonArray(listOf(JsonPrimitive(songMid)))); put("scene", 0); put("mnc", 0)
        })
    val track = data.arrayAt("tracks").singleOrNull()?.let { it as? JsonObject }
        ?: throw IOException(BackendText.qqResponseInvalid)
    if (track.text("mid") != songMid) throw IOException(BackendText.qqResponseInvalid)
    return songSummary(track)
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

suspend fun album(id: String): JsonObject {
    val albumMid = mid(id)
    val detail = official("album", "music.musichallAlbum.AlbumInfoServer", "GetAlbumDetail",
        buildJsonObject { put("albumMid", albumMid) })
    val data = detail.objectAt("data")
    val basic = data.objectAt("basicInfo")
    val singerList = data.objectAt("singer").arrayAt("singerList")
    val songPage = official("albumSongs", "music.musichallAlbum.AlbumSongList", "GetAlbumSongList",
        buildJsonObject { put("albumMid", albumMid); put("begin", 0); put("num", 100) })
        .objectAt("data")
    val tracks = songPage.arrayAt("songList").mapNotNull { (it as? JsonObject)?.get("songInfo") as? JsonObject }
    return buildJsonObject {
        put("album", buildJsonObject {
            put("mid", albumMid)
            put("name", basic.text("albumName"))
            put("subtitle", basic.text("albumSubtitle").ifBlank { basic.text("subtitle") }.ifBlank { basic.text("subTitle") })
            put("cover", "https://y.gtimg.cn/music/photo_new/T002R800x800M000$albumMid.jpg")
            put("publishTime", dateMillis(basic.text("publishDate")))
            put("size", songPage.long("totalNum"))
            put("description", basic.text("desc"))
            put("artists", JsonArray(singerList.mapNotNull { it as? JsonObject }.map(::artistCredit)))
        })
        put("songs", JsonArray(tracks.map(::songSummary)))
    }
}

internal suspend fun albumArtists(id: String): String {
    val albumMid = mid(id)
    val data = official("album", "music.musichallAlbum.AlbumInfoServer", "GetAlbumDetail",
        buildJsonObject { put("albumMid", albumMid) }).objectAt("data")
    return data.objectAt("singer").arrayAt("singerList").mapNotNull { it as? JsonObject }
        .joinToString(" / ") { it.text("name").ifEmpty { it.text("title") } }
}

suspend fun artistInfo(id: String): JsonObject {
    val singerMid = mid(id)
    val header = official("singer", "music.UnifiedHomepage.UnifiedHomepageSrv", "GetHomepageHeader",
        buildJsonObject { put("SingerMid", singerMid) }).objectAt("data")
    val info = header.objectAt("Info")
    val base = info.objectAt("BaseInfo")
    val detail = info.objectAt("Singer")
    return buildJsonObject {
        put("artist", buildJsonObject {
            put("mid", singerMid)
            put("name", base.text("Name"))
            put("avatar", base.text("Avatar").replaceFirst("http://", "https://"))
            put("cover", base.text("BackgroundImage").replaceFirst("http://", "https://"))
            put("briefDesc", detail.text("Desc"))
            put("description", detail.text("Desc"))
            put("transNames", JsonArray(emptyList()))
        })
    }
}

suspend fun artist(id: String): JsonObject {
    val singerMid = mid(id)
    val profile = artistInfo(singerMid).objectAt("artist")
    val songs = artistSongs(singerMid, 50, 0)
    val albums = artistAlbums(singerMid, 30, 0)
    return buildJsonObject {
        put("artist", buildJsonObject {
            profile.forEach { (key, value) -> put(key, value) }
            put("musicSize", songs.long("total"))
            put("albumSize", albums.long("total"))
            put("mvSize", 0)
        })
        put("songs", songs.arrayAt("songs"))
        put("totalSongs", songs.long("total"))
        put("moreSongs", songs.bool("more"))
        put("albums", albums.arrayAt("albums"))
        put("moreAlbums", albums.bool("more"))
        put("mvs", JsonArray(emptyList()))
        put("moreMvs", false)
    }
}

suspend fun artistSongs(id: String, limit: Int = 50, offset: Int = 0): JsonObject {
    val singerMid = mid(id)
    val count = limit.coerceIn(1, 100)
    val start = offset.coerceIn(0, 10_000)
    val response = official("artistSongs", "musichall.song_list_server", "GetSingerSongList",
        buildJsonObject { put("singerMid", singerMid); put("order", 5); put("number", count); put("begin", start) })
        .objectAt("data")
    val songs = response.arrayAt("songList").mapNotNull { (it as? JsonObject)?.get("songInfo") as? JsonObject }
    return buildJsonObject {
        put("songs", JsonArray(songs.map(::songSummary)))
        put("total", response.long("totalNum"))
        put("more", start + songs.size < response.long("totalNum"))
    }
}

suspend fun artistAlbums(id: String, limit: Int = 30, offset: Int = 0): JsonObject {
    val singerMid = mid(id)
    val count = limit.coerceIn(1, 100)
    val start = offset.coerceIn(0, 10_000)
    val response = official("artistAlbums", "music.musichallAlbum.AlbumListServer", "GetAlbumList",
        buildJsonObject { put("singerMid", singerMid); put("order", 5); put("number", count); put("begin", start) })
        .objectAt("data")
    val albums = response.arrayAt("albumList").mapNotNull { it as? JsonObject }
    return buildJsonObject {
        put("albums", JsonArray(albums.map { album ->
            val albumMid = album.text("albumMID").ifEmpty { album.text("albumMid") }
            buildJsonObject {
                put("mid", albumMid)
                put("name", album.text("albumName").ifEmpty { album.text("name") })
                put("cover", "https://y.gtimg.cn/music/photo_new/T002R800x800M000$albumMid.jpg")
                put("publishTime", dateMillis(album.text("publishDate")))
                put("size", album.long("totalNum"))
                put("artists", JsonArray(listOf(buildJsonObject { put("mid", singerMid); put("name", album.text("singerName")) })))
            }
        }))
        put("more", start + albums.size < response.long("total"))
        put("total", response.long("total"))
    }
}

suspend fun artistVideos(id: String, limit: Int = 12, offset: Int = 0): JsonObject =
    buildJsonObject { put("mvs", JsonArray(emptyList())); put("more", false) }

suspend fun playlist(id: String, limit: Int = 100, offset: Int = 0): JsonObject =
    getJson("/qq/playlist/${mid(id)}?${page(limit, offset)}")
suspend fun musicVideo(id: String): JsonObject = getJson("/qq/mv/${mid(id)}")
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
        if (!root.hasSuccessCode()) throw IOException(BackendText.qqResponseInvalid)
        val result = root.objectAt(key)
        if (!result.hasSuccessCode()) throw IOException(BackendText.qqResponseInvalid)
        return result
    }

    private fun artistCredit(value: JsonObject) = buildJsonObject {
        val artistMid = value.text("mid")
        put("mid", artistMid)
        put("name", value.text("name").ifEmpty { value.text("title") })
        put("avatar", "https://y.gtimg.cn/music/photo_new/T001R300x300M000$artistMid.jpg")
    }

    private fun songSummary(value: JsonObject) = buildJsonObject {
        val songMid = value.text("mid")
        val albumMid = value.objectAt("album").text("mid")
        val file = value.objectAt("file")
        put("id", songMid)
        put("name", value.text("name").ifEmpty { value.text("title") })
        put("subtitle", value.text("subtitle").ifBlank { value.text("subTitle") }.ifBlank { value.text("songsubtitle") })
        put("artists", JsonArray(value.arrayAt("singer").mapNotNull { it as? JsonObject }.map(::artistCredit)))
        put("album", value.objectAt("album").text("name").ifEmpty { value.objectAt("album").text("title") })
        put("albumMid", albumMid)
        put("durationMs", value.long("interval") * 1000L)
        put("cover", "https://y.gtimg.cn/music/photo_new/T002R300x300M000$albumMid.jpg")
        put("vip", value.objectAt("pay").long("pay_play") > 0)
        put("ttml", false)
        put("mv", value.objectAt("mv").text("vid"))
        put("albumArtist", "")
        put("discNumber", value.long("index_cd"))
        put("trackNumber", value.long("index_album"))
        put("meta", buildJsonObject { put("disc", value.long("index_cd")); put("trackNumber", value.long("index_album")) })
        put("fileSize", file.long("size_320mp3"))
    }

    private fun JsonObject.objectAt(key: String): JsonObject = this[key] as? JsonObject
        ?: throw IOException(BackendText.qqResponseInvalid)
    private fun JsonObject.arrayAt(key: String): JsonArray = this[key] as? JsonArray
        ?: throw IOException(BackendText.qqResponseInvalid)
    private fun dateMillis(value: String): Long = value.toLongOrNull() ?: runCatching {
        java.time.LocalDate.parse(value.take(10)).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
    }.getOrDefault(0L)
    private suspend fun getJson(path: String): JsonObject = getJson(Request.Builder().url(api.url(path)).build())

    private suspend fun getJson(request: Request): JsonObject {
        val body = api.client.responseText(request)
        if (body.isBlank()) throw IOException(BackendText.qqHttpResponseEmpty(200))
        return json.parseToJsonElement(body) as? JsonObject ?: throw InvalidJsonObject()
    }

    private class InvalidJsonObject : IOException(BackendText.qqResponseInvalid)

    private fun JsonObject.hasSuccessCode(): Boolean =
        (this["code"] as? JsonPrimitive)?.let { !it.isString && it.intOrNull == 0 } == true

    private fun page(limit: Int, offset: Int) = params(mapOf("limit" to limit.coerceIn(1, 100).toString(), "offset" to offset.coerceIn(0, 10_000).toString()))
    private fun mid(value: String): String = value.takeIf { it.matches(Regex("[0-9A-Za-z]{1,32}")) } ?: throw IllegalArgumentException(BackendText.qqMediaIdInvalid)
    private fun params(items: Map<String, String>) = items.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())
    private fun JsonObject.long(key: String): Long = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull ?: 0
    private fun JsonObject.bool(key: String): Boolean = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull == true
}

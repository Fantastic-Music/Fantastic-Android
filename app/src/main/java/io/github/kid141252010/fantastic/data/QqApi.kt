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
        val payload = buildJsonObject {
            put("comm", buildJsonObject { put("ct", 24); put("cv", 0) })
            put("req_1", buildJsonObject {
                put("module", "music.search.SearchCgiService")
                put("method", "GetHotkey")
                put("param", buildJsonObject { put("search_id", ""); put("remoteplace", "txt.yqq.center") })
            })
        }
        val url = HttpUrl.Builder().scheme("https").host("u.y.qq.com")
            .addPathSegments("cgi-bin/musicu.fcg").addQueryParameter("data", payload.toString()).build()
        val root = getJson(Request.Builder().url(url).header("Accept", "application/json").get().build())
        val response = root["req_1"] as? JsonObject ?: throw IOException(BackendText.qqResponseInvalid)
        if ((response["ret"] as? JsonPrimitive)?.intOrNull != 0) throw IOException(BackendText.qqResponseInvalid)
        val data = response["data"] as? JsonObject ?: throw IOException(BackendText.qqResponseInvalid)
        return (data["hotkey"] as? JsonArray).orEmpty().mapNotNull { item ->
            ((item as? JsonObject)?.get("k") as? JsonPrimitive)?.content?.takeIf(String::isNotBlank)
        }
    }

    suspend fun search(query: String, type: String, limit: Int = 30, offset: Int = 0): Page {
        require(type in setOf("song", "album", "artist", "playlist", "mv")) { BackendText.qqSearchKindInvalid }
        val pageSize = limit.coerceIn(1, 100)
        val pageOffset = offset.coerceIn(0, 10_000)
        val searchType = when (type) { "song" -> 0; "artist" -> 1; "album" -> 2; "mv" -> 4; else -> 6 }
        val payload = buildJsonObject {
            put("comm", buildJsonObject { put("ct", 24); put("cv", 0); put("format", "json") })
            put("req_1", buildJsonObject {
                put("module", "music.search.SearchCgiService")
                put("method", "DoSearchForQQMusicMobile")
                put("param", buildJsonObject {
                    put("query", query); put("page_num", pageOffset / pageSize + 1)
                    put("num_per_page", pageSize); put("search_type", searchType)
                    put("remoteplace", "txt.yqq.center")
                })
            })
        }
        val url = HttpUrl.Builder().scheme("https").host("u.y.qq.com")
            .addPathSegments("cgi-bin/musicu.fcg").addQueryParameter("data", payload.toString()).build()
        val root = getJson(Request.Builder().url(url).header("Accept", "application/json").get().build())
        val response = root["req_1"] as? JsonObject ?: throw IOException(BackendText.qqResponseInvalid)
        if ((response["ret"] as? JsonPrimitive)?.intOrNull != 0) throw IOException(BackendText.qqResponseInvalid)
        val body = (response["data"] as? JsonObject)?.get("body") as? JsonObject ?: return Page(emptyList(), 0, false)
        val section = when (type) { "song" -> "song"; "artist" -> "singer"; "album" -> "album"; "playlist" -> "songlist"; else -> "mv" }
        val data = body[section] as? JsonObject ?: return Page(emptyList(), 0, false)
        val rows = (data["list"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val total = (data["totalnum"] as? JsonPrimitive)?.longOrNull ?: 0L
        return Page(rows.mapNotNull { normalizeSearchItem(type, it) }, total, pageOffset + rows.size < total)
    }

    private fun normalizeSearchItem(type: String, raw: JsonObject): JsonObject? {
        fun value(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
            (raw[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        }.orEmpty()
        val name = value("songname", "albumName", "singerName", "dissname", "title", "name")
        return when (type) {
            "song" -> {
                val mid = value("songmid", "mid")
                if (mid.isEmpty()) return null
                val singers = (raw["singer"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val album = raw["album"] as? JsonObject
                buildJsonObject {
                    put("id", mid); put("name", name)
                    put("artists", buildJsonArray { singers.forEach { singer -> add(buildJsonObject {
                        put("name", singer.text("name")); put("mid", singer.text("mid").ifBlank { singer.text("id") })
                    }) } })
                    put("album", album?.text("name").orEmpty()); put("albumMid", album?.text("mid").orEmpty())
                    put("durationMs", ((raw["interval"] as? JsonPrimitive)?.longOrNull ?: 0L) * 1000)
                    put("cover", album?.text("mid")?.takeIf(String::isNotBlank)?.let {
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
                    put("cover", "https://y.gtimg.cn/music/photo_new/T002R{w}x{h}M000$id.jpg")
                }
            }
            "playlist" -> value("dissid", "id").takeIf(String::isNotBlank)?.let { id ->
                buildJsonObject { put("id", id); put("name", name); put("creator", raw.text("creator")); put("cover", raw.text("imgurl")) }
            }
            else -> value("vid").takeIf(String::isNotBlank)?.let { id ->
                buildJsonObject { put("vid", id); put("name", name); put("title", name); put("singer_name", raw.text("singer_name")); put("cover", raw.text("picurl")) }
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
                    put("cover", album.text("pic"))
                }) }
            } })
        }
    }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    suspend fun song(id: String): JsonObject = getJson("/qq/song/${mid(id)}")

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

    suspend fun album(id: String): JsonObject = getJson("/qq/album/${mid(id)}")

    internal suspend fun albumArtists(id: String): String =
        json.decodeFromJsonElement<NeteaseAlbum>(album(id).getValue("album")).artists.joinToString(" / ") { it.name }

    suspend fun artist(id: String): JsonObject = getJson("/qq/artist/${mid(id)}")
    suspend fun artistSongs(id: String, limit: Int = 50, offset: Int = 0): JsonObject =
        getJson("/qq/artist/${mid(id)}/songs?${page(limit, offset)}")
    suspend fun artistAlbums(id: String, limit: Int = 30, offset: Int = 0): JsonObject =
        getJson("/qq/artist/${mid(id)}/albums?${page(limit, offset)}")
    suspend fun artistVideos(id: String, limit: Int = 12, offset: Int = 0): JsonObject =
        getJson("/qq/artist/${mid(id)}/mvs?${page(limit, offset)}")
    suspend fun playlist(id: String, limit: Int = 100, offset: Int = 0): JsonObject =
        getJson("/qq/playlist/${mid(id)}?${page(limit, offset)}")
    suspend fun musicVideo(id: String): JsonObject = getJson("/qq/mv/${mid(id)}")
    fun playUrl(id: String, quality: String): String = api.qqPlayUrl(mid(id), quality)
    fun downloadUrl(id: String, quality: String): String = api.url("/qq/song/${mid(id)}/download?quality=${enc(quality)}")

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

package io.github.kid141252010.fantastic.data

import io.github.kid141252010.fantastic.readOnRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal fun JsonObject.neteaseDiscNumber(): Int = positiveIndex("cd").takeIf { it > 0 } ?: positiveIndex("disc")

internal fun JsonObject.neteaseAlbumArtist(): String {
    fun name(value: JsonElement?): String? = ((value as? JsonObject)?.get("name") as? JsonPrimitive)
        ?.contentOrNull?.takeIf(String::isNotBlank)
    val artists = (get("artists") ?: get("ar")) as? JsonArray
    return artists?.mapNotNull(::name)?.joinToString(" / ")?.takeIf(String::isNotBlank)
        ?: name(get("artist")).orEmpty()
}

/** Native NetEase client; direct requests use the current app session when available. */
class NeteaseApi internal constructor(
    private val api: FantasticApi,
    private val prefs: Prefs,
    private val accountClient: NeteaseAccountClient,
) {
    private val accountKeyProvider = accountClient::currentAccount

    internal fun requestCookieHeader(url: HttpUrl): String? {
        if (url.scheme != "https" || url.port != 443 || url.host !in DIRECT_API_HOSTS ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return null
        return accountClient.requestCookieHeader(url)
    }
    internal val mobileUserAgent: String get() = accountClient.mobileUserAgent
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }
    private val playClient by lazy { api.client.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    suspend fun capabilities(server: String = prefs.baseUrl): NeteaseCapabilities = get("/ncm/capabilities", NeteaseCapabilities.serializer(), server).let { response ->
        response.copy(qualities = response.qualities.filter { it.quality in Prefs.NETEASE_QUALITY_IDS })
    }

    suspend fun search(
        query: String,
        kind: NeteaseSearchKind = NeteaseSearchKind.Song,
        limit: Int = 30,
        offset: Int = 0,
        route: CatalogRoute = CatalogRoute(),
    ): NeteaseSearchResult {
        val context = catalogContext()
        val (pageLimit, pageOffset) = page(limit, offset)
        return catalogFallback(context, "/ncm/search?q=${enc(query)}&kind=${kind.wireValue}&limit=$pageLimit&offset=$pageOffset", route,
            direct = { directSearch(query, kind, pageLimit, pageOffset, context) },
            decode = { root ->
                val (rowsKey, idKey) = when (kind) {
                    NeteaseSearchKind.Song -> "songs" to "id"
                    NeteaseSearchKind.Album -> "albums" to "mid"
                    NeteaseSearchKind.Artist -> "artists" to "mid"
                    NeteaseSearchKind.Playlist -> "playlists" to "id"
                }
                val total = (root["total"] as? JsonPrimitive)?.longOrNull
                    ?.takeIf { it >= 0 } ?: throw IOException(BackendText.neteaseResponseInvalid)
                val rows = catalogRows(root, rowsKey, allowMissing = total == 0L, idKey = idKey)
                if (rows.isEmpty() && total > pageOffset) throw IOException(BackendText.neteaseResponseInvalid)
                json.decodeFromJsonElement(NeteaseSearchResult.serializer(), root)
            })
    }

    private suspend fun directSearch(
        query: String,
        kind: NeteaseSearchKind,
        pageLimit: Int,
        pageOffset: Int,
        context: CatalogContext,
    ): NeteaseSearchResult {
        val type = when (kind) {
            NeteaseSearchKind.Song -> 1
            NeteaseSearchKind.Album -> 10
            NeteaseSearchKind.Artist -> 100
            NeteaseSearchKind.Playlist -> 1000
        }
        val root = publicCatalogJson("/api/search/get/web?s=${enc(query)}&type=$type&limit=$pageLimit&offset=$pageOffset", context)
        val result = root["result"] as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid)
        val (rowsKey, countKey) = when (kind) {
            NeteaseSearchKind.Song -> "songs" to "songCount"
            NeteaseSearchKind.Album -> "albums" to "albumCount"
            NeteaseSearchKind.Artist -> "artists" to "artistCount"
            NeteaseSearchKind.Playlist -> "playlists" to "playlistCount"
        }
        val count = (result[countKey] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0L }
            ?: throw IOException(BackendText.neteaseResponseInvalid)
        val selectedRows = catalogRows(result, rowsKey, allowMissing = count == 0L)
        if (selectedRows.isEmpty() && count > pageOffset) throw IOException(BackendText.neteaseResponseInvalid)
        return when (kind) {
            NeteaseSearchKind.Song -> NeteaseSearchResult(
                songs = searchSongs(context, selectedRows),
                total = count,
            )
            NeteaseSearchKind.Album -> NeteaseSearchResult(albums = selectedRows.map { it.catalogAlbum() }, total = count)
            NeteaseSearchKind.Artist -> NeteaseSearchResult(artists = selectedRows.map { it.catalogArtist() }, total = count)
            NeteaseSearchKind.Playlist -> NeteaseSearchResult(playlists = selectedRows.map { row ->
                NeteasePlaylistSummary(row.text("id"), row.text("name"), row.artwork("coverImgUrl"), row.number("trackCount"),
                    row.number("playCount"), (row["creator"] as? JsonObject)?.text("nickname").orEmpty(), row.text("description"))
            }, total = count)
        }
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.artwork(key: String) = accountClient.catalogArtwork(text(key))
    private fun JsonObject.number(key: String) = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L
    private fun JsonObject.texts(vararg keys: String): List<String> = keys.flatMap { key ->
        when (val value = this[key]) {
            is JsonPrimitive -> listOf(value.contentOrNull.orEmpty())
            is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> emptyList()
        }
    }.map(String::trim).filter(String::isNotEmpty).distinct()
    private fun JsonObject.catalogSubtitle() = texts("subtitle", "subTitle", "sub_title", "tns", "alia", "alias", "transNames")
        .joinToString(" / ")
    private fun JsonObject.credits(): List<NeteaseArtistCredit> {
        val rows = (get("ar") ?: get("artists")) as? JsonArray ?: listOfNotNull(get("artist") as? JsonObject)
        return rows.mapNotNull { value -> (value as? JsonObject)?.let {
            NeteaseArtistCredit(it.text("name"), it.text("id"), it.artwork("picUrl"))
        } }
    }
    private fun JsonObject.songAlbum(): JsonObject? = get("al") as? JsonObject ?: get("album") as? JsonObject

    private fun JsonObject.catalogSong(): NeteaseSong {
        val album = songAlbum()
        return NeteaseSong(
            id = text("id"), name = text("name"), artists = credits(),
            album = album?.text("name").orEmpty(), albumMid = album?.text("id")?.takeUnless { it == "0" }.orEmpty(),
            albumArtist = album?.neteaseAlbumArtist().orEmpty(), discNumber = neteaseDiscNumber(), trackNumber = positiveIndex("no"),
            durationMs = number("dt").takeIf { it > 0 } ?: number("duration"),
            cover = album?.artwork("picUrl").orEmpty(), vip = number("fee") == 1L,
            mv = text("mv").ifBlank { text("mvid") }.takeUnless { it == "0" }.orEmpty(), subtitle = catalogSubtitle(),
        )
    }

    // Web search frequently supplies album.picId without a URL. Resolve only missing images,
    // by song ID, without replacing ranked rows or requiring a complete playlist-style response.
    private suspend fun searchSongs(context: CatalogContext, rows: List<JsonObject>): List<NeteaseSong> {
        val songs = rows.mapTo(ArrayList(rows.size)) { it.catalogSong() }
        if (songs.none { it.cover.isBlank() }) return songs
        val missing = songs.asSequence().filter { it.cover.isBlank() }.map { it.id }.toSet()
        val details = try {
            withTimeoutOrNull(2500L) { songDetails(context, missing, requireAll = false) }
        } catch (_: IOException) {
            null
        } ?: return songs
        songs.forEachIndexed { index, song ->
            val detail = details[song.id] ?: return@forEachIndexed
            val album = detail.songAlbum()
            if (song.cover.isNotBlank() || album == null ||
                song.albumMid.isNotBlank() && album.text("id") != song.albumMid) return@forEachIndexed
            songs[index] = song.copy(
                cover = album.artwork("picUrl"), albumMid = song.albumMid.ifBlank { album.text("id").takeUnless { it == "0" }.orEmpty() },
                album = song.album.ifBlank { album.text("name") }, albumArtist = song.albumArtist.ifBlank { album.neteaseAlbumArtist() },
                discNumber = song.discNumber.takeIf { it > 0 } ?: detail.neteaseDiscNumber(),
                trackNumber = song.trackNumber.takeIf { it > 0 } ?: detail.positiveIndex("no"),
            )
        }
        return songs
    }

    private fun JsonObject.catalogAlbum() = NeteaseAlbumSummary(text("id"), text("name"), artwork("picUrl"),
        number("publishTime"), number("size"), credits(), subtitle = catalogSubtitle())
    private fun JsonObject.catalogArtist() = NeteaseArtistSummary(text("id"), text("name"), artwork("picUrl").ifBlank { artwork("img1v1Url") },
        number("albumSize"), number("mvSize"))

    private suspend fun directRead(context: CatalogContext, path: String, params: JsonObject): JsonObject {
        requireCatalogCurrent(context)
        val result = accountClient.catalogRead(path, params, context.account)
        requireCatalogCurrent(context)
        return result["data"] as? JsonObject ?: result
    }

    suspend fun searchPodcasts(query: String, limit: Int = 30, offset: Int = 0): NeteasePodcastSearchPage {
        val context = catalogContext()
        val (pageLimit, pageOffset) = page(limit, offset)
        val root = withContext(Dispatchers.IO) {
            directRead(context, "/api/search/voicelist/get", buildJsonObject {
                put("keyword", query)
                put("limit", pageLimit)
                put("offset", pageOffset)
                put("scene", "normal")
                put("filterCode", -1)
            })
        }
        val more = (root["hasMore"] as? JsonPrimitive)?.booleanOrNull
            ?: throw IOException(BackendText.neteaseResponseInvalid)
        val rows = when (val value = root["resources"]) {
            null, kotlinx.serialization.json.JsonNull -> if (!more) emptyList() else throw IOException(BackendText.neteaseResponseInvalid)
            is JsonArray -> value
            else -> throw IOException(BackendText.neteaseResponseInvalid)
        }
        val podcasts = rows.mapNotNull { value ->
            val row = value as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid)
            if (row.text("showType") == "PODCAST_RECOMMEND_SPLIT") null
            else (row["baseInfo"] as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid)).catalogPodcast()
        }
        if (more && rows.isEmpty()) throw IOException(BackendText.neteaseResponseInvalid)
        return NeteasePodcastSearchPage(podcasts, (pageOffset + rows.size).takeIf { more && it <= 10_000 })
    }

    suspend fun podcast(id: String): NeteasePodcast {
        val checkedId = validId(id)
        val context = catalogContext()
        return withContext(Dispatchers.IO) {
            directRead(context, "/api/djradio/v3/get", buildJsonObject { put("id", checkedId) }).catalogPodcast()
        }.also { if (it.id != checkedId) throw IOException(BackendText.neteaseResponseInvalid) }
    }

    suspend fun podcastEpisodes(id: String, limit: Int = 100, offset: Int = 0,
        podcast: NeteasePodcast? = null): NeteasePodcastEpisodePage {
        val checkedId = validId(id)
        require(podcast == null || podcast.id == checkedId)
        val context = catalogContext()
        val (pageLimit, pageOffset) = page(limit, offset)
        val root = withContext(Dispatchers.IO) {
            directRead(context, "/api/v1/dj/program/byradio", buildJsonObject {
                put("radioId", checkedId)
                put("limit", pageLimit)
                put("offset", pageOffset)
                put("asc", false)
                put("updateOrder", true)
            })
        }
        val more = (root["more"] as? JsonPrimitive)?.booleanOrNull
            ?: throw IOException(BackendText.neteaseResponseInvalid)
        val episodes = catalogRows(root, "programs").map { it.catalogPodcastEpisode(podcast) }
        if (more && episodes.isEmpty() || episodes.any { it.podcast != null && it.podcast.id != checkedId }) {
            throw IOException(BackendText.neteaseResponseInvalid)
        }
        return NeteasePodcastEpisodePage(episodes, more)
    }

    suspend fun podcastEpisode(id: String): NeteasePodcastEpisode {
        val checkedId = validId(id)
        val context = catalogContext()
        val root = withContext(Dispatchers.IO) {
            directRead(context, "/api/dj/program/detail", buildJsonObject { put("id", checkedId) })
        }
        return (root["program"] as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid))
            .catalogPodcastEpisode().also { if (it.id != checkedId) throw IOException(BackendText.neteaseResponseInvalid) }
    }

    private fun JsonObject.catalogPodcast(): NeteasePodcast {
        val id = text("id")
        val name = text("name")
        if (!validCatalogId(Source.Netease, "podcast", id) || name.isBlank()) throw IOException(BackendText.neteaseResponseInvalid)
        return NeteasePodcast(id, name, artwork("picUrl"), text("desc"),
            (this["dj"] as? JsonObject)?.text("nickname").orEmpty().ifBlank { text("creatorName") },
            number("programCount"), text("category"))
    }

    private fun JsonObject.catalogPodcastEpisode(parent: NeteasePodcast? = null): NeteasePodcastEpisode {
        val id = text("id")
        val name = text("name")
        if (!validCatalogId(Source.Netease, "episode", id) || name.isBlank()) throw IOException(BackendText.neteaseResponseInvalid)
        val radio = (this["radio"] as? JsonObject)?.catalogPodcast() ?: parent
        val song = (this["mainSong"] as? JsonObject)?.let { row ->
            if (!validCatalogId(Source.Netease, "song", row.text("id"))) throw IOException(BackendText.neteaseResponseInvalid)
            row.catalogSong()
        }
        return NeteasePodcastEpisode(id, name, text("description"), artwork("coverUrl"),
            (this["dj"] as? JsonObject)?.text("nickname").orEmpty().ifBlank { radio?.creator.orEmpty() },
            number("duration"), number("createTime"), positiveIndex("serialNum"), radio, song)
    }

    suspend fun suggest(query: String): NeteaseSuggestions {
        val context = catalogContext()
        return catalogFallback(context, "/ncm/suggest?q=${enc(query)}", direct = {
            val result = directRead(context, "/api/search/suggest/web", buildJsonObject { put("s", query) })["result"]
                as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid)
            if (result.isNotEmpty() && listOf("songs", "artists", "albums", "order", "playlists").none { it in result }) {
                throw IOException(BackendText.neteaseResponseInvalid)
            }
            val songRows = catalogRows(result, "songs", allowMissing = true)
            NeteaseSuggestions(
                songs = searchSongs(context, songRows).mapIndexed { index, song ->
                    val row = songRows[index]
                    val name = row.text("relname").ifBlank { song.name }
                    val track = (if (song.name == name) song else song.copy(name = name)).toTrack()
                    NeteaseSuggestSong(song.id, name, track.artist, song.subtitle, song.cover, track)
                },
                artists = catalogRows(result, "artists", allowMissing = true).map { it.catalogArtist() },
                albums = catalogRows(result, "albums", allowMissing = true).map { row ->
                    NeteaseSuggestAlbum(row.text("id"), row.text("name"), row.credits().joinToString(" / ") { it.name },
                        row.artwork("picUrl"), row.catalogSubtitle())
                },
            )
        }, decode = { root ->
            catalogRows(root, "songs", idKey = "mid")
            catalogRows(root, "artists", idKey = "mid")
            catalogRows(root, "albums", idKey = "mid")
            json.decodeFromJsonElement(NeteaseSuggestions.serializer(), root)
        })
    }

    suspend fun hotSearches(): List<String> {
        val context = catalogContext()
        val root = directRead(context, "/api/search/hot", buildJsonObject { put("type", 1111) })
        val result = root["result"] as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid)
        val hots = result["hots"] as? JsonArray ?: throw IOException(BackendText.neteaseResponseInvalid)
        return hots.map { item ->
            val first = ((item as? JsonObject)?.get("first") as? JsonPrimitive)?.takeIf { it.isString }
                ?.content?.takeIf(String::isNotBlank) ?: throw IOException(BackendText.neteaseResponseInvalid)
            first
        }.also { requireCatalogCurrent(context) }
    }

    suspend fun song(id: String): NeteaseSongInfo {
        val context = catalogContext()
        return catalogFallback(context, "/ncm/song/${validId(id)}", direct = {
            val row = songDetails(context, setOf(id)).getValue(id)
            NeteaseSongInfo(row.catalogSong(), row["meta"])
        }, decode = { root ->
            if (root.text("id") != id || root.text("name").isBlank()) throw IOException(BackendText.neteaseSongResponseInvalid)
            NeteaseSongInfo(json.decodeFromJsonElement(NeteaseSong.serializer(), root), root["meta"])
        })
    }

    internal suspend fun songCredits(id: String): List<SongCreditSection> {
        val invalid = BackendText.neteaseCreditsResponseInvalid
        val root = publicCatalogJson("/api/song/lyric?id=${validId(id)}&lv=1&tv=0", catalogContext())

        val field = root["lrc"] ?: return emptyList()
        val lrc = field as? JsonObject ?: throw IOException(invalid)
        val lyric = lrc["lyric"] ?: return emptyList()
        val text = (lyric as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IOException(invalid)
        val entries = lrcSongCredits(text)
        return if (entries.isEmpty()) emptyList() else listOf(SongCreditSection(BackendText.creditNeteaseSection, entries))
    }

    suspend fun album(id: String): NeteaseAlbumPage {
        val context = catalogContext()
        return catalogFallback(context, "/ncm/album/${validId(id)}", direct = {
            val root = directRead(context, "/api/v1/album/$id", buildJsonObject {})
            val raw = root["album"] as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid)
            if (raw.text("id") != id || raw.text("name").isBlank()) throw IOException(BackendText.albumWrong)
            val songs = catalogRows(if ("songs" in root) root else raw, "songs").map { it.catalogSong() }
            if (raw.number("size") > songs.size || songs.any { it.albumMid.isNotBlank() && it.albumMid != id }) {
                throw IOException(BackendText.albumTracksMismatch)
            }
            NeteaseAlbumPage(NeteaseAlbum(id, raw.text("name"), raw.artwork("picUrl"), raw.number("publishTime"),
                songs.size.toLong(), raw.text("subType"), raw.text("type"), raw.text("description"), raw.credits(),
                raw.catalogSubtitle()), songs)
        }, decode = { root ->
            catalogRows(root, "songs")
            val result = json.decodeFromJsonElement(NeteaseAlbumPage.serializer(), root)
            if (result.album.mid != id || result.album.name.isBlank()) throw IOException(BackendText.albumWrong)
            if (result.songs.any { it.albumMid.isNotBlank() && it.albumMid != id }) throw IOException(BackendText.albumTracksMismatch)
            result
        })
    }

    /** Load each discography section independently so one failed page cannot hide the artist. */
    suspend fun artist(id: String): NeteaseArtistPage {
        val context = catalogContext()
        return catalogFallback(context, "/ncm/artist/${validId(id)}", direct = {
            val root = directRead(context, "/api/artist/head/info/get", buildJsonObject { put("id", id) })
            val artist = root["artist"] as? JsonObject ?: root
            if (artist.text("id") != id || artist.text("name").isBlank()) throw IOException(BackendText.neteaseResponseInvalid)
            val picture = artist.artwork("picUrl").ifBlank { artist.artwork("img1v1Url") }
            val description = (root["user"] as? JsonObject)?.text("description").orEmpty().ifBlank { root.text("detailDescription") }
            NeteaseArtistPage(NeteaseArtist(id, artist.text("name"), artist.artwork("avatar").ifBlank { picture },
                artist.artwork("cover").ifBlank { picture }, artist.text("briefDesc"), description,
                artist.texts("transNames", "trans", "alias"), musicSize = artist.number("musicSize"),
                albumSize = artist.number("albumSize"), mvSize = artist.number("mvSize")))
        }, decode = { root ->
            val artist = json.decodeFromJsonElement(NeteaseArtist.serializer(), root["artist"] ?: throw IOException(BackendText.neteaseResponseInvalid))
            if (artist.mid != id || artist.name.isBlank()) throw IOException(BackendText.neteaseResponseInvalid)
            NeteaseArtistPage(artist)
        })
    }

    suspend fun artistSongs(id: String, limit: Int = 50, offset: Int = 0, route: CatalogRoute = CatalogRoute()): NeteaseSongPage {
        val (size, start) = page(limit, offset)
        val context = catalogContext()
        return catalogFallback(context, "/ncm/artist/${validId(id)}/songs?limit=$size&offset=$start", route, direct = {
            val root = directRead(context, "/api/v1/artist/songs", buildJsonObject {
                put("id", id); put("work_type", 1); put("order", "hot"); put("limit", size); put("offset", start)
            })
            val songs = catalogRows(root, "songs").map { it.catalogSong() }
            val total = ((root["total"] ?: root["songCount"] ?: root["count"]) as? JsonPrimitive)?.longOrNull
            val more = if ("more" in root || "hasMore" in root) root.hasMore()
                else start + songs.size < (total ?: throw IOException(BackendText.neteaseResponseInvalid))
            if (songs.isEmpty() && (more || (total ?: 0) > start)) throw IOException(BackendText.neteaseResponseInvalid)
            NeteaseSongPage(songs, total ?: 0L, more)
        }, decode = { root ->
            catalogRows(root, "songs")
            json.decodeFromJsonElement(NeteaseSongPage.serializer(), root)
        })
    }

    private fun JsonObject.hasMore(): Boolean {
        val value = (get("more") ?: get("hasMore")) as? JsonPrimitive ?: throw IOException(BackendText.neteaseResponseInvalid)
        return value.booleanOrNull ?: when (value.intOrNull) {
            1 -> true
            0 -> false
            else -> throw IOException(BackendText.neteaseResponseInvalid)
        }
    }

    suspend fun artistAlbums(id: String, limit: Int = 30, offset: Int = 0, route: CatalogRoute = CatalogRoute()): NeteaseAlbumList {
        val (size, start) = page(limit, offset)
        val context = catalogContext()
        return catalogFallback(context, "/ncm/artist/${validId(id)}/albums?limit=$size&offset=$start", route, direct = {
            val root = directRead(context, "/api/artist/albums/$id", buildJsonObject {
                put("limit", size); put("offset", start); put("total", true)
            })
            val rows = catalogRows(root, if ("hotAlbums" in root) "hotAlbums" else "albums")
            val more = root.hasMore()
            if (more && rows.isEmpty()) throw IOException(BackendText.neteaseResponseInvalid)
            NeteaseAlbumList(rows.map { it.catalogAlbum() }, more)
        }, decode = { root ->
            catalogRows(root, "albums", idKey = "mid")
            json.decodeFromJsonElement(NeteaseAlbumList.serializer(), root)
        })
    }

    private suspend fun songDetails(
        context: CatalogContext, requested: Set<String>, requireAll: Boolean = true,
    ): Map<String, JsonObject> {
        val params = buildJsonObject {
            put("c", JsonArray(requested.map { id -> buildJsonObject { put("id", id.toLong()) } }).toString())
        }
        val root = directRead(context, "/api/v3/song/detail", params)
        val rows = catalogRows(root, "songs")
        val songs = rows.associateBy { it.text("id") }
        if (songs.size != rows.size || !requested.containsAll(songs.keys) || requireAll && songs.size != requested.size) {
            throw IOException(BackendText.neteaseSongResponseInvalid)
        }
        return songs
    }

    internal class PlaylistCursor {
        val route = CatalogRoute()
        var header: NeteasePlaylist? = null
        var ids: List<String> = emptyList()
    }

    internal suspend fun playlist(id: String, limit: Int, offset: Int, cursor: PlaylistCursor): NeteasePlaylistPage {
        val (size, start) = page(limit, offset)
        val context = catalogContext()
        return catalogFallback(context, "/ncm/playlist/${validId(id)}?limit=$size&offset=$start", cursor.route, direct = {
            if (cursor.header == null) {
                val root = directRead(context, "/api/v6/playlist/detail", buildJsonObject {
                    put("id", id); put("n", 100000); put("s", 8)
                })
                val raw = root["playlist"] as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid)
                if (raw.text("id") != id || raw.text("name").isBlank()) throw IOException(BackendText.neteaseResponseInvalid)
                val ids = raw["trackIds"] as? JsonArray ?: throw IOException(BackendText.neteaseResponseInvalid)
                if (ids.size.toLong() != (raw["trackCount"] as? JsonPrimitive)?.longOrNull || ids.size > 100000) {
                    throw IOException(BackendText.neteaseResponseInvalid)
                }
                cursor.ids = ids.map { item -> (item as? JsonObject)?.text("id")
                    ?.takeIf { validCatalogId(Source.Netease, "song", it) } ?: throw IOException(BackendText.neteaseIdInvalid) }
                cursor.header = NeteasePlaylist(id, raw.text("name"), raw.artwork("coverImgUrl"), ids.size.toLong(),
                    raw.text("description"), (raw["creator"] as? JsonObject)?.text("nickname").orEmpty(), raw.number("updateTime"))
            }
            val ids = cursor.ids
            if (cursor.header?.id != id || start > ids.size) throw IOException(BackendText.neteaseResponseInvalid)
            val slice = ids.subList(start, minOf(start + size, ids.size))
            val songs = if (slice.isEmpty()) emptyList() else {
                val details = songDetails(context, slice.toSet())
                slice.map { details.getValue(it).catalogSong() }
            }
            NeteasePlaylistPage(cursor.header, songs, start + songs.size < ids.size)
        }, decode = { root ->
            catalogRows(root, "songs")
            val result = json.decodeFromJsonElement(NeteasePlaylistPage.serializer(), root)
            if (result.playlist?.let { it.id != id } == true || result.songs.size > size ||
                result.songs.isEmpty() && result.more || result.more != root.hasMore()) throw IOException(BackendText.neteaseResponseInvalid)
            result
        })
    }

    suspend fun qualities(id: String): NeteaseQualities =
        get("/ncm/song/${validId(id)}/qualities", NeteaseQualities.serializer()).let { response ->
            response.copy(qualities = response.qualities.filter { it.quality in Prefs.NETEASE_QUALITY_IDS })
        }

    /** Resolve just before playback. The returned signed CDN URL is only held in this result. */
    suspend fun resolvePlay(id: String, quality: String = "standard", server: String = prefs.baseUrl): NeteaseAudio {
        val base = SourceStatus.normalizeBaseUrl(server) ?: throw IOException(BackendText.serverInvalid)
        val request = Request.Builder().url("$base/ncm/song/${validId(id)}/play?quality=${validQuality(quality)}").build()
        val payload = readPlay(request)
        val audio = try {
            json.decodeFromString(NeteaseAudio.serializer(), payload)
        } catch (error: SerializationException) {
            throw IOException(BackendText.neteasePlayResponseInvalid, error)
        }
        validateCdnUrl(audio.url)
        return audio
    }

    private suspend fun readPlay(request: Request): String = try {
        playClient.readOnRoute(request) {
            if (!it.isSuccessful) throw NeteasePlayFailure(it.code)
            val body = it.body?.source() ?: throw IOException(BackendText.neteasePlayResponseEmpty)
            if (body.request(65_537L)) throw IOException(BackendText.neteasePlayResponseLarge)
            body.readUtf8()
        }
    } catch (error: NeteasePlayFailure) {
        throw error
    } catch (error: IOException) {
        throw NeteasePlayFailure(null, error)
    }

    /** Candidate text and optional original translation/pronunciation text; no account data is returned. */
    suspend fun lyrics(id: String, includeOptionalRaw: Boolean = true): NeteaseLyrics {
        val checkedId = validId(id)
        val result = get("/ncm/song/$checkedId/lyrics", NeteaseLyrics.serializer())
        if (!includeOptionalRaw) return result.copy(rawLrc = result.candidates.any { it.source == "lrc" })

        val trans = if (result.rawTrans) optionalRaw(checkedId, "trans") else null
        val roma = if (result.rawRoma) optionalRaw(checkedId, "roma") else null
        val yroma = if (result.rawRoma) optionalRaw(checkedId, "yroma") else null
        val romaKind = when {
            !roma.isNullOrEmpty() -> "roma"
            !yroma.isNullOrEmpty() -> "yroma"
            else -> if (result.rawRoma) "roma" else null
        }
        return result.copy(
            rawLrc = result.candidates.any { it.source == "lrc" },
            rawTransText = trans,
            rawRomaText = roma,
            rawYromaText = yroma,
            rawRomaKind = romaKind,
        )
    }

    /** Fantastic download endpoint (a server-side 302); this is not a signed CDN URL. */
    fun downloadUrl(id: String, quality: String = "standard"): String =
        api.url("/ncm/song/${validId(id)}/download?quality=${validQuality(quality)}")

    private suspend fun optionalRaw(id: String, kind: String): String? = try {
        val body = request("/ncm/song/$id/lyrics/raw?kind=$kind")
        body.takeIf { it.isNotEmpty() }
    } catch (e: IOException) {
        if (e.message == "HTTP 404") null else null
    }

    private suspend fun <T> get(
        path: String,
        strategy: kotlinx.serialization.DeserializationStrategy<T>,
        server: String = prefs.baseUrl,
    ): T = try {
        json.decodeFromString(strategy, request(path, server))
    } catch (e: SerializationException) {
        throw IOException(BackendText.neteaseResponseInvalid, e)
    }

    private data class CatalogContext(val server: FantasticServerConfig, val account: OnlineAccountKey?)

    private fun catalogContext(): CatalogContext = CatalogContext(prefs.serverState.value, accountKeyProvider())

    private fun requireCatalogCurrent(context: CatalogContext) {
        if (prefs.serverState.value != context.server || accountKeyProvider() != context.account) {
            throw CancellationException("NetEase catalog source changed")
        }
    }

    private fun catalogRows(
        root: JsonObject,
        key: String,
        allowMissing: Boolean = false,
        idKey: String = "id",
    ): List<JsonObject> {
        val value = root[key]
        if (value == null && allowMissing) return emptyList()
        val rows = value as? JsonArray ?: throw IOException(BackendText.neteaseResponseInvalid)
        return rows.map { item ->
            val row = item as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid)
            val id = (row[idKey] as? JsonPrimitive)?.contentOrNull
            val name = (row["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val hasTitle = !name.isNullOrBlank() || key == "songs" && row.text("relname").isNotBlank() && allowMissing
            if (id == null || !validCatalogId(Source.Netease, key, id) || !hasTitle) {
                throw IOException(BackendText.neteaseResponseInvalid)
            }
            row
        }
    }

    private fun catalogObject(payload: String): JsonObject = try {
        json.parseToJsonElement(payload) as? JsonObject ?: throw IOException(BackendText.neteaseResponseInvalid)
    } catch (error: SerializationException) {
        throw IOException(BackendText.neteaseResponseInvalid, error)
    }

    private suspend fun <T> catalogFallback(
        context: CatalogContext,
        path: String,
        route: CatalogRoute = CatalogRoute(),
        direct: suspend () -> T,
        decode: (JsonObject) -> T,
    ): T {
        val result = route.read(prefs, accountKeyProvider, direct = {
            withContext(Dispatchers.IO) { direct() }
        }, fallback = { config ->
            requireCatalogCurrent(context)
            val root = catalogObject(api.catalogText(path, config))
            if ("code" in root) accountClient.checkCatalogCode((root["code"] as? JsonPrimitive)?.intOrNull
                ?: throw IOException(BackendText.neteaseResponseInvalid))
            requireCatalogCurrent(context)
            try {
                decode(root)
            } catch (invalid: SerializationException) {
                throw IOException(BackendText.neteaseResponseInvalid, invalid)
            }
        })
        requireCatalogCurrent(context)
        return result
    }

    /** Public catalogue only: stale local cookies must not block anonymous catalogue access. */
    private suspend fun publicCatalogJson(path: String, context: CatalogContext): JsonObject {
        requireCatalogCurrent(context)
        val url = ("https://music.163.com" + path).toHttpUrlOrNull()
            ?: throw IOException(BackendText.serverInvalid)
        val cookie = try {
            requestCookieHeader(url)?.takeIf(String::isNotBlank)
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        requireCatalogCurrent(context)
        suspend fun fetch(cookieHeader: String?): JsonObject {
            requireCatalogCurrent(context)
            val request = Request.Builder().url(url).get()
                .header("Referer", "https://music.163.com/")
                .header("User-Agent", mobileUserAgent)
                .apply { cookieHeader?.let { header("Cookie", it) } }
                .build()
            val payload = api.catalogClient.responseText(request)
            requireCatalogCurrent(context)
            if (payload.trimStart().startsWith('<')) throw CatalogRejected()
            return catalogObject(payload)
        }
        val initial = fetch(cookie)
        val expired = (initial["code"] as? JsonPrimitive)?.intOrNull == 301
        val root = if (expired && context.account != null && cookie != null) fetch(null) else initial
        val code = (root["code"] as? JsonPrimitive)?.intOrNull ?: throw IOException(BackendText.neteaseResponseInvalid)
        accountClient.checkCatalogCode(code)
        requireCatalogCurrent(context)
        return root
    }

    private suspend fun request(path: String, server: String = prefs.baseUrl): String {
        val url = (server.trimEnd('/') + path).toHttpUrlOrNull()
            ?: throw IOException(BackendText.serverInvalid)
        return api.client.responseText(Request.Builder().url(url).get().build())
    }

    internal fun validateCdnUrl(value: String) {
        val uri = try {
            URI(value)
        } catch (e: Exception) {
            throw IOException(BackendText.neteaseAudioUrlInvalid)
        }
        val host = uri.host?.lowercase().orEmpty()
        val allowedHost = host == "music.126.net" || host == "music.163.com" ||
            host.endsWith(".music.126.net") || host.endsWith(".music.163.com")
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null || !allowedHost) {
            throw IOException(BackendText.neteaseAudioUrlInvalid)
        }
    }

    private fun validId(id: String): String {
        if (!ID_PATTERN.matches(id) || id.length > 19 ||
            (id.length == 19 && id > MAX_ID)) {
            throw IllegalArgumentException(BackendText.neteaseIdInvalid)
        }
        return id
    }

    private fun validQuality(quality: String): String {
        if (quality !in Prefs.NETEASE_QUALITY_IDS) throw IllegalArgumentException(BackendText.neteaseQualityInvalid)
        return quality
    }

    private fun page(limit: Int, offset: Int): Pair<Int, Int> =
        limit.coerceIn(1, 100) to offset.coerceIn(0, 10_000)

    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private companion object {
        val ID_PATTERN = Regex("[1-9][0-9]{0,18}")
        const val MAX_ID = "9223372036854775807"
        private val DIRECT_API_HOSTS = setOf("music.163.com", "interface3.music.163.com", "interfacepc.music.163.com")
    }
}

internal class NeteasePlayFailure(val status: Int?, cause: IOException? = null) : IOException(
    if (status == null) BackendText.neteasePlayConnectionFailed else BackendText.neteasePlayHttpFailed(status), cause,
)

@Serializable
enum class NeteaseSearchKind(val wireValue: String) {
    @kotlinx.serialization.SerialName("song") Song("song"),
    @kotlinx.serialization.SerialName("album") Album("album"),
    @kotlinx.serialization.SerialName("artist") Artist("artist"),
    @kotlinx.serialization.SerialName("playlist") Playlist("playlist"),
}

@Serializable
data class NeteaseCapabilities(
    val enabled: Boolean = false,
    val qualities: List<NeteaseQualityCapability> = emptyList(),
)

@Serializable
data class NeteaseQualityCapability(
    val quality: String = "",
    val defaultCodec: String = "",
    val contentType: String = "",
    val playbackClass: String = "",
    val sizeField: String? = null,
    val displayName: String = "",
)

@Serializable
data class NeteaseArtistCredit(val name: String = "", val mid: String = "", val avatar: String = "")

@Serializable
data class NeteaseSong(
    val id: String = "",
    val name: String = "",
    val artists: List<NeteaseArtistCredit> = emptyList(),
    val album: String = "",
    val albumMid: String = "",
    val durationMs: Long = 0,
    val cover: String = "",
    val vip: Boolean = false,
    val ttml: Boolean = false,
    val mv: String = "",
    val subtitle: String = "",
    val discNumber: Int = 0,
    val trackNumber: Int = 0,
    val albumArtist: String = "",
)

@Serializable
data class NeteaseSongInfo(
    val song: NeteaseSong,
    val meta: JsonElement? = null,
)

@Serializable
data class NeteaseAlbumSummary(
    val mid: String = "",
    val name: String = "",
    val cover: String = "",
    val publishTime: Long = 0,
    val size: Long = 0,
    val artists: List<NeteaseArtistCredit> = emptyList(),
    val subtitle: String = "",
)

@Serializable
data class NeteaseArtistSummary(
    val mid: String = "",
    val name: String = "",
    val avatar: String = "",
    val albumSize: Long = 0,
    val mvSize: Long = 0,
)

@Serializable
data class NeteasePlaylistSummary(
    val id: String = "",
    val name: String = "",
    val cover: String = "",
    val trackCount: Long = 0,
    val playCount: Long = 0,
    val creator: String = "",
    val description: String = "",
)

@Serializable
data class NeteaseSearchResult(
    val songs: List<NeteaseSong> = emptyList(),
    val albums: List<NeteaseAlbumSummary> = emptyList(),
    val artists: List<NeteaseArtistSummary> = emptyList(),
    val playlists: List<NeteasePlaylistSummary> = emptyList(),
    val total: Long = 0,
)

@Serializable
data class NeteaseSuggestSong(
    val mid: String = "", val name: String = "", val artist: String = "", val subtitle: String = "", val cover: String = "",
    @Transient internal val track: Track? = null,
)

@Serializable
data class NeteaseSuggestAlbum(
    val mid: String = "",
    val name: String = "",
    val artist: String = "",
    val cover: String = "",
    val subtitle: String = "",
)

@Serializable
data class NeteaseSuggestions(
    val songs: List<NeteaseSuggestSong> = emptyList(),
    val artists: List<NeteaseArtistSummary> = emptyList(),
    val albums: List<NeteaseSuggestAlbum> = emptyList(),
)

@Serializable
data class NeteaseAlbum(
    val mid: String = "",
    val name: String = "",
    val cover: String = "",
    val publishTime: Long = 0,
    val size: Long? = null,
    val subType: String = "",
    val language: String = "",
    val description: String = "",
    val artists: List<NeteaseArtistCredit> = emptyList(),
    val subtitle: String = "",
)

@Serializable
data class NeteaseAlbumPage(val album: NeteaseAlbum, val songs: List<NeteaseSong> = emptyList())

@Serializable
data class NeteaseSongPage(
    val songs: List<NeteaseSong> = emptyList(),
    val total: Long = 0,
    val more: Boolean = false,
)

@Serializable
data class NeteaseArtist(
    val mid: String = "",
    val name: String = "",
    val avatar: String = "",
    val cover: String = "",
    val briefDesc: String = "",
    val description: String = "",
    val transNames: List<String> = emptyList(),
    val birthday: Long = 0,
    val musicSize: Long = 0,
    val albumSize: Long = 0,
    val mvSize: Long = 0,
)

@Serializable
data class NeteaseArtistPage(
    val artist: NeteaseArtist,
    val songs: List<NeteaseSong> = emptyList(),
    val totalSongs: Long = 0,
    val moreSongs: Boolean = false,
    val albums: List<NeteaseAlbumSummary> = emptyList(),
    val moreAlbums: Boolean = false,
    val mvs: List<JsonElement> = emptyList(),
    val moreMvs: Boolean = false,
)

@Serializable
data class NeteaseAlbumList(val albums: List<NeteaseAlbumSummary> = emptyList(), val more: Boolean = false)

@Serializable
data class NeteasePlaylist(
    val id: String = "",
    val name: String = "",
    val cover: String = "",
    val trackCount: Long = 0,
    val description: String = "",
    val creator: String = "",
    val updateTime: Long = 0,
)

@Serializable
data class NeteasePlaylistPage(
    val playlist: NeteasePlaylist? = null,
    val songs: List<NeteaseSong> = emptyList(),
    val more: Boolean = false,
)

@Serializable
data class NeteaseQualities(val qualities: List<NeteaseQuality> = emptyList())

@Serializable
data class NeteaseQuality(
    val quality: String = "",
    val available: Boolean = false,
    val sizeBytes: Long? = null,
    val format: String = "",
    val playback: String = "",
    val codec: String = "",
    val contentType: String = "",
)

@Serializable
data class NeteaseAudio(
    val url: String = "",
    val quality: String = "",
    val bitrate: Long = 0,
    val format: String = "",
    val codec: String = "",
    val contentType: String = "",
    val sizeBytes: Long? = null,
    val expiresIn: Long? = null,
)

@Serializable
data class NeteaseLyricCandidate(val source: String = "", val text: String = "")

@Serializable
data class NeteaseLyrics(
    val candidates: List<NeteaseLyricCandidate> = emptyList(),
    val rawYrc: Boolean = false,
    val rawLrc: Boolean = false,
    val rawTrans: Boolean = false,
    val rawRoma: Boolean = false,
    val rawTransText: String? = null,
    val rawRomaText: String? = null,
    val rawYromaText: String? = null,
    val rawRomaKind: String? = null,
)


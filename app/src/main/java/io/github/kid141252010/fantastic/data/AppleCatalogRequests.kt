package io.github.kid141252010.fantastic.data

import io.github.kid141252010.fantastic.data.AppleCatalogApi.Entity
import io.github.kid141252010.fantastic.data.AppleCatalogApi.Companion.SEARCH_LIMIT
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Pure endpoint policy shared by live requests and the route matrix regression. */
internal object AppleCatalogRequests {
    private const val INVALID_PATH = "Invalid Apple catalog request"
    private val motionAlbumPath = Regex("/v1/catalog/[a-z]{2}/albums/[0-9]+")
    private val motionAlbumBase = "https://amp-api.music.apple.com".toHttpUrl().newBuilder()
        .addQueryParameter("extend", "editorialVideo")
        .addQueryParameter("fields[albums]", "name,editorialVideo")
        .addQueryParameter("platform", "web")
        .build()

    // Only the dedicated artwork lookup uses Web AMP; album details and pagination stay public.
    fun motionAlbumUrl(path: String): HttpUrl {
        require(motionAlbumPath.matches(path)) { INVALID_PATH }
        return motionAlbumBase.newBuilder().encodedPath(path).build()
    }

    fun isMotionAlbumUrl(url: HttpUrl): Boolean = url.host == motionAlbumBase.host && url.isHttps &&
        url.port == 443 && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
        motionAlbumPath.matches(url.encodedPath) && url.encodedQuery == motionAlbumBase.encodedQuery

    fun requestUrl(path: String, params: Map<String, String> = emptyMap(), language: String? = null): HttpUrl {
        val parsed = APPLE_CATALOG_BASE.resolve(path) ?: throw IllegalArgumentException(INVALID_PATH)
        require(parsed.scheme == "https" && parsed.host in setOf("api.music.apple.com", appleCatalogHost(parsed.encodedPath)) &&
            parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.port == 443) {
            INVALID_PATH
        }
        val route = parsed.encodedPath
        require(!path.contains('#') && !path.contains("..") && ROUTE.matches(route)) {
            INVALID_PATH
        }
        val policy = queryPolicy(route)
        val builder = APPLE_CATALOG_BASE.newBuilder().host(appleCatalogHost(route)).encodedPath(route)
        // Opaque next URLs are untrusted: keep one legal value per key, never their credentials.
        parsed.queryParameterNames.forEach { key ->
            parsed.queryParameterValues(key).firstNotNullOfOrNull { value -> queryValue(key, value, policy) }
                ?.let { builder.setQueryParameter(key, it) }
        }
        params.forEach { (key, value) ->
            require(key in policy) { INVALID_PATH }
            if (value.isNotEmpty()) {
                val allowed = queryValue(key, value, policy)
                require(allowed != null) { INVALID_PATH }
                builder.setQueryParameter(key, allowed)
            }
        }
        language?.takeIf(String::isNotBlank)?.let {
            require(isValidAppleLyricsTag(it) && "l" in policy) { INVALID_PATH }
            builder.setQueryParameter("l", it)
        }
        if (appleCatalogWebEndpoint(route)) builder.setQueryParameter("platform", "web")
        return builder.build()
    }

    /** Keys and comma-separated values are scoped to the actual endpoint, including next URLs. */
    private fun queryPolicy(route: String): Map<String, String> {
        if (appleCatalogLyricsEndpoint(route)) {
            return mapOf("l[lyrics]" to "", "l[script]" to "", "extend" to "ttmlLocalizations")
        }
        if (appleCatalogWebEndpoint(route) && route.startsWith("/v1/catalog/")) {
            return curatorQueryPolicy(route) + mapOf("platform" to "web")
        }
        if (route == "/v1/me/recommendations") return emptyMap()
        if (route.startsWith("/v1/me/library") || route == "/v1/me/favorites") return libraryQueryPolicy(route)
        if (route == "/v1/storefronts") return PAGINATION_PARAMS - "with" - "l"
        val parts = route.split('/')
        if (parts[2] == "recommendations") return CATEGORY_PARAMS + mapOf("l" to "", "platform" to "web")
        if (parts[2] == "editorial") {
            val defaults = when (parts[4]) {
                "groupings" -> GROUPING_PARAMS
                "rooms" -> ROOM_PARAMS
                "multirooms" -> MULTIROOM_PARAMS
                else -> throw IllegalArgumentException(INVALID_PATH)
            }
            return when {
                parts.size == 5 && parts[4] == "groupings" -> defaults + mapOf("name" to "music,radio", "l" to "")
                parts.size == 6 -> defaults + mapOf("include[groupings]" to "curator", "l" to "")
                parts.size == 7 && parts[6] in setOf("contents", "children") ->
                    defaults + TRACK_PARAMS + PAGINATION_PARAMS + ("relate[songs]" to "albums")
                else -> throw IllegalArgumentException(INVALID_PATH)
            } + mapOf("platform" to "web")
        }
        if (parts.size == 4) return CURATOR_PARAMS + mapOf("ids[curators]" to "", "ids[apple-curators]" to "", "l" to "")
        return when (parts[4]) {
            "search" -> when {
                parts.size == 5 -> SEARCH_PAGE_PARAMS + mapOf("term" to "", "types" to SEARCH_TYPES.joinToString(",") { it.route },
                    "groups" to "top", "offset" to "", "l" to "")
                parts.size == 6 && parts[5] == "suggestions" -> SUGGESTION_PARAMS + mapOf("term" to "", "l" to "")
                else -> throw IllegalArgumentException(INVALID_PATH)
            }
            "charts" -> {
                require(parts.size == 5) { INVALID_PATH }
                CHART_PARAMS + PAGINATION_PARAMS - "with" + mapOf("with" to CHART_PARAMS.getValue("with"), "genre" to "")
            }
            "genres" -> {
                require(parts.size == 5) { INVALID_PATH }
                PAGINATION_PARAMS - "with"
            }
            else -> {
                val type = Entity.entries.firstOrNull { it.route == parts[4] }
                val defaults = when (type) {
                    Entity.Song -> SONG_PARAMS + ("extend[role-categories]" to "titleInTitleCase,title")
                    Entity.Album -> ALBUM_PARAMS + ("include" to "tracks,artists,record-labels")
                    null -> {
                        require(parts[4] in setOf("curators", "apple-curators")) { INVALID_PATH }
                        CURATOR_PARAMS
                    }
                    else -> entityParams(type)
                }
                when {
                    parts.size == 5 -> defaults + mapOf("ids" to "", "l" to "")
                    parts.size == 6 -> defaults + ("l" to "")
                    else -> {
                        val child = when {
                            parts.size == 8 && parts[6] == "view" -> {
                                require(parts[7] in defaults["views"].orEmpty().split(',')) { INVALID_PATH }
                                parts[7]
                            }
                            parts.size == 7 -> {
                                val relationships = when (type) {
                                    Entity.Artist -> "albums,playlists,music-videos,songs"
                                    else -> defaults["include"].orEmpty()
                                }
                                require(parts[6] in relationships.split(',')) { INVALID_PATH }
                                parts[6]
                            }
                            else -> throw IllegalArgumentException(INVALID_PATH)
                        }
                        val childParams = when (child) {
                            "tracks", "songs", "top-songs" -> TRACK_PARAMS + mapOf(
                                "extend" to "extendedAssetUrls", "relate[songs]" to "albums")
                            "albums", "full-albums", "latest-release", "singles", "appears-on-albums", "featured-albums",
                            "compilation-albums", "featured-on-albums", "live-albums", "featured-release", "other-versions",
                            "more-by-artist", "you-might-also-like" -> mapOf("include" to "artists", "fields[artists]" to "name,url,artwork")
                            else -> emptyMap()
                        }
                        childParams + PAGINATION_PARAMS
                    }
                }
            }
        }
    }
    private fun libraryQueryPolicy(route: String): Map<String, String> {
        if (route == "/v1/me/library" || route == "/v1/me/favorites") return mapOf("ids[songs]" to "", "l" to "")
        val parts = route.split('/')
        require(parts.size in 5..7 && parts[1] == "v1" && parts[2] == "me" && parts[3] == "library") { INVALID_PATH }
        val kind = parts[4]
        if (parts.size == 7 && parts[6] == "tracks" && kind in setOf("albums", "playlists")) {
            return PAGINATION_PARAMS + mapOf("include" to "catalog,albums,artists", "extend" to "inFavorites")
        }
        val include = when (kind) {
            "songs" -> "catalog,albums,artists"
            "albums" -> "catalog,artists,tracks"
            "artists" -> "catalog,albums"
            "playlists" -> "catalog,tracks"
            else -> throw IllegalArgumentException(INVALID_PATH)
        }
        require(parts.size < 7 || parts[6] in when (kind) {
            "songs" -> setOf("catalog", "albums", "artists")
            "albums" -> setOf("catalog", "tracks", "artists")
            "artists" -> setOf("catalog", "albums")
            "playlists" -> setOf("catalog", "tracks")
            else -> emptySet()
        }) { INVALID_PATH }
        return PAGINATION_PARAMS + mapOf("include" to include, "extend" to "inFavorites")
    }


    private fun curatorQueryPolicy(route: String): Map<String, String> {
        val parts = route.split('/')
        return when (parts.size) {
            4 -> CURATOR_PARAMS + mapOf("ids[curators]" to "", "ids[apple-curators]" to "", "l" to "")
            5 -> CURATOR_PARAMS + mapOf("ids" to "", "l" to "")
            6 -> CURATOR_PARAMS + ("l" to "")
            7 -> {
                require(parts[6] in setOf("grouping", "playlists")) { INVALID_PATH }
                PAGINATION_PARAMS
            }
            else -> throw IllegalArgumentException(INVALID_PATH)
        }
    }

    private fun queryValue(key: String, value: String?, policy: Map<String, String>): String? {
        val allowed = policy[key] ?: return null
        if (value.isNullOrBlank()) return null
        return when {
            key == "limit" || key.startsWith("limit[") -> value.toIntOrNull()?.takeIf { it > 0 }
                ?.coerceAtMost(SEARCH_LIMIT)?.toString()
            key == "offset" && "extend" in policy && policy["extend"] == "inFavorites" -> value.takeIf {
                it.length <= 512 && it.none { char -> char.isWhitespace() || char.isISOControl() }
            }
            key == "offset" -> value.toLongOrNull()?.takeIf { it >= 0 }?.toString()
            key == "l" || key == "l[lyrics]" || key == "l[script]" -> value.takeIf(::isValidAppleLyricsTag)
            key == "genre" -> value.takeIf { it.all { char -> char in '0'..'9' } }
            key == "ids" || key.startsWith("ids[") -> value.takeIf { ids -> ids.split(',').all { id ->
                id.isNotEmpty() && !id.contains("..") && id.all { it.isLetterOrDigit() && it.code < 128 || it in "-_." }
            } }
            key == "term" -> value
            else -> {
                val values = value.split(',')
                val whitelist = allowed.split(',')
                if (values.all { it in whitelist }) value
                else values.filter { it in whitelist }.joinToString(",").takeIf(String::isNotEmpty)
            }
        }
    }
    fun entityParams(type: Entity): Map<String, String> = when (type) {
        Entity.Song -> SONG_PARAMS
        Entity.Album -> ALBUM_PARAMS
        Entity.Artist -> ARTIST_PARAMS
        Entity.Playlist -> PLAYLIST_PARAMS
        Entity.MusicVideo -> mapOf("include" to "albums,artists")
        Entity.UploadedVideo -> emptyMap()
        Entity.Station -> mapOf("include" to "events,radio-show")
    }
    val SEARCH_TYPES = listOf(Entity.Song, Entity.Album, Entity.MusicVideo, Entity.Playlist, Entity.Artist)
    private const val SEARCH_SONG_FIELDS = "name,artistName,albumName,albumArtistName,discNumber,trackNumber,artwork,contentRating,url,durationInMillis"
    val SEARCH_PAGE_PARAMS = mapOf(
        "limit" to SEARCH_LIMIT.toString(), "with" to "serverBubbles", "omit[resource]" to "autos",
        "include[songs]" to "artists,albums",
        "fields[songs]" to SEARCH_SONG_FIELDS,
        "fields[albums]" to "name,artistName,artwork,contentRating,url,releaseDate,trackCount",
    )
    private val PAGINATION_PARAMS = mapOf("limit" to SEARCH_LIMIT.toString(), "offset" to "", "with" to "attributes", "l" to "")
    val TRACK_PARAMS = mapOf(
        "include[songs]" to "artists,albums", "include[music-videos]" to "artists",
        "fields[artists]" to "name,artwork,url",
        "fields[songs]" to "name,artistName,curatorName,composerName,artwork,playParams,contentRating,albumName,albumArtistName,discNumber,trackNumber,url,durationInMillis,extendedAssetUrls",
        "fields[albums]" to "name,artistName,artwork,contentRating,playParams,url",
    )
    private val SONG_PARAMS = mapOf(
        "include" to "albums,artists,credits,music-videos", "include[artists]" to "albums",
        "fields[artists]" to "name,url,artwork", "extend" to "extendedAssetUrls",
    )
    private val ALBUM_PARAMS = TRACK_PARAMS + mapOf(
        "fields[albums]" to "name,artistName,artwork,editorialVideo,playParams,url,trackCount,genreNames,releaseDate,recordLabel,copyright,editorialNotes,contentRating",
        "extend" to "offers,editorialArtwork,editorialVideo,extendedAssetUrls",
        "art[url]" to "f", "include" to "record-labels,artists", "meta[albums:tracks]" to "popularity",
        "include[songs]" to "artists,composers,albums", "include[music-videos]" to "artists",
        "include[playlists]" to "curator", "fields[artists]" to "name,url,artwork",
        "fields[record-labels]" to "name,url", "fields[curators]" to "name",
        "views" to "appears-on,more-by-artist,related-videos,other-versions,you-might-also-like,audio-extras,video-extras",
    )
    private val ARTIST_PARAMS = mapOf(
        "art[url]" to "c,f",
        "extend" to "artistBio,isGroup,origin,bornOrFormed,editorialVideo,extendedAssetUrls,plainEditorialNotes",
        "include" to "record-labels,artists", "include[songs]" to "artists,albums",
        "extend[playlists]" to "trackCount", "include[music-videos]" to "artists",
        "meta[albums:tracks]" to "popularity", "limit[artists:top-songs]" to "24", "omit[resource]" to "autos",
        "views" to "appears-on-albums,compilation-albums,featured-albums,featured-on-albums,featured-release,full-albums,latest-release,live-albums,more-to-see,playlists,similar-artists,singles,music-videos,top-songs",
    )
    private val PLAYLIST_PARAMS = TRACK_PARAMS + mapOf(
        "extend" to "offers,editorialVideo", "art[url]" to "f",
        "include" to "tracks,curator", "omit[resource]" to "autos", "limit[tracks]" to SEARCH_LIMIT.toString(),
        "fields[curators]" to "name,url", "fields[apple-curators]" to "name,url",
        "limit[view.more-by-curator]" to "15", "limit[view.featured-artists]" to "15", "views" to "more-by-curator,featured-artists",
    )
    val SUGGESTION_PARAMS = mapOf(
        "kinds" to "terms,topResults",
        "types" to "activities,artists,albums,music-videos,playlists,record-labels,songs,stations",
        "include[songs]" to "albums", "fields[songs]" to SEARCH_SONG_FIELDS,
        "fields[albums]" to "artistName,artwork,contentRating,name,playParams,url", "fields[artists]" to "url,name,artwork",
        "limit[results:terms]" to "5", "limit[results:topResults]" to "10", "omit[resource]" to "autos",
        "art[url]" to "c,f", "with" to "naturalLanguage",
    )
    val CATEGORY_PARAMS = mapOf(
        "name" to "search-landing", "omit[resource]" to "autos",
        "extend" to "editorialArtwork", "art[url]" to "c,f", "types" to "activities,apple-curators,editorial-items",
    )
    val GROUPING_PARAMS = mapOf(
        "omit[resource:artists]" to "autos", "relate[songs]" to "albums",
        "include[albums]" to "artists", "include[songs]" to "artists", "include[music-videos]" to "artists",
        "include[stations]" to "events,radio-show", "extend[station-events]" to "editorialVideo",
        "fields[artists]" to "name,url,artwork,editorialArtwork,genreNames,plainEditorialNotes",
        "fields[albums]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,plainEditorialNotes,name,playParams,releaseDate,url,trackCount",
        "tabs" to "nonsubscriber", "art[url]" to "c,f", "extend" to "editorialArtwork,artistUrl,plainEditorialNotes",
    )
    val ROOM_PARAMS = mapOf(
        "omit[resource:artists]" to "autos", "relate[songs]" to "albums",
        "include[albums]" to "artists", "include[songs]" to "artists",
        "fields[albums]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,editorialNotes,name,playParams,releaseDate,url,trackCount",
        "extend[albums]" to "artistUrl", "art[url]" to "c,f", "extend" to "editorialArtwork,plainEditorialNotes",
    )
    val MULTIROOM_PARAMS = mapOf(
        "omit[resource:artists]" to "autos", "include[songs]" to "artists",
        "relate[songs]" to "albums", "art[url]" to "c,f", "extend" to "editorialArtwork,uber,lockupStyle,plainEditorialNotes",
    )
    val CURATOR_PARAMS = mapOf(
        "art[url]" to "c,f", "include" to "grouping,playlists",
        "extend[apple-curators]" to "playlistCount", "extend[curators]" to "playlistCount",
        "extend" to "editorialArtwork,plainEditorialNotes", "omit[resource:artists]" to "autos",
        "include[songs]" to "artists", "relate[songs]" to "albums",
        "fields[albums]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,name,playParams,releaseDate,url,trackCount",
    )
    val CHART_PARAMS = mapOf(
        "types" to "albums,songs,music-videos,playlists", "with" to "cityCharts,dailyGlobalTopCharts",
        "include" to "tracks", "include[songs]" to "artists", "relate[songs]" to "albums",
        "include[albums]" to "artists", "include[music-videos]" to "artists", "fields[artists]" to "name,url",
        "fields[albums]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,name,playParams,releaseDate,url,trackCount",
        "fields[playlists]" to "artistName,artistUrl,artwork,contentRating,editorialArtwork,name,playParams,releaseDate,url,curatorName",
        "omit[resource]" to "autos", "art[url]" to "c,f", "extend" to "artistUrl",
    )
    private val ROUTE = Regex("/v1/(?:catalog/[a-z]{2}(?:/[A-Za-z0-9_.,:/-]+)?|editorial/[a-z]{2}/[A-Za-z0-9_.,:/-]+|recommendations/[a-z]{2}|me/recommendations|me/favorites|me/library(?:/[A-Za-z0-9._-]+){0,3}|storefronts)")
    private val APPLE_CATALOG_BASE = "https://api.music.apple.com".toHttpUrl()
}

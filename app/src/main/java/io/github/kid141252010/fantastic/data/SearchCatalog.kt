package io.github.kid141252010.fantastic.data

import androidx.annotation.StringRes
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.localization.AppText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.IOException

/** A search cursor belongs to one source, kind, query and storefront; it never stores a CDN play URL. */
class SearchCatalog(private val apple: AppleCatalogApi, private val netease: NeteaseApi, private val qq: QqApi) {
    enum class Kind(val id: String, @StringRes val titleRes: Int, val appleType: AppleCatalogApi.Entity?) {
        Song("song", R.string.catalog_kind_song, AppleCatalogApi.Entity.Song),
        Artist("artist", R.string.catalog_kind_artist, AppleCatalogApi.Entity.Artist),
        Album("album", R.string.catalog_kind_album, AppleCatalogApi.Entity.Album),
        Playlist("playlist", R.string.catalog_kind_playlist, AppleCatalogApi.Entity.Playlist),
        Video("music-video", R.string.catalog_kind_video, AppleCatalogApi.Entity.MusicVideo),
        Podcast("podcast", R.string.catalog_kind_podcast, null);

        val title: String get() = AppText.get(titleRes)
    }
    data class Cursor(val source: Source, val kind: Kind?, val query: String, val offset: Int,
        val next: String? = null, val storefront: String, val route: CatalogRoute = CatalogRoute())
    data class Page(val items: List<CatalogHit>, val next: Cursor? = null)
    data class Suggestion(val title: String, val query: String? = null, val hit: CatalogHit? = null)
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    data class TrendingSearch(val query: String)
    suspend fun trendingSearches(source: Source): List<TrendingSearch> = providerRequest(chain = 6, source = source.ordinal + 1) {
        val searches = when (source) {
            Source.QQ -> qq.hotSearches()
            Source.Netease -> netease.hotSearches()
            Source.Apple -> emptyList()
        }
        searches.asSequence().map(String::trim).filter(String::isNotEmpty).distinct().take(20)
            .map(::TrendingSearch).toList()
    }

    suspend fun search(source: Source, kind: Kind?, query: String, storefront: String): Page = load(Cursor(source, kind, query.trim(), 0, storefront = storefront))

    data class Group(val key: String, val title: String, val kind: Kind?, val items: List<CatalogHit>, val next: Cursor? = null)
    data class GroupFailure(val kind: Kind, val message: String)
    data class GroupedPage(val groups: List<Group>, val failures: List<GroupFailure>)
    private data class GroupOutcome(val kind: Kind, val page: Page? = null, val error: Exception? = null)

    suspend fun searchAll(source: Source, query: String, storefront: String,
        onPartial: (GroupedPage) -> Unit = {}): GroupedPage {
        val term = query.trim()
        require(term.isNotEmpty())
        require(source != Source.Apple)
        val kinds = Kind.entries.filter { supports(source, it) }
        val outcomes = mutableListOf<GroupOutcome>()
        coroutineScope {
            val results = Channel<GroupOutcome>(kinds.size)
            kinds.forEach { kind -> launch {
                val outcome = try {
                    GroupOutcome(kind, page = search(source, kind, term, storefront))
                } catch (e: CancellationException) {
                    results.close(e)
                    throw e
                } catch (e: Exception) {
                    GroupOutcome(kind, error = e)
                }
                results.send(outcome)
            } }
            repeat(kinds.size) {
                outcomes += results.receive()
                onPartial(groupedPage(outcomes.sortedBy { it.kind.ordinal }))
            }
        }
        return groupedPage(outcomes.sortedBy { it.kind.ordinal })
    }

    private fun groupedPage(outcomes: List<GroupOutcome>): GroupedPage {
        val groups = mutableListOf<Group>()
        val failures = mutableListOf<GroupFailure>()
        for (outcome in outcomes) {
            val page = outcome.page
            if (outcome.error != null) {
                failures += GroupFailure(outcome.kind, outcome.error.catalogMessage())
            } else if (page != null && (page.items.isNotEmpty() || page.next != null)) {
                val items = page.items.distinctBy { "${it.kind}:${it.id}" }
                groups += Group(outcome.kind.id, outcome.kind.title, outcome.kind, items, page.next)
            }
        }
        return GroupedPage(groups, failures)
    }

    suspend fun more(cursor: Cursor): Page = load(cursor)

    private suspend fun load(cursor: Cursor): Page = providerRequest(chain = 2, source = cursor.source.ordinal + 1) {
        loadSource(cursor)
    }

    private suspend fun loadSource(cursor: Cursor): Page {
        require(cursor.query.isNotEmpty() && cursor.offset >= 0)
        val source = cursor.source
        require(supports(source, cursor.kind))
        val kind = cursor.kind
        val limit = when {
            source == Source.Apple -> AppleCatalogApi.SEARCH_LIMIT
            source == Source.QQ && kind != Kind.Song -> 20
            else -> 30
        }
        if (source == Source.Apple) {
            val response = when {
                kind == null -> apple.searchTop(cursor.query, cursor.offset, limit, cursor.storefront, cursor.next)
                cursor.next == null -> apple.search(cursor.query, listOf(requireNotNull(kind.appleType)), limit, storefront = cursor.storefront)
                else -> apple.searchPage(cursor.next, cursor.storefront)
            }
            val page = if (kind == null) response.groups.firstOrNull { it.key == "top" }?.page
            else response.groups.firstOrNull { appleKind(it.key) == kind }?.page
                ?: response.groups.firstOrNull { group -> group.page.data.any { appleKind(it.type) == kind } }?.page
            val country = response.response.requestStorefront ?: cursor.storefront
            val resources = page?.data.orEmpty()
            val items = resources.mapNotNull { resource ->
                if (kind == null || appleKind(resource.type) == kind) appleHit(resource, country) else null
            }
            val next = page?.next?.takeIf { it.isNotBlank() }
            if (next != null && (next == cursor.next || items.isEmpty())) throw IOException(AppText.get(R.string.catalog_page_no_progress))
            // Best-result pages can omit next even when offset yields more ranked results.
            val hasMore = next != null || kind == null && resources.size == limit
            return Page(items, if (hasMore) cursor.copy(offset = cursor.offset + resources.size, next = next, storefront = country) else null)
        }
        requireNotNull(kind)
        require(cursor.offset <= 10_000)
        if (source == Source.Netease) {
            if (kind == Kind.Podcast) {
                val page = netease.searchPodcasts(cursor.query, limit, cursor.offset)
                return Page(page.podcasts.map { CatalogHit(source, kind.id, it.id, it.name, it.creator, it.cover) },
                    page.nextOffset?.let { cursor.copy(offset = it) })
            }
            require(kind != Kind.Video) { AppText.get(R.string.catalog_netease_video_unavailable) }
            val page = netease.search(cursor.query, NeteaseSearchKind.entries.first { it.wireValue == kind.id }, limit, cursor.offset, route = cursor.route)
            val items = when (kind) {
                Kind.Song -> page.songs.map { trackHit(it.toTrack()) }
                Kind.Artist -> page.artists.map { CatalogHit(source, kind.id, it.mid, it.name, artwork = it.avatar) }
                Kind.Album -> page.albums.map { CatalogHit(source, kind.id, it.mid, appendCatalogSubtitle(it.name, it.subtitle), it.artists.joinToString(" / ") { a -> a.name }, it.cover) }
                Kind.Playlist -> page.playlists.map { CatalogHit(source, kind.id, it.id, it.name, it.creator, it.cover) }
                Kind.Video, Kind.Podcast -> emptyList()
            }
            val offset = cursor.offset + items.size
            return Page(items, if (items.isNotEmpty() && offset < page.total && offset <= 10_000) cursor.copy(offset = offset) else null)
        }
        val page = qq.search(cursor.query, if (kind == Kind.Video) "mv" else kind.id, limit, cursor.offset, route = cursor.route)
        return Page(page.items.mapNotNull { qqHit(kind, it) },
            page.nextOffset?.takeIf { it <= 10_000 }?.let { cursor.copy(offset = it) })
    }

    suspend fun suggestions(source: Source, query: String, storefront: String): List<Suggestion> =
        providerRequest(chain = 6, source = source.ordinal + 1) { suggestionsSource(source, query, storefront) }

    private suspend fun suggestionsSource(source: Source, query: String, storefront: String): List<Suggestion> {
        if (query.isBlank()) return emptyList()
        val values = when (source) {
            Source.Apple -> apple.suggestions(query, storefront = storefront).mapNotNull { item ->
                item.content?.let { resource -> Suggestion(resource.name, hit = appleHit(resource, storefront)) }
                    ?: item.searchTerm?.let { Suggestion(item.displayTerm ?: it, query = it) }
            }
            Source.Netease -> netease.suggest(query).let { result ->
                result.songs.map { song ->
                    val track = song.track ?: Track(song.mid, source, appendCatalogSubtitle(song.name, song.subtitle), song.artist, "",
                        song.cover.ifBlank { null }, 0L)
                    Suggestion(track.title, hit = trackHit(track))
                } +
                    result.artists.map { Suggestion(it.name, hit = CatalogHit(source, "artist", it.mid, it.name, artwork = it.avatar)) } +
                    result.albums.map { Suggestion(appendCatalogSubtitle(it.name, it.subtitle), hit = CatalogHit(source, "album", it.mid, appendCatalogSubtitle(it.name, it.subtitle), it.artist, it.cover)) }
            }
            Source.QQ -> qq.suggest(query).let { response ->
                listOf(Kind.Song to "songs", Kind.Artist to "artists", Kind.Album to "albums").flatMap { (kind, key) ->
                    (response[key] as? JsonArray).orEmpty().mapNotNull { raw ->
                        (raw as? JsonObject)?.let { qqHit(kind, it, suggestion = true) }?.let { Suggestion(it.title, hit = it) }
                    }
                }
            }
        }
        val unique = values.distinctBy { it.hit?.let { hit -> "${hit.kind}:${hit.id}" } ?: "query:${it.query}" }
        if (source == Source.Apple) return unique.take(8)
        val groups = unique.groupBy { it.hit?.kind }.values.map { it.iterator() }
        return buildList {
            while (size < 8 && groups.any { it.hasNext() }) {
                for (group in groups) {
                    if (size == 8) break
                    if (group.hasNext()) add(group.next())
                }
            }
        }
    }

    private fun qqHit(kind: Kind, raw: JsonObject, suggestion: Boolean = false): CatalogHit? {
        val id = raw.text(if (kind == Kind.Video) "vid" else if (kind == Kind.Song && !suggestion || kind == Kind.Playlist) "id" else "mid")
            .ifBlank { raw.text("id").ifBlank { raw.text("mid") } }
        if (id == "0" || !validCatalogId(Source.QQ, kind.id, id)) return null
        val artists = (raw["artists"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.text("name") }.joinToString(" / ")
        val title = appendCatalogSubtitle(raw.text("name").ifBlank { id }, raw.text("subtitle").ifBlank { raw.text("subTitle") })
        if (kind == Kind.Song) {
            if (!suggestion) return trackHit(json.decodeFromJsonElement<QqSong>(raw).toTrack())
            val artist = raw.text("artist").ifBlank { artists }
            val album = raw.text("album")
            val artwork = raw.text("cover").replace("{w}", "500").replace("{h}", "500").takeIf { it.isNotBlank() }
            return trackHit(Track(id, Source.QQ, title, artist, album, artwork, raw.text("durationMs").toLongOrNull() ?: 0L,
                albumId = raw.text("albumMid"), albumArtist = raw.text("albumArtist"),
                discNumber = raw.positiveIndex("discNumber"), trackNumber = raw.positiveIndex("trackNumber")))
        }
        val art = raw.text(if (kind == Kind.Artist) "avatar" else "cover").replace("{w}", "500").replace("{h}", "500")
        val person = raw.text("artist").ifBlank {
            if (kind == Kind.Video) raw.text("singer_name") else raw.text("creator")
        }.ifBlank { artists }
        return CatalogHit(Source.QQ, kind.id, id, title,
            person, art.takeIf { it.isNotBlank() }, attributes = raw)
    }

    private fun appleKind(key: String): Kind? = when (key) {
        "song", "songs" -> Kind.Song
        "artist", "artists" -> Kind.Artist
        "album", "albums" -> Kind.Album
        "playlist", "playlists" -> Kind.Playlist
        "music_video", "music-videos", "mv", "mvs" -> Kind.Video
        else -> null
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    companion object {
        fun supports(source: Source, kind: Kind?): Boolean = when (kind) {
            Kind.Podcast -> source == Source.Netease
            Kind.Video -> source != Source.Netease
            else -> true
        }
        fun trackHit(track: Track) = CatalogHit(track.source, "song", track.id, track.title, track.artist, track.artwork(500), track,
            detailOnly = false, country = if (track.source == Source.Apple) track.country.normalizedAppleCountry() else null)
        fun appleHit(resource: AppleCatalogResource, fallbackCountry: String?): CatalogHit {
            val country = resource.catalogCountry(fallbackCountry)
            return CatalogHit(Source.Apple,
                when (resource.type) { "songs" -> "song"; "artists" -> "artist"; "albums" -> "album"; "playlists" -> "playlist";
                    "music-videos" -> "music-video"; "stations" -> "station"; "uploaded-videos" -> "post"; else -> resource.type },
                resource.id, resource.name, resource.artist, resource.artworkUrl(500),
                resource.toTrack(country), resource.contentRating,
                resource.type != "songs", resource.attributes, country = country)
        }
    }
}

package io.github.kid141252010.fantastic.data

import io.github.kid141252010.fantastic.data.AppleCatalogRequests.requestUrl as catalogRequestUrl
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.entityParams
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.SEARCH_TYPES
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.SEARCH_PAGE_PARAMS
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.TRACK_PARAMS
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.SUGGESTION_PARAMS
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.CATEGORY_PARAMS
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.GROUPING_PARAMS
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.ROOM_PARAMS
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.MULTIROOM_PARAMS
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.CURATOR_PARAMS
import io.github.kid141252010.fantastic.data.AppleCatalogRequests.CHART_PARAMS
import android.util.AtomicFile
import android.util.Base64
import android.util.Log
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.apple.runtime.AppleDeviceTransport
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeClient
import io.github.kid141252010.fantastic.apple.runtime.AppleLoginState
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeAvailability
import io.github.kid141252010.fantastic.apple.runtime.AppleRuntimeSnapshot
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import io.github.kid141252010.fantastic.readOnRoute
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Native Apple catalogue client. Public catalog routes use an isolated Apple developer-token
 * transport; subscriber data and personal-library routes retain the signed-in account transport.
 * Public search uses the selected storefront without changing account region or session state.
 * Pass a language returned by [catalogLanguage] to catalogue methods. A null language leaves Apple's
 * storefront default in effect. Attribute/editorial JSON is retained, including unfamiliar resource types.
 *
 * The upstream Fantastic contracts for account-only data are pinned at:
 * https://github.com/kid141252010/Fantastic/blob/f1ecbdd0654ec1efc6d8248cfe14925fddcc88cd/src/lib.rs
 * and web/amp.mjs, web/views/{search-results,home,browse,categories,album,artist,playlist}.mjs.
 */
class AppleCatalogApi internal constructor(
    private val api: FantasticApi,
    private val prefs: Prefs,
    motionArtworkIndex: File,
    private val accountRuntime: AppleRuntimeClient,
) {
    internal var deviceAccountKey: () -> String? = { null }
    internal var deviceHttp: AppleDeviceHttp? = null
    private val accountClient = api.client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val publicCatalog = ApplePublicCatalogClient()
    private val accountStorefrontMutex = Mutex()
    private data class AccountStorefrontKey(
        val accountId: String,
        val storefront: String,
        val runtimeEpoch: Long,
        val generation: Long,
        val revision: Long,
    )
    private var accountStorefrontCache: Pair<AccountStorefrontKey, String>? = null
    internal data class AccountRegionKey(
        val account: String,
        val epoch: Long,
        val generation: Long,
        val storefront: String?,
    )

    internal data class AccountRegion(
        val key: AccountRegionKey? = null,
        val country: String? = null,
        val loading: Boolean = false,
        val failed: Boolean = false,
    )

    private val accountRegionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val accountRegionMutex = Mutex()
    private val mutableAccountRegion = MutableStateFlow(AccountRegion())
    internal val accountRegionState = mutableAccountRegion.asStateFlow()

    internal fun accountRegionKey(account: AppleRuntimeSnapshot = accountRuntime.state.value): AccountRegionKey? =
        account.accountKey?.takeIf {
            it.isNotBlank() && account.login == AppleLoginState.SignedIn && account.availability == AppleRuntimeAvailability.Ready
        }?.let { AccountRegionKey(it, account.runtimeEpoch, account.loginGeneration, account.storefront) }

    internal fun accountRegionFor(account: AppleRuntimeSnapshot = accountRuntime.state.value): AccountRegion {
        val key = accountRegionKey(account)
        return mutableAccountRegion.value.takeIf { it.key == key }
            ?: AccountRegion(key, key?.storefront.normalizedAppleCountry(), loading = key != null)
    }

    /** Account defaults are process-local; manual search and anonymous/server preferences stay separate. */
    internal fun catalogStorefront(): String = accountRegionFor().country ?: prefs.storefront

    internal fun startAccountRegionUpdates() {
        // The initial binding probes the stored session asynchronously. Keep it until the first
        // result and its region have arrived, even if no foreground screen requires a lease.
        val startup = "catalog-region-startup"
        accountRuntime.retainLease(startup)
        accountRegionScope.launch {
            var restoring = true
            accountRuntime.state.filter { it.availability != AppleRuntimeAvailability.Starting }
                .map(::accountRegionKey).distinctUntilChanged().collectLatest { key ->
                    mutableAccountRegion.value = AccountRegion(key, key?.storefront.normalizedAppleCountry(), loading = key != null)
                    try {
                        if (key != null) resolveAccountRegion(key)
                    } finally {
                        if (restoring) {
                            restoring = false
                            accountRuntime.releaseLease(startup)
                        }
                    }
                }
        }
    }

    internal fun retryAccountRegion() {
        val key = accountRegionKey() ?: return
        accountRegionScope.launch { resolveAccountRegion(key) }
    }

    private suspend fun resolveAccountRegion(key: AccountRegionKey) = accountRegionMutex.withLock {
        if (accountRegionKey() != key) return@withLock
        val current = accountRegionFor()
        if (current.country != null) {
            mutableAccountRegion.value = current.copy(loading = false, failed = false)
            return@withLock
        }
        mutableAccountRegion.value = AccountRegion(key, loading = true)
        try {
            accountSearchStorefront()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (accountRegionKey() == key) mutableAccountRegion.value = AccountRegion(key, failed = true)
        } finally {
            if (accountRegionKey() == key) mutableAccountRegion.value = accountRegionFor().copy(loading = false)
        }
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val motionArtworkFile = AtomicFile(motionArtworkIndex)
    private val motionArtworkMutex = Mutex()
    private var loadedMotionArtwork: LinkedHashMap<String, AppleMotionArtwork>? = null
    internal val motionDiagnostics = AppleMotionDiagnostics()
    private val lyricsClient: OkHttpClient = api.client.newBuilder()
        .readTimeout(api.client.callTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .build()

    internal fun originCacheKey(): String? = deviceAccountKey()?.takeIf(String::isNotBlank)?.let { "device:$it" }

    private data class RequestSource(val identity: String)

    private fun captureSource(expectedIdentity: String? = null): RequestSource {
        val identity = originCacheKey() ?: throw IOException(BackendText.appleDeviceRuntimeUnavailable)
        val source = RequestSource(identity)
        if (expectedIdentity != null && source.identity != expectedIdentity) throw IOException(BackendText.appleCacheSourceMismatch)
        ensureSource(source)
        return source
    }

    private fun ensureSource(source: RequestSource) {
        val current = originCacheKey() == source.identity
        if (!current) throw IOException(BackendText.appleCacheSourceMismatch)
    }

    enum class Entity(val route: String) {
        Song("songs"), Album("albums"), Artist("artists"), Playlist("playlists"),
        MusicVideo("music-videos"), UploadedVideo("uploaded-videos"), Station("stations"),
    }

    enum class Editorial(val route: String) {
        Grouping("groupings"), Room("rooms"), MultiRoom("multirooms"),
    }

    /** Public metadata is anonymous; personal and subscriber routes remain session-fenced. */
    suspend fun request(
        path: String,
        params: Map<String, String> = emptyMap(),
        language: String? = null,
    ): AppleCatalogResponse {
        val url = requestUrl(path, params, language)
        return if (url.encodedPath == "/v1/me" || url.encodedPath.startsWith("/v1/me/") ||
            appleCatalogLyricsEndpoint(url.encodedPath)) request(url, captureSource()) else requestPublic(url)
    }

    private suspend fun request(path: String, params: Map<String, String>, language: String?, source: RequestSource): AppleCatalogResponse =
        request(requestUrl(path, params, language), source)

    private suspend fun requestPublic(url: HttpUrl): AppleCatalogResponse {
        val body = publicCatalog.requestJson(url)
        return json.decodeFromJsonElement<AppleCatalogResponse>(body).copy(
            raw = body,
            requestStorefront = REQUEST_COUNTRY.find(url.encodedPath)?.groupValues?.get(1).normalizedAppleCountry(),
        )
    }

    private suspend fun request(url: HttpUrl, source: RequestSource): AppleCatalogResponse {
        val body = requestJson(url, source)
        ensureSource(source)
        return json.decodeFromJsonElement<AppleCatalogResponse>(body).copy(
            raw = body,
            requestStorefront = REQUEST_COUNTRY.find(url.encodedPath)?.groupValues?.get(1).normalizedAppleCountry(),
        )
    }

    private fun requestUrl(path: String, params: Map<String, String>, language: String?): HttpUrl = try {
        catalogRequestUrl(path, params, language)
    } catch (error: IllegalArgumentException) {
        throw IllegalArgumentException(BackendText.appleCatalogPathInvalid, error)
    }



    suspend fun search(
        term: String,
        types: List<Entity> = SEARCH_TYPES,
        limit: Int = SEARCH_LIMIT,
        storefront: String,
        language: String? = null,
    ): AppleSearchResult {
        require(term.isNotBlank()) { BackendText.catalogSearchTermEmpty }
        require(types.isNotEmpty() && limit in 1..SEARCH_LIMIT)
        val country = country(storefront)
        val url = searchUrl("${catalog(country)}/search", SEARCH_PAGE_PARAMS + mapOf(
            "term" to term, "types" to types.joinToString(",") { it.route }, "limit" to limit.toString(),
        ), language, country)
        return searchResult(requestPublic(url))
    }

    /** Search next URLs omit essential parameters; upstream search-results.mjs restores these too. */
    suspend fun searchPage(next: String, storefront: String, language: String? = null): AppleSearchResult {
        val country = country(storefront)
        return searchResult(requestPublic(searchUrl(next, SEARCH_PAGE_PARAMS, language, country)))
    }

    suspend fun searchTop(
        term: String,
        offset: Int = 0,
        limit: Int = SEARCH_LIMIT,
        storefront: String,
        next: String? = null,
        language: String? = null,
    ): AppleSearchResult {
        require(term.isNotBlank()) { BackendText.catalogSearchTermEmpty }
        require(offset >= 0 && limit in 1..SEARCH_LIMIT)
        val params = SEARCH_PAGE_PARAMS.toMutableMap().apply {
            put("term", term)
            put("types", SEARCH_TYPES.joinToString(",") { it.route })
            put("groups", "top")
            put("limit", limit.toString())
            if (next == null) put("offset", offset.toString())
        }
        val country = country(storefront)
        val url = searchUrl(next ?: "${catalog(country)}/search", params, language, country)
        return searchResult(requestPublic(url))
    }

    suspend fun suggestions(
        term: String,
        storefront: String,
        language: String? = null,
    ): List<AppleSearchSuggestion> {
        require(term.isNotBlank()) { BackendText.catalogSearchTermEmpty }
        val country = country(storefront)
        val url = searchUrl("${catalog(country)}/search/suggestions", SUGGESTION_PARAMS + ("term" to term), language, country)
        val response = requestPublic(url)
        return (response.results["suggestions"] as? JsonArray).orEmpty().map {
            json.decodeFromJsonElement<AppleSearchSuggestion>(it)
        }
    }


    /** Songs include album, artist, credit and video relationships; collections include tracks/views. */
    suspend fun entity(
        type: Entity,
        id: String,
        storefront: String = catalogStorefront(),
        language: String? = null,
        params: Map<String, String> = emptyMap(),
    ): AppleCatalogResource = entity(type, id, storefront, null, language, params)

    private suspend fun entity(
        type: Entity,
        id: String,
        storefront: String,
        source: RequestSource?,
        language: String? = null,
        params: Map<String, String> = emptyMap(),
    ): AppleCatalogResource {
        val path = "${catalog(storefront)}/${type.route}/${segment(id)}"
        val defaults = entityParams(type)
        val query = if (params.isEmpty()) defaults else defaults + params
        val response = if (source == null) request(path, query, language) else request(path, query, language, source)
        return response.data.firstOrNull { it.id == id }
            ?: throw IOException(BackendText.appleCatalogResourceNotFound)
    }

    internal suspend fun songCredits(id: String, storefront: String): List<SongCreditSection> {
        val path = "${catalog(storefront)}/${Entity.Song.route}/${segment(id)}"
        val response = try {
            request(path, mapOf("include" to "credits", "extend[role-categories]" to "titleInTitleCase,title"), null)
        } catch (error: AppleCatalogHttpException) {
            if (error.statusCode != 400) throw error
            request(path, emptyMap(), null)
        }
        val song = response.data.firstOrNull { it.id == id && it.type == Entity.Song.route }
            ?: throw IOException(BackendText.appleCatalogResourceNotFound)
        val sections = song.relationships["credits"]?.data.orEmpty().mapNotNull { category ->
            if (category.type != "role-categories") return@mapNotNull null
            val artists = category.relationships["credit-artists"]?.data ?: return@mapNotNull null
            val entries = buildSet {
                for (artist in artists) {
                    if (artist.type != "credit-artists") continue
                    val name = artist.attributes.nonBlankString("name")?.trim() ?: continue
                    val roles = (artist.attributes["roleNames"] as? JsonArray)?.mapNotNullTo(LinkedHashSet()) { value ->
                        (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                    }?.toList().orEmpty()
                    add(SongCredit(name, roles))
                }
            }
            if (entries.isEmpty()) return@mapNotNull null
            val title = category.attributes.nonBlankString("titleInTitleCase")
                ?: category.attributes.nonBlankString("title")
            SongCreditSection(title?.trim(), entries.toList())
        }
        if (sections.isNotEmpty()) return sections
        val composer = song.attributes.nonBlankString("composerName") ?: return emptyList()
        return listOf(SongCreditSection(null, listOf(SongCredit(composer, listOf("作曲")))))
    }

    /** Batch lookup; API limits remain type-specific and are not silently truncated. */
    suspend fun entities(
        type: Entity,
        ids: List<String>,
        storefront: String = catalogStorefront(),
        language: String? = null,
        params: Map<String, String> = emptyMap(),
    ): AppleCatalogResponse {
        require(ids.isNotEmpty())
        ids.forEach { segment(it) }
        return request("${catalog(storefront)}/${type.route}", entityParams(type) + params + ("ids" to ids.joinToString(",")), language)
    }

    /** Follow an opaque next URL only through the same endpoint-specific query policy. */
    suspend fun page(
        next: String,
        language: String? = null,
        params: Map<String, String> = emptyMap(),
    ): AppleCatalogResponse = request(next, params, language)
    /** Track pagination for either album or playlist relationships. Does not fetch all pages eagerly. */
    suspend fun trackPage(next: String, language: String? = null): AppleCatalogResponse =
        page(next, language, TRACK_PARAMS + ("extend" to "extendedAssetUrls"))

    suspend fun browse(storefront: String = catalogStorefront(), language: String? = null): AppleCatalogResponse =
        grouping("music", storefront, language)

    /** Public editorial radio catalogue. Personal station authentication/playback belongs to the player. */
    suspend fun radio(storefront: String = catalogStorefront(), language: String? = null): AppleCatalogResponse =
        grouping("radio", storefront, language)

    private suspend fun grouping(name: String, storefront: String, language: String?): AppleCatalogResponse =
        request("/v1/editorial/${country(storefront)}/groupings", GROUPING_PARAMS + ("name" to name), language)

    suspend fun editorial(
        type: Editorial,
        id: String,
        storefront: String = catalogStorefront(),
        language: String? = null,
    ): AppleCatalogResponse {
        val params = when (type) {
            Editorial.Grouping -> GROUPING_PARAMS + ("include[groupings]" to "curator")
            Editorial.Room -> ROOM_PARAMS
            Editorial.MultiRoom -> MULTIROOM_PARAMS
        }
        return request("/v1/editorial/${country(storefront)}/${type.route}/${segment(id)}", params, language)
    }

    suspend fun curator(
        id: String,
        storefront: String = catalogStorefront(),
        language: String? = null,
    ): AppleCatalogResponse = request(catalog(storefront), CURATOR_PARAMS + mapOf(
        "ids[curators]" to segment(id), "ids[apple-curators]" to id,
    ), language)

    /** Includes cityCharts and dailyGlobalTopCharts in results, without flattening away chart metadata. */
    suspend fun charts(
        genre: String = "34",
        limit: Int = SEARCH_LIMIT,
        storefront: String = catalogStorefront(),
        language: String? = null,
    ): AppleCatalogResponse {
        require(limit in 1..SEARCH_LIMIT)
        return request("${catalog(storefront)}/charts", CHART_PARAMS + mapOf("genre" to genre, "limit" to limit.toString()), language)
    }

    suspend fun genres(storefront: String = catalogStorefront(), language: String? = null): AppleCatalogResponse =
        request("${catalog(storefront)}/genres", language = language)

    /** Search landing is a Web AMP recommendation feed, not the account's personal Home feed. */
    suspend fun categories(storefront: String = catalogStorefront(), language: String? = null): AppleCatalogResponse =
        request("/v1/recommendations/${country(storefront)}", CATEGORY_PARAMS, language)
    /**
     * Personal recommendations for the signed-in Apple Music account.
     *
     * `/v1/me/recommendations` has no storefront path because the account token scopes it; the
     * returned catalogue hrefs identify the account's real region, with [accountStorefront] only
     * as a normalized fallback. [Prefs.storefront] is never substituted and no country is
     * hardcoded. This path never reads the configured Fantastic server.
     */
    suspend fun homeRecommendations(accountStorefront: String? = null): List<CatalogHit> {
        val source = try {
            captureSource()
        } catch (error: IOException) {
            throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.Protocol, cause = error)
        }
        val http = deviceHttp
            ?: throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.MissingToken)
        try {
            http.requireAccountToken()
        } catch (error: AppleAccountTokenMissingException) {
            throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.MissingToken, cause = error)
        }
        val response = try {
            request("/v1/me/recommendations", emptyMap(), null, source)
        } catch (error: AppleCatalogHttpException) {
            throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.Http, error.statusCode, error)
        } catch (error: AppleAccountTokenMissingException) {
            throw AppleHomeRecommendationException(AppleHomeRecommendationFailure.MissingToken, cause = error)
        }
        return response.toAppleHomeRecommendations(accountStorefront)
    }

    /** Public Apple storefront pages and language metadata; no account or Fantastic server required. */
    suspend fun storefronts(): List<AppleStorefront> {
        val result = linkedMapOf<String, AppleStorefront>()
        val seen = hashSetOf<String>()
        var next: String? = "/v1/storefronts"
        while (next != null) {
            val path = next
            if (!seen.add(path)) throw IOException(BackendText.appleStorefrontPageRepeated)
            val response = requestPublic(requestUrl(path, emptyMap(), null))
            for (resource in response.data) {
                val tags = resource.attributes.strings("supportedLanguageTags")
                if (tags.isEmpty()) continue
                val id = resource.id.lowercase(Locale.ROOT)
                result[id] = AppleStorefront(id, resource.name, tags,
                    resource.attributes.text("defaultLanguageTag") ?: tags.first())
            }
            next = response.next?.takeIf { it.isNotBlank() }
        }
        if (result.isEmpty()) throw IOException(BackendText.appleStorefrontsEmpty)
        return result.values.toList()
    }


    /** Unsupported selections resolve to the storefront default, not an unrelated device locale. */
    suspend fun catalogLanguage(preferred: String? = null, storefront: String = catalogStorefront()): String? {
        val cc = country(storefront)
        val info = storefronts().firstOrNull { it.id == cc } ?: return null
        return preferred?.takeIf { it in info.supportedLanguageTags } ?: info.defaultLanguageTag
    }


    private suspend fun fetchApple(url: HttpUrl, source: RequestSource): HttpBody {
        ensureSource(source)
        val expectedAccount = source.identity.removePrefix("device:")
        val reply = (deviceHttp ?: throw IOException(BackendText.appleDeviceRuntimeUnavailable))
            .request(url, expectedAccount = expectedAccount)
        ensureSource(source)
        return HttpBody(reply.code, reply.body, reply.retryAfter)
    }

    /** Original TTML uses the local account when present, otherwise the configured Fantastic server. */
    suspend fun songTtml(
        id: String,
        options: AppleLyricsOptions,
        storefront: String = prefs.storefront,
        expectedIdentity: String? = null,
    ): String? {
        require(id.isNotEmpty() && id.all { it in '0'..'9' }) { BackendText.appleSongIdInvalid }
        require(isValidAppleLyricsTag(options.language) && isValidAppleLyricsTag(options.script)) {
            BackendText.appleLyricsTagsInvalid
        }
        if (expectedIdentity == null && originCacheKey() == null) return api.serverAppleLyrics(id, options)
        val source = captureSource(expectedIdentity)
        val url = requestUrl("${catalog(storefront)}/songs/${segment(id)}/syllable-lyrics", mapOf(
            "l[lyrics]" to options.language,
            "l[script]" to options.script,
            "extend" to "ttmlLocalizations",
        ), null)
        val response = fetchApple(url, source)
        ensureSource(source)
        if (response.code == 404 || response.code == 204) return null
        if (response.code !in 200..299) throw httpFailure(response)
        val body = json.parseToJsonElement(response.body) as? JsonObject
            ?: throw IOException(BackendText.catalogNotObject)
        return (body["data"] as? JsonArray)?.firstNotNullOfOrNull { item ->
            val attributes = (item as? JsonObject)?.get("attributes") as? JsonObject
            attributes?.nonBlankString("ttmlLocalizations") ?: attributes?.nonBlankString("ttml")
        }
    }


    suspend fun playerMotionArtwork(track: Track): AppleMotionArtwork? {
        if (track.source != Source.Apple) return null
        val songCountry = track.country.normalizedAppleCountry() ?: catalogStorefront()
        val knownAlbumId = track.albumId.takeIf(String::isMotionCatalogId)
        motionDiagnostics.record("lookup start album_known=${knownAlbumId != null} scope=public")
        val songKey = if (knownAlbumId == null) {
            if (!track.id.isMotionCatalogId()) {
                motionDiagnostics.record("lookup unavailable reason=invalid_song_id")
                return null
            }
            val key = motionArtworkKey(APPLE_PUBLIC_MOTION_NAMESPACE, songCountry, "song", track.id)
            readMotionArtwork(key)?.let { cached ->
                motionDiagnostics.record("lookup result=cache scope=song tall=${cached.tall != null} square=${cached.square != null}")
                return cached
            }
            key
        } else null
        val relation = if (knownAlbumId == null) {
            val song = request("${catalog(songCountry)}/songs/${track.id}", mapOf("include" to "albums"))
                .data.firstOrNull { it.type == "songs" && it.id == track.id }
                ?: throw IOException(BackendText.appleCatalogResourceNotFound)
            song.relationships["albums"]?.data?.firstOrNull { it.type == "albums" && it.id.isMotionCatalogId() }
        } else null
        val albumId = knownAlbumId ?: relation?.id ?: run {
            motionDiagnostics.record("lookup unavailable reason=album_id_missing")
            return null
        }
        val storefront = if (relation != null) relation.catalogCountry(songCountry) ?: songCountry
            else track.albumCountry.normalizedAppleCountry() ?: songCountry
        val albumKey = motionArtworkKey(APPLE_PUBLIC_MOTION_NAMESPACE, storefront, "album", albumId)
        val cachedAlbum = readMotionArtwork(albumKey)
        if (cachedAlbum != null && songKey == null) {
            motionDiagnostics.record("lookup result=cache scope=album tall=${cachedAlbum.tall != null} square=${cachedAlbum.square != null}")
            return cachedAlbum
        }

        val artwork = cachedAlbum ?: run {
            val url = AppleCatalogRequests.motionAlbumUrl("${catalog(storefront)}/albums/$albumId")
            val album = requestPublic(url).data.firstOrNull { it.type == "albums" && it.id == albumId }
                ?: throw IOException(BackendText.appleCatalogResourceNotFound)
            val editorial = album.attributes["editorialVideo"] as? JsonObject ?: run {
                motionDiagnostics.record("lookup empty reason=editorial_video_missing")
                return null
            }
            val tall = editorial.motionVariant(MOTION_TALL_KEYS, previewHeight = 1440)
            val square = editorial.motionVariant(MOTION_SQUARE_KEYS, previewHeight = 1080)
            if (tall == null && square == null) {
                motionDiagnostics.record("lookup empty reason=no_trusted_variant")
                return null
            }
            AppleMotionArtwork(tall, square)
        }
        motionDiagnostics.record("lookup result=available source=${if (cachedAlbum == null) "api" else "cache"} tall=${artwork.tall != null} square=${artwork.square != null}")
        updateMotionArtwork { entries ->
            entries.putRecentMotionArtwork(albumKey, artwork)
            if (songKey != null) entries.putRecentMotionArtwork(songKey, artwork)
            true
        }
        return artwork
    }

    private suspend fun readMotionArtwork(key: String): AppleMotionArtwork? = withContext(Dispatchers.IO) {
        motionArtworkMutex.withLock { motionArtworkEntries()[key] }
    }

    // One playlist can be indexed by both song and album. Never pin a failed URL across launches.
    internal suspend fun discardMotionArtwork(url: String) = updateMotionArtwork { entries ->
        entries.values.removeAll { it.tall?.hlsMasterUrl == url || it.square?.hlsMasterUrl == url }
    }

    private suspend fun updateMotionArtwork(
        update: (LinkedHashMap<String, AppleMotionArtwork>) -> Boolean,
    ) = withContext(Dispatchers.IO) {
        motionArtworkMutex.withLock {
            ensureActive()
            val entries = motionArtworkEntries()
            if (!update(entries)) return@withLock
            try {
                val stream = motionArtworkFile.startWrite()
                try {
                    val snapshot = entries.map { (key, value) -> CachedMotionArtwork(key, value) }
                    stream.write(json.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
                    motionArtworkFile.finishWrite(stream)
                } catch (error: Exception) {
                    motionArtworkFile.failWrite(stream)
                    throw error
                }
            } catch (error: Exception) {
                Log.w("FantasticMotion", "Could not save artwork index", error)
            }
        }
    }

    // All callers hold the index mutex on IO.
    private fun motionArtworkEntries(): LinkedHashMap<String, AppleMotionArtwork> {
        loadedMotionArtwork?.let { return it }
        val entries = LinkedHashMap<String, AppleMotionArtwork>()
        try {
            val snapshot = motionArtworkFile.openRead().use {
                json.decodeFromString<List<CachedMotionArtwork>>(it.reader(Charsets.UTF_8).readText())
            }
            for (entry in snapshot) {
                val tall = entry.artwork.tall?.validatedCachedVariant()
                val square = entry.artwork.square?.validatedCachedVariant()
                if (tall != null || square != null) {
                    entries.putRecentMotionArtwork(entry.key, AppleMotionArtwork(tall, square))
                }
            }
        } catch (error: FileNotFoundException) {
            if (motionArtworkFile.baseFile.exists()) Log.w("FantasticMotion", "Could not open artwork index", error)
        } catch (error: Exception) {
            Log.w("FantasticMotion", "Could not read artwork index (${error.javaClass.simpleName})")
        }
        loadedMotionArtwork = entries
        return entries
    }

    /** Public community TTML has no dependency on the Apple account or its transport. */
    internal suspend fun communitySongTtml(id: String): String? {
        require(id.isNotEmpty() && id.all { it in '0'..'9' }) { BackendText.appleSongIdInvalid }
        val url = AMLL_LYRICS_ENDPOINT.newBuilder().addQueryParameter("appleMusicId", id).build()
        val response = fetch(url, lyricsClient)
        if (response.code == 404 || response.code == 204) return null
        if (response.code !in 200..299) throw ProviderHttpException(response.code)
        val body = try {
            json.parseToJsonElement(response.body) as? JsonObject
        } catch (error: SerializationException) {
            throw IOException(BackendText.communityLyricsJsonInvalid("AMLL"), error)
        } ?: throw IOException(BackendText.communityLyricsNotObject("AMLL"))
        return (body["data"] as? JsonObject)?.text("lyrics")?.takeIf { it.isNotBlank() }
    }

    private fun searchResult(response: AppleCatalogResponse): AppleSearchResult {
        val order = ((response.meta["results"] as? JsonObject)?.get("order") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val keys = (order + response.results.keys).distinct()
        val groups = keys.mapNotNull { key ->
            val value = response.results[key] as? JsonObject ?: return@mapNotNull null
            if (value["data"] !is JsonArray) return@mapNotNull null
            AppleSearchGroup(key, json.decodeFromJsonElement<AppleCatalogPage>(value))
        }
        return AppleSearchResult(groups, response)
    }

    /** Only the selected storefront's search routes are allowed, including opaque next URLs. */
    private fun searchUrl(path: String, params: Map<String, String>, language: String?, storefront: String): HttpUrl {
        val parsed = APPLE_CATALOG_BASE.resolve(path)
            ?: throw IllegalArgumentException(BackendText.appleCatalogPathInvalid)
        require(parsed.scheme == "https" && parsed.host == APPLE_CATALOG_BASE.host &&
            parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.port == 443) {
            BackendText.appleCatalogPathInvalid
        }
        val route = parsed.encodedPath
        val searchPath = "${catalog(storefront)}/search"
        require(!path.contains('#') && !route.contains("..") &&
            (route == searchPath || route == "$searchPath/suggestions")) {
            BackendText.appleCatalogPathInvalid
        }
        return requestUrl(path, params, language)
    }


    private suspend fun requestSearchJson(
        url: HttpUrl,
        transport: AppleDeviceTransport,
        musicUserToken: String? = null,
    ): JsonObject {
        val route = appleCatalogRoute(url)
        val session = accountRuntime.catalogDiagnosticSession()
        val limit = url.queryParameter("limit")?.toIntOrNull() ?: 0
        if (appleTransportToken(transport.developerToken) == null) {
            PlaybackDebugDiagnostics.appleCatalog(route, step = PlaybackDebugDiagnostics.APPLE_STEP_TOKEN_NOT_SENT,
                limit = limit, session = session)
            throw AppleCatalogTokenMissingException()
        }
        var attempt = 0
        while (true) {
            accountRuntime.requireCurrent(transport)
            PlaybackDebugDiagnostics.appleCatalog(route, step = 4, limit = limit, session = session)
            val response = try {
                fetch(url, accountClient, transport.developerToken, musicUserToken)
            } catch (error: AppleCatalogTokenMissingException) {
                throw error
            } catch (error: IOException) {
                PlaybackDebugDiagnostics.appleCatalog(route, step = 8, limit = limit, session = session)
                accountRuntime.requireCurrent(transport)
                if (attempt >= 3) throw error
                delay(500L shl attempt++)
                continue
            }
            accountRuntime.requireCurrent(transport)
            if (BuildConfig.DEBUG) {
                PlaybackDebugDiagnostics.appleCatalog(route,
                    step = if (response.code in 200..299) 5 else PlaybackDebugDiagnostics.APPLE_STEP_REQUEST_REJECTED,
                    httpStatus = response.code,
                    appleCode = if (response.code in 200..299) 0 else appleCatalogErrorCode(response.body),
                    limit = limit, session = session)
            }
            if (response.code in RETRY_STATUS && attempt < 3) {
                val retryAfter = response.retryAfter?.toLongOrNull()?.coerceIn(0, 32)?.times(1000L) ?: 0L
                delay(maxOf(500L shl attempt++, retryAfter))
                continue
            }
            if (response.code !in 200..299) throw httpFailure(response)
            try {
                val body = json.parseToJsonElement(response.body) as? JsonObject
                    ?: throw IOException(BackendText.catalogNotObject)
                PlaybackDebugDiagnostics.appleCatalog(route, step = 6, httpStatus = response.code, limit = limit, session = session)
                return body
            } catch (error: SerializationException) {
                PlaybackDebugDiagnostics.appleCatalog(route, step = 7, httpStatus = response.code, limit = limit, session = session)
                if (attempt >= 3) throw IOException(BackendText.catalogJsonInvalid, error)
            } catch (error: IOException) {
                PlaybackDebugDiagnostics.appleCatalog(route, step = 7, httpStatus = response.code, limit = limit, session = session)
                if (attempt >= 3) throw error
            }
            delay(500L shl attempt++)
        }
    }

    private suspend fun requestJson(initialUrl: HttpUrl, source: RequestSource): JsonObject {
        var url = initialUrl
        var attempt = 0
        var languageFallback = false
        while (true) {
            ensureSource(source)
            val response = try {
                fetchApple(url, source)
            } catch (error: AppleAccountTokenMissingException) {
                ensureSource(source)
                throw error
            } catch (error: AppleCatalogTokenMissingException) {
                ensureSource(source)
                throw error
            } catch (error: IOException) {
                ensureSource(source)
                if (attempt >= 3) throw error
                delay(500L shl attempt++)
                ensureSource(source)
                continue
            }
            ensureSource(source)
            if (response.code == 400 && !languageFallback && url.queryParameter("l") != null) {
                languageFallback = true
                url = url.newBuilder().removeAllQueryParameters("l").build()
                continue
            }
            if (response.code in RETRY_STATUS && attempt < 3) {
                val retryAfter = response.retryAfter?.toLongOrNull()?.coerceIn(0, 32)?.times(1000L) ?: 0L
                delay(maxOf(500L shl attempt++, retryAfter))
                ensureSource(source)
                continue
            }
            if (response.code !in 200..299) throw httpFailure(response)
            try {
                return json.parseToJsonElement(response.body) as? JsonObject
                    ?: throw IOException(BackendText.catalogNotObject)
            } catch (error: SerializationException) {
                if (attempt >= 3) throw IOException(BackendText.catalogJsonInvalid, error)
            } catch (error: IOException) {
                if (attempt >= 3) throw error
            }
            delay(500L shl attempt++)
            ensureSource(source)
        }
    }

    private fun httpFailure(response: HttpBody): AppleCatalogHttpException {
        val message = try {
            (json.parseToJsonElement(response.body) as? JsonObject)?.text("msg")
                ?.substringBefore('\n')?.substringBefore('\r')?.trim()?.take(320)?.takeIf { it.isNotEmpty() }
        } catch (_: SerializationException) {
            null
        }
        return AppleCatalogHttpException(response.code, message, appleCatalogErrorCode(response.body))
    }

    private data class HttpBody(val code: Int, val body: String, val retryAfter: String?)

    private suspend fun fetch(
        url: HttpUrl,
        client: OkHttpClient = api.client,
        developerToken: String? = null,
        musicUserToken: String? = null,
    ): HttpBody {
        val builder = if (developerToken != null) appleCatalogRequest(url, developerToken, musicUserToken)
            else Request.Builder().url(url).get()
        return client.readOnRoute(builder.build()) { HttpBody(it.code, it.body?.string().orEmpty(), it.header("Retry-After")) }
    }

    /** The transport and both tokens belong to the isolated, session-fenced Hiro service. */
    private suspend fun <T> withSearchAccount(
        route: Int,
        storefrontOverride: String? = null,
        block: suspend (AppleDeviceTransport, String) -> T,
    ): T {
        PlaybackDebugDiagnostics.appleCatalog(route, step = 1, session = accountRuntime.catalogDiagnosticSession())
        val consumer = "catalog-search:${UUID.randomUUID()}"
        accountRuntime.retainLease(consumer)
        try {
            val transport = accountRuntime.transport(catalogRoute = route)
            PlaybackDebugDiagnostics.appleCatalog(route, step = 2, session = accountRuntime.catalogDiagnosticSession())
            val storefront = storefrontOverride?.let(::country) ?: accountStorefront(transport)
            accountRuntime.requireCurrent(transport)
            PlaybackDebugDiagnostics.appleCatalog(route, step = 3, session = accountRuntime.catalogDiagnosticSession())
            return block(transport, storefront).also { accountRuntime.requireCurrent(transport) }
        } finally {
            accountRuntime.releaseLease(consumer)
        }
    }

    private suspend fun accountStorefront(transport: AppleDeviceTransport): String {
        transport.storefront.normalizedAppleCountry()?.let { return it }
        if (!NUMERIC_STOREFRONT.matches(transport.storefront)) {
            throw IOException(BackendText.appleAccountStorefrontMissing)
        }
        if (transport.musicUserToken.isBlank()) {
            PlaybackDebugDiagnostics.appleCatalog(route = 4, step = PlaybackDebugDiagnostics.APPLE_STEP_TOKEN_NOT_SENT,
                session = accountRuntime.catalogDiagnosticSession())
            throw AppleAccountTokenMissingException()
        }
        val key = AccountStorefrontKey(transport.accountId, transport.storefront, transport.runtimeEpoch,
            transport.sessionGeneration, transport.requestRevision)
        return accountStorefrontMutex.withLock {
            accountRuntime.requireCurrent(transport)
            accountStorefrontCache?.takeIf { it.first == key }?.let { return@withLock it.second }
            val body = requestSearchJson(APPLE_CATALOG_BASE.newBuilder().addPathSegments("v1/me/storefront").build(),
                transport, transport.musicUserToken)
            val resource = (body["data"] as? JsonArray)?.singleOrNull() as? JsonObject
            val storefront = resource?.takeIf { it.text("type") == "storefronts" }
                ?.text("id").normalizedAppleCountry() ?: throw IOException(BackendText.appleAccountStorefrontMissing)
            accountRuntime.requireCurrent(transport)
            accountStorefrontCache = key to storefront
            storefront
        }
    }

    internal suspend fun accountSearchStorefront(): String {
        val key = accountRegionKey() ?: throw IOException(BackendText.appleAccountStorefrontMissing)
        accountRegionFor().country?.let { return it }
        return withSearchAccount(route = 4) { _, storefront ->
            check(accountRegionKey() == key) { "runtime_session_changed" }
            mutableAccountRegion.value = AccountRegion(key, storefront)
            storefront
        }
    }
    private fun catalog(storefront: String) = "/v1/catalog/${country(storefront)}"

    private fun country(value: String): String {
        val cc = value.lowercase(Locale.ROOT)
        require(cc.length == 2 && cc.all { it in 'a'..'z' }) { BackendText.appleStorefrontInvalid }
        return cc
    }

    private fun segment(value: String): String {
        require(value.isNotEmpty() && !value.contains("..") && value.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.'
        }) { BackendText.appleResourceIdInvalid }
        return value
    }

    companion object {
        // Apple catalog search accepts at most 25 resources per page.
        internal const val SEARCH_LIMIT = 25
        private val MOTION_TALL_KEYS = listOf("motionDetailTall", "motionTallVideo3x4")
        private val MOTION_SQUARE_KEYS = listOf(
            "motionDetailSquare", "motionSquareVideo1x1", "motionArtistSquare1x1",
        )
        private val APPLE_CATALOG_BASE = "https://api.music.apple.com".toHttpUrl()
        private val AMLL_LYRICS_ENDPOINT = "https://api.amll.dev/v1/lyrics/get".toHttpUrl()
        private val REQUEST_COUNTRY = Regex("/v1/(?:catalog|editorial|recommendations)/([a-z]{2})(?:/|$)")
        private val NUMERIC_STOREFRONT = Regex("[0-9]+(?:-[0-9,]+)?(?: t:music[0-9]+)?")
        private val RETRY_STATUS = setOf(429, 502, 503, 504)
    }
}

@Serializable
data class AppleCatalogResource(
    val id: String,
    val type: String,
    val href: String? = null,
    val attributes: JsonObject = JsonObject(emptyMap()),
    val relationships: Map<String, AppleCatalogPage> = emptyMap(),
    val views: Map<String, AppleCatalogPage> = emptyMap(),
    val meta: JsonObject = JsonObject(emptyMap()),
) {
    val name: String get() = attributes.text("name") ?: attributes.text("title") ?: id
    val artist: String get() = attributes.text("artistName") ?: attributes.text("curatorName") ?: ""
    val album: String get() = attributes.text("albumName") ?: ""
    val url: String? get() = attributes.text("url")
    val artwork: JsonObject? get() = attributes["artwork"] as? JsonObject
    val durationMs: Long get() = (attributes["durationInMillis"] as? JsonPrimitive)?.longOrNull ?: 0
    val explicit: Boolean get() = attributes.text("contentRating") == "explicit"
    val displayName: String get() = when (attributes.text("contentRating")?.lowercase(Locale.ROOT)) {
        "explicit" -> "$name [E]"
        "clean" -> "$name [C]"
        else -> name
    }

    /** Non-song catalogue entries must remain navigable entities, not fake playable audio tracks. */
    fun toTrack(fallbackCountry: String? = null): Track? {
        if (type != "songs") return null
        val primaryArtist = relationships["artists"]?.data?.firstOrNull()?.takeIf {
            it.type == "artists" && it.id != "0" && validCatalogId(Source.Apple, "artist", it.id)
        }
        val primaryAlbum = relationships["albums"]?.data?.firstOrNull()?.takeIf {
            it.type == "albums" && it.id != "0" && validCatalogId(Source.Apple, "album", it.id)
        }
        return Track(
            id, Source.Apple, name, artist, album,
            artwork?.text("url")?.replace("{c}", "bb"), durationMs,
            artistId = primaryArtist?.id.orEmpty(), albumId = primaryAlbum?.id.orEmpty(),
            artistArtworkTemplate = primaryArtist?.artwork?.text("url")?.replace("{c}", "bb"),
            albumArtist = attributes.text("albumArtistName").orEmpty().ifBlank { primaryAlbum?.artist.orEmpty() },
            discNumber = attributes.text("discNumber")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            trackNumber = attributes.text("trackNumber")?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            country = catalogCountry(fallbackCountry),
            artistCountry = primaryArtist?.catalogCountry(null), albumCountry = primaryAlbum?.catalogCountry(null),
        )
    }

    fun artworkUrl(width: Int, height: Int = width, crop: String = "bb", format: String = "jpg"): String? =
        artwork?.text("url")?.expandArtworkUrl(width, height, crop, format)
}

internal fun AppleCatalogResource.catalogCountry(fallbackCountry: String?): String? =
    appleResourceCountry(type, id, href, url, fallbackCountry)

/** Only matching catalogue identity or an official same-resource URL is country evidence. */
internal fun appleResourceCountry(type: String, id: String, href: String?, url: String?, fallbackCountry: String?): String? {
    val resourceUri = try { href?.let(URI::create) } catch (_: IllegalArgumentException) { null }
    if (resourceUri != null && (resourceUri.rawAuthority == null ||
            resourceUri.scheme == "https" && resourceUri.rawAuthority == "api.music.apple.com")) {
        val parts = resourceUri.path.orEmpty().split('/')
        if (parts.size == 6 && parts[1] == "v1" && parts[2] == "catalog" && parts[4] == type && parts[5] == id) {
            parts[3].normalizedAppleCountry()?.let { return it }
        }
    }
    fallbackCountry.normalizedAppleCountry()?.let { return it }
    val official = try { url?.let(URI::create) } catch (_: IllegalArgumentException) { null } ?: return null
    if (official.scheme != "https" || !official.rawAuthority.equals("music.apple.com", ignoreCase = true)) return null
    val parts = official.path.orEmpty().split('/').filter(String::isNotEmpty)
    if (parts.size !in 3..4) return null
    val country = parts[0].normalizedAppleCountry() ?: return null
    val kind = when (type) {
        "songs" -> "song"
        "albums" -> "album"
        "artists" -> "artist"
        "playlists" -> "playlist"
        "music-videos" -> "music-video"
        "stations" -> "station"
        else -> return null
    }
    if (parts[1] == kind && parts.last() == id) return country
    if (type == "songs" && parts[1] == "album" &&
        url?.toHttpUrl()?.queryParameter("i") == id) return country
    return null
}

@Serializable
data class AppleCatalogPage(
    val data: List<AppleCatalogResource> = emptyList(),
    val next: String? = null,
    val href: String? = null,
    val name: String? = null,
    val meta: JsonObject = JsonObject(emptyMap()),
    val attributes: JsonObject = JsonObject(emptyMap()),
) {
    fun tracks(fallbackCountry: String? = null): List<Track> = data.mapNotNull { it.toTrack(fallbackCountry) }
}

@Serializable
data class AppleCatalogResponse(
    val data: List<AppleCatalogResource> = emptyList(),
    val next: String? = null,
    val results: JsonObject = JsonObject(emptyMap()),
    val meta: JsonObject = JsonObject(emptyMap()),
    @kotlinx.serialization.Transient val raw: JsonObject = JsonObject(emptyMap()),
    @kotlinx.serialization.Transient val requestStorefront: String? = null,
) {
    /** Charts use results.<type>[index], unlike search's results.<group>. */
    fun charts(type: String): List<AppleCatalogPage> =
        (results[type] as? JsonArray).orEmpty().map { CHART_JSON.decodeFromJsonElement<AppleCatalogPage>(it) }

    companion object {
        private val CHART_JSON = Json { ignoreUnknownKeys = true }
    }
}

@Serializable
data class AppleMotionArtwork(val tall: AppleMotionVariant?, val square: AppleMotionVariant?)

@Serializable
data class AppleMotionVariant(val hlsMasterUrl: String, val previewArtworkUri: String?)

internal data class AppleArtistArtwork(
    val squareArtwork: String?,
    val wideArtwork: String?,
    val squareMotion: AppleMotionVariant?,
    val wideMotion: AppleMotionVariant?,
    val logo: AppleArtistLogo?,
)

internal data class AppleArtistLogo(val url: String, val aspectRatio: Float?)

internal fun AppleCatalogResource.artistArtwork(): AppleArtistArtwork? {
    if (type != "artists") return null
    val editorial = attributes["editorialArtwork"] as? JsonObject
    val video = attributes["editorialVideo"] as? JsonObject
    val hero = when (val value = attributes["hero"]) {
        is JsonObject -> value.takeIf { it.nonBlankString("url") != null }
        is JsonArray -> value.asSequence().mapNotNull { it as? JsonObject }.flatMap {
            (it["content"] as? JsonArray).orEmpty().asSequence()
        }.mapNotNull { (it as? JsonObject)?.get("artwork") as? JsonObject }.firstOrNull()
        else -> null
    }
    fun image(value: JsonObject?, width: Int, height: Int, format: String = "jpg"): String? =
        value?.nonBlankString("url")?.expandArtworkUrl(width, height, "bb", format)?.takeIf(String::isTrustedMotionPreviewUrl)
    val squareMotion = video?.motionVariant(listOf("motionArtistSquare1x1"), 1080)?.takeIf { it.previewArtworkUri != null }
    val wideMotion = video?.motionVariant(listOf("motionArtistFullscreen16x9", "motionArtistWide16x9", "motionArtistSingular16x9"), 608)
        ?.takeIf { it.previewArtworkUri != null }
    val logoArtwork = editorial?.get("musicContentColorLogoTrimmed") as? JsonObject
    val width = (logoArtwork?.get("width") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
    val height = (logoArtwork?.get("height") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
    val ratio = if (width != null && height != null) width.toFloat() / height.toFloat() else null
    val logo = image(logoArtwork, 1080, ratio?.let { (1080 / it).roundToInt().coerceAtLeast(1) } ?: 1080, "png")
        ?.let { AppleArtistLogo(it, ratio) }
    return AppleArtistArtwork(
        squareArtwork = image(editorial?.get("vipSquare") as? JsonObject, 1080, 1080) ?: image(hero, 1080, 1080),
        wideArtwork = image(editorial?.get("centeredFullscreenBackground") as? JsonObject, 1080, 608),
        squareMotion = squareMotion, wideMotion = wideMotion, logo = logo,
    )
}

@Serializable
private data class CachedMotionArtwork(val key: String, val artwork: AppleMotionArtwork)

private const val MotionArtworkIndexCapacity = 128

private const val APPLE_PUBLIC_MOTION_NAMESPACE = "apple-public"

private fun motionArtworkKey(namespace: String, storefront: String, type: String, id: String): String {
    val input = "$namespace\n$storefront\n$type\n$id".toByteArray(Charsets.UTF_8)
    return Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(input), Base64.NO_WRAP)
}

private fun LinkedHashMap<String, AppleMotionArtwork>.putRecentMotionArtwork(key: String, artwork: AppleMotionArtwork) {
    remove(key)
    put(key, artwork)
    if (size > MotionArtworkIndexCapacity) remove(keys.first())
}

private fun AppleMotionVariant.validatedCachedVariant(): AppleMotionVariant? {
    if (!hlsMasterUrl.isTrustedMotionHlsUrl()) {
        Log.w("FantasticMotion", "Rejected cached Apple motion video")
        return null
    }
    return if (previewArtworkUri != null && !previewArtworkUri.isTrustedMotionPreviewUrl()) {
        copy(previewArtworkUri = null)
    } else this
}

data class AppleSearchResult(val groups: List<AppleSearchGroup>, val response: AppleCatalogResponse)
data class AppleSearchGroup(val key: String, val page: AppleCatalogPage)

@Serializable
data class AppleSearchSuggestion(
    val kind: String,
    val displayTerm: String? = null,
    val searchTerm: String? = null,
    val content: AppleCatalogResource? = null,
)

@Serializable
data class AppleStorefront(
    val id: String,
    val name: String,
    val supportedLanguageTags: List<String>,
    val defaultLanguageTag: String,
)

data class AppleLyricsOptions(val language: String = "zh-Hans-CN", val script: String = "zh-Latn") {
    companion object {
        val DEFAULT = AppleLyricsOptions()
    }
}

internal fun isValidAppleLyricsTag(tag: String): Boolean = tag.length in 1..35 &&
    tag.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }

class AppleCatalogHttpException(val statusCode: Int, val serverMessage: String? = null, val appleErrorCode: Int = 0) : IOException(
    if (serverMessage.isNullOrBlank()) BackendText.appleHttpCode(statusCode) else BackendText.appleHttpMessage(statusCode, serverMessage),
)

private fun String.expandArtworkUrl(width: Int, height: Int, crop: String, format: String): String =
    replace("{w}", width.toString()).replace("{h}", height.toString())
        .replace("{c}", crop).replace("{f}", format)

private fun String.isMotionCatalogId(): Boolean = isNotEmpty() && this != "0" && all { it in '0'..'9' }

private fun JsonObject.motionVariant(keys: List<String>, previewHeight: Int): AppleMotionVariant? {
    for (key in keys) {
        val entry = this[key] ?: continue
        val candidate = entry as? JsonObject
        val video = candidate?.nonBlankString("video")
        if (video == null || !video.isTrustedMotionHlsUrl()) {
            Log.w("FantasticMotion", "Rejected Apple motion video for $key")
            continue
        }
        val preview = (candidate["previewFrame"] as? JsonObject)?.nonBlankString("url")
            ?.expandArtworkUrl(1080, previewHeight, "bb", "jpg")
            ?.takeIf(String::isTrustedMotionPreviewUrl)
        return AppleMotionVariant(video, preview)
    }
    return null
}

private fun JsonObject.nonBlankString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content

private fun String.isTrustedMotionHlsUrl(): Boolean =
    trustedMotionUri("mvod.itunes.apple.com")?.path?.endsWith(".m3u8") == true

private fun String.isTrustedMotionPreviewUrl(): Boolean =
    trustedMotionUri("mzstatic.com") != null

private fun String.trustedMotionUri(domain: String): URI? {
    val uri = try {
        URI.create(this)
    } catch (_: IllegalArgumentException) {
        return null
    }
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    // A bare authority excludes credentials and even explicitly empty/default ports.
    return uri.takeIf {
        uri.scheme == "https" && uri.rawAuthority.equals(host, ignoreCase = true) &&
            (host == domain || host.endsWith(".$domain"))
    }
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

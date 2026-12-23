package io.github.kid141252010.fantastic.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import io.github.kid141252010.fantastic.readOnRoute
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

private val LYRICS_LIBRARY_BASE = "https://api-lb.1412520.xyz/".toHttpUrl()

internal data class QqLyricsDocument(val mid: String, val endpoint: HttpUrl, val payload: String)
/** Fantastic catalogue/provider endpoints and the independent 1412 lyrics library. */
class FantasticApi(private val prefs: Prefs) {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()
    internal val catalogClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    }
    private val serverLyricsClient by lazy {
        client.newBuilder().followRedirects(false).followSslRedirects(false)
            .readTimeout(client.callTimeoutMillis.toLong(), TimeUnit.MILLISECONDS).build()
    }

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }

    fun url(path: String) = prefs.baseUrl + path

    private suspend fun <T> get(path: String, de: DeserializationStrategy<T>): T =
        json.decodeFromString(de, client.responseText(Request.Builder().url(url(path)).build()).ifBlank {
            throw IOException(BackendText.responseEmpty)
        })

    suspend fun qqSearch(query: String): List<Track> =
        get("/qq/search?type=song&q=${enc(query)}", QqSearch.serializer()).songs.map { it.toTrack() }

    /** QQ 歌词候选（QRC / LRC 等，均已转成 TTML），保留原始请求地址供注释补充请求使用。 */
    internal suspend fun qqLyrics(mid: String): QqLyricsDocument {
        val request = Request.Builder().url(url("/qq/song/$mid/lyrics")).build()
        val payload = client.responseText(request).ifBlank { throw IOException(BackendText.lyricsResponseEmpty) }
        return QqLyricsDocument(mid, request.url, payload)
    }

    /** API-LB returns raw TTML in data.lyrics; language selection happens in the parser. */
    internal suspend fun appleLyrics(id: String, language: String, script: String): String? {
        require(id.isNotEmpty() && id.all { it in '0'..'9' }) { BackendText.appleSongIdInvalid }
        require(isValidAppleLyricsTag(language) && isValidAppleLyricsTag(script)) { BackendText.appleLyricsTagsInvalid }
        return lyricsLibrary("appleMusicId", id)
    }

    /** Fantastic returns raw TTML, not API-LB JSON; never send local Apple credentials. */
    internal suspend fun serverAppleLyrics(id: String, options: AppleLyricsOptions): String? {
        require(id.isNotEmpty() && id.all { it in '0'..'9' }) { BackendText.appleSongIdInvalid }
        require(isValidAppleLyricsTag(options.language) && isValidAppleLyricsTag(options.script)) {
            BackendText.appleLyricsTagsInvalid
        }
        val config = prefs.serverState.value
        fun requireCurrent() {
            if (prefs.serverState.value != config) throw IOException(BackendText.appleCacheSourceMismatch)
        }
        val base = SourceStatus.normalizeBaseUrl(config.baseUrl) ?: throw IOException(BackendText.serverInvalid)
        val url = (base + "/lyrics/$id").toHttpUrl().newBuilder()
            .addQueryParameter("language", options.language)
            .addQueryParameter("script", options.script)
            .build()
        requireCurrent()
        val payload = try {
            serverLyricsClient.responseText(Request.Builder().url(url).header("Accept", "application/ttml+xml").build())
        } catch (error: ProviderHttpException) {
            requireCurrent()
            if (error.statusCode == 404) return null else throw error
        }
        requireCurrent()
        return payload.takeIf(String::isNotBlank)
    }

    internal suspend fun qqLyricsLibrary(mid: String): String? = lyricsLibrary("qqMusicId", mid)

    internal suspend fun ncmLyricsLibrary(id: String): String? = lyricsLibrary("ncmMusicId", id)

    private suspend fun lyricsLibrary(idParameter: String, id: String): String? {
        require(id.isNotBlank()) { BackendText.appleSongIdInvalid }
        val url = LYRICS_LIBRARY_BASE.newBuilder()
            .addPathSegments("v1/lyrics/get")
            .addQueryParameter(idParameter, id)
            .build()
        val payload = try {
            client.responseText(Request.Builder().url(url).header("Accept", "application/json").build())
        } catch (error: ProviderHttpException) {
            if (error.statusCode == 404) return null else throw error
        }
        if (payload.isBlank()) return null
        val body = try {
            json.parseToJsonElement(payload) as? JsonObject
                ?: throw IOException(BackendText.lyricsJsonEmpty)
        } catch (error: SerializationException) {
            throw IOException(BackendText.lyricsJsonEmpty, error)
        }
        val status = (body["status"] as? JsonPrimitive)?.intOrNull
        if (status == 404) return null
        if (status != null && status !in 200..299) throw ProviderHttpException(status)
        return ((body["data"] as? JsonObject)?.get("lyrics") as? JsonPrimitive)
            ?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank)
    }

    internal suspend fun qqQrcAnnotations(
        document: QqLyricsDocument,
        rawRoma: Boolean,
        rawTrans: Boolean,
    ): Map<String, JsonElement> = coroutineScope {
        val requests = buildList {
            if (rawRoma) add("rawRomaText" to "qrcroma")
            if (rawTrans) add("rawTransText" to "qrctrans")
        }
        val results = requests.map { (field, kind) ->
            field to async { fetchOptionalQqRaw(document.endpoint, kind) }
        }.map { (field, deferred) -> field to deferred.await() }
        buildMap {
            for ((field, value) in results) if (value != null) put(field, JsonPrimitive(value))
        }
    }

    private suspend fun fetchOptionalQqRaw(endpoint: HttpUrl, kind: String): String? =
        withTimeoutOrNull(2500L) {
            try {
                fetchQqRaw(endpoint.newBuilder()
                    .addPathSegment("raw")
                    .addQueryParameter("kind", kind)
                    .build())
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                null
            }
        }

    private suspend fun fetchQqRaw(url: HttpUrl): String? = client.readOnRoute(Request.Builder().url(url).get().build()) {
        if (!it.isSuccessful) return@readOnRoute null
        val source = it.body?.source() ?: return@readOnRoute null
        if (source.request(1_048_577L)) return@readOnRoute null
        source.readUtf8().takeIf { text -> text.isNotBlank() }
    }

    /** QQ 播放地址：服务端 302 到 QQ CDN，ExoPlayer 会跟随跳转。 */
    fun qqPlayUrl(mid: String, quality: String) = url("/qq/song/$mid/play?quality=$quality")

    internal suspend fun catalogText(path: String, config: FantasticServerConfig): String {
        require(path.startsWith('/') && !path.startsWith("//"))
        val base = SourceStatus.normalizeBaseUrl(config.baseUrl) ?: throw IOException(BackendText.serverInvalid)
        fun requireCurrent() {
            if (prefs.serverState.value != config) throw IOException(BackendText.catalogServerChanged)
        }
        requireCurrent()
        val payload = try {
            catalogClient.responseText(Request.Builder().url(base + path).get().build())
        } catch (error: ProviderHttpException) {
            if (error.statusCode == 404) throw CatalogServiceMissing()
            throw error
        }
        requireCurrent()
        return payload.ifBlank { throw IOException(BackendText.responseEmpty) }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

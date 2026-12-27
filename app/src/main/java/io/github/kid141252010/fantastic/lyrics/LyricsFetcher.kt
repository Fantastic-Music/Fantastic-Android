package io.github.kid141252010.fantastic.lyrics

import android.os.SystemClock
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.AppleLyricsOptions
import io.github.kid141252010.fantastic.data.FantasticApi
import io.github.kid141252010.fantastic.data.NeteaseApi
import io.github.kid141252010.fantastic.data.NeteaseLyrics
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.QqLyricsDocument
import io.github.kid141252010.fantastic.data.Track
import io.github.kid141252010.fantastic.data.toTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** Network and parsing only. Background downloads must never consult the playing track. */
internal class LyricsFetcher(
    private val api: FantasticApi,
    private val apple: AppleCatalogApi,
    private val netease: NeteaseApi,
    private val prefs: Prefs,
) {
    private val parser = LyricParser()
    private val qqJson = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val directClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()
    private val neteaseDirectClient by lazy {
        directClient.newBuilder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).build()
    }
    private val qqClient = QqLyricClient(directClient)
    fun directBackup(diagnostic: (String) -> Unit) = DirectLyricBackup(
        qqClient,
        NeteaseLyricClient(neteaseDirectClient, netease.mobileUserAgent, netease::requestCookieHeader),
        diagnostic,
    )

    private class LyricRequest(
        val result: Result<String?>,
        val startedAt: Long,
        val finishedAt: Long,
        val qq: QqLyricsDocument? = null,
        val source: String,
    )
    private suspend fun requestLyrics(
        source: String,
        id: String,
        options: AppleLyricsOptions,
        matchingTrack: Track? = null,
        country: String? = null,
        kind: String = "apple",
    ): LyricRequest {
        val startedAt = SystemClock.elapsedRealtime()
        var qq: QqLyricsDocument? = null
        var resolvedSource = source
        val result: Result<String?> = try {
            Result.success(when (source) {
                "community" -> {
                    resolvedSource = "AMLL"
                    apple.communitySongTtml(id)
                }
                "1412" -> when (kind) {
                    "qq" -> api.qqLyricsLibrary(id)
                    "ncm" -> api.ncmLyricsLibrary(id)
                    else -> api.appleLyrics(id, options.language, options.script)
                }
                "apple" -> apple.songTtml(id, options, storefront = country ?: prefs.storefront)
                "ncm" -> {
                    val lyricId = if (matchingTrack == null) id else matchLyrics(matchingTrack,
                        netease.search("${matchingTrack.title} ${matchingTrack.artist}", resolveMissingCovers = false)
                            .songs.asSequence().map { it.toTrack() })?.id
                    lyricId?.let { Json.encodeToString(NeteaseLyrics.serializer(), netease.lyrics(it)) }
                }
                "qq" -> {
                    val lyricId = if (matchingTrack == null) id else matchLyrics(matchingTrack,
                        api.qqSearch("${matchingTrack.title} ${matchingTrack.artist}").asSequence())?.id
                    lyricId?.let { api.qqLyrics(it).also { document -> qq = document }.payload }
                }
                else -> null
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        return LyricRequest(result, startedAt, SystemClock.elapsedRealtime(), qq, resolvedSource)
    }

    /** Provider IDs are not interchangeable; ambiguous recordings cannot supply Apple lyrics. */
    private fun matchLyrics(seed: Track, candidates: Sequence<Track>): Track? {
        fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
        val title = normalized(seed.title)
        val artist = normalized(seed.artist)
        val album = normalized(seed.album)
        if (title.isEmpty() || artist.isEmpty()) return null
        return candidates.filter {
            normalized(it.title) == title && normalized(it.artist) == artist &&
                (album.isEmpty() || normalized(it.album) == album)
        }.distinctBy { it.id }.singleOrNull()
    }

    suspend fun requestCandidate(
        source: String,
        track: Track,
        options: AppleLyricsOptions,
        country: String?,
        direct: DirectLyricBackup,
        onDirect: (DirectLyricResolution?) -> Unit,
    ): ParsedLyrics? {
        val kind = track.source.mediaPrefix
        if (isDirectSlot(source, kind)) {
            val resolution = direct.resolve(track)
            onDirect(resolution)
            if (resolution != null) return resolution.parsed
        }
        val response = requestLyrics(source, track.id, options, track.takeIf { kind == "apple" }, country, kind)
        val payload = response.result.getOrThrow()?.takeUnless { it.isBlank() } ?: return null
        val started = SystemClock.elapsedRealtime()
        val song = when (source) {
            "1412", "community", "apple" -> parser.parse("apple", payload, language = options.language)
            "qq" -> response.qq?.let { parseQqLyrics(it) }
            else -> parser.parse("ncm", payload)
        } ?: return null
        return ParsedLyrics(response.source, song, response.finishedAt - response.startedAt,
            SystemClock.elapsedRealtime() - started, payload.length)
    }

    /** 直连层只在备份槽位里运行：Apple 曲目走 qq 槽位，平台曲目走自身槽位。 */
    private fun isDirectSlot(source: String, kind: String): Boolean =
        if (kind == "apple") source == "qq" else source == kind

    private suspend fun parseQqLyrics(document: QqLyricsDocument): LyricSong? {
        val root = try {
            qqJson.parseToJsonElement(document.payload) as? JsonObject
        } catch (_: Exception) {
            null
        }
        val candidates = root?.get("candidates") as? JsonArray
        val validCandidates = candidates?.filter(::isValidQqCandidate)
        val rawRoma = root?.get("rawRoma")?.let(::isTrueJsonBoolean) == true
        val rawTrans = root?.get("rawTrans")?.let(::isTrueJsonBoolean) == true
        val qrcCandidates = validCandidates?.filter { qqCandidateSource(it) == "qrc" }.orEmpty()
        if (root == null || validCandidates == null || qrcCandidates.isEmpty()) {
            return parser.parse("qq", document.payload)
        }

        val amllCandidates = validCandidates.filter { qqCandidateSource(it) == "amll" }
        if (amllCandidates.isNotEmpty()) {
            val amllSong = tryParseQqSummary(root, amllCandidates)
            if (amllSong != null) return amllSong
        }

        // 只有真正进入 QRC 后备才补取起唱时间；与原始注释并行，不阻塞 AMLL。
        val needsStart = root["startTs"] == null && qrcCandidates.any { (it as JsonObject)["startTs"] == null }
        if (!needsStart && !rawRoma && !rawTrans) return parser.parse("qq", root)
        val enriched = coroutineScope {
            val start = if (needsStart) async {
                withTimeoutOrNull(2500L) {
                    try {
                        qqClient.startTime(document.mid)
                    } catch (_: DirectLyricFailure) {
                        null
                    }
                }
            } else null
            val annotations = api.qqQrcAnnotations(document, rawRoma, rawTrans)
            val startTs = start?.await()
            if (annotations.isEmpty() && startTs == null) root else JsonObject(root.toMutableMap().apply {
                putAll(annotations)
                if (startTs != null) put("startTs", JsonPrimitive(startTs))
            })
        }
        return parser.parse("qq", enriched)
    }

    private suspend fun tryParseQqSummary(root: JsonObject, candidates: List<JsonElement>): LyricSong? {
        val payload = JsonObject(root.toMutableMap().apply { put("candidates", JsonArray(candidates)) })
        return try {
            parser.parse("qq", payload = payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun isValidQqCandidate(element: JsonElement): Boolean {
        val candidate = element as? JsonObject ?: return false
        return qqCandidateSource(candidate) != null && !qqCandidateText(candidate).isNullOrBlank()
    }

    private fun qqCandidateSource(element: JsonElement): String? =
        (element as? JsonObject)?.get("source")?.let(::qqString)

    private fun qqCandidateText(element: JsonObject): String? = element["text"]?.let(::qqString)

    private fun qqString(element: JsonElement): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun isTrueJsonBoolean(element: JsonElement): Boolean {
        val primitive = element as? JsonPrimitive ?: return false
        return !primitive.isString && primitive.booleanOrNull == true
    }
}

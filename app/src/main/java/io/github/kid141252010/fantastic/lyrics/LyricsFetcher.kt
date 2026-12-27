package io.github.kid141252010.fantastic.lyrics

import android.os.SystemClock
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.AppleLyricsOptions
import io.github.kid141252010.fantastic.data.FantasticApi
import io.github.kid141252010.fantastic.data.NeteaseApi
import io.github.kid141252010.fantastic.data.NeteaseLyrics
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.QqLyricsDocument
import io.github.kid141252010.fantastic.data.Source
import io.github.kid141252010.fantastic.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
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
    private val ncmClient = lazy {
        NeteaseLyricClient(neteaseDirectClient, netease.mobileUserAgent, netease::requestCookieHeader)
    }

    suspend fun requestCandidate(
        source: String,
        track: Track,
        options: AppleLyricsOptions,
        country: String?,
        diagnostic: (String) -> Unit,
    ): ParsedLyrics? {
        val id = track.id
        var startTs: Long? = null
        if (source == track.source.mediaPrefix && track.source != Source.Apple) {
            val direct = DirectLyricBackup(qqClient, ncmClient, diagnostic)
            val parsed = direct.fetchLyric(track)
            diagnostic(if (parsed != null) "decision=6" else "decision=7")
            if (parsed != null) return parsed
            startTs = direct.qqStartTs
        }

        val requested = SystemClock.elapsedRealtime()
        var qq: QqLyricsDocument? = null
        val payload = when (source) {
            "1412" -> when (track.source) {
                Source.Apple -> api.appleLyrics(id, options.language, options.script)
                Source.QQ -> api.qqLyricsLibrary(id)
                Source.Netease -> api.ncmLyricsLibrary(id)
            }
            "community" -> if (track.source == Source.Apple) apple.communitySongTtml(id) else null
            track.source.mediaPrefix -> when (track.source) {
                Source.Apple -> apple.songTtml(id, options, storefront = country ?: prefs.storefront)
                Source.QQ -> api.qqLyrics(id).also { qq = it }.payload
                Source.Netease -> Json.encodeToString(NeteaseLyrics.serializer(), netease.lyrics(id))
            }
            else -> null
        }?.takeIf(String::isNotBlank) ?: return null
        val started = SystemClock.elapsedRealtime()
        val song = when (source) {
            "1412", "community", "apple" -> parser.parse("apple", payload, language = options.language)
            "qq" -> qq?.let { parseQqLyrics(it, startTs) }
            else -> parser.parse("ncm", payload)
        } ?: return null
        return ParsedLyrics(if (source == "community") "AMLL" else source, song, started - requested,
            SystemClock.elapsedRealtime() - started, payload.length)
    }

    private suspend fun parseQqLyrics(document: QqLyricsDocument, startTs: Long?): LyricSong? {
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

        val needsStart = startTs != null && root["startTs"] == null &&
            qrcCandidates.any { (it as JsonObject)["startTs"] == null }
        if (!needsStart && !rawRoma && !rawTrans) return parser.parse("qq", root)
        val annotations = api.qqQrcAnnotations(document, rawRoma, rawTrans)
        val enriched = if (annotations.isEmpty() && !needsStart) root else JsonObject(root.toMutableMap().apply {
            putAll(annotations)
            if (needsStart) put("startTs", JsonPrimitive(startTs))
        })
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

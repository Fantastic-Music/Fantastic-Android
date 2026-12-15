package io.github.kid141252010.fantastic.lyrics

import io.github.kid141252010.fantastic.data.ProviderHttpException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.kid141252010.fantastic.readOnRoute
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/** 网易云直连歌词：检索候选与取词。全程匿名，不带登录态。 */
internal class NeteaseLyricClient(private val client: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun search(keyword: String, limit: Int = 20): List<LyricSearchHit> = stage("search") {
        val body = call("/api/cloudsearch/pc", buildJsonObject {
            put("s", keyword)
            put("type", 1)
            put("limit", limit)
            put("offset", 0)
            put("total", true)
        })
        val songs = (body["result"] as? JsonObject)?.get("songs") as? JsonArray
            ?: return@stage emptyList()
        songs.mapNotNull { element -> (element as? JsonObject)?.let(::toHit) }
    }

    suspend fun lyric(id: String): NeteaseLyricPayload = stage("lyric") {
        val body = call("/api/song/lyric/v1", buildJsonObject {
            put("id", id)
            put("cp", false)
            put("tv", 0)
            put("lv", 0)
            put("rv", 0)
            put("kv", 0)
            put("yv", 0)
            put("ytv", 0)
            put("yrv", 0)
        })
        if (body.jsonIntValue("code") != 200) {
            throw DirectLyricFailure("ncm", "lyric", DirectLyricFailure.Kind.Business, "业务码非 200")
        }
        NeteaseLyricPayload(
            yrc = lyricText(body, "yrc"),
            lrc = lyricText(body, "lrc") ?: lyricText(body, "lyric"),
            translation = lyricText(body, "ytlrc") ?: lyricText(body, "tlyric"),
            romanization = lyricText(body, "yromalrc") ?: lyricText(body, "romalrc"),
        )
    }

    private suspend fun call(path: String, param: JsonObject): JsonObject {
        val body = buildJsonObject {
            param.forEach { (key, value) -> put(key, value) }
            put("header", "{}")
        }.toString()
        val request = Request.Builder()
            .url(ORIGIN + path.replaceFirst("/api/", "/eapi/"))
            .header("User-Agent", USER_AGENT)
            .header("Referer", REFERER)
            .header("Accept", "application/json")
            .header("Cookie", cookie())
            .post(FormBody.Builder().add("params", NeteaseEapi.encrypt(path, body)).build())
            .build()
        val bytes = client.responseBytes(request)
        if (bytes.isEmpty()) {
            throw DirectLyricFailure("ncm", "call", DirectLyricFailure.Kind.Empty, "响应为空")
        }
        if (bytes.size > MAX_RESPONSE_BYTES) {
            throw DirectLyricFailure("ncm", "call", DirectLyricFailure.Kind.Oversize, "响应超过大小上限")
        }
        val text = decodeBody(bytes)
        if (text.length > MAX_RESPONSE_BYTES) {
            throw DirectLyricFailure("ncm", "call", DirectLyricFailure.Kind.Oversize, "解密结果超过大小上限")
        }
        return try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: throw DirectLyricFailure("ncm", "call", DirectLyricFailure.Kind.Business, "响应不是 JSON 对象")
    }

    private fun decodeBody(bytes: ByteArray): String {
        val decrypted = try {
            NeteaseEapi.decrypt(bytes).toString(Charsets.UTF_8)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (decrypted != null && decrypted.trimStart().startsWith("{")) return decrypted
        val raw = bytes.toString(Charsets.UTF_8)
        if (raw.trimStart().startsWith("{")) return raw
        throw DirectLyricFailure("ncm", "call", DirectLyricFailure.Kind.Business, "响应不是 JSON 对象")
    }

    private fun lyricText(body: JsonObject, key: String): String? =
        (body[key] as? JsonObject)?.jsonStringValue("lyric")?.takeUnless { it.isBlank() }

    private fun toHit(song: JsonObject): LyricSearchHit? {
        val id = song.jsonLongValue("id")?.toString() ?: return null
        val name = song.jsonStringValue("name") ?: return null
        val artists = (song["ar"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.jsonStringValue("name") }
            .orEmpty()
        val album = (song["al"] as? JsonObject)?.jsonStringValue("name").orEmpty()
        return LyricSearchHit(
            platform = "ncm",
            platformId = id,
            secondaryId = "",
            name = name,
            artist = artists.joinToString(" / "),
            album = album,
            durationMs = song.jsonLongValue("dt") ?: 0L,
        )
    }

    private suspend fun <T> stage(name: String, block: suspend () -> T): T = try {
        withTimeout(STAGE_TIMEOUT_MS) { block() }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw DirectLyricFailure("ncm", name, DirectLyricFailure.Kind.Timeout, "请求超时")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: DirectLyricFailure) {
        throw failure
    } catch (http: ProviderHttpException) {
        throw DirectLyricFailure("ncm", name, DirectLyricFailure.Kind.Http, "HTTP ${http.statusCode}")
    } catch (network: IOException) {
        throw DirectLyricFailure("ncm", name, DirectLyricFailure.Kind.Network, network.message ?: "网络失败")
    } catch (error: Exception) {
        throw DirectLyricFailure("ncm", name, DirectLyricFailure.Kind.Business, error.message ?: "响应无效")
    }

    private companion object {
        const val ORIGIN = "https://interface3.music.163.com"
        const val REFERER = "https://music.163.com"
        const val USER_AGENT = "NeteaseMusic/9.6.35.261123203144(9006035);"
        const val APP_VERSION = "9.6.35"
        const val BUILD_VERSION = "261123203144"
        const val VERSION_CODE = "9006035"
        const val STAGE_TIMEOUT_MS = 8_000L
        const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024

        fun cookie(): String = "os=android; osver=${android.os.Build.VERSION.RELEASE}; appver=$APP_VERSION; " +
            "buildver=$BUILD_VERSION; versioncode=$VERSION_CODE; channel=netease"
    }
}

internal data class NeteaseLyricPayload(
    val yrc: String?,
    val lrc: String?,
    val translation: String?,
    val romanization: String?,
)

/** 直连链路需要原始字节（加密响应），不能走文本传输。 */
private suspend fun OkHttpClient.responseBytes(request: Request): ByteArray = readOnRoute(request) {
    if (!it.isSuccessful) throw ProviderHttpException(it.code)
    it.body?.bytes() ?: ByteArray(0)
}

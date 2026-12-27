package io.github.kid141252010.fantastic.lyrics

import io.github.kid141252010.fantastic.data.ProviderHttpException
import io.github.kid141252010.fantastic.data.responseText
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** QQ 音乐直连歌词只用当前歌曲 MID，不带登录态。 */
internal class QqLyricClient(private val client: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun lyric(mid: String, qrc: Boolean = true): QqLyricPayload = stage("lyric") {
        val data = lyricData(mid, qrc)
        val main = decryptOrNull(data.jsonStringValue("lyric"))
        val wordTimed = qrc && (data.jsonLongValue("qrc_t") ?: data.jsonLongValue("qrc") ?: 0L) > 0L
        QqLyricPayload(
            qrc = main?.takeIf { wordTimed && it.isNotBlank() },
            lrc = main?.takeIf { !wordTimed && it.isNotBlank() },
            startTs = data.jsonLongValue("startTs"),
            translation = decryptOrNull(data.jsonStringValue("trans"))?.takeUnless { it.isBlank() },
            romanization = decryptOrNull(data.jsonStringValue("roma"))?.takeUnless { it.isBlank() },
        )
    }

    private suspend fun lyricData(mid: String, qrc: Boolean): JsonObject {
        val param = buildJsonObject {
            put("format", "json")
            put("songMID", mid)
            put("interval", 0)
            put("cv", 1873)
            put("type", -1)
            put("crypt", 1)
            put("ct", 19)
            put("lrc_t", 0)
            put("qrc", if (qrc) 1 else 0)
            put("qrc_t", 0)
            put("trans", 1)
            put("trans_t", 0)
            put("roma", 1)
            put("roma_t", 0)
        }
        val body = buildJsonObject {
            put("comm", COMM)
            put("req", buildJsonObject {
                put("module", "music.musichallSong.PlayLyricInfo")
                put("method", "GetPlayLyricInfo")
                put("param", param)
            })
        }.toString()
        val request = Request.Builder()
            .url(MUSICU)
            .header("User-Agent", USER_AGENT)
            .header("Referer", REFERER)
            .header("Accept", "application/json")
            .header("Accept-Language", "zh-CN")
            .post(body.toByteArray().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val payload = client.responseText(request)
        if (payload.isBlank()) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Empty, "响应为空")
        }
        if (payload.length > MAX_RESPONSE_CHARS) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Oversize, "响应超过大小上限")
        }
        val root = try {
            json.parseToJsonElement(payload) as? JsonObject
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "响应不是 JSON 对象")
        } ?: throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "响应不是 JSON 对象")
        if (root.jsonIntValue("code") != 0) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "外层业务码非零")
        }
        val result = root["req"] as? JsonObject
            ?: throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "缺少业务段")
        if (result.jsonIntValue("code") != 0) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "业务码非零")
        }
        return result["data"] as? JsonObject
            ?: throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "缺少业务数据")
    }

    private fun decryptOrNull(hex: String?): String? {
        if (hex.isNullOrBlank()) return null
        return try {
            QrcCodec.decrypt(hex)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun <T> stage(name: String, block: suspend () -> T): T = try {
        withTimeout(STAGE_TIMEOUT_MS) { block() }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw DirectLyricFailure("qq", name, DirectLyricFailure.Kind.Timeout, "请求超时")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: DirectLyricFailure) {
        throw failure
    } catch (http: ProviderHttpException) {
        throw DirectLyricFailure("qq", name, DirectLyricFailure.Kind.Http, "HTTP ${http.statusCode}")
    } catch (network: IOException) {
        throw DirectLyricFailure("qq", name, DirectLyricFailure.Kind.Network, network.message ?: "网络失败")
    } catch (error: Exception) {
        throw DirectLyricFailure("qq", name, DirectLyricFailure.Kind.Business, error.message ?: "响应无效")
    }

    private companion object {
        const val MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        const val REFERER = "https://y.qq.com"
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) KaedeMusic/2.9.0 Chrome/150.0.7871.46 Electron/43.0.0 Safari/537.36"
        const val STAGE_TIMEOUT_MS = 8_000L
        const val MAX_RESPONSE_CHARS = 4 * 1024 * 1024
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val COMM: JsonObject = buildJsonObject {
            put("ct", "11")
            put("cv", "14090508")
            put("v", "14090508")
            put("tmeAppID", "qqmusic")
            put("phonetype", "EBG-AN10")
            put("deviceScore", "553.47")
            put("devicelevel", "50")
            put("newdevicelevel", "20")
            put("rom", "HuaWei/EMOTION/EmotionUI_14.2.0")
            put("os_ver", "12")
            for (key in listOf(
                "OpenUDID", "OpenUDID2", "QIMEI36", "udid", "chid", "aid", "oaid", "taid", "tid", "wid",
                "uid", "sid",
            )) {
                put(key, "0")
            }
            put("modeSwitch", "6")
            put("teenMode", "0")
            put("ui_mode", "2")
            put("nettype", "1020")
            put("v4ip", "")
        }
    }
}

internal data class QqLyricPayload(
    val qrc: String?,
    val lrc: String?,
    val startTs: Long?,
    val translation: String?,
    val romanization: String?,
)

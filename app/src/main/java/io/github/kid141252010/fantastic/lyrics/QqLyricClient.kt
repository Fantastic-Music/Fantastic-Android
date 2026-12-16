package io.github.kid141252010.fantastic.lyrics

import io.github.kid141252010.fantastic.data.ProviderHttpException
import io.github.kid141252010.fantastic.data.responseText
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** QQ 音乐直连歌词：搜索候选与取词（含 QRC 解密）。全程匿名，不带登录态。 */
internal class QqLyricClient(private val client: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun search(keyword: String, limit: Int = 25): List<LyricSearchHit> = stage("search") {
        val param = buildJsonObject {
            put("search_type", 0)
            put("query", keyword)
            put("page_num", 1)
            put("num_per_page", limit)
            put("highlight", 0)
            put("nqc_flag", 0)
            put("multi_zhida", 0)
            put("cat", 2)
            put("grp", 1)
            put("sin", 0)
            put("sem", 0)
        }
        val data = call("music.search.SearchCgiService", "DoSearchForQQMusicMobile", param)
        val songs = (data["body"] as? JsonObject)?.get("item_song") as? JsonArray
            ?: return@stage emptyList()
        songs.mapNotNull { element -> (element as? JsonObject)?.let(::toHit) }
    }

    suspend fun lyric(hit: LyricSearchHit, qrc: Boolean = true): QqLyricPayload = stage("lyric") {
        val data = lyricData(hit.secondaryId, qrc, hit)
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

    /** 仅在服务端 QRC 没有起唱时间时补取；不解密或替换服务端正文。 */
    suspend fun startTime(mid: String): Long? = stage("lyric") {
        lyricData(mid, qrc = true).jsonLongValue("startTs")
    }

    private suspend fun lyricData(mid: String, qrc: Boolean, hit: LyricSearchHit? = null): JsonObject {
        val param = buildJsonObject {
            if (mid.isNotBlank()) {
                put("format", "json")
                put("songMID", mid)
                put("interval", 0)
                put("cv", 1873)
                put("type", -1)
            } else {
                // 旧手选记录只有数字 ID，不能换成按歌名重新匹配的另一份录音。
                val songId = hit?.platformId?.toLongOrNull()
                    ?: throw DirectLyricFailure("qq", "lyric", DirectLyricFailure.Kind.Business, "候选缺少歌曲标识")
                put("songID", songId)
                put("songName", base64(hit.name))
                put("singerName", base64(hit.artist))
                put("albumName", base64(hit.album))
                put("interval", hit.durationMs / 1000)
                put("cv", 2111)
                put("type", 0)
            }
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
        return call("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", param)
    }

    private suspend fun call(module: String, method: String, param: JsonObject): JsonObject {
        val byMid = "songMID" in param
        val requestKey = if (byMid) "req" else "req_0"
        val body = buildJsonObject {
            put("comm", if (byMid) MID_COMM else COMM)
            put(requestKey, buildJsonObject {
                put("module", module)
                put("method", method)
                put("param", param)
            })
        }.toString()
        val request = Request.Builder()
            .url(MUSICU)
            .header("User-Agent", if (byMid) MID_USER_AGENT else USER_AGENT)
            .header("Referer", REFERER)
            .header("Accept", "application/json")
            .apply {
                if (byMid) header("Accept-Language", "zh-CN") else header("Cookie", ANONYMOUS_COOKIE)
            }
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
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
        val result = root[requestKey] as? JsonObject
            ?: throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "缺少业务段")
        if (result.jsonIntValue("code") != 0) {
            throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "业务码非零")
        }
        return result["data"] as? JsonObject
            ?: throw DirectLyricFailure("qq", "call", DirectLyricFailure.Kind.Business, "缺少业务数据")
    }

    private fun toHit(song: JsonObject): LyricSearchHit? {
        val id = song.jsonLongValue("id")?.toString() ?: return null
        val name = song.jsonStringValue("title") ?: song.jsonStringValue("name") ?: return null
        val singers = (song["singer"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.jsonStringValue("name") }
            .orEmpty()
        val album = (song["album"] as? JsonObject)?.let { it.jsonStringValue("name") ?: it.jsonStringValue("title") }.orEmpty()
        val durationMs = (song.jsonLongValue("interval") ?: 0L) * 1000
        return LyricSearchHit(
            platform = "qq",
            platformId = id,
            secondaryId = song.jsonStringValue("mid").orEmpty(),
            name = name,
            artist = singers.joinToString(" / "),
            album = album,
            durationMs = durationMs,
        )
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
        const val USER_AGENT = "QQMusic 14090508(android 12)"
        const val MID_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) KaedeMusic/2.9.0 Chrome/150.0.7871.46 Electron/43.0.0 Safari/537.36"
        const val ANONYMOUS_COOKIE = "tmeLoginType=-1;"
        const val STAGE_TIMEOUT_MS = 8_000L
        const val MAX_RESPONSE_CHARS = 4 * 1024 * 1024
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val COMM: JsonObject = buildJsonObject {
            put("ct", 11)
            put("cv", 14090508)
            put("v", 14090508)
            put("tmeAppID", "qqmusic")
            put("phonetype", "EBG-AN10")
            put("deviceScore", "553.47")
            put("devicelevel", "50")
            put("newdevicelevel", "20")
            put("rom", "HuaWei/EMOTION/EmotionUI_14.2.0")
            put("os_ver", "12")
            for (key in listOf(
                "OpenUDID", "OpenUDID2", "QIMEI36", "udid", "chid", "aid", "oaid", "taid", "tid", "wid",
                "uid", "sid", "uin",
            )) {
                put(key, "0")
            }
            put("modeSwitch", 6)
            put("teenMode", 0)
            put("ui_mode", 2)
            put("nettype", "1020")
            put("v4ip", "")
        }
        val MID_COMM = buildJsonObject {
            for ((key, value) in COMM) {
                if (key != "uin") put(key, value.jsonPrimitive.content)
            }
        }

        fun base64(value: String): String =
            Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
    }
}

internal data class QqLyricPayload(
    val qrc: String?,
    val lrc: String?,
    val startTs: Long?,
    val translation: String?,
    val romanization: String?,
)

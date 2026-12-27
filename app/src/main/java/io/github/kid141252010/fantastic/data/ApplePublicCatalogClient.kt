package io.github.kid141252010.fantastic.data

import android.util.Base64
import java.io.IOException
import java.util.concurrent.TimeUnit
import io.github.kid141252010.fantastic.readOnRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.ResponseBody
import okhttp3.OkHttpClient

/** Public Apple catalog transport; it owns no Fantastic, device-runtime, cookie, or account client. */
internal class ApplePublicCatalogClient {
    private data class DeveloperToken(val value: String, val expiresAtMs: Long)
    private data class HttpReply(val status: Int, val body: String, val location: String?, val retryAfter: String?)
    private class ResponseTooLargeException : IOException("Apple response exceeds the size limit")

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    private val tokenLock = Mutex()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private var cachedToken: DeveloperToken? = null

    suspend fun requestJson(url: HttpUrl): JsonObject {
        val safeUrl = requireCatalogUrl(url)
        var retries = 0
        var tokenRefreshes = 0
        while (true) {
            val token = developerToken()
            val reply = try {
                fetchCatalog(safeUrl, token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (tooLarge: ResponseTooLargeException) {
                throw tooLarge
            } catch (error: IOException) {
                if (retries >= MAX_RETRIES) throw error
                delay(500L shl retries++)
                continue
            }
            if (reply.status in TOKEN_REJECTED && tokenRefreshes == 0) {
                invalidate(token)
                tokenRefreshes++
                continue
            }
            if (reply.status in RETRY_STATUS && retries < MAX_RETRIES) {
                val retryAfter = reply.retryAfter?.toLongOrNull()?.coerceIn(0, 32)?.times(1_000L) ?: 0L
                delay(maxOf(500L shl retries++, retryAfter))
                continue
            }
            if (reply.status !in 200..299) {
                throw AppleCatalogHttpException(reply.status, appleErrorCode = appleCatalogErrorCode(reply.body))
            }
            return try {
                json.parseToJsonElement(reply.body) as? JsonObject
                    ?: throw IOException(BackendText.catalogNotObject)
            } catch (error: SerializationException) {
                throw IOException(BackendText.catalogJsonInvalid, error)
            }
        }
    }

    private suspend fun developerToken(): DeveloperToken = tokenLock.withLock {
        val now = System.currentTimeMillis()
        cachedToken?.takeIf { it.expiresAtMs > now + TOKEN_REFRESH_SKEW_MS }?.let { return@withLock it }
        cachedToken = null

        val (homeUrl, html) = fetchWebAsset(APPLE_MUSIC_HOME, "text/html,application/xhtml+xml", MAX_HOME_BYTES)
        findDeveloperToken(html)?.let {
            cachedToken = it
            return@withLock it
        }
        val bundles = SCRIPT.findAll(html).mapNotNull { match ->
            homeUrl.resolve(match.value)?.let { candidate ->
                try { requireMusicWebUrl(candidate) } catch (_: IOException) { null }
            }
        }.distinct().take(MAX_BUNDLES)
        for (bundleUrl in bundles) {
            val (_, bundle) = fetchWebAsset(bundleUrl, "application/javascript,*/*", MAX_BUNDLE_BYTES)
            findDeveloperToken(bundle)?.let {
                cachedToken = it
                return@withLock it
            }
        }
        throw AppleCatalogTokenMissingException()
    }

    private suspend fun invalidate(token: DeveloperToken) = tokenLock.withLock {
        if (cachedToken?.value == token.value) cachedToken = null
    }

    private fun findDeveloperToken(source: String): DeveloperToken? = JWT.findAll(source).firstNotNullOfOrNull { match ->
        val value = match.value
        if (value.length > MAX_TOKEN_LENGTH) return@firstNotNullOfOrNull null
        val payload = value.substringAfter('.').substringBefore('.')
        val claims = try {
            json.parseToJsonElement(String(Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return@firstNotNullOfOrNull null
        val seconds = (claims["exp"] as? JsonPrimitive)?.longOrNull ?: return@firstNotNullOfOrNull null
        if (seconds <= 0 || seconds > Long.MAX_VALUE / 1_000L) return@firstNotNullOfOrNull null
        val expiresAtMs = seconds * 1_000L
        if (expiresAtMs <= System.currentTimeMillis() + TOKEN_REFRESH_SKEW_MS) return@firstNotNullOfOrNull null
        DeveloperToken(value, expiresAtMs)
    }

    private suspend fun fetchWebAsset(initialUrl: HttpUrl, accept: String, maxBytes: Int): Pair<HttpUrl, String> {
        var url = requireMusicWebUrl(initialUrl)
        for (hop in 0..MAX_REDIRECTS) {
            val request = Request.Builder().url(url)
                .header("User-Agent", WEB_USER_AGENT)
                .header("Accept", accept)
                .get()
                .build()
            val reply = execute(request, maxBytes)
            if (reply.status in REDIRECT_STATUS) {
                if (hop == MAX_REDIRECTS) throw IOException(BackendText.appleCatalogTokenMissing)
                val location = reply.location ?: throw IOException(BackendText.appleCatalogTokenMissing)
                url = requireMusicWebUrl(url.resolve(location) ?: throw IOException(BackendText.appleCatalogTokenMissing))
                continue
            }
            if (reply.status !in 200..299) {
                throw AppleCatalogHttpException(reply.status, appleErrorCode = appleCatalogErrorCode(reply.body))
            }
            return url to reply.body
        }
        throw IOException(BackendText.appleCatalogTokenMissing)
    }

    private suspend fun fetchCatalog(initialUrl: HttpUrl, token: DeveloperToken): HttpReply {
        var url = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            val safeUrl = requireCatalogUrl(url)
            val reply = execute(appleCatalogRequest(safeUrl, token.value).build(), MAX_API_BYTES)
            if (reply.status !in REDIRECT_STATUS) return reply
            if (hop == MAX_REDIRECTS) throw IOException(BackendText.appleCatalogPathInvalid)
            val location = reply.location ?: throw IOException(BackendText.appleCatalogPathInvalid)
            val next = requireCatalogUrl(safeUrl.resolve(location) ?: throw IOException(BackendText.appleCatalogPathInvalid))
            if (next.host != initialUrl.host || next.encodedPath != initialUrl.encodedPath) {
                throw IOException(BackendText.appleCatalogPathInvalid)
            }
            url = next
        }
        throw IOException(BackendText.appleCatalogPathInvalid)
    }

    private fun requireCatalogUrl(url: HttpUrl): HttpUrl {
        if (AppleCatalogRequests.isMotionAlbumUrl(url)) return url
        val safe = try {
            AppleCatalogRequests.requestUrl(url.toString())
        } catch (error: IllegalArgumentException) {
            throw IOException(BackendText.appleCatalogPathInvalid, error)
        }
        if (safe.encodedPath == "/v1/me" || safe.encodedPath.startsWith("/v1/me/") ||
            appleCatalogLyricsEndpoint(safe.encodedPath)) {
            throw IOException(BackendText.appleCatalogPathInvalid)
        }
        return safe
    }

    private fun requireMusicWebUrl(url: HttpUrl): HttpUrl {
        if (url.scheme != "https" || url.host != "music.apple.com" || url.port != 443 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            "\\" in url.encodedPath || url.encodedPath.contains("..")) {
            throw IOException(BackendText.appleCatalogTokenMissing)
        }
        return url
    }

    private suspend fun execute(request: Request, maxBytes: Int): HttpReply = client.readOnRoute(request) {
        HttpReply(it.code, it.body?.readUtf8Limited(maxBytes).orEmpty(), it.header("Location"), it.header("Retry-After"))
    }

    private fun ResponseBody.readUtf8Limited(maxBytes: Int): String {
        if (contentLength() > maxBytes) throw ResponseTooLargeException()
        val input = source()
        if (input.request(maxBytes.toLong() + 1L)) throw ResponseTooLargeException()
        return input.readUtf8()
    }

    private companion object {
        val APPLE_MUSIC_HOME = "https://music.apple.com".toHttpUrl()
        val SCRIPT = Regex("""/assets/index~[^\"' ]+\.js""")
        val JWT = Regex("""eyJ[A-Za-z0-9_-]+\.eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")
        val RETRY_STATUS = setOf(429, 502, 503, 504)
        val TOKEN_REJECTED = setOf(401, 403)
        val REDIRECT_STATUS = setOf(301, 302, 303, 307, 308)
        const val MAX_HOME_BYTES = 8_388_608
        const val MAX_BUNDLE_BYTES = 16_777_216
        const val MAX_API_BYTES = 16_777_216
        const val MAX_TOKEN_LENGTH = 65_536
        const val MAX_BUNDLES = 4
        const val MAX_REDIRECTS = 3
        const val MAX_RETRIES = 3
        const val TOKEN_REFRESH_SKEW_MS = 300_000L
        const val WEB_USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    }
}

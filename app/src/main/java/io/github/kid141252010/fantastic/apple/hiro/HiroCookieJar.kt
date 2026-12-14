/* SPDX-License-Identifier: AGPL-3.0-only
 * Adapted from Hiro (WorldObservationLog), hiro/auth/store.py,
 * commit d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf.
 * Modified 2026-12-09: service-memory cookie jar with validated body/header merge.
 */
package io.github.kid141252010.fantastic.apple.hiro

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import okhttp3.Cookie
import org.json.JSONArray
import org.json.JSONObject

internal class HiroCookieJar {
    private val cookies = ArrayList<Cookie>()

    @Synchronized
    fun updateFromHeaders(url: String, headers: List<Pair<String, String>>) {
        val origin = HiroUrls.requireApple(url)
        for ((name, value) in headers) {
            if (!name.equals("Set-Cookie", true)) continue
            val cookie = Cookie.parse(origin, value) ?: continue
            if (HiroUrls.isAppleHost(cookie.domain)) put(cookie)
        }
    }

    @Synchronized
    fun mergeBodyCookies(url: String, document: Any?) {
        val origin = HiroUrls.requireApple(url)
        val entries = document.hiroMap() ?: return
        for ((name, raw) in entries) {
            val data = raw.hiroMap() ?: continue
            val value = data["value"] as? String ?: continue
            if (value.isEmpty()) continue
            val scope = data["domain"] ?: ""
            if (scope !is String) continue
            val domain = scope.removePrefix(".").lowercase(Locale.ROOT)
            if (scope.isNotEmpty()) {
                if (!HiroUrls.isAppleHost(domain)) continue
                if (origin.host != domain && !origin.host.endsWith(".$domain")) continue
            }
            val path = data["path"] ?: "/"
            if (path !is String) continue
            val cookie = try {
                val builder = Cookie.Builder().name(name).value(value).path(path.ifEmpty { "/" }).secure()
                if (scope.isEmpty()) builder.hostOnlyDomain(origin.host) else builder.domain(domain)
                cookieTime(data["expires"].hiroString())?.let { builder.expiresAt(it) }
                builder.build()
            } catch (_: IllegalArgumentException) {
                // Like an invalid Set-Cookie header, reject only this entry.
                continue
            }
            put(cookie)
        }
    }

    private fun put(cookie: Cookie): Boolean {
        if (!validFields(cookie.name, cookie.value)) return false
        val now = System.currentTimeMillis()
        cookies.removeAll {
            it.expiresAt <= now || (it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path)
        }
        if (cookie.expiresAt <= now) return true
        if (cookies.size >= MAX_COOKIES) return false
        cookies.add(cookie)
        return true
    }

    @Synchronized
    fun headerFor(url: String, nowMs: Long = System.currentTimeMillis()): String {
        val target = HiroUrls.requireApple(url)
        cookies.removeAll { it.expiresAt <= nowMs }
        return cookies.filter { it.matches(target) }.sortedByDescending { it.path.length }
            .joinToString("; ") { it.name + "=" + it.value }
    }

    /** Caller must encrypt this representation; it must never be logged or saved directly. */
    @Synchronized
    fun toJson(): JSONArray = JSONArray().also { array ->
        cookies.filter { it.expiresAt > System.currentTimeMillis() }.forEach { cookie ->
            array.put(JSONObject().put("name", cookie.name).put("value", cookie.value).put("domain", cookie.domain)
                .put("path", cookie.path).put("expiresAtMs", cookie.expiresAt).put("hostOnly", cookie.hostOnly)
                .put("secure", cookie.secure).put("httpOnly", cookie.httpOnly))
        }
    }

    @Synchronized
    fun clear() { cookies.clear() }

    companion object {
        private const val MAX_COOKIES = 512

        private fun validFields(name: String, value: String): Boolean =
            name.length in 1..256 && value.length <= 16_384 &&
                name.all { it in '!'..'~' && it != ';' && it != '=' } &&
                value.all { it in ' '..'~' && it != ';' }

        fun fromJson(array: JSONArray): HiroCookieJar {
            if (array.length() > MAX_COOKIES) throw HiroError("apple_store_cookie_invalid")
            val jar = HiroCookieJar()
            try {
                for (index in 0 until array.length()) {
                    val value = array.getJSONObject(index)
                    val domain = value.getString("domain")
                    if (!HiroUrls.isAppleHost(domain)) throw HiroError("apple_store_cookie_invalid")
                    val builder = Cookie.Builder().name(value.getString("name")).value(value.getString("value"))
                        .path(value.getString("path")).expiresAt(value.getLong("expiresAtMs"))
                    if (value.getBoolean("hostOnly")) builder.hostOnlyDomain(domain) else builder.domain(domain)
                    if (value.optBoolean("secure")) builder.secure()
                    if (value.optBoolean("httpOnly")) builder.httpOnly()
                    if (!jar.put(builder.build())) throw HiroError("apple_store_cookie_invalid")
                }
            } catch (failure: HiroError) { throw failure }
            catch (_: Exception) { throw HiroError("apple_store_cookie_invalid") }
            return jar
        }

        private fun cookieTime(value: String): Long? {
            if (value.isBlank()) return null
            if (value.first().isDigit()) {
                return try { java.time.Instant.parse(value).toEpochMilli() }
                catch (_: java.time.DateTimeException) { null }
                catch (_: ArithmeticException) { null }
            }
            for (format in arrayOf("EEE, dd MMM yyyy HH:mm:ss zzz", "EEEE, dd-MMM-yy HH:mm:ss zzz", "EEE MMM d HH:mm:ss yyyy")) {
                val result = try {
                    SimpleDateFormat(format, Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT"); isLenient = false }.parse(value)?.time
                } catch (_: Exception) { null }
                if (result != null) return result
            }
            return null
        }
    }
}

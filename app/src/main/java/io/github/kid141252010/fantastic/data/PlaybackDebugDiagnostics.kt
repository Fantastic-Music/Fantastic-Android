package io.github.kid141252010.fantastic.data

import android.os.Build
import android.webkit.WebView
import io.github.kid141252010.fantastic.BuildConfig
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale
/** Bounded, in-memory, DEBUG-only playback, login and WebView diagnostics. Never stores URLs or credentials. */
internal object PlaybackDebugDiagnostics {
    const val APPLE_STEP_TOKEN_NOT_SENT = 10
    const val APPLE_STEP_TOKEN_FETCH_FAILED = 11
    const val APPLE_STEP_REQUEST_REJECTED = 12
    const val APPLE_SESSION_RESTORED = 1
    const val APPLE_SESSION_FRESH_LOGIN = 2

    enum class Filter { All, Audio, Web }
    private const val MAX_EVENTS = 400
    private const val MAX_ENTRY_CHARS = 420
    private val events = ArrayDeque<String>(MAX_EVENTS)
    private val safeToken = Regex("[A-Za-z0-9_.:/+@-]{1,96}")
    private val safeHost = Regex("[A-Za-z0-9.:-]{1,253}")
    private val safeTrackId = Regex("[A-Za-z0-9_-]{1,80}")
    private val safeMediaType = Regex("[A-Za-z0-9!#$&^_.+/-]{1,96}")

    @Synchronized
    fun audio(
        source: String,
        trackId: String,
        quality: String,
        stage: String,
        event: String,
        httpStatus: Int? = null,
        businessCode: Int? = null,
        errorCode: Int? = null,
        host: String? = null,
        protocol: String? = null,
        mimeType: String? = null,
        bytes: Long? = null,
        expectedBytes: Long? = null,
        range: String? = null,
        format: String? = null,
        bitrate: Int? = null,
    ) {
        if (!BuildConfig.DEBUG) return
        add(buildString {
            append("AUDIO")
            field("source", token(source))
            field("track", trackId.takeIf { safeTrackId.matches(it) } ?: "-")
            field("quality", token(quality))
            field("stage", token(stage))
            field("event", token(event))
            field("http", httpStatus?.takeIf { it in 100..599 }?.toString())
            field("business", businessCode?.toString())
            field("media3", errorCode?.takeIf { it >= 0 }?.toString())
            field("host", host?.lowercase(Locale.ROOT)?.takeIf { safeHost.matches(it) })
            field("protocol", token(protocol))
            field("mime", mimeType?.substringBefore(';')?.takeIf { safeMediaType.matches(it) })
            field("bytes", bytes?.takeIf { it >= 0 }?.toString())
            field("expected", expectedBytes?.takeIf { it >= 0 }?.toString())
            field("range", token(range))
            field("format", token(format))
            field("bitrate", bitrate?.takeIf { it >= 0 }?.toString())
        })
    }

    @Synchronized
    fun web(
        provider: String,
        event: String,
        host: String?,
        scheme: String? = null,
        port: Int? = null,
        mainFrame: Boolean? = null,
        method: String? = null,
        httpStatus: Int? = null,
        errorCode: Int? = null,
        progress: Int? = null,
    ) {
        if (!BuildConfig.DEBUG) return
        add(buildString {
            append("WEB")
            field("provider", token(provider))
            field("event", token(event))
            field("host", host?.lowercase(Locale.ROOT)?.takeIf { safeHost.matches(it) })
            field("scheme", scheme?.lowercase(Locale.ROOT)?.takeIf { it == "https" || it == "http" || it == "about" })
            field("port", port?.takeIf { it in 1..65535 }?.toString())
            field("frame", mainFrame?.let { if (it) "main" else "sub" })
            field("method", method?.uppercase(Locale.ROOT)?.takeIf { it == "GET" || it == "POST" || it == "OTHER" })
            field("http", httpStatus?.takeIf { it in 100..599 }?.toString())
            field("netError", errorCode?.toString())
            field("progress", progress?.takeIf { it in 0..100 }?.toString())
        })
    }

    @Synchronized
    fun login(
        provider: String,
        stage: String,
        failure: String,
        httpStatus: Int? = null,
        businessCode: Int? = null,
        transport: String? = null,
    ) {
        if (!BuildConfig.DEBUG) return
        add(buildString {
            append("LOGIN")
            field("provider", token(provider))
            field("stage", token(stage))
            field("failure", token(failure))
            field("http", httpStatus?.takeIf { it in 100..599 }?.toString())
            field("business", businessCode?.toString())
            field("transport", token(transport))
        })
    }

    /** Fixed numeric catalogue stages only; the shared Debug report never receives a query or credential. */
    @Synchronized
    fun appleCatalog(route: Int, step: Int, httpStatus: Int = 0, appleCode: Int = 0, limit: Int = 0, session: Int = 0) {
        if (!BuildConfig.DEBUG) return
        add("APPLE_CATALOG route=$route step=$step session=$session http=$httpStatus apple=$appleCode limit=$limit")
    }

    /** Numeric chain/source/result only: 1 success, 2 absent, 3 failed, 4 timed out, 5 rejected. */
    @Synchronized
    fun providerResult(chain: Int, source: Int, result: Int, httpStatus: Int = 0, appleCode: Int = 0) {
        if (!BuildConfig.DEBUG) return
        add("PROVIDER chain=$chain source=$source result=$result http=$httpStatus apple=$appleCode")
    }

    /** Fixed quality/availability codes only; no song, URL, response body or credential. */
    @Synchronized
    fun appleQuality(requested: Int, attempted: Int, actual: Int, downgrades: Int, reason: Int, event: Int) {
        if (!BuildConfig.DEBUG) return
        val entry = "AUDIO source=Apple stage=quality requested=$requested attempted=$attempted actual=$actual " +
            "downgrades=$downgrades reason=$reason event=$event"
        add(entry)
        android.util.Log.d("FantasticPlayback", entry)
    }

    @Synchronized
    fun timing(stage: String, elapsedMs: Long, index: Int = -1, bytes: Long = 0L) {
        if (!BuildConfig.DEBUG) return
        val entry = buildString {
            append("AUDIO stage=").append(token(stage) ?: "-").append(" elapsedMs=").append(elapsedMs)
            if (index >= 0) append(" index=").append(index)
            if (bytes > 0) append(" bytes=").append(bytes)
        }
        add(entry)
        android.util.Log.d("FantasticPlayback", entry)
    }

    /** kind 1 is an observed HTTP exchange; kind 2 is a local verification, never a synthetic status. */
    @Synchronized
    fun appleMedia(kind: Int, stage: Int, point: Int, httpStatus: Int, host: String = "") {
        if (!BuildConfig.DEBUG) return
        val entry = buildString {
            append("AUDIO source=Apple stage=media kind=$kind location=$stage point=$point http=$httpStatus")
            field("host", host.lowercase(Locale.ROOT).takeIf { safeHost.matches(it) })
        }
        add(entry)
        android.util.Log.d("FantasticPlayback", entry)
    }


    @Synchronized
    fun clear() {
        if (BuildConfig.DEBUG) events.clear()
    }

    fun export(filter: Filter = Filter.All): String {
        val snapshot = synchronized(this) {
            events.filter { event ->
                filter == Filter.All || when (filter) {
                    Filter.All -> true
                    Filter.Audio -> " AUDIO " in event
                    Filter.Web -> " WEB " in event
                }
            }
        }
        val webView = WebView.getCurrentWebViewPackage()?.let { "${it.packageName}/${it.versionName}" } ?: "unavailable"
        return buildString {
            appendLine("Fantastic playback diagnostics (${filter.name.lowercase(Locale.ROOT)})")
            appendLine("App=${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_SHA}); SDK=${Build.VERSION.SDK_INT}; WebView=$webView")
            appendLine("Captured events=${snapshot.size}; bufferLimit=$MAX_EVENTS; process-local DEBUG buffer")
            appendLine("Privacy: login provider/stage/failure, fixed transport category and numeric HTTP/business codes; public track IDs, quality, MIME and CDN/WebView hosts only. No account IDs, phone numbers, cookies, tokens, full URLs, signed queries, headers, response bodies or exception messages.")
            appendLine("ExportedAt=${DateTimeFormatter.ISO_INSTANT.format(Instant.now())}")
            appendLine("--- events ---")
            snapshot.forEach(::appendLine)
            if (snapshot.isEmpty()) appendLine("No diagnostic events captured for this filter. Clear before reproducing, then copy or share this report.")
        }
    }

    private fun add(entry: String) {
        while (events.size >= MAX_EVENTS) events.removeFirst()
        events.addLast("${DateTimeFormatter.ISO_INSTANT.format(Instant.now())} ${entry.take(MAX_ENTRY_CHARS)}")
    }

    private fun StringBuilder.field(name: String, value: String?) {
        if (value != null && value != "-") append(' ').append(name).append('=').append(value)
    }

    private fun token(value: String?): String? = value?.takeIf { safeToken.matches(it) }
}

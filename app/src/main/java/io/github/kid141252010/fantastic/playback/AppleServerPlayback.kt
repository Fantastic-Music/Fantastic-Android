package io.github.kid141252010.fantastic.playback

import android.util.Base64
import android.os.SystemClock
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.NetworkCoordinator
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.data.FantasticServerConfig
import io.github.kid141252010.fantastic.data.SourceStatus
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.OkHttpClient
import org.json.JSONObject

/** App-owned server templates. No account credentials, templates or license replies reach disk. */
internal class AppleServerPlayback(private val app: FantasticApp) {
    internal data class TemplateKey(val config: FantasticServerConfig, val song: String, val uri: String)
    internal class Template(val handle: Long, val expiresAt: Long) {
        var users = 1 // The loading flight owns the first reference until all its waiters leave.
        var retired = false
    }
    private class TemplateFlight {
        lateinit var result: Deferred<Template>
        var waiters = 0
        var template: Template? = null
    }
    private data class Reply(val body: ByteArray, val maxAgeSeconds: Int?)
    private class TemplateRequestFailure(code: Int) : IOException(BackendText.appleDecryptFailed(code))
    private val http = app.api.client.newBuilder().followRedirects(false).followSslRedirects(false)
        .callTimeout(30, TimeUnit.SECONDS).build()
    private val templateHttp = http.newBuilder().retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // Stop OkHttp's HTTP follow-ups (including 503 Retry-After: 0) from exceeding our cap.
            if (!response.isSuccessful) {
                response.close()
                throw TemplateRequestFailure(response.code)
            }
            response
        }.build()
    private val templates = LinkedHashMap<TemplateKey, Template>(8, 0.75f, true)
    private val flights = mutableMapOf<TemplateKey, TemplateFlight>()
    private val retiredHandles = ArrayDeque<Long>()
    private val lock = Any()
    private val replayLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val templateAdmission = Semaphore(MAX_TEMPLATES)
    private val sampleAdmission = Semaphore(1)
    val replayCache = AppleReplayCache<AppleResolvedTrack>()

    init {
        scope.launch {
            app.prefs.serverState.collect {
                synchronized(replayLock) {
                    val current = app.prefs.serverState.value
                    replayCache.updateSession(AppleReplaySession(current.generation, 0L, current.baseUrl))
                }
                val staleLoads = synchronized(lock) {
                    discardStaleTemplates()
                    flights.filterKeys { it.config != app.prefs.serverState.value }.values.map { it.result }
                }
                staleLoads.forEach { it.cancel(CancellationException("apple_template_source_changed")) }
                drainRetiredHandles()
            }
        }
    }

    fun requireCurrent(config: FantasticServerConfig) {
        if (app.prefs.serverState.value != config) throw IOException(BackendText.appleCacheSourceMismatch)
    }

    fun selectSession(config: FantasticServerConfig): AppleReplaySession = synchronized(replayLock) {
        requireCurrent(config)
        val session = AppleReplaySession(config.generation, 0L, config.baseUrl)
        replayCache.updateSession(session)
        requireCurrent(config)
        session
    }

    private fun endpoint(config: FantasticServerConfig, path: String): HttpUrl {
        requireCurrent(config)
        val base = SourceStatus.normalizeBaseUrl(config.baseUrl) ?: throw IOException(BackendText.serverInvalid)
        return (base.trimEnd('/') + path).toHttpUrl()
    }

    suspend fun manifest(config: FantasticServerConfig, adamId: String): ApplePlaybackManifest {
        require(adamId.isNotEmpty() && adamId.all { it in '0'..'9' })
        val data = data(request(config, Request.Builder().url(endpoint(config, "/parse/song/$adamId")).build()))
        val master = data.optString("masterUrl").takeIf(String::isNotBlank)
            ?: throw IOException(BackendText.appleQualitiesUnavailable)
        val url = mediaUrl(master)
        if (url.encodedPath.endsWith(".m3u8", ignoreCase = true)) return ApplePlaybackManifest(url.toString())
        // Only a successful non-master response permits AAC-LC webplayback. HTTP/business failures propagate.
        val fallback = data(request(config, Request.Builder().url(endpoint(config, "/mv/webplayback/$adamId")).build()))
        val media = fallback.optString("m3u8").takeIf(String::isNotBlank)
            ?: throw IOException(BackendText.appleQualitiesUnavailable)
        return ApplePlaybackManifest(mediaUrl(media).toString(), directMedia = true)
    }

    suspend fun license(config: FantasticServerConfig, adamId: String, uri: String, challenge: ByteArray): ByteArray {
        require(adamId.isNotEmpty() && adamId.all { it in '0'..'9' } && uri.startsWith("data:") && uri.length <= 65_536)
        val body = JSONObject().put("adamId", adamId).put("uri", uri)
            .put("challenge", Base64.encodeToString(challenge, Base64.NO_WRAP)).toString()
        val result = data(request(config, Request.Builder().url(endpoint(config, "/mv/license"))
            .post(body.toRequestBody("application/json".toMediaType())).build()))
        val encoded = result.optString("license").takeIf(String::isNotBlank) ?: throw IOException(BackendText.licenseRejected)
        return try { Base64.decode(encoded, Base64.DEFAULT) }
        catch (error: IllegalArgumentException) { throw IOException(BackendText.licenseRejected, error) }
    }

    /** A lease can outlive eviction, but neither a lease nor an active JNI call can outlive its handle. */
    internal inner class TemplateLease internal constructor(private val key: TemplateKey, private val template: Template) : AutoCloseable {
        private var closed = false

        suspend fun decrypt(bytes: ByteArray, samples: List<AppleEncryptedSample>): ByteArray {
            synchronized(lock) {
                check(!closed)
                requireCurrent(key.config)
                template.users++
            }
            try {
                return sampleAdmission.withPermit {
                    withContext(Dispatchers.Default) {
                        val context = currentCoroutineContext()
                        for (sample in samples) {
                            context.ensureActive()
                            requireCurrent(key.config)
                            if (sample.start < 0 || sample.end > bytes.size || sample.end <= sample.start)
                                throw IOException(BackendText.appleSegmentFormatInvalid)
                            // The existing JNI ABI accepts a single sample array, not an offset into the fragment.
                            val input = bytes.copyOfRange(sample.start, sample.end)
                            val plain = try { Temari.decrypt(template.handle, input) }
                            catch (error: LinkageError) { throw IOException(BackendText.appleTemplateRuntimeUnavailable, error) }
                            finally { input.fill(0) }
                            try {
                                if (plain == null || plain.size != sample.size) {
                                    synchronized(lock) {
                                        if (templates[key] === template) templates.remove(key)
                                        retire(template)
                                    }
                                    throw IOException(BackendText.appleSegmentFormatInvalid)
                                }
                                plain.copyInto(bytes, sample.start)
                            } finally { plain?.fill(0) }
                        }
                        context.ensureActive()
                        requireCurrent(key.config)
                        bytes
                    }
                }
            } finally {
                synchronized(lock) { release(template) }
                drainRetiredHandles()
            }
        }

        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
                release(template)
            }
            drainRetiredHandles()
        }
    }

    suspend fun acquireTemplate(config: FantasticServerConfig, adamId: String, uri: String): TemplateLease {
        requireCurrent(config)
        require(adamId.isNotEmpty() && adamId.all { it in '0'..'9' } && uri.startsWith("skd://") && uri.length <= 65_536)
        require((adamId == "0") == (uri == PREFETCH_URI))
        val key = TemplateKey(config, adamId, uri)
        val flight: TemplateFlight?
        val cached: TemplateLease?
        synchronized(lock) {
            discardStaleTemplates()
            cached = templates[key]?.let {
                it.users++
                TemplateLease(key, it)
            }
            flight = if (cached != null) null else (flights[key]?.takeIf { it.template?.retired != true } ?: TemplateFlight().also { next ->
                next.result = scope.async(start = CoroutineStart.LAZY) { loadTemplate(key, next) }
                flights[key] = next
            }).also { it.waiters++ }
        }
        drainRetiredHandles()
        if (cached != null) return cached
        checkNotNull(flight)
        try {
            val template = flight.result.await()
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                requireCurrent(config)
                template.users++
                return TemplateLease(key, template)
            }
        } finally {
            val last = synchronized(lock) {
                flight.waiters--
                if (flight.waiters == 0) {
                    if (flights[key] === flight) flights.remove(key)
                    true
                } else false
            }
            if (last) {
                // A cancelled last waiter owns cancellation through native-open completion and handle retirement.
                withContext(NonCancellable) { flight.result.cancelAndJoin() }
                synchronized(lock) { flight.template?.let(::release) }
            }
            drainRetiredHandles()
        }
    }

    suspend fun decrypt(config: FantasticServerConfig, bytes: ByteArray, samples: List<AppleEncryptedSample>,
        adamId: String, uri: String): ByteArray = acquireTemplate(config, adamId, uri).use { it.decrypt(bytes, samples) }

    private suspend fun loadTemplate(key: TemplateKey, flight: TemplateFlight): Template = templateAdmission.withPermit {
        requireCurrent(key.config)
        val reply = loadTemplateReply(key)
        var handle = 0L
        try {
            withContext(Dispatchers.Default) {
                currentCoroutineContext().ensureActive()
                requireCurrent(key.config)
                handle = try { Temari.open(reply.body) }
                catch (error: LinkageError) { throw IOException(BackendText.appleTemplateRuntimeUnavailable, error) }
                if (handle == 0L) throw IOException(BackendText.appleTemplateFormatInvalid)
                val ttl = reply.maxAgeSeconds?.toLong()?.times(1_000L) ?: 3_600_000L
                val template = Template(handle, SystemClock.elapsedRealtime() + ttl)
                val context = currentCoroutineContext()
                synchronized(lock) {
                    context.ensureActive()
                    requireCurrent(key.config)
                    if (flight.waiters == 0 || flights[key] !== flight) throw CancellationException("apple_template_load_cancelled")
                    discardStaleTemplates()
                    templates.put(key, template)?.let(::retire)
                    flight.template = template
                    handle = 0L // Ownership transferred to the index and flight reference.
                    while (templates.size > MAX_TEMPLATES) {
                        val oldest = templates.entries.iterator()
                        val entry = oldest.next()
                        oldest.remove()
                        retire(entry.value)
                    }
                }
                template
            }
        } finally {
            reply.body.fill(0)
            if (handle != 0L) Temari.close(handle)
            drainRetiredHandles()
        }
    }

    private suspend fun loadTemplateReply(key: TemplateKey): Reply {
        val templateRequest = if (key.song == "0" && key.uri == PREFETCH_URI) null else {
            val url = endpoint(key.config, "/key").newBuilder().addQueryParameter("adamId", key.song)
                .addQueryParameter("uri", key.uri).build()
            Request.Builder().url(url).build()
        }
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            requireCurrent(key.config)
            try {
                val reply = if (templateRequest == null) {
                    Reply(withContext(Dispatchers.IO) { app.assets.open("apple/prefetch-template.json").use { it.readBytes() } }, null)
                } else {
                    val started = SystemClock.elapsedRealtime()
                    try {
                        request(key.config, templateRequest, templateHttp, urgent = retries == 0)
                    } finally {
                        PlaybackDebugDiagnostics.timing("apple-template", SystemClock.elapsedRealtime() - started)
                    }
                }
                try {
                    return Reply(validateTemplate(reply.body, key), reply.maxAgeSeconds)
                } finally {
                    reply.body.fill(0)
                }
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                requireCurrent(key.config)
                // One shared flight gets at most three server attempts; local/native failures do not retry.
                if (templateRequest == null || retries == 2) throw error
                delay(500L shl retries++)
            }
        }
    }

    private fun validateTemplate(bytes: ByteArray, key: TemplateKey): ByteArray {
        if (bytes.size.toLong() > MAX_REPLY_BYTES) throw IOException(BackendText.appleTemplateFormatInvalid)
        val body = try { JSONObject(bytes.toString(Charsets.UTF_8)) }
        catch (_: org.json.JSONException) { throw IOException(BackendText.appleTemplateFormatInvalid) }
        if (body.has("code")) {
            val code = body.opt("code") as? Number ?: throw IOException(BackendText.appleTemplateFormatInvalid)
            val value = code.toLong()
            if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() || code.toDouble() != value.toDouble())
                throw IOException(BackendText.appleTemplateFormatInvalid)
            if (value != 0L) throw IOException(BackendText.appleTemplateRejected(value.toInt()))
        }
        for ((field, expected) in listOf("adamId" to key.song, "uri" to key.uri, "keyUri" to key.uri)) {
            if (body.has(field) && body.opt(field)?.toString() != expected)
                throw IOException(BackendText.appleTemplateIdentityMismatch)
        }
        // The server contract is a raw template, not a wrapper-specific data envelope. Canonicalize
        // only native inputs so duplicate/escaped unrelated fields cannot confuse the flat JNI parser.
        val result = JSONObject()
        for ((field, minimum) in listOf("ctx" to 0x8000, "state" to 0x2000)) {
            val encoded = body.opt(field) as? String ?: throw IOException(BackendText.appleTemplateFormatInvalid)
            if (!TEMPLATE_BASE64.matches(encoded) || encoded.length % 4 != 0)
                throw IOException(BackendText.appleTemplateFormatInvalid)
            val decoded = try { Base64.decode(encoded, Base64.NO_WRAP) }
            catch (_: IllegalArgumentException) { throw IOException(BackendText.appleTemplateFormatInvalid) }
            try {
                if (decoded.size < minimum || decoded.size.toLong() > MAX_REPLY_BYTES)
                    throw IOException(BackendText.appleTemplateFormatInvalid)
            } finally { decoded.fill(0) }
            result.put(field, encoded)
        }
        for (field in arrayOf("rcx", "rax", "rdx", "r9", "rbp")) {
            val value = (body.opt(field) as? String)?.trim() ?: throw IOException(BackendText.appleTemplateFormatInvalid)
            if (!TEMPLATE_REGISTER.matches(value)) throw IOException(BackendText.appleTemplateFormatInvalid)
            result.put(field, value)
        }
        return result.toString().toByteArray(Charsets.UTF_8)
    }

    // All index/reference mutations are under lock; native work never holds that lock.
    private fun retire(template: Template) {
        if (template.retired) return
        template.retired = true
        if (template.users == 0) retiredHandles.addLast(template.handle)
    }

    private fun release(template: Template) {
        check(template.users > 0)
        template.users--
        if (template.retired && template.users == 0) retiredHandles.addLast(template.handle)
    }

    private fun drainRetiredHandles() {
        while (true) {
            val handle = synchronized(lock) { if (retiredHandles.isEmpty()) null else retiredHandles.removeFirst() } ?: return
            Temari.close(handle)
        }
    }

    private fun discardStaleTemplates() {
        val current = app.prefs.serverState.value
        val now = SystemClock.elapsedRealtime()
        val iterator = templates.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.config != current || entry.value.expiresAt <= now) {
                iterator.remove()
                retire(entry.value)
            }
        }
    }

    private fun data(reply: Reply): JSONObject {
        val body = try { JSONObject(reply.body.toString(Charsets.UTF_8)) }
        catch (_: org.json.JSONException) { throw IOException(BackendText.stateJsonObject) }
        val code = body.opt("code") as? Number ?: throw IOException(BackendText.wrapperStatusInvalid)
        if (code.toLong() != 0L) throw IOException("${BackendText.wrapperRequestFailed} (code=${code.toLong()})")
        return body.optJSONObject("data") ?: throw IOException(BackendText.wrapperStatusInvalid)
    }

    private suspend fun request(config: FantasticServerConfig, request: Request, client: OkHttpClient = http,
        urgent: Boolean = true): Reply {
        requireCurrent(config)
        val result = when {
            // The license exchange is not an idempotent read. Do not replay it across routes.
            request.method != "GET" -> execute(NetworkCoordinator.client(client).newCall(request))
            client === templateHttp -> appleReadOnce(client, request, urgent) { call, _ ->
                requireCurrent(config)
                execute(call)
            }
            else -> applePlaylistRead { first ->
                appleReadOnce(client, request, first) { call, _ ->
                    requireCurrent(config)
                    execute(call)
                }
            }
        }
        try { requireCurrent(config) } catch (error: IOException) { result.body.fill(0); throw error }
        return result
    }

    private suspend fun execute(call: Call): Reply =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(
                        if (error is TemplateRequestFailure) error else IOException(BackendText.wrapperRequestFailed))
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val reply = response.use {
                            if (!it.isSuccessful) throw IOException(BackendText.appleDecryptFailed(it.code))
                            val body = it.body ?: throw IOException(BackendText.audioResponseEmpty)
                            if (body.contentLength() > MAX_REPLY_BYTES) throw IOException(BackendText.downloadFileTooLarge)
                            val source = body.source()
                            if (source.request(MAX_REPLY_BYTES + 1L)) throw IOException(BackendText.downloadFileTooLarge)
                            Reply(source.readByteArray(), it.cacheControl.maxAgeSeconds.takeIf { seconds -> seconds >= 0 })
                        }
                        if (continuation.isActive) continuation.resume(reply) { _, value, _ -> value.body.fill(0) }
                        else reply.body.fill(0)
                    } catch (error: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }

    private fun mediaUrl(value: String): HttpUrl {
        val url = value.toHttpUrlOrNull() ?: throw IOException(BackendText.appleMediaUriInvalid)
        if (url.scheme != "https" || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            !(url.host == "apple.com" || url.host.endsWith(".apple.com") || url.host.endsWith(".mzstatic.com"))) {
            throw IOException(BackendText.appleMediaUriInvalid)
        }
        return url
    }

    private companion object {
        const val PREFETCH_URI = "skd://itunes.apple.com/P000000000/s1/e1"
        const val MAX_TEMPLATES = 8
        const val MAX_REPLY_BYTES = 16_777_216L
        val TEMPLATE_BASE64 = Regex("[A-Za-z0-9+/]*={0,2}")
        val TEMPLATE_REGISTER = Regex("(?:0x)?[0-9a-fA-F]{1,16}")
    }
}

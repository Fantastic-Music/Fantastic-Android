package io.github.kid141252010.fantastic.apple.runtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.data.AppleCatalogTokenMissingException
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import io.github.kid141252010.fantastic.data.appleTransportToken
import io.github.kid141252010.fantastic.data.BackendText
import io.github.kid141252010.fantastic.FantasticApp
import io.github.kid141252010.fantastic.playback.AppleReplaySession
import io.github.kid141252010.fantastic.apple.hiro.HiroSampleMetadata
import io.github.kid141252010.fantastic.apple.hiro.HiroSampleMetadataCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class AppleRuntimeClient(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val revision = AtomicLong(0)
    private val consumers = linkedSetOf<String>()
    private val _state = MutableStateFlow(AppleRuntimeSnapshot.starting)
    val state: StateFlow<AppleRuntimeSnapshot> = _state.asStateFlow()
    private val _challenge = MutableStateFlow<AppleRuntimeChallenge?>(null)
    val challenge: StateFlow<AppleRuntimeChallenge?> = _challenge.asStateFlow()
    private val _loginProgress = MutableStateFlow<AppleLoginProgress?>(null)
    val loginProgress = _loginProgress.asStateFlow()
    private val _loginTrace = MutableStateFlow<List<AppleLoginTraceEvent>>(emptyList())
    val loginTrace: StateFlow<List<AppleLoginTraceEvent>> = _loginTrace.asStateFlow()
    private var connection: RuntimeConnection? = null
    private var closed = false
    private inner class LoginAttempt(val link: Link, val requestId: String, val revision: Long) {
        var dispatched = false
        var cancelled = false
        var terminal: String? = null
        var diagnostic: String? = null
    }

    private inner class CancellationTarget(val link: Link?, val requestId: String?, val epoch: Long, val generation: Long)
    private data class TransportTrace(
        val musicTokenStage: Int,
        val catalogTokenStage: Int,
        val pageHttp: Int,
        val scriptHttp: Int,
        val redirect: Int,
        val bytes: Int,
        val candidates: Int,
    )
    private var activeLogin: LoginAttempt? = null
    private var traceLogin: LoginAttempt? = null
    private var transportTrace: TransportTrace? = null
    private var sessionTrace = AppleSessionDiagnostics()
    private var freshCatalogGeneration: Pair<Long, Long>? = null

    fun catalogDiagnosticSession(): Int = synchronized(lock) {
        if (freshCatalogGeneration == (_state.value.runtimeEpoch to _state.value.loginGeneration))
            PlaybackDebugDiagnostics.APPLE_SESSION_FRESH_LOGIN else PlaybackDebugDiagnostics.APPLE_SESSION_RESTORED
    }
    private data class ManifestRequest(val epoch: Long, val generation: Long, val revision: Long,
        val account: String, val song: String, val download: Boolean)
    private val manifests = AppleAuthorizationMemo<ManifestRequest, String>(scope, 64) { 1L }

    private fun manifestRequest(adamId: String, download: Boolean, session: AppleDeviceSession) =
        ManifestRequest(session.epoch, session.generation, session.revision, session.accountKey, adamId, download)

    fun forgetManifest(adamId: String, download: Boolean, session: AppleDeviceSession) {
        manifests.forget(manifestRequest(adamId, download, session))
    }

    private fun appendTraceLocked(stage: String, value: Int = 0) {
        if (!BuildConfig.DEBUG) return
        val previous = _loginTrace.value
        val terminal = traceLogin?.terminal
        val keepTerminal = terminal != null && stage != terminal
        val count = if (keepTerminal && previous.lastOrNull()?.stage == terminal) previous.size - 1 else previous.size
        val reserved = if (keepTerminal) 2 else 1
        _loginTrace.value = buildList {
            for (i in maxOf(0, count - (32 - reserved)) until count) add(previous[i])
            add(AppleLoginTraceEvent(stage, value))
            if (keepTerminal) add(AppleLoginTraceEvent(terminal!!, 0))
        }
    }

    private fun finishTraceLocked(attempt: LoginAttempt, stage: String, diagnostic: String? = null) {
        if (traceLogin !== attempt || attempt.terminal != null) return
        attempt.terminal = stage
        attempt.diagnostic = diagnostic
        appendTraceLocked(stage)
    }

    fun loginDiagnostics(): String = synchronized(lock) {
        val current = _state.value
        val pending = _challenge.value
        buildString {
            appendLine("availability=${current.availability.wire}")
            appendLine("login=${current.login.wire}")
            appendLine("diagnostic=${current.diagnostic?.let(::safeRuntimeDiagnostic) ?: "none"}")
            appendLine("rpc_diagnostic=${traceLogin?.diagnostic ?: "none"}")
            appendLine("prompt_present=${if (pending == null) 0 else 1}")
            appendLine("prompt_kind=${pending?.kind?.wire ?: 0}")
            appendLine("session_persistence=${sessionTrace.persistence}")
            appendLine("session_validation=${sessionTrace.validation}")
            appendLine("session_invalid_reason=${sessionTrace.reason}")
            transportTrace?.let {
                appendLine("music_token_stage=${it.musicTokenStage}")
                appendLine("catalog_token_stage=${it.catalogTokenStage}")
                appendLine("catalog_token_page_http=${it.pageHttp}")
                appendLine("catalog_token_script_http=${it.scriptHttp}")
                appendLine("catalog_token_redirect=${it.redirect}")
                appendLine("catalog_token_bytes=${it.bytes}")
                appendLine("catalog_token_candidates=${it.candidates}")
            }
            _loginTrace.value.forEach { appendLine("${it.stage}=${it.value}") }
        }
    }

    private inner class Link(val owner: RuntimeConnection, val api: IAppleRuntimeService, val binder: IBinder) {
        val leases = mutableMapOf<String, String>()
        val mutex = Mutex()
        val death = IBinder.DeathRecipient { disconnected(owner, "service_died") }
    }

    private inner class RuntimeConnection : ServiceConnection {
        val ready = CompletableDeferred<Link>()
        var bound = false // main thread
        var link: Link? = null
        val callback = object : IAppleRuntimeCallback.Stub() {
            override fun onRuntimeState(availability: Int, login: Int, entitlement: Int,
                mediaCapabilityMask: Int, accountKey: String?, displayName: String?, storefront: String?,
                runtimeEpoch: Long, loginGeneration: Long, diagnostic: String?) {
                accept(this@RuntimeConnection, AppleRuntimeSnapshot.fromWire(availability, login,
                    entitlement, mediaCapabilityMask, accountKey, displayName, storefront,
                    runtimeEpoch, loginGeneration, diagnostic?.let(::safeRuntimeDiagnostic)))
                scope.launch {
                    val values = try { link?.api?.sessionDiagnostics() } catch (_: Exception) { null }
                    if (values != null && values.size == 3) synchronized(lock) {
                        if (connection === this@RuntimeConnection && !closed)
                            sessionTrace = AppleSessionDiagnostics(values[0], values[1], values[2])
                    }
                }
            }

            override fun onChallenge(id: Long, kind: Int, title: String?, message: String?, labels: Array<out String>?,
                keyboards: IntArray?, secure: BooleanArray?, values: Array<out String>?, choices: Array<out String>?,
                actions: Array<out String>?, epoch: Long, generation: Long) {
                synchronized(lock) {
                    if (connection !== this@RuntimeConnection || closed) return
                    val current = _state.value
                    if (current.runtimeEpoch != epoch || current.loginGeneration != generation) return
                    if ("settings" !in consumers) {
                        val target = link
                        scope.launch { runCatching { target?.api?.invalidateSession(epoch, generation) } }
                        return
                    }
                    _challenge.value = AppleRuntimeChallenge.fromWire(id, kind, title.orEmpty(), message.orEmpty(),
                        requireNotNull(labels), requireNotNull(keyboards), requireNotNull(secure), requireNotNull(values),
                        requireNotNull(choices), requireNotNull(actions), epoch, generation)
                }
            }

            override fun onChallengeClosed(id: Long, epoch: Long, generation: Long) {
                synchronized(lock) {
                    if (connection !== this@RuntimeConnection) return
                    val pending = _challenge.value
                    if (pending?.id == id && pending.runtimeEpoch == epoch &&
                        pending.loginGeneration == generation) _challenge.value = null
                }
            }

            override fun onLoginStage(stage: String?, value: Int, epoch: Long, generation: Long, requestId: String?) {
                if (stage == null || !isAppleLoginStage(stage, value)) return
                synchronized(lock) {
                    if (closed || connection !== this@RuntimeConnection) return
                    val attempt = traceLogin ?: return
                    if (attempt.link.owner !== this@RuntimeConnection || attempt.requestId != requestId) return
                    val current = _state.value
                    if (current.runtimeEpoch != epoch || current.loginGeneration != generation) return
                    if (attempt.cancelled || attempt.revision != revision.get()) return
                    appleLoginProgress(stage, value)?.let { _loginProgress.value = it }
                    appendTraceLocked(stage, value)
                }
            }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!isCurrent(this)) return
            scope.launch {
                val value = Link(this@RuntimeConnection, IAppleRuntimeService.Stub.asInterface(binder), binder)
                try {
                    binder.linkToDeath(value.death, 0)
                    link = value
                    value.api.registerCallback(callback)
                    value.api.probe()
                    if (!isCurrent(this@RuntimeConnection)) {
                        dispose(this@RuntimeConnection)
                        return@launch
                    }
                    ready.complete(value)
                    val names = synchronized(lock) { consumers.toList() }
                    names.forEach { openLease(value, it) }
                } catch (_: Exception) { disconnected(this@RuntimeConnection, "service_register_failed") }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) { disconnected(this, "service_disconnected") }
        override fun onBindingDied(name: ComponentName) { disconnected(this, "service_binding_died") }
        override fun onNullBinding(name: ComponentName) { disconnected(this, "service_null_binding") }
    }

    private fun accept(owner: RuntimeConnection, next: AppleRuntimeSnapshot) {
        synchronized(lock) {
            if (closed || connection !== owner) return
            val previous = _state.value
            if (previous.runtimeEpoch == next.runtimeEpoch && next.loginGeneration < previous.loginGeneration) return
            if (next.login == AppleLoginState.SignedIn && traceLogin?.let {
                    it.link.owner === owner && it.revision == revision.get() &&
                        it.terminal != "rpc_failed" && it.terminal != "rpc_cancelled"
                } == true) freshCatalogGeneration = next.runtimeEpoch to next.loginGeneration
            if (next.runtimeEpoch != 0L) {
                (appContext as FantasticApp).appleReplayCache.updateSession(
                    next.accountKey?.takeIf { next.login == AppleLoginState.SignedIn }?.let {
                        AppleReplaySession(next.runtimeEpoch, next.loginGeneration, it)
                    },
                )
            }
            if (previous.runtimeEpoch != next.runtimeEpoch || previous.loginGeneration != next.loginGeneration ||
                previous.accountKey != next.accountKey || next.login != AppleLoginState.SignedIn) manifests.clear()
            _state.value = next
            if (next.login != AppleLoginState.Challenge || _challenge.value?.let {
                    it.runtimeEpoch != next.runtimeEpoch || it.loginGeneration != next.loginGeneration
                } == true) _challenge.value = null
        }
    }

    private fun isCurrent(value: RuntimeConnection): Boolean = synchronized(lock) { !closed && connection === value }

    private suspend fun connected(): Link {
        val owner = synchronized(lock) {
            check(!closed) { "runtime_closed" }
            check(consumers.isNotEmpty()) { "runtime_has_no_consumers" }
            connection ?: RuntimeConnection().also {
                connection = it
                _state.value = AppleRuntimeSnapshot.starting
            }
        }
        withContext(Dispatchers.Main.immediate) {
            if (isCurrent(owner) && !owner.bound) {
                owner.bound = try {
                    appContext.bindService(Intent(appContext, AppleRuntimeService::class.java), owner, Context.BIND_AUTO_CREATE)
                } catch (_: SecurityException) { false }
                if (!owner.bound) disconnected(owner, "service_bind_failed")
            }
        }
        return withTimeout(30_000L) { owner.ready.await() }
    }

    fun retainLease(consumer: String) {
        require(consumer.isNotBlank())
        val added = synchronized(lock) { check(!closed); consumers.add(consumer) }
        if (added) scope.launch {
            try { openLease(connected(), consumer) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { operationFailed("service_bind_failed") }
        }
    }

    fun releaseLease(consumer: String) {
        val owner = synchronized(lock) { consumers.remove(consumer); connection }
        scope.launch {
            owner?.link?.let { link -> link.mutex.withLock {
                link.leases.remove(consumer)?.let { runCatching { link.api.closeLease(it) } }
            } }
            unbindIfUnused()
        }
    }

    private suspend fun openLease(link: Link, consumer: String) = link.mutex.withLock {
        if (!isCurrent(link.owner) || synchronized(lock) { consumer !in consumers } || consumer in link.leases) return@withLock
        val lease = link.api.openLease(consumer)
        check(!lease.isNullOrBlank()) { "lease_refused" }
        if (isCurrent(link.owner) && synchronized(lock) { consumer in consumers }) link.leases[consumer] = lease
        else link.api.closeLease(lease)
    }

    private suspend fun <T> withRemote(requireReady: Boolean = true, block: suspend (Link) -> T): T = withContext(Dispatchers.IO) {
        val consumer = "rpc:${UUID.randomUUID()}"
        synchronized(lock) { check(!closed); consumers.add(consumer) }
        try {
            val link = connected()
            openLease(link, consumer)
            if (requireReady) {
                val ready = withTimeout(30_000L) { state.first {
                    !isCurrent(link.owner) || it.availability != AppleRuntimeAvailability.Starting
                } }
                check(isCurrent(link.owner) && ready.availability == AppleRuntimeAvailability.Ready) { "native_runtime_unavailable" }
            }
            block(link)
        } finally {
            releaseLease(consumer)
        }
    }

    fun probe() { scope.launch {
        try { withRemote(requireReady = false) { it.api.probe() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { operationFailed("native_initialize_failed") }
    } }

    suspend fun login(username: String, password: String) = withRemote { link ->
        require(username.isNotBlank() && password.isNotEmpty())
        val attempt = synchronized(lock) {
            check(activeLogin == null) { "apple_login_in_progress" }
            manifests.clear()
            LoginAttempt(link, UUID.randomUUID().toString(), revision.incrementAndGet()).also {
                activeLogin = it
                traceLogin = it
                _loginProgress.value = null
                _loginTrace.value = emptyList()
                appendTraceLocked("rpc_started")
            }
        }
        suspendCancellableCoroutine<Unit> { continuation ->
            val consumer = "login:${UUID.randomUUID()}"
            synchronized(lock) { consumers.add(consumer) }
            scope.launch {
                try {
                    val dispatch = synchronized(lock) {
                        if (attempt.cancelled || !continuation.isActive) false
                        else { attempt.dispatched = true; true }
                    }
                    check(dispatch) { "apple_login_cancelled" }
                    val result = publicRuntimeSnapshot(link.api.login(username, password, attempt.requestId))
                    synchronized(lock) {
                        check(!attempt.cancelled) { "apple_login_cancelled" }
                        check(revision.get() == attempt.revision && isCurrent(link.owner)) { "apple_login_superseded" }
                        accept(link.owner, result)
                        finishTraceLocked(attempt, "rpc_returned")
                    }
                    if (continuation.isActive) continuation.resume(Unit)
                } catch (error: Exception) {
                    val diagnostic = synchronized(lock) {
                        when {
                            attempt.cancelled -> "apple_login_cancelled"
                            !isCurrent(link.owner) -> "apple_login_service_unavailable"
                            revision.get() != attempt.revision -> "apple_login_superseded"
                            else -> generateSequence(error as Throwable?) { it.cause }.take(6)
                                .mapNotNull { cause -> cause.message?.substringAfterLast(": ")?.takeIf(::isAppleLoginDiagnostic) }
                                .firstOrNull() ?: "apple_login_failed"
                        }.also { finishTraceLocked(attempt, "rpc_failed", it) }
                    }
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException(diagnostic))
                } finally {
                    synchronized(lock) { if (activeLogin === attempt) activeLogin = null }
                    releaseLease(consumer)
                }
            }
            continuation.invokeOnCancellation {
                val dispatched = synchronized(lock) {
                    attempt.cancelled = true
                    finishTraceLocked(attempt, "rpc_cancelled", "apple_login_cancelled")
                    attempt.dispatched
                }
                if (dispatched) scope.launch { runCatching { link.api.cancelLoginRequest(attempt.requestId) } }
            }
        }
    }

    suspend fun answerChallenge(pending: AppleRuntimeChallenge, selectedButton: Int, values: List<String>,
        dismissed: Boolean = false): Boolean = withRemote { link ->
        val owned = synchronized(lock) {
            !closed && connection === link.owner && _challenge.value == pending &&
                _state.value.runtimeEpoch == pending.runtimeEpoch &&
                _state.value.loginGeneration == pending.loginGeneration
        }
        if (!owned || !pending.accepts(selectedButton, values, dismissed)) return@withRemote false
        val result = link.api.answerChallenge(pending.id, selectedButton, values.toTypedArray(), dismissed,
            pending.runtimeEpoch, pending.loginGeneration)
        if (result) synchronized(lock) {
            if (!closed && connection === link.owner && _challenge.value == pending)
                _challenge.value = null
        }
        result
    }

    private fun cancellationTarget(interactiveOnly: Boolean = false): CancellationTarget? = synchronized(lock) {
        val attempt = activeLogin
        val current = _state.value
        if (interactiveOnly && attempt == null && _challenge.value == null &&
            current.login != AppleLoginState.Authenticating && current.login != AppleLoginState.Challenge) return null
        revision.incrementAndGet()
        manifests.clear()
        _challenge.value = null
        attempt?.let {
            it.cancelled = true
            finishTraceLocked(it, "rpc_cancelled", "apple_login_cancelled")
        }
        CancellationTarget(attempt?.link ?: connection?.link,
            attempt?.takeIf { it.dispatched }?.requestId, current.runtimeEpoch, current.loginGeneration)
    }

    private fun cancelCaptured(target: CancellationTarget) {
        val api = target.link?.api ?: return
        target.requestId?.let { api.cancelLoginRequest(it) }
        if (target.epoch != 0L) api.invalidateSession(target.epoch, target.generation)
    }

    /** Capture ownership before scheduling: a later login must never be cancelled by this work. */
    fun invalidate() {
        val target = cancellationTarget() ?: return
        scope.launch { runCatching { cancelCaptured(target) } }
    }

    fun cancelInteractive() {
        val target = cancellationTarget(interactiveOnly = true) ?: return
        scope.launch { runCatching { cancelCaptured(target) } }
    }

    suspend fun cancelLogin() {
        val target = cancellationTarget() ?: return
        withContext(Dispatchers.IO) { cancelCaptured(target) }
    }

    fun logout() { scope.launch {
        try { logoutAccount() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { operationFailed("native_logout_failed") }
    } }

    suspend fun logoutAccount() {
        (appContext as FantasticApp).appleReplayCache.updateSession(null)
        revision.incrementAndGet()
        manifests.clear()
        _challenge.value = null
        withRemote { it.api.logout() }
    }

    private fun session(): AppleDeviceSession = synchronized(lock) {
        val value = state.value
        check(value.availability == AppleRuntimeAvailability.Ready && value.login == AppleLoginState.SignedIn &&
            !value.accountKey.isNullOrBlank()) { "apple_login_required" }
        AppleDeviceSession(value.runtimeEpoch, value.loginGeneration, value.accountKey, revision.get())
    }

    fun isCurrent(expected: AppleDeviceSession): Boolean = synchronized(lock) {
        val value = state.value
        revision.get() == expected.revision &&
            value.availability == AppleRuntimeAvailability.Ready && value.login == AppleLoginState.SignedIn &&
            value.runtimeEpoch == expected.epoch && value.loginGeneration == expected.generation &&
            value.accountKey == expected.accountKey
    }

    fun requireCurrent(expected: AppleDeviceSession) {
        check(isCurrent(expected)) { "runtime_session_changed" }
    }

    private fun checkSession(link: Link, expected: AppleDeviceSession) {
        check(isCurrent(link.owner)) { "runtime_session_changed" }
        requireCurrent(expected)
    }

    suspend fun transport(expected: AppleDeviceSession? = null, catalogRoute: Int = 0): AppleDeviceTransport = withRemote { link ->
        val session = expected ?: session()
        checkSession(link, session)
        val wire = link.api.accountTransport(session.epoch, session.generation, session.accountKey)
        val json = try { JSONObject(wire) }
        catch (_: Exception) { throw IllegalStateException("invalid_account_transport") }
        currentCoroutineContext().ensureActive()
        checkSession(link, session)
        val developerToken = appleTransportToken(json.opt("developerToken") as? String)
        currentCoroutineContext().ensureActive()
        checkSession(link, session)
        synchronized(lock) {
            transportTrace = TransportTrace(
                musicTokenStage = json.optInt("musicTokenStage", 0),
                catalogTokenStage = json.optInt("catalogTokenStage", 0),
                pageHttp = json.optInt("pageHttp", 0),
                scriptHttp = json.optInt("scriptHttp", 0),
                redirect = json.optInt("redirect", 0),
                bytes = json.optInt("bytes", 0),
                candidates = json.optInt("candidates", 0),
            )
        }
        if (developerToken == null) {
            PlaybackDebugDiagnostics.appleCatalog(catalogRoute, step = PlaybackDebugDiagnostics.APPLE_STEP_TOKEN_FETCH_FAILED,
                session = catalogDiagnosticSession())
            throw AppleCatalogTokenMissingException()
        }
        AppleDeviceTransport(json.optString("accountId"), json.optString("storefront"),
            developerToken,
            appleTransportToken(json.opt("musicUserToken") as? String).orEmpty(),
            session.epoch, session.generation, session.revision).also {
            // Catalogue requests use the developer token; the media-user-token is only
            // needed for subscriber-scoped endpoints and playback licensing.
            check(it.accountId == session.accountKey && it.storefront.isNotBlank()) {
                "missing_account_transport"
            }
            check(it.developerToken.isNotBlank()) { BackendText.appleCatalogTokenMissing }
        }
    }

    fun requireCurrent(transport: AppleDeviceTransport) {
        val value = state.value
        check(value.availability == AppleRuntimeAvailability.Ready && value.login == AppleLoginState.SignedIn &&
            value.accountKey == transport.accountId && value.runtimeEpoch == transport.runtimeEpoch &&
            value.loginGeneration == transport.sessionGeneration && revision.get() == transport.requestRevision) {
            "runtime_session_changed"
        }
    }

    suspend fun playbackSession(): AppleDeviceSession = withRemote { link ->
        session().also { checkSession(link, it) }
    }

    suspend fun manifest(adamId: String, download: Boolean, session: AppleDeviceSession): String = withRemote { link ->
        checkSession(link, session)
        val result = manifests.get(manifestRequest(adamId, download, session)) {
            checkSession(link, session)
            link.api.manifest(adamId, download, session.epoch, session.generation, session.accountKey).also {
                currentCoroutineContext().ensureActive()
                checkSession(link, session)
            }
        }
        currentCoroutineContext().ensureActive()
        checkSession(link, session)
        result
    }

    suspend fun decryptSamples(bytes: ByteArray, offsets: IntArray, sizes: IntArray,
        adamIds: Array<String>, keyUris: Array<String>, metadata: List<HiroSampleMetadata>,
        authorizationAdamId: String, download: Boolean, session: AppleDeviceSession): ByteArray = withRemote { link ->
        require(bytes.isNotEmpty() && offsets.isNotEmpty() && offsets.size == sizes.size &&
            offsets.size == adamIds.size && offsets.size == keyUris.size)
        val sampleMetadata = HiroSampleMetadataCodec.encode(metadata, sizes)
        checkSession(link, session)
        AppleSharedMemoryNative.load()
        link.api.allocateSharedMemory(bytes.size).use { memory ->
            val mapped = AppleSharedMemoryNative.map(memory.fd, bytes.size)
            try {
                mapped.put(bytes)
                checkSession(link, session)
                link.api.decrypt(memory, bytes.size, offsets, sizes, adamIds, keyUris,
                    sampleMetadata, authorizationAdamId, download, session.epoch, session.generation, session.accountKey)
                currentCoroutineContext().ensureActive()
                checkSession(link, session)
                mapped.position(0)
                mapped.get(bytes)
                bytes
            } finally { AppleSharedMemoryNative.unmap(mapped) }
        }
    }

    private fun operationFailed(code: String) {
        synchronized(lock) { if (!closed) _state.value = _state.value.copy(diagnostic = code) }
    }

    private fun disconnected(owner: RuntimeConnection, diagnostic: String) {
        synchronized(lock) {
            if (connection !== owner) return
            manifests.clear()
            activeLogin?.let { finishTraceLocked(it, "rpc_failed", "apple_login_service_unavailable") }
            connection = null
            revision.incrementAndGet()
            _challenge.value = null
            _state.value = AppleRuntimeSnapshot.starting.copy(availability = AppleRuntimeAvailability.Disconnected,
                diagnostic = diagnostic)
        }
        owner.ready.completeExceptionally(IllegalStateException(diagnostic))
        scope.launch { dispose(owner) }
    }

    private suspend fun unbindIfUnused() {
        val owner = synchronized(lock) {
            if (consumers.isNotEmpty()) return
            connection.also { connection = null }
        } ?: return
        _challenge.value = null
        dispose(owner)
    }

    private suspend fun dispose(owner: RuntimeConnection) {
        owner.link?.let { link -> link.mutex.withLock {
            link.leases.values.forEach { lease -> runCatching { link.api.closeLease(lease) } }
            link.leases.clear()
            runCatching { link.api.unregisterCallback(owner.callback) }
            runCatching { link.binder.unlinkToDeath(link.death, 0) }
        } }
        withContext(Dispatchers.Main.immediate) {
            if (owner.bound) { runCatching { appContext.unbindService(owner) }; owner.bound = false }
        }
        owner.ready.completeExceptionally(IllegalStateException("runtime_unbound"))
    }

    override fun close() {
        val owner = synchronized(lock) {
            if (closed) return
            closed = true
            manifests.clear()
            consumers.clear()
            activeLogin?.let {
                it.cancelled = true
                finishTraceLocked(it, "rpc_cancelled", "apple_login_cancelled")
            }
            connection.also { connection = null }
        }
        revision.incrementAndGet()
        _challenge.value = null
        scope.launch {
            try { if (owner != null) dispose(owner) }
            finally { scope.cancel() }
        }
    }
}

/** No Apple library is loaded into the application process for the memory transport. */
internal object AppleSharedMemoryNative {
    private val library by lazy { System.loadLibrary("fantastic_apple_memory") }
    fun load() { library }
    external fun allocate(byteCount: Int): Int
    external fun map(fd: Int, byteCount: Int): ByteBuffer
    external fun unmap(buffer: ByteBuffer)
}

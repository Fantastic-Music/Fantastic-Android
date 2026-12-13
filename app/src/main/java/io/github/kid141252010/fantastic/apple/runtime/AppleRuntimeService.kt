package io.github.kid141252010.fantastic.apple.runtime

import android.app.Service
import android.os.Build
import android.os.SharedMemory
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteCallbackList
import android.os.RemoteException
import io.github.kid141252010.fantastic.BuildConfig
import io.github.kid141252010.fantastic.apple.hiro.HiroError
import io.github.kid141252010.fantastic.apple.hiro.HiroPrompt
import io.github.kid141252010.fantastic.apple.hiro.HiroAnswer
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One service-owned protocol writer. Challenge answers/cancel never queue behind login. */
class AppleRuntimeService : Service() {
    private companion object { val protocolActor = Executors.newSingleThreadExecutor() }
    private val actor = protocolActor
    private val notifications = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val generation = AtomicLong(1)
    private val epoch = AtomicLong(System.nanoTime())
    private val authenticating = AtomicLong(0)
    private val cancelledGeneration = AtomicLong(0)
    private val destroyed = AtomicBoolean(false)
    private val challengeSequence = AtomicLong(0)
    private var ready = false
    private var state = AppleRuntimeSnapshot.starting
    private val recovery by lazy { AppleSessionRecovery(AppleAccountSessionStore(this)) }
    private val runtime by lazy { HiroAppleRuntime(this) }
    private var challenge: AppleRuntimeChallenge? = null
    private var answer: CompletableFuture<HiroAnswer>? = null
    private var activeLoginRequest: String? = null
    private var loggingOut = false
    private val cancelledLoginRequests = mutableSetOf<String>()
    private val leases = mutableMapOf<String, String>()
    private val callbacks = object : RemoteCallbackList<IAppleRuntimeCallback>() {
        override fun onCallbackDied(callback: IAppleRuntimeCallback?) {
            synchronized(lock) { if (registeredCallbackCount == 0 && authenticating.get() != 0L) invalidate(8) }
        }
    }
    private val binder = object : IAppleRuntimeService.Stub() {
        override fun registerCallback(callback: IAppleRuntimeCallback?) {
            checkCaller(); requireNotNull(callback)
            synchronized(lock) { callbacks.register(callback) }
            notifications.execute { send(callback, current()); synchronized(lock) { challenge }?.let { sendChallenge(callback, it) } }
        }
        override fun unregisterCallback(callback: IAppleRuntimeCallback?) { checkCaller(); if (callback != null) callbacks.unregister(callback) }
        override fun probe() {
            checkCaller()
            actor.execute {
                if (ready && current().login == AppleLoginState.SignedIn) { sendState(); return@execute }
                val g = synchronized(lock) {
                    if (authenticating.get() != 0L || loggingOut || destroyed.get()) return@execute
                    generation.incrementAndGet().also { publishSignedOut(it, "apple_runtime_starting") }
                }
                if (authenticating.get() != 0L || loggingOut || destroyed.get()) return@execute
                ready = true
                try {
                    AppleSharedMemoryNative.load()
                    runtime.operation({ checkGeneration(g) }) {
                        val restored = recovery.restore { runtime.restore(it) }
                        checkGeneration(g)
                        if (restored) {
                            val stored = runtime.ensureTokens().validated(System.currentTimeMillis())
                            synchronized(lock) {
                                checkGeneration(g)
                                recovery.saveIfRevision(stored, recovery.revision(), true)
                                publishSignedIn(stored, g)
                            }
                        } else {
                            val reason = recovery.diagnostics.reason
                            runtime.close()
                            publishSignedOut(g, when {
                                reason == 9 -> "apple_session_migration_required"
                                recovery.diagnostics.validation == 4 -> "apple_session_validation_deferred"
                                reason in setOf(4, 8, 401, 403) -> "apple_auth_account_missing"
                                else -> "apple_runtime_ready"
                            })
                        }
                    }
                } catch (_: LinkageError) {
                    synchronized(lock) { if (generation.get() == g) {
                        ready = false
                        publish(AppleRuntimeSnapshot.starting.copy(availability = AppleRuntimeAvailability.Unsupported,
                            runtimeEpoch = epoch.get(), loginGeneration = g, diagnostic = "apple_memory_transport_unavailable"))
                    } }
                } catch (failure: Exception) {
                    synchronized(lock) { if (generation.get() == g) {
                        if (failure is HiroError && failure.diagnostic == "apple_store_session_rejected") recovery.clear(failure.httpStatus)
                        runtime.close(); fail(if (failure is HiroError && failure.diagnostic == "apple_amp_token_failed")
                            "apple_amp_token_failed" else "apple_session_validation_deferred")
                    } }
                }
            }
        }
        override fun login(username: String?, password: String?, requestId: String?): String {
            checkCaller(); require(!username.isNullOrBlank() && !password.isNullOrEmpty() && !requestId.isNullOrBlank())
            val captured = synchronized(lock) {
                check(!cancelledLoginRequests.remove(requestId)) { "apple_login_cancelled" }
                check(authenticating.get() == 0L && !loggingOut) { "apple_login_in_progress" }
                val revision = recovery.clear(7)
                val next = generation.incrementAndGet()
                runtime.cancel()
                activeLoginRequest = requestId; authenticating.set(next); challenge = null; leases.clear()
                publish(AppleRuntimeSnapshot.starting.copy(availability = AppleRuntimeAvailability.Ready,
                    login = AppleLoginState.Authenticating, runtimeEpoch = epoch.get(), loginGeneration = next, diagnostic = null))
                next to revision
            }
            val g = captured.first
            return try {
                blocking {
                    ready = true
                    runtime.operation({ checkGeneration(g) }) {
                        val stored = runtime.login(username, password, { requestVerification(g, it) }, { stage, value -> loginStage(stage, value, g) })
                        // Preserve the verifiable store session even when AMP is temporarily unavailable.
                        synchronized(lock) { checkGeneration(g); recovery.saveIfRevision(stored, captured.second, false) }
                        val complete = runtime.acquireTokens { stage, value -> loginStage(stage, value, g) }
                        synchronized(lock) {
                            checkGeneration(g); recovery.saveIfRevision(complete, captured.second, true); publishSignedIn(complete, g)
                        }
                        current().publicJson()
                    }
                }
            } catch (failure: Exception) {
                val diagnostic = if (cancelledGeneration.get() == g) "apple_login_cancelled" else loginFailure(failure)
                synchronized(lock) { if (generation.get() == g) {
                    if (failure is HiroError && failure.diagnostic == "apple_store_session_rejected") recovery.clear(failure.httpStatus)
                    fail(diagnostic)
                } }
                throw IllegalStateException(diagnostic)
            } finally {
                synchronized(lock) {
                    authenticating.compareAndSet(g, 0)
                    closeChallenge(g)
                    if (activeLoginRequest == requestId) activeLoginRequest = null
                    cancelledLoginRequests.remove(requestId)
                }
            }
        }
        override fun answerChallenge(id: Long, selectedButton: Int, values: Array<out String>?, dismissed: Boolean,
            expectedEpoch: Long, expectedGeneration: Long): Boolean {
            checkCaller(); requireNotNull(values)
            return synchronized(lock) {
                val pending = challenge ?: return false
                val future = answer ?: return false
                if (pending.id != id || pending.runtimeEpoch != expectedEpoch || pending.loginGeneration != expectedGeneration ||
                    epoch.get() != expectedEpoch || generation.get() != expectedGeneration ||
                    !pending.accepts(selectedButton, values.asList(), dismissed)) return false
                if (dismissed) { invalidate(8); return true }
                val completed = future.complete(HiroAnswer(selectedButton, values.singleOrNull().orEmpty()))
                if (completed) { closeChallenge(expectedGeneration); publish(state.copy(login = AppleLoginState.Authenticating)) }
                completed
            }
        }
        override fun invalidateSession(expectedEpoch: Long, expectedGeneration: Long) {
            checkCaller(); synchronized(lock) { if (epoch.get() == expectedEpoch && generation.get() == expectedGeneration) invalidate(8) }
        }
        override fun cancelLoginRequest(requestId: String?) {
            checkCaller(); require(!requestId.isNullOrBlank())
            synchronized(lock) { if (activeLoginRequest == requestId) invalidate(8) else cancelledLoginRequests.add(requestId) }
        }
        override fun logout() {
            checkCaller()
            val g = synchronized(lock) {
                check(!loggingOut) { "apple_login_in_progress" }; loggingOut = true
                val next = invalidate(6); epoch.incrementAndGet(); next
            }
            try { blocking { runtime.close(); publishSignedOut(g, "apple_runtime_ready") } }
            finally { synchronized(lock) { loggingOut = false } }
        }
        override fun getRuntimeState(): Int { checkCaller(); return current().availability.wire }
        override fun sessionDiagnostics(): IntArray { checkCaller(); return recovery.diagnostics.wire() }
        override fun openLease(consumer: String?): String {
            checkCaller(); require(!consumer.isNullOrBlank())
            return UUID.randomUUID().toString().also { synchronized(lock) { leases[it] = consumer } }
        }
        override fun closeLease(leaseId: String?) { checkCaller(); synchronized(lock) { leases.remove(leaseId) } }
        override fun accountTransport(expectedEpoch: Long, expectedGeneration: Long, accountKey: String?): String {
            checkCaller()
            return blocking { withSession(expectedEpoch, expectedGeneration, accountKey) {
                val transport = runtime.transport()
                synchronized(lock) { requireSession(expectedEpoch, expectedGeneration, accountKey)
                    recovery.saveIfRevision(runtime.persisted().validated(System.currentTimeMillis()), recovery.revision(), true) }
                transport.toString()
            } }
        }
        override fun manifest(adamId: String?, download: Boolean, expectedEpoch: Long, expectedGeneration: Long, accountKey: String?): String {
            checkCaller(); val adam = requireAdamId(adamId)
            return blocking { withSession(expectedEpoch, expectedGeneration, accountKey) {
                runtime.manifest(adam, download, binding(expectedEpoch, expectedGeneration, accountKey))
            } }
        }
        override fun allocateSharedMemory(byteCount: Int): ParcelFileDescriptor {
            checkCaller(); require(byteCount in 1..64 * 1024 * 1024)
            check(current().availability == AppleRuntimeAvailability.Ready)
            AppleSharedMemoryNative.load()
            return ParcelFileDescriptor.adoptFd(AppleSharedMemoryNative.allocate(byteCount))
        }
        override fun decrypt(memory: ParcelFileDescriptor?, byteCount: Int, offsets: IntArray?, sizes: IntArray?,
            adamIds: Array<out String>?, keyUris: Array<out String>?, sampleMetadata: ByteArray?, authorizationAdamId: String?, download: Boolean,
            expectedEpoch: Long, expectedGeneration: Long, accountKey: String?) {
            checkCaller(); requireNotNull(memory)
            memory.use {
                require(byteCount in 1..64 * 1024 * 1024 && offsets != null && sizes != null && adamIds != null && keyUris != null && sampleMetadata != null)
                require(offsets.isNotEmpty() && offsets.size == sizes.size && offsets.size == adamIds.size && offsets.size == keyUris.size)
                var previousEnd = 0L
                for (i in offsets.indices) {
                    val end = offsets[i].toLong() + sizes[i]
                    require(offsets[i] >= previousEnd && sizes[i] > 0 && end <= byteCount && adamIds[i].matches(Regex("[0-9]+")) && keyUris[i].isNotBlank())
                    previousEnd = end
                }
                val ownerAdam = requireAdamId(authorizationAdamId)
                blocking { withSession(expectedEpoch, expectedGeneration, accountKey) {
                    // Reopen the supplied anonymous FD for a read/write FileChannel; no plaintext file is created.
                    RandomAccessFile("/proc/self/fd/${memory.fd}", "rw").use { file ->
                        require(file.length() == byteCount.toLong())
                        val mapped = file.channel.map(FileChannel.MapMode.READ_WRITE, 0L, byteCount.toLong())
                        try {
                            runtime.decrypt(mapped, byteCount, offsets, sizes, adamIds, keyUris, sampleMetadata,
                                ownerAdam, download, binding(expectedEpoch, expectedGeneration, accountKey))
                        } finally {
                            // Run Android's registered cleaner, not a second raw munmap.
                            if (Build.VERSION.SDK_INT >= 27) SharedMemory.unmap(mapped)
                        }
                    }
                } }
            }
        }
    }
    override fun onBind(intent: Intent): IBinder = binder
    override fun onDestroy() {
        synchronized(lock) {
            destroyed.set(true)
            generation.incrementAndGet()
            answer?.completeExceptionally(HiroError("apple_login_cancelled"))
            answer = null; challenge = null; leases.clear()
            runtime.cancel()
        }
        actor.execute { runtime.close(); notifications.execute { callbacks.kill() }; notifications.shutdown() }
        super.onDestroy()
    }
    private fun sendState() { val snapshot = current(); notifications.execute { broadcast { send(it, snapshot) } } }
    private fun requestVerification(g: Long, form: HiroPrompt): HiroAnswer {
        val kind = when (form) {
            HiroPrompt.Device -> AppleChallengeKind.Verification
            is HiroPrompt.Fallback -> AppleChallengeKind.DeviceOnly
            is HiroPrompt.Phones -> AppleChallengeKind.TrustedPhones
            is HiroPrompt.Sms -> AppleChallengeKind.SmsCode
        }
        val message = when (form) {
            HiroPrompt.Fallback.Back -> ""
            HiroPrompt.Fallback.Failed -> "failed"
            HiroPrompt.Fallback.InitDenied -> "sms_init_denied"
            is HiroPrompt.Phones -> if (form.sentToFirst) "sent" else ""
            is HiroPrompt.Sms -> form.label
            HiroPrompt.Device -> ""
        }
        val count = if (form is HiroPrompt.Phones) 0 else 1
        val buttons = if (form is HiroPrompt.Phones) (form.labels + "").toTypedArray() else arrayOf("", "")
        val pending = synchronized(lock) {
            checkGeneration(g)
            val future = CompletableFuture<HiroAnswer>()
            answer = future
            val prompt = AppleRuntimeChallenge.fromWire(
                challengeSequence.incrementAndGet(), kind.wire, "", message,
                Array(count) { "" }, IntArray(count) { 2 }, BooleanArray(count) { true }, Array(count) { "" },
                buttons, Array(buttons.size) { "native" }, epoch.get(), g,
            )
            challenge = prompt
            publish(state.copy(login = AppleLoginState.Challenge))
            notifications.execute {
                if (generation.get() == g && !destroyed.get()) {
                    broadcast { sendChallenge(it, prompt) }
                    if (callbacks.registeredCallbackCount == 0) synchronized(lock) { if (generation.get() == g) invalidate(8) }
                }
            }
            future
        }
        if (count == 1) loginStage("hiro_verification", 1, g)
        return try {
            pending.get().also {
                checkGeneration(g)
                if (it.code.isNotEmpty()) loginStage("hiro_verification", 2, g)
            }
        }
        catch (failure: ExecutionException) { throw failure.cause ?: failure }
        finally { synchronized(lock) { closeChallenge(g) } }
    }
    private fun closeChallenge(g: Long) {
        val old = challenge?.takeIf { it.loginGeneration == g } ?: return
        challenge = null; answer = null
        if (!notifications.isShutdown) notifications.execute { broadcast {
            try { it.onChallengeClosed(old.id, old.runtimeEpoch, old.loginGeneration) } catch (_: RemoteException) { callbacks.unregister(it) }
        } }
    }
    private fun invalidate(reason: Int): Long = synchronized(lock) {
        val old = authenticating.get()
        if (old != 0L) cancelledGeneration.set(old)
        recovery.clear(reason)
        answer?.completeExceptionally(HiroError("apple_login_cancelled"))
        closeChallenge(generation.get())
        runtime.cancel()
        val next = generation.incrementAndGet()
        leases.clear()
        publishSignedOut(next, if (reason in setOf(401, 403, 8)) "apple_auth_account_missing" else "apple_runtime_ready")
        actor.execute { if (generation.get() == next) runtime.close() }
        next
    }
    private fun loginStage(stage: String, value: Int, g: Long) {
        if (!isAppleLoginStage(stage, value) || (!BuildConfig.DEBUG && appleLoginProgress(stage, value) == null)) return
        val requestId = synchronized(lock) { if (generation.get() != g || authenticating.get() != g) return; activeLoginRequest } ?: return
        val e = epoch.get()
        notifications.execute { if (generation.get() == g && !destroyed.get()) broadcast {
            try { it.onLoginStage(stage, value, e, g, requestId) } catch (_: RemoteException) { callbacks.unregister(it) }
        } }
    }
    private fun publishSignedIn(stored: AppleHiroPersistedSession, g: Long) {
        checkGeneration(g)
        publish(AppleRuntimeSnapshot(AppleRuntimeAvailability.Ready, AppleLoginState.SignedIn,
            when (runtime.entitlement) { true -> AppleEntitlementState.Active; false -> AppleEntitlementState.Inactive; null -> AppleEntitlementState.Unknown },
            0, stored.accountKey, null, stored.storefront, epoch.get(), g, "apple_runtime_ready"))
    }
    private fun publishSignedOut(g: Long, diagnostic: String) {
        publish(AppleRuntimeSnapshot.starting.copy(availability = if (ready) AppleRuntimeAvailability.Ready else AppleRuntimeAvailability.Starting,
            runtimeEpoch = epoch.get(), loginGeneration = g, diagnostic = diagnostic))
    }
    private fun checkCaller() { check(Binder.getCallingUid() == Process.myUid()) { "runtime_uid_mismatch" }; check(!destroyed.get()) { "runtime_destroyed" } }
    private fun checkGeneration(g: Long) { check(!destroyed.get() && generation.get() == g) { "runtime_session_changed" } }
    private fun requireSession(e: Long, g: Long, key: String?) {
        checkGeneration(g)
        val snapshot = current()
        check(ready && snapshot.login == AppleLoginState.SignedIn && snapshot.runtimeEpoch == e &&
            !key.isNullOrBlank() && snapshot.accountKey == key && recovery.current()?.accountKey == key) { "runtime_session_changed" }
    }
    private fun binding(e: Long, g: Long, key: String?): HiroRuntimeBinding {
        requireSession(e, g, key); return HiroRuntimeBinding(e, g, recovery.revision(), requireNotNull(key))
    }
    private fun <T> withSession(e: Long, g: Long, key: String?, action: () -> T): T = runtime.operation({ requireSession(e, g, key) }) {
        try { action() } catch (failure: HiroError) {
            if (failure.diagnostic == "apple_store_session_rejected" && failure.httpStatus in setOf(401, 403)) synchronized(lock) {
                if (generation.get() == g && state.accountKey == key) invalidate(failure.httpStatus)
            }
            throw IllegalStateException(runtimeDiagnostic(failure))
        }
    }
    private fun requireAdamId(value: String?): Long = value?.takeIf { it.matches(Regex("[0-9]+")) }?.toLongOrNull()?.takeIf { it > 0 }
        ?: throw IllegalArgumentException("apple_track_id_invalid")
    private fun runtimeDiagnostic(failure: HiroError): String = when {
        isAppleLoginDiagnostic(failure.diagnostic) -> failure.diagnostic
        failure.diagnostic.startsWith("apple_fps_") -> "apple_fps_failed"
        failure.diagnostic == "apple_cbc_error" -> "apple_cbc_error"
        failure.diagnostic == "apple_download_authorization_rejected" -> failure.diagnostic
        else -> "apple_store_login_failed"
    }
    private fun loginFailure(failure: Throwable): String {
        if (failure is HiroError) return runtimeDiagnostic(failure)
        return when (failure.message) { "runtime_session_changed" -> "apple_login_superseded"; "runtime_destroyed" -> "apple_login_service_unavailable"
            else -> failure.message?.takeIf(::isAppleLoginDiagnostic) ?: "apple_login_failed" }
    }
    private fun <T> blocking(job: () -> T): T {
        val future = actor.submit(Callable { job() })
        var interrupted = false
        try { while (true) {
            try { return future.get() } catch (_: InterruptedException) { interrupted = true }
            catch (failure: ExecutionException) { throw failure.cause ?: failure }
        } } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
    private fun current(): AppleRuntimeSnapshot = synchronized(lock) { state }
    private fun fail(code: String) { publish(AppleRuntimeSnapshot.starting.copy(availability = if (ready) AppleRuntimeAvailability.Ready else AppleRuntimeAvailability.Failed,
        login = AppleLoginState.Failed, runtimeEpoch = epoch.get(), loginGeneration = generation.get(), diagnostic = code)) }
    private fun publish(next: AppleRuntimeSnapshot) {
        synchronized(lock) { if (next.loginGeneration != generation.get() || destroyed.get()) return; state = next }
        if (!notifications.isShutdown) notifications.execute { broadcast { send(it, next) } }
    }
    private fun broadcast(action: (IAppleRuntimeCallback) -> Unit) {
        val count = callbacks.beginBroadcast()
        try { repeat(count) { action(callbacks.getBroadcastItem(it)) } } finally { callbacks.finishBroadcast() }
    }
    private fun send(callback: IAppleRuntimeCallback, value: AppleRuntimeSnapshot) {
        try { callback.onRuntimeState(value.availability.wire, value.login.wire, value.entitlement.wire, value.mediaCapabilityMask,
            value.accountKey, value.displayName, value.storefront, value.runtimeEpoch, value.loginGeneration, value.diagnostic) }
        catch (_: RemoteException) { callbacks.unregister(callback) }
    }
    private fun sendChallenge(callback: IAppleRuntimeCallback, value: AppleRuntimeChallenge) {
        if (value.loginGeneration != generation.get()) return
        try { callback.onChallenge(value.id, value.kind.wire, value.title, value.message, value.fields.map { it.label }.toTypedArray(),
            value.fields.map { it.keyboardType }.toIntArray(), BooleanArray(value.fields.size) { value.fields[it].secure },
            value.fields.map { it.initialValue }.toTypedArray(), value.buttons.map { it.title }.toTypedArray(),
            value.buttons.map { it.action }.toTypedArray(), value.runtimeEpoch, value.loginGeneration) }
        catch (_: RemoteException) { callbacks.unregister(callback) }
    }
}

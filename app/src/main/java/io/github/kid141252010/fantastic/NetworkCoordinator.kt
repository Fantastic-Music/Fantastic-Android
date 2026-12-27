package io.github.kid141252010.fantastic

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import coil3.network.NetworkClient
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.okhttp.asNetworkClient
import io.github.kid141252010.fantastic.data.PlaybackDebugDiagnostics
import java.io.IOException
import java.util.WeakHashMap
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Default route only. A VPN can keep its network handle while changing DNS or uplink. */
internal object NetworkCoordinator {
    private data class Route(val epoch: Long, val available: Boolean, val changedAt: Long)
    private val route = MutableStateFlow(Route(0, true, 0L))
    private val pools = WeakHashMap<ConnectionPool, ConnectionPool>()
    private val clients = WeakHashMap<OkHttpClient, OkHttpClient>()
    @Volatile private var vpnUntil = 0L
    private var lastVpnChange = 0L
    private var offlineAt = 0L
    val epoch get() = route.value.epoch
    val isAvailable get() = route.value.available
    val available = route.map { it.available }.distinctUntilChanged()
    val frequentVpn get() = SystemClock.elapsedRealtime() < vpnUntil
    val unstable get() = route.value.let { it.epoch != 0L && SystemClock.elapsedRealtime() - it.changedAt < 30_000L }

    fun start(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val initial = manager.activeNetwork
        route.value = Route(0, initial != null, 0L)
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var active = initial
            private var links: LinkProperties? = null
            private var transports: Int? = null
            private var vpn: Boolean? = null

            override fun onAvailable(network: Network) {
                if (network == active) return
                active = network
                links = null
                transports = null
                change(true)
            }

            override fun onLost(network: Network) {
                if (active != network) return
                active = null
                change(false)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (active != network) return
                val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val mask = (if (isVpn) 1 else 0) or
                    (if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) 2 else 0) or
                    (if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) 4 else 0)
                if (vpn != null && vpn != isVpn) {
                    val now = SystemClock.elapsedRealtime()
                    if (lastVpnChange != 0L && now - lastVpnChange <= 30_000L) vpnUntil = now + 60_000L
                    lastVpnChange = now
                }
                vpn = isVpn
                if (transports != null && transports != mask) change(true)
                transports = mask
            }

            override fun onLinkPropertiesChanged(network: Network, value: LinkProperties) {
                if (active != network) return
                val old = links
                links = value
                if (old != null && (old.dnsServers != value.dnsServers || old.routes != value.routes ||
                    old.httpProxy != value.httpProxy || old.interfaceName != value.interfaceName ||
                    old.linkAddresses != value.linkAddresses || old.privateDnsServerName != value.privateDnsServerName ||
                    old.isPrivateDnsActive != value.isPrivateDnsActive)) change(true)
            }
        })
    }

    private fun change(online: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!online) offlineAt = now
        synchronized(clients) {
            clients.clear()
            pools.clear()
            route.value = Route(epoch + 1, online, now)
        }
        if (online && offlineAt != 0L) {
            PlaybackDebugDiagnostics.timing("route-available", now - offlineAt)
            offlineAt = 0L
        }
    }

    // Clients derived from the same pool still share it; separate playback/bulk pools stay separate.
    fun client(base: OkHttpClient): OkHttpClient = synchronized(clients) {
        if (epoch == 0L) base else clients.getOrPut(base) {
            val pool = pools.getOrPut(base.connectionPool) { ConnectionPool() }
            base.newBuilder().connectionPool(pool).build()
        }
    }

    suspend fun awaitRoute(urgent: Boolean): Long {
        while (true) {
            currentCoroutineContext().ensureActive()
            val current = route.value.takeIf { it.available } ?: route.first { it.available }
            val remaining = current.changedAt + 300L - SystemClock.elapsedRealtime()
            if (urgent || remaining <= 0 || current.epoch == 0L) return current.epoch
            delay(remaining)
        }
    }

    suspend fun awaitChange(from: Long) { route.first { it.epoch != from } }

    // Opt in at read-only endpoints, never infer safety from the HTTP verb alone.
    suspend fun <T> recoverRead(urgent: Boolean = false, block: suspend (Long) -> T): T {
        var retry = 0
        val started = SystemClock.elapsedRealtime()
        while (true) {
            // A playback reader may be satisfied entirely from local spans. Only the actual
            // transport waits for a default route on its first attempt.
            val generation = if (urgent && retry == 0) epoch else {
                withTimeoutOrNull(30_000L) { awaitRoute(urgent = false) }
                    ?: throw java.net.SocketTimeoutException("Network unavailable")
            }
            try {
                val result = block(generation)
                if (retry > 0) PlaybackDebugDiagnostics.timing("route-restored", SystemClock.elapsedRealtime() - started)
                return result
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (generation == epoch || ++retry > 2) throw error
            }
        }
    }

    suspend fun <T> watch(call: Call, generation: Long, block: suspend () -> T): T = coroutineScope {
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitChange(generation)
            call.cancel()
        }
        try { block() } finally { watcher.cancel() }
    }

    fun artworkClient(): NetworkClient = object : NetworkClient {
        private val base = OkHttpClient()
        override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
            if (request.method != "GET") return client(base).asNetworkClient().executeRequest(request, block)
            return recoverRead { generation ->
                coroutineScope {
                    var watcher: kotlinx.coroutines.Job? = null
                    val factory = Call.Factory { input ->
                        val call = client(base).newCall(input)
                        watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                            awaitChange(generation)
                            call.cancel()
                        }
                        call
                    }
                    try { factory.asNetworkClient().executeRequest(request, block) }
                    finally { watcher?.cancel() }
                }
            }
        }
    }
}

internal suspend fun <T> OkHttpClient.readOnRoute(request: Request, consume: (Response) -> T): T =
    NetworkCoordinator.recoverRead { generation ->
        val call = NetworkCoordinator.client(this).newCall(request)
        NetworkCoordinator.watch(call, generation) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val result = response.use(consume)
                            if (continuation.isActive) continuation.resume(result)
                        } catch (e: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(e)
                        }
                    }
                })
            }
        }
    }

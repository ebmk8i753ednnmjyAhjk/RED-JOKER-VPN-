package com.redjoker.vpn

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

enum class ConnectionState {
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    FAILED
}

data class ConnectionSnapshot(
    val state: ConnectionState,
    val message: String,
    val receivedBytes: Long = 0,
    val sentBytes: Long = 0,
    val pingMillis: Long? = null,
    val publicIp: String? = null
)

class VpnController(
    context: Context,
    private val onUpdate: (ConnectionSnapshot) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "red-joker-vpn").apply { isDaemon = true }
    }
    private val generation = AtomicInteger()
    private val tunnel = object : Tunnel {
        override fun getName(): String = "redjoker"
        override fun onStateChange(newState: Tunnel.State) = Unit
    }

    private var backend: GoBackend? = null
    @Volatile private var connected = false
    @Volatile private var latestPublicIp: String? = null
    @Volatile private var latestState: ConnectionState = ConnectionState.DISCONNECTED
    private val refreshRequested = AtomicInteger()

    fun connect(config: Config, serverName: String, timeoutSeconds: Int) {
        val request = generation.incrementAndGet()
        latestPublicIp = null
        latestState = ConnectionState.CONNECTING
        publish(ConnectionSnapshot(ConnectionState.CONNECTING, "Starting WireGuard tunnel"))
        executor.execute {
            var backendForCleanup: GoBackend? = null
            try {
                val activeBackend = backend ?: GoBackend(appContext).also { backend = it }
                backendForCleanup = activeBackend
                val connectedAt = System.currentTimeMillis()
                activeBackend.setState(tunnel, Tunnel.State.UP, config)
                Thread { requestPublicIp(request) }.apply {
                    name = "red-joker-public-ip"
                    isDaemon = true
                    start()
                }

                val deadline = System.currentTimeMillis() + timeoutSeconds.coerceIn(5, 120) * 1_000L
                var handshakeSeen = false
                var lastPing = 0L
                var pingCheckedAt = 0L
                while (System.currentTimeMillis() < deadline && generation.get() == request) {
                    if (activeBackend.getState(tunnel) != Tunnel.State.UP) {
                        throw IllegalStateException("WireGuard tunnel stopped before a peer handshake")
                    }

                    val stats = activeBackend.getStatistics(tunnel)
                    val recentHandshake = stats.peers().any { peer ->
                        val timestamp = stats.peer(peer)?.latestHandshakeEpochMillis() ?: 0L
                        timestamp >= connectedAt - CLOCK_SKEW_TOLERANCE_MS
                    }
                    if (recentHandshake) {
                        handshakeSeen = true
                        connected = true
                        latestState = ConnectionState.CONNECTED
                        lastPing = probeEndpoint(config)
                        pingCheckedAt = System.currentTimeMillis()
                        publishSnapshot(activeBackend, ConnectionState.CONNECTED, serverName, lastPing)
                        break
                    }
                    Thread.sleep(POLL_INTERVAL_MS)
                }

                if (generation.get() != request) {
                    activeBackend.setState(tunnel, Tunnel.State.DOWN, null)
                    connected = false
                    latestState = ConnectionState.FAILED
                    return@execute
                }
                if (!handshakeSeen) {
                    activeBackend.setState(tunnel, Tunnel.State.DOWN, null)
                    connected = false
                    throw IllegalStateException("No WireGuard handshake received before timeout")
                }

                while (generation.get() == request && activeBackend.getState(tunnel) == Tunnel.State.UP) {
                    val refreshWasRequested = refreshRequested.getAndSet(0) > 0
                    if (refreshWasRequested || System.currentTimeMillis() - pingCheckedAt >= PING_REFRESH_MS) {
                        lastPing = probeEndpoint(config)
                        pingCheckedAt = System.currentTimeMillis()
                        requestPublicIp(request)
                    }
                    publishSnapshot(activeBackend, ConnectionState.CONNECTED, serverName, lastPing)
                    Thread.sleep(POLL_INTERVAL_MS)
                }

                if (connected && generation.get() == request) {
                    connected = false
                    latestState = ConnectionState.FAILED
                    publish(ConnectionSnapshot(ConnectionState.FAILED, "WireGuard tunnel disconnected"))
                }
            } catch (exception: Exception) {
                connected = false
                val message = exception.message
                    ?.takeIf { it.isNotBlank() }
                    ?: "Could not start the WireGuard tunnel"
                if (generation.get() == request) {
                    try {
                        backendForCleanup?.setState(tunnel, Tunnel.State.DOWN, null)
                    } catch (stopException: Exception) {
                        publish(ConnectionSnapshot(
                            ConnectionState.FAILED,
                            "$message (also failed to stop tunnel: ${stopException.message ?: "unknown error"})"
                        ))
                        return@execute
                    }
                    publish(ConnectionSnapshot(ConnectionState.FAILED, message))
                }
            }

        }
    }

    fun refresh() {
        if (!connected || latestState != ConnectionState.CONNECTED) return
        refreshRequested.incrementAndGet()
    }

    fun disconnect() {
        generation.incrementAndGet()
        latestState = ConnectionState.DISCONNECTED
        executor.execute {
            try {
                backend?.setState(tunnel, Tunnel.State.DOWN, null)
                connected = false
                publish(ConnectionSnapshot(ConnectionState.DISCONNECTED, "Tunnel disconnected"))
            } catch (exception: Exception) {
                connected = false
                publish(
                    ConnectionSnapshot(
                        ConnectionState.FAILED,
                        exception.message ?: "Could not stop the VPN tunnel"
                    )
                )
            }
        }
    }

    private fun publishSnapshot(
        activeBackend: GoBackend,
        state: ConnectionState,
        serverName: String,
        ping: Long
    ) {
        latestState = state
        val stats = activeBackend.getStatistics(tunnel)
        publish(
            ConnectionSnapshot(
                state = state,
                message = "Connected to $serverName",
                receivedBytes = stats.totalRx(),
                sentBytes = stats.totalTx(),
                pingMillis = ping.takeIf { it >= 0 },
                publicIp = latestPublicIp
            )
        )
    }

    private fun requestPublicIp(request: Int) {
        var connection: HttpsURLConnection? = null
        try {
            connection = URL(PUBLIC_IP_URL).openConnection() as HttpsURLConnection
            connection.connectTimeout = PUBLIC_IP_TIMEOUT_MS
            connection.readTimeout = PUBLIC_IP_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "text/plain")
            connection.inputStream.bufferedReader().use { reader ->
                val address = reader.readText().trim()
                require(address.matches(Regex("[0-9a-fA-F:.]{3,45}"))) {
                    "Public IP lookup returned an invalid address"
                }
                if (generation.get() == request) latestPublicIp = address
            }
        } catch (_: Exception) {
            // Public-IP display is optional; the WireGuard handshake remains authoritative.
        } finally {
            connection?.disconnect()
        }
    }

    private fun probeEndpoint(config: Config): Long {
        val endpoint = config.peers.firstOrNull()?.endpoint?.orElse(null) ?: return -1
        return try {
            val address = endpoint.resolved.orElse(null)
                ?.host
                ?.let(InetAddress::getByName)
                ?: InetAddress.getByName(endpoint.host)
            val startedAt = System.nanoTime()
            if (!address.isReachable(PING_TIMEOUT_MS)) return -1
            val elapsed = (System.nanoTime() - startedAt) / 1_000_000L
            if (elapsed < PING_TIMEOUT_MS) elapsed else -1
        } catch (_: Exception) {
            -1
        }
    }

    private fun publish(snapshot: ConnectionSnapshot) {
        mainHandler.post { onUpdate(snapshot) }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 1_000L
        private const val CLOCK_SKEW_TOLERANCE_MS = 2_000L
        private const val PING_TIMEOUT_MS = 1_500
        private const val PING_REFRESH_MS = 10_000L
        private const val PUBLIC_IP_TIMEOUT_MS = 4_000
        private const val PUBLIC_IP_URL = "https://api.ipify.org"
    }
}

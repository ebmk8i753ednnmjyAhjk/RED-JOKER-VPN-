package com.redjoker.vpn

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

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
    val sentBytes: Long = 0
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

    fun connect(config: Config) {
        val request = generation.incrementAndGet()
        publish(ConnectionSnapshot(ConnectionState.CONNECTING, "Starting secure tunnel"))
        executor.execute {
            try {
                val activeBackend = backend ?: GoBackend(appContext).also { backend = it }
                val connectedAt = System.currentTimeMillis()
                activeBackend.setState(tunnel, Tunnel.State.UP, config)
                sendHandshakeTrigger(config)

                val deadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
                var handshakeSeen = false
                while (System.currentTimeMillis() < deadline && generation.get() == request) {
                    if (activeBackend.getState(tunnel) != Tunnel.State.UP) {
                        throw IllegalStateException("The VPN service stopped before connecting")
                    }

                    val stats = activeBackend.getStatistics(tunnel)
                    val recentHandshake = stats.peers().any { peer ->
                        val timestamp = stats.peer(peer)?.latestHandshakeEpochMillis() ?: 0L
                        timestamp >= connectedAt - CLOCK_SKEW_TOLERANCE_MS
                    }
                    if (recentHandshake) {
                        handshakeSeen = true
                        connected = true
                        publish(
                            ConnectionSnapshot(
                                ConnectionState.CONNECTED,
                                "WireGuard handshake verified",
                                stats.totalRx(),
                                stats.totalTx()
                            )
                        )
                        break
                    }
                    Thread.sleep(POLL_INTERVAL_MS)
                }

                if (generation.get() != request) {
                    activeBackend.setState(tunnel, Tunnel.State.DOWN, null)
                    connected = false
                    return@execute
                }
                if (!handshakeSeen) {
                    activeBackend.setState(tunnel, Tunnel.State.DOWN, null)
                    connected = false
                    throw IllegalStateException("No WireGuard handshake. Check the profile and peer.")
                }

                while (generation.get() == request && activeBackend.getState(tunnel) == Tunnel.State.UP) {
                    val stats = activeBackend.getStatistics(tunnel)
                    publish(
                        ConnectionSnapshot(
                            ConnectionState.CONNECTED,
                            "WireGuard handshake verified",
                            stats.totalRx(),
                            stats.totalTx()
                        )
                    )
                    Thread.sleep(POLL_INTERVAL_MS)
                }

                if (connected && generation.get() == request) {
                    connected = false
                    publish(ConnectionSnapshot(ConnectionState.FAILED, "VPN tunnel disconnected"))
                }
            } catch (exception: Exception) {
                connected = false
                val message = exception.message
                    ?.takeIf { it.isNotBlank() }
                    ?: "Could not start the VPN tunnel"
                publish(ConnectionSnapshot(ConnectionState.FAILED, message))
            }
        }
    }

    fun disconnect() {
        generation.incrementAndGet()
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

    private fun sendHandshakeTrigger(config: Config) {
        val address = config.peers
            .asSequence()
            .flatMap { it.allowedIps.asSequence() }
            .map { it.address }
            .firstOrNull()
            ?: return
        val addressBytes = address.address
        val target = if (addressBytes.all { it == 0.toByte() }) {
            InetAddress.getByName(if (addressBytes.size == 4) "1.1.1.1" else "2606:4700:4700::1111")
        } else {
            InetAddress.getByAddress(addressBytes)
        }
        DatagramSocket().use { socket ->
            socket.send(DatagramPacket(byteArrayOf(0), 1, target, HANDSHAKE_TRIGGER_PORT))
        }
    }

    private fun publish(snapshot: ConnectionSnapshot) {
        mainHandler.post { onUpdate(snapshot) }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 25_000L
        private const val POLL_INTERVAL_MS = 1_000L
        private const val CLOCK_SKEW_TOLERANCE_MS = 2_000L
        private const val HANDSHAKE_TRIGGER_PORT = 9
    }
}

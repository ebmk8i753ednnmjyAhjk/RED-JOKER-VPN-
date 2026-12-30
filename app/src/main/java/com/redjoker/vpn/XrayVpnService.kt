package com.redjoker.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class ConnectionState {
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    FAILED
}

data class ConnectionSnapshot(
    val state: ConnectionState,
    val message: String,
    val serverName: String = "",
    val receivedBytes: Long = 0,
    val sentBytes: Long = 0,
    val pingMillis: Long? = null,
    val connectedAtMillis: Long = 0
)

class XrayVpnService : VpnService() {
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "red-joker-xray").apply { isDaemon = true }
    }
    private val stopping = AtomicBoolean(false)
    @Volatile private var state = ConnectionState.DISCONNECTED
    @Volatile private var message = "Not connected"
    @Volatile private var serverName = ""
    @Volatile private var connectedAtMillis = 0L
    @Volatile private var starting = false
    @Volatile private var receivedBytes = 0L
    @Volatile private var sentBytes = 0L
    @Volatile private var pingMillis: Long? = null
    @Volatile private var activeController: CoreController? = null
    @Volatile private var tunDescriptor: ParcelFileDescriptor? = null
    @Volatile private var monitorThread: Thread? = null
    private var errorLogFile: File? = null
    private var errorLogOffset = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_QUERY -> {
                publish()
                if (!starting && (state == ConnectionState.DISCONNECTED || state == ConnectionState.FAILED)) {
                    stopSelf(startId)
                }
            }
            ACTION_START -> {
                val link = intent.getStringExtra(EXTRA_LINK)
                val displayName = intent.getStringExtra(EXTRA_SERVER_NAME)
                if (link.isNullOrBlank() || displayName.isNullOrBlank()) {
                    fail("Missing VLESS server details")
                    stopSelf(startId)
                } else {
                    startForeground(FOREGROUND_ID, notification("Starting Xray tunnel"))
                    stopping.set(false)
                    starting = true
                    state = ConnectionState.CONNECTING
                    message = "Starting Xray tunnel"
                    serverName = displayName
                    publish()
                    executor.execute { startTunnel(link, displayName) }
                }
            }
            ACTION_STOP -> {
                stopping.set(true)
                executor.execute { stopTunnel() }
            }
            ACTION_REFRESH -> {
                executor.execute { refreshConnection() }
            }
            ACTION_TEST -> {
                executor.execute { testTunnelLatency() }
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        stopping.set(true)
        executor.execute { stopTunnel("Android VPN permission was revoked") }
        super.onRevoke()
    }

    override fun onDestroy() {
        stopping.set(true)
        monitorThread?.interrupt()
        runCatching { activeController?.stopLoop() }
        runCatching { tunDescriptor?.close() }
        activeController = null
        tunDescriptor = null
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun startTunnel(rawLink: String, displayName: String) {
        stopCurrentTunnel()
        update(ConnectionState.CONNECTING, "Starting Xray tunnel", displayName)
        logStore().add("Starting Xray tunnel for $displayName")
        var controller: CoreController? = null
        try {
            val parsed = VlessLinkParser.parse(rawLink)
            val dnsServer = getSharedPreferences("app_settings", MODE_PRIVATE)
                .getString(KEY_DNS_SERVER, "")
                .orEmpty()
            val builder = Builder()
                .setSession("RED JOKER VPN")
                .setMtu(TUN_MTU)
                .addAddress(IPV4_ADDRESS, IPV4_PREFIX)
                .addAddress(IPV6_ADDRESS, IPV6_PREFIX)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDisallowedApplication(packageName)
            if (dnsServer.isNotBlank()) builder.addDnsServer(dnsServer)
            val descriptor = builder
                .establish()
                ?: throw IllegalStateException("Android could not establish the VPN TUN interface")
            tunDescriptor = descriptor

            val xrayDirectory = File(filesDir, "xray").apply {
                if (!exists() && !mkdirs()) {
                    throw IllegalStateException("Could not create the Xray runtime directory")
                }
            }
            errorLogFile = File(xrayDirectory, "error.log")
            errorLogFile?.delete()
            errorLogOffset = 0L
            val xrayConfig = XrayConfigBuilder.build(
                VlessProfile("", displayName, rawLink, parsed.host, parsed.port),
                dnsServer = dnsServer,
                errorLogPath = errorLogFile!!.absolutePath
            )

            Seq.setContext(applicationContext)
            Libv2ray.initCoreEnv(filesDir.absolutePath, "")
            controller = Libv2ray.newCoreController(XrayCallback())
            activeController = controller
            controller.startLoop(xrayConfig, descriptor.fd)

            val measuredPing = controller.measureDelay(CONNECTIVITY_CHECK_URL)
            if (measuredPing < 0) {
                throw IllegalStateException("Xray connectivity check returned an invalid latency")
            }
            if (stopping.get()) {
                stopCurrentTunnel()
                return
            }

            connectedAtMillis = System.currentTimeMillis()
            receivedBytes = 0
            sentBytes = 0
            pingMillis = measuredPing
            update(ConnectionState.CONNECTED, "Connected to ${parsed.name}", parsed.name)
            logStore().add("Xray core connected to ${parsed.name}; latency ${measuredPing} ms")
            startMonitor(controller, parsed.name)
        } catch (exception: Exception) {
            val detail = exception.message?.takeIf(String::isNotBlank) ?: exception.javaClass.simpleName
            readXrayErrors()
            logStore().add("Xray connection error: ${redactUuid(detail)}")
            stopCurrentTunnel()
            fail("Xray connection failed: ${redactUuid(detail)}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startMonitor(controller: CoreController, connectedServer: String) {
        monitorThread?.interrupt()
        monitorThread = Thread({
            var lastPingAt = System.currentTimeMillis()
            while (!stopping.get() && activeController === controller) {
                try {
                    Thread.sleep(STATS_INTERVAL_MS)
                    if (stopping.get() || activeController !== controller) break
                    if (!controller.getIsRunning()) {
                        throw IllegalStateException("Xray core stopped unexpectedly")
                    }
                    readXrayErrors()
                    updateTraffic(controller.queryAllOutboundTrafficStats())
                    if (System.currentTimeMillis() - lastPingAt >= PING_INTERVAL_MS) {
                        val latency = try {
                            controller.measureDelay(CONNECTIVITY_CHECK_URL)
                        } catch (exception: Exception) {
                            throw XrayProbeException(
                                "Xray connectivity probe failed: ${exception.message ?: exception.javaClass.simpleName}",
                                exception
                            )
                        }
                        if (latency < 0) {
                            throw XrayProbeException("Xray connectivity probe returned an invalid latency")
                        }
                        pingMillis = latency
                        lastPingAt = System.currentTimeMillis()
                    }
                    update(
                        ConnectionState.CONNECTED,
                        "Connected to $connectedServer",
                        connectedServer
                    )
                } catch (exception: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (exception: Exception) {
                    val detail = exception.message?.takeIf(String::isNotBlank)
                        ?: exception.javaClass.simpleName
                    logStore().add("Xray runtime error: ${redactUuid(detail)}")
                    if (exception is XrayProbeException || !controller.getIsRunning()) {
                        stopping.set(true)
                        executor.execute {
                            stopCurrentTunnel()
                            fail("Xray core stopped: ${redactUuid(detail)}")
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                        return@Thread
                    }
                }
            }
        }, "red-joker-xray-stats").apply {
            isDaemon = true
            start()
        }
    }

    private fun refreshConnection() {
        val controller = activeController ?: return
        if (state != ConnectionState.CONNECTED) return
        try {
            val latency = controller.measureDelay(CONNECTIVITY_CHECK_URL)
            if (latency >= 0) pingMillis = latency
            readXrayErrors()
            updateTraffic(controller.queryAllOutboundTrafficStats())
            update(ConnectionState.CONNECTED, "Connected to $serverName", serverName)
        } catch (exception: Exception) {
            val detail = exception.message?.takeIf(String::isNotBlank) ?: exception.javaClass.simpleName
            logStore().add("Xray refresh error: ${redactUuid(detail)}")
        }
    }

    private fun testTunnelLatency() {
        val controller = activeController ?: return
        if (state != ConnectionState.CONNECTED) return
        try {
            val latency = controller.measureDelay(CONNECTIVITY_CHECK_URL)
            if (latency < 0) {
                throw IllegalStateException("Xray latency check returned an invalid result")
            }
            pingMillis = latency
            logStore().add("Xray tunnel latency test completed: ${latency} ms")
            update(ConnectionState.CONNECTED, "Connected to $serverName", serverName)
        } catch (exception: Exception) {
            val detail = exception.message?.takeIf(String::isNotBlank) ?: exception.javaClass.simpleName
            logStore().add("Xray tunnel test failed: ${redactUuid(detail)}")
        }
    }

    private fun updateTraffic(stats: String) {
        stats.split(';').forEach { item ->
            val fields = item.split(',', limit = 3)
            if (fields.size != 3 || fields[0] != "proxy") return@forEach
            val bytes = fields[2].toLongOrNull()?.coerceAtLeast(0) ?: return@forEach
            when (fields[1]) {
                "downlink" -> receivedBytes += bytes
                "uplink" -> sentBytes += bytes
            }
        }
    }

    private fun readXrayErrors() {
        val file = errorLogFile ?: return
        if (!file.isFile) return
        RandomAccessFile(file, "r").use { log ->
            if (errorLogOffset > log.length()) errorLogOffset = 0
            log.seek(errorLogOffset)
            while (true) {
                val line = log.readLine() ?: break
                if (line.isNotBlank()) logStore().add("Xray: ${redactUuid(line)}")
            }
            errorLogOffset = log.filePointer
        }
    }

    private fun stopTunnel(reason: String = "Xray tunnel disconnected") {
        stopCurrentTunnel()
        logStore().add(reason)
        update(ConnectionState.DISCONNECTED, reason, "")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopCurrentTunnel() {
        monitorThread?.interrupt()
        monitorThread = null
        activeController?.let { current ->
            runCatching { current.stopLoop() }
                .onFailure { exception ->
                    logStore().add("Xray stop error: ${redactUuid(exception.message ?: "unknown error")}")
                }
        }
        activeController = null
        runCatching { tunDescriptor?.close() }
            .onFailure { exception ->
                logStore().add("VPN TUN close error: ${exception.message ?: "unknown error"}")
            }
        tunDescriptor = null
        connectedAtMillis = 0
        receivedBytes = 0
        sentBytes = 0
        pingMillis = null
    }

    private fun update(newState: ConnectionState, newMessage: String, newServerName: String) {
        state = newState
        message = newMessage
        serverName = newServerName
        if (newState != ConnectionState.CONNECTING) starting = false
        if (newState != ConnectionState.CONNECTED) connectedAtMillis = 0
        publish()
        if (newState == ConnectionState.CONNECTED) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(FOREGROUND_ID, notification(newMessage))
        }
    }

    private fun fail(error: String) {
        logStore().add(error)
        update(ConnectionState.FAILED, error, "")
    }

    private fun publish() {
        sendBroadcast(
            Intent(ACTION_STATE).setPackage(packageName)
                .putExtra(EXTRA_STATE, state.name)
                .putExtra(EXTRA_MESSAGE, message)
                .putExtra(EXTRA_SERVER_NAME, serverName)
                .putExtra(EXTRA_RECEIVED, receivedBytes)
                .putExtra(EXTRA_SENT, sentBytes)
                .putExtra(EXTRA_PING, pingMillis ?: -1L)
                .putExtra(EXTRA_CONNECTED_AT, connectedAtMillis)
        )
    }

    private fun notification(text: String): Notification {
        createNotificationChannel()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("RED JOKER VPN")
                .setContentText(text)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("RED JOKER VPN")
                .setContentText(text)
                .setOngoing(true)
                .build()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "VPN connection",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    private fun logStore() = LogStore(applicationContext)

    private fun redactUuid(message: String): String =
        UUID_REGEX.replace(message) { "[redacted UUID]" }

    private inner class XrayCallback : CoreCallbackHandler {
        override fun startup(): Long = 0
        override fun shutdown(): Long = 0
        override fun onEmitStatus(code: Long, status: String?): Long {
            if (code != 0L) logStore().add("Xray core status code $code")
            return 0
        }
    }

    private class XrayProbeException(message: String, cause: Throwable? = null) :
        IllegalStateException(message, cause)

    companion object {
        const val ACTION_START = "com.redjoker.vpn.action.START_XRAY"
        const val ACTION_STOP = "com.redjoker.vpn.action.STOP_XRAY"
        const val ACTION_QUERY = "com.redjoker.vpn.action.QUERY_XRAY"
        const val ACTION_REFRESH = "com.redjoker.vpn.action.REFRESH_XRAY"
        const val ACTION_TEST = "com.redjoker.vpn.action.TEST_XRAY"
        const val ACTION_STATE = "com.redjoker.vpn.action.XRAY_STATE"
        const val EXTRA_LINK = "vless_link"
        const val EXTRA_SERVER_NAME = "server_name"
        const val EXTRA_STATE = "state"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_RECEIVED = "received"
        const val EXTRA_SENT = "sent"
        const val EXTRA_PING = "ping"
        const val EXTRA_CONNECTED_AT = "connected_at"

        private const val CHANNEL_ID = "vpn_connection"
        private const val FOREGROUND_ID = 42
        private const val TUN_MTU = 1500
        private const val IPV4_ADDRESS = "10.111.0.1"
        private const val IPV4_PREFIX = 30
        private const val IPV6_ADDRESS = "fd00:111::1"
        private const val IPV6_PREFIX = 126
        private const val KEY_DNS_SERVER = "dns_server"
        private const val CONNECTIVITY_CHECK_URL = "https://www.google.com/generate_204"
        private const val STATS_INTERVAL_MS = 1_000L
        private const val PING_INTERVAL_MS = 10_000L
        private val UUID_REGEX = Regex(
            "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        )
    }
}

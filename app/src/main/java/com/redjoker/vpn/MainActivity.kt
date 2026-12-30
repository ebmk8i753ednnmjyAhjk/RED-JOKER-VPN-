package com.redjoker.vpn

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.DecimalFormat
import java.util.Locale
import java.util.UUID
import kotlin.math.max

class MainActivity : Activity() {
    private val preferences by lazy { getSharedPreferences("app_settings", MODE_PRIVATE) }
    private lateinit var logStore: LogStore
    private lateinit var usageStore: UsageStore
    private lateinit var serverStore: SecureVlessStore
    private val mainHandler = Handler(Looper.getMainLooper())

    private var connectionState = ConnectionState.DISCONNECTED
    private var connectionMessage = "Not connected"
    private var activeServer = ""
    private var selectedServerId = ""
    private var selectedServerName = ""
    private var selectedTab = TAB_HOME
    private var usagePeriodDays: Int? = 1
    private var darkMode = true
    private var receivedBytes = 0L
    private var sentBytes = 0L
    private var pingMillis: Long? = null
    private var downloadSpeed = 0.0
    private var uploadSpeed = 0.0
    private var connectedAtMillis = 0L
    private val speedHistory = java.util.ArrayDeque<Float>()
    private var previousRx = 0L
    private var previousTx = 0L
    private var previousSampleAt = 0L
    private var retryCount = 0
    private var autoReconnectInProgress = false

    private var homeStatus: TextView? = null
    private var homeSubStatus: TextView? = null
    private var homePing: TextView? = null
    private var homeDownload: TextView? = null
    private var homeUpload: TextView? = null
    private var homeTimer: TextView? = null
    private var powerButton: TextView? = null
    private var usageReceived: TextView? = null
    private var usageSent: TextView? = null
    private var usageDownloadSpeed: TextView? = null
    private var usageUploadSpeed: TextView? = null
    private var graphView: UsageGraphView? = null

    private val vpnStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != XrayVpnService.ACTION_STATE) return
            val state = runCatching {
                ConnectionState.valueOf(intent.getStringExtra(XrayVpnService.EXTRA_STATE).orEmpty())
            }.getOrElse { ConnectionState.DISCONNECTED }
            val ping = intent.getLongExtra(XrayVpnService.EXTRA_PING, -1L).takeIf { it >= 0 }
            onConnectionUpdate(
                ConnectionSnapshot(
                    state = state,
                    message = intent.getStringExtra(XrayVpnService.EXTRA_MESSAGE).orEmpty(),
                    serverName = intent.getStringExtra(XrayVpnService.EXTRA_SERVER_NAME).orEmpty(),
                    receivedBytes = intent.getLongExtra(XrayVpnService.EXTRA_RECEIVED, 0L),
                    sentBytes = intent.getLongExtra(XrayVpnService.EXTRA_SENT, 0L),
                    pingMillis = ping,
                    connectedAtMillis = intent.getLongExtra(XrayVpnService.EXTRA_CONNECTED_AT, 0L)
                )
            )
        }
    }
    private var vpnReceiverRegistered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logStore = LogStore(this)
        usageStore = UsageStore(this)
        serverStore = SecureVlessStore(this)
        darkMode = when (preferences.getInt(KEY_THEME, THEME_DARK)) {
            THEME_LIGHT -> false
            THEME_SYSTEM -> isSystemDark()
            else -> true
        }
        selectedServerId = preferences.getString(KEY_SERVER, "").orEmpty()
        selectedServerName = serverStore.profile(selectedServerId)?.name.orEmpty()
        if (selectedServerName.isBlank()) {
            selectedServerId = ""
            preferences.edit().remove(KEY_SERVER).apply()
        }
        retryCount = 0
        selectedTab = savedInstanceState?.getInt(STATE_TAB) ?: TAB_HOME
        deviceId()
        render()
    }

    override fun onStart() {
        super.onStart()
        registerVpnStateReceiver()
        startService(Intent(this, XrayVpnService::class.java).setAction(XrayVpnService.ACTION_QUERY))
    }

    override fun onStop() {
        if (vpnReceiverRegistered) {
            unregisterReceiver(vpnStateReceiver)
            vpnReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_TAB, selectedTab)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Uses the platform activity-result API for compatibility without extra libraries")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_VPN_PERMISSION) return
        if (resultCode != RESULT_OK) {
            failConnection("Android VPN permission was not granted")
            return
        }
        startTunnel()
    }

    private fun onConnectionUpdate(snapshot: ConnectionSnapshot) {
        val oldState = connectionState
        connectionState = snapshot.state
        connectionMessage = snapshot.message
        receivedBytes = snapshot.receivedBytes
        sentBytes = snapshot.sentBytes
        pingMillis = snapshot.pingMillis
        activeServer = snapshot.serverName
        connectedAtMillis = snapshot.connectedAtMillis

        if (snapshot.state == ConnectionState.CONNECTED) {
            val now = System.currentTimeMillis()
            val elapsedSeconds = ((now - previousSampleAt).coerceAtLeast(1)) / 1_000.0
            if (previousSampleAt > 0) {
                downloadSpeed = (snapshot.receivedBytes - previousRx).coerceAtLeast(0) / elapsedSeconds
                uploadSpeed = (snapshot.sentBytes - previousTx).coerceAtLeast(0) / elapsedSeconds
            }
            previousRx = snapshot.receivedBytes
            previousTx = snapshot.sentBytes
            previousSampleAt = now
            speedHistory.addLast((downloadSpeed + uploadSpeed).toFloat())
            while (speedHistory.size > GRAPH_SAMPLES) speedHistory.removeFirst()
            usageStore.recordCounters(snapshot.receivedBytes, snapshot.sentBytes)
        } else {
            previousSampleAt = 0
            downloadSpeed = 0.0
            uploadSpeed = 0.0
            speedHistory.addLast(0f)
            while (speedHistory.size > GRAPH_SAMPLES) speedHistory.removeFirst()
        }

        if (oldState != snapshot.state) {
            logStore.add(
                when (snapshot.state) {
                    ConnectionState.CONNECTING -> "Starting Xray tunnel for ${selectedServerName.ifBlank { "server" }}"
                    ConnectionState.CONNECTED -> "Xray tunnel connected to $activeServer"
                    ConnectionState.DISCONNECTED -> "Xray tunnel disconnected"
                    ConnectionState.FAILED -> "Connection failed: ${snapshot.message}"
                }
            )
        }

        updateLiveViews()
        if (oldState != snapshot.state) render()

        if (snapshot.state == ConnectionState.FAILED && preferences.getBoolean(KEY_AUTO_RECONNECT, true)) {
            scheduleReconnect()
        } else if (snapshot.state == ConnectionState.CONNECTED) {
            retryCount = 0
            autoReconnectInProgress = false
        }
    }

    private fun updateLiveViews() {
        homeStatus?.text = when (connectionState) {
            ConnectionState.CONNECTING -> "Connecting"
            ConnectionState.CONNECTED -> "Connected"
            ConnectionState.DISCONNECTED, ConnectionState.FAILED -> "Not connected"
        }
        homeStatus?.setTextColor(if (connectionState == ConnectionState.CONNECTED) GREEN else foreground())
        homeSubStatus?.text = when {
            connectionState == ConnectionState.CONNECTED -> "Connected to $activeServer"
            connectionState == ConnectionState.CONNECTING -> "Starting encrypted Xray tunnel…"
            connectionState == ConnectionState.FAILED -> connectionMessage
            else -> ""
        }
        homeSubStatus?.visibility =
            if (connectionState == ConnectionState.DISCONNECTED) View.INVISIBLE else View.VISIBLE
        powerButton?.text = when (connectionState) {
            ConnectionState.CONNECTING -> "CANCEL"
            ConnectionState.CONNECTED -> "DISCONNECT"
            else -> "CONNECT"
        }
        homePing?.text = pingMillis?.let { "$it ms" } ?: "—"
        homeDownload?.text = formatSpeed(downloadSpeed)
        homeUpload?.text = formatSpeed(uploadSpeed)
        homeTimer?.text = formatDuration(connectedAtMillis)
        usageReceived?.text = formatBytes(usageStore.totals(usagePeriodDays).received)
        usageSent?.text = formatBytes(usageStore.totals(usagePeriodDays).sent)
        usageDownloadSpeed?.text = formatSpeed(downloadSpeed)
        usageUploadSpeed?.text = formatSpeed(uploadSpeed)
        graphView?.invalidate()
    }

    private fun render() {
        clearViewReferences()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(BACKGROUND_DARK, BACKGROUND_LIGHT))
            setOnApplyWindowInsetsListener { view, insets ->
                val topInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    insets.getInsets(WindowInsets.Type.statusBars()).top
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetTop
                }
                val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    insets.getInsets(WindowInsets.Type.navigationBars()).bottom
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetBottom
                }
                view.setPadding(0, topInset, 0, bottomInset)
                insets
            }
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(18), dp(14), dp(22))
        }
        when (selectedTab) {
            TAB_HOME -> renderHome(body)
            TAB_USAGE -> renderUsage(body)
            TAB_LOGS -> renderLogs(body)
            else -> renderSettings(body)
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        root.addView(renderNavigation())
        setContentView(root)
        updateLiveViews()
    }

    private fun clearViewReferences() {
        homeStatus = null
        homeSubStatus = null
        homePing = null
        homeDownload = null
        homeUpload = null
        homeTimer = null
        powerButton = null
        usageReceived = null
        usageSent = null
        usageDownloadSpeed = null
        usageUploadSpeed = null
        graphView = null
    }

    private fun renderHome(body: LinearLayout) {
        body.addView(brandHeader(showRefresh = true))
        body.addView(spacer(16))

        if (!preferences.getBoolean(KEY_NOTICE_HIDDEN, false)) {
            body.addView(card().apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(text("!", 22f, RED, true), LinearLayout.LayoutParams(dp(28), WRAP).apply {
                    rightMargin = dp(12)
                })
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text("Notice", 12f, muted(), true))
                    addView(text(
                        "Welcome to RED JOKER VPN. Enjoy fast and secure browsing.",
                        13f,
                        foreground(),
                        true
                    ), topMargin(4))
                }, LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(text("×", 25f, muted(), true).apply {
                    isClickable = true
                    setOnClickListener {
                        preferences.edit().putBoolean(KEY_NOTICE_HIDDEN, true).apply()
                        render()
                    }
                }, LinearLayout.LayoutParams(dp(28), WRAP))
            })
            body.addView(spacer(14))
        }

        val power = FrameLayout(this).apply {
            foregroundGravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener { onPowerPressed() }
        }
        val powerSize = dp(180)
        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(
                color(BACKGROUND_DARK, BACKGROUND_LIGHT),
                120f,
                if (connectionState == ConnectionState.CONNECTED) GREEN else color(STROKE_DARK, STROKE_LIGHT)
            ).apply { setStroke(dp(7), if (connectionState == ConnectionState.CONNECTED) GREEN else color(STROKE_DARK, STROKE_LIGHT)) }
        }
        center.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_power_button)
            contentDescription = "Connect or disconnect VPN"
            imageTintList = android.content.res.ColorStateList.valueOf(
                if (connectionState == ConnectionState.CONNECTED) GREEN else muted()
            )
        }, LinearLayout.LayoutParams(dp(74), dp(74)))
        powerButton = text(
            when (connectionState) {
                ConnectionState.CONNECTING -> "CANCEL"
                ConnectionState.CONNECTED -> "DISCONNECT"
                else -> "CONNECT"
            }, 10f, muted(), true
        ).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        center.addView(powerButton)
        val centerParams = FrameLayout.LayoutParams(powerSize, powerSize, Gravity.CENTER)
        power.addView(center, centerParams)
        body.addView(power, LinearLayout.LayoutParams(MATCH, powerSize + dp(4)))

        homeStatus = text("", 26f, foreground(), true).apply { gravity = Gravity.CENTER }
        body.addView(homeStatus, topMargin(12))
        homeSubStatus = text("", 13f, muted()).apply {
            gravity = Gravity.CENTER
            maxLines = 2
        }
        body.addView(homeSubStatus, topMargin(4))
        body.addView(spacer(17))

        val server = card().apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { showServerPicker() }
            setOnLongClickListener {
                showImportVlessSheet()
                true
            }
        }
        val serverRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        serverRow.addView(serverGlobe(), LinearLayout.LayoutParams(dp(60), dp(60)))
        val serverText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        serverText.addView(
            text(
                if (selectedServerName.isBlank()) "Select server" else selectedServerName,
                16f,
                foreground(),
                true
            )
        )
        serverText.addView(
            text(
                selectedProfile()?.let { "${it.host}:${it.port} · Tap to change" } ?: "Tap to choose",
                12f,
                muted()
            ),
            topMargin(4)
        )
        serverRow.addView(serverText, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
            leftMargin = dp(12)
        })
        serverRow.addView(text("⌄", 24f, muted(), true))
        server.setPadding(dp(15), dp(12), dp(15), dp(12))
        server.addView(serverRow)
        body.addView(server)

        body.addView(spacer(14))
        val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pingCard = card().apply {
            addView(text("◷  Ping", 12f, muted(), true))
            homePing = text("— ms", 20f, foreground(), true)
            addView(homePing, topMargin(7))
        }
        stats.addView(pingCard, LinearLayout.LayoutParams(MATCH, WRAP))
        body.addView(stats)

        body.addView(spacer(10))
        val speeds = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val down = card().apply {
            addView(text("↓  Download", 12f, muted(), true))
            homeDownload = text("0 B/s", 19f, BLUE, true)
            addView(homeDownload, topMargin(6))
        }
        val up = card().apply {
            addView(text("↑  Upload", 12f, muted(), true))
            homeUpload = text("0 B/s", 19f, GREEN, true)
            addView(homeUpload, topMargin(6))
        }
        speeds.addView(down, LinearLayout.LayoutParams(0, WRAP, 1f))
        speeds.addView(up, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(10) })
        body.addView(speeds)

        if (connectionState == ConnectionState.CONNECTED) {
            body.addView(spacer(16))
            body.addView(card().apply {
                addView(text("CONNECTED FOR", 10f, muted(), true))
                homeTimer = text(formatDuration(connectedAtMillis), 16f, foreground(), true)
                addView(homeTimer, topMargin(7))
            })
            body.addView(spacer(12))
            body.addView(card().apply {
                addView(text("VLESS SERVER", 10f, muted(), true))
                addView(text(activeServer, 16f, foreground(), true), topMargin(7))
            })
        }
    }

    private fun renderUsage(body: LinearLayout) {
        body.addView(pageHeader("Usage", ""))
        body.addView(card().apply {
            minimumHeight = dp(140)
            addView(text("DATA LIMIT", 13f, BLUE, true))
            addView(text(preferences.getString(KEY_DATA_LIMIT, "—") ?: "—", 26f, foreground(), true), topMargin(12))
            addView(text("Select a server to see its limit\nLinked to this phone's Device ID", 13f, muted()), topMargin(18))
        })
        body.addView(spacer(14))

        val infoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        infoRow.addView(card().apply {
            minimumHeight = dp(100)
            addView(text("Valid through", 13f, BLUE, true))
            addView(text(preferences.getString(KEY_VALID_THROUGH, "—") ?: "—", 22f, foreground(), true), topMargin(9))
            addView(text("Select server", 12f, muted()), topMargin(5))
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        infoRow.addView(card().apply {
            minimumHeight = dp(100)
            addView(text("Devices", 13f, RED_LIGHT, true))
            addView(text("1", 23f, foreground(), true), topMargin(8))
            addView(text("This phone", 12f, muted()), topMargin(4))
        }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(12) })
        body.addView(infoRow)

        body.addView(spacer(15))
        body.addView(card().apply {
            val topLine = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(text("●", 16f, if (connectionState == ConnectionState.CONNECTED) GREEN else muted()))
                    val currentSpeed = (downloadSpeed + uploadSpeed).toLong()
                    val peak = max(currentSpeed, preferences.getLong(KEY_PEAK_SPEED_BYTES, 0L))
                    if (peak > preferences.getLong(KEY_PEAK_SPEED_BYTES, 0L)) {
                        preferences.edit().putLong(KEY_PEAK_SPEED_BYTES, peak).apply()
                    }
                    addView(text("Peak  ${formatSpeed(peak.toDouble())}", 12f, RED, true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                        background = rounded(color(PANEL_DARK, PANEL_LIGHT), 20f, RED)
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply {
                    gravity = Gravity.END
                    weight = 1f
                })
            }
            addView(topLine)

            addView(spacer(10))
            val speedCards = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            speedCards.addView(card().apply {
                background = rounded(color(PANEL_DARK, PANEL_LIGHT), 18f, BLUE)
                addView(text("↓  DOWNLOAD", 11f, muted(), true))
                usageDownloadSpeed = text(formatSpeed(downloadSpeed), 17f, BLUE, true)
                addView(usageDownloadSpeed, topMargin(7))
                usageReceived = text(formatBytes(usageStore.totals(usagePeriodDays).received), 12f, muted(), true)
                addView(usageReceived, topMargin(3))
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
            speedCards.addView(card().apply {
                background = rounded(color(PANEL_DARK, PANEL_LIGHT), 18f, RED_LIGHT)
                addView(text("↑  UPLOAD", 11f, muted(), true))
                usageUploadSpeed = text(formatSpeed(uploadSpeed), 17f, RED_LIGHT, true)
                addView(usageUploadSpeed, topMargin(7))
                usageSent = text(formatBytes(usageStore.totals(usagePeriodDays).sent), 12f, muted(), true)
                addView(usageSent, topMargin(3))
            }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(10) })
            addView(speedCards)

            addView(spacer(14))
            graphView = UsageGraphView(this@MainActivity, { speedHistory.toList() }, darkMode)
            graphView?.background = rounded(color(BACKGROUND_DARK, BACKGROUND_LIGHT), 20f)
            addView(graphView, LinearLayout.LayoutParams(MATCH, dp(132)))

            val graphLabels = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(text("−40s", 10f, muted(), true), LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(text("Mid  ${formatSpeed((downloadSpeed + uploadSpeed) / 2)}", 10f, muted(), true), LinearLayout.LayoutParams(0, WRAP, 1f).apply { gravity = Gravity.CENTER })
                addView(text("−20s", 10f, muted(), true), LinearLayout.LayoutParams(0, WRAP, 1f).apply { gravity = Gravity.CENTER })
                addView(text(if (connectionState == ConnectionState.CONNECTED) "LIVE" else "IDLE", 10f, muted(), true).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(0, WRAP, 1f))
            }
            addView(graphLabels, topMargin(8))
        })

        body.addView(spacer(14))
        val periods = listOf(
            Triple("TODAY", 1, BLUE),
            Triple("LAST 7 DAYS", 7, RED_LIGHT),
            Triple("LAST 30 DAYS", 30, BLUE),
            Triple("ALL TIME", -1, RED_LIGHT)
        )
        periods.chunked(2).forEachIndexed { rowIndex, rowItems ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowItems.forEachIndexed { index, (label, days, accent) ->
                val span = if (days == -1) null else days
                val totals = usageStore.totals(span)
                val combined = totals.received + totals.sent
                val periodCard = card().apply {
                    minimumHeight = dp(100)
                    isClickable = true
                    setOnClickListener {
                        usagePeriodDays = span
                        render()
                    }
                    addView(text(label, 12f, accent, true))
                    addView(text(formatBytes(combined), 23f, foreground(), true), topMargin(8))
                    addView(text("↑ ${formatBytes(totals.sent)}  ↓ ${formatBytes(totals.received)}", 11f, muted(), true), topMargin(5))
                }
                row.addView(periodCard, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                    if (index > 0) leftMargin = dp(12)
                })
            }
            body.addView(row)
            if (rowIndex == 0) body.addView(spacer(12))
        }
    }

    private fun periodPicker(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val periods = listOf("Today" to 1, "7 days" to 7, "30 days" to 30, "All time" to -1)
        periods.forEach { (label, days) ->
            val active = if (days == -1) usagePeriodDays == null else usagePeriodDays == days
            val button = text(label, 11f, if (active) Color.WHITE else muted(), active).apply {
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = rounded(
                    if (active) RED else color(PANEL_DARK, PANEL_LIGHT),
                    12f,
                    color(STROKE_DARK, STROKE_LIGHT)
                )
                setOnClickListener {
                    usagePeriodDays = if (days == -1) null else days
                    render()
                }
            }
            row.addView(button, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                if (label != "Today") leftMargin = dp(5)
            })
        }
        return row
    }

    private fun renderLogs(body: LinearLayout) {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(brandMark(), LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(text("Logs", 24f, foreground(), true), LinearLayout.LayoutParams(0, WRAP, 1f).apply {
            leftMargin = dp(12)
        })
        header.addView(actionButton("Copy", false) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RED JOKER VPN logs", logStore.entries().joinToString("\n")))
            toast("Logs copied")
        }.apply { setPadding(dp(10), dp(9), dp(10), dp(9)) })
        header.addView(actionButton("Clear", false) {
            logStore.clear()
            render()
        }.apply { setPadding(dp(10), dp(9), dp(10), dp(9)) }, LinearLayout.LayoutParams(WRAP, WRAP).apply {
            leftMargin = dp(8)
        })
        body.addView(header)
        body.addView(spacer(17))
        val events = logStore.entries().asReversed()
        body.addView(card().apply {
            minimumHeight = dp(460)
            if (events.isEmpty()) {
                gravity = Gravity.CENTER
                addView(text(
                    "No logs yet.\nTap Connect on Home to start logging.",
                    14f,
                    muted()
                ).apply { gravity = Gravity.CENTER })
            } else {
            events.forEachIndexed { index, event ->
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    addView(text("•", 16f, RED, true), LinearLayout.LayoutParams(dp(20), WRAP))
                    addView(text(event, 13f, foreground()))
                })
                if (index != events.lastIndex) addView(spacer(10))
            }
            }
        })
    }

    private fun renderSettings(body: LinearLayout) {
        settingsBody = body
        body.addView(settingsTitle())
        sectionTitle("ACCOUNT & DEVICE")
        val account = groupCard()
        account.addView(settingRow("♙", "Log in", "Not signed in", "›") {
            alert("Log in", "Account login is unavailable because this client has no RED JOKER account service.")
        })
        account.addView(divider())
        account.addView(settingRow("▯", "Device ID", "REDJOKER-${deviceId()}", "▢") {
            copyText("Device ID", "REDJOKER-${deviceId()}")
        })
        body.addView(account)

        sectionTitle("THEME")
        body.addView(groupCard().apply {
            themeChoice(this, "Light", THEME_LIGHT)
            addView(divider())
            themeChoice(this, "Dark", THEME_DARK)
            addView(divider())
            themeChoice(this, "System", THEME_SYSTEM)
        })

        sectionTitle("LANGUAGE")
        body.addView(groupCard().apply {
            addView(settingRow("文", "Language", preferences.getString(KEY_LANGUAGE_NAME, "English") ?: "English", "›") {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Language")
                    .setItems(arrayOf("English")) { _, _ ->
                        preferences.edit().putString(KEY_LANGUAGE_NAME, "English").apply()
                        render()
                    }
                    .show()
            })
        })

        sectionTitle("CONNECTION")
        body.addView(groupCard().apply {
            addView(settingRow(
                "↻",
                "Auto-Reconnect",
                "Reconnect after a drop",
                if (preferences.getBoolean(KEY_AUTO_RECONNECT, true)) "ON" else "OFF"
            ) {
                val enabled = !preferences.getBoolean(KEY_AUTO_RECONNECT, true)
                preferences.edit().putBoolean(KEY_AUTO_RECONNECT, enabled).apply()
                render()
            })
            addView(divider())
            addView(retrySettingRow())
            addView(divider())
            addView(settingRow("⬡", "Background protection", "Battery, auto-start and always-on VPN", "›") {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_VPN_SETTINGS))
                } catch (_: Exception) {
                    alert("Background protection", "Open Android Settings → VPN to configure always-on VPN and battery permissions.")
                }
            })
            addView(divider())
            addView(settingRow("⌁", "Share VPN", "Wi-Fi Direct or phone hotspot", "›") {
                try {
                    startActivity(Intent("android.settings.TETHER_SETTINGS"))
                } catch (_: Exception) {
                    startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS))
                }
            })
        })

        sectionTitle("NETWORK")
        body.addView(groupCard().apply {
            addView(settingRow("◎", "DNS", dnsLabel(), "›") { showDnsPicker() })
        })

        sectionTitle("TOOLS")
        body.addView(groupCard().apply {
            addView(settingRow("◴", "Speed test", null, "›") { runSpeedTest() })
        })

        sectionTitle("ABOUT")
        body.addView(groupCard().apply {
            addView(settingRow("ⓘ", "About", "RED JOKER VPN · Version 1.0", "›") {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setIcon(R.drawable.ic_round_logo)
                    .setTitle("About")
                    .setMessage("RED JOKER VPN\nVersion 1.0")
                    .setPositiveButton("OK", null)
                    .show()
            })
        })
    }

    private fun refreshServerList(button: View? = null) {
        button?.animate()?.rotationBy(360f)?.setDuration(550L)?.start()
        logStore.add("Server list refresh requested; no server feed is configured")
        if (connectionState == ConnectionState.CONNECTED) {
            startService(Intent(this, XrayVpnService::class.java).setAction(XrayVpnService.ACTION_REFRESH))
        }
        toast("No server feed configured yet")
    }

    private fun switchRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        onChanged: (Boolean) -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(text(title, 14f, foreground(), true))
        labels.addView(text(subtitle, 11f, muted()), topMargin(4))
        row.addView(labels, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, enabled -> onChanged(enabled) }
        })
        return row
    }

    private fun brandHeader(showRefresh: Boolean = false): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(brandMark(), LinearLayout.LayoutParams(dp(36), dp(36)))
        val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        names.addView(text("RED JOKER VPN", 20f, foreground(), true))
        row.addView(names, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(12) })
        if (showRefresh) {
            row.addView(text("⟳", 34f, foreground()).apply {
                gravity = Gravity.CENTER
                contentDescription = "Refresh server list"
                isClickable = true
                isFocusable = true
                setOnClickListener { refreshServerList(this) }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        return row
    }

    private fun brandMark(): View = ImageView(this).apply {
        setImageResource(R.drawable.ic_round_logo)
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = "RED JOKER VPN shield logo"
    }

    private fun showServerPicker() {
        val dialog = android.app.Dialog(this)
        val profiles = serverStore.profiles()
        val content = sheetContent().apply {
            addView(sheetTitle("Select", "server"))
            if (profiles.isEmpty()) {
                addView(
                    text(
                        "No servers yet. Tap the refresh icon to download them.",
                        15f,
                        SHEET_MUTED,
                        true
                    ).apply { setLineSpacing(dp(2).toFloat(), 1f) },
                    LinearLayout.LayoutParams(MATCH, WRAP).apply {
                        topMargin = dp(22)
                        bottomMargin = dp(20)
                    }
                )
            } else {
                val list = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                profiles.forEach { profile ->
                    list.addView(serverProfileRow(profile, dialog))
                }
                addView(list, topMargin(16))
                addView(
                    text("Long-press Select server on Home to add another link.", 12f, SHEET_MUTED),
                    topMargin(12)
                )
            }
            addView(sheetButton("Refresh") { refreshServerList() })
        }
        showBottomSheet(dialog, content)
    }

    private fun serverProfileRow(profile: VlessProfile, dialog: android.app.Dialog): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(8), dp(10))
            background = rounded(Color.WHITE, 14f, SHEET_STROKE)
            isClickable = true
            isFocusable = true

            val labels = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(profile.name, 15f, SHEET_FOREGROUND, true))
                addView(
                    text("${profile.host}:${profile.port} · VLESS", 12f, SHEET_MUTED),
                    topMargin(3)
                )
            }
            addView(labels, LinearLayout.LayoutParams(0, WRAP, 1f))
            if (selectedServerId == profile.id) {
                addView(text("✓", 20f, RED, true).apply {
                    setPadding(dp(8), 0, dp(8), 0)
                })
            }
            addView(text("×", 22f, SHEET_MUTED, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), 0, dp(8), 0)
                contentDescription = "Remove ${profile.name}"
                setOnClickListener {
                    serverStore.remove(profile.id)
                    if (selectedServerId == profile.id) {
                        selectedServerId = ""
                        selectedServerName = ""
                        preferences.edit().remove(KEY_SERVER).apply()
                    }
                    logStore.add("Removed VLESS server ${profile.name}")
                    dialog.dismiss()
                    render()
                    showServerPicker()
                }
            })
            setOnClickListener {
                selectedServerId = profile.id
                selectedServerName = profile.name
                preferences.edit().putString(KEY_SERVER, selectedServerId).apply()
                logStore.add("Selected VLESS server ${profile.name}")
                dialog.dismiss()
                render()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                bottomMargin = dp(9)
            }
        }

    private fun showImportVlessSheet() {
        val dialog = android.app.Dialog(this)
        val linkInput = EditText(this).apply {
            hint = "vless://UUID@host:443?type=ws&security=tls..."
            setTextColor(SHEET_FOREGROUND)
            setHintTextColor(SHEET_MUTED)
            textSize = 13f
            minLines = 3
            maxLines = 5
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(Color.WHITE, 12f, SHEET_STROKE)
            setHorizontallyScrolling(false)
        }
        val error = text("", 12f, RED, true)
        val content = sheetContent().apply {
            addView(sheetTitle("Add", "server"))
            addView(text("Paste a VLESS WebSocket link. It will be encrypted on this device.", 13f, SHEET_MUTED), topMargin(14))
            addView(linkInput, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(16) })
            addView(error, topMargin(8))
            addView(sheetButton("Save server") {
                try {
                    val profile = serverStore.save(linkInput.text.toString())
                    logStore.add("Saved VLESS server ${profile.name} securely on this device")
                    dialog.dismiss()
                    render()
                    showServerPicker()
                } catch (exception: Exception) {
                    val detail = exception.message?.takeIf(String::isNotBlank) ?: "Could not save this link"
                    error.text = detail
                    logStore.add("VLESS server import failed: $detail")
                }
            }, LinearLayout.LayoutParams(MATCH, dp(58)).apply { topMargin = dp(18) })
        }
        showBottomSheet(dialog, content)
        dialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        linkInput.post {
            linkInput.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(linkInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun sheetContent(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(22), dp(20), dp(24))
        background = GradientDrawable().apply {
            setColor(SHEET_BACKGROUND)
            setCornerRadii(floatArrayOf(
                dp(28).toFloat(), dp(28).toFloat(),
                dp(28).toFloat(), dp(28).toFloat(),
                0f, 0f, 0f, 0f
            ))
        }
    }

    private fun sheetTitle(first: String, highlighted: String): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(text("$first ", 21f, SHEET_FOREGROUND, true))
            addView(text(highlighted, 21f, RED, true))
        }

    private fun sheetButton(label: String, action: () -> Unit): TextView =
        text(label, 16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(RED_LIGHT, RED, RED_DARK)
            ).apply { cornerRadius = dp(18).toFloat() }
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(MATCH, dp(58))
        }

    private fun showBottomSheet(dialog: android.app.Dialog, content: View) {
        dialog.setContentView(content)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(MATCH, WRAP)
            setGravity(Gravity.BOTTOM)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { dimAmount = 0.60f }
            navigationBarColor = SHEET_BACKGROUND
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                isNavigationBarContrastEnforced = false
            }
        }
    }

    @Suppress("UnspecifiedRegisterReceiverFlag")
    private fun registerVpnStateReceiver() {
        if (vpnReceiverRegistered) return
        val filter = IntentFilter(XrayVpnService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(vpnStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(vpnStateReceiver, filter)
        }
        vpnReceiverRegistered = true
    }

    private fun selectedProfile(): VlessProfile? =
        selectedServerId.takeIf(String::isNotBlank)?.let(serverStore::profile)

    private fun onPowerPressed() {
        when (connectionState) {
            ConnectionState.CONNECTED, ConnectionState.CONNECTING -> {
                retryCount = 0
                autoReconnectInProgress = false
                startService(Intent(this, XrayVpnService::class.java).setAction(XrayVpnService.ACTION_STOP))
            }
            else -> {
                if (selectedProfile() == null) {
                    selectedServerId = ""
                    selectedServerName = ""
                    showServerPicker()
                    return
                }
                retryCount = 0
                val permission = VpnService.prepare(this)
                if (permission == null) startTunnel()
                else startActivityForResult(permission, REQUEST_VPN_PERMISSION)
            }
        }
    }

    private fun startTunnel() {
        val profile = selectedProfile()
        if (profile == null) {
            selectedServerId = ""
            selectedServerName = ""
            showServerPicker()
            return
        }
        selectedServerName = profile.name
        startForegroundService(
            Intent(this, XrayVpnService::class.java)
                .setAction(XrayVpnService.ACTION_START)
                .putExtra(XrayVpnService.EXTRA_LINK, profile.link)
                .putExtra(XrayVpnService.EXTRA_SERVER_NAME, profile.name)
        )
    }

    private fun scheduleReconnect() {
        if (autoReconnectInProgress || retryCount >= retryLimit()) return
        autoReconnectInProgress = true
        retryCount++
        val attempt = retryCount
        logStore.add("Auto-reconnect attempt $attempt of ${retryLimit()} in 3 seconds")
        mainHandler.postDelayed({
            autoReconnectInProgress = false
            if (preferences.getBoolean(KEY_AUTO_RECONNECT, true) &&
                connectionState == ConnectionState.FAILED
            ) {
                startTunnel()
            }
        }, 3_000L)
    }

    private fun retryLimit(): Int = preferences.getInt(KEY_RETRIES, 2).coerceIn(1, 10)

    private fun saveRetryLimit(raw: String) {
        val retries = raw.toIntOrNull()?.coerceIn(1, 10) ?: 3
        preferences.edit().putInt(KEY_RETRIES, retries).apply()
    }

    private fun failConnection(message: String) {
        connectionState = ConnectionState.FAILED
        connectionMessage = message
        logStore.add("Connection failed: $message")
        render()
    }

    private fun runSpeedTest() {
        if (connectionState != ConnectionState.CONNECTED) {
            toast("Connect to a VLESS server before testing speed")
            return
        }
        toast("Checking latency through Xray…")
        startService(Intent(this, XrayVpnService::class.java).setAction(XrayVpnService.ACTION_TEST))
    }

    private fun pageHeader(title: String, subtitle: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(brandMark(), LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(text(title, 25f, BLUE, true), LinearLayout.LayoutParams(WRAP, WRAP).apply {
                leftMargin = dp(12)
            })
        }.also { view -> view.layoutParams = topMargin(4) }
    }

    private fun settingsTitle(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(brandMark(), LinearLayout.LayoutParams(dp(36), dp(36)))
        addView(text("Settings", 27f, foreground(), true), LinearLayout.LayoutParams(WRAP, WRAP).apply {
            leftMargin = dp(14)
        })
    }

    private fun sectionTitle(label: String) {
        val title = text(label, 12f, RED, true).apply {
            letterSpacing = .06f
        }
        val params = topMargin(21)
        params.bottomMargin = dp(9)
        settingsBody?.addView(title, params)
    }

    private var settingsBody: LinearLayout? = null

    private fun groupCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, 0)
        background = rounded(color(PANEL_DARK, PANEL_LIGHT), 22f, color(STROKE_DARK, STROKE_LIGHT))
        clipToOutline = true
    }

    private fun settingRow(
        symbol: String,
        title: String,
        subtitle: String?,
        trailing: String,
        action: () -> Unit
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        minimumHeight = dp(72)
        isClickable = true
        isFocusable = true
        val icon = TextView(this@MainActivity).apply {
            text = symbol
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(BLUE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(0xFF1C2C48.toInt(), 0xFFE8EBEF.toInt()))
            }
        }
        addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)))
        val labels = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        labels.addView(text(title, 15f, foreground(), true))
        if (subtitle != null) {
            labels.addView(text(subtitle, 12f, muted(), true), topMargin(3))
        }
        addView(labels, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(16) })
        addView(text(trailing, 24f, BLUE, true))
        setOnClickListener { action() }
    }

    private fun retrySettingRow(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        minimumHeight = dp(76)
        val icon = TextView(this@MainActivity).apply {
            text = "⟳"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(BLUE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(0xFF1C2C48.toInt(), 0xFFE8EBEF.toInt()))
            }
        }
        addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(text("Connection\nRetries", 15f, foreground(), true), LinearLayout.LayoutParams(0, WRAP, 1f).apply {
            leftMargin = dp(16)
        })
        var retries = preferences.getInt(KEY_RETRIES, 2).coerceIn(1, 10)
        val count = text(retries.toString(), 16f, foreground(), true).apply { gravity = Gravity.CENTER }
        fun update(delta: Int) {
            retries = (retries + delta).coerceIn(1, 10)
            count.text = retries.toString()
            preferences.edit().putInt(KEY_RETRIES, retries).apply()
        }
        addView(stepButton("−") { update(-1) })
        addView(count, LinearLayout.LayoutParams(dp(40), WRAP))
        addView(stepButton("+") { update(1) })
    }

    private fun stepButton(label: String, action: () -> Unit): View = text(label, 26f, foreground()).apply {
        gravity = Gravity.CENTER
        background = rounded(color(PANEL_DARK, PANEL_LIGHT), 16f, color(STROKE_DARK, STROKE_LIGHT))
        isClickable = true
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(color(STROKE_DARK, STROKE_LIGHT))
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(1))
    }

    private fun themeChoice(parent: LinearLayout, label: String, mode: Int) {
        val selected = preferences.getInt(KEY_THEME, THEME_DARK) == mode
        parent.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(17), dp(12), dp(20), dp(12))
            minimumHeight = dp(64)
            addView(text(label, 15f, foreground(), true), LinearLayout.LayoutParams(0, WRAP, 1f))
            if (selected) addView(text("✓", 24f, BLUE, true))
            isClickable = true
            setOnClickListener {
                preferences.edit().putInt(KEY_THEME, mode).apply()
                darkMode = when (mode) {
                    THEME_LIGHT -> false
                    THEME_SYSTEM -> isSystemDark()
                    else -> true
                }
                render()
            }
        })
    }

    private fun isSystemDark(): Boolean =
        resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    private fun dnsLabel(): String {
        val dns = preferences.getString(KEY_DNS_SERVER, "").orEmpty()
        return when (dns) {
            "1.1.1.1" -> "Cloudflare · 1.1.1.1"
            "8.8.8.8" -> "Google · 8.8.8.8"
            else -> "Automatic"
        }
    }

    private fun showDnsPicker() {
        val options = arrayOf("Automatic", "Cloudflare · 1.1.1.1", "Google · 8.8.8.8")
        android.app.AlertDialog.Builder(this)
            .setTitle("DNS")
            .setItems(options) { _, index ->
                preferences.edit()
                    .putString(KEY_DNS_SERVER, listOf("", "1.1.1.1", "8.8.8.8")[index])
                    .apply()
                logStore.add("DNS changed to ${options[index]}")
                render()
            }
            .show()
    }

    private fun serverGlobe(): View = TextView(this).apply {
        text = "◎"
        textSize = 32f
        gravity = Gravity.CENTER
        setTextColor(BLUE)
        background = rounded(color(0xFF1C2C48.toInt(), 0xFFE8EBEF.toInt()), 22f)
    }

    private fun renderNavigation(): View {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(8))
            setBackgroundColor(color(PANEL_DARK, PANEL_LIGHT))
            minimumHeight = dp(82)
        }
        listOf(
            Triple(TAB_HOME, "⌂", "Home"),
            Triple(TAB_USAGE, "▥", "Usage"),
            Triple(TAB_LOGS, "▤", "Logs"),
            Triple(TAB_SETTINGS, "☷", "Settings")
        ).forEach { (tab, icon, label) ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                val iconView = text(icon, 25f, if (selectedTab == tab) Color.WHITE else muted(), true).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(17), dp(2), dp(17), dp(2))
                    if (selectedTab == tab) {
                        background = GradientDrawable(
                            GradientDrawable.Orientation.LEFT_RIGHT,
                            intArrayOf(RED, RED_DARK)
                        ).apply { cornerRadius = dp(28).toFloat() }
                    }
                }
                addView(iconView)
                addView(text(label, 11f, if (selectedTab == tab) foreground() else muted(), true).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                })
                setOnClickListener {
                    selectedTab = tab
                    render()
                }
            }
            nav.addView(item, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        return nav
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(15), dp(14), dp(15), dp(14))
        background = rounded(color(PANEL_DARK, PANEL_LIGHT), 22f, color(STROKE_DARK, STROKE_LIGHT))
    }

    private fun actionButton(label: String, primary: Boolean, action: () -> Unit): TextView =
        text(label, 13f, if (primary) Color.WHITE else foreground(), true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = rounded(
                if (primary) RED else color(PANEL_DARK, PANEL_LIGHT),
                12f,
                if (primary) RED else color(STROKE_DARK, STROKE_LIGHT)
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }

    private fun input(value: String): EditText = EditText(this).apply {
        setText(value)
        textSize = 13f
        setTextColor(foreground())
        setHintTextColor(muted())
        setSingleLine(true)
        setPadding(dp(11), dp(8), dp(11), dp(8))
        background = rounded(color(BACKGROUND_DARK, BACKGROUND_LIGHT), 10f, color(STROKE_DARK, STROKE_LIGHT))
    }

    private fun text(value: String, size: Float, textColor: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(textColor)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(dp(2).toFloat(), 1f)
        }

    private fun spacer(height: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(height))
    }

    private fun topMargin(margin: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(margin) }

    private fun rounded(fill: Int, radius: Float, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius.toInt()).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun deviceId(): String {
        val existing = preferences.getString(KEY_DEVICE_ID, null)
        if (existing != null) return existing
        val generated = UUID.randomUUID().toString().replace("-", "")
            .take(12)
            .uppercase(Locale.US)
        preferences.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    private fun copyText(label: String, value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        toast("$label copied")
    }

    private fun alert(title: String, message: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var amount = bytes.toDouble()
        var index = -1
        do {
            amount /= 1024.0
            index++
        } while (amount >= 1024 && index < units.lastIndex)
        return "${DecimalFormat("#,##0.##").format(amount)} ${units[index]}"
    }

    private fun formatSpeed(bytesPerSecond: Double): String =
        "${formatBytes(bytesPerSecond.toLong())}/s"

    private fun formatDuration(startedAtMillis: Long): String {
        if (startedAtMillis <= 0L) return "00:00"
        val elapsedSeconds = ((System.currentTimeMillis() - startedAtMillis).coerceAtLeast(0L)) / 1_000L
        val hours = elapsedSeconds / 3_600L
        val minutes = (elapsedSeconds % 3_600L) / 60L
        val seconds = elapsedSeconds % 60L
        return if (hours > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun color(dark: Int, light: Int): Int = if (darkMode) dark else light
    private fun foreground(): Int = color(FOREGROUND_DARK, FOREGROUND_LIGHT)
    private fun muted(): Int = color(MUTED_DARK, MUTED_LIGHT)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    private inner class UsageGraphView(
        context: Context,
        private val samples: () -> List<Float>,
        private val dark: Boolean
    ) : View(context) {
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = RED_LIGHT
            strokeWidth = dp(2).toFloat()
            style = Paint.Style.STROKE
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0x44E62B22 else 0x22E62B22
            style = Paint.Style.FILL
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xFF30343A.toInt() else 0xFFE2E4E7.toInt()
            strokeWidth = dp(1).toFloat()
        }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) BACKGROUND_DARK else BACKGROUND_LIGHT
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val graphWidth = width.toFloat()
            val graphHeight = height.toFloat()
            canvas.drawRoundRect(0f, 0f, graphWidth, graphHeight, dp(18).toFloat(), dp(18).toFloat(), paint)
            val recentSamples = samples().takeLast(GRAPH_SAMPLES)
            val values = (recentSamples + List((GRAPH_SAMPLES - recentSamples.size).coerceAtLeast(0)) { 0f })
            val maxValue = max(values.maxOrNull() ?: 0f, 1f)
            val path = Path()
            values.forEachIndexed { index, value ->
                val x = if (values.size <= 1) 0f else graphWidth * index / (values.size - 1)
                val y = graphHeight - dp(5) - (graphHeight - dp(8)) * (value / maxValue)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            for (line in 1..3) {
                val y = graphHeight * line / 4f
                canvas.drawLine(0f, y, graphWidth, y, gridPaint)
            }
            if (values.isNotEmpty()) {
                val fill = Path(path).apply {
                    lineTo(graphWidth, graphHeight)
                    lineTo(0f, graphHeight)
                    close()
                }
                canvas.drawPath(fill, fillPaint)
                canvas.drawPath(path, linePaint)
            }
        }
    }

    companion object {
        private const val REQUEST_VPN_PERMISSION = 101
        private const val STATE_TAB = "tab"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_THEME = "theme"
        private const val KEY_NOTICE_HIDDEN = "notice_hidden"
        private const val KEY_SERVER = "selected_server"
        private const val KEY_DNS_SERVER = "dns_server"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_RETRIES = "retries"
        private const val KEY_LANGUAGE_NAME = "language_name"
        private const val KEY_DATA_LIMIT = "data_limit"
        private const val KEY_VALID_THROUGH = "valid_through"
        private const val KEY_PEAK_SPEED_BYTES = "peak_speed_bytes"
        private const val GRAPH_SAMPLES = 40

        private const val THEME_LIGHT = 0
        private const val THEME_DARK = 1
        private const val THEME_SYSTEM = 2
        private const val TAB_HOME = 0
        private const val TAB_USAGE = 1
        private const val TAB_LOGS = 2
        private const val TAB_SETTINGS = 3
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        private const val BACKGROUND_DARK = 0xFF090A0C.toInt()
        private const val BACKGROUND_LIGHT = 0xFFF4F4F4.toInt()
        private const val PANEL_DARK = 0xFF151619.toInt()
        private const val PANEL_LIGHT = 0xFFFFFFFF.toInt()
        private const val STROKE_DARK = 0xFF292D32.toInt()
        private const val STROKE_LIGHT = 0xFFE0E2E5.toInt()
        private const val FOREGROUND_DARK = 0xFFF5F5F5.toInt()
        private const val FOREGROUND_LIGHT = 0xFF17191C.toInt()
        private const val MUTED_DARK = 0xFF989EA8.toInt()
        private const val MUTED_LIGHT = 0xFF656B74.toInt()
        private const val RED = 0xFFE62B22.toInt()
        private const val RED_DARK = 0xFF831811.toInt()
        private const val RED_LIGHT = 0xFFFF5C52.toInt()
        private const val BLUE = RED
        private const val GREEN = 0xFF31D18B.toInt()
        private const val SHEET_BACKGROUND = 0xFFEAF7FA.toInt()
        private const val SHEET_FOREGROUND = 0xFF17191C.toInt()
        private const val SHEET_MUTED = 0xFF61717C.toInt()
        private const val SHEET_STROKE = 0xFFD7E8EC.toInt()
    }
}

package com.redjoker.vpn

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.net.URL
import java.text.DecimalFormat
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlin.math.max

class MainActivity : Activity() {
    private val preferences by lazy { getSharedPreferences("app_settings", MODE_PRIVATE) }
    private lateinit var logStore: LogStore
    private lateinit var usageStore: UsageStore
    private lateinit var configStore: ServerConfigStore
    private lateinit var secureKeyStore: SecureKeyStore
    private lateinit var controller: VpnController
    private val mainHandler = Handler(Looper.getMainLooper())

    private var connectionState = ConnectionState.DISCONNECTED
    private var connectionMessage = "Choose a server and configure its WireGuard details"
    private var activeServer = ""
    private var selectedServer = "South Africa"
    private var selectedTab = TAB_HOME
    private var usagePeriodDays: Int? = 1
    private var darkMode = true
    private var receivedBytes = 0L
    private var sentBytes = 0L
    private var pingMillis: Long? = null
    private var publicIp: String? = null
    private var downloadSpeed = 0.0
    private var uploadSpeed = 0.0
    private var previousRx = 0L
    private var previousTx = 0L
    private var previousSampleAt = 0L
    private var retryCount = 0
    private var autoReconnectInProgress = false
    private var pendingServer = ""

    private var homeStatus: TextView? = null
    private var homeSubStatus: TextView? = null
    private var homePing: TextView? = null
    private var homeDownload: TextView? = null
    private var homeUpload: TextView? = null
    private var homeIp: TextView? = null
    private var powerButton: TextView? = null
    private var usageReceived: TextView? = null
    private var usageSent: TextView? = null
    private var usageDownloadSpeed: TextView? = null
    private var usageUploadSpeed: TextView? = null
    private var graphView: UsageGraphView? = null
    private var configEndpoint: EditText? = null
    private var configPublicKey: EditText? = null
    private var configAllowedIps: EditText? = null
    private var configDns: EditText? = null
    private var configClientAddress: EditText? = null
    private var dataLimitInput: EditText? = null
    private var validThroughInput: EditText? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logStore = LogStore(this)
        usageStore = UsageStore(this)
        configStore = ServerConfigStore(this)
        secureKeyStore = SecureKeyStore(this)
        controller = VpnController(this, ::onConnectionUpdate)
        darkMode = preferences.getBoolean(KEY_DARK_MODE, true)
        selectedServer = preferences.getString(KEY_SERVER, SERVERS.first()) ?: SERVERS.first()
        selectedTab = savedInstanceState?.getInt(STATE_TAB) ?: TAB_HOME
        deviceId()
        secureKeyStore.keyPair()
        render()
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
        startTunnel(pendingServer)
    }

    private fun onConnectionUpdate(snapshot: ConnectionSnapshot) {
        val oldState = connectionState
        val oldIp = publicIp
        connectionState = snapshot.state
        connectionMessage = snapshot.message
        receivedBytes = snapshot.receivedBytes
        sentBytes = snapshot.sentBytes
        pingMillis = snapshot.pingMillis
        publicIp = snapshot.publicIp
        activeServer = if (snapshot.state == ConnectionState.CONNECTED) {
            snapshot.message.removePrefix("Connected to ")
        } else {
            ""
        }
        if (snapshot.state == ConnectionState.CONNECTED) {
            val ping = snapshot.pingMillis
            if (ping == null) {
                preferences.edit().remove(pingKey(activeServer)).apply()
            } else {
                preferences.edit().putLong(pingKey(activeServer), ping).apply()
            }
        }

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
            usageStore.recordCounters(snapshot.receivedBytes, snapshot.sentBytes)
        } else {
            previousSampleAt = 0
            downloadSpeed = 0.0
            uploadSpeed = 0.0
        }

        if (oldState != snapshot.state) {
            logStore.add(
                when (snapshot.state) {
                    ConnectionState.CONNECTING -> "Starting WireGuard tunnel for $selectedServer"
                    ConnectionState.CONNECTED -> "WireGuard handshake verified for $activeServer"
                    ConnectionState.DISCONNECTED -> "WireGuard tunnel disconnected"
                    ConnectionState.FAILED -> "Connection failed: ${snapshot.message}"
                }
            )
        }

        updateLiveViews()
        if (oldState != snapshot.state || oldIp != publicIp) render()

        if (snapshot.state == ConnectionState.FAILED && preferences.getBoolean(KEY_AUTO_RECONNECT, false)) {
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
            connectionState == ConnectionState.CONNECTED && publicIp != null -> "Public IP  $publicIp"
            connectionState == ConnectionState.CONNECTED -> "Connected to $activeServer"
            connectionState == ConnectionState.CONNECTING -> "Creating encrypted tunnel…"
            else -> connectionMessage
        }
        powerButton?.text = when (connectionState) {
            ConnectionState.CONNECTING -> "CANCEL"
            ConnectionState.CONNECTED -> "DISCONNECT"
            else -> "CONNECT"
        }
        homePing?.text = pingMillis?.let { "$it ms" } ?: "—"
        homeDownload?.text = formatSpeed(downloadSpeed)
        homeUpload?.text = formatSpeed(uploadSpeed)
        homeIp?.text = publicIp ?: "Looking up address…"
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
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(22))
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
        homeIp = null
        powerButton = null
        usageReceived = null
        usageSent = null
        usageDownloadSpeed = null
        usageUploadSpeed = null
        graphView = null
        configEndpoint = null
        configPublicKey = null
        configAllowedIps = null
        configDns = null
        configClientAddress = null
        dataLimitInput = null
        validThroughInput = null
    }

    private fun renderHome(body: LinearLayout) {
        body.addView(brandHeader())
        body.addView(spacer(18))

        body.addView(card().apply {
            addView(text("NOTICE", 11f, RED, true))
            addView(text(
                "Choose a configured server to start. Your connection is only protected after a real WireGuard handshake.",
                13f,
                foreground()
            ), topMargin(8))
        })
        body.addView(spacer(22))

        val power = FrameLayout(this).apply {
            foregroundGravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener { onPowerPressed() }
        }
        val powerSize = dp(186)
        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    if (connectionState == ConnectionState.CONNECTED) 0xFF174E39.toInt() else 0xFF391310.toInt(),
                    color(PANEL_DARK, PANEL_LIGHT)
                )
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(3), if (connectionState == ConnectionState.CONNECTED) GREEN else RED)
            }
            elevation = dp(12).toFloat()
        }
        center.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_round_logo)
            contentDescription = "RJ Joker VPN logo"
        }, LinearLayout.LayoutParams(dp(54), dp(54)))
        powerButton = text(
            when (connectionState) {
                ConnectionState.CONNECTING -> "CANCEL"
                ConnectionState.CONNECTED -> "DISCONNECT"
                else -> "CONNECT"
            },
            12f,
            foreground(),
            true
        ).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), 0)
        }
        center.addView(powerButton)
        val centerParams = FrameLayout.LayoutParams(powerSize, powerSize, Gravity.CENTER)
        power.addView(center, centerParams)
        body.addView(power, LinearLayout.LayoutParams(MATCH, powerSize + dp(18)))

        homeStatus = text("", 25f, foreground(), true).apply { gravity = Gravity.CENTER }
        body.addView(homeStatus, topMargin(8))
        homeSubStatus = text("", 13f, muted()).apply {
            gravity = Gravity.CENTER
            maxLines = 2
        }
        body.addView(homeSubStatus, topMargin(5))
        body.addView(spacer(20))

        val server = card().apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { showServerPicker() }
        }
        val serverRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        serverRow.addView(brandMark(), LinearLayout.LayoutParams(dp(42), dp(42)))
        val serverText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        serverText.addView(text("SELECT SERVER", 10f, muted(), true))
        serverText.addView(text(selectedServer, 17f, foreground(), true), topMargin(4))
        serverRow.addView(serverText, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
            leftMargin = dp(12)
        })
        serverRow.addView(text("CHANGE  ›", 11f, RED, true))
        server.addView(serverRow)
        body.addView(server)

        body.addView(spacer(15))
        val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "PING" to run { homePing = text("—", 17f, foreground(), true); homePing!! },
            "DOWNLOAD" to run { homeDownload = text("0 B/s", 15f, foreground(), true); homeDownload!! },
            "UPLOAD" to run { homeUpload = text("0 B/s", 15f, foreground(), true); homeUpload!! }
        ).forEachIndexed { index, (label, value) ->
            val stat = card().apply {
                addView(text(label, 9f, muted(), true))
                addView(value, topMargin(8))
            }
            stats.addView(stat, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                if (index > 0) leftMargin = dp(8)
            })
        }
        body.addView(stats)

        if (connectionState == ConnectionState.CONNECTED) {
            body.addView(spacer(16))
            body.addView(card().apply {
                addView(text("PUBLIC IP", 10f, muted(), true))
                homeIp = text(publicIp ?: "Looking up address…", 16f, foreground(), true)
                addView(homeIp, topMargin(7))
            })
            body.addView(spacer(12))
            addPublicKeyCard(body)
        }
    }

    private fun renderUsage(body: LinearLayout) {
        body.addView(pageHeader("Usage", "Your saved WireGuard traffic totals"))
        body.addView(card().apply {
            addView(text("DATA LIMIT", 10f, muted(), true))
            dataLimitInput = input(preferences.getString(KEY_DATA_LIMIT, "Unlimited") ?: "Unlimited")
            dataLimitInput?.hint = "For example: 100 GB"
            addView(dataLimitInput)
            addView(
                text("The app tracks usage locally; it does not enforce a server-side quota.", 11f, muted()),
                topMargin(5)
            )
            addView(text("VALID THROUGH", 10f, muted(), true), topMargin(14))
            validThroughInput = input(preferences.getString(KEY_VALID_THROUGH, "Not set") ?: "Not set")
            validThroughInput?.hint = "For example: 2027-12-31"
            addView(validThroughInput)
            addView(text("DEVICES", 10f, muted(), true), topMargin(14))
            addView(text("1 device · this installation", 15f, foreground(), true), topMargin(5))
        })

        body.addView(spacer(14))
        val totals = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val receivedCard = card().apply {
            addView(text("DOWNLOAD", 10f, muted(), true))
            usageReceived = text("0 B", 21f, foreground(), true)
            addView(usageReceived, topMargin(8))
            addView(text("RECEIVED", 9f, muted()), topMargin(4))
        }
        val sentCard = card().apply {
            addView(text("UPLOAD", 10f, muted(), true))
            usageSent = text("0 B", 21f, foreground(), true)
            addView(usageSent, topMargin(8))
            addView(text("SENT", 9f, muted()), topMargin(4))
        }
        totals.addView(receivedCard, LinearLayout.LayoutParams(0, WRAP, 1f))
        totals.addView(sentCard, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(10) })
        body.addView(totals)

        body.addView(spacer(12))
        val speedCards = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val downCard = card().apply {
            addView(text("LIVE DOWNLOAD", 9f, muted(), true))
            usageDownloadSpeed = text("0 B/s", 16f, foreground(), true)
            addView(usageDownloadSpeed, topMargin(7))
        }
        val upCard = card().apply {
            addView(text("LIVE UPLOAD", 9f, muted(), true))
            usageUploadSpeed = text("0 B/s", 16f, foreground(), true)
            addView(usageUploadSpeed, topMargin(7))
        }
        speedCards.addView(downCard, LinearLayout.LayoutParams(0, WRAP, 1f))
        speedCards.addView(upCard, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(10) })
        body.addView(speedCards)

        body.addView(spacer(16))
        body.addView(periodPicker())
        body.addView(spacer(12))
        graphView = UsageGraphView(this, usageStore, usagePeriodDays, darkMode)
        body.addView(graphView, LinearLayout.LayoutParams(MATCH, dp(155)))
        body.addView(spacer(10))
        body.addView(actionButton("Save usage details", true) {
            preferences.edit()
                .putString(KEY_DATA_LIMIT, dataLimitInput?.text?.toString()?.trim().orEmpty())
                .putString(KEY_VALID_THROUGH, validThroughInput?.text?.toString()?.trim().orEmpty())
                .apply()
            logStore.add("Usage details saved")
            toast("Usage details saved")
        })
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
        body.addView(pageHeader("Logs", "Connection events saved on this device"))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(actionButton("Copy", false) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RED JOKER VPN logs", logStore.entries().joinToString("\n")))
            toast("Logs copied")
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        actions.addView(actionButton("Clear", false) {
            logStore.clear()
            logStore.add("Logs cleared")
            render()
        }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(10) })
        body.addView(actions)
        body.addView(spacer(14))
        val events = logStore.entries().asReversed()
        if (events.isEmpty()) {
            body.addView(card().apply { addView(text("No events recorded yet.", 14f, muted())) })
        } else {
            events.forEachIndexed { index, event ->
                body.addView(card().apply {
                    addView(text(event, 13f, foreground()))
                })
                if (index != events.lastIndex) body.addView(spacer(8))
            }
        }
    }

    private fun renderSettings(body: LinearLayout) {
        body.addView(brandHeader())
        body.addView(text("Settings", 27f, foreground(), true), topMargin(18))
        body.addView(text("Manage your app and WireGuard server", 13f, muted()), topMargin(5))
        body.addView(spacer(17))

        body.addView(actionButton("Log in", false) {
            alert("Login", "Account login needs a RED JOKER authentication service. No account backend is configured in this app.")
        })
        body.addView(spacer(12))

        body.addView(card().apply {
            addView(text("DEVICE ID", 10f, muted(), true))
            addView(text(deviceId(), 15f, foreground(), true), topMargin(7))
            addView(actionButton("Copy device ID", false) { copyText("Device ID", deviceId()) }, topMargin(10))
            addView(text("WIREGUARD PUBLIC KEY", 10f, muted(), true), topMargin(14))
            addView(text(secureKeyStore.publicKey(), 12f, foreground()), topMargin(7))
            addView(actionButton("Copy public key", false) {
                copyText("WireGuard public key", secureKeyStore.publicKey())
            }, topMargin(10))
        })

        body.addView(spacer(12))
        body.addView(card().apply {
            addView(text("APPEARANCE", 10f, muted(), true))
            addView(switchRow("Dark theme", "Use the red and black appearance", darkMode) { enabled ->
                darkMode = enabled
                preferences.edit().putBoolean(KEY_DARK_MODE, enabled).apply()
                render()
            })
            addView(text("LANGUAGE", 10f, muted(), true), topMargin(12))
            addView(languageSpinner())
        })

        body.addView(spacer(12))
        body.addView(card().apply {
            addView(text("CONNECTION", 10f, muted(), true))
            addView(switchRow(
                "Auto-reconnect",
                "Retry after an unexpected tunnel failure",
                preferences.getBoolean(KEY_AUTO_RECONNECT, false)
            ) { enabled ->
                preferences.edit().putBoolean(KEY_AUTO_RECONNECT, enabled).apply()
            })
            addView(text("Reconnect retries", 12f, muted()), topMargin(10))
            val retryField = input(preferences.getInt(KEY_RETRIES, 3).toString()).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                hint = "1–10"
                setOnFocusChangeListener { _, hasFocus ->
                    if (!hasFocus) saveRetryLimit(this.text.toString())
                }
            }
            addView(retryField)
            addView(
                text("Server ping uses ICMP; some servers block it, so no result may be shown.", 11f, muted()),
                topMargin(7)
            )
        })

        body.addView(spacer(12))
        body.addView(serverConfigCard())

        body.addView(spacer(12))
        body.addView(actionButton("Run speed test", true) { runSpeedTest() })
        body.addView(spacer(12))
        body.addView(actionButton("About RED JOKER VPN", false) {
            alert(
                "RJ JOKER VPN",
                "Version 1.0\nWireGuard client powered by the WireGuard Android tunnel library.\n\nThis app is a client. It does not provide VPN servers or account service."
            )
        })
    }

    private fun serverConfigCard(): View {
        val config = configStore.configFor(selectedServer)
        val container = card()
        container.addView(text("SERVER CONFIG · $selectedServer", 10f, RED, true))
        container.addView(text("Use details from a WireGuard server you control or are authorized to use.", 11f, muted()), topMargin(7))
        configEndpoint = settingInput(container, "Endpoint", config.endpoint, "vpn.example.com:51820")
        configPublicKey = settingInput(container, "Server public key", config.serverPublicKey, "Base64 WireGuard key")
        configAllowedIps = settingInput(container, "Allowed IPs", config.allowedIps, "0.0.0.0/0, ::/0")
        configDns = settingInput(container, "DNS", config.dns, "1.1.1.1")
        configClientAddress = settingInput(container, "Client tunnel address", config.clientAddress, "10.66.0.2/32")
        container.addView(actionButton("Save server configuration", true) {
            val newConfig = ServerConfig(
                endpoint = configEndpoint?.text?.toString().orEmpty(),
                serverPublicKey = configPublicKey?.text?.toString().orEmpty(),
                allowedIps = configAllowedIps?.text?.toString().orEmpty(),
                dns = configDns?.text?.toString().orEmpty(),
                clientAddress = configClientAddress?.text?.toString().orEmpty()
            )
            configStore.save(selectedServer, newConfig)
            logStore.add("WireGuard configuration saved for $selectedServer")
            toast("Server configuration saved")
        }, topMargin(12))
        return container
    }

    private fun settingInput(parent: LinearLayout, label: String, value: String, hint: String): EditText {
        parent.addView(text(label, 11f, muted()), topMargin(11))
        val field = input(value).apply { this.hint = hint }
        parent.addView(field, topMargin(5))
        return field
    }

    private fun languageSpinner(): Spinner {
        val languages = listOf("English", "Español", "Français")
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, languages)
            setSelection(preferences.getInt(KEY_LANGUAGE, 0).coerceIn(languages.indices))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    preferences.edit().putInt(KEY_LANGUAGE, position).apply()
                }
            }
        }
        return spinner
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

    private fun addPublicKeyCard(body: LinearLayout) {
        body.addView(card().apply {
            addView(text("WIREGUARD PUBLIC KEY", 10f, muted(), true))
            addView(text(secureKeyStore.publicKey(), 12f, foreground()), topMargin(7))
            addView(actionButton("Copy public key", false) {
                copyText("WireGuard public key", secureKeyStore.publicKey())
            }, topMargin(10))
        })
    }

    private fun brandHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(brandMark(), LinearLayout.LayoutParams(dp(52), dp(52)))
        val names = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        names.addView(text("RJ JOKER VPN", 20f, foreground(), true))
        names.addView(text("PRIVATE NETWORK", 9f, muted(), true), topMargin(4))
        row.addView(names, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(12) })
        return row
    }

    private fun brandMark(): View = ImageView(this).apply {
        setImageResource(R.drawable.ic_round_logo)
        contentDescription = "RJ JOKER VPN logo"
    }

    private fun showServerPicker() {
        val rows = SERVERS.map { name ->
            val configured = configStore.configFor(name).endpoint.isNotBlank()
            val ping = preferences.getLong(pingKey(name), -1L)
            "$name    ${if (!configured) "Configure endpoint" else if (ping >= 0) "Ping $ping ms" else "Ping —"}"
        }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Select server")
            .setItems(rows) { _, index ->
                selectedServer = SERVERS[index]
                preferences.edit().putString(KEY_SERVER, selectedServer).apply()
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun onPowerPressed() {
        when (connectionState) {
            ConnectionState.CONNECTED, ConnectionState.CONNECTING -> {
                retryCount = 0
                controller.disconnect()
            }
            else -> {
                try {
                    configStore.buildWireGuardConfig(selectedServer, secureKeyStore.keyPair())
                    pendingServer = selectedServer
                    retryCount = 0
                    val permission = VpnService.prepare(this)
                    if (permission == null) startTunnel(pendingServer)
                    else startActivityForResult(permission, REQUEST_VPN_PERMISSION)
                } catch (exception: Exception) {
                    failConnection(exception.message ?: "Invalid server configuration")
                }
            }
        }
    }

    private fun startTunnel(server: String) {
        try {
            val config = configStore.buildWireGuardConfig(server, secureKeyStore.keyPair())
            controller.connect(config, server, HANDSHAKE_TIMEOUT_SECONDS)
        } catch (exception: Exception) {
            failConnection(exception.message ?: "Invalid server configuration")
        }
    }

    private fun scheduleReconnect() {
        if (autoReconnectInProgress || retryCount >= retryLimit()) return
        autoReconnectInProgress = true
        retryCount++
        val attempt = retryCount
        logStore.add("Auto-reconnect attempt $attempt of ${retryLimit()} in 3 seconds")
        mainHandler.postDelayed({
            autoReconnectInProgress = false
            if (preferences.getBoolean(KEY_AUTO_RECONNECT, false) &&
                connectionState == ConnectionState.FAILED
            ) {
                startTunnel(selectedServer)
            }
        }, 3_000L)
    }

    private fun retryLimit(): Int = preferences.getInt(KEY_RETRIES, 3).coerceIn(1, 10)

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
            toast("Connect to a WireGuard server before testing speed")
            return
        }
        toast("Testing download speed through the VPN…")
        Thread({
            var connection: HttpsURLConnection? = null
            try {
                connection = URL(SPEED_TEST_URL).openConnection() as HttpsURLConnection
                connection.connectTimeout = 5_000
                connection.readTimeout = 10_000
                connection.setRequestProperty("Range", "bytes=0-999999")
                val start = System.nanoTime()
                val bytes = connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    var count: Int
                    while (input.read(buffer).also { count = it } >= 0 && total < SPEED_TEST_MAX_BYTES) {
                        total += count
                    }
                    total
                }
                val seconds = ((System.nanoTime() - start).coerceAtLeast(1)) / 1_000_000_000.0
                val mbps = bytes * 8 / seconds / 1_000_000.0
                runOnUiThread {
                    logStore.add("VPN speed test completed: ${DecimalFormat("#0.00").format(mbps)} Mbps download")
                    alert("Speed test", "Measured download: ${DecimalFormat("#0.00").format(mbps)} Mbps\nData transferred: ${formatBytes(bytes)}")
                }
            } catch (exception: Exception) {
                runOnUiThread {
                    logStore.add("Speed test failed: ${exception.message ?: "network error"}")
                    alert("Speed test failed", exception.message ?: "Could not complete the download test.")
                }
            } finally {
                connection?.disconnect()
            }
        }, "red-joker-speed-test").start()
    }

    private fun pageHeader(title: String, subtitle: String): View {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(brandHeader())
        column.addView(text(title, 25f, foreground(), true), topMargin(17))
        column.addView(text(subtitle, 12f, muted()), topMargin(5))
        column.addView(spacer(17))
        return column
    }

    private fun renderNavigation(): View {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(12))
            setBackgroundColor(color(PANEL_DARK, PANEL_LIGHT))
        }
        listOf(
            TAB_HOME to "Home",
            TAB_USAGE to "Usage",
            TAB_LOGS to "Logs",
            TAB_SETTINGS to "Settings"
        ).forEach { (tab, label) ->
            val item = TextView(this).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                setTypeface(null, if (selectedTab == tab) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selectedTab == tab) RED else muted())
                setPadding(dp(3), dp(9), dp(3), dp(9))
                isClickable = true
                isFocusable = true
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
        setPadding(dp(16), dp(15), dp(16), dp(15))
        background = rounded(color(PANEL_DARK, PANEL_LIGHT), 17f, color(STROKE_DARK, STROKE_LIGHT))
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

    private fun color(dark: Int, light: Int): Int = if (darkMode) dark else light
    private fun foreground(): Int = color(FOREGROUND_DARK, FOREGROUND_LIGHT)
    private fun muted(): Int = color(MUTED_DARK, MUTED_LIGHT)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    private inner class UsageGraphView(
        context: Context,
        private val store: UsageStore,
        private val periodDays: Int?,
        private val dark: Boolean
    ) : View(context) {
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = RED
            strokeWidth = dp(2).toFloat()
            style = Paint.Style.STROKE
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0x4433CC99 else 0x44F04438
            style = Paint.Style.FILL
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xFF30343A.toInt() else 0xFFE2E4E7.toInt()
            strokeWidth = dp(1).toFloat()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val graphWidth = width.toFloat()
            val graphHeight = height.toFloat()
            val values = store.graph(periodDays).map { (it.received + it.sent).toFloat() }
            val maxValue = max(values.maxOrNull() ?: 0f, 1f)
            val path = Path()
            values.forEachIndexed { index, value ->
                val x = if (values.size <= 1) 0f else graphWidth * index / (values.size - 1)
                val y = graphHeight - graphHeight * (value / maxValue)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawLine(0f, graphHeight - 1, graphWidth, graphHeight - 1, gridPaint)
            canvas.drawLine(0f, graphHeight * .5f, graphWidth, graphHeight * .5f, gridPaint)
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
        private const val KEY_DARK_MODE = "dark_mode"
        private const val KEY_SERVER = "selected_server"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_RETRIES = "retries"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_DATA_LIMIT = "data_limit"
        private const val KEY_VALID_THROUGH = "valid_through"
        private const val HANDSHAKE_TIMEOUT_SECONDS = 30
        private const val SPEED_TEST_URL = "https://speed.cloudflare.com/__down?bytes=1000000"
        private const val SPEED_TEST_MAX_BYTES = 1_000_000L

        private const val TAB_HOME = 0
        private const val TAB_USAGE = 1
        private const val TAB_LOGS = 2
        private const val TAB_SETTINGS = 3
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        private val SERVERS = listOf("South Africa", "Germany", "Netherlands", "USA", "UK")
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
        private const val GREEN = 0xFF31D18B.toInt()

        private fun pingKey(server: String): String = "ping_${server.lowercase(Locale.ROOT).replace(' ', '_')}"
    }
}

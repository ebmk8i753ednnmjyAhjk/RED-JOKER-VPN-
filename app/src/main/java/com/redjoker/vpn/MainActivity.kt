package com.redjoker.vpn

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.DecimalFormat
import java.util.Locale
import java.util.UUID

class MainActivity : Activity() {
    private val preferences by lazy { getSharedPreferences("app_settings", MODE_PRIVATE) }
    private lateinit var logStore: LogStore
    private lateinit var controller: VpnController

    private var connectionState = ConnectionState.FAILED
    private var connectionMessage = "Import a WireGuard profile to connect"
    private var configUri: Uri? = null
    private var configName: String? = null
    private var loadedConfig: Config? = null
    private var pendingConfig: Config? = null
    private var selectedTab = TAB_HOME
    private var darkMode = true
    private var receivedBytes = 0L
    private var sentBytes = 0L
    private var rxValue: TextView? = null
    private var txValue: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logStore = LogStore(this)
        controller = VpnController(this, ::onConnectionUpdate)
        darkMode = preferences.getBoolean(KEY_DARK_MODE, true)
        configUri = preferences.getString(KEY_CONFIG_URI, null)?.let(Uri::parse)
        configName = preferences.getString(KEY_CONFIG_NAME, null)
        deviceId()
        render()
    }

    @Deprecated("Uses the platform activity-result API for compatibility without extra libraries")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_CONFIG -> {
                if (resultCode == RESULT_OK) {
                    val uri = data?.data
                    if (uri != null) importConfig(uri)
                }
            }
            REQUEST_VPN_PERMISSION -> {
                val config = pendingConfig
                pendingConfig = null
                if (resultCode == RESULT_OK && config != null) {
                    controller.connect(config)
                } else {
                    failConnection("VPN permission was not granted")
                }
            }
        }
    }

    private fun onConnectionUpdate(snapshot: ConnectionSnapshot) {
        val stateChanged = snapshot.state != connectionState || snapshot.message != connectionMessage
        if (stateChanged) {
            val logMessage = when (snapshot.state) {
                ConnectionState.CONNECTING -> "Starting WireGuard tunnel"
                ConnectionState.CONNECTED -> "WireGuard handshake verified"
                ConnectionState.DISCONNECTED -> "Tunnel disconnected"
                ConnectionState.FAILED -> "Connection failed: ${snapshot.message}"
            }
            logStore.add(logMessage)
        }
        connectionState = snapshot.state
        connectionMessage = snapshot.message
        receivedBytes = snapshot.receivedBytes
        sentBytes = snapshot.sentBytes
        if (selectedTab == TAB_USAGE) {
            rxValue?.text = formatBytes(receivedBytes)
            txValue?.text = formatBytes(sentBytes)
        }
        if (stateChanged) render()
    }

    private fun importConfig(uri: Uri) {
        try {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Some document providers do not support persistable permissions.
            }

            val config = contentResolver.openInputStream(uri)?.use { stream ->
                Config.parse(BufferedReader(InputStreamReader(stream, Charsets.UTF_8)))
            } ?: throw IllegalArgumentException("Could not open the selected profile")
            if (config.peers.isEmpty()) {
                throw IllegalArgumentException("The profile has no WireGuard peers")
            }

            configUri = uri
            configName = displayName(uri)
            loadedConfig = config
            preferences.edit()
                .putString(KEY_CONFIG_URI, uri.toString())
                .putString(KEY_CONFIG_NAME, configName)
                .apply()
            logStore.add("WireGuard profile imported")
            connectionState = ConnectionState.DISCONNECTED
            connectionMessage = "Profile ready"
            render()
            Toast.makeText(this, "WireGuard profile imported", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            failConnection("Could not read a valid WireGuard profile")
        }
    }

    private fun displayName(uri: Uri): String {
        return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                } else {
                    null
                }
            }
            ?.takeIf(String::isNotBlank)
            ?: "WireGuard profile"
    }

    private fun chooseConfig() {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        startActivityForResult(picker, REQUEST_CONFIG)
    }

    private fun onConnectPressed() {
        if (connectionState == ConnectionState.CONNECTED ||
            connectionState == ConnectionState.CONNECTING
        ) {
            controller.disconnect()
            return
        }
        val uri = configUri
        if (uri == null) {
            failConnection("Import a WireGuard profile before connecting")
            return
        }
        val existingConfig = loadedConfig
        if (existingConfig != null) {
            requestVpnPermission(existingConfig)
            return
        }

        connectionState = ConnectionState.CONNECTING
        connectionMessage = "Loading WireGuard profile"
        render()
        Thread({
            try {
                val config = contentResolver.openInputStream(uri)?.use { stream ->
                    Config.parse(BufferedReader(InputStreamReader(stream, Charsets.UTF_8)))
                } ?: throw IllegalArgumentException("The imported profile is no longer available")
                if (config.peers.isEmpty()) {
                    throw IllegalArgumentException("The profile has no WireGuard peers")
                }
                runOnUiThread {
                    loadedConfig = config
                    requestVpnPermission(config)
                }
            } catch (_: Exception) {
                runOnUiThread {
                    failConnection("Could not read a valid WireGuard profile")
                }
            }
        }, "red-joker-config-loader").start()
    }

    private fun requestVpnPermission(config: Config) {
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent == null) {
            controller.connect(config)
        } else {
            pendingConfig = config
            startActivityForResult(permissionIntent, REQUEST_VPN_PERMISSION)
        }
    }

    private fun failConnection(message: String) {
        connectionState = ConnectionState.FAILED
        connectionMessage = message
        logStore.add("Connection failed: $message")
        render()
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

    private fun render() {
        rxValue = null
        txValue = null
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
            setPadding(dp(22), dp(22), dp(22), dp(20))
        }
        when (selectedTab) {
            TAB_HOME -> renderHome(body)
            TAB_USAGE -> renderUsage(body)
            TAB_LOGS -> renderLogs(body)
            else -> renderSettings(body)
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        root.addView(renderNavigation(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        setContentView(root)
    }

    private fun renderHome(body: LinearLayout) {
        body.addView(text("RED JOKER", 25f, foreground(), true))
        body.addView(text("PRIVATE NETWORK", 11f, muted(), true), topMargin(4))
        body.addView(spacer(22))

        val statusCard = card()
        val statusRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
        }
        val stateDot = View(this).apply {
            background = rounded(if (connectionState == ConnectionState.CONNECTED) GREEN else RED, 10f)
        }
        statusRow.addView(stateDot, LinearLayout.LayoutParams(dp(10), dp(10)))
        val stateContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val heading = when (connectionState) {
            ConnectionState.CONNECTED -> "Connected"
            ConnectionState.CONNECTING -> "Connecting..."
            ConnectionState.DISCONNECTED, ConnectionState.FAILED -> "Connection failed"
        }
        stateContent.addView(text(heading, 20f, foreground(), true))
        stateContent.addView(text(connectionMessage, 13f, muted()), topMargin(6))
        statusRow.addView(stateContent, LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = dp(14)
        })
        if (connectionState == ConnectionState.CONNECTED) {
            statusRow.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_key)
                contentDescription = "VPN key: tunnel connected"
            }, LinearLayout.LayoutParams(dp(28), dp(28)))
        }
        statusCard.addView(statusRow)
        statusCard.addView(spacer(22))
        statusCard.addView(actionButton(
            when (connectionState) {
                ConnectionState.CONNECTED -> "Disconnect"
                ConnectionState.CONNECTING -> "Cancel connection"
                else -> "Connect"
            },
            primary = connectionState != ConnectionState.CONNECTED
        ) { onConnectPressed() })
        body.addView(statusCard)

        body.addView(spacer(18))
        val profileCard = card()
        profileCard.addView(text("WIREGUARD PROFILE", 11f, muted(), true))
        profileCard.addView(text(configName ?: "No profile imported", 16f, foreground(), true), topMargin(8))
        profileCard.addView(text(
            if (configUri == null) "Import a .conf file to configure your connection."
            else "Profile stays on this device; private keys are not uploaded.",
            13f,
            muted()
        ), topMargin(6))
        profileCard.addView(spacer(14))
        profileCard.addView(actionButton("Import profile", primary = false) { chooseConfig() })
        body.addView(profileCard)

        body.addView(spacer(18))
        val deviceCard = card()
        deviceCard.addView(text("DEVICE ID", 11f, muted(), true))
        deviceCard.addView(text(deviceId(), 18f, foreground(), true), topMargin(8))
        deviceCard.addView(text("Random app ID · not a hardware identifier", 12f, muted()), topMargin(5))
        body.addView(deviceCard)
    }

    private fun renderUsage(body: LinearLayout) {
        pageHeader(body, "Usage", "Traffic measured by the active WireGuard tunnel.")
        val rxCard = card()
        rxCard.addView(text("RECEIVED", 11f, muted(), true))
        rxValue = text(formatBytes(receivedBytes), 26f, foreground(), true)
        rxCard.addView(rxValue)
        body.addView(rxCard)

        body.addView(spacer(14))
        val txCard = card()
        txCard.addView(text("SENT", 11f, muted(), true))
        txValue = text(formatBytes(sentBytes), 26f, foreground(), true)
        txCard.addView(txValue)
        body.addView(txCard)

        body.addView(spacer(16))
        body.addView(text(
            "Counters come directly from WireGuard and reset when the tunnel session ends.",
            13f,
            muted()
        ))
    }

    private fun renderLogs(body: LinearLayout) {
        pageHeader(body, "Logs", "Recent connection events stored on this device.")
        val entries = logStore.entries().asReversed()
        if (entries.isEmpty()) {
            body.addView(card().apply {
                addView(text("No events yet", 16f, foreground(), true))
                addView(text("Connection attempts and profile imports will appear here.", 13f, muted()), topMargin(7))
            })
        } else {
            entries.forEachIndexed { index, entry ->
                val eventCard = card().apply {
                    addView(text(entry, 13f, foreground()))
                }
                body.addView(eventCard)
                if (index != entries.lastIndex) body.addView(spacer(9))
            }
        }
        body.addView(spacer(18))
        body.addView(actionButton("Clear logs", primary = false) {
            logStore.clear()
            render()
        })
    }

    private fun renderSettings(body: LinearLayout) {
        pageHeader(body, "Settings", "Your RED JOKER VPN preferences.")

        val appearance = card()
        appearance.addView(text("APPEARANCE", 11f, muted(), true))
        val themeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val themeText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        themeText.addView(text("Dark mode", 16f, foreground(), true))
        themeText.addView(text("Use the RED JOKER dark theme", 12f, muted()), topMargin(5))
        themeRow.addView(themeText, LinearLayout.LayoutParams(0, -2, 1f))
        themeRow.addView(Switch(this).apply {
            isChecked = darkMode
            setOnCheckedChangeListener { _, enabled ->
                darkMode = enabled
                preferences.edit().putBoolean(KEY_DARK_MODE, enabled).apply()
                render()
            }
        })
        appearance.addView(themeRow)
        body.addView(appearance)

        body.addView(spacer(14))
        val profile = card()
        profile.addView(text("VPN PROFILE", 11f, muted(), true))
        profile.addView(text(configName ?: "No profile imported", 15f, foreground(), true), topMargin(8))
        profile.addView(spacer(12))
        profile.addView(actionButton("Choose WireGuard profile", primary = false) { chooseConfig() })
        body.addView(profile)

        body.addView(spacer(14))
        val idCard = card()
        idCard.addView(text("DEVICE ID", 11f, muted(), true))
        idCard.addView(text(deviceId(), 17f, foreground(), true), topMargin(8))
        idCard.addView(text("Generated locally and stored only in app preferences.", 12f, muted()), topMargin(5))
        body.addView(idCard)

        body.addView(spacer(14))
        body.addView(text("RED JOKER VPN · WireGuard client", 12f, muted(), false))
    }

    private fun renderNavigation(): View {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(9), dp(8), dp(12))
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
                textSize = 12f
                gravity = Gravity.CENTER
                setTypeface(null, if (selectedTab == tab) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selectedTab == tab) RED else muted())
                isClickable = true
                isFocusable = true
                setPadding(dp(4), dp(9), dp(4), dp(9))
                setOnClickListener {
                    selectedTab = tab
                    render()
                }
            }
            nav.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return nav
    }

    private fun pageHeader(body: LinearLayout, title: String, subtitle: String) {
        body.addView(text("RED JOKER", 11f, RED, true))
        body.addView(text(title, 28f, foreground(), true), topMargin(8))
        body.addView(text(subtitle, 14f, muted()), topMargin(6))
        body.addView(spacer(22))
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(17), dp(17), dp(17), dp(17))
        background = rounded(color(PANEL_DARK, PANEL_LIGHT), 18f, color(STROKE_DARK, STROKE_LIGHT))
    }

    private fun actionButton(label: String, primary: Boolean, action: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (primary) Color.WHITE else foreground())
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = rounded(
                if (primary) RED else color(PANEL_DARK, PANEL_LIGHT),
                12f,
                if (primary) RED else color(STROKE_DARK, STROKE_LIGHT)
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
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
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(margin)
        }

    private fun rounded(fill: Int, radius: Float, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius.toInt()).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unitIndex = -1
        do {
            value /= 1024.0
            unitIndex++
        } while (value >= 1024 && unitIndex < units.lastIndex)
        return "${DecimalFormat("#,##0.##").format(value)} ${units[unitIndex]}"
    }

    private fun color(dark: Int, light: Int): Int = if (darkMode) dark else light
    private fun foreground(): Int = color(FOREGROUND_DARK, FOREGROUND_LIGHT)
    private fun muted(): Int = color(MUTED_DARK, MUTED_LIGHT)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_CONFIG = 100
        private const val REQUEST_VPN_PERMISSION = 101
        private const val KEY_CONFIG_URI = "profile_uri"
        private const val KEY_CONFIG_NAME = "profile_name"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DARK_MODE = "dark_mode"

        private const val TAB_HOME = 0
        private const val TAB_USAGE = 1
        private const val TAB_LOGS = 2
        private const val TAB_SETTINGS = 3

        private const val BACKGROUND_DARK = 0xFF0B0C0E.toInt()
        private const val BACKGROUND_LIGHT = 0xFFF5F5F5.toInt()
        private const val PANEL_DARK = 0xFF141619.toInt()
        private const val PANEL_LIGHT = 0xFFFFFFFF.toInt()
        private const val STROKE_DARK = 0xFF292D32.toInt()
        private const val STROKE_LIGHT = 0xFFE0E2E5.toInt()
        private const val FOREGROUND_DARK = 0xFFF5F5F5.toInt()
        private const val FOREGROUND_LIGHT = 0xFF17191C.toInt()
        private const val MUTED_DARK = 0xFF989EA8.toInt()
        private const val MUTED_LIGHT = 0xFF656B74.toInt()
        private const val RED = 0xFFF04438.toInt()
        private const val GREEN = 0xFF31D18B.toInt()
    }
}

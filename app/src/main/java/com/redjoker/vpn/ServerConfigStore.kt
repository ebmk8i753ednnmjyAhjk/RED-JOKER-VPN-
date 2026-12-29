package com.redjoker.vpn

import android.content.Context
import com.wireguard.config.Config
import com.wireguard.crypto.KeyPair
import java.io.BufferedReader
import java.io.StringReader

data class ServerConfig(
    val endpoint: String,
    val serverPublicKey: String,
    val allowedIps: String,
    val dns: String,
    val clientAddress: String
)

class ServerConfigStore(context: Context) {
    private val preferences = context.getSharedPreferences("server_config", Context.MODE_PRIVATE)

    fun configFor(server: String): ServerConfig = ServerConfig(
        endpoint = get(server, "endpoint"),
        serverPublicKey = get(server, "public_key"),
        allowedIps = get(server, "allowed_ips").ifBlank { "0.0.0.0/0, ::/0" },
        dns = get(server, "dns").ifBlank { "1.1.1.1" },
        clientAddress = get(server, "client_address").ifBlank { "10.66.0.2/32" }
    )

    fun save(server: String, config: ServerConfig) {
        preferences.edit()
            .putString(key(server, "endpoint"), config.endpoint.trim())
            .putString(key(server, "public_key"), config.serverPublicKey.trim())
            .putString(key(server, "allowed_ips"), config.allowedIps.trim())
            .putString(key(server, "dns"), config.dns.trim())
            .putString(key(server, "client_address"), config.clientAddress.trim())
            .apply()
    }

    fun buildWireGuardConfig(server: String, identity: KeyPair): Config {
        val serverConfig = configFor(server)
        require(serverConfig.endpoint.isNotBlank()) { "Server endpoint is not configured" }
        require(serverConfig.serverPublicKey.isNotBlank()) { "Server public key is not configured" }
        require(serverConfig.clientAddress.isNotBlank()) { "Client address is not configured" }
        require(serverConfig.allowedIps.isNotBlank()) { "Allowed IPs are not configured" }

        val dnsLine = serverConfig.dns.takeIf(String::isNotBlank)?.let { "DNS = $it\n" }.orEmpty()
        val text = buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = ${identity.privateKey.toBase64()}")
            appendLine("Address = ${serverConfig.clientAddress}")
            append(dnsLine)
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = ${serverConfig.serverPublicKey}")
            appendLine("Endpoint = ${serverConfig.endpoint}")
            appendLine("AllowedIPs = ${serverConfig.allowedIps}")
            appendLine("PersistentKeepalive = 25")
        }
        val config = Config.parse(BufferedReader(StringReader(text)))
        require(config.peers.size == 1) { "The server configuration must have one peer" }
        return config
    }

    private fun get(server: String, field: String): String =
        preferences.getString(key(server, field), null).orEmpty()

    private fun key(server: String, field: String): String = "${server.lowercase()}_$field"
}

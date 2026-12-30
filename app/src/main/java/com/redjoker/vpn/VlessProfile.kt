package com.redjoker.vpn

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID

data class VlessProfile(
    val id: String,
    val name: String,
    val link: String,
    val host: String,
    val port: Int
)

data class VlessLink(
    val name: String,
    val host: String,
    val port: Int,
    val uuid: String,
    val path: String,
    val websocketHost: String?,
    val tls: Boolean,
    val serverName: String,
    val fingerprint: String?,
    val alpn: List<String>
)

object VlessLinkParser {
    fun parse(rawLink: String): VlessLink {
        val uri = try {
            URI(rawLink.trim())
        } catch (exception: Exception) {
            throw IllegalArgumentException("Invalid VLESS link: ${exception.message ?: "malformed URI"}")
        }
        require(uri.scheme.equals("vless", ignoreCase = true)) { "Link must start with vless://" }
        val uuid = uri.userInfo?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("VLESS link is missing its UUID")
        require(runCatching { UUID.fromString(uuid) }.isSuccess) { "VLESS UUID is invalid" }
        val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("VLESS link is missing a valid host")
        require(uri.port in 1..65535) { "VLESS link must include a valid port" }

        val query = parseQuery(uri.rawQuery.orEmpty())
        val network = query["type"] ?: "tcp"
        require(network.equals("ws", ignoreCase = true)) {
            "Only VLESS WebSocket links are supported"
        }
        val encryption = query["encryption"] ?: "none"
        require(encryption.equals("none", ignoreCase = true)) {
            "VLESS encryption must be none"
        }
        val security = query["security"] ?: "none"
        require(security.equals("tls", ignoreCase = true) || security.equals("none", ignoreCase = true)) {
            "Only TLS or non-TLS VLESS links are supported"
        }

        val fragment = uri.rawFragment?.let { decode(it.replace("+", "%2B")) }.orEmpty()
            .replace(Regex("\\s+"), " ")
            .trim()
        val websocketHost = query["host"]?.trim()?.takeIf(String::isNotEmpty)
        val path = query["path"]?.takeIf(String::isNotEmpty) ?: "/"
        require(path.startsWith("/")) { "WebSocket path must start with /" }

        return VlessLink(
            name = fragment.take(80).ifBlank { host },
            host = host,
            port = uri.port,
            uuid = uuid,
            path = path,
            websocketHost = websocketHost,
            tls = security.equals("tls", ignoreCase = true),
            serverName = (query["sni"]?.takeIf(String::isNotBlank) ?: host).trim(),
            fingerprint = query["fp"]?.trim()?.takeIf(String::isNotEmpty),
            alpn = query["alpn"]
                ?.split(',')
                ?.map(String::trim)
                ?.filter(String::isNotEmpty)
                .orEmpty()
        )
    }

    private fun parseQuery(rawQuery: String): Map<String, String> =
        rawQuery.split('&')
            .filter(String::isNotEmpty)
            .associate { entry ->
                val parts = entry.split('=', limit = 2)
                decode(parts[0]) to decode(parts.getOrElse(1) { "" })
            }

    private fun decode(value: String): String =
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
}

object XrayConfigBuilder {
    fun build(
        profile: VlessProfile,
        dnsServer: String,
        errorLogPath: String
    ): String {
        val link = VlessLinkParser.parse(profile.link)
        val tunSettings = JSONObject()
            .put("name", "redjoker0")
            .put("mtu", TUN_MTU)
            .put("gateway", JSONArray().put(IPV4_GATEWAY).put(IPV6_GATEWAY))
            .put("userLevel", 0)

        val inbound = JSONObject()
            .put("tag", "tun-in")
            .put("protocol", "tun")
            .put("settings", tunSettings)

        val user = JSONObject()
            .put("id", link.uuid)
            .put("encryption", "none")
            .put("level", 0)
        val server = JSONObject()
            .put("address", link.host)
            .put("port", link.port)
            .put("users", JSONArray().put(user))
        val outboundSettings = JSONObject().put("vnext", JSONArray().put(server))

        val websocketSettings = JSONObject().put("path", link.path)
        link.websocketHost?.let { host ->
            websocketSettings.put("headers", JSONObject().put("Host", host))
        }
        val streamSettings = JSONObject()
            .put("network", "ws")
            .put("security", if (link.tls) "tls" else "none")
            .put("wsSettings", websocketSettings)
        if (link.tls) {
            val tlsSettings = JSONObject().put("serverName", link.serverName)
            link.fingerprint?.let { tlsSettings.put("fingerprint", it) }
            if (link.alpn.isNotEmpty()) tlsSettings.put("alpn", JSONArray(link.alpn))
            streamSettings.put("tlsSettings", tlsSettings)
        }
        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vless")
            .put("settings", outboundSettings)
            .put("streamSettings", streamSettings)

        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning").put("error", errorLogPath))
            .put(
                "inbounds",
                JSONArray().put(inbound)
            )
            .put("outbounds", JSONArray().put(outbound))
            .put("stats", JSONObject())
            .put(
                "policy",
                JSONObject().put(
                    "levels",
                    JSONObject().put(
                        "0",
                        JSONObject()
                            .put("statsUserUplink", true)
                            .put("statsUserDownlink", true)
                    )
                )
            )

        val resolver = dnsServer.trim()
        if (resolver.isNotEmpty()) {
            config.put("dns", JSONObject().put("servers", JSONArray().put(resolver)))
            tunSettings.put("dns", JSONArray().put(resolver))
        }
        return config.toString()
    }

    private const val TUN_MTU = 1500
    private const val IPV4_GATEWAY = "10.111.0.1/30"
    private const val IPV6_GATEWAY = "fd00:111::1/126"
}

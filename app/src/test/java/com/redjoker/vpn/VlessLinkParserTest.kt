package com.redjoker.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VlessLinkParserTest {
    @Test
    fun parsesVlessWebSocketTlsParameters() {
        val link = VlessLinkParser.parse(
            "vless://123e4567-e89b-12d3-a456-426614174000@edge.example:443" +
                "?type=ws&encryption=none&path=%2Fbaron&host=cdn.example" +
                "&security=tls&fp=chrome&sni=front.example&alpn=h2%2Chttp%2F1.1#Test%20Server"
        )

        assertEquals("Test Server", link.name)
        assertEquals("edge.example", link.host)
        assertEquals(443, link.port)
        assertEquals("/baron", link.path)
        assertEquals("cdn.example", link.websocketHost)
        assertTrue(link.tls)
        assertEquals("front.example", link.serverName)
        assertEquals("chrome", link.fingerprint)
        assertEquals(listOf("h2", "http/1.1"), link.alpn)
    }

    @Test
    fun rejectsMissingTransportAndMalformedUuid() {
        assertThrows(IllegalArgumentException::class.java) {
            VlessLinkParser.parse(
                "vless://123e4567-e89b-12d3-a456-426614174000@edge.example:443#Server"
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            VlessLinkParser.parse(
                "vless://not-a-uuid@edge.example:443?type=ws&security=tls"
            )
        }
    }

    @Test
    fun acceptsNonTlsWebSocketWithoutTlsParameters() {
        val link = VlessLinkParser.parse(
            "vless://123e4567-e89b-12d3-a456-426614174000@edge.example:80" +
                "?type=ws&security=none&path=%2Fplain"
        )

        assertFalse(link.tls)
        assertEquals("edge.example", link.serverName)
        assertEquals("/plain", link.path)
    }
}

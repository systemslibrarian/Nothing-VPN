package com.nothing.vpn

import android.util.Base64
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.vpn.FailoverPolicy
import com.nothing.vpn.vpn.ProfileTone
import com.nothing.vpn.vpn.ServerCryptoProfile
import com.nothing.vpn.vpn.ServerCryptoProfiles
import com.nothing.vpn.vpn.TunnelEncryption
import com.nothing.vpn.vpn.V2RayParserAndFetcher
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The cryptographic profile is a statement the user relies on, so every branch is pinned down:
 * what counts as encrypted, what does not, and what the app declines to claim.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ServerCryptoProfileTest {

    private val parser = V2RayParserAndFetcher()

    private fun server(link: String): ServerEntity {
        val servers = parser.parseImportPayload(link)
        assertEquals("the link should parse into one server", 1, servers.size)
        return servers.first()
    }

    private fun profile(link: String): ServerCryptoProfile = ServerCryptoProfiles.of(server(link))

    private fun ServerCryptoProfile.row(label: String): String =
        rows.firstOrNull { it.label == label }?.value ?: error("no \"$label\" row in ${rows.map { it.label }}")

    /** A minimal configuration around one outbound, as an imported JSON file would have. */
    private fun config(protocol: String, settings: JSONObject, stream: JSONObject? = null, tag: String = "proxy"): String {
        val outbound = JSONObject().put("tag", tag).put("protocol", protocol).put("settings", settings)
        if (stream != null) outbound.put("streamSettings", stream)
        return JSONObject()
            .put("outbounds", JSONArray().put(outbound).put(JSONObject().put("tag", "direct").put("protocol", "freedom")))
            .toString()
    }

    private fun vlessUser(encryption: String) = JSONObject().put(
        "vnext",
        JSONArray().put(
            JSONObject().put("address", "203.0.113.5").put("port", 443)
                .put("users", JSONArray().put(JSONObject().put("id", UUID).put("encryption", encryption)))
        )
    )

    // ------------------------------------------------------------ encrypted links

    @Test
    fun `VLESS REALITY is encrypted and identified by the key in the link`() {
        val p = profile("vless://$UUID@203.0.113.5:443?security=reality&encryption=none&pbk=AbCdEfGhIjKlMnOp&fp=chrome&type=tcp&flow=xtls-rprx-vision&sni=example.com&sid=ab12#Test")
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertEquals("Encrypted with REALITY (TLS 1.3)", p.headline)
        assertEquals("VLESS", p.protocol)
        assertTrue(p.row("Server identity").contains("ends in KlMnOp"))
        assertEquals("Yes", p.row("Forward secrecy"))
        assertTrue(p.warnings.isEmpty())
        assertTrue(p.supported)
    }

    @Test
    fun `REALITY accepts the server key under either name the core reads`() {
        val stream = JSONObject().put("network", "tcp").put("security", "reality")
            .put("realitySettings", JSONObject().put("password", "ZZZZZZZZZZ123456").put("serverName", "example.com"))
        val p = ServerCryptoProfiles.fromConfig(config("vless", vlessUser("none"), stream))
        assertTrue(p.row("Server identity").contains("ends in 123456"))
    }

    @Test
    fun `Trojan over TLS is encrypted and the certificate is checked`() {
        val p = profile("trojan://secret@nl.example.org:8443?security=tls&type=ws&host=cdn.example.org&path=%2Fws&sni=nl.example.org#NL")
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertEquals("Encrypted with TLS", p.headline)
        assertEquals("WebSocket", p.transport)
        assertEquals("Certificate checked against Android's trusted authorities", p.row("Server identity"))
        assertEquals("nl.example.org", p.row("Server name sent"))
        assertEquals("1.2 or 1.3, agreed when connecting", p.row("TLS version"))
    }

    @Test
    fun `a pinned certificate is reported as pinned`() {
        val pin = "aa".repeat(32)
        val p = profile("trojan://secret@203.0.113.9:443?security=tls&sni=self.example&pcs=$pin#Pinned")
        assertTrue(p.row("Server identity").startsWith("Certificate pinned in this configuration"))
    }

    @Test
    fun `Hysteria 2 is TLS 1_3 over QUIC`() {
        val p = profile("hysteria2://pass@203.0.113.7:443?sni=hy.example.org#HY")
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertEquals("Encrypted with TLS 1.3 over QUIC", p.headline)
        assertEquals("1.3", p.row("TLS version"))
        assertEquals("QUIC", p.transport)
        assertEquals("Yes", p.row("Forward secrecy"))
    }

    @Test
    fun `WireGuard is encrypted with forward secrecy`() {
        val p = profile(
            "wireguard://cHJpdmF0ZWtleXByaXZhdGVrZXlwcml2YXRla2V5MDA9@203.0.113.8:51820?publickey=cHVibGlja2V5cHVibGlja2V5cHVibGlja2V5MDAwMDA9&address=10.0.0.2/32#WG"
        )
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertEquals("Encrypted with WireGuard", p.headline)
        assertEquals("ChaCha20-Poly1305", p.row("Encryption"))
        assertTrue(p.row("Forward secrecy").startsWith("Yes"))
    }

    // ------------------------------------------------------------ encrypted, with a caveat

    @Test
    fun `VMess without TLS is encrypted but has no forward secrecy`() {
        val vmess = JSONObject().put("v", "2").put("ps", "Plain").put("add", "203.0.113.10").put("port", "80")
            .put("id", UUID).put("aid", "0").put("net", "ws").put("type", "none").put("host", "").put("path", "/").put("tls", "")
        val link = "vmess://" + Base64.encodeToString(vmess.toString().toByteArray(), Base64.NO_WRAP)
        val p = profile(link)
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertEquals("Encrypted by VMess, without forward secrecy", p.headline)
        assertTrue(p.row("Forward secrecy").startsWith("No."))
        assertEquals(1, p.warnings.size)
        assertTrue(p.warnings.single().contains("No forward secrecy"))
    }

    @Test
    fun `VMess none is described as encrypted because the bundled core encrypts anyway`() {
        val settings = JSONObject().put(
            "vnext",
            JSONArray().put(
                JSONObject().put("address", "203.0.113.5").put("port", 80)
                    .put("users", JSONArray().put(JSONObject().put("id", UUID).put("security", "none")))
            )
        )
        val p = ServerCryptoProfiles.fromConfig(config("vmess", settings, JSONObject().put("network", "tcp").put("security", "none")))
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertTrue(p.notes.any { it.contains("asks for VMess encryption \"none\"") })
    }

    @Test
    fun `Shadowsocks is encrypted by its own cipher, without forward secrecy`() {
        val userInfo = Base64.encodeToString("aes-256-gcm:password".toByteArray(), Base64.NO_WRAP or Base64.URL_SAFE)
        val p = profile("ss://$userInfo@203.0.113.11:8388#SS")
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertEquals("Encrypted by Shadowsocks, without forward secrecy", p.headline)
        assertEquals("AES-256-GCM", p.row("Shadowsocks encryption"))
    }

    @Test
    fun `Shadowsocks 2022 methods are recognised`() {
        val settings = JSONObject().put(
            "servers",
            JSONArray().put(
                JSONObject().put("address", "203.0.113.5").put("port", 8388)
                    .put("method", "2022-blake3-aes-128-gcm").put("password", "a2V5a2V5a2V5a2V5a2V5a2V5")
            )
        )
        val p = ServerCryptoProfiles.fromConfig(config("shadowsocks", settings))
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertEquals("Shadowsocks 2022, AES-128-GCM", p.row("Shadowsocks encryption"))
    }

    // ------------------------------------------------------------ not encrypted

    @Test
    fun `VLESS without TLS or REALITY is reported as not encrypted`() {
        val p = profile("vless://$UUID@203.0.113.12:80?security=none&encryption=none&type=ws&path=%2F#Plain")
        assertEquals(TunnelEncryption.NOT_ENCRYPTED, p.encryption)
        assertEquals("Not encrypted", p.headline)
        assertEquals("None", p.row("Encryption"))
        assertEquals(ProfileTone.BAD, p.rows.first { it.label == "Encryption" }.tone)
        assertTrue(p.warnings.single().contains("the tunnel itself is not encrypted"))
    }

    @Test
    fun `a plain SOCKS proxy is reported as not encrypted`() {
        val p = profile("socks5://203.0.113.13:1080#Socks")
        assertEquals(TunnelEncryption.NOT_ENCRYPTED, p.encryption)
        assertTrue(p.warnings.single().startsWith("This is a plain SOCKS5 proxy"))
    }

    @Test
    fun `Trojan with TLS switched off is reported as not encrypted`() {
        val settings = JSONObject().put(
            "servers",
            JSONArray().put(JSONObject().put("address", "203.0.113.5").put("port", 80).put("password", "secret"))
        )
        val p = ServerCryptoProfiles.fromConfig(config("trojan", settings, JSONObject().put("network", "tcp").put("security", "none")))
        assertEquals(TunnelEncryption.NOT_ENCRYPTED, p.encryption)
        assertTrue(p.warnings.single().startsWith("Trojan relies on TLS"))
    }

    // ------------------------------------------------------------ things the core refuses

    @Test
    fun `an unsupported Shadowsocks cipher is reported as will not connect, never as encrypted`() {
        for (method in listOf("none", "plain", "aes-256-cfb", "rc4-md5", "")) {
            val settings = JSONObject().put(
                "servers",
                JSONArray().put(JSONObject().put("address", "203.0.113.5").put("port", 8388).put("method", method).put("password", "p"))
            )
            val p = ServerCryptoProfiles.fromConfig(config("shadowsocks", settings))
            assertFalse("\"$method\" must not be supported", p.supported)
            assertEquals("Will not connect", p.headline)
            assertEquals(TunnelEncryption.UNKNOWN, p.encryption)
        }
    }

    @Test
    fun `a removed transport is reported as will not connect even with TLS`() {
        val stream = JSONObject().put("network", "h2").put("security", "tls")
            .put("tlsSettings", JSONObject().put("serverName", "example.com"))
        val p = ServerCryptoProfiles.fromConfig(config("vless", vlessUser("none"), stream))
        assertFalse(p.supported)
        assertEquals("Will not connect", p.headline)
        assertEquals(TunnelEncryption.UNKNOWN, p.encryption)
        assertTrue(p.warnings.any { it.contains("no longer supports the HTTP/2 transport") })
    }

    @Test
    fun `an unknown VLESS encryption value is reported as will not connect`() {
        val p = ServerCryptoProfiles.fromConfig(config("vless", vlessUser("aes-128-gcm"), JSONObject().put("network", "tcp")))
        assertFalse(p.supported)
        assertEquals(TunnelEncryption.UNKNOWN, p.encryption)
    }

    // ------------------------------------------------------------ claims the app declines to make

    @Test
    fun `post-quantum protection is never claimed from an algorithm name`() {
        val encryption = "mlkem768x25519plus.native.0rtt." + "A".repeat(43)
        val p = ServerCryptoProfiles.fromConfig(config("vless", vlessUser(encryption), JSONObject().put("network", "tcp")))
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertEquals("Encrypted by VLESS", p.headline)
        assertTrue(p.row("VLESS encryption").contains("Not verified by this app"))
        assertEquals("Not verified by this app", p.row("Post-quantum"))

        val links = listOf(
            "vless://$UUID@203.0.113.5:443?security=reality&encryption=none&pbk=AbCdEfGhIjKlMnOp&type=tcp&sni=example.com#R",
            "trojan://secret@nl.example.org:8443?security=tls&sni=nl.example.org#T",
            "hysteria2://pass@203.0.113.7:443?sni=hy.example.org#H"
        )
        for (link in links) {
            val value = profile(link).row("Post-quantum")
            assertTrue("\"$value\" must not claim post-quantum protection", value.startsWith("Not verified by this app"))
        }
    }

    @Test
    fun `an obsolete TLS floor is called out`() {
        val stream = JSONObject().put("network", "tcp").put("security", "tls")
            .put("tlsSettings", JSONObject().put("serverName", "example.com").put("minVersion", "1.0"))
        val p = ServerCryptoProfiles.fromConfig(config("vless", vlessUser("none"), stream))
        assertEquals(TunnelEncryption.ENCRYPTED, p.encryption)
        assertEquals(ProfileTone.WARNING, p.rows.first { it.label == "TLS version" }.tone)
        assertTrue(p.warnings.any { it.contains("TLS 1.0, which is obsolete") })
    }

    @Test
    fun `an unreadable configuration is unknown, not encrypted`() {
        for (json in listOf("", "not json", "{}", """{"outbounds":[{"protocol":"freedom","tag":"direct"}]}""")) {
            val p = ServerCryptoProfiles.fromConfig(json)
            assertEquals(TunnelEncryption.UNKNOWN, p.encryption)
            assertEquals("Encryption unknown", p.headline)
        }
    }

    // ------------------------------------------------------------ certificate checks

    @Test
    fun `a link that asks to skip certificate checks is noticed and the check stays on`() {
        val server = server("trojan://secret@203.0.113.14:443?security=tls&sni=bad.example&allowInsecure=1#Insecure")
        val p = ServerCryptoProfiles.of(server)
        assertTrue(p.requestedInsecureTls)
        assertEquals("Certificate checked against Android's trusted authorities", p.row("Server identity"))
        assertTrue(p.notes.any { it.contains("asked the app to skip certificate checks") })
        assertFalse("the stored configuration must not carry the switch", server.rawConfigJson.contains("allowInsecure"))
    }

    @Test
    fun `insecure requests are recognised in every link style`() {
        assertTrue(ServerCryptoProfiles.linkRequestsInsecureTls("hysteria2://p@h:443?insecure=1&sni=x#n"))
        assertTrue(ServerCryptoProfiles.linkRequestsInsecureTls("vless://u@h:443?security=tls&allowInsecure=true#n"))
        assertTrue(ServerCryptoProfiles.linkRequestsInsecureTls("trojan://p@h:443?AllowInsecure=1"))
        val vmess = JSONObject().put("add", "h").put("port", "443").put("id", UUID).put("tls", "tls").put("allowInsecure", "1")
        assertTrue(
            ServerCryptoProfiles.linkRequestsInsecureTls(
                "vmess://" + Base64.encodeToString(vmess.toString().toByteArray(), Base64.NO_WRAP)
            )
        )
        assertFalse(ServerCryptoProfiles.linkRequestsInsecureTls("trojan://p@h:443?security=tls&allowInsecure=0"))
        assertFalse(ServerCryptoProfiles.linkRequestsInsecureTls("trojan://p@h:443?security=tls#allowInsecure=1"))
        assertFalse(ServerCryptoProfiles.linkRequestsInsecureTls(""))
    }

    // ------------------------------------------------------------ which outbound is described

    @Test
    fun `the profile describes the outbound the app routes traffic to`() {
        val json = JSONObject().put(
            "outbounds",
            JSONArray()
                .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
                .put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
                .put(
                    JSONObject().put("tag", "first").put("protocol", "socks")
                        .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject().put("address", "203.0.113.1").put("port", 1080))))
                )
                .put(
                    JSONObject().put("tag", "second").put("protocol", "trojan")
                        .put("settings", JSONObject().put("servers", JSONArray().put(JSONObject().put("address", "203.0.113.2").put("port", 443).put("password", "p"))))
                        .put("streamSettings", JSONObject().put("network", "tcp").put("security", "tls"))
                )
        ).toString()
        val p = ServerCryptoProfiles.fromConfig(json)
        // The app sends traffic to the first proxy outbound, so the encrypted second one must not hide it.
        assertEquals("SOCKS5 proxy", p.protocol)
        assertEquals(TunnelEncryption.NOT_ENCRYPTED, p.encryption)
        assertTrue(p.notes.any { it.contains("2 proxy outbounds") })

        val runtime = requireNotNull(parser.applyRuntimeSettingsToXrayJson(json, com.nothing.vpn.data.AppSettingsState()))
        val catchAll = JSONObject(runtime).getJSONObject("routing").getJSONArray("rules").let { it.getJSONObject(it.length() - 1) }
        assertEquals("first", catchAll.getString("outboundTag"))
    }

    // ------------------------------------------------------------ lists and automatic choices

    @Test
    fun `server lists warn about unencrypted and unusable servers only`() {
        assertEquals("Not encrypted", ServerCryptoProfiles.listWarning(server("socks5://203.0.113.13:1080#Socks")))
        assertNull(ServerCryptoProfiles.listWarning(server("trojan://secret@nl.example.org:8443?security=tls&sni=nl.example.org#T")))
        assertNull(ServerCryptoProfiles.listWarning(server("socks5://203.0.113.13:1080#Socks").copy(rawConfigJson = "")))
    }

    @Test
    fun `failover never moves from an encrypted server to an unencrypted one`() {
        val encrypted = server("trojan://secret@nl.example.org:8443?security=tls&sni=nl.example.org#T").copy(id = 1)
        val otherEncrypted = server("hysteria2://pass@203.0.113.7:443?sni=hy.example.org#H").copy(id = 2)
        val plain = server("socks5://203.0.113.13:1080#Socks").copy(id = 3)
        val unreadable = plain.copy(id = 4, rawConfigJson = "{}")

        val afterEncrypted = FailoverPolicy.eligible(failed = encrypted, candidates = listOf(plain, otherEncrypted, unreadable))
        assertEquals(listOf(2L), afterEncrypted.map { it.id })

        // Not knowing which server failed is treated like losing an encrypted one.
        assertEquals(listOf(2L), FailoverPolicy.eligible(failed = null, candidates = listOf(plain, otherEncrypted)).map { it.id })

        // After an unencrypted server fails, an encrypted one is still preferred...
        assertEquals(listOf(2L), FailoverPolicy.eligible(failed = plain, candidates = listOf(plain, otherEncrypted)).map { it.id })
        // ...and another unencrypted one is tried only when that is all there is.
        val otherPlain = plain.copy(id = 5)
        assertEquals(listOf(5L), FailoverPolicy.eligible(failed = plain, candidates = listOf(otherPlain)).map { it.id })
        assertTrue(FailoverPolicy.eligible(failed = encrypted, candidates = listOf(otherPlain)).isEmpty())
        assertTrue(FailoverPolicy.eligible(failed = null, candidates = listOf(otherPlain)).isEmpty())
    }

    @Test
    fun `fastest server never picks an unencrypted one while an encrypted one exists`() {
        val encrypted = server("trojan://secret@nl.example.org:8443?security=tls&sni=nl.example.org#T").copy(id = 1, pingMs = 300)
        val plain = server("socks5://203.0.113.13:1080#Socks").copy(id = 3, pingMs = 20)
        assertEquals(1L, FailoverPolicy.fastest(listOf(plain, encrypted))?.id)

        // The encrypted server did not answer: nothing is chosen, and the caller can say why.
        val encryptedDown = listOf(plain, encrypted.copy(pingMs = 0))
        assertNull(FailoverPolicy.fastest(encryptedDown))
        assertTrue(FailoverPolicy.onlyUnencryptedAnswered(encryptedDown))

        // Someone who only has unencrypted servers still gets the fastest of them.
        assertEquals(3L, FailoverPolicy.fastest(listOf(plain, plain.copy(id = 4, pingMs = 90)))?.id)
        assertNull(FailoverPolicy.fastest(listOf(plain.copy(pingMs = 0))))
        assertFalse(FailoverPolicy.onlyUnencryptedAnswered(listOf(plain.copy(pingMs = 0))))
        assertFalse(FailoverPolicy.onlyUnencryptedAnswered(listOf(plain, encrypted)))
    }

    // ------------------------------------------------------------ tie to the bundled core

    @Test
    fun `the statements were checked against the core this build bundles`() {
        assertEquals(
            "libv2ray.version changed. Re-check ServerCryptoProfiles against the new core's source, then update VERIFIED_AGAINST_CORE.",
            ServerCryptoProfiles.VERIFIED_AGAINST_CORE,
            BuildConfig.LIBV2RAY_VERSION
        )
        assertNotNull(ServerCryptoProfile.SCOPE_NOTE)
    }

    private companion object {
        const val UUID = "11111111-2222-3333-4444-555555555555"
    }
}

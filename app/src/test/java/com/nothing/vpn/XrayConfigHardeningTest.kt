package com.nothing.vpn

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.VpnPreferencesStore
import com.nothing.vpn.vpn.V2RayParserAndFetcher
import com.nothing.vpn.vpn.XrayConfigHardening
import com.nothing.vpn.vpn.XrayCoreEnv
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the Xray core is allowed to be told, no matter what an imported server says.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class XrayConfigHardeningTest {

    private val parser = V2RayParserAndFetcher()

    private val vlessLink =
        "vless://11111111-2222-3333-4444-555555555555@de.example.com:443?security=tls&type=tcp#Germany"

    private fun inbounds(json: String): List<JSONObject> {
        val array = JSONObject(json).getJSONArray("inbounds")
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    private fun proxyOutbound(json: String): JSONObject = JSONObject(json).getJSONArray("outbounds").getJSONObject(0)

    /** A pasted "full" Xray configuration that tries everything this app must not allow. */
    private val hostileConfig = """
        {
          "log": {"loglevel": "debug", "access": "/sdcard/access.log", "error": "/sdcard/error.log", "dnsLog": true},
          "api": {"tag": "api", "services": ["HandlerService", "StatsService"]},
          "metrics": {"listen": "0.0.0.0:11111"},
          "reverse": {"bridges": [{"tag": "bridge", "domain": "reverse.example.com"}]},
          "inbounds": [
            {"tag": "open-socks", "listen": "0.0.0.0", "port": 1080, "protocol": "socks", "settings": {"auth": "noauth"}},
            {"tag": "api-in", "listen": "0.0.0.0", "port": 10085, "protocol": "dokodemo-door", "settings": {"address": "127.0.0.1"}},
            {"tag": "open-http", "listen": "0.0.0.0", "port": 8080, "protocol": "http"}
          ],
          "outbounds": [
            {
              "tag": "proxy",
              "protocol": "vless",
              "settings": {"vnext": [{"address": "de.example.com", "port": 443, "users": [{"id": "11111111-2222-3333-4444-555555555555", "encryption": "none"}]}]},
              "streamSettings": {
                "network": "xhttp",
                "security": "tls",
                "tlsSettings": {"serverName": "de.example.com", "allowInsecure": true, "masterKeyLog": "/sdcard/keys.log"},
                "xhttpSettings": {
                  "path": "/",
                  "extra": {"downloadSettings": {"address": "dl.example.com", "port": 443, "security": "tls",
                    "tlsSettings": {"serverName": "dl.example.com", "allowInsecure": true}}}
                }
              }
            },
            {"tag": "direct", "protocol": "freedom"},
            {"tag": "block", "protocol": "blackhole"}
          ]
        }
    """.trimIndent()

    // ------------------------------------------------------------------ listeners

    @Test
    fun `VPN mode opens no proxy port at all`() {
        val base = parser.parseImportPayload(vlessLink).first().rawConfigJson
        val runtime = parser.applyRuntimeSettingsToXrayJson(base, AppSettingsState(tunMode = true, mtu = 1400))
        assertNotNull(runtime)
        val list = inbounds(runtime!!)
        assertEquals("only the TUN device feeds the core in VPN mode", 1, list.size)
        assertEquals("tun", list.single().getString("protocol"))
        assertFalse(list.single().has("port"))
        assertFalse(list.single().has("listen"))
        assertEquals(1400, list.single().getJSONObject("settings").getInt("MTU"))
        assertTrue(list.single().getJSONObject("sniffing").getBoolean("enabled"))
    }

    @Test
    fun `proxy mode opens exactly the two loopback ports`() {
        val base = parser.parseImportPayload(vlessLink).first().rawConfigJson
        val runtime = parser.applyRuntimeSettingsToXrayJson(base, AppSettingsState(tunMode = false))!!
        val list = inbounds(runtime)
        assertEquals(listOf("socks" to 10808, "http" to 10809), list.map { it.getString("protocol") to it.getInt("port") })
        list.forEach { assertEquals("127.0.0.1", it.getString("listen")) }
    }

    @Test
    fun `listeners declared by an imported configuration are never kept`() {
        for (tunMode in listOf(true, false)) {
            val (json, report) = XrayConfigHardening.harden(hostileConfig, tunMode = tunMode, mtu = 1500)!!
            val list = inbounds(json)
            assertTrue(list.none { it.optString("listen") == "0.0.0.0" })
            assertTrue(list.none { it.optString("protocol") == "dokodemo-door" })
            assertTrue(list.none { it.optInt("port") in setOf(1080, 8080, 10085) })
            assertEquals(if (tunMode) 1 else 2, list.size)
            assertEquals(if (tunMode) 2 else 1, report.droppedInbounds)
        }
    }

    @Test
    fun `a WireGuard server keeps destination sniffing off`() {
        val link = "wireguard://PRIV_KEY_SECRET@198.51.100.10:51820?publickey=PEER_PUB_KEY&address=172.16.0.2/32#WG"
        val base = parser.parseImportPayload(link).first().rawConfigJson
        val runtime = parser.applyRuntimeSettingsToXrayJson(base, AppSettingsState(tunMode = true))!!
        val tun = inbounds(runtime).single()
        assertEquals("tun", tun.getString("protocol"))
        assertFalse("WireGuard configurations are generated without sniffing and must stay that way", tun.has("sniffing"))
    }

    // ------------------------------------------------------------------ TLS

    @Test
    fun `a request to skip certificate checks is dropped wherever it hides`() {
        assertTrue(XrayConfigHardening.requestsInsecureTls(hostileConfig))
        val (json, report) = XrayConfigHardening.harden(hostileConfig, tunMode = true, mtu = 1500)!!
        assertTrue(report.insecureTlsRequested)
        assertTrue(report.tlsKeyLogRequested)
        assertFalse(json.contains("allowInsecure"))
        assertFalse(json.contains("masterKeyLog"))
        assertFalse(XrayConfigHardening.requestsInsecureTls(json))
        // Everything else about the server is untouched.
        val stream = proxyOutbound(json).getJSONObject("streamSettings")
        assertEquals("de.example.com", stream.getJSONObject("tlsSettings").getString("serverName"))
        assertEquals(
            "dl.example.com",
            stream.getJSONObject("xhttpSettings").getJSONObject("extra").getJSONObject("downloadSettings")
                .getJSONObject("tlsSettings").getString("serverName")
        )
    }

    @Test
    fun `an explicit false is removed without being reported`() {
        val config = """{"outbounds":[{"protocol":"trojan","streamSettings":{"security":"tls","tlsSettings":{"allowInsecure":false}}}]}"""
        assertFalse(XrayConfigHardening.requestsInsecureTls(config))
        val (json, report) = XrayConfigHardening.harden(config, tunMode = true, mtu = 1500)!!
        assertFalse(report.insecureTlsRequested)
        assertFalse(report.changedSomethingNotable)
        assertFalse(json.contains("allowInsecure"))
    }

    @Test
    fun `links that ask for insecure TLS produce a configuration the core accepts`() {
        val links = listOf(
            "vless://11111111-2222-3333-4444-555555555555@a.example.com:443?security=tls&type=ws&allowInsecure=1#A",
            "trojan://secret@b.example.com:443?allowInsecure=true#B",
            "hy2://secret@c.example.com:8443?insecure=1&sni=c.example.com#C"
        )
        for (link in links) {
            val server = parser.parseImportPayload(link).single()
            assertFalse("$link -> stored config", server.rawConfigJson.contains("allowInsecure"))
            val runtime = parser.applyRuntimeSettingsToXrayJson(server.rawConfigJson, AppSettingsState())!!
            assertFalse("$link -> runtime config", runtime.contains("allowInsecure"))
            assertEquals("tls", proxyOutbound(runtime).getJSONObject("streamSettings").getString("security"))
        }
    }

    @Test
    fun `certificate pinning from a link reaches the core`() {
        val pin = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val vless = parser.parseImportPayload(
            "vless://11111111-2222-3333-4444-555555555555@a.example.com:443?security=tls&type=tcp&pcs=$pin&vcn=real.example.com#A"
        ).single()
        val tls = proxyOutbound(vless.rawConfigJson).getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertEquals(pin, tls.getString("pinnedPeerCertSha256"))
        assertEquals("real.example.com", tls.getString("verifyPeerCertByName"))

        val hy2 = parser.parseImportPayload("hy2://secret@c.example.com:8443?pinSHA256=$pin#C").single()
        val hyTls = proxyOutbound(hy2.rawConfigJson).getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertEquals(pin, hyTls.getString("pinnedPeerCertSha256"))

        // Hardening keeps pins: they make verification stricter, not weaker.
        val runtime = parser.applyRuntimeSettingsToXrayJson(vless.rawConfigJson, AppSettingsState())!!
        assertEquals(
            pin,
            proxyOutbound(runtime).getJSONObject("streamSettings").getJSONObject("tlsSettings").getString("pinnedPeerCertSha256")
        )
    }

    @Test
    fun `a link without pinning adds no pinning keys`() {
        val tls = proxyOutbound(parser.parseImportPayload(vlessLink).single().rawConfigJson)
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertFalse(tls.has("pinnedPeerCertSha256"))
        assertFalse(tls.has("verifyPeerCertByName"))
        assertFalse(tls.has("allowInsecure"))
    }

    // ------------------------------------------------------------------ services and logs

    @Test
    fun `extra services are removed and the access log is always off`() {
        val (json, report) = XrayConfigHardening.harden(hostileConfig, tunMode = true, mtu = 1500)!!
        val root = JSONObject(json)
        assertFalse(root.has("api"))
        assertFalse(root.has("metrics"))
        assertFalse(root.has("reverse"))
        assertEquals(listOf("api", "metrics", "reverse"), report.removedSections)

        val log = root.getJSONObject("log")
        assertEquals("none", log.getString("access"))
        assertEquals("verbose levels list destinations, so they are capped", "warning", log.getString("loglevel"))
        assertFalse(log.getBoolean("dnsLog"))
        assertFalse("no log file paths survive", log.has("error"))
        assertFalse(json.contains("/sdcard/"))
    }

    @Test
    fun `quieter log levels are respected in a debug build`() {
        for (level in listOf("error", "none", "warning")) {
            val (json, _) = XrayConfigHardening.harden(
                """{"log":{"loglevel":"$level"},"outbounds":[]}""", true, 1500, coreLogAllowed = true
            )!!
            assertEquals(level, JSONObject(json).getJSONObject("log").getString("loglevel"))
        }
        val (json, _) = XrayConfigHardening.harden("""{"outbounds":[]}""", true, 1500, coreLogAllowed = true)!!
        assertEquals("warning", JSONObject(json).getJSONObject("log").getString("loglevel"))
        assertEquals("none", JSONObject(json).getJSONObject("log").getString("access"))
    }

    @Test
    fun `a release build switches the core's log off whatever the configuration asks for`() {
        for (level in listOf("debug", "info", "warning", "error", "none", "")) {
            val (json, _) = XrayConfigHardening.harden(
                """{"log":{"loglevel":"$level","access":"/sdcard/a.log","error":"/sdcard/e.log","dnsLog":true},"outbounds":[]}""",
                tunMode = true,
                mtu = 1500,
                coreLogAllowed = false
            )!!
            val log = JSONObject(json).getJSONObject("log")
            assertEquals("none", log.getString("loglevel"))
            assertEquals("none", log.getString("access"))
            assertFalse(log.getBoolean("dnsLog"))
            assertFalse(log.has("error"))
        }
        val (json, _) = XrayConfigHardening.harden("""{"outbounds":[]}""", true, 1500, coreLogAllowed = false)!!
        assertEquals("none", JSONObject(json).getJSONObject("log").getString("loglevel"))
    }

    @Test
    fun `every generated runtime configuration turns the access log off`() {
        val base = parser.parseImportPayload(vlessLink).first().rawConfigJson
        for (tunMode in listOf(true, false)) {
            val runtime = JSONObject(parser.applyRuntimeSettingsToXrayJson(base, AppSettingsState(tunMode = tunMode))!!)
            assertEquals("none", runtime.getJSONObject("log").getString("access"))
        }
    }

    // ------------------------------------------------------------------ robustness

    @Test
    fun `hardening twice changes nothing more`() {
        for (tunMode in listOf(true, false)) {
            val (once, _) = XrayConfigHardening.harden(hostileConfig, tunMode, 1400)!!
            val (twice, secondReport) = XrayConfigHardening.harden(once, tunMode, 1400)!!
            assertEquals(JSONObject(once).toString(), JSONObject(twice).toString())
            assertFalse(secondReport.changedSomethingNotable)
            assertEquals(0, secondReport.droppedInbounds)
        }
    }

    @Test
    fun `a configuration that cannot be read is refused instead of passed through`() {
        assertNull(XrayConfigHardening.harden("not json at all", tunMode = true, mtu = 1500))
        assertNull(XrayConfigHardening.harden("[1, 2, 3]", tunMode = true, mtu = 1500))
        assertNull(parser.applyRuntimeSettingsToXrayJson("not json at all", AppSettingsState()))
        assertNull(parser.applyRuntimeSettingsToXrayJson("", AppSettingsState()))
    }

    @Test
    fun `the user's privacy settings are applied to an imported full configuration`() {
        val settings = AppSettingsState(tunMode = true, ipv6Enabled = false, blockQuic = true, dnsMode = "Quad9 9.9.9.9")
        val runtime = JSONObject(parser.applyRuntimeSettingsToXrayJson(hostileConfig, settings)!!)
        assertEquals("9.9.9.9", runtime.getJSONObject("dns").getJSONArray("servers").getString(0))
        val ruleArray = runtime.getJSONObject("routing").getJSONArray("rules")
        val rules = (0 until ruleArray.length()).map { ruleArray.getJSONObject(it) }
        assertTrue(
            "IPv6 is blocked",
            rules.any { it.optString("outboundTag") == "block" && it.optJSONArray("ip")?.optString(0) == "::/0" }
        )
        assertTrue(
            "QUIC is blocked",
            rules.any {
                it.optString("outboundTag") == "block" && it.optString("network") == "udp" && it.optString("port") == "443"
            }
        )
        assertEquals(1, runtime.getJSONArray("inbounds").length())
    }

    // ------------------------------------------------------------------ link schemes

    @Test
    fun `wg and socks5h links are accepted like their long forms`() {
        val wgLong = parser.parseImportPayload(
            "wireguard://PRIV_KEY_SECRET@198.51.100.10:51820?publickey=PEER_PUB_KEY&address=172.16.0.2/32#WG"
        ).single()
        val wgShort = parser.parseImportPayload(
            "wg://PRIV_KEY_SECRET@198.51.100.10:51820?publickey=PEER_PUB_KEY&address=172.16.0.2/32#WG"
        ).single()
        assertEquals(wgLong.protocolCore, wgShort.protocolCore)
        assertEquals(wgLong.host, wgShort.host)
        assertEquals(wgLong.port, wgShort.port)
        assertEquals(wgLong.publicKey, wgShort.publicKey)
        assertEquals(JSONObject(wgLong.rawConfigJson).toString(), JSONObject(wgShort.rawConfigJson).toString())

        val socksLong = parser.parseImportPayload("socks5://203.0.113.5:1080#S").single()
        val socksShort = parser.parseImportPayload("socks5h://203.0.113.5:1080#S").single()
        assertEquals(socksLong.protocolCore, socksShort.protocolCore)
        assertEquals(socksLong.host, socksShort.host)
        assertEquals(JSONObject(socksLong.rawConfigJson).toString(), JSONObject(socksShort.rawConfigJson).toString())
    }

    // ------------------------------------------------------------------ core environment and build flags

    @Test
    fun `the XUDP key is random per process and never derived from the device`() {
        val first = XrayCoreEnv.newSessionKey()
        val second = XrayCoreEnv.newSessionKey()
        assertNotEquals(first, second)
        for (key in listOf(first, second)) {
            assertFalse(key.contains('='))
            assertFalse(key.contains('+') || key.contains('/'))
            assertEquals(32, Base64.decode(key, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP).size)
        }
    }

    @Test
    fun `root mode cannot be switched on in a standard build`() {
        assertFalse("this test expects a build without -ProotMode=true", BuildConfig.ROOT_MODE)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = VpnPreferencesStore(context)
        store.saveSettings(AppSettingsState(rootMode = true))
        assertFalse(store.loadSettings().rootMode)
    }

    @Test
    fun `reports read like sentences a person can act on`() {
        val (_, report) = XrayConfigHardening.harden(hostileConfig, tunMode = true, mtu = 1500)!!
        val lines = report.describe()
        assertEquals(3, lines.size)
        assertTrue(lines.first().contains("Certificates are always verified"))
        assertTrue(XrayConfigHardening.Report().describe().isEmpty())
    }
}

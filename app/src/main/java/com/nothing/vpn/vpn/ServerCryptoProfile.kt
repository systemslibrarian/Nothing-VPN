package com.nothing.vpn.vpn

import android.util.Base64
import com.nothing.vpn.data.ServerEntity
import org.json.JSONArray
import org.json.JSONObject

enum class ProfileTone { GOOD, NEUTRAL, WARNING, BAD }

data class ProfileRow(val label: String, val value: String, val tone: ProfileTone = ProfileTone.NEUTRAL)

enum class TunnelEncryption { ENCRYPTED, NOT_ENCRYPTED, UNKNOWN }

/**
 * What a server's configuration says about the link between this phone and that server.
 *
 * Everything here is read from the configuration the core will run. Nothing is measured, and
 * nothing is claimed that the configuration does not determine: values that are only settled
 * while connecting (the TLS version, the cipher) are described as such, and a property the app
 * cannot confirm is labelled "not verified" instead of being inferred from an algorithm's name.
 */
data class ServerCryptoProfile(
    val protocol: String,
    val transport: String,
    val encryption: TunnelEncryption,
    val headline: String,
    val rows: List<ProfileRow>,
    /** Things that weaken the link or stop it from working. */
    val warnings: List<String>,
    /** Context that is neither good nor bad. */
    val notes: List<String>,
    /** False when the bundled core is known to refuse this configuration. */
    val supported: Boolean,
    /** The link or configuration asked to skip certificate checks. The app never does. */
    val requestedInsecureTls: Boolean
) {
    companion object {
        const val SCOPE_NOTE =
            "Read from this server's configuration. It describes the link between this phone and the server, " +
                "not what the server's operator does with your traffic."
    }
}

/**
 * Builds a [ServerCryptoProfile].
 *
 * The statements about what the core accepts and refuses were checked against the source of the
 * bundled Xray core, [VERIFIED_AGAINST_CORE]. A unit test fails when the bundled version changes,
 * as a reminder to check them again.
 */
object ServerCryptoProfiles {

    const val VERIFIED_AGAINST_CORE = "v26.10.31"

    /** Transports the bundled core refuses with a "removed feature" error. */
    private val REMOVED_TRANSPORTS = mapOf(
        "h2" to "HTTP/2",
        "h3" to "HTTP/3",
        "http" to "HTTP/2",
        "quic" to "QUIC"
    )

    private val SHADOWSOCKS_AEAD = mapOf(
        "aes-128-gcm" to "AES-128-GCM",
        "aead_aes_128_gcm" to "AES-128-GCM",
        "aes-256-gcm" to "AES-256-GCM",
        "aead_aes_256_gcm" to "AES-256-GCM",
        "chacha20-poly1305" to "ChaCha20-Poly1305",
        "aead_chacha20_poly1305" to "ChaCha20-Poly1305",
        "chacha20-ietf-poly1305" to "ChaCha20-Poly1305",
        "xchacha20-poly1305" to "XChaCha20-Poly1305",
        "aead_xchacha20_poly1305" to "XChaCha20-Poly1305",
        "xchacha20-ietf-poly1305" to "XChaCha20-Poly1305"
    )

    private val SHADOWSOCKS_2022 = mapOf(
        "2022-blake3-aes-128-gcm" to "AES-128-GCM",
        "2022-blake3-aes-256-gcm" to "AES-256-GCM",
        "2022-blake3-chacha20-poly1305" to "ChaCha20-Poly1305"
    )

    private const val NOT_VERIFIED = "Not verified by this app"

    /** Profiles are asked for on every row of a server list, so recent ones are kept. */
    private val cache = object : LinkedHashMap<Pair<String, String>, ServerCryptoProfile>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, ServerCryptoProfile>) =
            size > 256
    }

    /** [configJson] is the configuration the core would run, when it is not the stored one. */
    fun of(server: ServerEntity, configJson: String? = null): ServerCryptoProfile {
        val key = (configJson?.takeIf { it.isNotBlank() } ?: server.rawConfigJson) to server.shareUri
        synchronized(cache) { cache[key] }?.let { return it }
        return fromConfig(key.first, key.second).also { synchronized(cache) { cache[key] = it } }
    }

    /** A short warning to show beside a server in a list, or null when it needs none. */
    fun listWarning(server: ServerEntity): String? {
        if (server.rawConfigJson.isBlank()) return null
        val profile = of(server)
        return when {
            !profile.supported -> "Will not connect"
            profile.encryption == TunnelEncryption.NOT_ENCRYPTED -> "Not encrypted"
            else -> null
        }
    }

    fun fromConfig(configJson: String, shareUri: String = ""): ServerCryptoProfile {
        val insecureRequested = XrayConfigHardening.requestsInsecureTls(configJson) || linkRequestsInsecureTls(shareUri)
        val proxies = proxyOutbounds(configJson)
        val outbound = proxies.firstOrNull() ?: return unknown(insecureRequested)

        val protocol = outbound.optString("protocol").lowercase()
        val settings = outbound.optJSONObject("settings") ?: JSONObject()
        val stream = outbound.optJSONObject("streamSettings") ?: JSONObject()
        val network = stream.optString("network", "tcp").lowercase().ifBlank { "tcp" }
        val security = stream.optString("security", "none").lowercase().ifBlank { "none" }

        val rows = mutableListOf<ProfileRow>()
        val warnings = mutableListOf<String>()
        val notes = mutableListOf<String>()
        var supported = true
        val protocolName = protocolName(protocol)
        val transportName = transportName(protocol, network)
        rows += ProfileRow("Protocol", protocolName)
        rows += ProfileRow("Transport", transportName)

        val inner = innerLayer(protocol, settings)
        val encryption: TunnelEncryption
        val headline: String

        when {
            protocol == "wireguard" -> {
                encryption = TunnelEncryption.ENCRYPTED
                headline = "Encrypted with WireGuard"
                val peer = settings.optJSONArray("peers").objects().firstOrNull()
                rows += ProfileRow("Encryption", "ChaCha20-Poly1305", ProfileTone.GOOD)
                rows += ProfileRow("Key agreement", "Curve25519 (Noise IK handshake)")
                rows += ProfileRow("Hash and key derivation", "BLAKE2s, HKDF")
                rows += ProfileRow(
                    "Server identity",
                    "Public key from this configuration" + shortKey(peer?.optString("publicKey").orEmpty()),
                    ProfileTone.GOOD
                )
                rows += ProfileRow("Forward secrecy", "Yes, session keys are replaced every few minutes", ProfileTone.GOOD)
                val psk = peer?.optString("preSharedKey").orEmpty().isNotBlank()
                rows += ProfileRow("Pre-shared key", if (psk) "Present, an extra symmetric layer" else "Not used")
                rows += ProfileRow("Post-quantum", NOT_VERIFIED)
            }

            network == "hysteria" && security != "tls" -> {
                encryption = TunnelEncryption.UNKNOWN
                headline = "Will not connect"
                supported = false
                warnings += "Hysteria needs TLS and this configuration has none, so the bundled core will not start it."
            }

            security == "reality" -> {
                encryption = TunnelEncryption.ENCRYPTED
                headline = "Encrypted with REALITY (TLS 1.3)"
                val reality = stream.optJSONObject("realitySettings") ?: JSONObject()
                val serverKey = reality.optString("password").ifBlank { reality.optString("publicKey") }
                rows += ProfileRow("Encryption", "REALITY, built on TLS 1.3", ProfileTone.GOOD)
                rows += ProfileRow("Cipher", "A TLS 1.3 cipher, agreed when connecting")
                rows += ProfileRow("Server identity", "Server key from this configuration" + shortKey(serverKey), ProfileTone.GOOD)
                rows += ProfileRow("Forward secrecy", "Yes", ProfileTone.GOOD)
                rows += ProfileRow(
                    "Post-quantum",
                    if (reality.optString("mldsa65Verify").isNotBlank()) {
                        "$NOT_VERIFIED. The configuration adds an ML-DSA-65 signature check of the server"
                    } else {
                        NOT_VERIFIED
                    }
                )
                inner?.let { rows += it.row }
            }

            security == "tls" -> {
                encryption = TunnelEncryption.ENCRYPTED
                val tls = stream.optJSONObject("tlsSettings") ?: JSONObject()
                val quic = network == "hysteria"
                headline = if (quic) "Encrypted with TLS 1.3 over QUIC" else "Encrypted with TLS"
                rows += ProfileRow("Encryption", if (quic) "TLS 1.3 inside QUIC" else "TLS", ProfileTone.GOOD)

                val minVersion = tls.optString("minVersion").trim()
                val maxVersion = tls.optString("maxVersion").trim()
                rows += when {
                    quic || minVersion == "1.3" -> ProfileRow("TLS version", "1.3")
                    minVersion == "1.0" || minVersion == "1.1" -> {
                        warnings += "This configuration allows TLS $minVersion, which is obsolete. " +
                            "The version actually used is agreed with the server when connecting."
                        ProfileRow("TLS version", "$minVersion or newer, agreed when connecting", ProfileTone.WARNING)
                    }
                    maxVersion == "1.2" -> ProfileRow("TLS version", "1.2, this configuration rules out 1.3")
                    else -> ProfileRow("TLS version", "1.2 or 1.3, agreed when connecting")
                }
                val suites = tls.optString("cipherSuites").trim()
                rows += ProfileRow(
                    "Cipher",
                    if (suites.isBlank()) "Agreed when connecting" else "Agreed when connecting, limited by this configuration"
                )
                rows += ProfileRow("Server identity", tlsIdentity(tls), ProfileTone.GOOD)
                val serverName = tls.optString("serverName")
                if (serverName.isNotBlank()) rows += ProfileRow("Server name sent", serverName)
                rows += if (quic || minVersion == "1.3") {
                    ProfileRow("Forward secrecy", "Yes", ProfileTone.GOOD)
                } else {
                    ProfileRow("Forward secrecy", "Yes with TLS 1.3. With TLS 1.2 it depends on the cipher the server picks")
                }
                if (tls.optString("echConfigList").isNotBlank()) {
                    rows += ProfileRow("Encrypted Client Hello", "Configured", ProfileTone.GOOD)
                }
                rows += ProfileRow("Post-quantum", NOT_VERIFIED)
                inner?.let { rows += it.row }
                if (stream.optJSONObject("finalmask")?.optJSONArray("udp").objects()
                        .any { it.optString("type") == "salamander" }
                ) {
                    rows += ProfileRow("Obfuscation", "Salamander. It disguises the traffic and is not a security layer")
                }
            }

            // No TLS or REALITY from here on: any protection comes from the proxy protocol itself.
            inner != null && !inner.accepted -> {
                encryption = TunnelEncryption.UNKNOWN
                headline = "Will not connect"
                rows += inner.row
            }

            inner != null && inner.encrypts -> {
                encryption = TunnelEncryption.ENCRYPTED
                rows += ProfileRow("Transport encryption", "None, no TLS")
                rows += inner.row
                when (protocol) {
                    "vmess", "shadowsocks" -> {
                        val secret = if (protocol == "vmess") "account ID" else "password"
                        headline = "Encrypted by $protocolName, without forward secrecy"
                        rows += ProfileRow("Server identity", "Shared $secret, no certificate")
                        rows += ProfileRow(
                            "Forward secrecy",
                            "No. Anyone who later learns the $secret can decrypt traffic recorded today",
                            ProfileTone.WARNING
                        )
                        warnings += "No forward secrecy: this link is only as private as this server's $secret stays, " +
                            "now and in the future."
                    }
                    else -> {
                        headline = "Encrypted by $protocolName"
                        rows += ProfileRow("Forward secrecy", NOT_VERIFIED)
                    }
                }
                rows += ProfileRow("Post-quantum", NOT_VERIFIED)
            }

            else -> {
                encryption = TunnelEncryption.NOT_ENCRYPTED
                headline = "Not encrypted"
                rows += ProfileRow("Encryption", "None", ProfileTone.BAD)
                rows += ProfileRow("Server identity", "Not verified", ProfileTone.BAD)
                warnings += when (protocol) {
                    "socks", "http" ->
                        "This is a plain ${if (protocol == "socks") "SOCKS5" else "HTTP"} proxy. It hides your address " +
                            "from the sites you visit, but anyone between this phone and the proxy can read and change " +
                            "traffic that an app or site does not encrypt itself."
                    "trojan" ->
                        "Trojan relies on TLS for all of its protection, and this server has TLS switched off. " +
                            "The password and the traffic travel unencrypted."
                    else ->
                        "This server uses $protocolName without TLS or REALITY, so the tunnel itself is not encrypted. " +
                            "Anyone between this phone and the server can read and change traffic that an app or " +
                            "site does not encrypt itself."
                }
            }
        }

        inner?.problem?.let {
            warnings += it
            supported = false
        }
        inner?.note?.let { notes += it }

        REMOVED_TRANSPORTS[network]?.let { removed ->
            supported = false
            warnings += "The bundled core no longer supports the $removed transport, so this server will not connect."
        }
        if (proxies.size > 1) {
            notes += "This configuration has ${proxies.size} proxy outbounds. The app uses the first one, described above."
        }
        val chainedThrough = outbound.optJSONObject("proxySettings")?.optString("tag").orEmpty()
            .ifBlank { stream.optJSONObject("sockopt")?.optString("dialerProxy").orEmpty() }
        if (chainedThrough.isNotBlank()) {
            notes += "Traffic reaches this server through another proxy in the same configuration. " +
                "The details above describe the protection between this phone and the final server."
        }
        if (insecureRequested) {
            notes += "This server asked the app to skip certificate checks. Nothing VPN never does: it connects " +
                "only if the certificate is valid, or matches a pin given in the link."
        }

        // A configuration the core refuses protects nothing, whatever else it says.
        return ServerCryptoProfile(
            protocol = protocolName,
            transport = transportName,
            encryption = if (supported) encryption else TunnelEncryption.UNKNOWN,
            headline = if (supported) headline else "Will not connect",
            rows = rows,
            warnings = warnings,
            notes = notes,
            supported = supported,
            requestedInsecureTls = insecureRequested
        )
    }

    /** True when a share link asks to skip TLS certificate verification. */
    fun linkRequestsInsecureTls(shareUri: String): Boolean {
        val link = shareUri.trim()
        if (link.isEmpty()) return false
        if (link.startsWith("vmess://", ignoreCase = true)) {
            val payload = link.substringAfter("://").substringBefore("#").trim()
            val json = runCatching {
                val flags = if (payload.contains('-') || payload.contains('_')) Base64.URL_SAFE or Base64.NO_WRAP else Base64.DEFAULT
                JSONObject(String(Base64.decode(payload, flags), Charsets.UTF_8))
            }.getOrNull()
            if (json != null) {
                return truthy(json.optString("allowInsecure")) || truthy(json.optString("skip-cert-verify"))
            }
        }
        val query = link.substringBefore("#").substringAfter("?", "")
        if (query.isEmpty()) return false
        return query.split("&").any { pair ->
            val key = pair.substringBefore("=").trim().lowercase()
            val value = pair.substringAfter("=", "").trim()
            (key == "allowinsecure" || key == "insecure" || key == "skip-cert-verify") && truthy(value)
        }
    }

    private fun truthy(value: String): Boolean = value.trim().lowercase() in setOf("1", "true", "yes")

    /**
     * The outbounds the app treats as proxies, in the order it uses them. Mirrors the selection in
     * [V2RayParserAndFetcher.applyRuntimeSettingsToXrayJson], which sends traffic to the first.
     */
    private fun proxyOutbounds(configJson: String): List<JSONObject> {
        val outbounds = runCatching { JSONObject(configJson).optJSONArray("outbounds") }.getOrNull()
        return outbounds.objects().filter { outbound ->
            val protocol = outbound.optString("protocol").lowercase()
            val tag = outbound.optString("tag").lowercase()
            protocol != "freedom" && tag != "direct" && protocol != "blackhole" && tag != "block" && protocol != "dns"
        }
    }

    private fun unknown(insecureRequested: Boolean) = ServerCryptoProfile(
        protocol = "Unknown",
        transport = "Unknown",
        encryption = TunnelEncryption.UNKNOWN,
        headline = "Encryption unknown",
        rows = emptyList(),
        warnings = listOf("The app cannot read this server's configuration, so it cannot say how the link is protected."),
        notes = emptyList(),
        supported = true,
        requestedInsecureTls = insecureRequested
    )

    private fun protocolName(protocol: String): String = when (protocol) {
        "vless" -> "VLESS"
        "vmess" -> "VMess"
        "trojan" -> "Trojan"
        "shadowsocks" -> "Shadowsocks"
        "wireguard" -> "WireGuard"
        "socks" -> "SOCKS5 proxy"
        "http" -> "HTTP proxy"
        "hysteria" -> "Hysteria 2"
        else -> protocol.ifBlank { "Unknown" }
    }

    private fun transportName(protocol: String, network: String): String = when {
        protocol == "wireguard" -> "UDP"
        network == "tcp" || network == "raw" -> "TCP"
        network == "ws" || network == "websocket" -> "WebSocket"
        network == "grpc" -> "gRPC"
        network == "xhttp" || network == "splithttp" -> "XHTTP"
        network == "httpupgrade" -> "HTTP Upgrade"
        network == "kcp" || network == "mkcp" -> "mKCP"
        network == "hysteria" -> "QUIC"
        network in REMOVED_TRANSPORTS -> REMOVED_TRANSPORTS.getValue(network)
        else -> network
    }

    private fun tlsIdentity(tls: JSONObject): String {
        val pin = tls.optString("pinnedPeerCertSha256")
        val byName = tls.optString("verifyPeerCertByName")
        val ownAuthority = tls.optJSONArray("certificates").objects()
            .any { it.optString("usage", "encipherment").equals("verify", ignoreCase = true) }
        return when {
            pin.isNotBlank() -> "Certificate pinned in this configuration" + shortKey(pin.substringBefore(','))
            byName.isNotBlank() -> "Certificate must be valid for $byName"
            ownAuthority -> "Certificate checked against an authority included in this configuration"
            else -> "Certificate checked against Android's trusted authorities"
        }
    }

    /**
     * The protection a proxy protocol adds by itself.
     *
     * @property encrypts it encrypts the traffic without any help from TLS.
     * @property accepted the bundled core accepts the setting.
     */
    private class InnerLayer(
        val row: ProfileRow,
        val encrypts: Boolean,
        val accepted: Boolean = true,
        val problem: String? = null,
        val note: String? = null
    )

    /** Null for protocols with no encryption of their own: Trojan, SOCKS, HTTP, plain VLESS. */
    private fun innerLayer(protocol: String, settings: JSONObject): InnerLayer? = when (protocol) {
        "vmess" -> {
            // The bundled core has two VMess ciphers and treats every other value, including the
            // "none" and "zero" of older clients, as "auto". VMess is therefore always encrypted.
            val requested = userSetting(settings, "vnext", "security").lowercase()
            val cipher = when (requested) {
                "aes-128-gcm" -> "AES-128-GCM"
                "chacha20-poly1305" -> "ChaCha20-Poly1305"
                else -> "AES-128-GCM or ChaCha20-Poly1305, picked for this phone's processor"
            }
            val alterId = runCatching {
                settings.optJSONArray("vnext").objects().firstOrNull()?.optJSONArray("users").objects()
                    .firstOrNull()?.optInt("alterId", 0) ?: 0
            }.getOrDefault(0)
            InnerLayer(
                row = ProfileRow("VMess encryption", cipher, ProfileTone.GOOD),
                encrypts = true,
                note = when {
                    requested == "none" || requested == "zero" ->
                        "This server asks for VMess encryption \"$requested\". The bundled core does not offer that and encrypts anyway."
                    alterId > 0 ->
                        "This server asks for the legacy VMess mode (alterId $alterId). The bundled core only speaks " +
                            "the current mode, so the server may refuse the connection."
                    else -> null
                }
            )
        }

        "shadowsocks" -> {
            val method = userSetting(settings, "servers", "method").lowercase()
            when {
                method in SHADOWSOCKS_2022 -> InnerLayer(
                    ProfileRow("Shadowsocks encryption", "Shadowsocks 2022, ${SHADOWSOCKS_2022[method]}", ProfileTone.GOOD),
                    encrypts = true
                )
                method in SHADOWSOCKS_AEAD -> InnerLayer(
                    ProfileRow("Shadowsocks encryption", SHADOWSOCKS_AEAD.getValue(method), ProfileTone.GOOD),
                    encrypts = true
                )
                else -> InnerLayer(
                    ProfileRow("Shadowsocks encryption", "\"${method.ifBlank { "not set" }}\", not supported", ProfileTone.BAD),
                    encrypts = false,
                    accepted = false,
                    problem = "The bundled core does not support the Shadowsocks cipher \"${method.ifBlank { "not set" }}\", " +
                        "so this server will not connect."
                )
            }
        }

        "vless" -> {
            val mode = userSetting(settings, "vnext", "encryption")
            val parts = mode.split(".")
            when {
                mode.equals("none", ignoreCase = true) -> null
                parts.size >= 4 && parts[0] == "mlkem768x25519plus" &&
                    parts[1] in setOf("native", "xorpub", "random") && parts[2] in setOf("1rtt", "0rtt") ->
                    InnerLayer(
                        ProfileRow(
                            "VLESS encryption",
                            "Configured. It names an ML-KEM-768 and X25519 key exchange. $NOT_VERIFIED"
                        ),
                        encrypts = true
                    )
                else -> InnerLayer(
                    ProfileRow("VLESS encryption", "\"${mode.ifBlank { "not set" }.take(24)}\", not supported", ProfileTone.BAD),
                    encrypts = false,
                    accepted = false,
                    problem = "The bundled core does not accept this server's VLESS \"encryption\" setting, " +
                        "so it will not connect."
                )
            }
        }

        else -> null
    }

    /**
     * Reads a per-user setting from either of the two layouts the core accepts: the simplified one,
     * where it sits next to "address", or the list one, under [listKey].
     */
    private fun userSetting(settings: JSONObject, listKey: String, name: String): String {
        if (settings.has("address")) return settings.optString(name)
        val first = settings.optJSONArray(listKey).objects().firstOrNull() ?: return ""
        return first.optJSONArray("users").objects().firstOrNull()?.optString(name)
            ?: first.optString(name)
    }

    private fun shortKey(key: String): String {
        val clean = key.trim()
        return if (clean.length >= 8) " (ends in ${clean.takeLast(6)})" else ""
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
}

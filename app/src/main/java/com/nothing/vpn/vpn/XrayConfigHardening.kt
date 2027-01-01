package com.nothing.vpn.vpn

import com.nothing.vpn.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * The last stop before a configuration reaches the Xray core.
 *
 * Servers arrive from links, QR codes, subscriptions and pasted JSON, all of which are untrusted.
 * Whatever such a configuration says, the core this app starts
 *  - opens only the listeners the app needs: none at all in VPN mode, and the two loopback
 *    proxy ports in proxy mode;
 *  - never skips TLS certificate verification and never writes TLS session keys to a file;
 *  - never writes an access log (a list of every destination the device connected to);
 *  - never runs extra services (API, metrics, reverse proxy).
 *
 * Hardening is idempotent. It runs when a configuration is prepared and again in the VPN service
 * right before the core starts, so a configuration saved by an older version of the app is
 * covered as well.
 */
internal object XrayConfigHardening {

    const val SOCKS_PORT = 10808
    const val HTTP_PORT = 10809
    const val LOOPBACK = "127.0.0.1"

    /** Top-level sections that start a service or listener the app never uses. */
    private val FORBIDDEN_SECTIONS = listOf("api", "metrics", "reverse")

    /** Keys that weaken TLS, wherever they appear inside an outbound. */
    private const val KEY_ALLOW_INSECURE = "allowInsecure"
    private const val KEY_MASTER_KEY_LOG = "masterKeyLog"

    private val QUIET_LOG_LEVELS = setOf("warning", "error", "none")

    data class Report(
        /** The configuration asked to skip certificate verification. The request was dropped. */
        val insecureTlsRequested: Boolean = false,
        /** The configuration asked to write TLS session keys to a file. The request was dropped. */
        val tlsKeyLogRequested: Boolean = false,
        /** Sections such as `api` that were removed. */
        val removedSections: List<String> = emptyList(),
        /** Listeners the configuration declared that were not kept. */
        val droppedInbounds: Int = 0
    ) {
        val changedSomethingNotable: Boolean
            get() = insecureTlsRequested || tlsKeyLogRequested || removedSections.isNotEmpty()

        fun describe(): List<String> = buildList {
            if (insecureTlsRequested) {
                add("This server asked to skip certificate checks. Certificates are always verified.")
            }
            if (tlsKeyLogRequested) add("Ignored a request to write TLS session keys to a file.")
            if (removedSections.isNotEmpty()) {
                add("Removed unused sections from the configuration: ${removedSections.joinToString()}.")
            }
        }
    }

    /**
     * Hardens [configJson]. Returns null when it is not a JSON object.
     *
     * @param coreLogAllowed whether the core may print warnings and errors at all. Only debug
     *   builds allow it: see [quietLog].
     */
    fun harden(
        configJson: String,
        tunMode: Boolean,
        mtu: Int,
        coreLogAllowed: Boolean = BuildConfig.DEBUG
    ): Pair<String, Report>? {
        val root = runCatching { JSONObject(configJson) }.getOrNull() ?: return null
        val report = hardenInPlace(root, tunMode, mtu, coreLogAllowed)
        return root.toString() to report
    }

    fun hardenInPlace(
        root: JSONObject,
        tunMode: Boolean,
        mtu: Int,
        coreLogAllowed: Boolean = BuildConfig.DEBUG
    ): Report {
        val declared = root.optJSONArray("inbounds")
        val declaredInbounds = declared?.length() ?: 0
        val inbounds = buildInbounds(tunMode, mtu, declared)
        root.put("inbounds", inbounds)

        var insecure = false
        var keyLog = false
        root.optJSONArray("outbounds")?.let { outbounds ->
            for (i in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(i) ?: continue
                val found = stripWeakTlsKeys(outbound)
                insecure = insecure || found.first
                keyLog = keyLog || found.second
            }
        }

        val removed = FORBIDDEN_SECTIONS.filter { root.has(it) }
        removed.forEach { root.remove(it) }

        root.put("log", quietLog(root.optJSONObject("log"), coreLogAllowed))

        return Report(
            insecureTlsRequested = insecure,
            tlsKeyLogRequested = keyLog,
            removedSections = removed,
            droppedInbounds = (declaredInbounds - inbounds.length()).coerceAtLeast(0)
        )
    }

    /**
     * The only listeners the core may open. In VPN mode traffic arrives through the TUN device, so
     * there is no proxy port for other apps on the phone to find or use.
     *
     * [declared] is what the configuration asked for. Nothing in it is kept except the sniffing
     * choice of its TUN inbound: configurations this app generates decide per protocol whether the
     * core may read the destination name from a connection (WireGuard does not), and that choice
     * has to survive.
     */
    fun buildInbounds(tunMode: Boolean, mtu: Int, declared: JSONArray? = null): JSONArray {
        val inbounds = JSONArray()
        if (tunMode) {
            val declaredTun = declared?.let { list ->
                (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                    .firstOrNull { it.optString("protocol").equals("tun", ignoreCase = true) }
            }
            val tun = JSONObject()
                .put("tag", "tun-in")
                .put("protocol", "tun")
                .put("settings", JSONObject().put("name", "xray0").put("MTU", mtu).put("userLevel", 8))
            val sniffing = if (declaredTun != null) {
                declaredTun.optJSONObject("sniffing")
            } else {
                JSONObject()
                    .put("enabled", true)
                    .put("destOverride", JSONArray().put("http").put("tls").put("quic"))
            }
            if (sniffing != null) tun.put("sniffing", sniffing)
            inbounds.put(tun)
        } else {
            inbounds.put(
                JSONObject()
                    .put("tag", "socks-in")
                    .put("port", SOCKS_PORT)
                    .put("listen", LOOPBACK)
                    .put("protocol", "socks")
                    .put("settings", JSONObject().put("auth", "noauth").put("udp", true))
            )
            inbounds.put(
                JSONObject()
                    .put("tag", "http-in")
                    .put("port", HTTP_PORT)
                    .put("listen", LOOPBACK)
                    .put("protocol", "http")
                    .put("settings", JSONObject().put("allowTransparent", false))
            )
        }
        return inbounds
    }

    /** True when any outbound of [configJson] asks to skip certificate verification. */
    fun requestsInsecureTls(configJson: String): Boolean {
        if (!configJson.contains(KEY_ALLOW_INSECURE)) return false
        val root = runCatching { JSONObject(configJson) }.getOrNull() ?: return false
        val outbounds = root.optJSONArray("outbounds") ?: return false
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i) ?: continue
            if (findTruthy(outbound, KEY_ALLOW_INSECURE)) return true
        }
        return false
    }

    /** Removes the weak-TLS keys below [node]. Returns (insecure requested, key log requested). */
    private fun stripWeakTlsKeys(node: Any?): Pair<Boolean, Boolean> {
        var insecure = false
        var keyLog = false
        when (node) {
            is JSONObject -> {
                if (node.has(KEY_ALLOW_INSECURE)) {
                    insecure = isTruthy(node.opt(KEY_ALLOW_INSECURE))
                    node.remove(KEY_ALLOW_INSECURE)
                }
                if (node.has(KEY_MASTER_KEY_LOG)) {
                    keyLog = node.optString(KEY_MASTER_KEY_LOG).isNotBlank()
                    node.remove(KEY_MASTER_KEY_LOG)
                }
                val keys = node.keys().asSequence().toList()
                for (key in keys) {
                    val child = stripWeakTlsKeys(node.opt(key))
                    insecure = insecure || child.first
                    keyLog = keyLog || child.second
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val child = stripWeakTlsKeys(node.opt(i))
                    insecure = insecure || child.first
                    keyLog = keyLog || child.second
                }
            }
        }
        return insecure to keyLog
    }

    private fun findTruthy(node: Any?, key: String): Boolean = when (node) {
        is JSONObject -> (node.has(key) && isTruthy(node.opt(key))) ||
            node.keys().asSequence().toList().any { findTruthy(node.opt(it), key) }
        is JSONArray -> (0 until node.length()).any { findTruthy(node.opt(it), key) }
        else -> false
    }

    private fun isTruthy(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> value.trim().lowercase() in setOf("true", "1", "yes")
        else -> false
    }

    /**
     * Xray prints its log to the system log on Android. The access log lists every destination,
     * so it is always off, and no log is ever written to a file.
     *
     * Even a warning can name a site that failed to load, so a release build switches the core's
     * log off completely. A debug build keeps warnings and errors for development; verbose levels
     * stay capped because they list destinations.
     */
    private fun quietLog(existing: JSONObject?, coreLogAllowed: Boolean): JSONObject {
        val level = existing?.optString("loglevel").orEmpty().trim().lowercase()
        val allowed = when {
            !coreLogAllowed -> "none"
            level in QUIET_LOG_LEVELS -> level
            else -> "warning"
        }
        return JSONObject()
            .put("loglevel", allowed)
            .put("access", "none")
            .put("dnsLog", false)
    }
}

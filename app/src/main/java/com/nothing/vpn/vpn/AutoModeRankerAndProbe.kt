package com.nothing.vpn.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.PrivacySwitches
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.data.SubscriptionEntity
import com.nothing.vpn.data.VpnPreferencesStore
import com.nothing.vpn.vpn.NetworkPolicy.withPrivacyPolicy
import libv2ray.CoreCallbackHandler
import libv2ray.Libv2ray
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.math.ln
import kotlin.random.Random

object ProtocolRanker {

    fun protocolTier(server: ServerEntity): Int {
        val core = server.protocolCore.lowercase()
        val transport = server.transport.lowercase()
        val raw = server.rawConfigJson.lowercase()
        return when {
            core.contains("vless") && (
                transport == "reality" ||
                    server.publicKey.isNotBlank() ||
                    raw.contains("xtls-rprx-vision")
                ) -> 0
            core.contains("hysteria") -> 1
            core.contains("vless") && (transport == "xhttp" || transport == "splithttp") -> 1
            core.contains("vless") -> 2
            core.contains("trojan") -> 3
            core.contains("vmess") || core.contains("shadowsocks") -> 4
            core.contains("wireguard") -> 5
            core.contains("socks") || core.contains("http") -> 6
            else -> 5
        }
    }

    fun prioritizeCandidates(
        servers: List<ServerEntity>,
        random: Random = Random.Default
    ): List<ServerEntity> {
        return servers
            .map { it.copy(protocolTier = protocolTier(it)) }
            .shuffled(random)
            .sortedBy { it.protocolTier }
    }
}

object BetaSourceScorer {

    fun orderSources(
        sources: List<SubscriptionEntity>,
        random: Random = Random.Default
    ): List<SubscriptionEntity> {
        return sources
            .filter { it.isEnabled && it.url.isNotBlank() }
            .sortedByDescending { sub ->
                val alpha = (sub.successPulls + 1).toDouble()
                val beta = (sub.failedPulls + 1).toDouble()
                sampleBeta(alpha, beta, random)
            }
    }

    private fun sampleBeta(alpha: Double, beta: Double, random: Random): Double {
        val x = sampleGamma(alpha, random)
        val y = sampleGamma(beta, random)
        val sum = x + y
        return if (sum <= 0.0) 0.5 else x / sum
    }

    private fun sampleGamma(shape: Double, random: Random): Double {
        if (shape < 1.0) {
            val u = random.nextDouble().coerceIn(1e-9, 1.0 - 1e-9)
            return sampleGamma(shape + 1.0, random) * Math.pow(u, 1.0 / shape)
        }
        val d = shape - 1.0 / 3.0
        val c = 1.0 / kotlin.math.sqrt(9.0 * d)
        while (true) {
            var x: Double
            var v: Double
            do {
                val u1 = random.nextDouble().coerceIn(1e-9, 1.0 - 1e-9)
                val u2 = random.nextDouble().coerceIn(1e-9, 1.0 - 1e-9)
                x = kotlin.math.sqrt(-2.0 * ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2)
                v = 1.0 + c * x
            } while (v <= 0.0)
            v = v * v * v
            val u = random.nextDouble().coerceIn(1e-9, 1.0 - 1e-9)
            if (u < 1.0 - 0.0331 * x * x * x * x) return d * v
            if (ln(u) < 0.5 * x * x + d * (1.0 - v + ln(v))) return d * v
        }
    }
}

/** What a lookup service saw: an address and where it is. */
data class ExitInfo(val ip: String, val country: String, val countryCode: String)

object ThroughputProbe {

    internal const val PROBE_URL = "https://speed.cloudflare.com/__down?bytes=1500000"
    private const val MAX_PROBE_MILLIS = 2_600L
    const val ACCEPT_BASELINE_FRACTION = 0.70

    fun currentNetworkKey(context: Context): String {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "unknown"
            val active = cm.activeNetwork ?: return "offline"
            val caps = cm.getNetworkCapabilities(active) ?: return "unknown"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    fun measureOrLoadBaselineMbps(context: Context): Double {
        val store = VpnPreferencesStore(context)
        val key = currentNetworkKey(context)
        val cached = store.loadBaselineSpeed(key)
        if (cached > 0.0) return cached
        // The baseline is a download straight from this phone, outside any tunnel.
        if (!PrivacySwitches.onlineLookups) return 0.0

        val measured = measureSingleStreamMbps(socksPort = null)
        if (measured > 0.0) {
            store.saveBaselineSpeed(key, measured)
        }
        return measured
    }

    fun measureServerThroughputMbps(
        context: Context,
        server: ServerEntity,
        parser: V2RayParserAndFetcher,
        settings: AppSettingsState
    ): Double {
        // The download goes through the server, but it is still a request to a third party that
        // the Online lookups switch promises not to make.
        if (!PrivacySwitches.onlineLookups) return 0.0
        val socksPort = findFreePort() ?: return 0.0
        val baseJson = parser.resolveConfigJson(server)
        val socksConfig = buildSocksProbeConfig(
            baseJson = parser.applyRuntimeSettingsToXrayJson(baseJson, settings.copy(tunMode = false)) ?: return 0.0,
            socksPort = socksPort
        ) ?: return 0.0

        val controller = try {
            Libv2ray.newCoreController(object : CoreCallbackHandler {
                override fun startup(): Long = 0
                override fun shutdown(): Long = 0
                override fun onEmitStatus(level: Long, message: String?): Long = 0
            })
        } catch (_: Throwable) {
            return 0.0
        }

        return try {
            controller.startLoop(socksConfig, 0)
            var waited = 0
            while (!controller.isRunning && waited < 1500) {
                Thread.sleep(50)
                waited += 50
            }
            if (!controller.isRunning) return 0.0
            measureSingleStreamMbps(socksPort = socksPort)
        } catch (_: Throwable) {
            0.0
        } finally {
            try {
                controller.stopLoop()
            } catch (_: Throwable) {
            }
        }
    }

    /** The country a server's traffic comes out in, as a name and a two-letter code. */
    fun measureExitGeo(
        server: ServerEntity,
        parser: V2RayParserAndFetcher,
        settings: AppSettingsState
    ): Pair<String, String>? {
        if (!PrivacySwitches.onlineLookups) return null
        return probeExit(server, parser, settings, userInitiated = false)
            ?.takeIf { it.countryCode.length == 2 && it.countryCode != "XX" }
            ?.let { it.country to it.countryCode }
    }

    /**
     * Starts a short-lived core for [server] and asks a lookup service, through it, which address
     * and country it sees. Null when nothing came back.
     */
    internal fun probeExit(
        server: ServerEntity,
        parser: V2RayParserAndFetcher,
        settings: AppSettingsState,
        userInitiated: Boolean
    ): ExitInfo? {
        val socksPort = findFreePort() ?: return null
        val baseJson = parser.resolveConfigJson(server)
        val socksConfig = buildSocksProbeConfig(
            baseJson = parser.applyRuntimeSettingsToXrayJson(baseJson, settings.copy(tunMode = false)) ?: return null,
            socksPort = socksPort
        ) ?: return null

        val controller = try {
            Libv2ray.newCoreController(object : CoreCallbackHandler {
                override fun startup(): Long = 0
                override fun shutdown(): Long = 0
                override fun onEmitStatus(level: Long, message: String?): Long = 0
            })
        } catch (_: Throwable) {
            return null
        }

        return try {
            controller.startLoop(socksConfig, 0)
            var waited = 0
            while (!controller.isRunning && waited < 1500) {
                Thread.sleep(50)
                waited += 50
            }
            if (!controller.isRunning) return null
            val client = OkHttpClient.Builder()
                .withPrivacyPolicy()
                .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)))
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .build()
            lookupOwnAddress(client, userInitiated)
        } catch (_: Throwable) {
            null
        } finally {
            try {
                controller.stopLoop()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Asks a lookup service which address it sees for [client], which may go through a proxy.
     * [userInitiated] lets the request through when automatic lookups are switched off.
     */
    /** Resolves names to one kind of address only, so a lookup reports that kind of public address. */
    private class FamilyDns(private val ipv6: Boolean) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val matching = Dns.SYSTEM.lookup(hostname).filter { (it is Inet6Address) == ipv6 }
            if (matching.isEmpty()) throw UnknownHostException("$hostname has no ${if (ipv6) "IPv6" else "IPv4"} address")
            return matching
        }
    }

    private val ipv4Only: Dns = FamilyDns(ipv6 = false)
    private val ipv6Only: Dns = FamilyDns(ipv6 = true)

    /**
     * This phone's own public addresses: its IPv4 address and, where it has one, its IPv6 address.
     * Both are needed because a server can show either kind, and only like can be compared with like.
     */
    internal fun lookupOwnAddresses(client: OkHttpClient): List<String> =
        listOf(ipv4Only, ipv6Only)
            .mapNotNull { dns -> lookupOwnAddress(client.newBuilder().dns(dns).build())?.ip }
            .distinct()

    internal fun lookupOwnAddress(client: OkHttpClient, userInitiated: Boolean = true): ExitInfo? {
        for (url in listOf("https://ipwho.is/", "https://api.ip.sb/geoip")) {
            try {
                val request = Request.Builder().url(url).header("Accept", "application/json")
                if (userInitiated) request.tag(UserInitiatedLookup::class.java, UserInitiatedLookup)
                client.newCall(request.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val json = JSONObject(resp.body?.string().orEmpty())
                    if (!json.optBoolean("success", true)) return@use
                    val ip = json.optString("ip", "").trim()
                    if (ip.isNotEmpty()) {
                        return ExitInfo(
                            ip = ip,
                            country = json.optString("country", "").trim(),
                            countryCode = json.optString("country_code", "").uppercase().trim()
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    internal fun measureSingleStreamMbps(socksPort: Int?): Double {
        val builder = OkHttpClient.Builder()
            .withPrivacyPolicy()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(MAX_PROBE_MILLIS + 1500L, TimeUnit.MILLISECONDS)
        if (socksPort != null) {
            builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)))
        }
        val client = builder.build()
        val request = Request.Builder()
            .url(PROBE_URL)
            .header("User-Agent", "NothingVPN/1.0")
            .build()

        return try {
            val startNs = System.nanoTime()
            var totalBytes = 0L
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return 0.0
                val stream = resp.body?.byteStream() ?: return 0.0
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    if (elapsedMs >= MAX_PROBE_MILLIS) break
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    totalBytes += read
                }
            }
            val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
            if (totalBytes < 16 * 1024) return 0.0
            (totalBytes / 1_048_576.0) / elapsedSec
        } catch (_: Exception) {
            0.0
        }
    }

    private fun findFreePort(): Int? = try {
        ServerSocket(0).use { it.localPort }
    } catch (_: Exception) {
        null
    }

    private fun buildSocksProbeConfig(baseJson: String, socksPort: Int): String? {
        return try {
            val root = JSONObject(baseJson)
            root.remove("stats")
            root.remove("policy")
            val socksInbound = JSONObject()
                .put("tag", "socks-probe")
                .put("port", socksPort)
                .put("listen", "127.0.0.1")
                .put("protocol", "socks")
                .put("settings", JSONObject().put("auth", "noauth").put("udp", true))
            root.put("inbounds", JSONArray().put(socksInbound))
            root.toString()
        } catch (_: Exception) {
            null
        }
    }
}

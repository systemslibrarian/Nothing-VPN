package com.nothing.vpn.data

import android.content.Context
import com.nothing.vpn.BuildConfig
import com.nothing.vpn.data.StorageCipher.Companion.Purpose
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "vpn_servers")
data class ServerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val countryName: String,
    val countryCode: String,
    val protocolDisplay: String,
    val protocolCore: String,
    val transport: String,
    val host: String,
    val resolvedIp: String = "",
    val port: Int,
    val uuidOrPassword: String,
    val sni: String = "",
    val publicKey: String = "",
    val rawConfigJson: String = "",
    val shareUri: String = "",
    val pingMs: Int,
    val isRecommendedTop15: Boolean = true,
    val rankOrder: Int = 99,
    val isSelected: Boolean = false,
    val isCustom: Boolean = false,
    val subscriptionUrl: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val lastSpeedMbps: Double = 0.0,
    val lastAliveAt: Long = 0L,
    val protocolTier: Int = 5,
    val failCount: Int = 0
)

@Entity(tableName = "vpn_subscriptions")
data class SubscriptionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val url: String,
    val name: String = "Custom Subscription",
    val autoUpdate: Boolean = true,
    val replaceExisting: Boolean = true,
    val lastFetchedAt: Long = System.currentTimeMillis(),
    val serverCount: Int = 0,
    val isEnabled: Boolean = true,
    val successPulls: Int = 0,
    val failedPulls: Int = 0,
    @ColumnInfo(defaultValue = "''") val title: String = "",
    @ColumnInfo(defaultValue = "0") val uploadBytes: Long = 0L,
    @ColumnInfo(defaultValue = "0") val downloadBytes: Long = 0L,
    @ColumnInfo(defaultValue = "0") val totalBytes: Long = 0L,
    @ColumnInfo(defaultValue = "0") val expireAt: Long = 0L
) {
    val usedBytes: Long get() = uploadBytes + downloadBytes
}

fun SubscriptionEntity.withMeta(meta: SubscriptionMeta): SubscriptionEntity = copy(
    title = meta.title.ifBlank { title },
    uploadBytes = meta.upload,
    downloadBytes = meta.download,
    totalBytes = meta.total,
    expireAt = meta.expire
)

data class ServerCategory(val key: String, val label: String) {
    companion object {
        const val ALL_KEY = "all"
        const val DEFAULT_KEY = "default"
    }
}

fun SubscriptionEntity.categoryLabel(): String {
    title.trim().takeIf { it.isNotBlank() }?.let { return it }
    val trimmedName = name.trim()
    if (trimmedName.isNotBlank() && !trimmedName.equals("Custom Subscription", ignoreCase = true)) return trimmedName
    return try {
        val uri = java.net.URI(url.trim())
        val host = uri.host?.removePrefix("www.").orEmpty()
        val segments = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
        when {
            (host == "raw.githubusercontent.com" || host == "github.com") && segments.isNotEmpty() -> segments[0]
            host.isNotBlank() -> host
            else -> "Subscription"
        }
    } catch (_: Exception) {
        "Subscription"
    }
}

enum class FetchingStage {
    IDLE,
    DOWNLOADING,
    TESTING_PIPELINE,
    SPEED_AND_GEO,
    FINALIZING
}

data class FetchingProgressState(
    val isActive: Boolean = false,
    val stage: FetchingStage = FetchingStage.IDLE,
    val headline: String = "Syncing servers…",
    val detail: String = "Auto configuring for you",
    val parsedCount: Int = 0,
    val probedCount: Int = 0,
    val reachableCount: Int = 0,
    val testedCount: Int = 0,
    val workingCount: Int = 0,
    val targetTotalCount: Int = 0,
    val countryCount: Int = 0,
    val fastestPingMs: Int = 0,
    val discoveredCountries: List<Pair<String, String>> = emptyList()
)

data class AppSettingsState(
    val updateIntervalLabel: String = "1 hour",
    val routingMode: String = "Global",
    val dnsMode: String = "Auto (DoH)",
    val tunMode: Boolean = true,
    val ipv6Enabled: Boolean = false,
    val subAutoUpdate: Boolean = true,
    val subReplaceExisting: Boolean = true,
    val activeSubscriptionUrl: String = DEFAULT_SUBSCRIPTION_URL,
    val perAppProxyEnabled: Boolean = false,
    val bypassSelectedApps: Boolean = false,
    val splitExcludeApps: Set<String> = emptySet(),
    val splitIncludeApps: Set<String> = emptySet(),
    val mirrorsEnabled: Boolean = false,
    val domesticCountryCode: String = "IR",
    val themeMode: String = "Dark",
    val displayScalePercent: Int = 100,
    val netShieldEnabled: Boolean = false,
    val blockAdultContent: Boolean = false,
    val splitExcludeIps: List<String> = emptyList(),
    val splitIncludeIps: List<String> = emptyList(),
    val testUrlChoice: String = DEFAULT_TEST_URL_ID,
    val blockQuic: Boolean = true,
    val mtu: Int = DEFAULT_MTU,
    val customDnsEnabled: Boolean = false,
    val customDnsList: List<String> = emptyList(),
    val autoConnectBoot: Boolean = false,
    val rootMode: Boolean = false,
    /** Ask third-party services for the device's public IP and for server locations. Off until the user turns it on. */
    val onlineLookups: Boolean = false,
    /** Keep connection history and data totals on the device. Off until the user turns it on. */
    val usageHistoryEnabled: Boolean = false,
    /** Allow subscriptions over unencrypted HTTP. */
    val allowPlainHttpSubscriptions: Boolean = false
) {
    val activeSplitApps: Set<String>
        get() = if (bypassSelectedApps) splitExcludeApps else splitIncludeApps

    /** Traffic to local network addresses goes around the tunnel. */
    val bypassesLan: Boolean
        get() = routingMode.contains(ROUTING_BYPASS_LAN, ignoreCase = true)

    companion object {
        const val DEFAULT_TEST_URL_ID = "google"
        const val DEFAULT_MTU = 1500
        const val ROUTING_GLOBAL = "Global"
        const val ROUTING_BYPASS_LAN = "Bypass LAN"

        val TEST_URLS = listOf(
            TestUrlOption("google", "Google", "https://www.gstatic.com/generate_204"),
            TestUrlOption("cloudflare", "Cloudflare", "https://cp.cloudflare.com/generate_204"),
            TestUrlOption("apple", "Apple", "https://captive.apple.com/")
        )

        val MTU_CHOICES = listOf(
            1500 to "Default, best throughput",
            1420 to "Good for most mobile networks",
            1400 to "Safer on tunnels and some carriers",
            1380 to "For networks that drop larger packets",
            1280 to "Minimum for IPv6, most compatible"
        )

        fun testUrlOption(id: String): TestUrlOption =
            TEST_URLS.firstOrNull { it.id == id } ?: TEST_URLS.first()

        fun activeCustomDns(settings: AppSettingsState): List<String> =
            if (!settings.customDnsEnabled) emptyList()
            else settings.customDnsList.filter { settings.ipv6Enabled || ':' !in it }

        val NETSHIELD_DNS = listOf("94.140.14.14", "94.140.15.15")
        val NETSHIELD_DNS_FAMILY = listOf("94.140.14.15", "94.140.15.16")

        fun netShieldDns(blockAdult: Boolean): List<String> =
            if (blockAdult) NETSHIELD_DNS_FAMILY else NETSHIELD_DNS

        const val DEFAULT_SUBSCRIPTION_URL = ""
        internal const val LEGACY_DEFAULT_SUBSCRIPTION_URL =
            "https://raw.githubusercontent.com/mirrorrepomagic/free-v2ray-public-list/refs/heads/main/V2Ray-Config-By-EbraSha.txt"
    }
}

data class TestUrlOption(val id: String, val name: String, val url: String)

data class ActiveTunnelSnapshot(
    val country: String,
    val host: String,
    val port: Int,
    val protocol: String,
    val xrayJson: String,
    val tunMode: Boolean,
    val enableIpv6: Boolean,
    val dnsMode: String,
    val routingMode: String,
    val perAppProxyEnabled: Boolean,
    val bypassSelectedApps: Boolean,
    val selectedAppPackages: Set<String>,
    val netShieldEnabled: Boolean = false,
    val blockAdultContent: Boolean = false,
    val splitExcludeIps: List<String> = emptyList(),
    val splitIncludeIps: List<String> = emptyList()
)

/** What is saved of the last tunnel that connected, for a start nobody is watching. */
sealed interface SavedTunnel {
    /** Nothing is saved: no server has connected yet, or the saved connection was removed. */
    object None : SavedTunnel

    data class Ready(val snapshot: ActiveTunnelSnapshot) : SavedTunnel

    /**
     * Saved, but it is encrypted and Android's keystore is not handing over the key right now.
     * That can pass, so it is worth asking again. [country] is the server's name, which is not
     * encrypted.
     */
    data class Locked(val country: String) : SavedTunnel

    /** Saved, but encrypted with a key this phone no longer has. Waiting will not bring it back. */
    object Unreadable : SavedTunnel
}

class VpnPreferencesStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("v2ray_vpn_prefs", Context.MODE_PRIVATE)

    /** Asked for only when there is a secret to read or write, so most calls never reach the keystore. */
    private val cipher: StorageCipher get() = StorageCipher.get(appContext)

    fun loadSettings(): AppSettingsState = readSettings().also { PrivacySwitches.apply(it) }

    /** A stored secret in the clear; blank when there is none or it cannot be opened. */
    private fun readSecret(key: String, purpose: String): String {
        val stored = prefs.getString(key, "").orEmpty()
        return if (stored.isEmpty()) "" else cipher.open(purpose, stored).orEmpty()
    }

    /** The subscription link kept in the settings, if any. */
    internal fun activeSubscriptionLink(): String = readSecret("active_sub_url", Purpose.ACTIVE_SUBSCRIPTION).trim()

    /** Encrypts the secrets an earlier version stored in the clear. */
    internal fun sealLeftovers() {
        val editor = prefs.edit()
        var changed = false
        for ((key, purpose) in SECRETS) {
            val stored = prefs.getString(key, "").orEmpty()
            val sealed = cipher.sealStored(purpose, stored)
            if (sealed != stored) {
                editor.putString(key, sealed)
                changed = true
            }
        }
        if (changed) editor.apply()
    }

    /**
     * Removes the secrets that can never be opened again: those encrypted with a key that no
     * longer exists. Removes nothing while the key is only out of reach and may come back.
     */
    internal fun dropUnreadable() {
        if (!cipher.unreadableIsFinal()) return
        if (unreadable("snap_xray_json", Purpose.TUNNEL_CONFIG)) clearActiveTunnelSnapshot()
        if (unreadable("active_sub_url", Purpose.ACTIVE_SUBSCRIPTION)) prefs.edit().remove("active_sub_url").apply()
    }

    /**
     * A link that cannot be opened right now reads as blank. Saving that blank would destroy the
     * link, so while it cannot be opened the stored one is kept until the user sets another.
     */
    private fun subscriptionLinkToStore(link: String): String {
        val kept = prefs.getString("active_sub_url", "").orEmpty()
        if (link.isEmpty() && unreadable("active_sub_url", Purpose.ACTIVE_SUBSCRIPTION)) return kept
        // A link that cannot be encrypted now, although a key exists, is not stored: what is there
        // stays. The settings are saved again with every change, so it is stored with the next
        // one after the key is back.
        return cipher.seal(Purpose.ACTIVE_SUBSCRIPTION, link) ?: kept
    }

    private fun unreadable(key: String, purpose: String): Boolean {
        val stored = prefs.getString(key, "").orEmpty()
        return stored.isNotEmpty() && cipher.open(purpose, stored) == null
    }

    /**
     * Online lookups are off until the user turns them on. The one exception is someone who used a
     * version from before the switch existed, where lookups always ran: they keep them, and the
     * Privacy Center shows them as on. The answer is stored, so it is worked out only once.
     */
    private fun lookupsForThisInstall(): Boolean {
        val usedEarlierVersion = prefs.all.isNotEmpty() && installedByUpdate()
        prefs.edit().putBoolean("online_lookups", usedEarlierVersion).apply()
        return usedEarlierVersion
    }

    private fun installedByUpdate(): Boolean = try {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        info.lastUpdateTime > info.firstInstallTime
    } catch (_: Exception) {
        false
    }

    private fun readSettings(): AppSettingsState {
        val rawSubUrl = activeSubscriptionLink()
        val cleanSubUrl = if (rawSubUrl == AppSettingsState.LEGACY_DEFAULT_SUBSCRIPTION_URL) "" else rawSubUrl
        return AppSettingsState(
            updateIntervalLabel = prefs.getString("update_interval", "1 hour") ?: "1 hour",
            routingMode = (prefs.getString("routing_mode", "Global") ?: "Global")
                .takeUnless { it.contains("Direct", ignoreCase = true) } ?: "Global",
            tunMode = prefs.getBoolean("tun_mode", true),
            ipv6Enabled = prefs.getBoolean("ipv6_enabled", false),
            subAutoUpdate = prefs.getBoolean("sub_auto_update", true) && prefs.getBoolean("auto_configure", true),
            subReplaceExisting = prefs.getBoolean("sub_replace_existing", true),
            activeSubscriptionUrl = cleanSubUrl,
            perAppProxyEnabled = prefs.getBoolean("per_app_proxy", false),
            bypassSelectedApps = prefs.getBoolean("bypass_selected_apps", false),
            splitExcludeApps = prefs.getStringSet("per_app_packages", emptySet()) ?: emptySet(),
            splitIncludeApps = prefs.getStringSet("split_include_apps", emptySet()) ?: emptySet(),
            mirrorsEnabled = prefs.getBoolean("mirrors_enabled", false),
            domesticCountryCode = prefs.getString("domestic_country_code", "IR") ?: "IR",
            themeMode = prefs.getString("theme_mode", "Dark") ?: "Dark",
            displayScalePercent = prefs.getInt("display_scale_percent", 100).coerceIn(80, 130),
            netShieldEnabled = prefs.getBoolean("netshield_enabled", false),
            blockAdultContent = prefs.getBoolean("netshield_block_adult", false),
            splitExcludeIps = loadLines("split_exclude_ips"),
            splitIncludeIps = loadLines("split_include_ips"),
            testUrlChoice = prefs.getString("test_url_choice", AppSettingsState.DEFAULT_TEST_URL_ID)
                ?: AppSettingsState.DEFAULT_TEST_URL_ID,
            blockQuic = prefs.getBoolean("block_quic", true),
            mtu = prefs.getInt("mtu", AppSettingsState.DEFAULT_MTU).coerceIn(1280, 1500),
            customDnsEnabled = prefs.getBoolean("custom_dns_enabled", false),
            customDnsList = loadLines("custom_dns_list"),
            autoConnectBoot = prefs.getBoolean("auto_connect_boot", false),
            // Root mode only exists in builds made with -ProotMode=true. Everywhere else the
            // stored value is ignored, so a standard build can never take the root code path.
            rootMode = BuildConfig.ROOT_MODE && prefs.getBoolean("root_mode", false),
            onlineLookups = if (prefs.contains("online_lookups")) {
                prefs.getBoolean("online_lookups", false)
            } else {
                lookupsForThisInstall()
            },
            // History is opt-in. Someone who already has history from an earlier version keeps it
            // (and keeps recording) until they switch it off; nobody else starts recording.
            usageHistoryEnabled = if (prefs.contains("usage_history_enabled")) {
                prefs.getBoolean("usage_history_enabled", false)
            } else {
                UsageStore.hasStoredData(appContext)
            },
            allowPlainHttpSubscriptions = prefs.getBoolean("allow_plain_http_subscriptions", false)
        )
    }

    private fun loadLines(key: String): List<String> =
        (prefs.getString(key, "") ?: "").split("\n").map { it.trim() }.filter { it.isNotEmpty() }

    fun saveSettings(state: AppSettingsState) {
        prefs.edit()
            .remove("auto_configure")
            .remove("sub_update_interval")
            .remove("protocol_pref")
            .remove("dns_mode")
            .remove("start_on_open_v2")
            .remove("hide_recents")
            .remove("has_completed_onboarding")
            .remove("smart_switch_enabled")
            .remove("strict_tls_enabled")
            .putString("update_interval", state.updateIntervalLabel)
            .putString("routing_mode", state.routingMode)
            .putBoolean("tun_mode", state.tunMode)
            .putBoolean("ipv6_enabled", state.ipv6Enabled)
            .putBoolean("sub_auto_update", state.subAutoUpdate)
            .putBoolean("sub_replace_existing", state.subReplaceExisting)
            .putString("active_sub_url", subscriptionLinkToStore(state.activeSubscriptionUrl))
            .putBoolean("per_app_proxy", state.perAppProxyEnabled)
            .putBoolean("bypass_selected_apps", state.bypassSelectedApps)
            .putStringSet("per_app_packages", state.splitExcludeApps)
            .putStringSet("split_include_apps", state.splitIncludeApps)
            .putBoolean("mirrors_enabled", state.mirrorsEnabled)
            .putString("domestic_country_code", state.domesticCountryCode)
            .putString("theme_mode", state.themeMode)
            .putInt("display_scale_percent", state.displayScalePercent.coerceIn(80, 130))
            .putBoolean("netshield_enabled", state.netShieldEnabled)
            .putBoolean("netshield_block_adult", state.blockAdultContent)
            .putString("split_exclude_ips", state.splitExcludeIps.joinToString("\n"))
            .putString("split_include_ips", state.splitIncludeIps.joinToString("\n"))
            .putString("test_url_choice", state.testUrlChoice)
            .putBoolean("block_quic", state.blockQuic)
            .putInt("mtu", state.mtu.coerceIn(1280, 1500))
            .putBoolean("custom_dns_enabled", state.customDnsEnabled)
            .putString("custom_dns_list", state.customDnsList.joinToString("\n"))
            .putBoolean("auto_connect_boot", state.autoConnectBoot)
            .putBoolean("root_mode", state.rootMode)
            .putBoolean("online_lookups", state.onlineLookups)
            .putBoolean("usage_history_enabled", state.usageHistoryEnabled)
            .putBoolean("allow_plain_http_subscriptions", state.allowPlainHttpSubscriptions)
            .apply()
        PrivacySwitches.apply(state)
    }

    /**
     * Saves [snapshot] as the connection to come back to.
     *
     * @return false when nothing was saved, because its configuration cannot be encrypted now
     *   although a key exists. What was saved before stays, whole, and is what a start by itself
     *   goes back to.
     */
    fun saveActiveTunnelSnapshot(snapshot: ActiveTunnelSnapshot): Boolean {
        // The keystore is asked afresh when the key is not in hand, so that the answer does not
        // rest on what it said a minute ago. This runs on the VPN service's own thread.
        if (!cipher.canStore(askAgain = true)) return false
        // The full configuration of the tunnel, with the server's password or key in it.
        val config = cipher.seal(Purpose.TUNNEL_CONFIG, snapshot.xrayJson) ?: return false
        prefs.edit()
            .putString("snap_country", snapshot.country)
            .putString("snap_host", snapshot.host)
            .putInt("snap_port", snapshot.port)
            .putString("snap_protocol", snapshot.protocol)
            .putString("snap_xray_json", config)
            .putBoolean("snap_tun_mode", snapshot.tunMode)
            .putBoolean("snap_ipv6", snapshot.enableIpv6)
            .putString("snap_dns_mode", snapshot.dnsMode)
            .putString("snap_routing_mode", snapshot.routingMode)
            .putBoolean("snap_per_app", snapshot.perAppProxyEnabled)
            .putBoolean("snap_bypass_selected", snapshot.bypassSelectedApps)
            .putStringSet("snap_selected_packages", snapshot.selectedAppPackages)
            .putBoolean("snap_netshield", snapshot.netShieldEnabled)
            .putBoolean("snap_block_adult", snapshot.blockAdultContent)
            .putString("snap_split_exclude_ips", snapshot.splitExcludeIps.joinToString("\n"))
            .putString("snap_split_include_ips", snapshot.splitIncludeIps.joinToString("\n"))
            .apply()
        return true
    }

    /**
     * The saved tunnel, and when it cannot be used, why not. The VPN service needs the difference:
     * it waits for a key that may come back, and says so when it will not.
     *
     * @param askAgain ask the keystore for the key now, even if it was asked a moment ago
     */
    fun savedTunnel(askAgain: Boolean = false): SavedTunnel {
        val stored = prefs.getString("snap_xray_json", "").orEmpty()
        if (prefs.getString("snap_host", "").isNullOrBlank() || stored.isEmpty()) return SavedTunnel.None
        if (askAgain && cipher.keyMayReturn()) cipher.retryNow()
        loadActiveTunnelSnapshot()?.let { return SavedTunnel.Ready(it) }
        return when {
            cipher.open(Purpose.TUNNEL_CONFIG, stored) != null -> SavedTunnel.None // it opens, and is blank
            cipher.keyMayReturn() -> SavedTunnel.Locked(prefs.getString("snap_country", "").orEmpty().ifBlank { "Server" })
            else -> SavedTunnel.Unreadable
        }
    }

    fun loadActiveTunnelSnapshot(): ActiveTunnelSnapshot? {
        val host = prefs.getString("snap_host", "").orEmpty()
        // Blank when it cannot be opened: then there is nothing to reconnect with, and the user
        // chooses a server again.
        val xrayJson = readSecret("snap_xray_json", Purpose.TUNNEL_CONFIG)
        if (host.isBlank() || xrayJson.isBlank()) return null
        return ActiveTunnelSnapshot(
            country = prefs.getString("snap_country", "Server") ?: "Server",
            host = host,
            port = prefs.getInt("snap_port", 443),
            protocol = prefs.getString("snap_protocol", "VLESS (V2Ray)") ?: "VLESS (V2Ray)",
            xrayJson = xrayJson,
            tunMode = prefs.getBoolean("snap_tun_mode", true),
            enableIpv6 = prefs.getBoolean("snap_ipv6", false),
            dnsMode = prefs.getString("snap_dns_mode", "Auto (DoH)") ?: "Auto (DoH)",
            routingMode = (prefs.getString("snap_routing_mode", "Global") ?: "Global")
                .takeUnless { it.contains("Direct", ignoreCase = true) } ?: "Global",
            perAppProxyEnabled = prefs.getBoolean("snap_per_app", false),
            bypassSelectedApps = prefs.getBoolean("snap_bypass_selected", false),
            selectedAppPackages = prefs.getStringSet("snap_selected_packages", emptySet()) ?: emptySet(),
            netShieldEnabled = prefs.getBoolean("snap_netshield", false),
            blockAdultContent = prefs.getBoolean("snap_block_adult", false),
            splitExcludeIps = loadLines("snap_split_exclude_ips"),
            splitIncludeIps = loadLines("snap_split_include_ips")
        )
    }

    fun clearActiveTunnelSnapshot() {
        prefs.edit()
            .remove("snap_country")
            .remove("snap_host")
            .remove("snap_port")
            .remove("snap_protocol")
            .remove("snap_xray_json")
            .remove("snap_tun_mode")
            .remove("snap_ipv6")
            .remove("snap_dns_mode")
            .remove("snap_routing_mode")
            .remove("snap_per_app")
            .remove("snap_bypass_selected")
            .remove("snap_selected_packages")
            .remove("snap_smart_switch")
            .remove("snap_server_speed_mbps")
            .remove("snap_netshield")
            .remove("snap_block_adult")
            .remove("snap_split_exclude_ips")
            .remove("snap_split_include_ips")
            .apply()
    }

    fun saveBaselineSpeed(networkKey: String, mbps: Double, nowMillis: Long = System.currentTimeMillis()) {
        prefs.edit()
            .putString("baseline_network_key", networkKey)
            .putFloat("baseline_mbps", mbps.toFloat())
            .putLong("baseline_updated_at", nowMillis)
            .apply()
    }

    fun loadBaselineSpeed(networkKey: String, maxAgeMillis: Long = 6L * 60 * 60 * 1000, nowMillis: Long = System.currentTimeMillis()): Double {
        val savedKey = prefs.getString("baseline_network_key", "").orEmpty()
        val updatedAt = prefs.getLong("baseline_updated_at", 0L)
        if (savedKey != networkKey || updatedAt <= 0L || nowMillis - updatedAt > maxAgeMillis) return 0.0
        return prefs.getFloat("baseline_mbps", 0f).toDouble()
    }

    fun invalidateBaseline() {
        prefs.edit()
            .remove("baseline_network_key")
            .remove("baseline_mbps")
            .remove("baseline_updated_at")
            .apply()
    }

    fun loadFavoriteKeys(): Set<String> =
        prefs.getStringSet("favorite_server_keys", emptySet())?.toSet() ?: emptySet()

    fun saveFavoriteKeys(keys: Set<String>) {
        prefs.edit().putStringSet("favorite_server_keys", keys).apply()
    }

    private companion object {
        /** The settings that hold a secret, and what each is encrypted for. */
        val SECRETS = listOf(
            "active_sub_url" to Purpose.ACTIVE_SUBSCRIPTION,
            "snap_xray_json" to Purpose.TUNNEL_CONFIG
        )
    }
}

fun ServerEntity.favoriteKey(): String = "${host.lowercase()}:$port"

/**
 * Which servers a new list takes the place of. Only servers the app can see are ever among them:
 * one that cannot be opened is in no list, and stays.
 */
sealed interface Replaced {
    /** None: the new servers are added to what is there. */
    data object None : Replaced

    /** The servers that came from subscriptions. */
    data object Fetched : Replaced

    /** The servers that came from the subscription with this link. */
    data class FetchedOf(val subscriptionUrl: String) : Replaced

    /** Every server. */
    data object All : Replaced
}

/**
 * What the rest of the app uses to read and change saved servers and subscriptions. Everything it
 * hands out is in the clear; [SealedVpnDao] encrypts the secrets on their way to the tables.
 *
 * The calls that store a server or a subscription store nothing while its secrets cannot be
 * encrypted although a key exists, and say so in what they return: false, or [NOT_STORED] in
 * place of the new row's id. [SavedDataProtection.whatStopsSaving] tells beforehand.
 */
interface VpnDao {
    fun observeAllServers(): Flow<List<ServerEntity>>
    suspend fun getAllServersOnce(): List<ServerEntity>

    /** Stores all of [servers], or none of them. */
    suspend fun insertServers(servers: List<ServerEntity>): Boolean
    suspend fun insertServer(server: ServerEntity): Long

    /**
     * Stores [servers] in place of the servers that [replaced] names, in one step: the old ones go
     * only if the new ones are stored. Whichever server was selected before no longer is, so the
     * caller marks the one to select among the new ones.
     *
     * This is how a list is refreshed. There is deliberately no call that only deletes the
     * fetched servers, so that no refresh can delete a list and then fail to store its successor.
     *
     * @return false when the new servers could not be stored. Then nothing was deleted or changed.
     */
    suspend fun replaceServers(servers: List<ServerEntity>, replaced: Replaced): Boolean
    suspend fun updateServer(server: ServerEntity): Boolean
    suspend fun updateServerGeo(id: Long, name: String, code: String, ip: String, display: String)
    suspend fun updateServerPing(id: Long, ping: Int, alive: Long)
    suspend fun updateServerRank(id: Long, top: Boolean, rank: Int)
    suspend fun clearSelection()
    suspend fun markSelected(serverId: Long)
    suspend fun deleteServerById(serverId: Long)
    suspend fun deleteServersBySubscription(url: String)
    suspend fun getSubscriptionByUrl(url: String): SubscriptionEntity?

    /** Deletes every server the app can see. One that cannot be opened stays. */
    suspend fun deleteAllServers()
    fun observeSubscriptions(): Flow<List<SubscriptionEntity>>
    suspend fun getSubscriptionsOnce(): List<SubscriptionEntity>
    suspend fun insertSubscription(subscription: SubscriptionEntity): Long
    suspend fun updateSubscription(subscription: SubscriptionEntity): Boolean
    suspend fun deleteSubscriptionByUrl(url: String)

    companion object {
        /** What an insert answers in place of an id when it stored nothing. */
        const val NOT_STORED = -1L
    }
}

/** Which subscription a stored server belongs to, without the rest of the row. */
data class ServerSubscriptionRef(val id: Long, val subscriptionUrl: String, val isCustom: Boolean)

/**
 * The tables as they are on disk, where passwords, keys and links are encrypted. Only
 * [SealedVpnDao] uses this. Nothing here compares a link in SQL: an encrypted link never equals
 * itself twice, so rows are matched by id once [SealedVpnDao] has opened them.
 */
@Dao
interface StoredVpnDao {
    @Query("SELECT * FROM vpn_servers ORDER BY isSelected DESC, pingMs ASC")
    fun observeAllServers(): Flow<List<ServerEntity>>

    @Query("SELECT * FROM vpn_servers ORDER BY pingMs ASC")
    suspend fun getAllServersOnce(): List<ServerEntity>

    @Query("SELECT id, subscriptionUrl, isCustom FROM vpn_servers WHERE subscriptionUrl != ''")
    suspend fun getSubscriptionRefs(): List<ServerSubscriptionRef>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertServers(servers: List<ServerEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertServer(server: ServerEntity): Long

    @Update
    suspend fun updateServer(server: ServerEntity)

    @Query("UPDATE vpn_servers SET countryName = :name, countryCode = :code, resolvedIp = :ip, protocolDisplay = :display WHERE id = :id")
    suspend fun updateServerGeo(id: Long, name: String, code: String, ip: String, display: String)

    @Query("UPDATE vpn_servers SET pingMs = :ping, lastAliveAt = :alive, failCount = 0 WHERE id = :id")
    suspend fun updateServerPing(id: Long, ping: Int, alive: Long)

    @Query("UPDATE vpn_servers SET isRecommendedTop15 = :top, rankOrder = :rank WHERE id = :id")
    suspend fun updateServerRank(id: Long, top: Boolean, rank: Int)

    @Query("UPDATE vpn_servers SET isSelected = 0")
    suspend fun clearSelection()

    @Query("UPDATE vpn_servers SET isSelected = 1 WHERE id = :serverId")
    suspend fun markSelected(serverId: Long)

    @Query("DELETE FROM vpn_servers WHERE id = :serverId")
    suspend fun deleteServerById(serverId: Long)

    // There is no statement here that deletes every row, on purpose: a row that cannot be opened
    // right now is deleted only when the user gives it up, so rows are deleted by their ids.
    @Query("DELETE FROM vpn_servers WHERE id IN (:ids)")
    suspend fun deleteServersByIds(ids: List<Long>)

    @Query("SELECT * FROM vpn_subscriptions ORDER BY lastFetchedAt DESC")
    fun observeSubscriptions(): Flow<List<SubscriptionEntity>>

    @Query("SELECT * FROM vpn_subscriptions ORDER BY lastFetchedAt DESC")
    suspend fun getSubscriptionsOnce(): List<SubscriptionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSubscription(subscription: SubscriptionEntity): Long

    @Update
    suspend fun updateSubscription(subscription: SubscriptionEntity)

    @Query("DELETE FROM vpn_subscriptions WHERE id IN (:ids)")
    suspend fun deleteSubscriptionsByIds(ids: List<Long>)
}

@Database(
    entities = [ServerEntity::class, SubscriptionEntity::class],
    version = 9,
    exportSchema = true
)
abstract class VpnDatabase : RoomDatabase() {
    /** The tables as stored. Use [vpnDao]: it is the one that encrypts and decrypts. */
    abstract fun storedDao(): StoredVpnDao

    private lateinit var sealedDao: SealedVpnDao

    /** Saved servers and subscriptions, in the clear for the app and encrypted on disk. */
    fun vpnDao(): VpnDao = sealedDao

    /** How saved servers are protected right now, for the Privacy Center. */
    fun protection(): SavedDataProtection = sealedDao

    companion object {
        const val DATABASE_NAME = "v2ray_xray_vpn.db"

        /** The oldest schema version that can still be upgraded without losing data. */
        internal const val OLDEST_MIGRATABLE_VERSION = 7

        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE vpn_subscriptions ADD COLUMN title TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE vpn_subscriptions ADD COLUMN uploadBytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE vpn_subscriptions ADD COLUMN downloadBytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE vpn_subscriptions ADD COLUMN totalBytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE vpn_subscriptions ADD COLUMN expireAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Version 9 removed `updateIntervalHours` from subscriptions. SQLite only gained
         * `DROP COLUMN` in 3.35 (Android 14), so the table is rebuilt instead. The CREATE statement
         * is the one Room generates for version 9 (app/schemas/.../9.json); the migration test
         * compares the result with a freshly created database.
         */
        internal val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `vpn_subscriptions_new` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`url` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`autoUpdate` INTEGER NOT NULL, " +
                        "`replaceExisting` INTEGER NOT NULL, " +
                        "`lastFetchedAt` INTEGER NOT NULL, " +
                        "`serverCount` INTEGER NOT NULL, " +
                        "`isEnabled` INTEGER NOT NULL, " +
                        "`successPulls` INTEGER NOT NULL, " +
                        "`failedPulls` INTEGER NOT NULL, " +
                        "`title` TEXT NOT NULL DEFAULT '', " +
                        "`uploadBytes` INTEGER NOT NULL DEFAULT 0, " +
                        "`downloadBytes` INTEGER NOT NULL DEFAULT 0, " +
                        "`totalBytes` INTEGER NOT NULL DEFAULT 0, " +
                        "`expireAt` INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL(
                    "INSERT INTO `vpn_subscriptions_new` (" +
                        "`id`, `url`, `name`, `autoUpdate`, `replaceExisting`, `lastFetchedAt`, `serverCount`, " +
                        "`isEnabled`, `successPulls`, `failedPulls`, `title`, `uploadBytes`, `downloadBytes`, " +
                        "`totalBytes`, `expireAt`) " +
                        "SELECT `id`, `url`, `name`, `autoUpdate`, `replaceExisting`, `lastFetchedAt`, `serverCount`, " +
                        "`isEnabled`, `successPulls`, `failedPulls`, `title`, `uploadBytes`, `downloadBytes`, " +
                        "`totalBytes`, `expireAt` FROM `vpn_subscriptions`"
                )
                db.execSQL("DROP TABLE `vpn_subscriptions`")
                db.execSQL("ALTER TABLE `vpn_subscriptions_new` RENAME TO `vpn_subscriptions`")
            }
        }

        /**
         * Every schema change needs an entry here. There is deliberately no blanket destructive
         * fallback: a missing migration must fail loudly in development and in the migration tests,
         * never silently delete a user's servers and subscriptions on update.
         */
        internal val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_7_8, MIGRATION_8_9)

        @Volatile
        private var INSTANCE: VpnDatabase? = null

        fun getInstance(context: Context): VpnDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: build(context.applicationContext, DATABASE_NAME).also { INSTANCE = it }
            }
        }

        /** Tests only: use [database] everywhere, or go back to the real one with null. */
        internal fun replaceForTest(database: VpnDatabase?) {
            synchronized(this) { INSTANCE = database }
        }

        internal fun build(
            context: Context,
            name: String,
            cipher: StorageCipher = StorageCipher.get(context)
        ): VpnDatabase {
            // Versions below 7 only existed in pre-release development builds and have no upgrade
            // path; starting fresh is the only option for them.
            val unsupportedVersions = (1 until OLDEST_MIGRATABLE_VERSION).toList().toIntArray()
            return Room.databaseBuilder(context, VpnDatabase::class.java, name)
                .addMigrations(*ALL_MIGRATIONS)
                .fallbackToDestructiveMigrationFrom(dropAllTables = true, *unsupportedVersions)
                // Only reachable by installing an older build over newer data (e.g. `adb install -d`).
                // Resetting is better than a build that can never open its database again.
                .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
                .build()
                .also { it.sealedDao = SealedVpnDao(context.applicationContext, it, it.storedDao(), cipher) }
        }
    }
}

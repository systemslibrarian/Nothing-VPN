package com.nothing.vpn.vpn

import com.nothing.vpn.BuildConfig
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.KeyProtection
import com.nothing.vpn.data.PrivacySwitches
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.data.StorageReport
import com.nothing.vpn.data.StorageState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** How the app knows what a row in the Privacy Center says. */
enum class Evidence(val label: String) {
    /** Android's own answer, not the app's belief. */
    ANDROID("Reported by Android"),
    /** Follows from the settings the tunnel is started with. Not measured. */
    SETTINGS("From your settings"),
    /** Read from the selected server's configuration. Not measured. */
    SERVER_CONFIG("From the server's configuration"),
    /** True of every copy of the app, whatever the settings. */
    DESIGN("Built into the app"),
    /** The app ran a test and this is its result. */
    TEST("Tested by the app")
}

/**
 * The state of one protection. "On" is deliberately a different word from "Passed": a protection
 * that is switched on has not been shown to work until something has tested it.
 */
enum class CheckState(val label: String) {
    ENABLED("On"),
    OFF("Off"),
    PASSED("Passed"),
    FAILED("Failed"),
    NOT_TESTED("Not tested"),
    NOT_APPLICABLE("Not applicable")
}

enum class PrivacyToggle { ONLINE_LOOKUPS, USAGE_HISTORY, PLAIN_HTTP_SUBSCRIPTIONS }

enum class PrivacyAction(val label: String) {
    OPEN_VPN_SETTINGS("Android VPN settings"),
    OPEN_SPLIT_TUNNELING("Split tunneling"),
    OPEN_SERVER_PROFILE("Server details"),
    RUN_EXIT_CHECK("Run check"),
    /** Deletes saved servers that can no longer be opened. Asks first: it cannot be undone. */
    REMOVE_UNREADABLE("Remove unreadable"),
    /** The same, when there is nothing to delete and only the key has to be made again. */
    RESET_STORAGE_KEY("Make a new key"),
    /** Asks Android's keystore for the key again. Changes nothing, so it does not ask first. */
    RETRY_STORAGE_KEY("Try again")
}

data class PrivacyRow(
    val id: String,
    val title: String,
    val state: CheckState,
    val tone: ProfileTone,
    val evidence: Evidence,
    val detail: String,
    /** The short status shown next to the title. */
    val value: String = state.label,
    val toggle: PrivacyToggle? = null,
    val action: PrivacyAction? = null
) {
    /**
     * Where the answer came from, as shown under the row. A test is named as the source only once
     * it has produced a result; until then the row says that it still needs one.
     */
    val evidenceLabel: String
        get() = when {
            evidence != Evidence.TEST -> evidence.label
            state == CheckState.PASSED || state == CheckState.FAILED -> evidence.label
            else -> "Needs a test"
        }
}

data class PrivacySection(val title: String, val rows: List<PrivacyRow>)

/** The result of asking "what address do sites see through this server?". */
sealed interface ExitCheck {
    data object NotRun : ExitCheck
    data object Running : ExitCheck

    /**
     * @property ownAddresses this phone's own public addresses (IPv4 and IPv6 where it has both),
     *   empty if none could be found.
     * @property exitIp the address seen through the server, blank if nothing came back.
     * @property ownNetworkHasIpv6 whether Android reports a public IPv6 address on the phone's own
     *   network; null when it does not say.
     */
    data class Done(
        val serverKey: String,
        val networkKey: String,
        val atMillis: Long,
        val ownAddresses: List<String>,
        val exitIp: String,
        val exitCountry: String = "",
        val ownNetworkHasIpv6: Boolean? = null
    ) : ExitCheck

    companion object {
        /** A result older than this is no longer shown as current. */
        const val MAX_AGE_MILLIS = 15 * 60 * 1000L

        /** Identifies a server and its exact configuration, so an edited server needs a new test. */
        fun serverKey(server: ServerEntity): String =
            "${server.id}:${server.rawConfigJson.hashCode()}:${server.shareUri.hashCode()}"

        fun isIpv6(address: String): Boolean = address.contains(':')

        /**
         * True when two public addresses belong to the same connection: the same IPv4 address, or
         * IPv6 addresses on the same network (the first 64 bits), since every device on a network
         * has its own IPv6 address.
         */
        fun sameOrigin(a: String, b: String): Boolean {
            val x = literalBytes(a) ?: return false
            val y = literalBytes(b) ?: return false
            if (x.size != y.size) return false
            return if (x.size == 4) x.contentEquals(y) else x.copyOf(8).contentEquals(y.copyOf(8))
        }

        /** The bytes of an IP address literal. Never resolves a name. */
        private fun literalBytes(text: String): ByteArray? {
            val clean = text.trim()
            if (clean.isEmpty() || !clean.all { it.isDigit() || it in "abcdefABCDEF:." }) return null
            if (!clean.contains(':') && clean.count { it == '.' } != 3) return null
            return runCatching { java.net.InetAddress.getByName(clean).address }.getOrNull()
        }
    }
}

data class PrivacyInputs(
    val settings: AppSettingsState,
    val connected: Boolean,
    val androidReport: AndroidVpnReport?,
    val sdkInt: Int,
    val server: ServerEntity?,
    /** The configuration the core would run for [server], when it is not the stored one. */
    val serverConfigJson: String? = null,
    val exitCheck: ExitCheck = ExitCheck.NotRun,
    val networkKey: String = "",
    val strictPrivateDns: Boolean = false,
    val nowMillis: Long = System.currentTimeMillis(),
    /** Whether this build lets the core print warnings at all: see [XrayConfigHardening.harden]. */
    val coreLogAllowed: Boolean = BuildConfig.DEBUG,
    /** How saved servers are protected on this phone; null until the keystore has been asked. */
    val storage: StorageReport? = null
)

/** The three ways the app's privacy settings can be described. Derived, never stored. */
enum class SecurityMode(val title: String, val summary: String) {
    MAXIMUM_PRIVACY(
        "Maximum privacy",
        "While connected, every other app is sent through the VPN, with no exceptions for apps or the local network. " +
            "No connection history is kept and online lookups are off. " +
            "The app's own requests, such as subscription updates, go outside the tunnel."
    ),
    EVERYDAY(
        "Everyday protection",
        "No setting weakens the tunnel or its certificate checks. Some convenience features are in use."
    ),
    ADVANCED(
        "Advanced",
        "One or more settings weaken the protection."
    )
}

object SecurityModes {

    /** Settings that weaken the protection itself. Any one of them means [SecurityMode.ADVANCED]. */
    fun weakenings(settings: AppSettingsState): List<String> = buildList {
        if (!settings.tunMode) add("Proxy mode is on: only apps set up to use the local proxy are protected.")
        if (settings.rootMode) add("Root mode is on: Android's kill switch cannot protect you.")
        if (settings.allowPlainHttpSubscriptions) {
            add("Plain HTTP subscriptions are allowed: anyone on the network can read and replace your server list.")
        }
        if (settings.mirrorsEnabled) {
            add("Download mirrors are on: subscription links are also requested from cdn.jsdelivr.net and raw.githack.com.")
        }
    }

    /** Convenience features that keep the app out of [SecurityMode.MAXIMUM_PRIVACY]. */
    fun conveniences(settings: AppSettingsState): List<String> = buildList {
        if (PrivacyReport.splitTunnelingActive(settings)) add("Split tunneling is on: not every app uses the tunnel.")
        if (settings.bypassesLan) add("Local network traffic goes around the tunnel.")
        if (settings.onlineLookups) add("Online lookups are on.")
        if (settings.usageHistoryEnabled) add("Connection history is kept on this phone.")
    }

    fun of(settings: AppSettingsState): SecurityMode = when {
        weakenings(settings).isNotEmpty() -> SecurityMode.ADVANCED
        conveniences(settings).isNotEmpty() -> SecurityMode.EVERYDAY
        else -> SecurityMode.MAXIMUM_PRIVACY
    }

    /**
     * What no setting can fix. A mode describes the app's settings, so it is always shown together
     * with this: "maximum privacy" must never be read as covering a server that does not encrypt.
     */
    fun serverCaveat(server: ServerEntity?, serverConfigJson: String? = null): String? {
        server ?: return null
        return when (ServerCryptoProfiles.of(server, serverConfigJson).encryption) {
            TunnelEncryption.NOT_ENCRYPTED ->
                "The selected server does not encrypt the tunnel. No setting changes that: choose another server " +
                    "to keep your traffic private on this network."
            else -> null
        }
    }

    /** The mode as one line, for places that have no room for the caveat in full. */
    fun summaryLine(settings: AppSettingsState, server: ServerEntity?, serverConfigJson: String? = null): String =
        of(settings).title + if (serverCaveat(server, serverConfigJson) != null) " · server not encrypted" else ""

    /** What [applyMaximum] will do, in the user's words, so it can be shown before it happens. */
    fun changesForMaximum(settings: AppSettingsState): List<String> = buildList {
        if (!settings.tunMode) add("Switch from proxy mode to VPN mode")
        if (settings.rootMode) add("Turn off root mode")
        if (settings.allowPlainHttpSubscriptions) add("Require HTTPS for subscriptions")
        if (settings.mirrorsEnabled) add("Turn off download mirrors")
        if (settings.perAppProxyEnabled) add("Turn off split tunneling")
        if (settings.bypassesLan) add("Send local network traffic through the tunnel")
        if (settings.onlineLookups) add("Turn off online lookups")
        if (settings.usageHistoryEnabled) add("Turn off connection history and erase what was recorded")
    }

    fun applyMaximum(settings: AppSettingsState): AppSettingsState = applyEveryday(settings).copy(
        perAppProxyEnabled = false,
        routingMode = AppSettingsState.ROUTING_GLOBAL,
        onlineLookups = false,
        usageHistoryEnabled = false
    )

    fun applyEveryday(settings: AppSettingsState): AppSettingsState = settings.copy(
        tunMode = true,
        rootMode = false,
        allowPlainHttpSubscriptions = false,
        mirrorsEnabled = false
    )
}

/**
 * Builds the Privacy Center: every protection, its state, and how the app knows.
 *
 * The app keeps itself out of its own tunnel (that is how the core reaches the server), so it
 * cannot observe what other apps' traffic does. Rows therefore never say "passed" about the live
 * tunnel. They say what Android reports, what the settings imply, or what one explicit test found.
 */
object PrivacyReport {

    fun build(inputs: PrivacyInputs): List<PrivacySection> = listOf(
        PrivacySection("Tunnel", tunnelRows(inputs)),
        PrivacySection("Server", serverRows(inputs)),
        PrivacySection("On this phone", deviceRows(inputs))
    )

    /** True when split tunneling actually changes which traffic enters the tunnel. */
    fun splitTunnelingActive(settings: AppSettingsState): Boolean {
        if (!settings.perAppProxyEnabled) return false
        val ips = if (settings.bypassSelectedApps) settings.splitExcludeIps else settings.splitIncludeIps
        return settings.activeSplitApps.isNotEmpty() || ips.isNotEmpty()
    }

    /** The DNS servers Android is told to use for traffic inside the tunnel. */
    fun tunnelDnsServers(settings: AppSettingsState): List<String> = when {
        settings.netShieldEnabled -> AppSettingsState.netShieldDns(settings.blockAdultContent)
        AppSettingsState.activeCustomDns(settings).isNotEmpty() -> AppSettingsState.activeCustomDns(settings)
        settings.dnsMode.contains("8.8.8.8") -> listOf("8.8.8.8")
        settings.dnsMode.contains("9.9.9.9") -> listOf("9.9.9.9")
        settings.dnsMode.contains("94.140.14.14") -> listOf("94.140.14.14")
        else -> listOf("1.1.1.1")
    }

    private fun resolverName(address: String): String = when {
        address.startsWith("1.1.1.") || address.startsWith("1.0.0.") -> "Cloudflare"
        address.startsWith("8.8.") -> "Google"
        address.startsWith("9.9.9.") || address.startsWith("149.112.112.") -> "Quad9"
        address.startsWith("94.140.") -> "AdGuard"
        else -> ""
    }

    private fun describeDns(servers: List<String>): String {
        val names = servers.map(::resolverName).filter { it.isNotEmpty() }.distinct()
        val list = servers.take(2).joinToString(" and ") + if (servers.size > 2) " and ${servers.size - 2} more" else ""
        return if (names.size == 1) "$list (${names.first()})" else list
    }

    // ---------------------------------------------------------------- tunnel

    private fun tunnelRows(inputs: PrivacyInputs): List<PrivacyRow> {
        val settings = inputs.settings
        return listOf(
            killSwitchRow(inputs),
            alwaysOnRow(inputs),
            fullTunnelRow(settings),
            lanRow(settings),
            ipv6Row(settings),
            dnsRow(inputs)
        )
    }

    /** Why Android's answer is not available, or null when it is. */
    private fun androidUnavailable(inputs: PrivacyInputs, what: String): PrivacyRow? {
        val settings = inputs.settings
        return when {
            settings.rootMode -> PrivacyRow(
                id = what, title = "", state = CheckState.NOT_APPLICABLE, tone = ProfileTone.WARNING,
                evidence = Evidence.SETTINGS,
                detail = "Root mode does not use Android's VPN, so Android cannot enforce this."
            )
            !settings.tunMode -> PrivacyRow(
                id = what, title = "", state = CheckState.NOT_APPLICABLE, tone = ProfileTone.WARNING,
                evidence = Evidence.SETTINGS,
                detail = "Proxy mode does not create a VPN, so Android cannot enforce this."
            )
            inputs.sdkInt < 29 -> PrivacyRow(
                id = what, title = "", state = CheckState.NOT_TESTED, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.ANDROID,
                detail = "This version of Android does not tell apps whether the setting is on. " +
                    "You can check it in Android's VPN settings.",
                action = PrivacyAction.OPEN_VPN_SETTINGS
            )
            !inputs.connected || inputs.androidReport == null -> PrivacyRow(
                id = what, title = "", state = CheckState.NOT_TESTED, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.ANDROID,
                detail = "Android only answers this while the VPN is connected. Connect, then look again.",
                action = PrivacyAction.OPEN_VPN_SETTINGS
            )
            else -> null
        }
    }

    private fun killSwitchRow(inputs: PrivacyInputs): PrivacyRow {
        val title = "Block connections without VPN"
        androidUnavailable(inputs, "kill_switch")?.let { return it.copy(title = title) }
        return if (inputs.androidReport?.lockdown == true) {
            PrivacyRow(
                id = "kill_switch", title = title, state = CheckState.ENABLED, tone = ProfileTone.GOOD,
                evidence = Evidence.ANDROID,
                detail = "Android blocks traffic that does not go through the VPN, including while it starts or reconnects."
            )
        } else {
            PrivacyRow(
                id = "kill_switch", title = title, state = CheckState.OFF, tone = ProfileTone.WARNING,
                evidence = Evidence.ANDROID,
                detail = "If the VPN stops, and before it starts, apps reach the internet directly. To close that gap, " +
                    "turn on Always-on VPN and Block connections without VPN in Android's VPN settings.",
                action = PrivacyAction.OPEN_VPN_SETTINGS
            )
        }
    }

    private fun alwaysOnRow(inputs: PrivacyInputs): PrivacyRow {
        val title = "Always-on VPN"
        androidUnavailable(inputs, "always_on")?.let { return it.copy(title = title) }
        return if (inputs.androidReport?.alwaysOn == true) {
            PrivacyRow(
                id = "always_on", title = title, state = CheckState.ENABLED, tone = ProfileTone.GOOD,
                evidence = Evidence.ANDROID,
                detail = "Android starts the VPN by itself and restarts it if it stops."
            )
        } else {
            PrivacyRow(
                id = "always_on", title = title, state = CheckState.OFF, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.ANDROID,
                detail = "The VPN runs only when you connect it.",
                action = PrivacyAction.OPEN_VPN_SETTINGS
            )
        }
    }

    private fun fullTunnelRow(settings: AppSettingsState): PrivacyRow {
        val title = "Apps using the tunnel"
        if (!settings.tunMode) {
            return PrivacyRow(
                id = "full_tunnel", title = title, state = CheckState.NOT_APPLICABLE, tone = ProfileTone.WARNING,
                evidence = Evidence.SETTINGS,
                detail = "Proxy mode: only apps you point at 127.0.0.1:${XrayConfigHardening.SOCKS_PORT} use the server."
            )
        }
        if (!splitTunnelingActive(settings)) {
            return PrivacyRow(
                id = "full_tunnel", title = title, state = CheckState.ENABLED, tone = ProfileTone.GOOD,
                evidence = Evidence.SETTINGS, value = "All apps",
                detail = "Every app is routed into the tunnel. The one exception is Nothing VPN itself: its own requests " +
                    "have to go around the tunnel, because that is how the tunnel reaches the server."
            )
        }
        val apps = settings.activeSplitApps.size
        val ips = (if (settings.bypassSelectedApps) settings.splitExcludeIps else settings.splitIncludeIps).size
        val parts = listOfNotNull(
            "$apps ${if (apps == 1) "app" else "apps"}".takeIf { apps > 0 },
            "$ips ${if (ips == 1) "address" else "addresses"}".takeIf { ips > 0 }
        ).joinToString(" and ")
        return if (settings.bypassSelectedApps) {
            PrivacyRow(
                id = "full_tunnel", title = title, state = CheckState.OFF, tone = ProfileTone.WARNING,
                evidence = Evidence.SETTINGS, value = "Some bypass",
                detail = "Split tunneling lets $parts go around the tunnel. They use your normal connection and your own address.",
                action = PrivacyAction.OPEN_SPLIT_TUNNELING
            )
        } else {
            PrivacyRow(
                id = "full_tunnel", title = title, state = CheckState.OFF, tone = ProfileTone.WARNING,
                evidence = Evidence.SETTINGS, value = "Selected only",
                detail = "Split tunneling sends only $parts through the tunnel. Everything else uses your normal " +
                    "connection and your own address.",
                action = PrivacyAction.OPEN_SPLIT_TUNNELING
            )
        }
    }

    private fun lanRow(settings: AppSettingsState): PrivacyRow {
        val title = "Local network bypass"
        return when {
            !settings.tunMode -> PrivacyRow(
                id = "lan", title = title, state = CheckState.NOT_APPLICABLE, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.SETTINGS, detail = "Proxy mode does not route the phone's traffic."
            )
            settings.bypassesLan -> PrivacyRow(
                id = "lan", title = title, state = CheckState.ENABLED, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.SETTINGS,
                detail = "Traffic to printers, speakers and other devices on your local network goes to them directly, " +
                    "not through the server."
            )
            else -> PrivacyRow(
                id = "lan", title = title, state = CheckState.OFF, tone = ProfileTone.GOOD,
                evidence = Evidence.SETTINGS,
                detail = "Traffic to local network addresses is sent into the tunnel like everything else."
            )
        }
    }

    private fun ipv6Row(settings: AppSettingsState): PrivacyRow {
        val title = "IPv6"
        val onlyListedAddresses = settings.perAppProxyEnabled && !settings.bypassSelectedApps &&
            settings.splitIncludeIps.isNotEmpty()
        return when {
            !settings.tunMode -> PrivacyRow(
                id = "ipv6", title = title, state = CheckState.NOT_APPLICABLE, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.SETTINGS, detail = "Proxy mode does not route the phone's traffic."
            )
            onlyListedAddresses -> PrivacyRow(
                id = "ipv6", title = title, state = CheckState.NOT_APPLICABLE, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.SETTINGS,
                detail = "Split tunneling routes only the addresses you listed into the tunnel."
            )
            settings.ipv6Enabled -> PrivacyRow(
                id = "ipv6", title = title, state = CheckState.ENABLED, tone = ProfileTone.GOOD,
                evidence = Evidence.SETTINGS, value = "Tunnelled",
                detail = "IPv6 traffic is sent through the server. If the server has no IPv6 those connections fail. " +
                    "They do not go around the tunnel."
            )
            else -> PrivacyRow(
                id = "ipv6", title = title, state = CheckState.ENABLED, tone = ProfileTone.GOOD,
                evidence = Evidence.SETTINGS, value = "Blocked",
                detail = "IPv6 traffic is taken into the tunnel and dropped there, so it cannot go around a server that " +
                    "has no IPv6."
            )
        }
    }

    private fun dnsRow(inputs: PrivacyInputs): PrivacyRow {
        val settings = inputs.settings
        val title = "DNS"
        if (!settings.tunMode) {
            return PrivacyRow(
                id = "dns", title = title, state = CheckState.NOT_APPLICABLE, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.SETTINGS,
                detail = "In proxy mode each app resolves names its own way. Apps that hand the name to the proxy have it " +
                    "resolved by the server."
            )
        }
        val where = if (inputs.strictPrivateDns) {
            "Android's Private DNS is on and replaces the DNS this VPN sets. Those lookups are encrypted to your " +
                "Private DNS provider and still travel inside the tunnel."
        } else {
            "Apps are told to use ${describeDns(tunnelDnsServers(settings))}, and those lookups travel inside the tunnel."
        }
        return PrivacyRow(
            id = "dns", title = title, state = CheckState.ENABLED, tone = ProfileTone.GOOD,
            evidence = Evidence.SETTINGS, value = "In tunnel",
            detail = "$where Not leak-tested: Nothing VPN sits outside its own tunnel and cannot watch other apps' " +
                "lookups. A DNS leak test in your browser can confirm it."
        )
    }

    // ---------------------------------------------------------------- server

    private fun serverRows(inputs: PrivacyInputs): List<PrivacyRow> {
        val profile = inputs.server?.let { ServerCryptoProfiles.of(it, inputs.serverConfigJson) }
        return listOf(encryptionRow(profile), certificateRow(profile), exitRow(inputs))
    }

    private fun encryptionRow(profile: ServerCryptoProfile?): PrivacyRow {
        val title = "Tunnel encryption"
        if (profile == null) {
            return PrivacyRow(
                id = "encryption", title = title, state = CheckState.NOT_APPLICABLE, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.SERVER_CONFIG, detail = "No server is selected."
            )
        }
        val firstWarning = profile.warnings.firstOrNull()
        return when (profile.encryption) {
            TunnelEncryption.ENCRYPTED -> PrivacyRow(
                id = "encryption", title = title, state = CheckState.ENABLED,
                tone = if (firstWarning == null) ProfileTone.GOOD else ProfileTone.WARNING,
                evidence = Evidence.SERVER_CONFIG, value = "Encrypted",
                detail = "${profile.headline}. ${profile.protocol} over ${profile.transport}." +
                    (firstWarning?.let { " $it" } ?: ""),
                action = PrivacyAction.OPEN_SERVER_PROFILE
            )
            TunnelEncryption.NOT_ENCRYPTED -> PrivacyRow(
                id = "encryption", title = title, state = CheckState.OFF, tone = ProfileTone.BAD,
                evidence = Evidence.SERVER_CONFIG, value = "Not encrypted",
                detail = firstWarning ?: "This server does not encrypt the tunnel.",
                action = PrivacyAction.OPEN_SERVER_PROFILE
            )
            TunnelEncryption.UNKNOWN -> PrivacyRow(
                id = "encryption", title = title, state = CheckState.NOT_TESTED, tone = ProfileTone.WARNING,
                evidence = Evidence.SERVER_CONFIG, value = if (profile.supported) "Unknown" else "Will not connect",
                detail = firstWarning ?: "The app cannot tell how this server protects the link.",
                action = PrivacyAction.OPEN_SERVER_PROFILE
            )
        }
    }

    private fun certificateRow(profile: ServerCryptoProfile?): PrivacyRow = PrivacyRow(
        id = "certificates", title = "Certificate checks", state = CheckState.ENABLED, tone = ProfileTone.GOOD,
        evidence = Evidence.DESIGN, value = "Always on",
        detail = "The app always checks a TLS server's certificate and refuses the connection if it is not valid. " +
            "There is no setting to turn this off." +
            if (profile?.requestedInsecureTls == true) " This server asked to skip the check. The request is ignored." else ""
    )

    private fun exitRow(inputs: PrivacyInputs): PrivacyRow {
        val title = "Exit address"
        val server = inputs.server ?: return PrivacyRow(
            id = "exit", title = title, state = CheckState.NOT_APPLICABLE, tone = ProfileTone.NEUTRAL,
            evidence = Evidence.TEST, detail = "No server is selected."
        )
        val howItWorks = "The check asks an address service (ipwho.is, or api.ip.sb if that fails) which address it " +
            "sees: directly from this phone, and again through this server."
        return when (val check = inputs.exitCheck) {
            ExitCheck.Running -> PrivacyRow(
                id = "exit", title = title, state = CheckState.NOT_TESTED, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.TEST, value = "Testing…", detail = howItWorks
            )
            ExitCheck.NotRun -> PrivacyRow(
                id = "exit", title = title, state = CheckState.NOT_TESTED, tone = ProfileTone.NEUTRAL,
                evidence = Evidence.TEST,
                detail = "Find out which address sites see when traffic goes through this server. $howItWorks",
                action = PrivacyAction.RUN_EXIT_CHECK
            )
            is ExitCheck.Done -> {
                val stale = when {
                    check.serverKey != ExitCheck.serverKey(server) -> "The last result was for a different server or configuration."
                    check.networkKey != inputs.networkKey -> "The network has changed since the last test."
                    inputs.nowMillis - check.atMillis > ExitCheck.MAX_AGE_MILLIS -> "The last result is more than 15 minutes old."
                    else -> null
                }
                if (stale != null) {
                    return PrivacyRow(
                        id = "exit", title = title, state = CheckState.NOT_TESTED, tone = ProfileTone.NEUTRAL,
                        evidence = Evidence.TEST, detail = "$stale $howItWorks", action = PrivacyAction.RUN_EXIT_CHECK
                    )
                }
                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(check.atMillis))
                val scope = " Tested at $time on a separate connection through this server. It shows what the server does, " +
                    "not that every app is using the tunnel."
                val place = if (check.exitCountry.isBlank()) "" else " (${check.exitCountry})"
                val exit = check.exitIp
                val own = check.ownAddresses.filter { it.isNotBlank() }
                val exitIsV6 = ExitCheck.isIpv6(exit)
                val match = own.firstOrNull { ExitCheck.sameOrigin(exit, it) }
                // Only an address of the same kind can be compared: an IPv4 address never equals an IPv6 one.
                val comparable = own.firstOrNull { ExitCheck.isIpv6(it) == exitIsV6 }
                val phoneHasNoSuchAddress = exitIsV6 && check.ownNetworkHasIpv6 == false
                when {
                    exit.isBlank() -> PrivacyRow(
                        id = "exit", title = title, state = CheckState.FAILED, tone = ProfileTone.BAD,
                        evidence = Evidence.TEST,
                        detail = "Nothing came back through this server, so the app could not see its exit address.$scope",
                        action = PrivacyAction.RUN_EXIT_CHECK
                    )
                    own.isEmpty() -> PrivacyRow(
                        id = "exit", title = title, state = CheckState.NOT_TESTED, tone = ProfileTone.NEUTRAL,
                        evidence = Evidence.TEST, value = "Incomplete",
                        detail = "Sites reached through this server see $exit$place. The app could not find this " +
                            "phone's own address to compare it with.$scope",
                        action = PrivacyAction.RUN_EXIT_CHECK
                    )
                    match != null -> PrivacyRow(
                        id = "exit", title = title, state = CheckState.FAILED, tone = ProfileTone.BAD,
                        evidence = Evidence.TEST,
                        detail = if (match.equals(exit, ignoreCase = true)) {
                            "Sites reached through this server see your own address, $match. This server does not hide it.$scope"
                        } else {
                            "Sites reached through this server see $exit, which is on the same network as this phone " +
                                "($match). This server does not hide where you are.$scope"
                        },
                        action = PrivacyAction.RUN_EXIT_CHECK
                    )
                    comparable != null || phoneHasNoSuchAddress -> PrivacyRow(
                        id = "exit", title = title, state = CheckState.PASSED, tone = ProfileTone.GOOD,
                        evidence = Evidence.TEST,
                        detail = "Sites reached through this server see $exit$place instead of your address, " +
                            "${comparable ?: own.first()}.$scope",
                        action = PrivacyAction.RUN_EXIT_CHECK
                    )
                    else -> PrivacyRow(
                        id = "exit", title = title, state = CheckState.NOT_TESTED, tone = ProfileTone.NEUTRAL,
                        evidence = Evidence.TEST, value = "Incomplete",
                        detail = "Sites reached through this server see $exit$place, an ${kind(exitIsV6)} address. The app " +
                            "found only this phone's ${kind(!exitIsV6)} address, ${own.first()}, so it could not compare " +
                            "like with like.$scope",
                        action = PrivacyAction.RUN_EXIT_CHECK
                    )
                }
            }
        }
    }

    private fun kind(ipv6: Boolean) = if (ipv6) "IPv6" else "IPv4"

    // ---------------------------------------------------------------- this phone

    private fun deviceRows(inputs: PrivacyInputs): List<PrivacyRow> {
        val settings = inputs.settings
        val lookupHosts = PrivacySwitches.ADDRESS_LOOKUP_HOSTS.sorted().joinToString(", ")
        val speedHosts = PrivacySwitches.SPEED_TEST_HOSTS.sorted().joinToString(", ")
        return listOf(
            if (settings.onlineLookups) {
                PrivacyRow(
                    id = "lookups", title = "Online lookups", state = CheckState.ENABLED, tone = ProfileTone.WARNING,
                    evidence = Evidence.SETTINGS, toggle = PrivacyToggle.ONLINE_LOOKUPS,
                    detail = "To show your address, place servers on the map and rank them, the app sends your public " +
                        "address and your servers' addresses to $lookupHosts, and downloads a test file from " +
                        "$speedHosts, directly and through servers being ranked. The direct requests go outside the tunnel."
                )
            } else {
                PrivacyRow(
                    id = "lookups", title = "Online lookups", state = CheckState.OFF, tone = ProfileTone.GOOD,
                    evidence = Evidence.SETTINGS, toggle = PrivacyToggle.ONLINE_LOOKUPS,
                    detail = "The app does not look up your address or your servers' locations and runs no speed " +
                        "tests. A location is shown only when a subscription names it."
                )
            },
            if (settings.usageHistoryEnabled) {
                PrivacyRow(
                    id = "history", title = "Connection history", state = CheckState.ENABLED, tone = ProfileTone.NEUTRAL,
                    evidence = Evidence.SETTINGS, toggle = PrivacyToggle.USAGE_HISTORY,
                    detail = "Session times, server names and data totals are kept on this phone, unencrypted, for up to " +
                        "100 sessions and 90 days. They never leave the phone. Turning this off erases them."
                )
            } else {
                PrivacyRow(
                    id = "history", title = "Connection history", state = CheckState.OFF, tone = ProfileTone.GOOD,
                    evidence = Evidence.SETTINGS, toggle = PrivacyToggle.USAGE_HISTORY,
                    detail = "Nothing about your sessions is written to storage."
                )
            },
            savedServersRow(inputs.storage),
            if (settings.allowPlainHttpSubscriptions) {
                PrivacyRow(
                    id = "plain_http", title = "Plain HTTP subscriptions", state = CheckState.ENABLED,
                    tone = ProfileTone.WARNING, evidence = Evidence.SETTINGS,
                    toggle = PrivacyToggle.PLAIN_HTTP_SUBSCRIPTIONS,
                    detail = "Subscription links may use unencrypted HTTP. Anyone on the network can read your server list " +
                        "and replace it with their own. An HTTPS link is still never redirected to plain HTTP."
                )
            } else {
                PrivacyRow(
                    id = "plain_http", title = "Plain HTTP subscriptions", state = CheckState.OFF,
                    tone = ProfileTone.GOOD, evidence = Evidence.SETTINGS,
                    toggle = PrivacyToggle.PLAIN_HTTP_SUBSCRIPTIONS,
                    detail = "Subscription links must use HTTPS, and a redirect to plain HTTP is refused."
                )
            },
            if (settings.tunMode) {
                PrivacyRow(
                    id = "local_port", title = "Local proxy port", state = CheckState.OFF, tone = ProfileTone.GOOD,
                    evidence = Evidence.DESIGN, value = "None",
                    detail = "While connected, the core opens no listening port, so other apps on this phone cannot use " +
                        "or probe it. Server speed and location tests open one on this phone only, for a few seconds."
                )
            } else {
                PrivacyRow(
                    id = "local_port", title = "Local proxy port", state = CheckState.ENABLED, tone = ProfileTone.WARNING,
                    evidence = Evidence.SETTINGS, value = "Open",
                    detail = "127.0.0.1:${XrayConfigHardening.SOCKS_PORT} (SOCKS) and 127.0.0.1:${XrayConfigHardening.HTTP_PORT} " +
                        "(HTTP) accept connections from any app on this phone, without a password."
                )
            },
            PrivacyRow(
                id = "traffic_log", title = "Traffic log", state = CheckState.OFF, tone = ProfileTone.GOOD,
                evidence = Evidence.DESIGN,
                detail = if (inputs.coreLogAllowed) {
                    "The core's access log and DNS log are switched off, so it keeps no record of the sites you visit. " +
                        "This is a debug build: the core's warnings and errors still go to Android's system log."
                } else {
                    "The core's own log is switched off completely: no access log, no DNS log and no warnings. " +
                        "It keeps no record of the sites you visit."
                }
            ),
            PrivacyRow(
                id = "analytics", title = "Analytics and ads", state = CheckState.OFF, tone = ProfileTone.GOOD,
                evidence = Evidence.DESIGN, value = "None",
                detail = "The app contains no analytics, advertising or crash-reporting code. It has no account and no " +
                    "server of its own."
            )
        )
    }

    /** "2 servers and 1 subscription", for what cannot be opened. */
    private fun unreadableItems(storage: StorageReport): String {
        fun count(n: Int, one: String) = "$n $one" + if (n == 1) "" else "s"
        return listOfNotNull(
            count(storage.unreadableServers, "saved server").takeIf { storage.unreadableServers > 0 },
            count(storage.unreadableSubscriptions, "subscription").takeIf { storage.unreadableSubscriptions > 0 }
        ).joinToString(" and ")
    }

    /**
     * What the server list says above itself when it is not the whole truth: saved servers that
     * cannot be opened are in no list, and while their key cannot be used nothing can be added
     * either. Null when there is nothing to say, which is nearly always.
     */
    fun serverListNotice(storage: StorageReport?): String? {
        storage ?: return null
        val unreadable = unreadableItems(storage)
        val one = storage.unreadable == 1
        return when (storage.state) {
            StorageState.KEY_UNREADABLE ->
                (if (storage.unreadable > 0) "$unreadable cannot be opened right now" else "Saved servers cannot be opened right now") +
                    ": Android's keystore is not handing over their key. Nothing has been deleted. Nothing new can be " +
                    "saved until the key is back. See Settings, Privacy Center."
            StorageState.KEY_LOST ->
                (if (storage.unreadable > 0) "$unreadable can no longer be opened: the key is gone" else "The key for saved servers is gone") +
                    ". Nothing new can be saved until a new key is made in Settings, Privacy Center."
            StorageState.ENCRYPTED, StorageState.KEYSTORE_UNAVAILABLE ->
                if (storage.unreadable > 0) {
                    "$unreadable cannot be opened and ${if (one) "is" else "are"} not listed. See Settings, Privacy Center."
                } else {
                    null
                }
        }
    }

    /**
     * How the secrets of saved servers are kept. It says "encrypted" only while the keystore has
     * actually handed over the key in this run of the app, and names what is left unencrypted.
     */
    private fun savedServersRow(storage: StorageReport?): PrivacyRow {
        val title = "Saved servers"
        storage ?: return PrivacyRow(
            id = "storage", title = title, state = CheckState.NOT_TESTED, tone = ProfileTone.NEUTRAL,
            evidence = Evidence.ANDROID, value = "Checking",
            detail = "Asking Android's keystore for the key that protects saved servers."
        )
        val unreadable = unreadableItems(storage)
        val one = storage.unreadable == 1
        val are = if (one) "is" else "are"
        val they = if (one) "it" else "they"
        val them = if (one) "it" else "them"
        return when (storage.state) {
            StorageState.ENCRYPTED -> {
                val key = when (storage.protection) {
                    KeyProtection.STRONGBOX, KeyProtection.SECURE_HARDWARE ->
                        "The key is held by ${storage.protection.label}, which does not let it be copied out, so a " +
                            "copy of the app's files does not reveal them."
                    KeyProtection.SOFTWARE, KeyProtection.UNKNOWN ->
                        "The key is kept by ${storage.protection.label}, apart from the app's files. Android does not " +
                            "report hardware protection for it on this phone."
                }
                if (storage.unreadable == 0) {
                    PrivacyRow(
                        id = "storage", title = title, state = CheckState.ENABLED, tone = ProfileTone.GOOD,
                        evidence = Evidence.ANDROID, value = "Encrypted",
                        detail = "Server passwords and keys, share links, subscription links and the running tunnel's " +
                            "configuration are encrypted before they are written to storage. $key Server addresses and " +
                            "names are not encrypted. None of this stops someone who holds this phone unlocked."
                    )
                } else {
                    PrivacyRow(
                        id = "storage", title = title, state = CheckState.ENABLED, tone = ProfileTone.WARNING,
                        evidence = Evidence.ANDROID, value = "Encrypted, some unreadable",
                        action = PrivacyAction.REMOVE_UNREADABLE,
                        detail = "$unreadable $are encrypted with a key this phone no longer has, so $they cannot be " +
                            "opened and $are not in your lists. Everything else is encrypted and readable as usual. " +
                            "Remove $them to clear $them from storage, then add what you need again."
                    )
                }
            }
            // Out of reach, and a restart of the phone has not been tried since: it may well come
            // back, so nothing here can delete anything.
            StorageState.KEY_UNREADABLE -> if (!storage.restartDidNotHelp) {
                PrivacyRow(
                    id = "storage", title = title, state = CheckState.OFF, tone = ProfileTone.BAD,
                    evidence = Evidence.ANDROID, value = "Key unavailable",
                    action = PrivacyAction.RETRY_STORAGE_KEY,
                    detail = "Android's keystore did not hand over the key for your saved servers" +
                        (if (storage.unreadable > 0) ", so $unreadable cannot be opened right now and $are not in your lists" else "") +
                        ". Nothing has been deleted, and nothing can be removed from here while the key may still come " +
                        "back. Restarting the phone often fixes this. Until the key is back nothing new is saved, " +
                        "because the app stores no password or key unencrypted while a key exists."
                )
            } else {
                PrivacyRow(
                    id = "storage", title = title, state = CheckState.OFF, tone = ProfileTone.BAD,
                    evidence = Evidence.ANDROID, value = "Key unavailable",
                    action = if (storage.unreadable > 0) PrivacyAction.REMOVE_UNREADABLE else PrivacyAction.RESET_STORAGE_KEY,
                    detail = "Android's keystore is still not handing over the key for your saved servers, after the " +
                        "phone was restarted" +
                        (if (storage.unreadable > 0) ", so $unreadable cannot be opened and $are not in your lists" else "") +
                        ". Nothing has been deleted, and until this is fixed nothing new is saved. " +
                        "If you do not expect the key to come back, " +
                        (if (storage.unreadable > 0) "remove $them to start again with a new key, then add your servers again." else "make a new key.")
                )
            }
            StorageState.KEY_LOST -> PrivacyRow(
                id = "storage", title = title, state = CheckState.OFF, tone = ProfileTone.BAD,
                evidence = Evidence.ANDROID, value = "Key lost",
                action = if (storage.unreadable > 0) PrivacyAction.REMOVE_UNREADABLE else PrivacyAction.RESET_STORAGE_KEY,
                detail = "The key for your saved servers is gone: Android's keystore no longer has it, or the part of " +
                    "it that is kept with the app is damaged" +
                    (if (storage.unreadable > 0) ". So $unreadable can no longer be opened and $are not in your lists" else "") +
                    ". Nothing has been deleted, and until there is a new key nothing new is saved. " +
                    (if (storage.unreadable > 0) "Remove $them to start again with a new key, then add your servers again." else "Make a new key to add servers again.")
            )
            StorageState.KEYSTORE_UNAVAILABLE -> PrivacyRow(
                id = "storage", title = title, state = CheckState.OFF, tone = ProfileTone.WARNING,
                evidence = Evidence.ANDROID, value = "Not encrypted",
                detail = "Android's keystore on this phone could not make a key, so server passwords and links are " +
                    "stored unencrypted in the app's private storage, as they were in earlier versions. Other apps " +
                    "cannot read that storage unless the phone is rooted. The app asks the keystore again each time " +
                    "it starts and each time it saves something, and encrypts everything once a key can be made."
            )
        }
    }
}

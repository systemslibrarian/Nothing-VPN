package com.nothing.vpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import com.nothing.vpn.BuildConfig
import com.nothing.vpn.MainActivity
import com.nothing.vpn.R
import com.nothing.vpn.data.ActiveTunnelSnapshot
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.ProbeUrls
import com.nothing.vpn.data.SavedTunnel
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.data.UsageSession
import com.nothing.vpn.data.UsageStore
import com.nothing.vpn.data.VpnDatabase
import com.nothing.vpn.data.VpnPreferencesStore
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

data class TunnelTrafficSnapshot(
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val uploadBytesPerSec: Long = 0L,
    val downloadBytesPerSec: Long = 0L,
    val elapsedSeconds: Long = 0L
)

/** What Android says about this VPN, as opposed to what the app believes. */
data class AndroidVpnReport(
    /** Android restarts the VPN by itself ("Always-on VPN"). */
    val alwaysOn: Boolean,
    /** Android blocks traffic that does not go through the VPN ("Block connections without VPN"). */
    val lockdown: Boolean,
    val atMillis: Long
)

class XrayVpnService : VpnService() {

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nothing-vpn-worker")
    }
    private val statsScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "nothing-vpn-stats").apply { isDaemon = true }
    }
    private val commandGeneration = AtomicInteger(0)

    /** The number Android gave the most recent start it delivered to [onStartCommand]. */
    @Volatile
    private var lastStartId = 0

    /** The command in charge: its number, and the newest start Android had delivered when it took over. */
    private class Command(val gen: Int, val startId: Int)

    @Volatile
    private var inCharge = Command(0, 0)

    /**
     * Stops the service on behalf of the command numbered [gen], unless that command is no longer
     * the last word.
     *
     * It is not when a newer command has taken over: that one decides for itself. And it is not
     * when Android has a newer start on its way that has not been delivered yet. Android is told
     * which start the stop is for, and refuses it when there is a newer one. Stopping regardless
     * would end the service under that start before it could show its notification, which Android
     * answers by crashing the app.
     */
    @VisibleForTesting
    internal fun stopUnlessStartedAgain(gen: Int) {
        val command = inCharge
        if (command.gen == gen) stopSelfResult(command.startId)
    }

    /** Tests only. The number of the command in charge. */
    @VisibleForTesting
    internal fun commandInChargeForTest(): Int = commandGeneration.get()

    /**
     * Tests only. Runs [task] on the worker, in line with the starts and the cleanups, the way a
     * check of the tunnel that cannot be interrupted keeps the worker busy.
     */
    @VisibleForTesting
    internal fun runOnWorkerForTest(task: () -> Unit) {
        worker.execute(task)
    }

    /** Wakes a start that is waiting for a network, for the server or for the keystore. */
    private val startupWake = WakeSignal(SystemClock::elapsedRealtime)

    private val waitLock = Any()

    /**
     * Every command that replaces or cancels the work in hand takes a new number here. The work
     * compares its own number with the current one to find out that it is no longer wanted, and is
     * woken in case it was waiting. What the replaced work was waiting for no longer applies.
     */
    private fun nextGeneration(): Int {
        val gen = synchronized(waitLock) {
            val next = commandGeneration.incrementAndGet()
            inCharge = Command(next, lastStartId)
            _startupWait.value = null
            next
        }
        startupWake.wake()
        return gen
    }

    /**
     * Says what the start numbered [gen] is waiting for, or with null that it waits no longer.
     * Does nothing once that start has been replaced: the state then belongs to its successor.
     *
     * @return false when the start has been replaced
     */
    private fun setStartupWait(gen: Int, wait: StartupWait?): Boolean {
        val changed = synchronized(waitLock) {
            if (commandGeneration.get() != gen) return false
            val before = _startupWait.value
            _startupWait.value = wait
            before != wait
        }
        // The tile and the widget show the wait, and a tap on them cancels it.
        if (changed) NothingTileService.requestTileUpdate(applicationContext)
        return true
    }

    @Volatile
    private var vpnInterface: ParcelFileDescriptor? = null

    @Volatile
    private var coreController: CoreController? = null

    @Volatile
    private var statsTask: ScheduledFuture<*>? = null

    @Volatile
    private var activeIncludeDirectStats = false

    @Volatile
    private var networkMonitor: NetworkMonitor? = null

    @Volatile private var rootCore: RootXrayCore? = null

    @Volatile
    private var activeHost: String = ""

    @Volatile
    private var activePort: Int = 443

    @Volatile
    private var isFailoverInProgress = false

    private enum class NState { Idle, Connecting, Connected, Reconnecting }

    @Volatile private var notifState = NState.Idle
    @Volatile private var notifCountry = ""
    @Volatile private var notifSubtitle = ""
    @Volatile private var notifDetail = ""
    @Volatile private var lastTrafficNotifAt = 0L

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val usageLock = Any()
    private var usageSessionStart = 0L
    private var usageSessionServer = ""
    private var usageSessionUp = 0L
    private var usageSessionDown = 0L
    private var usagePendingUp = 0L
    private var usagePendingDown = 0L
    private var usageLastFlush = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_DISCONNECT) {
            appendLog("Disconnect requested by user")
            notifState = NState.Idle
            getSystemService(NotificationManager::class.java)?.cancel(ERROR_NOTIFICATION_ID)
            val gen = nextGeneration()
            clearLastError()
            setConnectStage(0)
            _isServiceRunning.value = false
            _trafficSnapshot.value = TunnelTrafficSnapshot()
            NothingTileService.requestTileUpdate(applicationContext)
            NothingJobScheduler.scheduleCatchUpRefresh(applicationContext)
            enqueueCleanup(expectedGen = gen, stopServiceAfter = true)
            return START_NOT_STICKY
        }

        val isExplicitConnect = intent?.action == ACTION_CONNECT
        // Nobody in the app asked for this start. Android did (Always-on VPN, or bringing the
        // service back after it was killed), or the phone has just started. Nobody is there to
        // read an error either, so such a start keeps trying instead of giving up: see LiveCheck.
        val unattended = !isExplicitConnect || intent.getBooleanExtra(EXTRA_UNATTENDED, false)
        val saved: SavedTunnel? = if (!isExplicitConnect) {
            VpnPreferencesStore(applicationContext).savedTunnel()
        } else {
            null
        }
        if (saved is SavedTunnel.Locked) return startOnceUnlocked(saved)
        val fallbackSnapshot: ActiveTunnelSnapshot? = (saved as? SavedTunnel.Ready)?.snapshot

        val country = intent?.getStringExtra(EXTRA_SERVER_COUNTRY)
            ?: fallbackSnapshot?.country
            ?: "Server"
        val host = intent?.getStringExtra(EXTRA_SERVER_HOST)
            ?: fallbackSnapshot?.host.orEmpty()
        val port = intent?.getIntExtra(EXTRA_SERVER_PORT, fallbackSnapshot?.port ?: 443)
            ?: (fallbackSnapshot?.port ?: 443)
        val protocol = intent?.getStringExtra(EXTRA_SERVER_PROTOCOL)
            ?: fallbackSnapshot?.protocol
            ?: "VLESS (V2Ray)"
        val xrayJson = intent?.getStringExtra(EXTRA_XRAY_JSON)
            ?: fallbackSnapshot?.xrayJson.orEmpty()
        val tunMode = intent?.getBooleanExtra(EXTRA_TUN_MODE, fallbackSnapshot?.tunMode ?: true)
            ?: (fallbackSnapshot?.tunMode ?: true)
        val enableIpv6 = intent?.getBooleanExtra(EXTRA_ENABLE_IPV6, fallbackSnapshot?.enableIpv6 ?: false)
            ?: (fallbackSnapshot?.enableIpv6 ?: false)
        val dnsMode = intent?.getStringExtra(EXTRA_DNS_MODE)
            ?: fallbackSnapshot?.dnsMode
            ?: "Auto (DoH)"
        val routingMode = intent?.getStringExtra(EXTRA_ROUTING_MODE)
            ?: fallbackSnapshot?.routingMode
            ?: "Global"
        val perAppProxyEnabled = intent?.getBooleanExtra(
            EXTRA_PER_APP_PROXY_ENABLED,
            fallbackSnapshot?.perAppProxyEnabled ?: false
        ) ?: (fallbackSnapshot?.perAppProxyEnabled ?: false)
        val bypassSelectedApps = intent?.getBooleanExtra(
            EXTRA_BYPASS_SELECTED_APPS,
            fallbackSnapshot?.bypassSelectedApps ?: false
        ) ?: (fallbackSnapshot?.bypassSelectedApps ?: false)
        val selectedAppPackages = intent?.getStringArrayListExtra(EXTRA_SELECTED_APP_PACKAGES)?.toSet()
            ?: fallbackSnapshot?.selectedAppPackages
            ?: emptySet()

        val netShieldEnabled = intent?.getBooleanExtra(
            EXTRA_NETSHIELD_ENABLED,
            fallbackSnapshot?.netShieldEnabled ?: false
        ) ?: (fallbackSnapshot?.netShieldEnabled ?: false)
        val blockAdultContent = intent?.getBooleanExtra(
            EXTRA_BLOCK_ADULT_CONTENT,
            fallbackSnapshot?.blockAdultContent ?: false
        ) ?: (fallbackSnapshot?.blockAdultContent ?: false)
        val splitExcludeIps = intent?.getStringArrayListExtra(EXTRA_SPLIT_EXCLUDE_IPS)?.toList()
            ?: fallbackSnapshot?.splitExcludeIps
            ?: emptyList()
        val splitIncludeIps = intent?.getStringArrayListExtra(EXTRA_SPLIT_INCLUDE_IPS)?.toList()
            ?: fallbackSnapshot?.splitIncludeIps
            ?: emptyList()

        val rootModeOn = VpnPreferencesStore(applicationContext).loadSettings().rootMode
        if (tunMode && !rootModeOn && prepare(this) != null) {
            refuse(startId, country, "VPN permission denied")
            return START_NOT_STICKY
        }
        if (host.isBlank() || xrayJson.isBlank()) {
            refuse(startId, country, if (saved is SavedTunnel.Unreadable) MSG_SAVED_UNREADABLE else "Server has no usable config")
            return START_NOT_STICKY
        }

        val gen = nextGeneration()
        clearLastError()
        setConnectStage(1)
        _isServiceRunning.value = false
        _trafficSnapshot.value = TunnelTrafficSnapshot()
        appendLog(
            "Starting tunnel -> $country ($host:$port) · " +
                "${if (tunMode) "TUN" else "Proxy"} · DNS=$dnsMode · Route=$routingMode"
        )

        val subtitle = if (tunMode) "$protocol · $host" else "Proxy 127.0.0.1:10808 · $host"
        if (!ensureForeground(country, subtitle)) {
            stopUnlessStartedAgain(gen)
            return START_NOT_STICKY
        }
        // From here until it has connected or ended, a start nobody is watching shows as on its
        // way: on the tile, on the widget and in the app, where a tap then cancels it. Without
        // this they would show the VPN as off during the first check, and a tap would start a
        // second, one-check connection in place of the one that keeps trying.
        if (unattended) setStartupWait(gen, StartupWait.STARTING)

        try {
            worker.execute {
                try {
                    startTunnelInternal(
                        gen = gen,
                        country = country,
                        host = host,
                        port = port,
                        protocol = protocol,
                        xrayJson = xrayJson,
                        tunMode = tunMode,
                        enableIpv6 = enableIpv6,
                        dnsMode = dnsMode,
                        routingMode = routingMode,
                        perAppProxyEnabled = perAppProxyEnabled,
                        bypassSelectedApps = bypassSelectedApps,
                        selectedAppPackages = selectedAppPackages,
                        netShieldEnabled = netShieldEnabled,
                        blockAdultContent = blockAdultContent,
                        splitExcludeIps = splitExcludeIps,
                        splitIncludeIps = splitIncludeIps,
                        unattended = unattended
                    )
                } finally {
                    if (unattended) setStartupWait(gen, null)
                }
            }
        } catch (e: Exception) {
            fail("Couldn't schedule VPN worker: ${e.message}")
            stopUnlessStartedAgain(gen)
            return START_NOT_STICKY
        }

        return START_STICKY
    }

    /**
     * Android started the VPN, and the saved connection is encrypted with a key the keystore is
     * not handing over yet. Right after the phone starts that can take a moment. Shows that the
     * VPN is on its way and connects as soon as the key is there.
     */
    private fun startOnceUnlocked(locked: SavedTunnel.Locked): Int {
        val gen = nextGeneration()
        clearLastError()
        setConnectStage(1)
        _isServiceRunning.value = false
        _trafficSnapshot.value = TunnelTrafficSnapshot()
        appendLog("The saved connection is encrypted and Android's keystore is not ready yet. Waiting for it.")
        if (!ensureForeground(locked.country, StartupWait.KEYSTORE.notice)) {
            stopUnlessStartedAgain(gen)
            return START_NOT_STICKY
        }
        setStartupWait(gen, StartupWait.KEYSTORE)
        try {
            worker.execute {
                try {
                    val snapshot = awaitSavedTunnel(gen) ?: return@execute
                    val rootModeOn = VpnPreferencesStore(applicationContext).loadSettings().rootMode
                    if (snapshot.tunMode && !rootModeOn && prepare(this) != null) {
                        giveUp(gen, "VPN permission denied")
                        return@execute
                    }
                    notifSubtitle = if (snapshot.tunMode) {
                        "${snapshot.protocol} · ${snapshot.host}"
                    } else {
                        "Proxy 127.0.0.1:${XrayConfigHardening.SOCKS_PORT} · ${snapshot.host}"
                    }
                    postForegroundNotification()
                    startTunnelInternal(
                        gen = gen,
                        country = snapshot.country,
                        host = snapshot.host,
                        port = snapshot.port,
                        protocol = snapshot.protocol,
                        xrayJson = snapshot.xrayJson,
                        tunMode = snapshot.tunMode,
                        enableIpv6 = snapshot.enableIpv6,
                        dnsMode = snapshot.dnsMode,
                        routingMode = snapshot.routingMode,
                        perAppProxyEnabled = snapshot.perAppProxyEnabled,
                        bypassSelectedApps = snapshot.bypassSelectedApps,
                        selectedAppPackages = snapshot.selectedAppPackages,
                        netShieldEnabled = snapshot.netShieldEnabled,
                        blockAdultContent = snapshot.blockAdultContent,
                        splitExcludeIps = snapshot.splitExcludeIps,
                        splitIncludeIps = snapshot.splitIncludeIps,
                        unattended = true
                    )
                } finally {
                    setStartupWait(gen, null)
                }
            }
        } catch (e: Exception) {
            fail("Couldn't schedule VPN worker: ${e.message}")
            stopUnlessStartedAgain(gen)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /**
     * Asks the keystore for the key again, at growing intervals, until the saved connection opens.
     *
     * @return the saved connection, or null when this start was replaced or the connection turned
     * out to be gone for good (and the service was stopped with a message saying so)
     */
    private fun awaitSavedTunnel(gen: Int): ActiveTunnelSnapshot? {
        val store = VpnPreferencesStore(applicationContext)
        val saved = SavedTunnelWait(
            read = { askAgain -> store.savedTunnel(askAgain) },
            replaced = { commandGeneration.get() != gen },
            waiter = startupWake
        ).untilReadable() ?: return null
        if (saved is SavedTunnel.Ready) {
            appendLog("Android's keystore is ready")
            // Still on its way: the tunnel comes next. Whoever called clears this at the end.
            setStartupWait(gen, StartupWait.STARTING)
            return saved.snapshot
        }
        giveUp(gen, if (saved is SavedTunnel.None) "Server has no usable config" else MSG_SAVED_UNREADABLE)
        return null
    }

    /**
     * Turns a start away before it has begun, with [message] as the reason.
     *
     * A start that was asked for with startForegroundService has to show the service's
     * notification before the service may stop. Android crashes the app otherwise. So the
     * notification is put up for the moment it takes to remove it again.
     */
    private fun refuse(startId: Int, country: String, message: String) {
        try {
            createNotificationChannel()
            if (notifState == NState.Idle) {
                notifCountry = country
                notifState = NState.Connecting
            }
            startForeground(NOTIFICATION_ID, buildForegroundNotification())
        } catch (_: Exception) {
            // It could not be shown. The start is turned away all the same.
        }
        fail(message)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelfResult(startId)
    }

    /** Ends a start that cannot go on, unless it has already been replaced by another. */
    private fun giveUp(gen: Int, message: String) {
        if (commandGeneration.get() != gen) return
        fail(message)
        teardownActiveResources()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopUnlessStartedAgain(gen)
    }

    private fun startTunnelInternal(
        gen: Int,
        country: String,
        host: String,
        port: Int,
        protocol: String,
        xrayJson: String,
        tunMode: Boolean,
        enableIpv6: Boolean,
        dnsMode: String,
        routingMode: String,
        perAppProxyEnabled: Boolean,
        bypassSelectedApps: Boolean,
        selectedAppPackages: Set<String>,
        netShieldEnabled: Boolean = false,
        blockAdultContent: Boolean = false,
        splitExcludeIps: List<String> = emptyList(),
        splitIncludeIps: List<String> = emptyList(),
        unattended: Boolean = false
    ) {
        if (commandGeneration.get() != gen) return
        teardownActiveResources()
        if (commandGeneration.get() != gen) return
        _tunnelUnencrypted.value = false

        val rootSettings = VpnPreferencesStore(applicationContext).loadSettings()

        // Every configuration passes through here on its way to the core, whether it came from the
        // app just now, from a quick-settings tile, from boot, or from a snapshot an older version
        // of the app saved. See XrayConfigHardening for what is enforced.
        @Suppress("NAME_SHADOWING")
        val xrayJson = XrayConfigHardening.harden(xrayJson, tunMode = tunMode, mtu = rootSettings.mtu)
            ?.also { (_, report) -> report.describe().forEach { appendLog(it) } }
            ?.first
            ?: run {
                fail("Connection failed: this server's configuration is not valid")
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
                stopUnlessStartedAgain(gen)
                return
            }

        if (rootSettings.rootMode && BuildConfig.ROOT_MODE && tunMode) {
            startRootTunnel(
                gen = gen,
                mtu = rootSettings.mtu,
                snapshot = ActiveTunnelSnapshot(
                    country = country,
                    host = host,
                    port = port,
                    protocol = protocol,
                    xrayJson = xrayJson,
                    tunMode = tunMode,
                    enableIpv6 = enableIpv6,
                    dnsMode = dnsMode,
                    routingMode = routingMode,
                    perAppProxyEnabled = perAppProxyEnabled,
                    bypassSelectedApps = bypassSelectedApps,
                    selectedAppPackages = selectedAppPackages,
                    netShieldEnabled = netShieldEnabled,
                    blockAdultContent = blockAdultContent,
                    splitExcludeIps = splitExcludeIps,
                    splitIncludeIps = splitIncludeIps
                )
            )
            return
        }

        try {
            setConnectStage(2)
            var tunFd = 0
            if (tunMode) {
                val settingsNow = VpnPreferencesStore(applicationContext).loadSettings()
                val tunMtu = settingsNow.mtu
                val dnsServers = effectiveDnsServers(dnsMode, netShieldEnabled, blockAdultContent, settingsNow)
                val builder = Builder()
                    .setSession("Nothing VPN - $country ($host)")
                    .setMtu(tunMtu)
                    .addAddress("10.26.0.1", 30)
                    .addAddress("fd00:26::1", 126)
                dnsServers.forEach { builder.addDnsServer(it) }
                configureRoutes(
                    builder = builder,
                    splitEnabled = perAppProxyEnabled,
                    bypassSelected = bypassSelectedApps,
                    includeIps = splitIncludeIps,
                    excludeIps = splitExcludeIps
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    builder.setMetered(false)
                }
                configurePerAppRouting(builder, perAppProxyEnabled, bypassSelectedApps, selectedAppPackages)

                val established = builder.establish()
                    ?: error("Android OS rejected TUN interface creation")

                if (commandGeneration.get() != gen) {
                    try {
                        established.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                vpnInterface = established
                tunFd = established.fd
                appendLog(
                    "TUN interface up (MTU=$tunMtu, DNS=${dnsServers.joinToString()}, IPv6=$enableIpv6" +
                        (if (netShieldEnabled) ", NetShield${if (blockAdultContent) "+adult" else ""}" else "") + ")"
                )
            }

            initializeXray()
            if (commandGeneration.get() != gen) {
                teardownActiveResources()
                return
            }

            val core = Libv2ray.newCoreController(CoreCallback(gen))
            coreController = core
            core.startLoop(xrayJson, tunFd)
            appendLog("Xray core loop started (${if (tunMode) "fd=$tunFd" else "SOCKS ${XrayConfigHardening.SOCKS_PORT}"})")

            if (commandGeneration.get() != gen) {
                teardownActiveResources()
                return
            }

            setConnectStage(3)
            // Someone who connects from the app gets one check and, if it fails, a message to act
            // on. A start nobody is watching keeps the tunnel up and keeps checking.
            val verifiedDelay = if (unattended) verifyUntilLive(gen, core) else verifyLiveTunnelDelay(core)
            if (commandGeneration.get() != gen) {
                teardownActiveResources()
                return
            }
            if (verifiedDelay <= 0L || !core.isRunning) {
                fail(
                    when {
                        unattended -> "The VPN engine stopped before $host:$port answered"
                        hasInternet(applicationContext) -> "$host:$port unreachable"
                        else -> MSG_NO_INTERNET
                    }
                )
                teardownActiveResources()
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
                stopUnlessStartedAgain(gen)
                return
            }
            appendLog("Tunnel verified live HTTP 204 probe (${verifiedDelay} ms)")

            val savedForRestart = VpnPreferencesStore(applicationContext).saveActiveTunnelSnapshot(
                ActiveTunnelSnapshot(
                    country = country,
                    host = host,
                    port = port,
                    protocol = protocol,
                    xrayJson = xrayJson,
                    tunMode = tunMode,
                    enableIpv6 = enableIpv6,
                    dnsMode = dnsMode,
                    routingMode = routingMode,
                    perAppProxyEnabled = perAppProxyEnabled,
                    bypassSelectedApps = bypassSelectedApps,
                    selectedAppPackages = selectedAppPackages,
                    netShieldEnabled = netShieldEnabled,
                    blockAdultContent = blockAdultContent,
                    splitExcludeIps = splitExcludeIps,
                    splitIncludeIps = splitIncludeIps
                )
            )
            if (!savedForRestart) appendLog(MSG_NOT_SAVED_FOR_RESTART)

            activeHost = host
            activePort = port
            activeIncludeDirectStats = false
            _lastError.value = null
            _trafficSnapshot.value = TunnelTrafficSnapshot()
            setConnectStage(0)
            _isServiceRunning.value = true
            publishAndroidReport()
            beginUsageSession(country)
            NothingTileService.requestTileUpdate(applicationContext)
            startTrafficStatsPolling(gen, core)
            startNetworkMonitor(gen)

            // Judged from the configuration the core is actually running, whoever started it.
            val unencrypted = ServerCryptoProfiles.fromConfig(xrayJson).encryption == TunnelEncryption.NOT_ENCRYPTED
            _tunnelUnencrypted.value = unencrypted
            if (unencrypted) {
                appendLog("WARNING: this server does not encrypt the tunnel")
                _serviceNotice.value = "Connected, but this server does not encrypt the tunnel"
            }
            val verifiedSubtitle = (if (unencrypted) "Not encrypted · " else "") + if (tunMode) {
                if (enableIpv6) "IPv4 + IPv6 · $host" else "$host"
            } else {
                "Proxy 127.0.0.1:${XrayConfigHardening.SOCKS_PORT} · $host"
            }
            updateForegroundNotification(country, verifiedSubtitle)
        } catch (e: Throwable) {
            if (commandGeneration.get() == gen) {
                fail("Connection failed: ${e.message ?: "native VPN engine unavailable"}")
                teardownActiveResources()
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
                stopUnlessStartedAgain(gen)
            }
        }
    }

    private fun startRootTunnel(gen: Int, mtu: Int, snapshot: ActiveTunnelSnapshot) {
        teardownActiveResources()
        if (commandGeneration.get() != gen) return
        try {
            setConnectStage(2)
            if (!RootXrayCore.isAvailable(this)) {
                error("Root mode needs the Xray binary (libxray.so), which is not bundled in this build")
            }
            if (!RootShell.granted(20_000)) {
                error("Root access was not granted. Allow root for Nothing VPN or turn Root mode off")
            }
            val iface = RootXrayCore.activeInterface(this) ?: error("No active network to tunnel through")
            val core = RootXrayCore(applicationContext)
            rootCore = core
            appendLog("Root mode: starting Xray as root on $iface (MTU=$mtu)")
            core.start(RootXrayCore.buildConfig(snapshot.xrayJson, iface, mtu), iface, mtu, snapshot.enableIpv6)
            if (commandGeneration.get() != gen) {
                teardownActiveResources()
                return
            }
            setConnectStage(3)
            appendLog("Root mode: TUN ${RootXrayCore.IFACE} is up")

            if (!VpnPreferencesStore(applicationContext).saveActiveTunnelSnapshot(snapshot)) {
                appendLog(MSG_NOT_SAVED_FOR_RESTART)
            }
            activeHost = snapshot.host
            activePort = snapshot.port
            activeIncludeDirectStats = false
            _lastError.value = null
            _trafficSnapshot.value = TunnelTrafficSnapshot()
            setConnectStage(0)
            _isServiceRunning.value = true
            publishAndroidReport()
            beginUsageSession(snapshot.country)
            NothingTileService.requestTileUpdate(applicationContext)
            startRootStatsPolling(gen, core)
            startRootNetworkMonitor(gen, core, snapshot, mtu, iface)
            updateForegroundNotification(snapshot.country, "Root mode · ${snapshot.host}")
        } catch (e: Throwable) {
            if (commandGeneration.get() == gen) {
                fail("Root mode failed: ${e.message ?: e.javaClass.simpleName}")
                teardownActiveResources()
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
                stopUnlessStartedAgain(gen)
            }
        }
    }

    private fun startRootStatsPolling(gen: Int, core: RootXrayCore) {
        statsTask?.cancel(false)
        var lastUp = -1L
        var lastDown = -1L
        statsTask = statsScheduler.scheduleAtFixedRate(
            {
                if (commandGeneration.get() != gen || !_isServiceRunning.value) return@scheduleAtFixedRate
                val (up, down) = core.totals()
                if (lastUp >= 0L) {
                    val upDelta = (up - lastUp).coerceAtLeast(0L)
                    val downDelta = (down - lastDown).coerceAtLeast(0L)
                    recordUsage(upDelta, downDelta)
                    val prev = _trafficSnapshot.value
                    _trafficSnapshot.value = TunnelTrafficSnapshot(
                        uploadBytes = prev.uploadBytes + upDelta,
                        downloadBytes = prev.downloadBytes + downDelta,
                        uploadBytesPerSec = upDelta,
                        downloadBytesPerSec = downDelta,
                        elapsedSeconds = prev.elapsedSeconds + 1L
                    )
                    refreshTrafficNotification()
                }
                lastUp = up
                lastDown = down
            },
            1L,
            1L,
            TimeUnit.SECONDS
        )
    }

    private fun startRootNetworkMonitor(
        gen: Int,
        core: RootXrayCore,
        snapshot: ActiveTunnelSnapshot,
        mtu: Int,
        startIface: String
    ) {
        networkMonitor?.stop()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        var currentIface = startIface
        val monitor = NetworkMonitor(cm) { reason ->
            if (commandGeneration.get() != gen || !_isServiceRunning.value) return@NetworkMonitor
            val newIface = RootXrayCore.activeInterface(applicationContext) ?: return@NetworkMonitor
            if (newIface == currentIface) return@NetworkMonitor
            appendLog("Root mode: network changed ($reason) $currentIface -> $newIface, rebinding")
            worker.execute {
                if (commandGeneration.get() != gen) return@execute
                try {
                    core.start(RootXrayCore.buildConfig(snapshot.xrayJson, newIface, mtu), newIface, mtu, snapshot.enableIpv6)
                    currentIface = newIface
                } catch (e: Throwable) {
                    fail("Root connection lost: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
        networkMonitor = monitor
        monitor.start()
    }

    private fun startNetworkMonitor(gen: Int) {
        networkMonitor?.stop()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val monitor = NetworkMonitor(cm) { reason ->
            if (commandGeneration.get() != gen || !_isServiceRunning.value) return@NetworkMonitor
            appendLog("Network handover detected: $reason")
            VpnPreferencesStore(applicationContext).invalidateBaseline()
            val core = coreController ?: return@NetworkMonitor
            val delay = verifyLiveTunnelDelay(core)
            if (delay > 0L && core.isRunning) {
                appendLog("Tunnel survived handover (${delay} ms)")
            } else {
                appendLog("Tunnel unresponsive after handover — checking reserve")
                triggerReserveFailover(expectedGen = gen, reason = "Network handover ($reason)")
            }
        }
        networkMonitor = monitor
        monitor.start()
    }

    private fun triggerReserveFailover(expectedGen: Int, reason: String) {
        if (isFailoverInProgress || commandGeneration.get() != expectedGen) return
        isFailoverInProgress = true
        showReconnectingNotification(reason)
        serviceScope.launch {
            try {
                val dao = VpnDatabase.getInstance(applicationContext).vpnDao()
                val prefsStore = VpnPreferencesStore(applicationContext)
                val settings = prefsStore.loadSettings()
                val all = dao.getAllServersOnce()

                val failedServer = all.firstOrNull { it.host == activeHost && it.port == activePort }
                if (failedServer != null) {
                    dao.updateServer(failedServer.copy(failCount = failedServer.failCount + 1, isSelected = false))
                }

                val parser = V2RayParserAndFetcher()
                // Never fail over from an encrypted tunnel to an unencrypted one.
                val candidates = FailoverPolicy
                    .eligible(
                        failed = failedServer,
                        candidates = all.filterNot { it.host == activeHost && it.port == activePort },
                        resolve = parser::resolveConfigJson
                    )
                    .sortedWith(
                        compareBy<com.nothing.vpn.data.ServerEntity> { it.failCount }
                            .thenBy { if (it.pingMs > 0) it.pingMs else Int.MAX_VALUE }
                            .thenBy { it.protocolTier }
                    )

                var chosen: com.nothing.vpn.data.ServerEntity? = null
                for (candidate in candidates.take(6)) {
                    val probe = parser.measureRealXrayDelayOrNull(applicationContext, candidate, settings)
                    if (probe is XrayProbeResult.Success) {
                        chosen = candidate.copy(
                            pingMs = probe.delayMs,
                            lastAliveAt = System.currentTimeMillis(),
                            failCount = 0
                        )
                        break
                    }
                }

                if (chosen == null) {
                    _serviceNotice.value = "No reserve server reachable ($reason)"
                    restoreConnectedNotification()
                    return@launch
                }

                val baseJson = parser.resolveConfigJson(chosen)
                val runtimeJson = parser.applyRuntimeSettingsToXrayJson(baseJson, settings)
                    ?: error("the reserve server's configuration is not valid")
                dao.clearSelection()
                dao.updateServer(chosen.copy(isSelected = true))
                val nextGen = nextGeneration()
                appendLog("Smart failover -> ${chosen.countryName} (${chosen.host}:${chosen.port}) [$reason]")
                _serviceNotice.value = "Switched to ${chosen.countryName} ($reason)"

                worker.execute {
                    startTunnelInternal(
                        gen = nextGen,
                        country = chosen.countryName,
                        host = chosen.host,
                        port = chosen.port,
                        protocol = chosen.protocolCore,
                        xrayJson = runtimeJson,
                        tunMode = settings.tunMode,
                        enableIpv6 = settings.ipv6Enabled,
                        dnsMode = settings.dnsMode,
                        routingMode = settings.routingMode,
                        perAppProxyEnabled = settings.perAppProxyEnabled,
                        bypassSelectedApps = settings.bypassSelectedApps,
                        selectedAppPackages = settings.activeSplitApps,
                        netShieldEnabled = settings.netShieldEnabled,
                        blockAdultContent = settings.blockAdultContent,
                        splitExcludeIps = settings.splitExcludeIps,
                        splitIncludeIps = settings.splitIncludeIps
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                appendLog("Failover skipped: ${e.message}")
                restoreConnectedNotification()
            } finally {
                isFailoverInProgress = false
            }
        }
    }

    private fun startTrafficStatsPolling(gen: Int, core: CoreController) {
        statsTask?.cancel(false)
        statsTask = statsScheduler.scheduleAtFixedRate(
            {
                if (commandGeneration.get() != gen || !_isServiceRunning.value) return@scheduleAtFixedRate
                val raw = try {
                    core.queryAllOutboundTrafficStats().orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                val (upDelta, downDelta) = parseOutboundTrafficStats(
                    rawStats = raw,
                    includeDirect = activeIncludeDirectStats
                )
                recordUsage(upDelta, downDelta)
                val prev = _trafficSnapshot.value
                _trafficSnapshot.value = TunnelTrafficSnapshot(
                    uploadBytes = prev.uploadBytes + upDelta,
                    downloadBytes = prev.downloadBytes + downDelta,
                    uploadBytesPerSec = upDelta,
                    downloadBytesPerSec = downDelta,
                    elapsedSeconds = prev.elapsedSeconds + 1L
                )
                refreshTrafficNotification()
            },
            1L,
            1L,
            TimeUnit.SECONDS
        )
    }

    private fun verifyLiveTunnelDelay(core: CoreController): Long {
        val settings = VpnPreferencesStore(applicationContext).loadSettings()
        val primary = try {
            core.measureDelay(ProbeUrls.primaryFor(settings))
        } catch (_: Throwable) {
            -1L
        }
        if (primary > 0L) return primary
        return try {
            core.measureDelay(ProbeUrls.backupFor(settings))
        } catch (_: Throwable) {
            -1L
        }
    }

    /**
     * For a start nobody is watching: checks the tunnel until it answers. Waits while the phone
     * has no network, and tries again at growing intervals while the server does not answer.
     *
     * @return how long the check that succeeded took, or 0 when this start was replaced or the
     * engine stopped
     */
    private fun verifyUntilLive(gen: Int, core: CoreController): Long {
        val arrivals = NetworkArrival(getSystemService(ConnectivityManager::class.java)) { startupWake.wake() }
        arrivals.start()
        try {
            return LiveCheck(
                hasNetwork = { hasInternet(applicationContext) },
                probe = { verifyLiveTunnelDelay(core) },
                coreRunning = { core.isRunning },
                replaced = { commandGeneration.get() != gen },
                waiter = startupWake,
                onWait = { wait, failures, millis -> showStartupWait(gen, wait, failures, millis) },
                needsSignIn = { needsSignIn(applicationContext) }
            ).untilLive()
        } finally {
            // What it was waiting for stays shown until the start as a whole is over, which is a
            // moment later. Cleared here, the tile would show the VPN as off in between.
            arrivals.stop()
        }
    }

    private fun showStartupWait(gen: Int, wait: StartupWait, failures: Int, millis: Long) {
        val changed = _startupWait.value != wait
        if (!setStartupWait(gen, wait)) return
        if (changed) {
            notifSubtitle = wait.notice
            if (notifState == NState.Connecting) postForegroundNotification()
        }
        when (wait) {
            StartupWait.NETWORK -> if (changed) appendLog("No network yet. Waiting for one before checking the tunnel.")
            StartupWait.SERVER -> appendLog("Check $failures got no answer. Trying again in ${millis / 1000} s at the latest.")
            StartupWait.SIGN_IN -> if (changed) {
                appendLog("The check got no answer, and Android says this network wants a sign-in first. Trying again after that.")
            }
            StartupWait.KEYSTORE, StartupWait.STARTING -> Unit
        }
    }

    /**
     * Takes the tunnel down on the worker, after whatever the worker is doing now.
     *
     * Only while no newer command has taken over. The worker can be busy for many seconds, in a
     * check that cannot be interrupted, and a new connection may be asked for in that time. This
     * cleanup then belongs to a command that is no longer the last word: taking the notification
     * away and stopping the service would end the new connection before it began. Nothing is left
     * behind by skipping it, because a newer start takes down what was there before it builds its
     * own tunnel, and a newer stop brings its own cleanup.
     */
    private fun enqueueCleanup(expectedGen: Int, stopServiceAfter: Boolean) {
        try {
            worker.execute {
                if (commandGeneration.get() == expectedGen) {
                    teardownActiveResources()
                    try {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    } catch (_: Exception) {
                    }
                    if (stopServiceAfter) {
                        stopUnlessStartedAgain(expectedGen)
                    }
                }
            }
        } catch (_: Exception) {
            teardownActiveResources()
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            if (stopServiceAfter) stopUnlessStartedAgain(expectedGen)
        }
    }

    private fun teardownActiveResources() {
        finishUsageSession()
        networkMonitor?.stop()
        networkMonitor = null
        statsTask?.cancel(false)
        statsTask = null
        val coreToStop = coreController
        coreController = null
        if (coreToStop != null) {
            stopCoreWithGrace(coreToStop)
        }
        val rootToStop = rootCore
        rootCore = null
        if (rootToStop != null) {
            val t = Thread({ runCatching { rootToStop.stop() } }, "xray-root-stop").apply { isDaemon = true; start() }
            runCatching { t.join(STOP_GRACE_MILLIS * 2) }
        }
        val fdToClose = vpnInterface
        vpnInterface = null
        if (fdToClose != null) {
            try {
                fdToClose.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun stopCoreWithGrace(core: CoreController) {
        val stopThread = Thread(
            {
                try {
                    core.stopLoop()
                } catch (e: Throwable) {
                    Log.w(TAG, "stopLoop threw: ${e.message}")
                }
            },
            "xray-stop"
        ).apply {
            isDaemon = true
            start()
        }
        try {
            stopThread.join(STOP_GRACE_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (stopThread.isAlive) {
            Log.w(TAG, "Xray stopLoop exceeded ${STOP_GRACE_MILLIS}ms grace period; detaching")
        }
    }

    private fun beginUsageSession(server: String) {
        synchronized(usageLock) {
            usageSessionStart = System.currentTimeMillis()
            usageSessionServer = server
            usageSessionUp = 0L
            usageSessionDown = 0L
            usagePendingUp = 0L
            usagePendingDown = 0L
            usageLastFlush = usageSessionStart
        }
    }

    private fun recordUsage(up: Long, down: Long) {
        if (up <= 0L && down <= 0L) return
        synchronized(usageLock) {
            if (usageSessionStart == 0L) return
            usageSessionUp += up
            usageSessionDown += down
            usagePendingUp += up
            usagePendingDown += down
            val now = System.currentTimeMillis()
            if (now - usageLastFlush >= USAGE_FLUSH_MILLIS) flushUsageLocked(now)
        }
    }

    private fun flushUsageLocked(now: Long) {
        UsageStore.addToday(applicationContext, usagePendingUp, usagePendingDown)
        usagePendingUp = 0L
        usagePendingDown = 0L
        usageLastFlush = now
    }

    private fun finishUsageSession() {
        synchronized(usageLock) {
            if (usageSessionStart == 0L) return
            val now = System.currentTimeMillis()
            flushUsageLocked(now)
            UsageStore.saveSession(
                applicationContext,
                UsageSession(usageSessionStart, now, usageSessionServer, usageSessionUp, usageSessionDown)
            )
            usageSessionStart = 0L
            usageSessionUp = 0L
            usageSessionDown = 0L
        }
    }

    private fun effectiveDnsServers(
        mode: String,
        netShield: Boolean,
        blockAdult: Boolean,
        settings: AppSettingsState
    ): List<String> = when {
        netShield -> AppSettingsState.netShieldDns(blockAdult)
        AppSettingsState.activeCustomDns(settings).isNotEmpty() -> AppSettingsState.activeCustomDns(settings)
        else -> listOf(selectedDns(mode))
    }

    private fun configureRoutes(
        builder: Builder,
        splitEnabled: Boolean,
        bypassSelected: Boolean,
        includeIps: List<String>,
        excludeIps: List<String>
    ) {
        val incIps = if (splitEnabled && !bypassSelected) includeIps else emptyList()
        val exIps = if (splitEnabled && bypassSelected) excludeIps else emptyList()

        if (incIps.isNotEmpty()) {
            var added = 0
            incIps.forEach { ip ->
                val ok = runCatching { builder.addRoute(ip.substringBefore('/'), IpRoutes.prefixLength(ip)) }.isSuccess
                if (ok) added++ else appendLog("Route $ip rejected by Android")
            }
            if (added == 0) error("None of the included IP addresses could be routed")
            return
        }

        if (exIps.isNotEmpty() && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            var added = 0
            (IpRoutes.routes(false, exIps) + IpRoutes.routes(true, exIps)).forEach { (addr, len) ->
                if (runCatching { builder.addRoute(addr, len) }.isSuccess) added++
            }
            if (added == 0) error("No usable routes left after excluding IP addresses")
            return
        }

        builder.addRoute("0.0.0.0", 0)
        builder.addRoute("::", 0)
        if (exIps.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            exIps.forEach { ip ->
                runCatching {
                    builder.excludeRoute(
                        IpPrefix(InetAddress.getByName(ip.substringBefore('/')), IpRoutes.prefixLength(ip))
                    )
                }.onFailure { appendLog("Excluded address $ip rejected by Android") }
            }
        }
    }

    private fun configurePerAppRouting(
        builder: Builder,
        enabled: Boolean,
        bypassSelectedApps: Boolean,
        selectedPackages: Set<String>
    ) {
        val packages = selectedPackages.filter { it != packageName }.toSet()
        if (!enabled || packages.isEmpty()) {
            builder.addDisallowedApplication(packageName)
            return
        }
        packages.forEach { pkg ->
            try {
                if (bypassSelectedApps) builder.addDisallowedApplication(pkg)
                else builder.addAllowedApplication(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
                // The name of an installed app stays out of the system log in release builds.
                if (BuildConfig.DEBUG) Log.w(TAG, "Skipping unavailable per-app package: $pkg")
            }
        }
        if (bypassSelectedApps) {
            builder.addDisallowedApplication(packageName)
        }
    }

    private fun initializeXray() = XrayCoreEnv.ensureInitialized(applicationContext)

    /**
     * Asks Android whether it keeps this VPN always on and whether it blocks traffic that does
     * not go through it. Android only answers a running VPN service, and only from Android 10.
     */
    private fun publishAndroidReport() {
        liveInstance = WeakReference(this)
        _androidReport.value = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                AndroidVpnReport(alwaysOn = isAlwaysOn, lockdown = isLockdownEnabled, atMillis = System.currentTimeMillis())
            }.getOrNull()
        } else {
            null
        }
    }

    private fun selectedDns(mode: String): String = when {
        mode.contains("8.8.8.8") -> "8.8.8.8"
        mode.contains("9.9.9.9") -> "9.9.9.9"
        mode.contains("94.140.14.14") -> "94.140.14.14"
        else -> "1.1.1.1"
    }

    private fun fail(message: String) {
        // Messages can name the server, so they stay in the in-app log and out of the system log.
        if (BuildConfig.DEBUG) Log.e(TAG, message)
        appendLog("ERROR: $message")
        setConnectStage(0)
        synchronized(waitLock) { _startupWait.value = null }
        _isServiceRunning.value = false
        _trafficSnapshot.value = TunnelTrafficSnapshot()
        _lastError.value = message
        notifState = NState.Idle
        notifyFailure(message)
        NothingTileService.requestTileUpdate(applicationContext)
    }

    override fun onRevoke() {
        appendLog("VPN permission revoked by Android OS")
        val gen = nextGeneration()
        setConnectStage(0)
        _isServiceRunning.value = false
        _trafficSnapshot.value = TunnelTrafficSnapshot()
        _lastError.value = "VPN revoked by Android"
        notifState = NState.Idle
        notifyFailure("VPN revoked by Android")
        NothingTileService.requestTileUpdate(applicationContext)
        enqueueCleanup(expectedGen = gen, stopServiceAfter = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        if (liveInstance?.get() === this) liveInstance = null
        _androidReport.value = null
        notifState = NState.Idle
        val gen = nextGeneration()
        setConnectStage(0)
        _isServiceRunning.value = false
        _trafficSnapshot.value = TunnelTrafficSnapshot()
        NothingTileService.requestTileUpdate(applicationContext)
        enqueueCleanup(expectedGen = gen, stopServiceAfter = false)
        statsScheduler.shutdownNow()
        worker.shutdown()
        super.onDestroy()
    }

    private fun ensureForeground(country: String, subtitle: String): Boolean {
        createNotificationChannel()
        getSystemService(NotificationManager::class.java)?.cancel(ERROR_NOTIFICATION_ID)
        notifCountry = country
        notifSubtitle = subtitle
        notifState = NState.Connecting
        return try {
            startForeground(NOTIFICATION_ID, buildForegroundNotification())
            true
        } catch (e: Exception) {
            fail("Couldn't start VPN notification: ${e.message}")
            false
        }
    }

    /** Connected (or Connecting) state with the server details shown under the title. */
    private fun updateForegroundNotification(country: String, subtitle: String) {
        notifCountry = country
        notifSubtitle = subtitle
        notifState = NState.Connected
        postForegroundNotification()
    }

    private fun showReconnectingNotification(reason: String) {
        if (notifState == NState.Idle) return
        notifDetail = reason
        notifState = NState.Reconnecting
        postForegroundNotification()
    }

    private fun restoreConnectedNotification() {
        if (notifState != NState.Reconnecting) return
        notifState = NState.Connected
        postForegroundNotification()
    }

    private fun postForegroundNotification() {
        if (notifState == NState.Idle) return
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, buildForegroundNotification())
        } catch (_: Exception) {
        }
    }

    /** Live speed/total line, refreshed at most every couple of seconds. */
    private fun refreshTrafficNotification() {
        if (notifState != NState.Connected || !_isServiceRunning.value) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTrafficNotifAt < TRAFFIC_NOTIF_REFRESH_MS) return
        lastTrafficNotifAt = now
        postForegroundNotification()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Nothing VPN Tunnel",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun trafficLine(): String? {
        val t = _trafficSnapshot.value
        if (t.uploadBytes <= 0L && t.downloadBytes <= 0L && t.elapsedSeconds <= 0L) return null
        return "\u2193 ${fmtNotifBytes(t.downloadBytes)} \u00B7 ${fmtNotifSpeed(t.downloadBytesPerSec)}   " +
            "\u2191 ${fmtNotifBytes(t.uploadBytes)} \u00B7 ${fmtNotifSpeed(t.uploadBytesPerSec)}"
    }

    private fun buildForegroundNotification(): Notification {
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, XrayVpnService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val state = notifState
        val country = notifCountry
        val subtitle = notifSubtitle
        val traffic = if (state == NState.Connected) trafficLine() else null

        val title = when (state) {
            NState.Connecting -> "Connecting to $country"
            NState.Reconnecting -> "Reconnecting"
            else -> "Connected to $country"
        }
        val text = when {
            state == NState.Reconnecting -> notifDetail.ifBlank { country }
            traffic != null -> traffic
            else -> subtitle
        }
        val icon = when (state) {
            NState.Connected -> R.drawable.ic_vpn_shield
            else -> R.drawable.ic_stat_shield_connecting
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .addAction(0, "Disconnect", disconnectIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (traffic != null && subtitle.isNotBlank()) builder.setSubText(subtitle)
        return builder.build()
    }

    /** Dismissible failure notice that outlives the foreground notification. */
    private fun notifyFailure(message: String) {
        try {
            createNotificationChannel()
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(
                ERROR_NOTIFICATION_ID,
                NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_shield_off)
                    .setContentTitle("Connection error")
                    .setContentText(message)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                    .setContentIntent(openAppIntent())
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setCategory(NotificationCompat.CATEGORY_ERROR)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build()
            )
        } catch (_: Exception) {
        }
    }

    private fun fmtNotifBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L).toDouble()
        val (v, unit) = when {
            b < 1024.0 -> b to "B"
            b < 1024.0 * 1024.0 -> b / 1024.0 to "KB"
            b < 1024.0 * 1024.0 * 1024.0 -> b / (1024.0 * 1024.0) to "MB"
            else -> b / (1024.0 * 1024.0 * 1024.0) to "GB"
        }
        return String.format(java.util.Locale.US, if (v >= 10.0 || unit == "B") "%.0f %s" else "%.1f %s", v, unit)
    }

    private fun fmtNotifSpeed(bytesPerSec: Long): String = fmtNotifBytes(bytesPerSec) + "/s"

    private inner class CoreCallback(
        private val generation: Int
    ) : CoreCallbackHandler {
        override fun startup(): Long = 0

        override fun shutdown(): Long {
            Log.w(TAG, "Xray core reported shutdown")
            appendLog("Xray core reported shutdown")
            if (commandGeneration.get() == generation) {
                val expectedGen = nextGeneration()
                setConnectStage(0)
                _isServiceRunning.value = false
                _trafficSnapshot.value = TunnelTrafficSnapshot()
                enqueueCleanup(expectedGen = expectedGen, stopServiceAfter = true)
            }
            return 0
        }

        override fun onEmitStatus(level: Long, message: String?): Long {
            if (!message.isNullOrBlank()) {
                if (BuildConfig.DEBUG) Log.d(TAG, "Xray[$level]: $message")
                appendLog("Xray[$level]: ${message.trim()}")
            }
            return 0
        }
    }

    companion object {
        fun connectIntent(
            ctx: Context,
            server: ServerEntity,
            settings: AppSettingsState,
            xrayJson: String
        ): Intent = Intent(ctx, XrayVpnService::class.java).apply {
            action = ACTION_CONNECT
            putExtra(EXTRA_SERVER_COUNTRY, server.countryName)
            putExtra(EXTRA_SERVER_HOST, server.host)
            putExtra(EXTRA_SERVER_PORT, server.port)
            putExtra(EXTRA_SERVER_PROTOCOL, server.protocolCore)
            putExtra(EXTRA_XRAY_JSON, xrayJson)
            putExtra(EXTRA_TUN_MODE, settings.tunMode)
            putExtra(EXTRA_ENABLE_IPV6, settings.ipv6Enabled)
            putExtra(EXTRA_DNS_MODE, settings.dnsMode)
            putExtra(EXTRA_ROUTING_MODE, settings.routingMode)
            putExtra(EXTRA_PER_APP_PROXY_ENABLED, settings.perAppProxyEnabled)
            putExtra(EXTRA_BYPASS_SELECTED_APPS, settings.bypassSelectedApps)
            putStringArrayListExtra(EXTRA_SELECTED_APP_PACKAGES, ArrayList(settings.activeSplitApps))
            putExtra(EXTRA_NETSHIELD_ENABLED, settings.netShieldEnabled)
            putExtra(EXTRA_BLOCK_ADULT_CONTENT, settings.blockAdultContent)
            putStringArrayListExtra(EXTRA_SPLIT_EXCLUDE_IPS, ArrayList(settings.splitExcludeIps))
            putStringArrayListExtra(EXTRA_SPLIT_INCLUDE_IPS, ArrayList(settings.splitIncludeIps))
        }

        const val ACTION_CONNECT = "com.nothing.vpn.vpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.nothing.vpn.vpn.ACTION_DISCONNECT"
        const val EXTRA_SERVER_COUNTRY = "extra_server_country"
        const val EXTRA_SERVER_HOST = "extra_server_host"
        const val EXTRA_SERVER_PORT = "extra_server_port"
        const val EXTRA_SERVER_PROTOCOL = "extra_server_protocol"
        const val EXTRA_XRAY_JSON = "extra_xray_json"
        const val EXTRA_TUN_MODE = "extra_tun_mode"
        const val EXTRA_ENABLE_IPV6 = "extra_enable_ipv6"
        const val EXTRA_DNS_MODE = "extra_dns_mode"
        const val EXTRA_ROUTING_MODE = "extra_routing_mode"
        const val EXTRA_PER_APP_PROXY_ENABLED = "extra_per_app_proxy_enabled"
        const val EXTRA_BYPASS_SELECTED_APPS = "extra_bypass_selected_apps"
        const val EXTRA_SELECTED_APP_PACKAGES = "extra_selected_app_packages"
        const val EXTRA_NETSHIELD_ENABLED = "extra_netshield_enabled"
        const val EXTRA_BLOCK_ADULT_CONTENT = "extra_block_adult_content"
        const val EXTRA_SPLIT_EXCLUDE_IPS = "extra_split_exclude_ips"
        const val EXTRA_SPLIT_INCLUDE_IPS = "extra_split_include_ips"

        /**
         * Set on a start that no person is waiting for, such as the one at boot. Such a start
         * keeps trying until it connects. Starts by Android itself count as this without it.
         */
        const val EXTRA_UNATTENDED = "extra_unattended"
        private const val MSG_SAVED_UNREADABLE =
            "The saved connection could not be opened. Open the app and connect again."
        private const val MSG_NOT_SAVED_FOR_RESTART =
            "This connection was not saved for a restart: the key for saved servers cannot be used right now, " +
                "and nothing is stored unencrypted in its place. A start by itself goes back to the connection " +
                "saved before, if there is one."
        private const val USAGE_FLUSH_MILLIS = 10_000L
        private const val CHANNEL_ID = "v2ray_vpn_tunnel_channel"
        private const val NOTIFICATION_ID = 2048
        private const val ERROR_NOTIFICATION_ID = 2049
        private const val TRAFFIC_NOTIF_REFRESH_MS = 2_000L
        private const val STOP_GRACE_MILLIS = 5_000L
        private const val TAG = "XrayVpnService"
        private const val MAX_LOG_ENTRIES = 250

        private val logLock = Any()
        private val logBuffer = ArrayDeque<String>(MAX_LOG_ENTRIES)

        private val _isServiceRunning = MutableStateFlow(false)
        val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()
        private val _connectStage = MutableStateFlow(0)
        val connectStage: StateFlow<Int> = _connectStage.asStateFlow()
        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()
        private val _serviceNotice = MutableStateFlow<String?>(null)
        val serviceNotice: StateFlow<String?> = _serviceNotice.asStateFlow()
        private val _trafficSnapshot = MutableStateFlow(TunnelTrafficSnapshot())
        val trafficSnapshot: StateFlow<TunnelTrafficSnapshot> = _trafficSnapshot.asStateFlow()
        private val _logs = MutableStateFlow<List<String>>(emptyList())
        val logs: StateFlow<List<String>> = _logs.asStateFlow()

        private val _startupWait = MutableStateFlow<StartupWait?>(null)

        /**
         * Set for as long as a start nobody is watching is under way and has not connected, with
         * what it is doing or waiting for. While it checks the connection, or waits for a network
         * or for the server, the tunnel is up and nothing passes through it yet. While it waits
         * for the keystore there is no tunnel yet. Null otherwise.
         */
        val startupWait: StateFlow<StartupWait?> = _startupWait.asStateFlow()

        private val _tunnelUnencrypted = MutableStateFlow(false)

        /**
         * True while the running tunnel's link to its server is not encrypted, judged from the
         * configuration the core was started with. Only meaningful while the service is running.
         */
        val tunnelUnencrypted: StateFlow<Boolean> = _tunnelUnencrypted.asStateFlow()

        private val _androidReport = MutableStateFlow<AndroidVpnReport?>(null)

        /** Android's own statement about always-on and lockdown. Null when it has not made one. */
        val androidReport: StateFlow<AndroidVpnReport?> = _androidReport.asStateFlow()

        @Volatile
        private var liveInstance: WeakReference<XrayVpnService>? = null

        /** Asks Android again, for when the user may have changed the system setting. */
        fun refreshAndroidReport() {
            val service = liveInstance?.get()
            if (service != null && _isServiceRunning.value) service.publishAndroidReport() else _androidReport.value = null
        }

        internal fun setConnectStage(stage: Int) {
            _connectStage.value = stage
        }

        fun clearLastError() {
            _lastError.value = null
        }

        fun clearServiceNotice() {
            _serviceNotice.value = null
        }

        internal fun appendLog(message: String) {
            val clean = message.trim()
            if (clean.isEmpty()) return
            val stamp = synchronized(logLock) {
                val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                if (logBuffer.size >= MAX_LOG_ENTRIES) {
                    logBuffer.removeFirst()
                }
                logBuffer.addLast("[$ts] $clean")
                logBuffer.toList()
            }
            _logs.value = stamp
        }

        fun clearLogs() {
            synchronized(logLock) {
                logBuffer.clear()
            }
            _logs.value = emptyList()
        }

        internal fun parseOutboundTrafficStats(
            rawStats: String,
            includeDirect: Boolean = false
        ): Pair<Long, Long> {
            if (rawStats.isBlank()) return 0L to 0L
            var uplink = 0L
            var downlink = 0L
            rawStats.split(';').forEach { entry ->
                val trimmed = entry.trim()
                if (trimmed.isEmpty()) return@forEach
                val parts = trimmed.split(',')
                if (parts.size < 3) return@forEach
                val tag = parts[0].trim().lowercase()
                val direction = parts[1].trim().lowercase()
                val value = parts[2].trim().toLongOrNull()?.coerceAtLeast(0L) ?: return@forEach
                if (tag == "block" || (tag == "direct" && !includeDirect)) return@forEach
                when (direction) {
                    "uplink" -> uplink += value
                    "downlink" -> downlink += value
                }
            }
            return uplink to downlink
        }
    }
}

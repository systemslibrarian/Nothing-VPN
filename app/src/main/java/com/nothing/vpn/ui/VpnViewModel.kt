package com.nothing.vpn.ui

import com.nothing.vpn.vpn.hasInternet
import com.nothing.vpn.vpn.MSG_NO_INTERNET
import com.nothing.vpn.vpn.MSG_NO_SERVERS_REACHABLE
import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.FetchingProgressState
import com.nothing.vpn.data.FetchingStage
import com.nothing.vpn.data.Removal
import com.nothing.vpn.data.Replaced
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.data.ServerCategory
import com.nothing.vpn.data.StorageReport
import com.nothing.vpn.data.StorageState
import com.nothing.vpn.data.categoryLabel
import com.nothing.vpn.data.SubscriptionCache
import com.nothing.vpn.data.SubscriptionEntity
import com.nothing.vpn.data.SubscriptionMeta
import com.nothing.vpn.data.withMeta
import com.nothing.vpn.data.VpnDatabase
import com.nothing.vpn.data.VpnPreferencesStore
import com.nothing.vpn.data.favoriteKey
import com.nothing.vpn.vpn.ExitCheck
import com.nothing.vpn.vpn.FailoverPolicy
import com.nothing.vpn.vpn.NetworkIdentity
import com.nothing.vpn.vpn.NothingJobScheduler
import com.nothing.vpn.vpn.PlainHttpBlockedException
import com.nothing.vpn.vpn.StartupWait
import com.nothing.vpn.vpn.V2RayParserAndFetcher
import com.nothing.vpn.vpn.XrayProbeResult
import com.nothing.vpn.vpn.XrayVpnService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

enum class VpnScreen {
    SPLASH_FETCHING,
    SERVER_LIST,
    CONNECTED_HOME,
    SETTINGS
}

enum class AddServerRequest { MENU, SUBSCRIPTION, MANUAL }

/**
 * This state as the screens show it while the service says that a start nobody asked for from the
 * app is under way ([wait] is what it is doing): connecting, at the last stage. Unchanged when
 * there is no such start, and when the app already shows a connection or one of its own in the making.
 */
internal fun ConnectionTelemetryState.withStartupWait(wait: StartupWait?): ConnectionTelemetryState =
    if (wait == null || isConnected || isConnecting) this else copy(isConnecting = true, connectingStage = 3)

data class ConnectionTelemetryState(
    val isConnected: Boolean = false,
    val isConnecting: Boolean = false,
    val connectingStage: Int = 1,
    val elapsedSeconds: Long = 0L,
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val uploadBytesPerSec: Long = 0L,
    val downloadBytesPerSec: Long = 0L,
    val serverIpLabel: String = "—",
    val realPublicIpLabel: String = "Detecting…",
    val realPublicCountryCode: String = "XX",
    val realPublicCity: String = "",
    val realPublicLat: Double? = null,
    val realPublicLon: Double? = null,
    val realIspLabel: String = "Detecting…",
    val preConnectionIp: String = ""
)

/**
 * How long a message stays on screen: long enough to read. A short one keeps the time it always
 * had, and a long one gets more, up to a limit.
 */
internal fun bannerMillis(message: String): Long = (message.length * 55L).coerceIn(2_400L, 9_000L)

class VpnViewModel(application: Application) : AndroidViewModel(application) {
    private val dao = VpnDatabase.getInstance(application).vpnDao()
    private val protection = VpnDatabase.getInstance(application).protection()
    private val prefsStore = VpnPreferencesStore(application)
    private val fetcher = V2RayParserAndFetcher()

    private val _settings = MutableStateFlow(prefsStore.loadSettings())
    val settings: StateFlow<AppSettingsState> = _settings.asStateFlow()

    private val _screenStack = MutableStateFlow(listOf(VpnScreen.CONNECTED_HOME))
    private val _currentScreen = MutableStateFlow(VpnScreen.CONNECTED_HOME)
    val currentScreen: StateFlow<VpnScreen> = _currentScreen.asStateFlow()

    private val _selectedCategory = MutableStateFlow(ServerCategory.ALL_KEY)
    val selectedCategory: StateFlow<String> = _selectedCategory.asStateFlow()

    /** What the app itself has done: a connection it started, or one the service reported. */
    private val _telemetry = MutableStateFlow(ConnectionTelemetryState())

    /**
     * What the screens show. A start by Android or at boot that has not connected yet shows as
     * connecting for exactly as long as the service says it is under way. It is worked out from
     * the service's own word each time, not copied once, so it can neither stay behind after
     * that start is cancelled from the notification or the tile, nor be lost when something else
     * in the app fails meanwhile.
     */
    val telemetry: StateFlow<ConnectionTelemetryState> =
        combine(_telemetry, XrayVpnService.startupWait) { own, wait -> own.withStartupWait(wait) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, shown())

    /** [telemetry] as it stands this instant, for the decisions the app takes itself. */
    private fun shown(): ConnectionTelemetryState = _telemetry.value.withStartupWait(XrayVpnService.startupWait.value)

    private val _fetchingStatusMessage = MutableStateFlow("Auto configuring for you")
    val fetchingStatusMessage: StateFlow<String> = _fetchingStatusMessage.asStateFlow()

    private val _fetchingProgress = MutableStateFlow(FetchingProgressState())
    val fetchingProgress: StateFlow<FetchingProgressState> = _fetchingProgress.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _addServerRequest = MutableStateFlow<AddServerRequest?>(null)
    val addServerRequest: StateFlow<AddServerRequest?> = _addServerRequest.asStateFlow()

    private val _inspectingJsonServer = MutableStateFlow<ServerEntity?>(null)
    val inspectingJsonServer: StateFlow<ServerEntity?> = _inspectingJsonServer.asStateFlow()

    private val _sharingQrServer = MutableStateFlow<ServerEntity?>(null)
    val sharingQrServer: StateFlow<ServerEntity?> = _sharingQrServer.asStateFlow()

    val allServers: StateFlow<List<ServerEntity>> = dao.observeAllServers()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val allSubscriptions: StateFlow<List<SubscriptionEntity>> = dao.observeSubscriptions()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val serverCategories: StateFlow<List<ServerCategory>> = combine(allSubscriptions, allServers) { subs, servers ->
            val labels = subs.map { it.categoryLabel() }
            val seen = mutableMapOf<String, Int>()
            val subCategories = subs.mapIndexed { i, sub ->
                val base = labels[i]
                val n = (seen[base] ?: 0) + 1
                seen[base] = n
                val name = if (labels.count { it == base } > 1) "$base $n" else base
                val key = sub.url.trim()
                val count = servers.count { !it.isCustom && it.subscriptionUrl.trim() == key }
                ServerCategory(key = key, label = "$name ($count)")
            }
            listOf(
                ServerCategory(ServerCategory.ALL_KEY, "All"),
                ServerCategory(ServerCategory.DEFAULT_KEY, "Default")
            ) + subCategories
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = listOf(
                ServerCategory(ServerCategory.ALL_KEY, "All"),
                ServerCategory(ServerCategory.DEFAULT_KEY, "Default")
            )
        )

    val filteredServers: StateFlow<List<ServerEntity>> = combine(
        allServers,
        _selectedCategory,
        _settings,
        allSubscriptions
    ) { servers, category, settings, subs ->
        val sorted = servers.sortedBy { it.id }
        val knownSubscription = subs.any { it.url.trim() == category }
        when {
            category == ServerCategory.DEFAULT_KEY ->
                sorted.filter { it.isCustom || it.subscriptionUrl.isBlank() }
            knownSubscription ->
                sorted.filter { !it.isCustom && it.subscriptionUrl.trim() == category }
            else -> sorted
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val selectedServer: StateFlow<ServerEntity?> = allServers.map { list ->
        list.firstOrNull { it.isSelected } ?: list.firstOrNull()
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = null
    )

    /** How saved servers are protected on this phone, for the Privacy Center. Null until known. */
    val storageReport: StateFlow<StorageReport?> = VpnDatabase.getInstance(application).protection().report
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null
        )

    /**
     * False, with the reason on screen, while nothing new can be saved: a key exists for the saved
     * servers and cannot be used, and nothing is stored unencrypted in its place. Asked before a
     * server or a subscription is fetched, tested or changed, so that no work is done for nothing
     * and nothing is removed to make room for what cannot be stored.
     */
    private suspend fun canSaveOrTell(): Boolean {
        val inTheWay = protection.whatStopsSaving() ?: return true
        showMessage(storageBlockedMessage(inTheWay))
        return false
    }

    /** The user gave up the saved servers that can no longer be opened. */
    fun removeUnreadableSavedServers() {
        viewModelScope.launch {
            val removal = VpnDatabase.getInstance(getApplication<Application>()).protection().removeUnreadable()
            showMessage(removalMessage(removal))
        }
    }

    /** The user asked Android's keystore for the key to the saved servers once more. */
    fun retrySavedServersKey() {
        viewModelScope.launch {
            val state = VpnDatabase.getInstance(getApplication<Application>()).protection().retryKey()
            showMessage(keyRetryMessage(state))
        }
    }

    private val _exitCheck = MutableStateFlow<ExitCheck>(ExitCheck.NotRun)

    /** The last answer to "which address do sites see through this server?". */
    val exitCheck: StateFlow<ExitCheck> = _exitCheck.asStateFlow()
    private var exitCheckJob: Job? = null

    /** The configuration the core would run for [server]. */
    fun resolveServerConfig(server: ServerEntity): String = fetcher.resolveConfigJson(server)

    fun runExitCheck(server: ServerEntity) {
        if (exitCheckJob?.isActive == true) return
        exitCheckJob = viewModelScope.launch {
            _exitCheck.value = ExitCheck.Running
            val app = getApplication<Application>()
            val networkKey = NetworkIdentity.current(app)
            _exitCheck.value = try {
                fetcher.runExitCheck(app, server, _settings.value, networkKey)
            } catch (e: CancellationException) {
                _exitCheck.value = ExitCheck.NotRun
                throw e
            } catch (_: Exception) {
                ExitCheck.Done(
                    serverKey = ExitCheck.serverKey(server),
                    networkKey = networkKey,
                    atMillis = System.currentTimeMillis(),
                    ownAddresses = emptyList(),
                    exitIp = ""
                )
            }
        }
    }

    private var autoUpdateJob: Job? = null
    private var ipRefreshJob: Job? = null
    private var connectJob: Job? = null
    private var repingJob: Job? = null
    private var fastestJob: Job? = null

    private val _favoriteKeys = MutableStateFlow(prefsStore.loadFavoriteKeys())
    val favoriteKeys: StateFlow<Set<String>> = _favoriteKeys.asStateFlow()

    private val _isRepingAll = MutableStateFlow(false)
    val isRepingAll: StateFlow<Boolean> = _isRepingAll.asStateFlow()

    private val _isTestingFastest = MutableStateFlow(false)
    val isTestingFastest: StateFlow<Boolean> = _isTestingFastest.asStateFlow()

    fun toggleFavorite(server: ServerEntity) {
        val key = server.favoriteKey()
        val updated = _favoriteKeys.value.let { if (key in it) it - key else it + key }
        _favoriteKeys.value = updated
        prefsStore.saveFavoriteKeys(updated)
    }

    fun testAndPickFastest(candidates: List<ServerEntity>, onFastest: (ServerEntity) -> Unit) {
        if (fastestJob?.isActive == true) return
        if (candidates.isEmpty()) {
            showMessage("No servers to test")
            return
        }
        fastestJob = viewModelScope.launch {
            _isTestingFastest.value = true
            try {
                val semaphore = Semaphore(8)
                val tested = coroutineScope {
                    candidates.map { server ->
                        async {
                            semaphore.withPermit {
                                val ping = verifyServerLatencyOrNull(server) ?: 0
                                val updated = server.copy(pingMs = ping)
                                dao.updateServer(updated)
                                updated
                            }
                        }
                    }.awaitAll()
                }
                // The app never picks an unencrypted server for someone who has an encrypted one.
                val fastest = FailoverPolicy.fastest(tested, resolve = fetcher::resolveConfigJson)
                if (fastest != null) {
                    onFastest(fastest)
                } else if (FailoverPolicy.onlyUnencryptedAnswered(tested, resolve = fetcher::resolveConfigJson)) {
                    showMessage("No encrypted server answered. Pick an unencrypted one yourself if you want.")
                } else {
                    showMessage(offlineOr(MSG_NO_SERVERS_REACHABLE))
                }
            } finally {
                _isTestingFastest.value = false
            }
        }
    }
    private var fetchSweepJob: Job? = null

    init {
        observeVpnServiceState()
        refreshRealPublicIp()
        initializeLiveServersOnStartup()
        startSubscriptionAutoUpdateLoop()
        NothingJobScheduler.schedulePeriodicMaintenance(getApplication(), _settings.value)
    }

    private fun observeVpnServiceState() {
        var wasRunning = false
        viewModelScope.launch {
            XrayVpnService.isServiceRunning.collect { running ->
                if (running) {
                    wasRunning = true
                    fetcher.evictConnectionPools()
                    _telemetry.update {
                        it.copy(
                            isConnected = true,
                            isConnecting = false,
                            connectingStage = 1,
                            elapsedSeconds = 0L,
                            uploadBytes = 0L,
                            downloadBytes = 0L,
                            uploadBytesPerSec = 0L,
                            downloadBytesPerSec = 0L
                        )
                    }
                    ipRefreshJob?.cancel()
                    ipRefreshJob = viewModelScope.launch {
                        delay(1500L)
                        refreshRealPublicIp()
                    }
                } else {
                    _telemetry.update {
                        it.copy(
                            isConnected = false,
                            isConnecting = false,
                            connectingStage = 1,
                            uploadBytesPerSec = 0L,
                            downloadBytesPerSec = 0L
                        )
                    }
                    if (wasRunning) {
                        wasRunning = false
                        fetcher.evictConnectionPools()
                        ipRefreshJob?.cancel()
                        ipRefreshJob = viewModelScope.launch {
                            delay(600L)
                            refreshRealPublicIp()
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            XrayVpnService.connectStage.collect { stage ->
                if (stage >= 2 && _telemetry.value.isConnecting) {
                    _telemetry.update {
                        it.copy(connectingStage = max(it.connectingStage, stage))
                    }
                }
            }
        }
        viewModelScope.launch {
            XrayVpnService.trafficSnapshot.collect { snapshot ->
                if (_telemetry.value.isConnected && !_telemetry.value.isConnecting) {
                    _telemetry.update {
                        it.copy(
                            elapsedSeconds = snapshot.elapsedSeconds,
                            uploadBytes = snapshot.uploadBytes,
                            downloadBytes = snapshot.downloadBytes,
                            uploadBytesPerSec = snapshot.uploadBytesPerSec,
                            downloadBytesPerSec = snapshot.downloadBytesPerSec
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            XrayVpnService.lastError.collect { err ->
                if (!err.isNullOrBlank()) {
                    if (!XrayVpnService.isServiceRunning.value) {
                        _telemetry.update {
                            it.copy(
                                isConnecting = false,
                                isConnected = false,
                                connectingStage = 1,
                                uploadBytesPerSec = 0L,
                                downloadBytesPerSec = 0L
                            )
                        }
                    }
                    showMessage(err)
                    XrayVpnService.clearLastError()
                }
            }
        }
        viewModelScope.launch {
            XrayVpnService.serviceNotice.collect { notice ->
                if (!notice.isNullOrBlank()) {
                    showMessage(notice)
                    XrayVpnService.clearServiceNotice()
                }
            }
        }
    }

    suspend fun loadServerIpDetails(ip: String): com.nothing.vpn.vpn.ServerIpDetails? =
        fetcher.fetchServerIpDetails(ip)

    fun refreshRealPublicIp() {
        viewModelScope.launch {
            val wasTunnelActive = shown().let { it.isConnected || it.isConnecting }
            val proxyPort = if (_telemetry.value.isConnected && !_settings.value.tunMode) 10808 else null
            val info = fetcher.fetchDevicePublicIpInfo(socksProxyPort = proxyPort)
            val lookedUp = info !== com.nothing.vpn.vpn.PublicIpInfo.LOOKUPS_OFF
            _telemetry.update { prev ->
                val savedPreIp = if (lookedUp && !wasTunnelActive && info.ip.isNotBlank() && !info.ip.equals("Detecting…", ignoreCase = true)) {
                    info.ip
                } else {
                    prev.preConnectionIp
                }
                prev.copy(
                    realPublicIpLabel = "${info.ip} · ${info.country}",
                    realPublicCountryCode = info.countryCode,
                    realPublicCity = info.city,
                    realPublicLat = info.latitude,
                    realPublicLon = info.longitude,
                    realIspLabel = info.isp,
                    preConnectionIp = savedPreIp
                )
            }
        }
    }

    private fun initializeLiveServersOnStartup() {
        viewModelScope.launch {
            val existing = dao.getAllServersOnce()
            val subs = dao.getSubscriptionsOnce()
            val configuredSubUrl = subs.firstOrNull()?.url?.takeIf { it.isNotBlank() }
                ?: _settings.value.activeSubscriptionUrl.trim()

            _screenStack.value = listOf(VpnScreen.CONNECTED_HOME)
            _currentScreen.value = VpnScreen.CONNECTED_HOME

            if (configuredSubUrl.isNotBlank() && (existing.isEmpty() || _settings.value.subAutoUpdate)) {
                runFetcherAutoFetchAndPingSweep(
                    returnScreen = VpnScreen.CONNECTED_HOME,
                    showLoadingScreen = false,
                    askedFor = false
                )
            }
        }
    }

    private fun startSubscriptionAutoUpdateLoop() {
        autoUpdateJob?.cancel()
        autoUpdateJob = viewModelScope.launch {
            var lastAttemptAt = 0L
            while (true) {
                delay(60_000L)
                val current = _settings.value
                if (!current.subAutoUpdate) continue
                if (shown().isConnecting || _currentScreen.value == VpnScreen.SPLASH_FETCHING) continue

                val intervalMs = parseIntervalMillis(current.updateIntervalLabel)
                val subs = dao.getSubscriptionsOnce()
                val enabledSubs = subs.filter { it.isEnabled && it.url.isNotBlank() }
                val latestSub = enabledSubs.maxByOrNull { it.lastFetchedAt } ?: subs.firstOrNull()
                val lastFetched = latestSub?.lastFetchedAt ?: 0L
                val fallbackUrls = listOfNotNull(current.activeSubscriptionUrl.trim().takeIf { it.isNotBlank() })

                val nowMs = System.currentTimeMillis()
                val retryGapMs = intervalMs.coerceIn(5 * 60_000L, 30 * 60_000L)
                if (lastFetched > 0L && nowMs - lastFetched >= intervalMs &&
                    nowMs - lastAttemptAt >= retryGapMs &&
                    (enabledSubs.isNotEmpty() || fallbackUrls.isNotEmpty())
                ) {
                    // What a refresh brings could not be saved right now, so it waits.
                    if (protection.whatStopsSaving() != null) continue
                    lastAttemptAt = nowMs
                    val result = fetcher.fetchMultipleSubscriptionsAndRankTop15(
                        subscriptions = enabledSubs,
                        fallbackUrls = fallbackUrls,
                        context = getApplication(),
                        settings = current,
                        onSubscriptionStats = { staleSub, ok, count ->
                            val sub = dao.getSubscriptionByUrl(staleSub.url) ?: staleSub
                            val updatedSub = if (ok) {
                                sub.copy(
                                    successPulls = sub.successPulls + 1,
                                    lastFetchedAt = System.currentTimeMillis(),
                                    serverCount = count
                                )
                            } else {
                                sub.copy(failedPulls = sub.failedPulls + 1)
                            }
                            dao.updateSubscription(updatedSub)
                        },
                        onSubscriptionMeta = ::saveSubscriptionMeta
                    )
                    result.onSuccess { ranked ->
                        val marked = ranked.mapIndexed { index, srv -> srv.copy(isSelected = index == 0) }
                        dao.replaceServers(marked, if (current.subReplaceExisting) Replaced.Fetched else Replaced.None)
                    }
                }
            }
        }
    }

    private fun parseIntervalMillis(label: String): Long {
        val lower = label.lowercase()
        val num = Regex("\\d+").find(lower)?.value?.toLongOrNull() ?: 1L
        return if (lower.contains("min")) {
            num * 60_000L
        } else {
            num * 3_600_000L
        }
    }

    fun navigateTo(screen: VpnScreen) {
        if (screen == VpnScreen.SPLASH_FETCHING) return
        if (_currentScreen.value == screen) return
        _screenStack.update { it + screen }
        _currentScreen.value = screen
    }

    fun navigateBack(): Boolean {
        val stack = _screenStack.value
        if (stack.size > 1) {
            val newStack = stack.dropLast(1)
            _screenStack.value = newStack
            _currentScreen.value = newStack.last()
            return true
        }
        return false
    }

    fun setCategory(key: String) {
        _selectedCategory.value = key
    }

    fun requestAddServer(request: AddServerRequest = AddServerRequest.MENU) {
        _addServerRequest.value = request
        navigateTo(VpnScreen.SERVER_LIST)
    }

    fun consumeAddServerRequest() {
        _addServerRequest.value = null
    }

    fun selectServer(server: ServerEntity, openConnectedScreen: Boolean = true) {
        connectJob?.cancel()
        connectJob = null
        viewModelScope.launch {
            dao.clearSelection()
            dao.markSelected(server.id)
            if (openConnectedScreen) navigateTo(VpnScreen.CONNECTED_HOME)
        }
    }

    fun selectAndConnectServer(server: ServerEntity, openConnectedScreen: Boolean = true) {
        connectJob?.cancel()
        connectJob = viewModelScope.launch {
            dao.clearSelection()
            dao.markSelected(server.id)
            if (openConnectedScreen) {
                navigateTo(VpnScreen.CONNECTED_HOME)
            }
            connectToServer(server)
        }
    }

    fun toggleConnection() {
        // Also while a start by Android or at boot is under way: the slider cancels it, instead
        // of starting a second connection beside a tunnel that is already up and waiting.
        if (shown().isConnecting) {
            connectJob?.cancel()
            connectJob = null
            _telemetry.update { it.copy(isConnecting = false, isConnected = false, connectingStage = 1) }
            stopAndroidVpnService()
            return
        }
        val currentlyConnected = _telemetry.value.isConnected
        if (currentlyConnected) {
            connectJob?.cancel()
            connectJob = null
            _telemetry.update {
                it.copy(
                    isConnected = false,
                    isConnecting = false,
                    connectingStage = 1
                )
            }
            stopAndroidVpnService()
        } else {
            val active = selectedServer.value
            if (active == null) {
                val configuredSub = _settings.value.activeSubscriptionUrl.trim()
                if (configuredSub.isNotBlank()) {
                    runFetcherAutoFetchAndPingSweep(
                        returnScreen = VpnScreen.CONNECTED_HOME,
                        autoConnectAfterFetch = true
                    )
                } else {
                    viewModelScope.launch {
                        // No server in the list can also mean that they are all there and cannot
                        // be opened. Then adding one is not the way out, and is not possible.
                        if (canSaveOrTell()) {
                            requestAddServer(AddServerRequest.MENU)
                            showMessage("Add a server first")
                        }
                    }
                }
                return
            }
            connectJob?.cancel()
            connectJob = viewModelScope.launch {
                connectToServer(active)
            }
        }
    }

    private suspend fun connectToServer(server: ServerEntity) {
        if (_settings.value.tunMode && !_settings.value.rootMode && android.net.VpnService.prepare(getApplication()) != null) {
            _telemetry.update { it.copy(isConnecting = false, isConnected = false) }
            showMessage("Allow the VPN prompt, then tap Connect")
            return
        }

        XrayVpnService.clearLastError()
        _telemetry.update { it.copy(isConnecting = true, connectingStage = 1) }

        val livePing: Int? = when (val probe = fetcher.measureRealXrayDelayOrNull(getApplication(), server, _settings.value, tryBackupOnFailure = true)) {
            is XrayProbeResult.Success -> probe.delayMs
            XrayProbeResult.NativeUnavailable -> withContext(Dispatchers.IO) {
                fetcher.measureRealTcpLatencyOrNull(server.host, server.port, timeoutMs = 2200)
            }
            XrayProbeResult.Unreachable -> null
        }

        currentCoroutineContext().ensureActive()
        if (livePing == null) {
            dao.updateServer(server.copy(failCount = server.failCount + 1))
            _telemetry.update { it.copy(isConnecting = false, isConnected = false, connectingStage = 1) }
            showMessage(offlineOr("${serverLabel(server)} unreachable"))
            return
        }

        val resolvedIp = server.resolvedIp.ifBlank { fetcher.resolveServerIpAddress(server.host) }
        val updatedServer = server.copy(
            pingMs = livePing,
            resolvedIp = resolvedIp,
            isSelected = true,
            lastAliveAt = System.currentTimeMillis(),
            failCount = 0
        )
        dao.updateServer(updatedServer)
        currentCoroutineContext().ensureActive()

        _telemetry.update { prev ->
            prev.copy(
                serverIpLabel = resolvedIp,
                connectingStage = 2
            )
        }
        startAndroidVpnService(updatedServer)
    }

    /**
     * @param askedFor false for the refresh the app does by itself when it opens, which says
     *   nothing when it cannot run
     */
    fun runFetcherAutoFetchAndPingSweep(
        returnScreen: VpnScreen = VpnScreen.SERVER_LIST,
        autoConnectAfterFetch: Boolean = false,
        showLoadingScreen: Boolean = false,
        askedFor: Boolean = true
    ) {
        fetchSweepJob?.cancel()
        fetchSweepJob = viewModelScope.launch {
            try {
                // Nothing that is fetched could be saved, and nothing is removed to make room for
                // it. Said only to someone who asked for this, not at the app's own start.
                val inTheWay = protection.whatStopsSaving()
                if (inTheWay != null) {
                    if (askedFor) showMessage(storageBlockedMessage(inTheWay))
                    return@launch
                }
                val subs = dao.getSubscriptionsOnce().filter { it.isEnabled && it.url.isNotBlank() }
                val fallbackUrls = listOfNotNull(_settings.value.activeSubscriptionUrl.trim().takeIf { it.isNotBlank() })

                if (subs.isEmpty() && fallbackUrls.isEmpty()) {
                    val existing = dao.getAllServersOnce()
                    if (existing.isNotEmpty()) {
                        if (showLoadingScreen) {
                            _currentScreen.value = returnScreen
                        }
                        repingAllSavedServers()
                    } else if (showLoadingScreen) {
                        requestAddServer(AddServerRequest.MENU)
                        showMessage("Add a server first")
                    }
                    return@launch
                }

                if (showLoadingScreen) {
                    navigateTo(VpnScreen.SPLASH_FETCHING)
                }
                _fetchingStatusMessage.value = "Fetching your subscription…"
                _fetchingProgress.value = FetchingProgressState(
                    isActive = true,
                    stage = FetchingStage.DOWNLOADING,
                    headline = "Fetching & testing live",
                    detail = "Fetching your subscription…"
                )

                val subResult = fetcher.fetchMultipleSubscriptionsAndRankTop15(
                    subscriptions = subs,
                    fallbackUrls = fallbackUrls,
                    context = getApplication(),
                    settings = _settings.value,
                    onProgressState = { progress ->
                        _fetchingProgress.value = progress
                        _fetchingStatusMessage.value = progress.detail
                    },
                    onProgress = { step -> _fetchingStatusMessage.value = step },
                    onSubscriptionStats = { staleSub, ok, count ->
                        val sub = dao.getSubscriptionByUrl(staleSub.url) ?: staleSub
                        val updatedSub = if (ok) {
                            sub.copy(
                                successPulls = sub.successPulls + 1,
                                lastFetchedAt = System.currentTimeMillis(),
                                serverCount = count
                            )
                        } else {
                            sub.copy(failedPulls = sub.failedPulls + 1)
                        }
                        dao.updateSubscription(updatedSub)
                    },
                    onSubscriptionMeta = ::saveSubscriptionMeta
                )

                subResult.fold(
                    onSuccess = { rankedTop15 ->
                        val withSelected = rankedTop15.mapIndexed { idx, srv ->
                            srv.copy(isSelected = idx == 0)
                        }
                        val stored = dao.replaceServers(
                            withSelected,
                            if (_settings.value.subReplaceExisting) Replaced.Fetched else Replaced.None
                        )
                        // Not stored: the list is as it was, and the reason is on screen.
                        if (!stored) canSaveOrTell()

                        if (showLoadingScreen && _currentScreen.value == VpnScreen.SPLASH_FETCHING) {
                            _screenStack.value = listOf(VpnScreen.CONNECTED_HOME, returnScreen).distinct()
                            _currentScreen.value = returnScreen
                        }

                        val fastest = withSelected.firstOrNull().takeIf { stored }
                        if (autoConnectAfterFetch && fastest != null) {
                            val savedFirst = dao.getAllServersOnce().firstOrNull { it.isSelected } ?: fastest
                            connectToServer(savedFirst)
                        } else if (fastest != null) {
                            val ip = fetcher.resolveServerIpAddress(fastest.host)
                            _telemetry.update { it.copy(serverIpLabel = ip) }
                        }
                    },
                    onFailure = { error ->
                        val existing = dao.getAllServersOnce()
                        if (existing.isNotEmpty()) {
                            _fetchingStatusMessage.value = "Re-testing saved servers…"
                            val reRanked = fetcher.benchmarkAndRankTop15(
                                servers = existing,
                                context = getApplication(),
                                settings = _settings.value
                            ) { step ->
                                _fetchingStatusMessage.value = step
                            }
                            if (reRanked.isNotEmpty()) {
                                dao.replaceServers(
                                    reRanked.mapIndexed { index, srv -> srv.copy(isSelected = index == 0) },
                                    Replaced.All
                                )
                            }
                            if (showLoadingScreen && _currentScreen.value == VpnScreen.SPLASH_FETCHING) {
                                _currentScreen.value = returnScreen
                            }
                        } else {
                            if (showLoadingScreen) {
                                _currentScreen.value = VpnScreen.SERVER_LIST
                                _addServerRequest.value = AddServerRequest.SUBSCRIPTION
                            }
                            showMessage(fetchFailureMessage(error, "check subscription URL"))
                        }
                    }
                )
            } finally {
                _fetchingProgress.value = FetchingProgressState(isActive = false, stage = FetchingStage.IDLE)
            }
        }
    }

    private suspend fun saveSubscriptionMeta(url: String, meta: SubscriptionMeta) {
        val row = dao.getSubscriptionByUrl(url.trim()) ?: dao.getSubscriptionByUrl(url) ?: return
        dao.updateSubscription(row.withMeta(meta))
    }

    fun deleteSubscription(url: String) {
        viewModelScope.launch {
            val key = url.trim()
            val count = dao.getAllServersOnce().count { !it.isCustom && it.subscriptionUrl.trim() == key }
            dao.deleteServersBySubscription(key)
            dao.deleteSubscriptionByUrl(key)
            // The saved copy of its server list goes with it.
            SubscriptionCache.delete(getApplication<Application>(), key)
            if (_settings.value.activeSubscriptionUrl.trim() == key) {
                updateSettings { it.copy(activeSubscriptionUrl = "") }
            }
            if (_selectedCategory.value == key) _selectedCategory.value = ServerCategory.ALL_KEY
        }
    }

    fun addAndFetchSubscriptionUrl(rawUrlOrLinks: String) {
        val input = rawUrlOrLinks.trim()
            .replaceFirst(Regex("^https?://(?=https?://)", RegexOption.IGNORE_CASE), "")
        if (input.isBlank()) {
            showMessage("Invalid subscription URL or link")
            return
        }

        if (isDirectServerInput(input)) {
            importFromTextOrClipboard(input)
            return
        }

        if (V2RayParserAndFetcher.isBlockedPlainHttp(input)) {
            showMessage(PlainHttpBlockedException.USER_MESSAGE)
            return
        }

        fetchSweepJob?.cancel()
        fetchSweepJob = viewModelScope.launch {
            if (!canSaveOrTell()) return@launch
            updateSettings { it.copy(activeSubscriptionUrl = input) }
            navigateTo(VpnScreen.SPLASH_FETCHING)
            try {
                _fetchingStatusMessage.value = "Connecting to subscription feed…"
                _fetchingProgress.value = FetchingProgressState(
                    isActive = true,
                    stage = FetchingStage.DOWNLOADING,
                    headline = "Fetching servers",
                    detail = "Connecting to subscription feed…"
                )
                dao.deleteSubscriptionByUrl(input)
                dao.insertSubscription(
                    SubscriptionEntity(
                        url = input,
                        autoUpdate = _settings.value.subAutoUpdate,
                        replaceExisting = _settings.value.subReplaceExisting
                    )
                )

                val fetchResult = fetcher.fetchSubscriptionServersOnly(
                    subscriptionUrl = input,
                    context = getApplication(),
                    settings = _settings.value,
                    onProgress = { status ->
                        _fetchingStatusMessage.value = status
                    },
                    onSubscriptionMeta = ::saveSubscriptionMeta
                )

                fetchResult.fold(
                    onSuccess = { nodes ->
                        val stored = dao.replaceServers(
                            nodes.mapIndexed { index, srv -> srv.copy(pingMs = 0, isSelected = index == 0) },
                            if (_settings.value.subReplaceExisting) Replaced.FetchedOf(input) else Replaced.None
                        )
                        // Not stored: the list is as it was, and the reason is on screen.
                        if (!stored) canSaveOrTell()
                        if (_currentScreen.value == VpnScreen.SPLASH_FETCHING) {
                            _screenStack.value = listOf(VpnScreen.CONNECTED_HOME, VpnScreen.SERVER_LIST)
                            _currentScreen.value = VpnScreen.SERVER_LIST
                        }
                        if (stored) testSubscriptionServersInBackground(input)
                    },
                    onFailure = { err ->
                        _addServerRequest.value = AddServerRequest.SUBSCRIPTION
                        showMessage(fetchFailureMessage(err, "unknown error"))
                    }
                )
            } finally {
                _fetchingProgress.value = FetchingProgressState(isActive = false, stage = FetchingStage.IDLE)
            }
        }
    }

    private fun testSubscriptionServersInBackground(subscriptionUrl: String) {
        repingJob?.cancel()
        repingJob = viewModelScope.launch {
            _isRepingAll.value = true
            try {
                val initial = dao.getAllServersOnce()
                    .filter { !it.isCustom && it.subscriptionUrl.trim() == subscriptionUrl }
                if (initial.isEmpty()) return@launch
                val initialSelectedId = initial.firstOrNull { it.isSelected }?.id

                val enriched = fetcher.enrichCountryAndIp(initial)
                enriched.forEach { s ->
                    dao.updateServerGeo(s.id, s.countryName, s.countryCode, s.resolvedIp, s.protocolDisplay)
                }
                val enrichedById = enriched.associateBy { it.id }

                val exitGeoSem = kotlinx.coroutines.sync.Semaphore(3)
                val results = coroutineScope {
                    initial.map { server ->
                        async {
                            val ping = verifyServerLatencyOrNull(server)
                            if (ping != null) {
                                dao.updateServerPing(server.id, ping, System.currentTimeMillis())

                                val e = enrichedById[server.id]
                                if (e != null && fetcher.needsExitCountryCheck(server, e.countryCode)) {
                                    exitGeoSem.withPermit {
                                        fetcher.measureExitCountry(server, _settings.value)
                                    }?.let { (name, code) ->
                                        val label = name.ifBlank { code }
                                        dao.updateServerGeo(server.id, label, code, e.resolvedIp, e.protocolDisplay)
                                    }
                                }
                            }
                            server.id to ping
                        }
                    }.awaitAll()
                }

                val passed = results.filter { it.second != null }
                if (passed.isEmpty()) {
                    showMessage(offlineOr(MSG_NO_SERVERS_REACHABLE))
                    return@launch
                }

                results.filter { it.second == null }.forEach { (id, _) ->
                    val stillSelected = dao.getAllServersOnce().firstOrNull { it.id == id }?.isSelected == true
                    if (!stillSelected) dao.deleteServerById(id)
                }
                val ranked = passed.sortedBy { it.second }
                ranked.forEachIndexed { index, (id, _) ->
                    dao.updateServerRank(id, index < 15, index + 1)
                }

                val busy = shown().let { it.isConnected || it.isConnecting }
                val current = dao.getAllServersOnce().firstOrNull { it.isSelected }
                if (!busy && (current == null || current.id == initialSelectedId)) {
                    dao.clearSelection()
                    dao.markSelected(ranked.first().first)
                }
            } finally {
                _isRepingAll.value = false
            }
        }
    }

    fun importFromTextOrClipboard(rawText: String) {
        val trimmed = rawText.trim()
        if (trimmed.isBlank()) {
            showMessage("Clipboard has no server link")
            return
        }
        viewModelScope.launch {
            if (!canSaveOrTell()) return@launch
            val parsed = fetcher.parseImportPayload(trimmed, isCustom = true)
            if (parsed.isEmpty()) {
                showMessage("No valid server link or config found")
                return@launch
            }
            val candidatePool = fetcher.selectDiverseCandidatePool(parsed, maxCandidates = 360)
            val benchmarked = fetcher.benchmarkAndRankTop15(
                servers = candidatePool,
                context = getApplication(),
                settings = _settings.value
            )
            if (benchmarked.isEmpty()) {
                showMessage(offlineOr(MSG_NO_SERVERS_REACHABLE))
                return@launch
            }
            val toInsert = benchmarked.mapIndexed { idx, server ->
                server.copy(isSelected = idx == 0)
            }
            if (!dao.replaceServers(toInsert, Replaced.None)) {
                canSaveOrTell()
                return@launch
            }
            navigateTo(VpnScreen.SERVER_LIST)
        }
    }

    fun addManualCustomServer(
        countryName: String,
        host: String,
        port: Int,
        protocol: String,
        transport: String,
        uuidOrPassword: String,
        sni: String,
        rawJsonInput: String,
        publicKey: String = "",
        shortId: String = "",
        wsPath: String = "",
        wsHost: String = "",
        grpcServiceName: String = ""
    ) {
        viewModelScope.launch {
            if (!canSaveOrTell()) return@launch
            if (rawJsonInput.trim().startsWith("{")) {
                val parsedFromJson = fetcher.parseRawXrayJson(rawJsonInput.trim(), isCustom = true)
                if (parsedFromJson.isEmpty()) {
                    showMessage("Invalid config: check outbounds")
                    return@launch
                }
                val candidate = parsedFromJson.first()
                val verifiedPing = verifyServerLatencyOrNull(candidate)
                if (verifiedPing == null) {
                    showMessage(offlineOr("${candidate.host}:${candidate.port} unreachable"))
                    return@launch
                }
                val verified = candidate.copy(pingMs = verifiedPing, isSelected = true, isCustom = true)
                if (!dao.replaceServers(listOf(verified), Replaced.None)) {
                    canSaveOrTell()
                    return@launch
                }
                _selectedCategory.value = ServerCategory.DEFAULT_KEY
                navigateTo(VpnScreen.SERVER_LIST)
                showMessage("Added ${verified.countryName} · $verifiedPing ms")
                return@launch
            }

            val cleanHost = host.trim()
            if (cleanHost.isBlank()) {
                showMessage("Invalid hostname or IP address")
                return@launch
            }
            if (uuidOrPassword.isBlank()) {
                showMessage("Enter a UUID or password")
                return@launch
            }

            val normalizedProtocol = if (protocol.contains("Hysteria", ignoreCase = true)) {
                "Hysteria2 (Xray)"
            } else if (protocol.contains("Shadowsocks", ignoreCase = true)) {
                "Shadowsocks (Xray)"
            } else {
                "$protocol (V2Ray)"
            }
            val normalizedTransport = when {
                protocol.contains("Hysteria", ignoreCase = true) -> "Hysteria2"
                transport.equals("WS", ignoreCase = true) -> "WebSocket"
                else -> transport
            }

            val baseServer = ServerEntity(
                countryName = countryName.trim(),
                countryCode = "XX",
                protocolDisplay = "V2Ray · $normalizedTransport",
                protocolCore = normalizedProtocol,
                transport = normalizedTransport,
                host = cleanHost,
                port = port.coerceIn(1, 65535),
                uuidOrPassword = uuidOrPassword.trim(),
                sni = sni.trim(),
                publicKey = publicKey.trim(),
                pingMs = 0,
                isRecommendedTop15 = true,
                rankOrder = 1,
                isSelected = true,
                isCustom = true
            )
            val generatedJson = fetcher.generateXrayJsonForServer(
                server = baseServer,
                wsPath = wsPath.trim(),
                wsHost = wsHost.trim(),
                grpcServiceName = grpcServiceName.trim(),
                shortId = shortId.trim()
            )
            val testableServer = baseServer.copy(rawConfigJson = generatedJson)

            val verifiedPing = verifyServerLatencyOrNull(testableServer)
            if (verifiedPing == null) {
                showMessage(offlineOr("$cleanHost:$port unreachable"))
                return@launch
            }

            val enriched = fetcher.enrichServerWithIpAndCountry(
                testableServer.copy(pingMs = verifiedPing),
                rank = 1
            )
            val finalServer = if (countryName.trim().isNotBlank()) {
                enriched.copy(countryName = countryName.trim(), rawConfigJson = generatedJson, isCustom = true)
            } else {
                enriched.copy(rawConfigJson = generatedJson, isCustom = true)
            }
            if (!dao.replaceServers(listOf(finalServer), Replaced.None)) {
                canSaveOrTell()
                return@launch
            }
            _selectedCategory.value = ServerCategory.DEFAULT_KEY
            navigateTo(VpnScreen.SERVER_LIST)
        }
    }

    fun pingSingleServer(server: ServerEntity) {
        viewModelScope.launch {
            val livePing = verifyServerLatencyOrNull(server)
            if (livePing != null) {
                dao.updateServer(server.copy(pingMs = livePing))
            } else {
                dao.updateServer(server.copy(pingMs = 0))
                showMessage(offlineOr("${serverLabel(server)} unreachable"))
            }
        }
    }

    fun repingAllSavedServers() {
        if (repingJob?.isActive == true) {
            showMessage("Speed test already running")
            return
        }
        repingJob = viewModelScope.launch {
            _isRepingAll.value = true
            try {
            val existing = dao.getAllServersOnce()
            if (existing.isEmpty()) {
                showMessage("No saved servers to test")
                return@launch
            }
            val semaphore = Semaphore(8)
            val updated = coroutineScope {
                existing.map { server ->
                    async {
                        semaphore.withPermit {
                            val ping = verifyServerLatencyOrNull(server) ?: 0
                            val updatedEntity = server.copy(pingMs = ping)
                            dao.updateServer(updatedEntity)
                            updatedEntity
                        }
                    }
                }.awaitAll()
            }
            if (updated.none { it.pingMs > 0 }) {
                showMessage(offlineOr(MSG_NO_SERVERS_REACHABLE))
            }
            } finally {
                _isRepingAll.value = false
            }
        }
    }

    private suspend fun verifyServerLatencyOrNull(server: ServerEntity): Int? {
        return when (val probe = fetcher.measureRealXrayDelayOrNull(getApplication(), server, _settings.value)) {
            is XrayProbeResult.Success -> probe.delayMs
            XrayProbeResult.NativeUnavailable -> withContext(Dispatchers.IO) {
                fetcher.measureRealTcpLatencyOrNull(server.host, server.port, 1800)
            }
            XrayProbeResult.Unreachable -> null
        }
    }

    fun deleteServer(server: ServerEntity) {
        viewModelScope.launch {
            dao.deleteServerById(server.id)
        }
    }

    fun deleteServersByIds(ids: Set<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            ids.forEach { dao.deleteServerById(it) }
        }
    }

    fun deleteDuplicateServers() {
        viewModelScope.launch {
            val all = dao.getAllServersOnce()
            val seen = HashSet<String>()
            val duplicates = mutableListOf<ServerEntity>()
            all.sortedByDescending { it.isSelected }
                .forEach { server ->
                    val key = "${server.host.lowercase()}:${server.port}:${server.protocolCore.lowercase()}:${server.uuidOrPassword}"
                    if (!seen.add(key)) {
                        duplicates += server
                    }
                }
            if (duplicates.isEmpty()) {
                showMessage("No duplicate servers found")
            } else {
                duplicates.forEach { dao.deleteServerById(it.id) }
            }
        }
    }

    fun deleteInvalidServers() {
        viewModelScope.launch {
            val invalid = dao.getAllServersOnce().filter { it.pingMs <= 0 }
            if (invalid.isEmpty()) {
                showMessage("No unreachable servers found")
            } else {
                invalid.forEach { dao.deleteServerById(it.id) }
                showMessage("Removed ${invalid.size} unreachable server(s)")
            }
        }
    }

    fun openQrShare(server: ServerEntity) {
        val raw = fetcher.resolveConfigJson(server)
        _sharingQrServer.value = server.copy(rawConfigJson = raw)
    }

    fun closeQrShare() {
        _sharingQrServer.value = null
    }

    fun buildExportBackupPayload(servers: List<ServerEntity> = allServers.value): String =
        Companion.buildExportBackupPayload(servers, fetcher)

    companion object {
        /** What the banner says after the user asked to remove what cannot be opened. */
        internal fun removalMessage(removal: Removal): String = when (removal) {
            Removal.Kept -> "Nothing was removed. The key may still come back, and your saved servers with it."
            is Removal.Done -> {
                val removed = when (removal.items) {
                    0 -> "Done."
                    1 -> "Removed 1 item that could not be opened."
                    else -> "Removed ${removal.items} items that could not be opened."
                }
                when {
                    removal.state != StorageState.ENCRYPTED ->
                        "$removed Android's keystore could not make a new key, so what you add is stored unencrypted."
                    removal.items == 0 -> "$removed New servers will be encrypted."
                    else -> removed
                }
            }
        }

        /** What the banner says after every server in the list was deleted. [kept] could not be opened and stayed. */
        internal fun allClearedMessage(kept: Int): String = when (kept) {
            0 -> "All servers cleared"
            1 -> "All servers in the list cleared. 1 that cannot be opened was kept; see Privacy Center."
            else -> "All servers in the list cleared. $kept that cannot be opened were kept; see Privacy Center."
        }

        /**
         * What the banner says when something could not be saved, fetched or opened because a key
         * exists for the saved servers and cannot be used. [state] is what stands in the way.
         */
        internal fun storageBlockedMessage(state: StorageState): String = when (state) {
            StorageState.KEY_LOST ->
                "The key for your saved servers is gone, so nothing can be opened or saved. " +
                    "Make a new key in Settings, under Privacy Center."
            else ->
                "Android's keystore is not handing over the key for your saved servers, so nothing can be " +
                    "opened or saved right now. Try again in a moment, or see Privacy Center."
        }

        /** What the banner says after the user asked the keystore for the key again. */
        internal fun keyRetryMessage(state: StorageState): String = when (state) {
            StorageState.ENCRYPTED -> "The key is back. Your saved servers can be opened again."
            StorageState.KEY_UNREADABLE -> "Still no key from Android's keystore. Nothing was changed."
            StorageState.KEY_LOST -> "Android's keystore says the key is gone."
            StorageState.KEYSTORE_UNAVAILABLE -> "Android's keystore cannot make a key on this phone."
        }

        fun buildExportBackupPayload(
            servers: List<ServerEntity>,
            fetcher: V2RayParserAndFetcher = V2RayParserAndFetcher()
        ): String {
            if (servers.isEmpty()) return ""
            val uris = servers.mapNotNull { it.shareUri.trim().takeIf { u -> u.isNotEmpty() } }
            if (uris.isNotEmpty() && uris.size == servers.size) {
                return uris.joinToString("\n")
            }
            if (uris.isNotEmpty() && servers.none { it.rawConfigJson.isNotBlank() }) {
                return uris.joinToString("\n")
            }
            val outbounds = JSONArray()
            servers.forEach { server ->
                val raw = fetcher.resolveConfigJson(server)
                try {
                    val root = JSONObject(raw)
                    val obs = root.optJSONArray("outbounds")
                    if (obs != null && obs.length() > 0) {
                        val primary = obs.optJSONObject(0)
                        if (primary != null) outbounds.put(primary)
                    }
                } catch (_: Exception) {
                }
            }
            return if (outbounds.length() > 0) {
                JSONObject().put("outbounds", outbounds).toString(2)
            } else {
                uris.joinToString("\n")
            }
        }
    }

    fun clearXrayLogs() {
        XrayVpnService.clearLogs()
    }

    fun openJsonInspector(server: ServerEntity) {
        val json = fetcher.resolveConfigJson(server)
        _inspectingJsonServer.value = server.copy(rawConfigJson = json)
    }

    fun closeJsonInspector() {
        _inspectingJsonServer.value = null
    }

    fun saveEditedServerJson(server: ServerEntity, updatedJson: String) {
        val validationError = validateXrayConfigJson(updatedJson)
        if (validationError != null) {
            showMessage(validationError)
            return
        }
        viewModelScope.launch {
            // The editor stays open with the text in it when the change cannot be saved.
            if (!canSaveOrTell()) return@launch
            dao.updateServer(server.copy(rawConfigJson = updatedJson.trim()))
            _inspectingJsonServer.value = null
        }
    }

    fun editServerLink(server: ServerEntity, newLink: String): String? {
        val parsed = runCatching {
            fetcher.parseImportPayload(newLink, server.subscriptionUrl, server.isCustom).firstOrNull()
        }.getOrNull() ?: return "These details don't make a valid server"
        val sameEndpoint = parsed.host.equals(server.host, ignoreCase = true) && parsed.port == server.port
        val updated = parsed.copy(
            id = server.id,
            isSelected = server.isSelected,
            isCustom = server.isCustom,
            subscriptionUrl = server.subscriptionUrl,
            createdAt = server.createdAt,
            rankOrder = server.rankOrder,
            isRecommendedTop15 = server.isRecommendedTop15,
            pingMs = if (sameEndpoint) server.pingMs else parsed.pingMs,
            lastSpeedMbps = if (sameEndpoint) server.lastSpeedMbps else parsed.lastSpeedMbps,
            lastAliveAt = if (sameEndpoint) server.lastAliveAt else parsed.lastAliveAt
        )
        viewModelScope.launch {
            if (!canSaveOrTell()) return@launch
            val oldKey = server.favoriteKey()
            val newKey = updated.favoriteKey()
            if (oldKey != newKey && oldKey in _favoriteKeys.value) {
                val moved = (_favoriteKeys.value - oldKey) + newKey
                _favoriteKeys.value = moved
                prefsStore.saveFavoriteKeys(moved)
            }
            dao.updateServer(updated)
        }
        return null
    }

    private fun validateXrayConfigJson(rawJson: String): String? {
        return try {
            val root = JSONObject(rawJson.trim())
            val outbounds: JSONArray? = root.optJSONArray("outbounds")
            if (outbounds == null || outbounds.length() == 0) {
                return "Invalid Xray JSON: missing 'outbounds' array"
            }
            val hasProxyOutbound = (0 until outbounds.length()).any { idx ->
                val proto = outbounds.optJSONObject(idx)?.optString("protocol", "").orEmpty().lowercase()
                proto.isNotBlank() && proto !in listOf("freedom", "blackhole", "dns", "direct", "block")
            }
            if (!hasProxyOutbound) {
                return "Invalid config: no proxy outbound"
            }
            null
        } catch (e: Exception) {
            "Invalid config: ${e.message ?: "parse error"}"
        }
    }

    private fun isDirectServerInput(input: String): Boolean {
        val lower = input.trim().lowercase()
        return lower.startsWith("vmess://") ||
            lower.startsWith("vless://") ||
            lower.startsWith("trojan://") ||
            lower.startsWith("ss://") ||
            lower.startsWith("hy2://") ||
            lower.startsWith("hysteria2://") ||
            lower.startsWith("wireguard://") ||
            lower.startsWith("socks://") ||
            lower.startsWith("socks5://") ||
            lower.startsWith("{")
    }

    fun updateSettings(transform: (AppSettingsState) -> AppSettingsState) {
        var subAutoUpdateChanged = false
        var perAppChanged = false
        var routingChanged = false
        var latestSettings = _settings.value
        var historyTurnedOff = false
        var lookupsChanged = false
        _settings.update { current ->
            val updated = transform(current)
            historyTurnedOff = current.usageHistoryEnabled && !updated.usageHistoryEnabled
            lookupsChanged = current.onlineLookups != updated.onlineLookups
            subAutoUpdateChanged = updated.subAutoUpdate != current.subAutoUpdate ||
                updated.updateIntervalLabel != current.updateIntervalLabel
            perAppChanged = updated.perAppProxyEnabled != current.perAppProxyEnabled ||
                updated.bypassSelectedApps != current.bypassSelectedApps ||
                updated.splitExcludeApps != current.splitExcludeApps ||
                updated.splitIncludeApps != current.splitIncludeApps
            routingChanged = updated.netShieldEnabled != current.netShieldEnabled ||
                updated.blockAdultContent != current.blockAdultContent ||
                updated.splitExcludeIps != current.splitExcludeIps ||
                updated.splitIncludeIps != current.splitIncludeIps ||
                updated.routingMode != current.routingMode ||
                updated.ipv6Enabled != current.ipv6Enabled ||
                updated.blockQuic != current.blockQuic ||
                updated.mtu != current.mtu ||
                updated.customDnsEnabled != current.customDnsEnabled ||
                updated.customDnsList != current.customDnsList ||
                updated.rootMode != current.rootMode
            latestSettings = updated
            prefsStore.saveSettings(updated)
            updated
        }
        if (subAutoUpdateChanged) {
            NothingJobScheduler.schedulePeriodicMaintenance(getApplication(), latestSettings)
        }
        // Switching history off also erases what was recorded: "off" should leave nothing behind.
        if (historyTurnedOff) com.nothing.vpn.data.UsageStore.clear(getApplication())
        if (lookupsChanged) refreshRealPublicIp()
        if ((perAppChanged || routingChanged) && shown().let { it.isConnected || it.isConnecting }) {
            showMessage(
                if (perAppChanged) "Reconnect to apply split tunneling"
                else "Reconnect to apply settings"
            )
        }
    }

    fun clearServerCacheAndReset() {
        connectJob?.cancel()
        connectJob = null
        viewModelScope.launch {
            stopAndroidVpnService()
            prefsStore.clearActiveTunnelSnapshot()
            _telemetry.value = ConnectionTelemetryState()
            dao.deleteAllServers()
            // Servers that cannot be opened are in no list and were not among those to delete.
            val kept = withTimeoutOrNull(2_000) { protection.report.first() }?.unreadableServers ?: 0
            showMessage(allClearedMessage(kept))
        }
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun showMessage(msg: String) {
        _snackbarMessage.value = msg
    }

    /** Why a subscription could not be downloaded, in words that fit the banner. */
    private fun fetchFailureMessage(error: Throwable, fallback: String): String =
        if (error is PlainHttpBlockedException) PlainHttpBlockedException.USER_MESSAGE
        else offlineOr("Couldn't fetch servers: ${error.message ?: fallback}")

    /** If the device itself is offline, say that instead of blaming the server. */
    private fun offlineOr(msg: String): String =
        if (hasInternet(getApplication<Application>())) msg else MSG_NO_INTERNET

    private fun serverLabel(server: ServerEntity): String =
        server.countryName.ifBlank { "${server.host}:${server.port}" }

    private fun startAndroidVpnService(server: ServerEntity) {
        try {
            val ctx = getApplication<Application>()
            val currentSettings = _settings.value
            val baseJson = fetcher.resolveConfigJson(server)
            val xrayJson = fetcher.applyRuntimeSettingsToXrayJson(baseJson, currentSettings)
                ?: error("this server's configuration is not valid")
            val intent = XrayVpnService.connectIntent(ctx, server, currentSettings, xrayJson)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        } catch (e: Exception) {
            _telemetry.update { it.copy(isConnecting = false, isConnected = false) }
            showMessage("Couldn't start VPN: ${e.message}")
        }
    }

    private fun stopAndroidVpnService() {
        try {
            val ctx = getApplication<Application>()
            val intent = Intent(ctx, XrayVpnService::class.java).apply {
                action = XrayVpnService.ACTION_DISCONNECT
            }
            ctx.startService(intent)
        } catch (_: Exception) {
        }
    }
}

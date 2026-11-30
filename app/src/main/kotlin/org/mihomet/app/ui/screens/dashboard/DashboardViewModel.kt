package org.mihomet.app.ui.screens.dashboard

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.network.NodePingTester
import org.mihomet.app.core.root.RootShellManager
import org.mihomet.app.core.root.RootTProxyService
import org.mihomet.app.core.vpn.MihometVpnService
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.api.TrafficSample
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.ui.screens.proxies.ProxyGroupUiModel
import org.mihomet.app.ui.screens.proxies.applySelection
import org.mihomet.app.ui.screens.proxies.selectionPath
import org.yaml.snakeyaml.Yaml
import java.io.File

data class DashboardUiState(
    val isRunning: Boolean = false,
    val isRootMode: Boolean = true,
    val activeProfileName: String = "",
    val currentTraffic: TrafficSample = TrafficSample(),
    val trafficHistory: List<TrafficSample> = emptyList(),
    val activeMode: ProxyMode = ProxyMode.RULE,
    val primaryGroup: String = "",
    val selectedNode: String = "",
    val selectedNodeDelay: Long = 0,
    val connectionsCount: Int = 0,
    val memoryInuse: Long = 0L,
    val isConnecting: Boolean = false,
    val isDisconnecting: Boolean = false
)

class DashboardViewModel(
    private val settingsRepository: SettingsRepository,
    private val profileDao: ProfileDao,
    private val apiClientProvider: MihomoApiClientProvider,
    private val context: Context
) : ViewModel() {

    private val _uiState = MutableStateFlow(DashboardUiState())
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()

    private var trafficJob: Job? = null
    private var coreStatsJob: Job? = null
    private var memoryJob: Job? = null
    private val historyBuffer = mutableListOf<TrafficSample>()

    private companion object {
        /** Bounded wait for the opposite-mode teardown during a mode switch. */
        const val TEARDOWN_WAIT_TIMEOUT_MS = 10_000L

        /** Poll interval for the connections-count / core-memory stats. */
        const val CORE_STATS_POLL_INTERVAL_MS = 15_000L

        /** A detached root daemon is adopted only after its controller answers. */
        const val ROOT_ADOPTION_PROBE_TIMEOUT_MS = 2_000L
    }

    init {
        // Observe settings (root mode, proxy mode, selected node)
        viewModelScope.launch {
            settingsRepository.settingsFlow.collect { settings ->
                _uiState.update {
                    it.copy(
                        isRootMode = settings.isRootMode,
                        activeMode = settings.proxyMode,
                        selectedNode = settings.selectedNodeName
                    )
                }
            }
        }

        // Observe active profile name
        viewModelScope.launch {
            profileDao.getSelectedProfileFlow().collect { profile ->
                _uiState.update {
                    it.copy(activeProfileName = profile?.name ?: "")
                }
            }
        }

        // Track running status from ServiceState
        viewModelScope.launch {
            ServiceState.isRunning.collect { running ->
                android.util.Log.d("MihometVpn", "DashboardViewModel received ServiceState.isRunning = $running")
                if (!running && _uiState.value.isDisconnecting) {
                    delay(350) // Graceful completion of spin-down animation
                }
                _uiState.update { it.copy(isRunning = running, isConnecting = false, isDisconnecting = false) }
                if (running) {
                    startTrafficMonitor()
                    startCoreStatsMonitor()
                    syncActiveProxy()
                } else {
                    stopTrafficMonitor()
                    stopCoreStatsMonitor()
                }
            }
        }

        // Periodic root daemon check (if UI process restarted).
        // Skipped while ServiceState.isRunning is true: the running status is
        // already reflected there, so shell polling is only needed while the
        // service is off and we wait to adopt a background mihomo instance.
        viewModelScope.launch {
            while (isActive) {
                if (_uiState.value.isRootMode && !ServiceState.isRunning.value) {
                    val rootRunning = withContext(Dispatchers.IO) {
                        RootShellManager.isDaemonRunning()
                    }
                    if (rootRunning) {
                        val ready = withTimeoutOrNull(ROOT_ADOPTION_PROBE_TIMEOUT_MS) {
                            apiClientProvider.awaitCurrent().getVersion().isSuccess
                        } ?: false
                        if (ready) {
                            ServiceState.setRunning(RunningService.ROOT)
                        }
                    }
                }
                delay(5000)
            }
        }
    }

    fun startProxy() {
        val isRoot = _uiState.value.isRootMode
        android.util.Log.d("MihometVpn", "DashboardViewModel.startProxy() called, isRoot=$isRoot")
        _uiState.update { it.copy(isConnecting = true, isDisconnecting = false) }
        viewModelScope.launch {
            if (isRoot) {
                if (ServiceState.runningService.value == RunningService.VPN) {
                    // Mode switch VPN -> ROOT: stop the VPN and wait until it has
                    // fully torn down (its ACTION_STOP handler clears ServiceState)
                    // before arming root firewall rules.
                    MihometVpnService.stop(context)
                    withTimeoutOrNull(TEARDOWN_WAIT_TIMEOUT_MS) {
                        ServiceState.runningService.first { it == RunningService.NONE }
                    }
                }
                RootTProxyService.start(context)
            } else {
                // Mode switch ROOT -> VPN: stop the root session if it is tracked as
                // running, or if an untracked daemon is still up (the 5s adoption
                // loop may not have fired yet), and WAIT for the asynchronous
                // teardown (firewall rules + daemon) before claiming the TUN.
                val rootSessionUp = ServiceState.runningService.value == RunningService.ROOT ||
                        withContext(Dispatchers.IO) { RootShellManager.isDaemonRunning() }
                if (rootSessionUp) {
                    RootTProxyService.stop(context)
                    withTimeoutOrNull(TEARDOWN_WAIT_TIMEOUT_MS) {
                        RootTProxyService.teardownCompleted?.await()
                    }
                }
                MihometVpnService.start(context)
            }
        }
    }

    fun stopProxy() {
        // Stop the service that is ACTUALLY running, not the one the current
        // settings would start: the mode toggle may have been flipped while the
        // other mode was still up, so stopping by setting can address the wrong
        // service (audit P1 §5a).
        val running = ServiceState.runningService.value
        android.util.Log.d("MihometVpn", "DashboardViewModel.stopProxy() called, runningService=$running")
        _uiState.update { it.copy(isDisconnecting = true, isConnecting = false) }
        viewModelScope.launch {
            when (running) {
                RunningService.ROOT -> RootTProxyService.stop(context)
                RunningService.VPN -> MihometVpnService.stop(context)
                // Nothing tracked as running: fall back to the configured mode
                // (covers an untracked daemon before the adoption loop fires).
                RunningService.NONE -> if (_uiState.value.isRootMode) {
                    RootTProxyService.stop(context)
                } else {
                    MihometVpnService.stop(context)
                }
            }
        }
    }

    fun toggleProxy() {
        if (_uiState.value.isRunning) {
            stopProxy()
        } else {
            startProxy()
        }
    }

    fun setMode(mode: ProxyMode) {
        viewModelScope.launch {
            settingsRepository.updateProxyMode(mode)
            val api = apiClientProvider.current()
            api.updateMode(mode.apiValue).onSuccess {
                if (mode == ProxyMode.GLOBAL) syncGlobalSelection(api)
            }
        }
    }

    /**
     * In mihomo global mode all traffic bypasses rules and follows the GLOBAL
     * selector, whose choice is independent of the panel group the user picked
     * a node in. Left alone, GLOBAL stays on its default (the first proxy in
     * the config — frequently a dead node), so "All sites" looks broken while
     * "Smart" (rule) mode works. Point GLOBAL at the user's effective node.
     */
    private suspend fun syncGlobalSelection(api: org.mihomet.app.data.api.MihomoApiClient) {
        val proxies = api.getProxies().getOrElse { return }
        val global = proxies.proxies["GLOBAL"] ?: return
        val persisted = settingsRepository.settingsFlow.first().selectedNodeName
        val primary = proxies.proxies.values.firstOrNull {
            (it.type.equals("Selector", true) || it.type.equals("select", true)) &&
                    !it.name.equals("GLOBAL", true)
        }
        val target = listOfNotNull(
            persisted.takeIf { it.isNotBlank() },
            primary?.now,
            primary?.all?.firstOrNull()
        ).firstOrNull { global.all?.contains(it) == true } ?: return
        if (!global.now.equals(target, ignoreCase = true)) {
            api.selectProxyNode("GLOBAL", target)
        }
    }

    private fun startTrafficMonitor() {
        trafficJob?.cancel()
        trafficJob = viewModelScope.launch {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            apiClientProvider.clientFlow.flatMapLatest { client ->
                client.streamTraffic()
            }.collect { sample ->
                historyBuffer.add(sample)
                if (historyBuffer.size > 30) {
                    historyBuffer.removeAt(0)
                }
                _uiState.update {
                    it.copy(
                        currentTraffic = sample,
                        trafficHistory = historyBuffer.toList()
                    )
                }
            }
        }
    }

    private fun stopTrafficMonitor() {
        trafficJob?.cancel()
        trafficJob = null
        historyBuffer.clear()
        _uiState.update {
            it.copy(
                currentTraffic = TrafficSample(),
                trafficHistory = emptyList()
            )
        }
    }

    /**
     * Light 15s polling of the core REST API for the dashboard status row
     * (active connections count + core memory in use). Runs only while the
     * service is running; failures (e.g. controller not ready yet) just keep
     * the previous values until the next tick.
     */
    private fun startCoreStatsMonitor() {
        coreStatsJob?.cancel()
        coreStatsJob = viewModelScope.launch {
            while (isActive) {
                val api = apiClientProvider.current()
                api.getConnections().onSuccess { response ->
                    _uiState.update { it.copy(connectionsCount = response.connections.size) }
                }
                delay(CORE_STATS_POLL_INTERVAL_MS)
            }
        }
        memoryJob?.cancel()
        memoryJob = viewModelScope.launch {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            apiClientProvider.clientFlow.flatMapLatest { client ->
                client.streamMemory()
            }.collect { memory ->
                if (memory.inuse > 0) {
                    _uiState.update { it.copy(memoryInuse = memory.inuse) }
                }
            }
        }
    }

    private fun stopCoreStatsMonitor() {
        coreStatsJob?.cancel()
        coreStatsJob = null
        memoryJob?.cancel()
        memoryJob = null
        _uiState.update {
            it.copy(
                connectionsCount = 0,
                memoryInuse = 0L
            )
        }
    }

    private fun syncActiveProxy() {
        viewModelScope.launch {
            delay(1000) // wait for external controller to initialize
            apiClientProvider.current().getProxies().onSuccess { response ->
                val primaryGroup = response.proxies.values.firstOrNull {
                    (it.type.equals("Selector", ignoreCase = true) || it.type.equals("select", ignoreCase = true)) &&
                    !it.name.equals("GLOBAL", ignoreCase = true)
                } ?: response.proxies.values.firstOrNull {
                    it.type.equals("Selector", ignoreCase = true) || it.type.equals("select", ignoreCase = true)
                }
                if (primaryGroup != null) {
                    val groupName = primaryGroup.name
                    // Read the persisted selection directly from DataStore: on the very
                    // first start the settingsFlow collector may not have emitted yet,
                    // so _uiState.value.selectedNode can still be blank and the default
                    // node would be applied instead of the user's choice.
                    val persistedSettings = settingsRepository.settingsFlow.first()
                    val currentSelected = persistedSettings.selectedNodeName

                    val groups = response.proxies.mapNotNull { (name, proxy) ->
                        if (name == "GLOBAL" && persistedSettings.proxyMode != ProxyMode.GLOBAL) return@mapNotNull null
                        val members = proxy.all ?: return@mapNotNull null
                        val type = when (proxy.type.lowercase()) {
                            "urltest" -> "url-test"
                            "loadbalance" -> "load-balance"
                            else -> proxy.type.lowercase()
                        }
                        ProxyGroupUiModel(name, type, proxy.now.orEmpty(), members, proxy.fixed.orEmpty())
                    }
                    val path = currentSelected.takeIf { it in response.proxies }?.let {
                        groups.selectionPath(it, groupName, persistedSettings.proxyMode)
                    }
                    // Restore an imported automatic group without its cached manual pins.
                    val restored = path != null && apiClientProvider.current()
                        .applySelection(groups, currentSelected, path).isSuccess
                    val targetNode = if (restored) currentSelected else {
                        primaryGroup.now ?: primaryGroup.all?.firstOrNull().orEmpty()
                    }
                    if (persistedSettings.proxyMode == ProxyMode.GLOBAL && !restored) {
                        syncGlobalSelection(apiClientProvider.current())
                    }

                    val targetProxy = response.proxies[targetNode]
                    val activeNodeName = if (targetProxy?.type.equals("URLTest", ignoreCase = true)) {
                        targetProxy?.now ?: targetNode
                    } else {
                        targetNode
                    }

                    val delay = response.proxies[activeNodeName]?.history?.lastOrNull()?.delay?.toLong()
                        ?: targetProxy?.history?.lastOrNull()?.delay?.toLong()
                        ?: primaryGroup.history.lastOrNull()?.delay?.toLong()
                        ?: 0L

                    _uiState.update {
                        it.copy(
                            primaryGroup = groupName,
                            selectedNode = targetNode,
                            selectedNodeDelay = delay
                        )
                    }
                }
            }
        }
    }
}

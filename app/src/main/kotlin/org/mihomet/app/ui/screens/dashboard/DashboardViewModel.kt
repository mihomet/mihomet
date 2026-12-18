package org.mihomet.app.ui.screens.dashboard

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.globalTarget
import org.mihomet.app.core.inferRootProxyGroup
import org.mihomet.app.core.restorableSelection
import org.mihomet.app.core.resolveSelectedProxyName
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.primaryProxyGroupName
import org.mihomet.app.core.network.NodePingTester
import org.mihomet.app.core.root.RootShellManager
import org.mihomet.app.core.root.RootTProxyService
import org.mihomet.app.core.vpn.MihometVpnService
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.api.ProxyGroupOrNode
import org.mihomet.app.data.api.TrafficSample
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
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
    private var refreshJob: Job? = null
    private val historyBuffer = mutableListOf<TrafficSample>()

    private companion object {
        /** Poll interval for the connections-count / core-memory stats. */
        const val CORE_STATS_POLL_INTERVAL_MS = 15_000L

        /** A detached root daemon is adopted only after its controller answers. */
        const val ROOT_ADOPTION_PROBE_TIMEOUT_MS = 2_000L
    }

    init {
        // Observe settings (root mode, proxy mode, selected node)
        viewModelScope.launch {
            var previousSelected: String? = null
            var previousMode: ProxyMode? = null
            settingsRepository.settingsFlow.collect { settings ->
                val preferenceChanged = previousSelected != null && previousSelected != settings.selectedNodeName
                val modeChanged = previousMode != null && previousMode != settings.proxyMode
                val isInitial = previousSelected == null
                previousSelected = settings.selectedNodeName
                previousMode = settings.proxyMode
                _uiState.update {
                    it.copy(
                        isRootMode = settings.isRootMode,
                        activeMode = settings.proxyMode,
                        selectedNode = if (preferenceChanged || (isInitial && !ServiceState.isRunning.value)) {
                            settings.selectedNodeName
                        } else {
                            it.selectedNode
                        }
                    )
                }
                if ((preferenceChanged || modeChanged) && ServiceState.isRunning.value) {
                    refreshLiveActiveProxy()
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

        // Failed starts never emit isRunning=true; phase also covers external widget/tile actions.
        viewModelScope.launch {
            ServiceState.connectionPhase.collectLatest { phase ->
                if (phase == ConnectionPhase.DISCONNECTED && _uiState.value.isDisconnecting) {
                    delay(350) // Graceful completion of spin-down animation; a new start cancels it.
                }
                _uiState.update { it.copy(
                    isRunning = ServiceState.isRunning.value,
                    isConnecting = phase == ConnectionPhase.CONNECTING,
                    isDisconnecting = phase == ConnectionPhase.DISCONNECTING
                ) }
                when (phase) {
                    ConnectionPhase.CONNECTED -> syncActiveProxy()
                    ConnectionPhase.DISCONNECTED -> {
                        val persisted = runCatching { settingsRepository.settingsFlow.first().selectedNodeName }.getOrNull()
                        if (persisted != null) {
                            _uiState.update { it.copy(selectedNode = persisted, selectedNodeDelay = 0L) }
                        }
                    }
                    else -> Unit
                }
            }
        }
        viewModelScope.launch {
            combine(ServiceState.isRunning, _uiState.subscriptionCount) { running, observers ->
                running && observers > 0
            }.distinctUntilChanged().collect { visibleAndRunning ->
                if (visibleAndRunning) {
                    startTrafficMonitor()
                    startCoreStatsMonitor()
                    refreshLiveActiveProxy()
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
            _uiState.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { visible ->
                if (!visible) return@collectLatest
                while (isActive) {
                    if (_uiState.value.isRootMode && ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED) {
                        val rootRunning = withContext(Dispatchers.IO) { RootShellManager.isDaemonRunning() }
                        if (rootRunning) {
                            withContext(Dispatchers.IO) {
                                RootShellManager.awaitAdoptableController(
                                    apiClientProvider,
                                    ROOT_ADOPTION_PROBE_TIMEOUT_MS
                                ) { ServiceState.adoptRootIfDisconnected(it) }
                            }
                        }
                    }
                    delay(5000)
                }
            }
        }
    }

    fun startProxy() {
        val isRoot = _uiState.value.isRootMode
        val requestedMode = if (isRoot) RunningService.ROOT else RunningService.VPN
        if (_uiState.value.isConnecting || _uiState.value.isDisconnecting ||
            ServiceState.connectionPhase.value.isTransitioning || ServiceState.runningService.value == requestedMode) return
        android.util.Log.d("MihometVpn", "DashboardViewModel.startProxy() called, isRoot=$isRoot")
        _uiState.update { it.copy(isConnecting = true, isDisconnecting = false) }
        viewModelScope.launch {
            try {
                if (isRoot) RootTProxyService.start(context, allowModeHandoff = true)
                else MihometVpnService.start(context, allowModeHandoff = true)
            } finally {
                _uiState.update { it.copy(isConnecting = ServiceState.connectionPhase.value == ConnectionPhase.CONNECTING) }
            }
        }
    }

    fun stopProxy() {
        // Stop the service that is ACTUALLY running, not the one the current
        // settings would start: the mode toggle may have been flipped while the
        // other mode was still up, so stopping by setting can address the wrong
        // service (audit P1 §5a).
        if (_uiState.value.isDisconnecting) return
        val running = ServiceState.connectionService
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
    private suspend fun syncGlobalSelection(api: org.mihomet.app.data.api.MihomoApiClient): String? {
        val proxies = api.getProxies().getOrElse { return null }
        val global = proxies.proxies["GLOBAL"] ?: return null
        val settings = settingsRepository.settingsFlow.first()
        val primary = primaryProxyGroup(proxies.proxies, settings) ?: return null
        val preferred = primary.restorableSelection(settings.selectedNodeName)
        val active = if (preferred != null && primary.now != preferred &&
            api.selectProxyNode(primary.name, preferred).isSuccess
        ) primary.copy(now = preferred) else primary
        val target = active.globalTarget(global) ?: return null
        if (global.now != target) {
            api.selectProxyNode("GLOBAL", target)
        }
        return target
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

    private suspend fun primaryProxyGroup(proxies: Map<String, ProxyGroupOrNode>, settings: AppSettings): ProxyGroupOrNode? {
        if (proxies.values.none { it.all != null }) return null
        val runtimeRoot = withContext(Dispatchers.IO) {
            try {
                val profile = profileDao.getSelectedProfile()
                val source = if (profile != null && File(profile.filePath).exists()) {
                    File(profile.filePath).readText()
                } else context.assets.open("default_config.yaml").bufferedReader().use { it.readText() }
                val runtime = ConfigGenerator.generateRuntimeConfig(source, settings, overridePatch = profile?.overridePatch.orEmpty())
                primaryProxyGroupName(Yaml().load<Map<String, Any>>(runtime))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        // A controller can outlive the selected profile; fall back to its actual outer graph.
        val controllerRoot = runtimeRoot?.takeIf { it in proxies }
        return if (controllerRoot != null) proxies[controllerRoot] else inferRootProxyGroup(proxies)
    }

    private fun refreshLiveActiveProxy() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val api = apiClientProvider.current()
            val response = api.getProxies().getOrNull() ?: return@launch
            val persistedSettings = settingsRepository.settingsFlow.first()
            val primaryGroup = primaryProxyGroup(response.proxies, persistedSettings) ?: return@launch
            applyActiveProxyState(response.proxies, primaryGroup, persistedSettings)
        }
    }

    private fun applyActiveProxyState(
        proxies: Map<String, ProxyGroupOrNode>,
        primaryGroup: ProxyGroupOrNode,
        persistedSettings: AppSettings
    ) {
        val displayRoot = if (persistedSettings.proxyMode == ProxyMode.GLOBAL && "GLOBAL" in proxies) {
            "GLOBAL"
        } else {
            primaryGroup.name
        }
        val targetNode = resolveSelectedProxyName(proxies, displayRoot, persistedSettings.selectedNodeName)
        val delay = proxies[targetNode]?.history?.lastOrNull()?.delay?.toLong()
            ?: primaryGroup.history.lastOrNull()?.delay?.toLong()
            ?: 0L
        _uiState.update {
            it.copy(
                primaryGroup = primaryGroup.name,
                selectedNode = targetNode,
                selectedNodeDelay = delay
            )
        }
    }

    private fun syncActiveProxy() {
        viewModelScope.launch {
            delay(1000) // wait for external controller to initialize
            apiClientProvider.current().getProxies().onSuccess { response ->
                val persistedSettings = settingsRepository.settingsFlow.first()
                val primaryGroup = primaryProxyGroup(response.proxies, persistedSettings)
                if (primaryGroup != null) {
                    val groupName = primaryGroup.name
                    val currentSelected = persistedSettings.selectedNodeName
                    val preferredRootChoice = primaryGroup.restorableSelection(currentSelected)
                    var selectedProxies = response.proxies
                    if (preferredRootChoice != null && primaryGroup.now != preferredRootChoice) {
                        apiClientProvider.current().selectProxyNode(groupName, preferredRootChoice).onSuccess {
                            selectedProxies = selectedProxies + (groupName to primaryGroup.copy(now = preferredRootChoice))
                        }
                    }

                    // Started in global mode: rules are bypassed, so the GLOBAL selector
                    // must be pointed at the same node or traffic black-holes on its
                    // default (first-proxy) choice.
                    if (persistedSettings.proxyMode == ProxyMode.GLOBAL) {
                        syncGlobalSelection(apiClientProvider.current())?.let { globalTarget ->
                            selectedProxies["GLOBAL"]?.let { globalGroup ->
                                selectedProxies = selectedProxies + ("GLOBAL" to globalGroup.copy(now = globalTarget))
                            }
                        }
                    }

                    applyActiveProxyState(selectedProxies, primaryGroup, persistedSettings)
                }
            }
        }
    }
}

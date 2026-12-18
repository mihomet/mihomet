package org.mihomet.app.ui.screens.proxies

import android.content.Context
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.mihomet.app.R
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.resolveSelectedProxyName
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.primaryProxyGroupName
import org.mihomet.app.core.config.ProfileGroupGraph
import org.mihomet.app.core.network.ConnectionTestResult
import org.mihomet.app.core.network.NodePingTester
import org.mihomet.app.core.network.PingProtocol
import org.mihomet.app.core.network.ProxyNodeInfo
import org.mihomet.app.data.api.MihomoApiClient
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.io.IOException

enum class ServerSortOrder(@StringRes val titleRes: Int) {
    DEFAULT(R.string.sort_default),
    BY_PING(R.string.sort_by_ping),
    BY_NAME(R.string.sort_by_name)
}

data class ServerNodeItem(
    val name: String,
    val type: String,
    val server: String = "",
    val port: Int = 0,
    val delayMs: Long = 0, // 0 = not tested, -1 = timeout, >0 = latency ms
    val isAutoSelect: Boolean = false,
    val network: String = ""
)

data class ProxyGroupUiModel(
    val name: String,
    val type: String,
    val selectedNode: String = "",
    val nodeNames: List<String> = emptyList()
)

// Each occurrence has its own identity, even when two attempts fail with the same message.
class ProxiesStatus(@StringRes val resId: Int, val args: List<String> = emptyList())

data class ProxiesUiState(
    val isLoading: Boolean = false,
    val isTestingAll: Boolean = false,
    val testingNodeNames: Set<String> = emptySet(),
    val isTestingCurrentConnection: Boolean = false,
    val currentConnectionResult: ConnectionTestResult? = null,
    val pingProtocol: PingProtocol = PingProtocol.HTTP_GET,
    val sortOrder: ServerSortOrder = ServerSortOrder.DEFAULT,
    val groups: List<ProxyGroupUiModel> = emptyList(),
    val selectedGroupName: String = "",
    val selectedNodeName: String = "",
    val allServers: List<ServerNodeItem> = emptyList(),
    val rawConfigYaml: String = "",
    val searchQuery: String = "",
    val error: String? = null,
    val statusMessage: ProxiesStatus? = null,
    val switchWarning: ProxiesStatus? = null
)

class ProxiesViewModel(
    private val apiClientProvider: MihomoApiClientProvider,
    private val coreManager: CoreManager,
    private val settingsRepository: SettingsRepository,
    private val profileDao: ProfileDao,
    private val context: Context
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProxiesUiState())
    val uiState: StateFlow<ProxiesUiState> = _uiState.asStateFlow()

    private var loadServersJob: Job? = null
    private val selectionMutex = Mutex()
    private var latestSelection = 0L
    private var parsedNodes: List<ProxyNodeInfo> = emptyList()
    @Volatile private var runtimeConfigForProbe = ""
    private var currentTestUrl = "https://www.gstatic.com/generate_204"
    private var currentTestTimeoutMs = 5000

    init {
        // Collect selected node preference and test URL
        viewModelScope.launch {
            var previous: AppSettings? = null
            settingsRepository.settingsFlow.collect { settings ->
                val prior = previous
                if (settings.selectedNodeName != prior?.selectedNodeName && !ServiceState.isRunning.value) {
                    _uiState.update { state ->
                        if (settings.selectedNodeName.isNotBlank() &&
                            proxyGroupContains(state.groups, state.selectedGroupName, settings.selectedNodeName)) {
                            state.copy(selectedNodeName = settings.selectedNodeName)
                        } else state
                    }
                }
                currentTestUrl = settings.testUrl
                currentTestTimeoutMs = settings.testTimeoutMs
                previous = settings
                if (prior != null && (prior.autoBalancerEnabled != settings.autoBalancerEnabled ||
                    prior.autoBalancerExcludes != settings.autoBalancerExcludes ||
                    prior.autoBalancerPreferDefault != settings.autoBalancerPreferDefault ||
                    prior.testUrl != settings.testUrl)) {
                    loadServers()
                } else if (prior != null && prior.proxyMode != settings.proxyMode && ServiceState.isRunning.value) {
                    syncLiveControllerStatus()
                }
            }
        }

        // Observe profile changes
        viewModelScope.launch {
            profileDao.getSelectedProfileFlow().collect {
                loadServers()
            }
        }

        // Observe core running state and screen visibility to sync live status.
        viewModelScope.launch {
            var wasRunning = false
            combine(ServiceState.isRunning, _uiState.subscriptionCount) { running, observers ->
                running to (observers > 0)
            }.distinctUntilChanged().collect { (running, visible) ->
                val started = running && !wasRunning
                wasRunning = running
                if (running && (started || visible)) {
                    syncLiveControllerStatus()
                }
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setPingProtocol(protocol: PingProtocol) {
        _uiState.update { it.copy(pingProtocol = protocol) }
    }

    fun setSortOrder(order: ServerSortOrder) {
        _uiState.update { it.copy(sortOrder = order) }
    }

    fun loadServers() {
        loadServersJob?.cancel()
        loadServersJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                val profile = profileDao.getSelectedProfile()
                val rawYaml = if (profile != null && File(profile.filePath).exists()) {
                    File(profile.filePath).readText()
                } else {
                    context.assets.open("default_config.yaml").bufferedReader().use { it.readText() }
                }

                val settings = settingsRepository.settingsFlow.first()
                val runtimeYaml = ConfigGenerator.generateRuntimeConfig(rawYaml, settings, overridePatch = profile?.overridePatch.orEmpty())
                val nodes = NodePingTester.parseNodesFromYaml(runtimeYaml)

                // Show the same groups, pool and defaults that the running core receives.
                val parsed = Yaml().load<Map<String, Any>>(runtimeYaml)
                val graph = ProfileGroupGraph.members(parsed.orEmpty())

                val groupsList = mutableListOf<ProxyGroupUiModel>()
                val autoGroupSet = mutableSetOf<String>()

                graph.forEach { (gName, group) ->
                    val (gType, proxies) = group
                    val isAuto = gType == "url-test" || gType == "fallback" || gType == "load-balance"
                    if (isAuto) {
                        autoGroupSet.add(gName)
                    }
                    groupsList.add(
                        ProxyGroupUiModel(
                            name = gName,
                            type = gType,
                            selectedNode = proxies.firstOrNull() ?: "",
                            nodeNames = proxies
                        )
                    )
                }

                // Fallback: If no groups in YAML, create default group with all parsed nodes
                if (groupsList.isEmpty()) {
                    val allNames = nodes.map { it.name }
                    groupsList.add(
                        ProxyGroupUiModel(
                            name = "PROXY",
                            type = "select",
                            selectedNode = allNames.firstOrNull() ?: "",
                            nodeNames = allNames
                        )
                    )
                }

                val rootName = primaryProxyGroupName(parsed.orEmpty())
                val defaultGroup = groupsList.firstOrNull { it.name == rootName } ?: groupsList.first()

                // 3. Create items list containing only legitimate nodes and auto-select groups
                val serverItems = mutableListOf<ServerNodeItem>()

                // Auto-groups defined by subscription or synthesized
                autoGroupSet.forEach { autoName ->
                    serverItems.add(
                        ServerNodeItem(
                            name = autoName,
                            type = groupsList.first { it.name == autoName }.type.uppercase(),
                            isAutoSelect = true
                        )
                    )
                }

                // Leaf nodes owned by a subscription balancer are represented by
                // the balancer card. Keeping them in the flat list makes them
                // look like separate selectable servers in the UI.
                val hiddenAutomaticLeafNames = ProfileGroupGraph.hiddenLeaves(graph, defaultGroup.name)

                // Regular proxy nodes
                nodes.filterNot { it.name in hiddenAutomaticLeafNames }.forEach { node ->
                    serverItems.add(
                        ServerNodeItem(
                            name = node.name,
                            type = node.type.uppercase(),
                            server = node.server,
                            port = node.port,
                            network = node.network
                        )
                    )
                }

                currentCoroutineContext().ensureActive()
                parsedNodes = nodes
                runtimeConfigForProbe = runtimeYaml
                _uiState.update { state ->
                    val selGroup = defaultGroup.name
                    val selNode = settings.selectedNodeName.takeIf { it.isNotBlank() &&
                        proxyGroupContains(groupsList, selGroup, it) } ?: defaultGroup.selectedNode
                    state.copy(
                        isLoading = false,
                        groups = groupsList,
                        selectedGroupName = selGroup,
                        selectedNodeName = selNode,
                        allServers = serverItems,
                        rawConfigYaml = rawYaml
                    )
                }

                // 4. Sync with live core if running
                if (ServiceState.isRunning.value) {
                    syncLiveControllerStatus()
                }

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(isLoading = false, error = e.message) }
            }
        }
    }

    // A GET started before a tap must not overwrite an already completed selection.
    private suspend fun syncLiveControllerStatus() = selectionMutex.withLock {
        val session = ServiceState.readySession() ?: return@withLock
        val api = apiClientProvider.current()
        val mode = settingsRepository.settingsFlow.first().proxyMode
        val allProxies = api.getProxies().getOrNull()?.proxies ?: return@withLock
        currentCoroutineContext().ensureActive()
        if (ServiceState.readySession() != session || apiClientProvider.current() !== api) return@withLock

        _uiState.update { state ->
            val updatedGroups = state.groups.map { group ->
                val apiData = allProxies[group.name]
                if (apiData != null && apiData.now != null) {
                    group.copy(selectedNode = apiData.now)
                } else group
            }

            val currentNow = resolveSelectedProxyName(
                allProxies,
                if (mode == ProxyMode.GLOBAL) "GLOBAL" else state.selectedGroupName,
                state.selectedNodeName
            )

            val updatedServers = state.allServers.map { item ->
                val apiData = allProxies[item.name]
                val apiDelay = apiData?.history?.lastOrNull()?.delay?.toLong() ?: item.delayMs
                item.copy(delayMs = if (apiDelay > 0) apiDelay else item.delayMs)
            }

            state.copy(
                groups = updatedGroups,
                selectedNodeName = currentNow,
                allServers = updatedServers
            )
        }
    }

    @MainThread
    fun selectServer(groupName: String, node: ServerNodeItem) {
        val request = ++latestSelection
        val profileLoad = loadServersJob
        val session = ServiceState.readySession()
        val offline = session == null && ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED
        val api = if (session != null) apiClientProvider.current() else null
        val snapshot = _uiState.value
        val targetGroup = groupName.ifBlank {
            snapshot.selectedGroupName.ifBlank {
                snapshot.groups.firstOrNull { it.type.equals("select", ignoreCase = true) }?.name.orEmpty()
            }
        }

        suspend fun isCurrent(): Boolean {
            currentCoroutineContext().ensureActive()
            if (request != latestSelection || profileLoad !== loadServersJob || snapshot.isLoading) return false
            if (offline) return ServiceState.connectionPhase.value == ConnectionPhase.DISCONNECTED
            return session != null && ServiceState.readySession() == session && apiClientProvider.current() === api
        }

        suspend fun warn(@StringRes message: Int = R.string.proxies_status_switch_failed) {
            currentCoroutineContext().ensureActive()
            if (request == latestSelection) {
                _uiState.update { it.copy(switchWarning = ProxiesStatus(message)) }
            }
        }

        viewModelScope.launch {
            // Wait for an in-flight request to settle. Cancelling it cannot undo a PUT already at the core.
            selectionMutex.withLock {
                if (!isCurrent()) return@withLock warn()
                val mode = settingsRepository.settingsFlow.first().proxyMode
                val path = serverSelectionPath(snapshot.groups, targetGroup, node.name)
                    ?: if (mode == ProxyMode.GLOBAL) emptyList() else return@withLock warn()
                if (api != null) {
                    val resets = if (node.isAutoSelect) automaticGroupsToReset(snapshot.groups, node.name) else emptyList()
                    val updates = path.asReversed().toMutableList()
                    if (mode == ProxyMode.GLOBAL && path.none { it.first == "GLOBAL" }) updates.add("GLOBAL" to node.name)
                    for (group in resets) {
                        if (!isCurrent() || api.resetProxySelection(group).isFailure) return@withLock warn()
                    }
                    for ((group, target) in updates) {
                        if (!isCurrent() || api.selectProxyNode(group, target).isFailure) return@withLock warn()
                    }
                }
                // PUT changes the route for new flows. A failed DELETE only leaves old flows uncertain.
                if (!isCurrent()) return@withLock warn()
                val closeFailed = api?.closeAllConnections()?.isFailure == true
                if (!isCurrent()) return@withLock warn()
                val saved = try {
                    settingsRepository.updateSelectedNodeName(node.name)
                    true
                } catch (_: IOException) {
                    false
                }
                if (!isCurrent()) return@withLock warn()
                if (!saved && offline) return@withLock warn(R.string.proxies_status_save_failed)
                val warning = when {
                    closeFailed -> ProxiesStatus(R.string.proxies_status_close_failed)
                    !saved -> ProxiesStatus(R.string.proxies_status_save_failed)
                    else -> null
                }
                val selections = path.toMap()
                _uiState.update { state ->
                    state.copy(
                        selectedGroupName = path.firstOrNull()?.first ?: targetGroup,
                        selectedNodeName = node.name,
                        groups = state.groups.map { group ->
                            selections[group.name]?.let { group.copy(selectedNode = it) } ?: group
                        },
                        switchWarning = warning
                    )
                }
            }
        }
    }

    internal fun configForDelayProbe(): String = runtimeConfigForProbe

    fun testCurrentConnection() {
        if (_uiState.value.isTestingCurrentConnection) return
        viewModelScope.launch {
            _uiState.update { it.copy(isTestingCurrentConnection = true) }
            val result = NodePingTester.testCurrentConnection(timeoutMs = 3500)
            _uiState.update {
                it.copy(
                    isTestingCurrentConnection = false,
                    currentConnectionResult = result
                )
            }
        }
    }

    fun testSingleServer(node: ServerNodeItem) {
        if (_uiState.value.testingNodeNames.contains(node.name)) return
        val protocol = _uiState.value.pingProtocol

        viewModelScope.launch {
            _uiState.update { it.copy(testingNodeNames = it.testingNodeNames + node.name) }
            val isCoreOnline = apiClientProvider.current().hasLoadedProxyMap() || ServiceState.isRunning.value
            val rawTestUrl = if (protocol == PingProtocol.HTTP_HEAD) {
                "https://cp.cloudflare.com/generate_204"
            } else {
                currentTestUrl.ifBlank { "https://www.gstatic.com/generate_204" }
            }
            val testUrl = rawTestUrl
            val timeout = currentTestTimeoutMs

            val delay = when (protocol) {
                PingProtocol.TCP -> {
                    NodePingTester.testTcpPing(node.server, node.port, 2500)
                }
                PingProtocol.ICMP -> {
                    NodePingTester.testIcmpPing(node.server, 2500)
                }
                PingProtocol.HTTP_GET, PingProtocol.HTTP_HEAD -> {
                    if (isCoreOnline) {
                        val res = apiClientProvider.current().testNodeDelay(node.name, testUrl, timeout).getOrDefault(-1)
                        if (res > 0) res.toLong() else -1L
                    } else {
                        val probeRes = coreManager.runTemporaryCoreProbe(configForDelayProbe()) { probeClient ->
                            val r = probeClient.testNodeDelay(node.name, testUrl, timeout).getOrDefault(-1)
                            if (r > 0) r.toLong() else -1L
                        }.getOrNull()
                        probeRes ?: NodePingTester.testTlsPing(node.server, node.port, 2500)
                    }
                }
            }

            _uiState.update { state ->
                val updated = state.allServers.map { item ->
                    if (item.name == node.name) item.copy(delayMs = delay) else item
                }
                state.copy(
                    testingNodeNames = state.testingNodeNames - node.name,
                    allServers = updated
                )
            }
        }
    }

    fun clearStatusMessage(shown: ProxiesStatus) {
        _uiState.update { state ->
            when (shown) {
                state.switchWarning -> state.copy(switchWarning = null)
                state.statusMessage -> state.copy(statusMessage = null)
                else -> state
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    fun testAllServers() {
        if (_uiState.value.isTestingAll) return
        val currentProtocol = _uiState.value.pingProtocol

        viewModelScope.launch {
            _uiState.update { it.copy(isTestingAll = true, statusMessage = null) }

            val isCoreOnline = apiClientProvider.current().hasLoadedProxyMap() || ServiceState.isRunning.value

            if (currentProtocol == PingProtocol.HTTP_GET || currentProtocol == PingProtocol.HTTP_HEAD) {
                if (isCoreOnline) {
                    runHttpApiTestAll(currentProtocol, apiClientProvider.current())
                } else {
                    // Core is not running: launch lightweight background core probe
                    val probeResult = coreManager.runTemporaryCoreProbe(configForDelayProbe()) { probeClient ->
                        runHttpApiTestAll(currentProtocol, probeClient)
                    }
                    if (probeResult.isFailure) {
                        runDirectNetworkTestAll(
                            protocol = currentProtocol
                        )
                    }
                }
            } else {
                runDirectNetworkTestAll(currentProtocol)
            }
        }
    }

    private suspend fun runHttpApiTestAll(
        protocol: PingProtocol,
        client: MihomoApiClient = apiClientProvider.current()
    ) = withContext(Dispatchers.IO) {
        val rawTestUrl = if (protocol == PingProtocol.HTTP_HEAD) {
            "https://cp.cloudflare.com/generate_204"
        } else {
            currentTestUrl.ifBlank { "https://www.gstatic.com/generate_204" }
        }
        val testUrl = rawTestUrl
        val timeout = currentTestTimeoutMs

        val groupResults = java.util.concurrent.ConcurrentHashMap<String, Long>()

        fun updateNodeDelays(updates: Map<String, Long>) {
            _uiState.update { state ->
                val updated = state.allServers.map { item ->
                    val d = updates[item.name]
                    if (d != null) item.copy(delayMs = d) else item
                }
                state.copy(allServers = updated)
            }
        }

        // 1. Group delay test via Mihomo core (GLOBAL and current selected group)
        client.testGroupDelay("GLOBAL", testUrl, timeout).onSuccess { map ->
            val positive = map.filterValues { it > 0 }.mapValues { it.value.toLong() }
            groupResults.putAll(positive)
            updateNodeDelays(positive)
        }

        val activeGroup = _uiState.value.selectedGroupName
        if (activeGroup.isNotBlank() && !activeGroup.equals("GLOBAL", ignoreCase = true)) {
            client.testGroupDelay(activeGroup, testUrl, timeout).onSuccess { map ->
                val positive = map.filterValues { it > 0 }.mapValues { it.value.toLong() }
                groupResults.putAll(positive)
                updateNodeDelays(positive)
            }
        }

        // 2. Individual delay test for remaining proxies not returned in group delay
        val unmeasured = _uiState.value.allServers.filter { !it.isAutoSelect && !groupResults.containsKey(it.name) }
        if (unmeasured.isNotEmpty()) {
            val semaphore = Semaphore(6)
            val deferred = unmeasured.map { node ->
                async {
                    semaphore.withPermit {
                        val apiDelay = client.testNodeDelay(node.name, testUrl, timeout).getOrDefault(-1)
                        val delay = if (apiDelay > 0) apiDelay.toLong() else -1L
                        groupResults[node.name] = delay
                        updateNodeDelays(mapOf(node.name to delay))
                        node.name to delay
                    }
                }
            }
            deferred.awaitAll()
        }

        val bestDelay = groupResults.values.filter { it > 0 }.minOrNull() ?: -1L

        _uiState.update { state ->
            val updated = state.allServers.map { item ->
                val delay = if (item.isAutoSelect) {
                    bestDelay
                } else {
                    groupResults[item.name] ?: item.delayMs
                }
                item.copy(delayMs = delay)
            }
            val protocolName = if (protocol == PingProtocol.HTTP_HEAD) "HTTP HEAD" else "HTTP GET"
            state.copy(
                isTestingAll = false,
                allServers = updated,
                statusMessage = ProxiesStatus(
                    if (bestDelay > 0) R.string.proxies_status_test_done else R.string.proxies_status_unavailable,
                    if (bestDelay > 0) listOf(protocolName, bestDelay.toString()) else listOf(protocolName)
                )
            )
        }
    }

    private suspend fun runDirectNetworkTestAll(
        protocol: PingProtocol
    ) = withContext(Dispatchers.IO) {
        val results = NodePingTester.testAllNodes(
            nodes = parsedNodes,
            protocol = protocol,
            timeoutMs = 2500,
            onProgress = { name, delay ->
                _uiState.update { state ->
                    val updated = state.allServers.map { item ->
                        if (item.name == name) item.copy(delayMs = delay) else item
                    }
                    state.copy(allServers = updated)
                }
            }
        )
        val bestDelay = results.values.filter { it > 0 }.minOrNull() ?: -1L

        _uiState.update { state ->
            val updated = state.allServers.map { item ->
                if (item.isAutoSelect) {
                    item.copy(delayMs = bestDelay)
                } else {
                    val latency = results[item.name] ?: item.delayMs
                    item.copy(delayMs = if (latency != 0L) latency else item.delayMs)
                }
            }
            state.copy(
                isTestingAll = false,
                allServers = updated,
                statusMessage = ProxiesStatus(
                    if (bestDelay > 0) R.string.proxies_status_ping_done_min else R.string.proxies_status_ping_done,
                    if (bestDelay > 0) listOf(protocol.shortName, bestDelay.toString()) else listOf(protocol.shortName)
                )
            )
        }
    }

    fun getConfigAsFormattedJson(): String {
        return try {
            val yaml = Yaml()
            val loaded = yaml.load<Any>(_uiState.value.rawConfigYaml)
            if (loaded is Map<*, *>) {
                JSONObject(loaded as Map<Any, Any>).toString(2)
            } else {
                _uiState.value.rawConfigYaml
            }
        } catch (e: Exception) {
            _uiState.value.rawConfigYaml
        }
    }
}

/** Resolve existing group references without changing the subscription's group graph. */
internal fun serverSelectionPath(
    groups: List<ProxyGroupUiModel>, preferredGroup: String, nodeName: String
): List<Pair<String, String>>? {
    val byName = groups.associateBy { it.name }
    fun visit(name: String, visited: Set<String>): List<Pair<String, String>>? {
        val group = byName[name] ?: return null
        if (name == nodeName) return emptyList()
        if (name in visited || group.type !in setOf("select", "selector")) return null
        if (nodeName in group.nodeNames) return listOf(name to nodeName)
        return group.nodeNames.firstNotNullOfOrNull { child ->
            visit(child, visited + name)?.let { listOf(name to child) + it }
        }
    }
    return visit(preferredGroup, emptySet())
}

/** Clear only automatic overrides below the selected existing pool, children first. */
internal fun automaticGroupsToReset(groups: List<ProxyGroupUiModel>, selectedPool: String): List<String> {
    val byName = groups.associateBy { it.name }
    val visited = mutableSetOf<String>()
    val result = mutableListOf<String>()
    fun visit(name: String) {
        val group = byName[name] ?: return
        if (!visited.add(name)) return
        group.nodeNames.forEach(::visit)
        if (group.type in setOf("url-test", "fallback")) result.add(name)
    }
    visit(selectedPool)
    return result
}

internal fun proxyGroupContains(
    groups: List<ProxyGroupUiModel>, rootName: String, target: String
): Boolean {
    val byName = groups.associateBy { it.name }
    fun visit(name: String, visited: Set<String>): Boolean {
        if (name == target) return true
        if (name in visited) return false
        val nextVisited = visited + name
        val group = byName[name] ?: return false
        return group.nodeNames.any { child ->
            child == target || (child in byName && visit(child, nextVisited))
        }
    }
    return visit(rootName, emptySet())
}

/** Leaves nested below url-test/fallback/load-balance groups. */
internal fun automaticGroupLeafNames(
    groups: List<ProxyGroupUiModel>, rootName: String
): Set<String> {
    val byName = groups.associateBy { it.name }
    fun leaves(name: String, visited: Set<String>): Set<String> {
        val group = byName[name] ?: return setOf(name)
        if (name in visited) return emptySet()
        return group.nodeNames.flatMapTo(mutableSetOf()) { child -> leaves(child, visited + name) }
    }
    return leaves(rootName, emptySet())
}


/** Hide automatic-pool leaves only when no selectable path exposes the node on its own. */
internal fun hiddenAutomaticGroupLeaves(groups: List<ProxyGroupUiModel>, rootName: String): Set<String> =
    ProfileGroupGraph.hiddenLeaves(groups.associate { it.name to (it.type to it.nodeNames) }, rootName)

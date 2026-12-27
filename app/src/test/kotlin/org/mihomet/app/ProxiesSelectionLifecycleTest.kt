package org.mihomet.app

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.db.ProfileEntity
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.ui.screens.dashboard.DashboardViewModel
import org.mihomet.app.ui.screens.proxies.ProxiesUiState
import org.mihomet.app.ui.screens.proxies.ProxiesViewModel
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Production ViewModel, DataStore and loopback controller; no installed app or proxy process. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProxiesSelectionLifecycleTest {
    @Test fun `offline graph and selection honor the same profile override as service start`() = runTest {
        val patch = """
            proxies:
            - {name: Gamma, type: ss, server: gamma.example.invalid, port: 443, cipher: aes-128-gcm, password: fixture}
            - {name: Alpha, type: ss, server: alpha.example.invalid, port: 443, cipher: aes-128-gcm, password: fixture}
            proxy-groups:
            - {name: Patched, type: select, proxies: [Gamma, Alpha]}
            rules: ['MATCH,Patched']
        """.trimIndent()
        withClient(patch = patch) {
            awaitState { !it.isLoading && it.groups.isNotEmpty() }
            assertEquals("Patched", vm.uiState.value.selectedGroupName)
            assertTrue(vm.uiState.value.allServers.any { it.name == "Gamma" })
            assertFalse(vm.uiState.value.allServers.any { it.name == "Beta" })
            select("Alpha")
            awaitState { it.selectedNodeName == "Alpha" && it.groups.first { g -> g.name == "Patched" }.selectedNode == "Alpha" }
            assertEquals("Alpha", settings.settingsFlow.first().selectedNodeName)
            assertNull(vm.uiState.value.switchWarning)
            assertTrue(requests.isEmpty())
            connect()
            select("Gamma")
            awaitRequest("PUT", "/proxies/Patched", "Gamma")
            awaitState { it.selectedNodeName == "Gamma" }
            assertEquals(listOf("PUT /proxies/Patched Gamma", "DELETE /connections"), writes())
        }
    }

    @Test fun `auto settings rebuild the offline pool default and exclusions without a profile event`() = runTest {
        withClient(prepare = { updateAutoBalancerEnabled(false) }) {
            awaitState { it.groups.isNotEmpty() && !it.isLoading }
            assertFalse(vm.uiState.value.allServers.any { it.isAutoSelect })
            settings.updateAutoBalancerEnabled(true)
            awaitState { it.allServers.any { item -> item.isAutoSelect } }
            val auto = vm.uiState.value.allServers.single { it.isAutoSelect }.name
            settings.updateAutoBalancerExcludes("Gamma")
            awaitState { state -> state.groups.single { it.name == auto }.nodeNames == listOf("Alpha", "Beta") }
            assertTrue(vm.uiState.value.allServers.any { it.name == "Gamma" })
            settings.updateAutoBalancerPreferDefault(true)
            awaitState { state -> state.groups.single { it.name == "Main" }.nodeNames.first() == auto }
            assertEquals(auto, vm.uiState.value.selectedNodeName)
            settings.updateAutoBalancerEnabled(false)
            awaitState { !it.isLoading && it.allServers.none { item -> item.isAutoSelect } }
            assertEquals("Alpha", vm.uiState.value.selectedNodeName)
        }
    }

    @Test fun `helper selector before MATCH root cannot capture AUTO or manual selections`() = runTest {
        val source = profile.replace("proxy-groups:\n", "proxy-groups:\n- {name: AdFilter, type: select, proxies: [REJECT, DIRECT]}\n")
        withClient(source = source) {
            awaitState { !it.isLoading && it.groups.isNotEmpty() }
            val state = vm.uiState.value
            assertEquals("Main", state.selectedGroupName)
            assertEquals(listOf("REJECT", "DIRECT"), state.groups.single { it.name == "AdFilter" }.nodeNames)
            val auto = state.allServers.single { it.isAutoSelect }.name
            assertTrue(state.groups.single { it.name == "Main" }.nodeNames.contains(auto))
            connect()
            select("Beta")
            awaitRequest("PUT", "/proxies/Main", "Beta")
            assertFalse(requests.any { it.path == "/proxies/AdFilter" && it.method == "PUT" })
        }
    }

    @Test fun `GLOBAL leaf selection keeps the rule root usable when switching back`() = runTest {
        val source = profile.replace("proxies: [Alpha, Beta, Gamma]", "proxies: [Alpha]")
        withClient(source = source, prepare = { updateAutoBalancerEnabled(false); updateProxyMode(ProxyMode.GLOBAL) }) {
            awaitState { !it.isLoading && it.groups.isNotEmpty() }
            connect()
            select("Beta")
            awaitRequest("PUT", "/proxies/GLOBAL", "Beta")
            awaitState { it.selectedNodeName == "Beta" }
            assertEquals(listOf("PUT /proxies/GLOBAL Beta", "DELETE /connections"), writes())
            assertEquals("Main", vm.uiState.value.selectedGroupName)
            settings.updateProxyMode(ProxyMode.RULE)
            select("Alpha")
            awaitRequest("PUT", "/proxies/Main", "Alpha")
            assertEquals("Main", vm.uiState.value.selectedGroupName)
        }
    }

    @Test fun `profile change cannot retain a same named nonselect root or unreachable preference`() = runTest {
        withClient(prepare = { updateAutoBalancerEnabled(false); updateSelectedNodeName("Beta") }) {
            awaitState { !it.isLoading && it.groups.isNotEmpty() }
            assertEquals("Main", vm.uiState.value.selectedGroupName)
            val next = profile.replace("proxy-groups:\n- {name: Main, type: select, proxies: [Alpha, Beta, Gamma]}", """
                proxy-groups:
                - {name: Main, type: url-test, proxies: [Alpha, Beta], url: https://probe.example.invalid/, interval: 300}
                - {name: Next, type: select, proxies: [Gamma, Alpha]}
            """.trimIndent()).replace("MATCH,Main", "MATCH,Next")
            switchProfile(next)
            awaitState { !it.isLoading && it.groups.any { group -> group.name == "Next" } }
            assertEquals("Next", vm.uiState.value.selectedGroupName)
            assertEquals("Gamma", vm.uiState.value.selectedNodeName)
            connect()
            select("Gamma")
            awaitRequest("PUT", "/proxies/Next", "Gamma")
        }
    }

    @Test fun `successful PUT and failed connection cleanup keep the new choice with a safe warning`() = runTest {
        val release = CountDownLatch(1)
        withClient(prepare = { updateSelectedNodeName("Alpha") }, writeCode = { request ->
            if (request.path == "/connections") {
                check(release.await(10, TimeUnit.SECONDS))
                503
            } else 204
        }) {
            connect()
            try {
                select("Beta")
                awaitCondition { writes().lastOrNull() == "DELETE /connections" }
                assertEquals("Alpha", vm.uiState.value.selectedNodeName)
            } finally {
                release.countDown()
            }
            awaitState { it.switchWarning != null }
            val state = vm.uiState.value
            assertEquals(listOf("PUT /proxies/Main Beta", "DELETE /connections"), writes())
            assertEquals("Beta", state.selectedNodeName)
            assertEquals("Beta", state.groups.single { it.name == "Main" }.selectedNode)
            assertEquals("Beta", settings.settingsFlow.first().selectedNodeName)
            val warning = requireNotNull(state.switchWarning)
            assertEquals(R.string.proxies_status_close_failed, warning.resId)
            assertTrue(warning.args.isEmpty())
            assertNull(state.error)
            vm.clearStatusMessage(warning)
            assertNull(vm.uiState.value.switchWarning)
        }
    }

    @Test fun `nested and GLOBAL failures stop at the failed PUT and do not commit a partial path`() = runTest {
        val nested = profile.replace("proxies: [Alpha, Beta, Gamma]}", """proxies: [Alpha, Branch]}
- {name: Branch, type: select, proxies: [Gamma, Beta]}""")
        val failure = AtomicReference<String?>()
        withClient(source = nested, prepare = {
            updateAutoBalancerEnabled(false)
            updateProxyMode(ProxyMode.GLOBAL)
            updateSelectedNodeName("Alpha")
        }, writeCode = { if (it.path == failure.get()) 503 else 204 }) {
            connect()
            val steps = listOf("PUT /proxies/Branch Beta", "PUT /proxies/Main Branch", "PUT /proxies/GLOBAL Beta")
            for ((index, group) in listOf("Branch", "Main", "GLOBAL").withIndex()) {
                requests.clear()
                failure.set("/proxies/$group")
                val previous = vm.uiState.value.switchWarning
                select("Beta")
                awaitState { it.switchWarning != null && it.switchWarning !== previous }
                if (previous != null) vm.clearStatusMessage(previous)
                val state = vm.uiState.value
                assertEquals(steps.take(index + 1), writes())
                assertEquals("Alpha", state.selectedNodeName)
                assertEquals("Alpha", state.groups.single { it.name == "Main" }.selectedNode)
                assertEquals("Gamma", state.groups.single { it.name == "Branch" }.selectedNode)
                assertEquals("Alpha", settings.settingsFlow.first().selectedNodeName)
                val warning = requireNotNull(state.switchWarning)
                assertEquals(R.string.proxies_status_switch_failed, warning.resId)
                assertTrue(warning.args.isEmpty())
            }
            requests.clear()
            failure.set(null)
            select("Beta")
            awaitState { it.selectedNodeName == "Beta" }
            assertEquals(steps + "DELETE /connections", writes())
            assertNull(vm.uiState.value.switchWarning)
            assertEquals("Beta", settings.settingsFlow.first().selectedNodeName)
            assertEquals("Main", vm.uiState.value.selectedGroupName)
            assertEquals("Branch", vm.uiState.value.groups.single { it.name == "Main" }.selectedNode)
        }
    }

    @Test fun `automatic reset must succeed from child to parent before selecting the pool`() = runTest {
        val pools = profile.replace("proxies: [Alpha, Beta, Gamma]}", """proxies: [Alpha, Parent]}
- {name: Parent, type: fallback, proxies: [Child, Gamma], url: https://probe.invalid/, interval: 300}
- {name: Child, type: url-test, proxies: [Beta], url: https://probe.invalid/, interval: 300}""")
        val failure = AtomicReference<String?>("/proxies/Parent")
        withClient(source = pools, prepare = { updateSelectedNodeName("Alpha") },
            writeCode = { if (it.path == failure.get()) 403 else 204 }) {
            connect()
            val resets = listOf("DELETE /proxies/Child", "DELETE /proxies/Parent")
            select("Parent")
            awaitState { it.switchWarning?.resId == R.string.proxies_status_switch_failed }
            assertEquals(resets, writes())
            assertEquals("Alpha", vm.uiState.value.selectedNodeName)
            assertEquals("Alpha", settings.settingsFlow.first().selectedNodeName)
            requests.clear()
            failure.set(null)
            select("Parent")
            awaitState { it.selectedNodeName == "Parent" }
            assertEquals(resets + listOf("PUT /proxies/Main Parent", "DELETE /connections"), writes())
            assertEquals("Parent", settings.settingsFlow.first().selectedNodeName)
            assertNull(vm.uiState.value.switchWarning)
        }
    }

    @Test fun `client replacement during PUT cannot close connections on either controller`() = runTest {
        val release = CountDownLatch(1)
        val other = MockWebServer().apply { enqueue(MockResponse().setResponseCode(204)); start() }
        try {
            withClient(prepare = { updateSelectedNodeName("Alpha") }, writeCode = {
                check(release.await(10, TimeUnit.SECONDS))
                204
            }) {
                connect()
                try {
                    select("Beta")
                    awaitRequest("PUT", "/proxies/Main", "Beta")
                    provider.bindRuntime(other.port, "fixture-replacement")
                } finally {
                    release.countDown()
                }
                awaitState { it.switchWarning != null }
                assertEquals(listOf("PUT /proxies/Main Beta"), writes())
                assertEquals(0, other.requestCount)
                assertEquals("Alpha", vm.uiState.value.selectedNodeName)
                assertEquals("Alpha", settings.settingsFlow.first().selectedNodeName)
            }
        } finally {
            other.shutdown()
        }
    }

    @Test fun `same client with a replacement session cannot commit a late cleanup result`() = runTest {
        val release = CountDownLatch(1)
        withClient(prepare = { updateSelectedNodeName("Alpha") }, writeCode = {
            if (it.path == "/connections") check(release.await(10, TimeUnit.SECONDS))
            204
        }) {
            connect()
            try {
                select("Beta")
                awaitCondition { writes().lastOrNull() == "DELETE /connections" }
                ServiceState.stopService(RunningService.VPN)
                ServiceState.setRunning(RunningService.VPN)
            } finally {
                release.countDown()
            }
            awaitState { it.switchWarning?.resId == R.string.proxies_status_switch_failed }
            assertEquals("Alpha", vm.uiState.value.selectedNodeName)
            assertEquals("Alpha", settings.settingsFlow.first().selectedNodeName)
        }
    }

    @Test fun `rapid taps serialize writes and supersede both a delayed PUT and a queued tap`() = runTest {
        val release = CountDownLatch(1)
        withClient(prepare = { updateSelectedNodeName("Alpha") }, writeCode = {
            check(release.await(10, TimeUnit.SECONDS))
            204
        }) {
            connect()
            try {
                select("Beta")
                awaitRequest("PUT", "/proxies/Main", "Beta")
                select("Alpha")
                select("Gamma")
                assertEquals("Alpha", vm.uiState.value.selectedNodeName)
            } finally {
                release.countDown()
            }
            awaitState { it.selectedNodeName == "Gamma" }
            assertEquals(listOf("PUT /proxies/Main Beta", "PUT /proxies/Main Gamma", "DELETE /connections"), writes())
            assertEquals("Gamma", settings.settingsFlow.first().selectedNodeName)
            assertNull(vm.uiState.value.switchWarning)
        }
    }

    @Test fun `a late cleanup failure cannot publish a superseded choice or warning`() = runTest {
        val release = CountDownLatch(1)
        val nextPut = CountDownLatch(1)
        val firstCleanup = AtomicBoolean(true)
        withClient(prepare = { updateSelectedNodeName("Alpha") }, writeCode = { request ->
            when {
                request.path == "/connections" && firstCleanup.getAndSet(false) -> {
                    check(release.await(10, TimeUnit.SECONDS))
                    503
                }
                request.method == "PUT" && request.body.clone().readUtf8().contains("Gamma") -> {
                    check(nextPut.await(10, TimeUnit.SECONDS))
                    204
                }
                else -> 204
            }
        }) {
            connect()
            try {
                select("Beta")
                awaitCondition { writes().lastOrNull() == "DELETE /connections" }
                select("Gamma")
                release.countDown()
                awaitRequest("PUT", "/proxies/Main", "Gamma")
                assertEquals("Alpha", vm.uiState.value.selectedNodeName)
                assertNull(vm.uiState.value.switchWarning)
            } finally {
                release.countDown()
                nextPut.countDown()
            }
            awaitState { it.selectedNodeName == "Gamma" }
            assertEquals("Gamma", settings.settingsFlow.first().selectedNodeName)
            assertNull(vm.uiState.value.switchWarning)
            assertEquals(listOf("PUT /proxies/Main Beta", "DELETE /connections", "PUT /proxies/Main Gamma", "DELETE /connections"), writes())
        }
    }

    @Test fun `manual GET probes each visible entry once and survives a controller history refresh`() = runTest {
        withClient {
            connect()
            val nodes = vm.uiState.value.allServers
            vm.testSingleServer(nodes.single { it.name == "Alpha" })
            awaitState { state -> state.allServers.any { it.name == "Alpha" && it.delayMs == 87L } && state.testingNodeNames.isEmpty() }
            vm.testAllServers()
            awaitState { state -> !state.isTestingAll && state.allServers.all { it.delayMs == 87L } }
            val probes = requests.mapNotNull { it.requestUrl }.filter { it.pathSegments.lastOrNull() == "delay" }
            assertEquals((nodes.map { it.name } + "Alpha").sorted(), probes.map { it.pathSegments[1] }.sorted())
            assertTrue(probes.all { it.queryParameter("method") == "GET" })
            liveBody.set("""{"proxies":{"GLOBAL":{"name":"GLOBAL","type":"Selector","now":"Beta","all":["Alpha","Beta"]},"Alpha":{"name":"Alpha","type":"Shadowsocks","history":[{"delay":999}]}}}""")
            settings.updateProxyMode(ProxyMode.GLOBAL)
            awaitState { it.selectedNodeName == "Beta" }
            assertEquals(87L, vm.uiState.value.allServers.single { it.name == "Alpha" }.delayMs)
        }
    }

    @Test fun `live automatic choice wins over persisted direct choice and unrelated settings emissions`() = runTest {
        withClient(prepare = { updateSelectedNodeName("Alpha") }) {
            awaitState { !it.isLoading && it.groups.isNotEmpty() }
            val auto = vm.uiState.value.allServers.single { it.isAutoSelect }.name
            liveBody.set("""{"proxies":{"Main":{"name":"Main","type":"Selector","now":"$auto","all":["Alpha","Beta","Gamma","$auto"]},"$auto":{"name":"$auto","type":"URLTest","now":"Beta","all":["Alpha","Beta","Gamma"]},"Beta":{"name":"Beta","type":"Shadowsocks"}}}""")
            ServiceState.setRunning(RunningService.VPN)
            awaitState { it.selectedNodeName == "Beta" }
            settings.updateTheme(dynamic = false, dark = true, amoled = true)
            settings.updateTestTimeout(3500)
            awaitSettingsEmission()
            assertEquals("Beta", vm.uiState.value.selectedNodeName)
            assertEquals("Main", vm.uiState.value.selectedGroupName)
        }
    }

    @Test fun `startup restores preference through the real MATCH root rather than a helper selector`() = runTest {
        val source = profile.replace("proxy-groups:\n", "proxy-groups:\n- {name: AdFilter, type: select, proxies: [REJECT, DIRECT]}\n")
        withClient(source = source, prepare = { updateAutoBalancerEnabled(false); updateSelectedNodeName("Alpha") }) {
            awaitState { !it.isLoading && it.groups.isNotEmpty() }
            liveBody.set("""{"proxies":{"AdFilter":{"name":"AdFilter","type":"Selector","now":"REJECT","all":["REJECT","DIRECT"]},"Main":{"name":"Main","type":"Selector","now":"Beta","all":["Alpha","Beta","Gamma"]},"Beta":{"name":"Beta","type":"Shadowsocks"},"Alpha":{"name":"Alpha","type":"Shadowsocks"}}}""")
            val dashboard = DashboardViewModel(settings, dao, provider, context)
            val store = ViewModelStore().apply { put("dashboard", dashboard) }
            try {
                scope.runCurrent()
                ServiceState.setRunning(RunningService.VPN)
                scope.runCurrent()
                scope.advanceTimeBy(1000)
                awaitCondition { dashboard.uiState.value.primaryGroup == "Main" }
                awaitRequest("PUT", "/proxies/Main", "Alpha")
                assertEquals("Alpha", dashboard.uiState.value.selectedNode)
                assertFalse(requests.any { it.path == "/proxies/AdFilter" && it.method == "PUT" })
            } finally {
                val job = dashboard.viewModelScope.coroutineContext.job
                store.clear()
                withTimeout(5000) { job.join() }
            }
        }
    }

    @Test fun `offline delay probe receives the overridden runtime graph while source view stays original`() = runTest {
        val patch = """
            proxies:
            - {name: PatchedNode, type: socks5, server: 127.0.0.1, port: 19080}
            proxy-groups:
            - {name: PatchedRoot, type: select, proxies: [PatchedNode]}
            rules: ['MATCH,PatchedRoot']
        """.trimIndent()
        withClient(patch = patch) {
            awaitState { !it.isLoading && it.groups.isNotEmpty() }
            assertEquals("PatchedRoot", vm.uiState.value.selectedGroupName)
            assertEquals(profile, vm.uiState.value.rawConfigYaml)
            // The same production input and generator used by both offline probe callers, without spawning a core.
            val probe = Yaml().load<Map<String, Any>>(ConfigGenerator.generateProbeConfig(vm.configForDelayProbe(),
                AppSettings(controllerPort = 19876, controllerSecret = "synthetic-probe-secret")))
            val nodes = (probe["proxies"] as List<*>).filterIsInstance<Map<*, *>>()
            assertEquals(listOf("PatchedNode"), nodes.map { it["name"] })
            assertEquals(listOf("MATCH,PatchedRoot"), probe["rules"])
            assertEquals("127.0.0.1:19876", probe["external-controller"])
            for (listener in listOf("listeners", "mixed-port", "port", "socks-port", "tproxy-port", "redir-port", "tun")) {
                assertFalse("Probe retained a traffic listener: $listener", probe.containsKey(listener))
            }
        }
    }

    private class Fixture(
        val scope: TestScope,
        val vm: ProxiesViewModel,
        val settings: SettingsRepository,
        val directory: File,
        val selected: MutableStateFlow<ProfileEntity?>,
        val requests: ConcurrentLinkedQueue<RecordedRequest>,
        val liveBody: AtomicReference<String>,
        val dao: ProfileDao,
        val provider: MihomoApiClientProvider,
        val context: Context
    ) {
        fun awaitState(predicate: (ProxiesUiState) -> Boolean) = awaitCondition { predicate(vm.uiState.value) }

        fun awaitCondition(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            do {
                scope.runCurrent()
                if (predicate()) return
                Thread.sleep(10)
            } while (System.nanoTime() < deadline)
            fail("State did not settle: ${vm.uiState.value}")
        }

        fun connect() {
            awaitState { !it.isLoading && it.groups.isNotEmpty() }
            ServiceState.setRunning(RunningService.VPN)
            awaitCondition { requests.any { it.method == "GET" && it.path == "/proxies" } }
        }

        fun writes(): List<String> = requests.filter { it.method != "GET" }.map { request ->
            val target = if (request.method == "PUT") {
                val json = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                " " + json.getValue("name").jsonPrimitive.content
            } else ""
            "${request.method} ${request.path}$target"
        }

        fun select(name: String) {
            vm.selectServer(vm.uiState.value.selectedGroupName, vm.uiState.value.allServers.single { it.name == name })
            scope.runCurrent()
        }

        fun awaitRequest(method: String, path: String, target: String) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            do {
                scope.runCurrent()
                if (requests.any { it.method == method && it.path == path && it.body.clone().readUtf8().contains("\"$target\"") }) return
                Thread.sleep(10)
            } while (System.nanoTime() < deadline)
            fail("Missing $method $path for $target; requests: ${requests.map { it.method to it.path }}")
        }

        fun switchProfile(source: String) {
            val file = File(directory, "next.yaml").apply { writeText(source) }
            selected.value = ProfileEntity(id = 2, name = "Next fixture", type = ProfileType.LOCAL, filePath = file.path, isSelected = true)
            scope.runCurrent()
        }

        suspend fun awaitSettingsEmission() {
            settings.settingsFlow.first { it.testTimeoutMs == 3500 }
            repeat(10) { scope.runCurrent(); Thread.sleep(10) }
        }
    }

    private suspend fun TestScope.withClient(
        source: String = profile,
        patch: String = "",
        prepare: suspend SettingsRepository.() -> Unit = {},
        writeCode: (RecordedRequest) -> Int = { 204 },
        block: suspend Fixture.() -> Unit
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        ServiceState.stopService(RunningService.NONE)
        val directory = Files.createTempDirectory("mihomet-proxies-host-").toFile()
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
        val file = File(directory, "profile.yaml").apply { writeText(source) }
        val selected = MutableStateFlow<ProfileEntity?>(ProfileEntity(id = 1, name = "Fixture", type = ProfileType.LOCAL,
            filePath = file.path, isSelected = true, overridePatch = patch))
        val dao = Proxy.newProxyInstance(ProfileDao::class.java.classLoader, arrayOf(ProfileDao::class.java)) { _, method, _ ->
            when (method.name) {
                "getSelectedProfileFlow" -> selected
                "getSelectedProfile" -> selected.value
                "getAllProfilesOnce" -> listOfNotNull(selected.value)
                else -> error("Unexpected DAO operation: ${method.name}")
            }
        } as ProfileDao
        val settings = SettingsRepository(context, dao)
        val originalSettings = settings.settingsFlow.first()
        // The Android DataStore delegate is process-wide; seed and restore every field used here.
        settings.updateAutoBalancerEnabled(true)
        settings.updateAutoBalancerExcludes("")
        settings.updateAutoBalancerPreferDefault(false)
        settings.updateSelectedNodeName("")
        settings.updateProxyMode(ProxyMode.RULE)
        settings.prepare()
        val requests = ConcurrentLinkedQueue<RecordedRequest>()
        val liveBody = AtomicReference("""{"proxies":{}}""")
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.add(request)
                    return if (request.method == "GET" && request.path == "/proxies") {
                        MockResponse().setHeader("Content-Type", "application/json").setBody(liveBody.get())
                    } else if (request.requestUrl?.pathSegments?.lastOrNull() == "delay") {
                        MockResponse().setHeader("Content-Type", "application/json").setBody("""{"delay":87}""")
                    } else MockResponse().setResponseCode(writeCode(request))
                }
            }
            start()
        }
        val provider = MihomoApiClientProvider(MutableStateFlow(AppSettings(controllerPort = server.port)))
        withContext(Dispatchers.IO) { provider.awaitCurrent() }
        val core = CoreManager(context)
        val vm = ProxiesViewModel(provider, core, settings, dao, context)
        val store = ViewModelStore().apply { put("proxies", vm) }
        try {
            Fixture(this, vm, settings, directory, selected, requests, liveBody, dao, provider, context).block()
        } finally {
            val job = vm.viewModelScope.coroutineContext.job
            store.clear()
            withTimeout(5000) { job.join() }
            provider.dispose()
            // This fixture never runs a core probe; close its otherwise-unused private HTTP engine.
            (CoreManager::class.java.getDeclaredField("httpClient").apply { isAccessible = true }.get(core) as HttpClient).close()
            ServiceState.stopService(RunningService.NONE)
            settings.updateAutoBalancerEnabled(originalSettings.autoBalancerEnabled)
            settings.updateAutoBalancerExcludes(originalSettings.autoBalancerExcludes)
            settings.updateAutoBalancerPreferDefault(originalSettings.autoBalancerPreferDefault)
            settings.updateSelectedNodeName(originalSettings.selectedNodeName)
            settings.updateProxyMode(originalSettings.proxyMode)
            settings.updateTestTimeout(originalSettings.testTimeoutMs)
            settings.updateTheme(originalSettings.dynamicColor, originalSettings.darkTheme, originalSettings.amoledBlack)
            server.shutdown()
            directory.deleteRecursively()
            Dispatchers.resetMain()
        }
    }

    private companion object {
        val profile = """
            proxies:
            - {name: Alpha, type: ss, server: alpha.example.invalid, port: 443, cipher: aes-128-gcm, password: fixture}
            - {name: Beta, type: ss, server: beta.example.invalid, port: 443, cipher: aes-128-gcm, password: fixture}
            - {name: Gamma, type: ss, server: gamma.example.invalid, port: 443, cipher: aes-128-gcm, password: fixture}
            proxy-groups:
            - {name: Main, type: select, proxies: [Alpha, Beta, Gamma]}
            rules: ['MATCH,Main']
        """.trimIndent()
    }
}

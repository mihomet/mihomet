package org.mihomet.app

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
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
import java.util.concurrent.TimeUnit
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
            select("Gamma")
            awaitRequest("PUT", "/proxies/Patched", "Gamma")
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
            select("Beta")
            awaitRequest("PUT", "/proxies/Main", "Beta")
            assertFalse(requests.any { it.path == "/proxies/AdFilter" && it.method == "PUT" })
        }
    }

    @Test fun `GLOBAL leaf selection keeps the rule root usable when switching back`() = runTest {
        val source = profile.replace("proxies: [Alpha, Beta, Gamma]", "proxies: [Alpha]")
        withClient(source = source, prepare = { updateAutoBalancerEnabled(false); updateProxyMode(ProxyMode.GLOBAL) }) {
            awaitState { !it.isLoading && it.groups.isNotEmpty() }
            select("Beta")
            awaitRequest("PUT", "/proxies/GLOBAL", "Beta")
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
            select("Gamma")
            awaitRequest("PUT", "/proxies/Next", "Gamma")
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
                    } else MockResponse().setResponseCode(204)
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

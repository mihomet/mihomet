package org.mihomet.app

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.ui.screens.dashboard.DashboardViewModel
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardMonitoringLifecycleTest {
    @Test fun `external starts failures and cancellation update dashboard without a ready core`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        ServiceState.stopService(RunningService.NONE)
        val directory = Files.createTempDirectory("mihomet-dashboard-phases-").toFile()
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
        val dao = Proxy.newProxyInstance(ProfileDao::class.java.classLoader, arrayOf(ProfileDao::class.java)) { _, method, _ ->
            when (method.name) {
                "getSelectedProfileFlow" -> flowOf(null)
                else -> error("Unexpected DAO operation: ${method.name}")
            }
        } as ProfileDao
        val settings = SettingsRepository(context, dao)
        val provider = MihomoApiClientProvider(MutableStateFlow(org.mihomet.app.data.preferences.AppSettings()))
        val vm = DashboardViewModel(settings, dao, provider, context)
        val store = ViewModelStore().apply { put("dashboard", vm) }
        try {
            runCurrent()
            for (mode in listOf(RunningService.VPN, RunningService.ROOT)) {
                ServiceState.setStarting(mode)
                runCurrent()
                assertTrue("An external pending $mode start was not shown", vm.uiState.value.isConnecting)
                assertFalse(vm.uiState.value.isRunning)
                ServiceState.setStopping(mode)
                runCurrent()
                assertTrue(vm.uiState.value.isDisconnecting)
                ServiceState.stopService(mode)
                advanceTimeBy(350)
                runCurrent()
                assertFalse("Cancelled start left a busy dashboard", vm.uiState.value.isConnecting || vm.uiState.value.isDisconnecting)
                ServiceState.setStarting(mode)
                runCurrent()
                ServiceState.stopService(mode)
                runCurrent()
                assertFalse("Failed start left a busy dashboard", vm.uiState.value.isConnecting || vm.uiState.value.isDisconnecting)
            }
        } finally {
            val job = vm.viewModelScope.coroutineContext.job
            store.clear()
            withContext(Dispatchers.Default) { withTimeout(5000) { job.join() } }
            provider.dispose()
            ServiceState.stopService(RunningService.NONE)
            directory.deleteRecursively()
            Dispatchers.resetMain()
        }
    }

    @Test fun `dashboard graph and memory streams stop while hidden and history stays bounded`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val directory = Files.createTempDirectory("mihomet-dashboard-host-").toFile()
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
        val dao = Proxy.newProxyInstance(ProfileDao::class.java.classLoader, arrayOf(ProfileDao::class.java)) { _, method, _ ->
            when (method.name) {
                "getSelectedProfileFlow" -> flowOf(null)
                "getAllProfilesOnce" -> emptyList<Any>()
                else -> error("Unexpected DAO operation: ${method.name}")
            }
        } as ProfileDao
        val settings = SettingsRepository(context, dao)
        val sockets = ConcurrentLinkedQueue<WebSocket>()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/traffic", "/memory" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            sockets.add(webSocket)
                            repeat(45) { sample ->
                                webSocket.send(if (request.path == "/traffic") """{"up":$sample,"down":$sample}"""
                                    else """{"inuse":4096,"oslimit":0}""")
                            }
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
                    })
                    "/connections" -> MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("""{"connections":[],"downloadTotal":0,"uploadTotal":0}""")
                    "/proxies" -> MockResponse().setHeader("Content-Type", "application/json").setBody("""{"proxies":{}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val provider = MihomoApiClientProvider(MutableStateFlow(org.mihomet.app.data.preferences.AppSettings(controllerPort = server.port)))
        val vm = DashboardViewModel(settings, dao, provider, context)
        val store = ViewModelStore().apply { put("dashboard", vm) }
        try {
            withContext(Dispatchers.IO) { provider.awaitCurrent() }
            ServiceState.stopService(RunningService.NONE)
            runCurrent()
            assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS))
            ServiceState.setRunning(RunningService.VPN)
            runCurrent()
            assertNull("Hidden dashboard started streams", server.takeRequest(150, TimeUnit.MILLISECONDS))
            var observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect() }
            runCurrent()
            val paths = (1..4).map { server.takeRequest(5, TimeUnit.SECONDS)?.path }.toSet()
            assertEquals(setOf("/connections", "/traffic", "/memory", "/proxies"), paths)
            // Wait for real loopback frames without letting runTest advance the 15s polling clock.
            val framesDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while ((vm.uiState.value.currentTraffic.up != 44L || vm.uiState.value.memoryInuse == 0L) &&
                System.nanoTime() < framesDeadline) {
                Thread.sleep(10)
                runCurrent()
            }
            assertEquals(44L, vm.uiState.value.currentTraffic.up)
            assertEquals(30, vm.uiState.value.trafficHistory.size)
            assertEquals(15L, vm.uiState.value.trafficHistory.first().up)
            assertEquals(4096L, vm.uiState.value.memoryInuse)
            observer.cancelAndJoin()
            runCurrent()
            advanceTimeBy(20000)
            runCurrent()
            // One startup-only selection sync is allowed; no hidden periodic polling or WS reopen.
            val hidden = generateSequence { server.takeRequest(150, TimeUnit.MILLISECONDS)?.path }.toList()
            assertTrue("Hidden dashboard requests: $hidden", hidden.all { it == "/proxies" })
            assertTrue(vm.uiState.value.trafficHistory.isEmpty())
            observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect() }
            runCurrent()
            assertEquals(setOf("/connections", "/traffic", "/memory", "/proxies"), (1..4).map { server.takeRequest(5, TimeUnit.SECONDS)?.path }.toSet())
            ServiceState.stopService(RunningService.VPN)
            runCurrent()
            advanceTimeBy(20000)
            runCurrent()
            assertNull("Stopped dashboard kept polling/reconnecting", server.takeRequest(150, TimeUnit.MILLISECONDS))
            observer.cancelAndJoin()
        } finally {
            backgroundScope.coroutineContext.job.cancelAndJoin()
            val job = vm.viewModelScope.coroutineContext.job
            store.clear()
            withContext(Dispatchers.Default) { withTimeout(5000) { job.join() } }
            provider.dispose()
            ServiceState.stopService(RunningService.NONE)
            sockets.forEach { it.close(1000, "test finished") }
            server.shutdown()
            directory.deleteRecursively()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `dashboard reflects live server switch while running without overwriting unrelated updates`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        ServiceState.stopService(RunningService.NONE)
        val directory = Files.createTempDirectory("dashboard-switch").toFile()
        val liveBody = java.util.concurrent.atomic.AtomicReference(
            """{"proxies":{"Proxy":{"name":"Proxy","type":"Selector","now":"ServerA","all":["ServerA","ServerB"]},"ServerA":{"name":"ServerA","type":"Shadowsocks","history":[{"delay":42}]},"ServerB":{"name":"ServerB","type":"Shadowsocks","history":[{"delay":18}]}}}"""
        )
        val server = MockWebServer().apply {
            dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/proxies" -> MockResponse().setHeader("Content-Type", "application/json").setBody(liveBody.get())
                    "/connections" -> MockResponse().setHeader("Content-Type", "application/json").setBody("""{"connections":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
        val dao = Proxy.newProxyInstance(ProfileDao::class.java.classLoader, arrayOf(ProfileDao::class.java)) { _, method, _ ->
            when (method.name) {
                "getSelectedProfileFlow" -> flowOf(null)
                "getSelectedProfile", "getFirstProfile" -> null
                "getAllProfilesOnce" -> emptyList<Any>()
                else -> error(method.name)
            }
        } as ProfileDao
        val settings = SettingsRepository(context, dao)
        settings.updateSelectedNodeName("ServerA")
        val provider = MihomoApiClientProvider(
            MutableStateFlow(AppSettings(controllerPort = server.port, controllerSecret = "secret"))
        )
        val vm = DashboardViewModel(settings, dao, provider, context)
        val store = ViewModelStore().apply { put("dashboard", vm) }
        try {
            withContext(Dispatchers.IO) { provider.awaitCurrent() }
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect() }
            runCurrent()
            ServiceState.setRunning(RunningService.VPN)
            runCurrent()
            advanceTimeBy(1100)
            runCurrent()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (vm.uiState.value.selectedNode != "ServerA" && System.nanoTime() < deadline) {
                Thread.sleep(10)
                runCurrent()
            }
            assertEquals("ServerA", vm.uiState.value.selectedNode)

            liveBody.set("""{"proxies":{"Proxy":{"name":"Proxy","type":"Selector","now":"ServerB","all":["ServerA","ServerB"]},"ServerA":{"name":"ServerA","type":"Shadowsocks","history":[{"delay":42}]},"ServerB":{"name":"ServerB","type":"Shadowsocks","history":[{"delay":18}]}}}""")
            settings.updateSelectedNodeName("ServerB")
            val switchDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while ((vm.uiState.value.selectedNode != "ServerB" || vm.uiState.value.selectedNodeDelay != 18L) &&
                System.nanoTime() < switchDeadline) {
                Thread.sleep(10)
                runCurrent()
            }
            assertEquals("ServerB", vm.uiState.value.selectedNode)
            assertEquals(18L, vm.uiState.value.selectedNodeDelay)
            observer.cancelAndJoin()
        } finally {
            backgroundScope.coroutineContext.job.cancelAndJoin()
            val job = vm.viewModelScope.coroutineContext.job
            store.clear()
            withContext(Dispatchers.Default) { withTimeout(5000) { job.join() } }
            provider.dispose()
            ServiceState.stopService(RunningService.NONE)
            server.shutdown()
            directory.deleteRecursively()
            Dispatchers.resetMain()
        }
    }
}

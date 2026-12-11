package org.mihomet.app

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
import org.mihomet.app.data.api.AppLogBuffer
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.ui.screens.connections.ConnectionsViewModel
import org.mihomet.app.ui.screens.logs.LogsViewModel
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ClientMonitoringLifecycleTest {
    @Test fun `persistent logs open one socket only while the service is running`() = runBlocking {
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
                })
            }
            start()
        }
        val provider = MihomoApiClientProvider(MutableStateFlow(AppSettings(controllerPort = server.port)))
        try {
            provider.awaitCurrent()
            ServiceState.stopService(RunningService.NONE)
            AppLogBuffer.startContinuousLogging(provider)
            AppLogBuffer.startContinuousLogging(provider)
            assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS))
            ServiceState.setRunning(RunningService.VPN)
            assertEquals("/logs", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            assertNull("Duplicate persistent log socket", server.takeRequest(150, TimeUnit.MILLISECONDS))
            ServiceState.stopService(RunningService.VPN)
            assertNull("Stopped service reconnected persistent logs", server.takeRequest(500, TimeUnit.MILLISECONDS))
            ServiceState.setRunning(RunningService.VPN)
            assertEquals("/logs", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        } finally {
            AppLogBuffer.stopContinuousLogging()
            provider.dispose()
            ServiceState.stopService(RunningService.NONE)
            server.shutdown()
        }
    }

    @Test fun `connections polling stops without UI observers and restarts with them`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("""{"connections":[],"downloadTotal":0,"uploadTotal":0}""")
            }
            start()
        }
        val provider = MihomoApiClientProvider(MutableStateFlow(AppSettings(controllerPort = server.port)))
        val store = ViewModelStore()
        val vm = ConnectionsViewModel(provider)
        store.put("connections", vm)
        try {
            withContext(Dispatchers.IO) { provider.awaitCurrent() }
            ServiceState.setRunning(RunningService.VPN)
            vm.startPolling()
            runCurrent()
            assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS))
            var observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect() }
            runCurrent()
            assertEquals("/connections", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            observer.cancelAndJoin()
            runCurrent()
            advanceTimeBy(5000)
            runCurrent()
            assertNull("Hidden screen kept polling", server.takeRequest(150, TimeUnit.MILLISECONDS))
            observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect() }
            runCurrent()
            assertEquals("/connections", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            ServiceState.stopService(RunningService.VPN)
            runCurrent()
            advanceTimeBy(5000)
            runCurrent()
            assertNull("Stopped service kept polling", server.takeRequest(150, TimeUnit.MILLISECONDS))
            observer.cancelAndJoin()
        } finally {
            backgroundScope.coroutineContext.job.cancelAndJoin()
            val viewModelJob = vm.viewModelScope.coroutineContext.job
            store.clear()
            withTimeout(5000) { viewModelJob.join() }
            provider.dispose()
            ServiceState.stopService(RunningService.NONE)
            server.shutdown()
            Dispatchers.resetMain()
        }
    }

    @Test fun `visible logs use one socket and hidden or stopped logs never reconnect`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val sockets = java.util.concurrent.ConcurrentLinkedQueue<WebSocket>()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        sockets.add(webSocket)
                        webSocket.send("""{"type":"info","payload":"synthetic event"}""")
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                })
            }
            start()
        }
        val provider = MihomoApiClientProvider(MutableStateFlow(AppSettings(controllerPort = server.port)))
        val persistent = MutableStateFlow(false)
        val vm = LogsViewModel(provider, ContextWrapper(null), persistent)
        val store = ViewModelStore().apply { put("logs", vm) }
        try {
            withContext(Dispatchers.IO) { provider.awaitCurrent() }
            ServiceState.setRunning(RunningService.VPN)
            runCurrent()
            assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS))
            var observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect() }
            runCurrent()
            assertEquals("/logs", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            assertNull("Duplicate visible log socket", server.takeRequest(150, TimeUnit.MILLISECONDS))
            observer.cancelAndJoin()
            runCurrent()
            advanceTimeBy(15000)
            runCurrent()
            assertNull("Hidden log reconnected", server.takeRequest(150, TimeUnit.MILLISECONDS))
            observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect() }
            runCurrent()
            assertEquals("/logs", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            persistent.value = true
            runCurrent()
            assertNull("Visible log duplicated persistent logging", server.takeRequest(150, TimeUnit.MILLISECONDS))
            ServiceState.stopService(RunningService.VPN)
            persistent.value = false
            runCurrent()
            advanceTimeBy(15000)
            runCurrent()
            assertNull("Stopped core log reconnected", server.takeRequest(150, TimeUnit.MILLISECONDS))
            observer.cancelAndJoin()
        } finally {
            backgroundScope.coroutineContext.job.cancelAndJoin()
            val viewModelJob = vm.viewModelScope.coroutineContext.job
            store.clear()
            withTimeout(5000) { viewModelJob.join() }
            provider.dispose()
            AppLogBuffer.clear()
            ServiceState.stopService(RunningService.NONE)
            sockets.forEach { it.close(1000, "test finished") }
            server.shutdown()
            Dispatchers.resetMain()
        }
    }
}

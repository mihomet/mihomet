package org.mihomet.app

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.vpn.CoreWatchdog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CoreWatchdogLifecycleTest {
    @Before @After fun resetState() { ServiceState.stopService(RunningService.NONE) }

    @Test fun `dead core reports reconnecting during backoff and user stop wins`() = runTest {
        val hooks = Hooks().apply { process = ExitedProcess(1) }
        ServiceState.setRunning(RunningService.VPN)
        val watchdog = CoreWatchdog(this, Mutex(), hooks)
        watchdog.watch(requireNotNull(hooks.process), File("absent-fixture.log"))
        runCurrent()
        assertEquals(ConnectionPhase.CONNECTING, ServiceState.connectionPhase.value)
        assertFalse(ServiceState.isRunning.value)
        assertEquals(RunningService.VPN, ServiceState.runningService.value)
        hooks.stopping = true
        ServiceState.setStopping(RunningService.VPN)
        advanceTimeBy(CoreWatchdog.CORE_RESTART_BACKOFF_MS)
        runCurrent()
        assertEquals(ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
        assertEquals(0, hooks.restarted)
    }

    private class ExitedProcess(private val code: Int) : Process() {
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = code
        override fun exitValue() = code
        override fun destroy() = Unit
    }

    private class Hooks : CoreWatchdog.Hooks {
        var process: Process? = null
        var stopping = false
        var cleaned = 0
        var restarted = 0
        var tornDown = 0
        var onRestart: () -> Unit = {}
        override fun currentProcess() = process
        override fun isStopping() = stopping
        override fun cleanupVpnResources() { cleaned++; process = null }
        override fun restartNotificationText() = "restart"
        override fun giveUpNotificationText(exitCode: Int) = "exhausted"
        override suspend fun restartCore() { cleanupVpnResources(); restarted++; onRestart() }
        override suspend fun isCoreReady(process: Process) = false
        override fun teardownForegroundService() { tornDown++ }
        override fun updateNotification(text: String, ongoing: Boolean) = Unit
    }

    @Test fun `crash loop exhausts three restarts and releases dead session`() = runTest {
        val hooks = Hooks()
        val watchdog = CoreWatchdog(this, Mutex(), hooks)
        hooks.onRestart = {
            hooks.process = ExitedProcess(1)
            watchdog.watch(requireNotNull(hooks.process), File("absent-fixture.log"))
        }
        hooks.onRestart()
        runCurrent()
        repeat(3) { attempt -> advanceTimeBy(CoreWatchdog.CORE_RESTART_BACKOFF_MS * (attempt + 1)); runCurrent() }
        assertEquals(3, hooks.restarted)
        assertEquals(4, hooks.cleaned)
        assertEquals(1, hooks.tornDown)
        assertNull(hooks.process)
    }

    @Test fun `stop during backoff prevents restart and stale cleanup`() = runTest {
        val hooks = Hooks().apply { process = ExitedProcess(1) }
        val watchdog = CoreWatchdog(this, Mutex(), hooks)
        watchdog.watch(requireNotNull(hooks.process), File("absent-fixture.log"))
        runCurrent()
        hooks.stopping = true
        advanceTimeBy(CoreWatchdog.CORE_RESTART_BACKOFF_MS)
        runCurrent()
        assertEquals(0, hooks.cleaned)
        assertEquals(0, hooks.restarted)
    }

    @Test fun `old generation cannot tear down a replacement or clean exit`() = runTest {
        val hooks = Hooks().apply { process = ExitedProcess(1) }
        val watchdog = CoreWatchdog(this, Mutex(), hooks)
        watchdog.watch(requireNotNull(hooks.process), File("absent-fixture.log"))
        runCurrent()
        val replacement = ExitedProcess(0)
        hooks.process = replacement
        advanceTimeBy(CoreWatchdog.CORE_RESTART_BACKOFF_MS)
        runCurrent()
        assertSame(replacement, hooks.process)
        assertEquals(0, hooks.cleaned)
        watchdog.watch(replacement, File("absent-fixture.log"))
        runCurrent()
        assertEquals(1, hooks.cleaned)
        assertEquals(1, hooks.tornDown)
        assertEquals(0, hooks.restarted)
    }
}

package org.mihomet.app

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.root.RootTProxyService
import org.mihomet.app.core.vpn.MihometVpnService
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.service.MihometTileService
import org.mihomet.app.service.MihometWidgetProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Calls the actual widget/tile handlers; service dispatch is recorded, never executed as root. */
@RunWith(AndroidJUnit4::class)
class WidgetActionInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val settings get() = GlobalContext.get().get<SettingsRepository>()
    private var previousRoot = false

    @Before fun prepare() = runBlocking {
        previousRoot = settings.rootModeFlow.first()
        ServiceState.stopService(RunningService.NONE)
    }

    @After fun restore() = runBlocking {
        ServiceState.stopService(RunningService.NONE)
        settings.updateRootMode(previousRoot)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun ownedRootDestroyRejectsReplacementBeforeQueuedCleanupWhileForeignDestroyIsANoOp() = runTest {
        for (owns in listOf(false, true)) {
            val owner = if (owns) RunningService.ROOT else RunningService.VPN
            ServiceState.stopService(RunningService.NONE)
            assertTrue(ServiceState.setStarting(owner))
            val service = RootTProxyService()
            val scopeField = RootTProxyService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }
            val originalScope = scopeField.get(service) as kotlinx.coroutines.CoroutineScope
            originalScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            val pausedScope = kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(testScheduler) + kotlinx.coroutines.Job())
            scopeField.set(service, pausedScope)
            RootTProxyService::class.java.getDeclaredField("needsTeardown").apply {
                isAccessible = true
                setBoolean(service, owns)
            }
            try {
                instrumentation.runOnMainSync { service.onDestroy() }
                assertEquals(owner, ServiceState.connectionService)
                assertEquals(if (owns) ConnectionPhase.DISCONNECTING else ConnectionPhase.CONNECTING,
                    ServiceState.connectionPhase.value)
                assertFalse("Destroyed ROOT admitted replacement before its cleanup", ServiceState.setStarting(RunningService.ROOT))
                if (!owns) runCurrent() // Real no-op cleanup must not read root dependencies.
            } finally {
                pausedScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                runCurrent()
            }
            // Complete only the model notification; no root/firewall work runs in this test.
            ServiceState.stopService(owner)
            assertTrue(ServiceState.setStarting(RunningService.ROOT))
            ServiceState.stopService(RunningService.ROOT)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun ownedVpnDestroyKeepsAdmissionClosedUntilInFlightStartupReleasesTheMutex() = runTest {
        val context = instrumentation.targetContext
        val service = MihometVpnService()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply {
            isAccessible = true
            invoke(service, context)
        }
        val scopeField = MihometVpnService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }
        val originalScope = scopeField.get(service) as kotlinx.coroutines.CoroutineScope
        originalScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        val pausedScope = kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(testScheduler) + kotlinx.coroutines.SupervisorJob())
        scopeField.set(service, pausedScope)
        val mutex = MihometVpnService::class.java.getDeclaredField("vpnMutex").apply { isAccessible = true }
            .get(service) as kotlinx.coroutines.sync.Mutex
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        // A blocking libsu call in startup does not finish merely because its parent job is cancelled.
        val startup = pausedScope.launch {
            mutex.lock()
            try { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() } }
            finally { mutex.unlock() }
        }
        runCurrent()
        assertTrue(mutex.isLocked)
        MihometVpnService::class.java.getDeclaredField("ownsSession").apply { isAccessible = true; setBoolean(service, true) }
        assertTrue(ServiceState.setStarting(RunningService.VPN))
        try {
            instrumentation.runOnMainSync { service.onDestroy() }
            assertFalse(startup.isCompleted)
            assertTrue(mutex.isLocked)
            assertEquals("Destroyed VPN reopened admission while startup still owned the mutex",
                ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
            assertFalse(ServiceState.setStarting(RunningService.ROOT))
            release.complete(Unit)
            runCurrent()
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertTrue(ServiceState.setStarting(RunningService.ROOT))
        } finally {
            release.complete(Unit)
            pausedScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            runCurrent()
            ServiceState.stopService(RunningService.NONE)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun lateVpnDestroyAfterCleanupCannotClearAReplacementVpn() = runTest {
        val service = MihometVpnService()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply {
            isAccessible = true
            invoke(service, instrumentation.targetContext)
        }
        val scopeField = MihometVpnService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }
        (scopeField.get(service) as kotlinx.coroutines.CoroutineScope).coroutineContext[kotlinx.coroutines.Job]?.cancel()
        val scope = kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(testScheduler) + kotlinx.coroutines.SupervisorJob())
        scopeField.set(service, scope)
        MihometVpnService::class.java.getDeclaredField("ownsSession").apply { isAccessible = true; setBoolean(service, true) }
        try {
            assertTrue(ServiceState.setStarting(RunningService.VPN))
            service.cleanupVpnResources()
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertTrue(ServiceState.setStarting(RunningService.VPN))
            instrumentation.runOnMainSync { service.onDestroy() }
            runCurrent()
            assertEquals("Retired service destruction cleared the replacement", ConnectionPhase.CONNECTING,
                ServiceState.connectionPhase.value)
            assertEquals(RunningService.VPN, ServiceState.connectionService)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            runCurrent()
            ServiceState.stopService(RunningService.NONE)
        }
    }

    @Test fun pendingModeOverridesUnrelatedPreferredModeInTheRenderedWidget() {
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync {
            for (mode in listOf(RunningService.ROOT, RunningService.VPN)) {
                ServiceState.stopService(RunningService.NONE)
                ServiceState.setStarting(mode)
                val view = MihometWidgetProvider.buildRemoteViews(context, mode != RunningService.ROOT)
                    .apply(context, android.widget.FrameLayout(context))
                val description = view.contentDescription.toString()
                assertTrue(description, description.contains(context.getString(
                    if (mode == RunningService.ROOT) R.string.widget_mode_root else R.string.widget_mode_vpn)))
            }
        }
    }

    @Test fun staleRootStopDoesNotStopANewerVpnSession() = runBlocking {
        val context = RecordingContext(instrumentation.targetContext)
        ServiceState.setRunning(RunningService.VPN)
        MihometWidgetProvider().toggle(context, command(RunningService.ROOT, false))
        assertTrue(context.commands.isEmpty())
        assertEquals(RunningService.VPN, ServiceState.runningService.value)
        assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
    }

    @Test fun renderedStopAfterProcessStateLossKeepsItsModeWhenPreferenceChanged() = runBlocking {
        for (mode in listOf(RunningService.ROOT, RunningService.VPN)) {
            ServiceState.stopService(RunningService.NONE)
            settings.updateRootMode(mode != RunningService.ROOT)
            val context = RecordingContext(instrumentation.targetContext)
            MihometWidgetProvider().toggle(context, command(mode, false))
            assertEquals(1, context.commands.size)
            assertEquals(if (mode == RunningService.ROOT) 1 else 0, context.foregroundCommands.size)
            assertEquals(if (mode == RunningService.ROOT) RootTProxyService.ACTION_STOP else MihometVpnService.ACTION_STOP,
                context.commands.single().action)
            assertEquals(ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
        }
    }

    @Test fun repeatedTapsDuringBothTransitionsDispatchNothing() = runBlocking {
        for (mode in listOf(RunningService.VPN, RunningService.ROOT)) {
            ServiceState.stopService(RunningService.NONE)
            ServiceState.setStarting(mode)
            val context = RecordingContext(instrumentation.targetContext)
            repeat(3) { MihometWidgetProvider().toggle(context, command(mode, true)) }
            assertTrue(context.commands.isEmpty())
            ServiceState.setRunning(mode)
            ServiceState.setStopping(mode)
            repeat(3) { MihometWidgetProvider().toggle(context, command(mode, false)) }
            assertTrue(context.commands.isEmpty())
            assertEquals(ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
        }
    }

    @Test fun failedServiceDispatchRestoresConnectedStateOrClearsPendingStart() = runBlocking {
        val context = RecordingContext(instrumentation.targetContext).apply { rejectCommands = true }
        val provider = MihometWidgetProvider()
        ServiceState.setRunning(RunningService.ROOT)
        assertTrue(runCatching { provider.toggle(context, command(RunningService.ROOT, false)) }.isFailure)
        assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
        ServiceState.stopService(RunningService.ROOT)
        assertTrue(runCatching { provider.toggle(context, command(RunningService.ROOT, true)) }.isFailure)
        assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun modeSwitchDispatchesTargetAdmissionWithoutStoppingTheWorkingService() = runTest {
        grantVpnConsent()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            for (root in listOf(true, false)) {
                settings.updateRootMode(root)
                val context = RecordingContext(instrumentation.targetContext)
                val active = if (root) RunningService.VPN else RunningService.ROOT
                ServiceState.setRunning(active)
                val koin = GlobalContext.get()
                val vm = org.mihomet.app.ui.screens.dashboard.DashboardViewModel(settings,
                    koin.get<org.mihomet.app.data.db.ProfileDao>(),
                    koin.get<org.mihomet.app.data.api.MihomoApiClientProvider>(), context)
                val store = androidx.lifecycle.ViewModelStore().apply { put("mode-switch", vm) }
                try {
                    repeat(50) {
                        runCurrent()
                        if (vm.uiState.value.isRootMode != root) android.os.SystemClock.sleep(10)
                    }
                    assertEquals(root, vm.uiState.value.isRootMode)
                    vm.startProxy()
                    runCurrent()
                    assertEquals(1, context.commands.size)
                    advanceTimeBy(10_001)
                    runCurrent()
                    assertEquals("Only the target admission command may be dispatched", 1, context.commands.size)
                    assertTrue(context.commands.single().getBooleanExtra(org.mihomet.app.core.ModeHandoff.EXTRA_ALLOW_HANDOFF, false))
                    assertEquals(if (root) RootTProxyService.ACTION_START else MihometVpnService.ACTION_START,
                        context.commands.single().action)
                    assertEquals(active, ServiceState.runningService.value)
                    assertFalse(vm.uiState.value.isConnecting || vm.uiState.value.isDisconnecting)
                } finally { store.clear(); runCurrent() }
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun dashboardCancelsPendingRootInsteadOfThePreferredVpn() = runBlocking {
        settings.updateRootMode(false)
        val context = RecordingContext(instrumentation.targetContext)
        val koin = GlobalContext.get()
        val vm = org.mihomet.app.ui.screens.dashboard.DashboardViewModel(settings,
            koin.get<org.mihomet.app.data.db.ProfileDao>(),
            koin.get<org.mihomet.app.data.api.MihomoApiClientProvider>(), context)
        val store = androidx.lifecycle.ViewModelStore().apply { put("pending-dashboard", vm) }
        try {
            ServiceState.setStarting(RunningService.ROOT)
            instrumentation.runOnMainSync { vm.stopProxy() }
            assertTrue(context.dispatched.await(5, TimeUnit.SECONDS))
            assertEquals(RootTProxyService.ACTION_STOP, context.commands.single().action)
        } finally { instrumentation.runOnMainSync { store.clear() } }
    }

    @Test fun tileStopsActualVpnWhenPreferredModeIsRootAndIgnoresBusyTaps() = runBlocking {
        settings.updateRootMode(true)
        val context = RecordingContext(instrumentation.targetContext)
        val tile = MihometTileService()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply {
            isAccessible = true
            invoke(tile, context)
        }
        try {
            ServiceState.setRunning(RunningService.VPN)
            instrumentation.runOnMainSync { tile.onClick() }
            assertTrue("Tile did not dispatch a command", context.dispatched.await(5, TimeUnit.SECONDS))
            assertEquals(MihometVpnService.ACTION_STOP, context.commands.single().action)
            ServiceState.setStopping(RunningService.VPN)
            instrumentation.runOnMainSync { repeat(3) { tile.onClick() } }
            instrumentation.waitForIdleSync()
            assertEquals(1, context.commands.size)
        } finally { instrumentation.runOnMainSync { tile.onDestroy() } }
    }

    private fun grantVpnConsent() {
        val context = instrumentation.targetContext
        val consent = android.net.VpnService.prepare(context) ?: return
        androidx.test.core.app.ActivityScenario.launch(org.mihomet.app.ui.MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.startActivityForResult(consent, 614) }
            fun find(node: android.view.accessibility.AccessibilityNodeInfo?, id: String): android.view.accessibility.AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.viewIdResourceName == id && node.isEnabled) return node
                for (index in 0 until node.childCount) find(node.getChild(index), id)?.let { return it }
                return null
            }
            val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
            while (android.os.SystemClock.elapsedRealtime() < deadline && android.net.VpnService.prepare(context) != null) {
                val root = instrumentation.uiAutomation.rootInActiveWindow
                if (root?.packageName?.toString() == "com.android.vpndialogs") {
                    find(root, "android:id/checkbox")?.takeIf { !it.isChecked }
                        ?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                    find(root, "android:id/button1")?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                }
                android.os.SystemClock.sleep(100)
            }
            assertNull("Mode dispatch requires actual VPN consent", android.net.VpnService.prepare(context))
        }
    }

    private fun command(mode: RunningService, connect: Boolean) = Intent(MihometWidgetProvider.ACTION_WIDGET_TOGGLE)
        .putExtra("mode", mode.name).putExtra("connect", connect)

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        val commands = CopyOnWriteArrayList<Intent>()
        val foregroundCommands = CopyOnWriteArrayList<Intent>()
        val dispatched = CountDownLatch(1)
        var rejectCommands = false
        override fun getApplicationContext(): Context = this
        override fun startService(service: Intent): ComponentName = record(service)
        override fun stopService(service: Intent): Boolean { record(service); return true }
        override fun startForegroundService(service: Intent): ComponentName {
            val component = record(service)
            foregroundCommands += Intent(service)
            return component
        }
        private fun record(intent: Intent): ComponentName {
            if (rejectCommands) throw IllegalStateException("Synthetic dispatch rejection")
            commands += Intent(intent)
            dispatched.countDown()
            return requireNotNull(intent.component)
        }
    }
}

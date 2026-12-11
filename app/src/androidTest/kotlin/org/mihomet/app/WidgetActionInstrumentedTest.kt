package org.mihomet.app

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

    private fun command(mode: RunningService, connect: Boolean) = Intent(MihometWidgetProvider.ACTION_WIDGET_TOGGLE)
        .putExtra("mode", mode.name).putExtra("connect", connect)

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        val commands = CopyOnWriteArrayList<Intent>()
        val dispatched = CountDownLatch(1)
        var rejectCommands = false
        override fun getApplicationContext(): Context = this
        override fun startService(service: Intent): ComponentName = record(service)
        override fun startForegroundService(service: Intent): ComponentName = record(service)
        private fun record(intent: Intent): ComponentName {
            if (rejectCommands) throw IllegalStateException("Synthetic dispatch rejection")
            commands += Intent(intent)
            dispatched.countDown()
            return requireNotNull(intent.component)
        }
    }
}

package org.mihomet.app

import android.app.Service
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.root.RootTProxyService

/** Actual service callbacks with cleanup queued; never executes root/network commands. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RootDestroyAdmissionTest {
    @Before @After fun resetState() { ServiceState.stopService(RunningService.NONE) }

    @Test fun `owned destruction closes admission before cleanup and completion notification permits retry`() = runTest {
        for (ready in listOf(false, true)) {
            ServiceState.setStarting(RunningService.ROOT)
            if (ready) assertTrue(ServiceState.setReady(RunningService.ROOT))
            val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val service = instance(scope, owns = true)
            try {
                service.onDestroy()
                assertEquals(ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
                assertEquals(RunningService.ROOT, ServiceState.connectionService)
                assertFalse(ServiceState.setStarting(RunningService.ROOT))
                assertFalse(ServiceState.setStarting(RunningService.VPN))
                val replacement = instance(CoroutineScope(StandardTestDispatcher(testScheduler) + Job()), owns = false)
                try {
                    assertEquals(Service.START_NOT_STICKY,
                        replacement.onStartCommand(Intent(RootTProxyService.ACTION_START), 0, 2))
                    assertNull(field("startJob").get(replacement))
                    assertFalse(field("needsTeardown").getBoolean(replacement))
                } finally { (field("serviceScope").get(replacement) as CoroutineScope).cancel() }
            } finally { scope.cancel(); runCurrent() }
            // The production teardown's final state notification, after its work is finished.
            ServiceState.stopService(RunningService.ROOT)
            assertTrue(ServiceState.setStarting(RunningService.ROOT))
            assertEquals(ConnectionPhase.CONNECTING, ServiceState.connectionPhase.value)
            ServiceState.stopService(RunningService.ROOT)
        }
    }

    @Test fun `rejected destruction never marks another pending or ready owner stopping`() = runTest {
        for (ready in listOf(false, true)) {
            ServiceState.setStarting(RunningService.VPN)
            if (ready) ServiceState.setReady(RunningService.VPN)
            val phase = ServiceState.connectionPhase.value
            val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val service = instance(scope, owns = false)
            try {
                service.onDestroy()
                runCurrent() // The real cleanup returns before any root dependency is read.
                assertEquals(phase, ServiceState.connectionPhase.value)
                assertEquals(RunningService.VPN, ServiceState.connectionService)
            } finally { scope.cancel() }
            ServiceState.stopService(RunningService.VPN)
        }
    }

    private fun instance(scope: CoroutineScope, owns: Boolean) = RootTProxyService().also {
        (field("serviceScope").get(it) as CoroutineScope).cancel()
        field("serviceScope").set(it, scope)
        field("needsTeardown").setBoolean(it, owns)
    }

    private fun field(name: String) = RootTProxyService::class.java.getDeclaredField(name).apply { isAccessible = true }
}

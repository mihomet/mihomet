package org.mihomet.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.ModeHandoff
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ModeHandoffTest {
    @After fun clear() { ServiceState.stopService(RunningService.NONE) }

    @Test fun `both mode targets retain old session through admission then claim after teardown`() = runTest {
        for ((source, target) in listOf(RunningService.VPN to RunningService.ROOT, RunningService.ROOT to RunningService.VPN)) {
            ServiceState.stopService(RunningService.NONE)
            ServiceState.setRunning(source)
            val original = ServiceState.readySession()
            val handoff = requireNotNull(ModeHandoff.prepare(target, true))
            assertEquals(original, ServiceState.readySession())
            // Production services execute admission and -t before calling claim.
            assertTrue(handoff.claim({ false }) {
                assertEquals(source, it.service)
                assertEquals(original, ServiceState.readySession())
                ServiceState.setStopping(source)
                ServiceState.stopService(source)
                true
            })
            assertEquals(target, ServiceState.connectionService)
            assertEquals(ConnectionPhase.CONNECTING, ServiceState.connectionPhase.value)
        }
    }

    @Test fun `stopped or replaced source and target cancellation never stop another session`() = runTest {
        ServiceState.setRunning(RunningService.VPN)
        val handoff = requireNotNull(ModeHandoff.prepare(RunningService.ROOT, true))
        assertFalse(handoff.claim({ true }) { error("cancelled preflight stopped source") })
        ServiceState.stopService(RunningService.VPN)
        ServiceState.setRunning(RunningService.VPN)
        assertFalse(handoff.claim({ false }) { error("stale preflight stopped replacement") })
        assertEquals(RunningService.VPN, ServiceState.runningService.value)
    }

    @Test fun `queued handoff STOP cannot kill a replacement in either direction`() = runTest {
        for ((source, target) in listOf(RunningService.VPN to RunningService.ROOT, RunningService.ROOT to RunningService.VPN)) {
            ServiceState.stopService(RunningService.NONE)
            ServiceState.setRunning(source)
            val handoff = requireNotNull(ModeHandoff.prepare(target, true))
            assertFalse(handoff.claim({ false }) { expected ->
                ModeHandoff.requestStop(expected) { id ->
                    ServiceState.stopService(source)
                    ServiceState.setRunning(source)
                    assertNull(ModeHandoff.acceptStop(id, source))
                }
            })
            assertEquals(source, ServiceState.runningService.value)
            assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
        }
    }

    @Test fun `cancelled request cannot deliver a late STOP to its still working source`() = runTest {
        ServiceState.setRunning(RunningService.VPN)
        val snapshot = requireNotNull(ServiceState.readySession())
        var queuedId = ""
        val job = launch { ModeHandoff.requestStop(snapshot) { queuedId = it } }
        runCurrent()
        job.cancel()
        job.join()
        assertNull(ModeHandoff.acceptStop(queuedId, RunningService.VPN))
        assertEquals(snapshot, ServiceState.readySession())
    }

    @Test fun `stop timeout and coroutine cancellation never launch target`() = runTest {
        ServiceState.setRunning(RunningService.ROOT)
        val handoff = requireNotNull(ModeHandoff.prepare(RunningService.VPN, true))
        assertFalse(handoff.claim({ false }) { awaitCancellation() })
        assertEquals(RunningService.ROOT, ServiceState.runningService.value)
        val job = launch { handoff.claim({ false }) { awaitCancellation() } }
        runCurrent()
        job.cancel(CancellationException("STOP"))
        job.join()
        assertEquals(RunningService.ROOT, ServiceState.runningService.value)
    }

    @Test fun `foreign start needs explicit handoff and reconnecting source stays owned`() {
        ServiceState.setRunning(RunningService.VPN)
        assertNull(ModeHandoff.prepare(RunningService.ROOT, false))
        ServiceState.setReconnecting(RunningService.VPN)
        assertNull(ModeHandoff.prepare(RunningService.ROOT, true))
        assertEquals(RunningService.VPN, ServiceState.connectionService)
    }
}

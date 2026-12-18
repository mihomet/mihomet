package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState

/**
 * Strict tests for the global service state machine. JUnit may run tests in any
 * order and [ServiceState] is a process-wide singleton, so every test resets it.
 */
class ServiceStateStrictTest {

    @Before
    fun resetState() {
        ServiceState.setRunning(RunningService.NONE)
    }

    @Test
    fun `initial state after reset is stopped with no service`() {
        assertEquals(RunningService.NONE, ServiceState.runningService.value)
        assertFalse(ServiceState.isRunning.value)
    }

    @Test
    fun `setRunning switches runningService and aggregates isRunning`() {
        ServiceState.setRunning(RunningService.VPN)
        assertEquals(RunningService.VPN, ServiceState.runningService.value)
        assertTrue(ServiceState.isRunning.value)

        // Direct transition VPN -> ROOT without an intermediate stop
        ServiceState.setRunning(RunningService.ROOT)
        assertEquals(RunningService.ROOT, ServiceState.runningService.value)
        assertTrue(ServiceState.isRunning.value)

        ServiceState.setRunning(RunningService.NONE)
        assertEquals(RunningService.NONE, ServiceState.runningService.value)
        assertFalse(ServiceState.isRunning.value)
    }

    @Test
    fun `stopService with a mismatched service is a no-op`() {
        ServiceState.setRunning(RunningService.ROOT)

        // ROOT is running; stopping VPN must not tear down the state
        ServiceState.stopService(RunningService.VPN)
        assertEquals(RunningService.ROOT, ServiceState.runningService.value)
        assertTrue(ServiceState.isRunning.value)

        // ...and vice versa
        ServiceState.setRunning(RunningService.NONE)
        ServiceState.setRunning(RunningService.VPN)
        ServiceState.stopService(RunningService.ROOT)
        assertEquals(RunningService.VPN, ServiceState.runningService.value)
        assertTrue(ServiceState.isRunning.value)
    }

    @Test
    fun `stopService with the matching service resets to stopped`() {
        ServiceState.setRunning(RunningService.VPN)
        ServiceState.stopService(RunningService.VPN)
        assertEquals(RunningService.NONE, ServiceState.runningService.value)
        assertFalse(ServiceState.isRunning.value)

        ServiceState.setRunning(RunningService.ROOT)
        ServiceState.stopService(RunningService.ROOT)
        assertEquals(RunningService.NONE, ServiceState.runningService.value)
        assertFalse(ServiceState.isRunning.value)
    }

    @Test
    fun `stopService NONE forces a reset regardless of the running service`() {
        ServiceState.setRunning(RunningService.ROOT)
        ServiceState.stopService(RunningService.NONE)
        assertEquals(RunningService.NONE, ServiceState.runningService.value)
        assertFalse(ServiceState.isRunning.value)

        ServiceState.setRunning(RunningService.VPN)
        ServiceState.stopService(RunningService.NONE)
        assertEquals(RunningService.NONE, ServiceState.runningService.value)
        assertFalse(ServiceState.isRunning.value)
    }

    @Test
    fun `setting NONE resets the service`() {
        ServiceState.setRunning(RunningService.VPN)
        ServiceState.setRunning(RunningService.NONE)
        assertEquals(RunningService.NONE, ServiceState.runningService.value)
        assertFalse(ServiceState.isRunning.value)

        ServiceState.setRunning(RunningService.VPN)
        assertTrue(ServiceState.isRunning.value)
        assertEquals(RunningService.VPN, ServiceState.runningService.value)
    }

    @Test
    fun `adopting a surviving root daemon restores its saved connection start on same boot`() {
        val restoredStart = ServiceState.resolveConnectionStartElapsed(
            currentService = RunningService.NONE,
            requestedService = RunningService.ROOT,
            currentStartTime = null,
            persistedService = RunningService.ROOT.name,
            persistedStartElapsed = 120_000L,
            persistedBootCount = 42,
            currentBootCount = 42,
            nowElapsed = 180_000L
        )

        assertEquals(120_000L, restoredStart)
    }

    @Test
    fun `monotonic start survives app process recreation on the same boot`() {
        val restoredStart = ServiceState.resolveConnectionStartElapsed(
            currentService = RunningService.NONE,
            requestedService = RunningService.ROOT,
            currentStartTime = null,
            persistedService = RunningService.ROOT.name,
            persistedStartElapsed = 120_000L,
            persistedBootCount = 42,
            currentBootCount = 42,
            nowElapsed = 300_000L
        )

        assertEquals(120_000L, restoredStart)
    }

    @Test
    fun `wall clock changes do not invalidate persisted monotonic session`() {
        val restoredStart = ServiceState.resolveConnectionStartElapsed(
            currentService = RunningService.NONE,
            requestedService = RunningService.ROOT,
            currentStartTime = null,
            persistedService = RunningService.ROOT.name,
            persistedStartElapsed = 120_000L,
            persistedBootCount = 42,
            currentBootCount = 42,
            nowElapsed = 300_000L
        )

        assertEquals(120_000L, restoredStart)
    }

    @Test
    fun `reboot never falls back to the wall clock for a monotonic marker`() {
        val restoredStart = ServiceState.resolveConnectionStartElapsed(
            currentService = RunningService.NONE,
            requestedService = RunningService.ROOT,
            currentStartTime = null,
            persistedService = RunningService.ROOT.name,
            persistedStartElapsed = 10_000L,
            persistedBootCount = 41,
            currentBootCount = 42,
            nowElapsed = 120_000L
        )

        assertEquals(120_000L, restoredStart)
    }

    @Test
    fun `reboot invalidates a persisted start from the previous boot`() {
        val restoredStart = ServiceState.resolveConnectionStartElapsed(
            currentService = RunningService.NONE,
            requestedService = RunningService.ROOT,
            currentStartTime = null,
            persistedService = RunningService.ROOT.name,
            persistedStartElapsed = 900_000L,
            persistedBootCount = 41,
            currentBootCount = 42,
            nowElapsed = 30_000L
        )

        assertEquals(30_000L, restoredStart)
    }

    @Test
    fun `missing boot count conservatively starts a fresh session`() {
        val now = 120_000L

        val start = ServiceState.resolveConnectionStartElapsed(
            currentService = RunningService.NONE,
            requestedService = RunningService.ROOT,
            currentStartTime = null,
            persistedService = RunningService.ROOT.name,
            persistedStartElapsed = 60_000L,
            persistedBootCount = null,
            currentBootCount = null,
            nowElapsed = now
        )

        assertEquals(now, start)
    }

    @Test
    fun `a stale session from a different service does not set the next start time`() {
        val now = 120_000L

        val start = ServiceState.resolveConnectionStartElapsed(
            currentService = RunningService.NONE,
            requestedService = RunningService.VPN,
            currentStartTime = null,
            persistedService = RunningService.ROOT.name,
            persistedStartElapsed = 60_000L,
            persistedBootCount = 42,
            currentBootCount = 42,
            nowElapsed = now
        )

        assertEquals(now, start)
    }

    @Test
    fun `both modes report progress without claiming readiness`() {
        for (mode in listOf(RunningService.VPN, RunningService.ROOT)) {
            ServiceState.setRunning(RunningService.NONE)
            ServiceState.setStarting(mode)
            assertEquals(ConnectionPhase.CONNECTING, ServiceState.connectionPhase.value)
            assertFalse(ServiceState.isRunning.value)
            ServiceState.setRunning(mode)
            assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
            ServiceState.setStopping(mode)
            assertEquals(ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
            assertTrue(ServiceState.isRunning.value)
            ServiceState.stopService(mode)
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertFalse(ServiceState.isRunning.value)
        }
    }

    @Test
    fun `failed start clears progress even before a service is running`() {
        for (mode in listOf(RunningService.VPN, RunningService.ROOT)) {
            ServiceState.setStarting(mode)
            ServiceState.stopService(mode)
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
        }
    }

    @Test
    fun `unrelated teardown cannot clear another modes pending start`() {
        ServiceState.setStarting(RunningService.ROOT)
        ServiceState.stopService(RunningService.VPN)
        assertEquals(ConnectionPhase.CONNECTING, ServiceState.connectionPhase.value)
        ServiceState.setStopping(RunningService.VPN)
        assertEquals(ConnectionPhase.CONNECTING, ServiceState.connectionPhase.value)
    }

    @Test
    fun `duplicate start does not turn a connected session into a spinner`() {
        ServiceState.setRunning(RunningService.ROOT)
        ServiceState.setStarting(RunningService.ROOT)
        assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
        ServiceState.setStopping(RunningService.VPN)
        assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
    }

    @Test
    fun `failed start of another mode cannot replace or clear a connected session`() {
        for ((active, other) in listOf(RunningService.ROOT to RunningService.VPN,
                RunningService.VPN to RunningService.ROOT)) {
            ServiceState.setRunning(active)
            ServiceState.setStarting(other)
            assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
            ServiceState.stopService(other)
            assertEquals(active, ServiceState.runningService.value)
            assertTrue(ServiceState.isRunning.value)
        }
    }

    @Test
    fun `another mode cannot steal a pending start or its cleanup`() {
        ServiceState.setStarting(RunningService.ROOT)
        ServiceState.setStarting(RunningService.VPN)
        ServiceState.stopService(RunningService.VPN)
        assertEquals(ConnectionPhase.CONNECTING, ServiceState.connectionPhase.value)
        assertFalse(ServiceState.isRunning.value)
        ServiceState.stopService(RunningService.ROOT)
        assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
    }

    @Test
    fun `foreign start reports rejection and handoff is admitted only after full stop`() {
        for ((old, next) in listOf(RunningService.ROOT to RunningService.VPN,
                RunningService.VPN to RunningService.ROOT)) {
            ServiceState.setRunning(old)
            assertFalse(ServiceState.setStarting(next))
            ServiceState.setStopping(next)
            ServiceState.stopService(next)
            assertEquals(old, ServiceState.runningService.value)
            assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
            ServiceState.setStopping(old)
            assertFalse(ServiceState.setStarting(next))
            ServiceState.stopService(old)
            assertTrue(ServiceState.setStarting(next))
            ServiceState.stopService(old)
            assertEquals(next, ServiceState.connectionService)
            assertEquals(ConnectionPhase.CONNECTING, ServiceState.connectionPhase.value)
            assertFalse(ServiceState.isRunning.value)
            ServiceState.setRunning(next)
            ServiceState.stopService(old)
            assertEquals(next, ServiceState.runningService.value)
            assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
            ServiceState.stopService(next)
        }
    }

    @Test
    fun `a pending cancel cannot be reverted by a queued same-mode start`() {
        for (mode in listOf(RunningService.ROOT, RunningService.VPN)) {
            assertTrue(ServiceState.setStarting(mode))
            ServiceState.setStopping(mode)
            assertFalse(ServiceState.setStarting(mode))
            assertEquals(ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
            ServiceState.stopService(mode)
            assertTrue(ServiceState.setStarting(mode))
            ServiceState.stopService(mode)
        }
    }

    @Test
    fun `late readiness cannot revive cancelled failed or replaced sessions`() {
        for ((mode, other) in listOf(RunningService.ROOT to RunningService.VPN,
                RunningService.VPN to RunningService.ROOT)) {
            ServiceState.setStarting(mode)
            assertFalse(ServiceState.setReady(other))
            ServiceState.setStopping(mode)
            assertFalse(ServiceState.setReady(mode))
            assertEquals(ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
            ServiceState.stopService(mode)
            assertFalse(ServiceState.setReady(mode))
            ServiceState.setStarting(other)
            assertFalse(ServiceState.setReady(mode))
            assertTrue(ServiceState.setReady(other))
            assertEquals(other, ServiceState.runningService.value)
            ServiceState.stopService(other)
        }
    }

    @Test
    fun `adopted package owners follow watchdog readiness but cannot stop a newer session`() {
        val owners = mapOf("example.package" to 120003)
        assertTrue(ServiceState.adoptRootIfDisconnected(owners))
        val previous = checkNotNull(ServiceState.readySession())
        ServiceState.setReconnecting(RunningService.ROOT)
        assertEquals(null, ServiceState.readySession())
        assertTrue(ServiceState.setReady(RunningService.ROOT))
        assertEquals(previous to owners, ServiceState.routeOwners.value)
        ServiceState.stopService(RunningService.ROOT)
        assertEquals(null, ServiceState.routeOwners.value)
        assertTrue(ServiceState.setStarting(RunningService.ROOT))
        assertTrue(ServiceState.setReady(RunningService.ROOT, emptyMap()))
        assertFalse(ServiceState.setStoppingIfReady(previous))
        assertEquals(null, ServiceState.routeOwners.value)
        assertEquals(ConnectionPhase.CONNECTED, ServiceState.connectionPhase.value)
        ServiceState.stopService(RunningService.ROOT)
    }

    @Test
    fun `detached root adoption does not replace a pending or stopping session`() {
        for (mode in listOf(RunningService.ROOT, RunningService.VPN)) {
            ServiceState.setStarting(mode)
            assertFalse(ServiceState.adoptRootIfDisconnected())
            ServiceState.setStopping(mode)
            assertFalse(ServiceState.adoptRootIfDisconnected())
            ServiceState.stopService(mode)
            assertTrue(ServiceState.adoptRootIfDisconnected())
            assertEquals(RunningService.ROOT, ServiceState.runningService.value)
            ServiceState.stopService(RunningService.ROOT)
        }
    }

    @Test
    fun `watchdog keeps ownership without claiming readiness and stop wins over recovery`() {
        for (mode in listOf(RunningService.VPN, RunningService.ROOT)) {
            ServiceState.setRunning(mode)
            val start = ServiceState.connectionStartTime.value
            ServiceState.setReconnecting(mode)
            assertEquals(mode, ServiceState.runningService.value)
            assertEquals(ConnectionPhase.CONNECTING, ServiceState.connectionPhase.value)
            assertFalse(ServiceState.isRunning.value)
            ServiceState.setRunning(mode)
            assertEquals(start, ServiceState.connectionStartTime.value)
            ServiceState.setStopping(mode)
            ServiceState.setReconnecting(mode)
            assertEquals(ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
            ServiceState.stopService(mode)
            ServiceState.setReconnecting(mode)
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
        }
    }

    @Test
    fun `state flows are state flows exposing the current value`() {
        // Downstream collectors must always see a value (StateFlow semantics),
        // even before any transition happened in this process.
        ServiceState.setRunning(RunningService.ROOT)
        assertEquals(RunningService.ROOT, ServiceState.runningService.value)
        assertEquals(true, ServiceState.isRunning.value)
    }
}

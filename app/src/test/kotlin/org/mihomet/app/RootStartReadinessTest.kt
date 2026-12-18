package org.mihomet.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.core.root.awaitRootNetworkInterface

@OptIn(ExperimentalCoroutinesApi::class)
class RootStartReadinessTest {
    @Test
    fun `boot start survives a network that appears after the normal eight second budget`() = runTest {
        var network: String? = null
        launch { delay(12_000); network = "wlan0" }
        val result = awaitRootNetworkInterface(true, isStopping = { false }) { network }
        assertEquals("wlan0", result)
        assertEquals(12_000L, testScheduler.currentTime)
    }

    @Test
    fun `ordinary start retains its bounded network wait`() = runTest {
        assertNull(awaitRootNetworkInterface(false, isStopping = { false }) { null })
        assertEquals(8_000L, testScheduler.currentTime)
    }

    @Test
    fun `boot wait also has a finite deadline`() = runTest {
        assertNull(awaitRootNetworkInterface(true, isStopping = { false }) { " " })
        assertEquals(60_000L, testScheduler.currentTime)
    }

    @Test
    fun `stop wins even when the interface becomes available at the same time`() = runTest {
        var stopping = false
        var network: String? = null
        launch { delay(1_000); stopping = true; network = "wlan0" }
        assertNull(awaitRootNetworkInterface(true, isStopping = { stopping }) { network })
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test
    fun `cancelling service startup stops further network probes`() = runTest {
        var probes = 0
        val start = async { awaitRootNetworkInterface(true, isStopping = { false }) { probes++; null } }
        advanceTimeBy(1_000)
        start.cancel()
        start.join()
        val previousProbes = probes
        advanceTimeBy(60_000)
        assertTrue(start.isCancelled)
        assertEquals(previousProbes, probes)
    }
}

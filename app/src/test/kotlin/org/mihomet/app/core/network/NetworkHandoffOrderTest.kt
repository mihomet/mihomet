package org.mihomet.app.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.core.root.RootLinkFingerprint
import org.mihomet.app.core.root.RootNetworkSelection

class NetworkHandoffOrderTest {
    private val state = RootNetworkSelection<String, String>()
    private val fingerprintState = RootNetworkSelection<String, RootLinkFingerprint>()

    @Test fun volatileLinkMetadataChangesDoNotTriggerResetWhileRealRouteChangesDo() {
        val initial = RootLinkFingerprint(
            interfaceName = "rmnet_data0",
            stackedInterfaces = listOf("v4-rmnet_data0"),
            addresses = setOf("192.0.0.4/32"),
            routes = setOf("0.0.0.0/0::v4-rmnet_data0"),
            dnsServers = setOf("10.0.0.1")
        )
        val sameRouting = initial.copy()
        fingerprintState.markReset(checkNotNull(fingerprintState.publish("cell", initial)), initial)
        assertFalse(fingerprintState.needsReset(checkNotNull(fingerprintState.publish("cell", sameRouting)), sameRouting))
        assertEquals(listOf("rmnet_data0", "v4-rmnet_data0"), initial.candidateInterfaces())

        val changedAddress = initial.copy(addresses = setOf("192.0.0.8/32"))
        assertTrue(fingerprintState.needsReset(checkNotNull(fingerprintState.publish("cell", changedAddress)), changedAddress))
    }

    @Test fun returnBeforeWorkerRunsInvalidatesThePreviousReset() {
        state.markReset(checkNotNull(state.publish("A")), "wifi")
        val skipped = checkNotNull(state.publish("B"))
        val returned = checkNotNull(state.publish("A"))
        assertFalse(state.isCurrent(skipped))
        assertTrue(state.needsReset(returned, "wifi"))
    }

    @Test fun lateFlushCannotAcknowledgeTheNextSelectionEvenWhenBothHaveNoNetwork() {
        val offline = checkNotNull(state.publish(null))
        state.markReset(offline, null)
        val connecting = checkNotNull(state.publish("B"))
        assertTrue(state.needsReset(connecting, null))
        val lost = checkNotNull(state.publish(null))
        state.markReset(connecting, null)
        assertTrue(state.needsReset(lost, null))
    }

    @Test fun linkRoundTripSurvivesRepeatedRoutingHints() {
        state.markReset(checkNotNull(state.publish("A")), "wifi")
        assertNull(state.publish("A"))
        assertFalse(state.needsReset(checkNotNull(state.publish("A", "wifi")), "wifi"))
        val other = checkNotNull(state.publish("A", "cell"))
        val returned = checkNotNull(state.publish("A", "wifi"))
        state.markReset(other, "wifi")
        assertTrue(state.needsReset(returned, "wifi"))
        state.markReset(returned, "wifi")
        assertFalse(state.needsReset(checkNotNull(state.publish("A", "wifi")), "wifi"))
    }
}

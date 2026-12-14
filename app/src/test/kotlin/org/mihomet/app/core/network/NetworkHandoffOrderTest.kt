package org.mihomet.app.core.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.core.root.RootNetworkSelection

class NetworkHandoffOrderTest {
    private val state = RootNetworkSelection<String, String>()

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

package org.mihomet.app.core.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhysicalNetworkStateTest {
    @Test
    fun `initial and repeated selection do not reset connections`() {
        val state = PhysicalNetworkState<String>()
        repeat(20) { assertFalse(state.available("wifi")) }
    }

    @Test
    fun `handoff resets once and losing the old network does not reset the new one`() {
        val state = PhysicalNetworkState<String>()
        assertFalse(state.available("wifi"))
        assertTrue(state.available("mobile"))
        assertFalse(state.lost("wifi"))
        assertFalse(state.available("mobile"))
        assertTrue(state.available("wifi"))
    }

    @Test
    fun `only loss of the selected network resets connections`() {
        val state = PhysicalNetworkState<String>()
        state.available("wifi")
        assertFalse(state.lost("background-mobile"))
        assertTrue(state.lost("wifi"))
        assertFalse(state.lost("wifi"))
        assertTrue(state.available("mobile"))
        assertFalse(state.available("mobile"))
    }

    @Test
    fun `loss before the first network and a fresh registration do not reset connections`() {
        val state = PhysicalNetworkState<String>()
        assertFalse(state.lost("wifi"))
        assertFalse(state.available("wifi"))
        assertTrue(state.lost("wifi"))
        assertTrue(state.available("wifi"))
        assertFalse(PhysicalNetworkState<String>().available("wifi"))
    }
}

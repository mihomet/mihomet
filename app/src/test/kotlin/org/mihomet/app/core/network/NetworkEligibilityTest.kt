package org.mihomet.app.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkEligibilityTest {
    @Test
    fun `requires both internet capability and a non-vpn network`() {
        assertEquals(true, NetworkEligibility.isUsable(hasInternet = true, isNotVpn = true))
        assertEquals(false, NetworkEligibility.isUsable(hasInternet = true, isNotVpn = false))
        assertEquals(false, NetworkEligibility.isUsable(hasInternet = false, isNotVpn = true))
        assertEquals(false, NetworkEligibility.isUsable(hasInternet = false, isNotVpn = false))
    }

    @Test
    fun `uses the active network only when it is in the usable physical set`() {
        val usable = setOf("wlan0", "rmnet_data0")

        assertEquals("rmnet_data0", NetworkEligibility.chooseActive("rmnet_data0", usable))
        assertNull(NetworkEligibility.chooseActive("vpn0", usable))
        assertNull(NetworkEligibility.chooseActive(null, usable))
    }
}

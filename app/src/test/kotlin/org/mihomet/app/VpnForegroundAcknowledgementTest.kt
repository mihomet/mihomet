package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.vpn.acknowledgeVpnForeground

class VpnForegroundAcknowledgementTest {
    @Test fun `consented promotion stays normal and does not recheck consent`() {
        val attempts = mutableListOf<Boolean>()
        assertTrue(acknowledgeVpnForeground(true, { error("Unexpected recheck") }) { attempts += it })
        assertEquals(listOf(true), attempts)
    }

    @Test fun `revoked consent retries brief acknowledgement and refuses startup`() {
        val attempts = mutableListOf<Boolean>()
        assertFalse(acknowledgeVpnForeground(true, { true }) { prepared ->
            attempts += prepared
            if (prepared) throw SecurityException("Revoked after prepare")
        })
        assertEquals(listOf(true, false), attempts)
    }

    @Test fun `unrelated security errors and failed fallback are not swallowed`() {
        for ((prepared, revoked) in listOf(true to false, false to true, true to true)) {
            var attempts = 0
            val original = SecurityException("Policy failure")
            val caught = runCatching {
                acknowledgeVpnForeground(prepared, { revoked }) { attempts++; throw original }
            }.exceptionOrNull()
            assertSame(original, caught)
            assertEquals(if (prepared && revoked) 2 else 1, attempts)
        }
    }
}

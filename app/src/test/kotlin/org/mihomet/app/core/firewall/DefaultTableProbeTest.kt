package org.mihomet.app.core.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultTableProbeTest {
    @Test
    fun `policy rules skip tables without a usable default and preserve rule priority`() {
        val rules = """
            0: from all lookup local
            10000: from all fwmark 0xc0000/0xd0000 lookup system_net
            31000: from all fwmark 0x0/0x10000 lookup rmnet_data0
        """.trimIndent()

        assertEquals(
            "rmnet_data0",
            DefaultTableProbe.select(
                policyRules = rules,
                mainRoutes = "default dev wlan0",
                tableRoutes = mapOf(
                    "system_net" to "unreachable default",
                    "rmnet_data0" to "default dev rmnet_data0"
                )
            )
        )
    }

    @Test
    fun `main default route selects the main routing table`() {
        val routes = """
            192.168.1.0/24 dev wlan0 proto kernel scope link
            default via 192.168.1.1 dev wlan0 proto static metric 10
        """.trimIndent()

        assertEquals("main", DefaultTableProbe.fromMainRoutes(routes))
    }

    @Test
    fun `missing or loopback default route is not accepted`() {
        assertNull(DefaultTableProbe.fromMainRoutes("10.0.0.0/8 dev rmnet_data0"))
        assertNull(DefaultTableProbe.fromMainRoutes("default dev lo"))
        assertNull(DefaultTableProbe.select("", ""))
    }

    @Test
    fun `policy rule falls back to main when its table has no usable default`() {
        val rules = "100: from all lookup cellular"
        assertEquals(
            "main",
            DefaultTableProbe.select(
                policyRules = rules,
                mainRoutes = "default via 10.0.0.1 dev wlan0",
                tableRoutes = mapOf("cellular" to "default dev lo")
            )
        )
    }

    @Test
    fun `rejected route types never become a shell table lookup`() {
        val rules = """
            10: from all lookup unreachable
            20: from all lookup blackhole
            30: from all lookup prohibit
            40: from all lookup throw
        """.trimIndent()
        assertNull(DefaultTableProbe.fromPolicyRules(rules))
    }

    @Test
    fun `routing table names are restricted before shell command interpolation`() {
        assertTrue(DefaultTableProbe.isSafeTable("rmnet_data0"))
        assertTrue(DefaultTableProbe.isSafeTable("1050"))
        assertTrue(DefaultTableProbe.isSafeInterface("rmnet_data0"))
        assertFalse(DefaultTableProbe.isSafeInterface("wlan0; id"))
        assertFalse(DefaultTableProbe.isSafeTable("wlan0; id"))
        assertFalse(DefaultTableProbe.isSafeTable("$(id)"))
        assertFalse(DefaultTableProbe.isSafeTable("local"))
        assertFalse(DefaultTableProbe.isSafeTable("default"))
    }
    @Test
    fun `preferred interface selects matching policy table over stale network`() {
        val rules = """
            10000: from all lookup wlan0
            11000: from all lookup rmnet_data0
        """.trimIndent()

        assertEquals(
            "rmnet_data0",
            DefaultTableProbe.select(
                policyRules = rules,
                mainRoutes = "default dev wlan0",
                tableRoutes = mapOf(
                    "wlan0" to "default dev wlan0",
                    "rmnet_data0" to "default dev rmnet_data0"
                ),
                preferredInterface = "rmnet_data0"
            )
        )
    }

    @Test
    fun `preferred interface rejects a default route from another network`() {
        assertNull(
            DefaultTableProbe.fromMainRoutes(
                "default via 192.168.1.1 dev wlan0",
                preferredInterface = "rmnet_data0"
            )
        )
        assertTrue(
            DefaultTableProbe.containsUsableDefaultRoute(
                "default dev rmnet_data0",
                preferredInterface = "rmnet_data0"
            )
        )
    }

}

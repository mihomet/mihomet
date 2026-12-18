package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Test
import org.mihomet.app.core.config.primaryProxyGroupName

class PrimaryProxyGroupTest {
    @Test(timeout = 2000) fun `shared DAG is bounded by vertices and edges rather than the number of paths`() {
        val groups = (0 until 36).map { index ->
            group("g$index", listOfNotNull(if (index + 1 < 36) "g${index + 1}" else "node",
                "g${index + 2}".takeIf { index + 2 < 36 }))
        } + group("helper", listOf("REJECT", "DIRECT"))
        assertEquals("g0", primaryProxyGroupName(config(groups)))
    }

    @Test(timeout = 2000) fun `deep chains do not consume the thread stack`() {
        val groups = (0 until 12000).map { index ->
            group("deep$index", listOf(if (index + 1 < 12000) "deep${index + 1}" else "node"))
        } + group("helper", listOf("REJECT", "DIRECT"))
        assertEquals("deep0", primaryProxyGroupName(config(groups)))
    }

    @Test fun `cycles terminate and distinct leaves determine the root with stable ties`() {
        val groups = listOf(group("root", listOf("loop", "node")), group("loop", listOf("root", "node")),
            group("other", listOf("node")), group("outer", listOf("root")))
        assertEquals("other", primaryProxyGroupName(config(groups)))
        assertEquals("outer", primaryProxyGroupName(config(groups.reversed())))
        assertEquals("root", primaryProxyGroupName(config(groups) + ("rules" to listOf("MATCH,root"))))
    }

    @Test fun `shared duplicate paths do not outscore a root with more distinct leaves`() {
        val groups = listOf(group("duplicates", listOf("a", "b", "a", "b")),
            group("a", listOf("node")), group("b", listOf("node")),
            group("two", listOf("node", "second")), group("helper", listOf("REJECT", "DIRECT")))
        assertEquals("two", primaryProxyGroupName(config(groups) + ("proxies" to listOf(mapOf("name" to "node"), mapOf("name" to "second")))))
    }

    private fun group(name: String, members: List<String>): Map<String, Any> =
        mapOf("name" to name, "type" to "select", "proxies" to members)

    private fun config(groups: List<Map<String, Any>>): Map<String, Any> =
        mapOf("proxy-groups" to groups, "proxies" to listOf(mapOf("name" to "node")))
}

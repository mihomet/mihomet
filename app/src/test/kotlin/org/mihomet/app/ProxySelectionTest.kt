package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.core.resolveSelectedProxyName
import org.mihomet.app.data.api.ProxyGroupOrNode

class ProxySelectionTest {
    @Test fun `nested persisted node resolves to the live balancer choice`() {
        val proxies = mapOf(
            "PROXY" to ProxyGroupOrNode(name = "PROXY", type = "Selector", now = "SUBSCRIPTION-AUTO", all = listOf("SUBSCRIPTION-AUTO", "standalone")),
            "SUBSCRIPTION-AUTO" to ProxyGroupOrNode(name = "SUBSCRIPTION-AUTO", type = "URLTest", now = "tier-2", all = listOf("tier-1", "tier-2")),
            "tier-2" to ProxyGroupOrNode(name = "tier-2", type = "VLESS")
        )

        assertEquals("tier-2", resolveSelectedProxyName(proxies, "PROXY", "tier-1"))
        assertTrue(org.mihomet.app.core.proxyTreeContains(proxies, "PROXY", "tier-1"))
    }

    @Test fun `live root choice wins over a stale persisted direct member`() {
        val proxies = mapOf(
            "PROXY" to ProxyGroupOrNode(name = "PROXY", type = "Selector", now = "standalone", all = listOf("SUBSCRIPTION-AUTO", "standalone")),
            "SUBSCRIPTION-AUTO" to ProxyGroupOrNode(name = "SUBSCRIPTION-AUTO", type = "URLTest", now = "tier-2", all = listOf("tier-1", "tier-2")),
            "standalone" to ProxyGroupOrNode(name = "standalone", type = "VLESS")
        )

        assertEquals("standalone", resolveSelectedProxyName(proxies, "PROXY", "SUBSCRIPTION-AUTO"))
        assertEquals("standalone", resolveSelectedProxyName(proxies, "PROXY", "standalone"))
    }
    @Test fun `persisted choice remains a fallback when live now is absent or invalid`() {
        for (now in listOf(null, "missing")) {
            val proxies = mapOf("main" to ProxyGroupOrNode(name = "main", type = "Selector", now = now, all = listOf("one", "two")))
            assertEquals("two", resolveSelectedProxyName(proxies, "main", "two"))
            assertEquals("one", resolveSelectedProxyName(proxies, "main", "missing"))
        }
    }

}

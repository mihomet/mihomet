package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.ui.screens.proxies.ProxyGroupUiModel
import org.mihomet.app.ui.screens.proxies.serverSelectionPath
import org.mihomet.app.ui.screens.proxies.automaticGroupsToReset
import org.mihomet.app.ui.screens.proxies.automaticGroupLeafNames
import org.mihomet.app.ui.screens.proxies.proxyGroupContains
import org.mihomet.app.ui.screens.proxies.hiddenAutomaticGroupLeaves

class ServerSelectionPathTest {
    @Test fun `hidden nested selectors remain selectable`() {
        val groups = listOf(
            ProxyGroupUiModel("PROXY", "select", nodeNames = listOf("TIER")),
            ProxyGroupUiModel("TIER", "select", nodeNames = listOf("one", "two"))
        )
        assertEquals(listOf("PROXY" to "TIER", "TIER" to "two"), serverSelectionPath(groups, "PROXY", "two"))
    }

    @Test fun `subscription automatic choice is selected as a group`() {
        val groups = listOf(
            ProxyGroupUiModel("main", "select", nodeNames = listOf("Service auto", "one")),
            ProxyGroupUiModel("Service auto", "url-test", nodeNames = listOf("one", "two"))
        )
        assertEquals(listOf("main" to "Service auto"), serverSelectionPath(groups, "main", "Service auto"))
        assertNull(serverSelectionPath(groups, "main", "invented auto"))
    }

    @Test fun `preferred selector is retained when a node belongs to multiple groups`() {
        val groups = listOf(
            ProxyGroupUiModel("first", "select", nodeNames = listOf("one")),
            ProxyGroupUiModel("second", "select", nodeNames = listOf("one"))
        )
        assertEquals(listOf("second" to "one"), serverSelectionPath(groups, "second", "one"))
    }

    @Test fun `cycles do not prevent selecting another existing branch`() {
        val groups = listOf(
            ProxyGroupUiModel("main", "select", nodeNames = listOf("loop", "tier")),
            ProxyGroupUiModel("loop", "select", nodeNames = listOf("main")),
            ProxyGroupUiModel("tier", "select", nodeNames = listOf("one"))
        )
        assertEquals(listOf("main" to "tier", "tier" to "one"), serverSelectionPath(groups, "main", "one"))
        assertNull(serverSelectionPath(groups, "main", "missing"))
    }

    @Test fun `automatic group leaves cannot be manually pinned`() {
        val groups = listOf(
            ProxyGroupUiModel("main", "select", nodeNames = listOf("pool")),
            ProxyGroupUiModel("pool", "url-test", nodeNames = listOf("one", "two"))
        )
        assertEquals(listOf("main" to "pool"), serverSelectionPath(groups, "main", "pool"))
        assertNull(serverSelectionPath(groups, "main", "one"))
    }

    @Test fun `load balance pool is selectable but its algorithm is not rewritten`() {
        val groups = listOf(
            ProxyGroupUiModel("main", "select", nodeNames = listOf("pool")),
            ProxyGroupUiModel("pool", "load-balance", nodeNames = listOf("one", "two"))
        )
        assertEquals(listOf("main" to "pool"), serverSelectionPath(groups, "main", "pool"))
        assertNull(serverSelectionPath(groups, "main", "one"))
    }

    @Test fun `standalone subscription automatic group can be restored`() {
        val groups = listOf(ProxyGroupUiModel("Service auto", "url-test", nodeNames = listOf("one", "two")))
        assertEquals(emptyList<Pair<String, String>>(), serverSelectionPath(groups, "Service auto", "Service auto"))
        assertEquals(listOf("Service auto"), automaticGroupsToReset(groups, "Service auto"))
    }

    @Test fun `automatic restoration clears nested pins only within selected pool`() {
        val groups = listOf(
            ProxyGroupUiModel("Service auto", "fallback", nodeNames = listOf("child", "one")),
            ProxyGroupUiModel("child", "url-test", nodeNames = listOf("Service auto", "two")),
            ProxyGroupUiModel("other", "url-test", nodeNames = listOf("one"))
        )
        assertEquals(listOf("child", "Service auto"), automaticGroupsToReset(groups, "Service auto"))
        assertTrue(automaticGroupsToReset(groups, "not in subscription").isEmpty())
    }

    @Test fun `automatic group leaves are hidden unless the root also offers them directly`() {
        val groups = listOf(
            ProxyGroupUiModel("PROXY", "select", nodeNames = listOf("SUBSCRIPTION-AUTO", "tier-2", "standalone")),
            ProxyGroupUiModel("SUBSCRIPTION-AUTO", "url-test", nodeNames = listOf("tier-1", "tier-2"))
        )
        assertEquals(setOf("tier-1", "tier-2"), automaticGroupLeafNames(groups, "SUBSCRIPTION-AUTO"))
        assertEquals(setOf("tier-1"), hiddenAutomaticGroupLeaves(groups, "PROXY"))
        assertTrue(proxyGroupContains(groups, "PROXY", "tier-2"))
    }
}

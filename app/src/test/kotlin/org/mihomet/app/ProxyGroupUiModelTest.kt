package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.ui.screens.proxies.ProxyGroupUiModel
import org.mihomet.app.ui.screens.proxies.canSelect
import org.mihomet.app.ui.screens.proxies.selectionPath

class ProxyGroupUiModelTest {
    @Test
    fun `server can be selected only through a group Mihomo can manually switch`() {
        val selectableTypes = listOf("select", "selector", "url-test", "fallback")
        selectableTypes.forEach { type ->
            assertTrue(ProxyGroupUiModel("group", type, nodeNames = listOf("node")).canSelect("node"))
        }
        assertFalse(ProxyGroupUiModel("group", "load-balance", nodeNames = listOf("node")).canSelect("node"))
        assertFalse(ProxyGroupUiModel("group", "select", nodeNames = listOf("other")).canSelect("node"))
    }
    @Test fun `selecting a nested node updates the full selector path`() {
        val groups = listOf(
            ProxyGroupUiModel("main", "select", nodeNames = listOf("direct", "region")),
            ProxyGroupUiModel("region", "select", nodeNames = listOf("one", "two"))
        )
        assertEquals(listOf("main" to "region", "region" to "two"), groups.selectionPath("two", "main"))
        assertNull(groups.selectionPath("missing", "main"))
    }

    @Test fun `cycles and load balancing groups are not manually rewritten`() {
        val groups = listOf(
            ProxyGroupUiModel("main", "select", nodeNames = listOf("cycle", "pool")),
            ProxyGroupUiModel("cycle", "select", nodeNames = listOf("main")),
            ProxyGroupUiModel("pool", "load-balance", nodeNames = listOf("node"))
        )
        assertNull(groups.selectionPath("node", "main"))
    }

    @Test fun `global mode selects a load balanced node without rewriting the source groups`() {
        val groups = listOf(
            ProxyGroupUiModel("main", "select", nodeNames = listOf("pool")),
            ProxyGroupUiModel("pool", "load-balance", nodeNames = listOf("one", "two"))
        )
        assertNull(groups.selectionPath("two", "main", ProxyMode.RULE))
        assertEquals(listOf("GLOBAL" to "two"), groups.selectionPath("two", "main", ProxyMode.GLOBAL))
    }

}

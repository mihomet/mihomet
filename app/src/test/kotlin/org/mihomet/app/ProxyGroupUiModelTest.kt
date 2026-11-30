package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.ui.screens.proxies.ProxyGroupUiModel
import org.mihomet.app.ui.screens.proxies.canSelect
import org.mihomet.app.ui.screens.proxies.selectionPath
import org.mihomet.app.ui.screens.proxies.automaticChoices
import org.mihomet.app.ui.screens.proxies.automaticGroupsToReset
import org.mihomet.app.ui.screens.proxies.proxyGroupsForUi
import org.mihomet.app.ui.screens.proxies.selectedTarget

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


    private val nodes = """
        proxies:
        - {name: one, type: socks5, server: one.example, port: 1080}
        - {name: two, type: socks5, server: two.example, port: 1080}
    """.trimIndent()

    @Test fun `app AUTO is visible and matches the runtime default for a group-less profile`() {
        val groups = proxyGroupsForUi(nodes, AppSettings())
        assertEquals(listOf(CoreConstants.AUTO_GROUP_NAME), groups.automaticChoices().map { it.name })
        assertEquals(CoreConstants.AUTO_GROUP_NAME, groups.selectedTarget("PROXY"))
        assertEquals(listOf("PROXY" to CoreConstants.AUTO_GROUP_NAME), groups.selectionPath(CoreConstants.AUTO_GROUP_NAME, "PROXY"))
        assertEquals(listOf("one", "two"), groups.single { it.name == CoreConstants.AUTO_GROUP_NAME }.nodeNames)
    }

    @Test fun `disabled or excluded AUTO is not offered`() {
        assertTrue(proxyGroupsForUi(nodes, AppSettings(autoBalancerEnabled = false)).automaticChoices().isEmpty())
        assertTrue(proxyGroupsForUi(nodes, AppSettings(autoBalancerExcludes = "two")).automaticChoices().isEmpty())
    }

    private fun fallbackGroups(node: String = "one") = listOf(
        ProxyGroupUiModel("main", "select", "region", listOf("region")),
        ProxyGroupUiModel("region", "select", "safe", listOf("safe", "one", "two")),
        ProxyGroupUiModel("fast", "url-test", node, listOf("one", "two")),
        ProxyGroupUiModel("safe", "fallback", "fast", listOf("fast", "DIRECT"))
    )

    @Test fun `nested fallback offers one automatic choice with a full selection path`() {
        val groups = fallbackGroups()
        assertEquals(listOf("safe"), groups.automaticChoices().map { it.name })
        assertEquals(listOf("main" to "region", "region" to "safe"), groups.selectionPath("safe", "main"))
        assertEquals(listOf("fast", "safe"), groups.automaticGroupsToReset("safe"))
        assertTrue(groups.automaticGroupsToReset("one").isEmpty())
    }

    @Test fun `automatic selection remains highlighted when its live server changes`() {
        for (node in listOf("one", "two")) {
            assertEquals("safe", fallbackGroups(node).selectedTarget("main"))
        }
    }

    @Test fun `a manually pinned server remains distinct from automatic selection`() {
        val groups = fallbackGroups().map {
            when (it.name) {
                "safe" -> it.copy(fixedNode = "fast")
                "fast" -> it.copy(selectedNode = "two", fixedNode = "two")
                else -> it
            }
        }
        assertEquals("two", groups.selectedTarget("main"))
    }

    @Test fun `stand-alone automatic group can be re-enabled without a parent selector`() {
        val groups = listOf(ProxyGroupUiModel("fast", "url-test", "one", listOf("one", "two")))
        assertEquals(emptyList<Pair<String, String>>(), groups.selectionPath("fast", "fast"))
        assertEquals(listOf("fast"), groups.automaticGroupsToReset("fast"))
        assertEquals("fast", groups.selectedTarget("fast"))
    }

    @Test fun `GLOBAL automatic choice follows GLOBAL rather than the panel selector`() {
        val groups = fallbackGroups().map {
            if (it.name == "main") it.copy(selectedNode = "one", nodeNames = it.nodeNames + "one") else it
        } + ProxyGroupUiModel("GLOBAL", "select", "safe", listOf("one", "safe"))
        assertEquals(listOf("GLOBAL" to "safe"), groups.selectionPath("safe", "main", ProxyMode.GLOBAL))
        assertEquals("safe", groups.selectedTarget("GLOBAL"))
        assertEquals("one", groups.selectedTarget("main"))
    }

    @Test fun `load balance is selectable as a group but is never manually reset`() {
        val groups = listOf(
            ProxyGroupUiModel("main", "select", "pool", listOf("pool")),
            ProxyGroupUiModel("pool", "load-balance", nodeNames = listOf("one", "two"))
        )
        assertEquals(listOf("pool"), groups.automaticChoices().map { it.name })
        assertEquals(listOf("main" to "pool"), groups.selectionPath("pool", "main"))
        assertEquals("pool", groups.selectedTarget("main"))
        assertTrue(groups.automaticGroupsToReset("pool").isEmpty())
    }

    @Test fun `group traversal stays bounded on a cycle`() {
        val groups = listOf(
            ProxyGroupUiModel("a", "fallback", "b", listOf("b"), "b"),
            ProxyGroupUiModel("b", "url-test", "a", listOf("a"), "a")
        )
        assertEquals("previous", groups.selectedTarget("a", "previous"))
        assertEquals(listOf("b", "a"), groups.automaticGroupsToReset("a"))
    }

    @Test fun `converted Xray leastLoad and fallback remain one selectable automatic choice`() {
        val source = """{
          "remarks":"Service choice",
          "outbounds":[
            {"tag":"node-1","protocol":"socks","settings":{"servers":[{"address":"one.example","port":1080}]}},
            {"tag":"node-2","protocol":"socks","settings":{"servers":[{"address":"two.example","port":1080}]}},
            {"tag":"direct","protocol":"freedom"}
          ],
          "routing":{"balancers":[{"tag":"auto","selector":["node-"],"fallbackTag":"direct","strategy":{"type":"leastLoad"}}]}
        }"""
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
        val groups = proxyGroupsForUi(outcome.yaml, AppSettings())
        val automatic = groups.automaticChoices().single()
        assertEquals("fallback", automatic.type)
        assertEquals(listOf("PROXY" to automatic.name), groups.selectionPath(automatic.name, "PROXY"))
        assertEquals(2, groups.automaticGroupsToReset(automatic.name).size)
        assertEquals(2, outcome.report!!.importedNodes)
    }

    @Test fun `profile group overrides are reflected in automatic choices`() {
        val groups = proxyGroupsForUi(nodes, AppSettings(), """
            proxy-groups:
            - {name: configured, type: fallback, proxies: [one, two], url: 'https://example.com', interval: 300}
        """.trimIndent())
        assertEquals(listOf("configured"), groups.automaticChoices().map { it.name })
    }
}

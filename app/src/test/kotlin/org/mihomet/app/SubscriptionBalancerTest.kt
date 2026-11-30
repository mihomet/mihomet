package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.ui.screens.proxies.automaticChoices
import org.mihomet.app.ui.screens.proxies.proxyGroupsForUi
import org.yaml.snakeyaml.Yaml

class SubscriptionBalancerTest {
    private val nodes = """
        proxies:
        - {name: one, type: socks5, server: one.example, port: 1080}
        - {name: two, type: socks5, server: two.example, port: 1080}
    """.trimIndent()

    private fun groups(profile: String): List<Map<*, *>> {
        val runtime = ConfigGenerator.generateRuntimeConfig(profile, AppSettings())
        val parsed = Yaml().load<Map<String, Any>>(runtime)
        return (parsed["proxy-groups"] as List<*>).filterIsInstance<Map<*, *>>()
    }

    @Test fun `node-only profile gets a manual selector without an automatic group`() {
        val group = groups(nodes).single()
        assertEquals("select", group["type"])
        assertEquals(listOf("one", "two"), group["proxies"])
        assertTrue(proxyGroupsForUi(nodes, AppSettings()).automaticChoices().isEmpty())
    }

    @Test fun `source selector members and default are not extended or reordered`() {
        val profile = "$nodes\n" + """
            proxy-groups:
            - {name: Panel, type: select, proxies: [two, one]}
        """.trimIndent()
        val group = groups(profile).single()
        assertEquals("Panel", group["name"])
        assertEquals(listOf("two", "one"), group["proxies"])
        assertTrue(proxyGroupsForUi(profile, AppSettings()).automaticChoices().isEmpty())
    }

    @Test fun `native subscription automatic groups retain names members and probe settings`() {
        for (type in listOf("url-test", "fallback", "load-balance")) {
            val profile = "$nodes\n" + """
                proxy-groups:
                - {name: Provider choice, type: $type, proxies: [two, one], url: 'https://example.com/check', interval: 90}
            """.trimIndent()
            val group = groups(profile).single()
            assertEquals("Provider choice", group["name"])
            assertEquals(type, group["type"])
            assertEquals(listOf("two", "one"), group["proxies"])
            assertEquals("https://example.com/check", group["url"])
            assertEquals(90, group["interval"])
            assertEquals(listOf("Provider choice"), proxyGroupsForUi(profile, AppSettings()).automaticChoices().map { it.name })
        }
    }

    @Test fun `a source group named AUTO is retained rather than filtered by its name`() {
        val profile = "$nodes\n" + """
            proxy-groups:
            - {name: AUTO, type: url-test, proxies: [two, one], url: 'https://example.com', interval: 300}
        """.trimIndent()
        assertEquals(listOf("AUTO"), proxyGroupsForUi(profile, AppSettings()).automaticChoices().map { it.name })
        assertEquals(listOf("two", "one"), groups(profile).single()["proxies"])
    }

    @Test fun `a real node called AUTO does not become an automatic group`() {
        val profile = nodes.replace("name: one", "name: AUTO")
        assertTrue(proxyGroupsForUi(profile, AppSettings()).automaticChoices().isEmpty())
        assertEquals(listOf("AUTO", "two"), groups(profile).single()["proxies"])
    }

    @Test fun `URI and Xray subscriptions without balancers remain manual`() {
        val sources = listOf(
            "trojan://first@one.example:443#one\ntrojan://second@two.example:443#two",
            """{"outbounds":[
              {"tag":"one","protocol":"socks","settings":{"servers":[{"address":"one.example","port":1080}]}},
              {"tag":"two","protocol":"socks","settings":{"servers":[{"address":"two.example","port":1080}]}}
            ]}"""
        )
        for (source in sources) {
            val result = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
            assertFalse(result.yaml.isBlank())
            assertTrue(proxyGroupsForUi(result.yaml, AppSettings()).automaticChoices().isEmpty())
            assertTrue(groups(result.yaml).all { it["type"] == "select" })
        }
    }
}

package org.mihomet.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.CoreManager
import org.mihomet.app.ui.screens.proxies.ProxyGroupUiModel
import org.mihomet.app.ui.screens.proxies.automaticGroupsToReset
import java.net.InetAddress

@RunWith(AndroidJUnit4::class)
class CoreProbeInstrumentedTest {
    @Test
    fun temporaryCoreCanReachLoopbackWithoutRootOrAnActiveVpn() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(204))
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        try {
            val result = CoreManager(context).runTemporaryCoreProbe("rules: ['MATCH,DIRECT']") {
                it.testNodeDelay("DIRECT", "http://127.0.0.1:${server.port}/probe", 3000).getOrThrow()
            }
            assertTrue(
                "Unprivileged probe failed: error=${result.exceptionOrNull()?.javaClass?.simpleName}, " +
                    "delay=${result.getOrNull()}, requests=${server.requestCount}",
                result.getOrThrow() >= 0
            )
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun returningToSubscriptionAutoReleasesNestedManualPins() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = MockWebServer().apply {
            dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setResponseCode(204)
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        val groups = listOf(
            ProxyGroupUiModel("main", "select", nodeNames = listOf("safe", "DIRECT")),
            ProxyGroupUiModel("safe", "fallback", nodeNames = listOf("fast", "DIRECT")),
            ProxyGroupUiModel("fast", "url-test", nodeNames = listOf("DIRECT", "REJECT"))
        )
        val yaml = """
            proxy-groups:
            - {name: main, type: select, proxies: [safe, DIRECT]}
            - {name: fast, type: url-test, proxies: [DIRECT, REJECT], url: 'http://127.0.0.1:${server.port}/probe', interval: 300}
            - {name: safe, type: fallback, proxies: [fast, DIRECT], url: 'http://127.0.0.1:${server.port}/probe', interval: 300}
            rules: ['MATCH,main']
        """.trimIndent()
        try {
            CoreManager(context).runTemporaryCoreProbe(yaml) { client ->
                client.selectProxyNode("fast", "DIRECT").getOrThrow()
                client.selectProxyNode("safe", "fast").getOrThrow()
                val pinned = client.getProxies().getOrThrow().proxies
                assertEquals("DIRECT", pinned.getValue("fast").fixed)
                assertEquals("fast", pinned.getValue("safe").fixed)
                automaticGroupsToReset(groups, "safe").forEach { client.resetProxySelection(it).getOrThrow() }
                client.selectProxyNode("main", "safe").getOrThrow()
                val automatic = client.getProxies().getOrThrow().proxies
                assertEquals("", automatic.getValue("fast").fixed)
                assertEquals("", automatic.getValue("safe").fixed)
                assertEquals("safe", automatic.getValue("main").now)
            }.getOrThrow()
        } finally {
            server.shutdown()
        }
    }

}

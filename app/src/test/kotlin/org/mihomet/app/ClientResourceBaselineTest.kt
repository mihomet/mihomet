package org.mihomet.app

import com.sun.management.OperatingSystemMXBean
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.core.network.NodePingTester
import org.mihomet.app.core.network.PingProtocol
import org.mihomet.app.core.network.ProxyNodeInfo
import org.mihomet.app.data.api.AppLogBuffer
import org.mihomet.app.data.api.LogEntry
import org.mihomet.app.data.subs.SubscriptionRepository
import org.mihomet.app.data.subs.ProfileValidation
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger

/** A bounded host baseline of real production paths, never a phone battery/thermal estimate. */
class ClientResourceBaselineTest {
    @Test fun `record corpus log buffer and local node test resource bounds`() = runBlocking {
        val samples = linkedMapOf<String, JsonElement>()
        val cpu = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
        suspend fun measure(name: String, block: suspend () -> JsonObject) {
            val startWall = System.nanoTime()
            val startCpu = cpu.processCpuTime
            val counters = block()
            samples[name] = JsonObject(counters + mapOf(
                "wallMs" to JsonPrimitive((System.nanoTime() - startWall) / 1_000_000),
                "processCpuMs" to JsonPrimitive((cpu.processCpuTime - startCpu) / 1_000_000)
            ))
        }
        try {
            measure("logBurst") {
                AppLogBuffer.clear()
                val payload = "x".repeat(16384)
                repeat(10000) { AppLogBuffer.add(LogEntry("info", payload)) }
                val snapshot = AppLogBuffer.snapshot.value
                assertEquals(10000L, snapshot.totalCount)
                assertEquals(1000, snapshot.entries.size)
                val characters = snapshot.entries.sumOf { it.payload.length }
                assertEquals(4096 * 1000, characters)
                buildJsonObject {
                    put("received", snapshot.totalCount)
                    put("retainedEntries", snapshot.entries.size)
                    put("retainedPayloadCharacters", characters)
                    put("payloadUtf16UpperBytes", characters.toLong() * 2)
                }
            }
            measure("panelConversion") {
                val fixtures = File("src/test/resources/panels").walkTopDown().filter {
                    it.isFile && it.name.startsWith("subscription") && !it.name.endsWith(".info.json") && it.length() > 0
                }.sortedBy { it.path }.toList()
                assertEquals(33, fixtures.size)
                val reports = fixtures.map { requireNotNull(UniversalConfigConverter.convertToMihomoYamlWithOutcome(it.readText()).report) }
                assertTrue(reports.all { it.sourceNodes == it.importedNodes + it.duplicateNodes + it.skippedNodes })
                buildJsonObject { put("fixtures", reports.size); put("sourceNodes", reports.sumOf { it.sourceNodes }) }
            }
            measure("subscriptionStreamAndConvert") {
                val body = buildString {
                    append("proxies:\n")
                    repeat(512) { index ->
                        append("  - {name: fixture-$index, type: socks5, server: 127.0.0.1, port: ${10000 + index}}\n")
                    }
                }
                val server = MockWebServer().apply {
                    enqueue(MockResponse().setChunkedBody(body, 1024))
                    start()
                }
                val client = HttpClient(OkHttp)
                try {
                    val text = client.prepareGet(server.url("/fixture-subscription").toString()).execute { response ->
                        SubscriptionRepository.readBodyWithLimit(response.bodyAsChannel(), SubscriptionRepository.MAX_SUBSCRIPTION_BYTES, "fixture too large")
                    }
                    val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(text)
                    assertEquals(body, text)
                    assertEquals(512, outcome.report?.importedNodes)
                    assertTrue(ProfileValidation.isValid(outcome.yaml))
                    assertEquals(1, server.requestCount)
                    buildJsonObject {
                        put("nodes", 512)
                        put("requests", server.requestCount)
                        put("sourceBytes", body.toByteArray().size)
                        put("convertedBytes", outcome.yaml.toByteArray().size)
                        put("downloadCapBytes", SubscriptionRepository.MAX_SUBSCRIPTION_BYTES)
                    }
                } finally {
                    client.close()
                    server.shutdown()
                }
            }
            measure("localHttpNodeTest") {
                val active = AtomicInteger()
                val peak = AtomicInteger()
                val server = MockWebServer().apply {
                    dispatcher = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val current = active.incrementAndGet()
                            peak.updateAndGet { previous -> maxOf(previous, current) }
                            try { Thread.sleep(50) } finally { active.decrementAndGet() }
                            return MockResponse().setResponseCode(204)
                        }
                    }
                    start()
                }
                try {
                    val nodes = (1..24).map { ProxyNodeInfo("local-$it", "socks5", "127.0.0.1", server.port) }
                    val results = NodePingTester.testAllNodes(nodes, PingProtocol.HTTP_GET)
                    assertEquals(24, results.size)
                    assertEquals(24, server.requestCount)
                    assertTrue(results.values.all { it > 0 })
                    assertTrue("Probe fan-out exceeded the production semaphore", peak.get() in 2..8)
                    buildJsonObject { put("nodes", results.size); put("requests", server.requestCount); put("peakInFlight", peak.get()) }
                } finally { server.shutdown() }
            }
            val output = File("build/reports/client-quality/host-resources.json").apply { parentFile?.mkdirs() }
            output.writeText(Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), buildJsonObject {
                put("environment", "JDK 21 JVM; loopback HTTP only; timings vary with JIT and host load")
                put("samples", JsonObject(samples))
            }))
        } finally { AppLogBuffer.clear() }
    }
}

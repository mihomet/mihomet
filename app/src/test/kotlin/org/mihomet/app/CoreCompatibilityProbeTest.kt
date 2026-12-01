package org.mihomet.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.update.CoreCompatibilityProbe
import org.mihomet.app.data.api.MihomoApiClient
import java.io.Closeable
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class CoreCompatibilityProbeTest {
    @Test
    fun `compatible controller completes authenticated REST loopback and traffic checks`() = withController { controller ->
        controller.verify()

        assertEquals(
            listOf(
                "GET /version", "GET /proxies", "GET /configs", "GET /proxies", "PUT /proxies/$GROUP",
                "GET /proxies", "PATCH /configs", "GET /connections", "DELETE /connections",
                "GET /memory", "GET /proxies/$GROUP/delay", "GET /traffic"
            ),
            controller.routes
        )
        controller.requests.forEach { assertEquals("Bearer $SECRET", it.getHeader("Authorization")) }
        assertEquals("DIRECT", controller.requestJson("PUT /proxies/$GROUP")["name"]?.jsonPrimitive?.content)
        assertEquals("rule", controller.requestJson("PATCH /configs")["mode"]?.jsonPrimitive?.content)
        val delayRequest = controller.requests.single { it.route() == "GET /proxies/$GROUP/delay" }
        assertEquals(
            CoreConstants.COMPATIBILITY_LOOPBACK_TIMEOUT_MS.toString(),
            delayRequest.requestUrl?.queryParameter("timeout")
        )
        assertEquals(listOf(204), controller.loopbackStatuses)
        val url = checkNotNull(controller.delayUrl.get())
        assertEquals(HOST, url.host)
        assertTrue(url.path.matches(Regex("/[a-f0-9]+")))
        assertEquals("websocket", controller.requests.last().getHeader("Upgrade")?.lowercase())
        assertTrue(controller.trafficFrameSent)
        assertLoopbackClosed(url)
    }

    @Test
    fun `v prefix in controller version matches signed core release tag`() =
        withController(StubController(version = "v$VERSION")) { it.verify() }

    @Test
    fun `different version fails before any controller state is changed`() =
        withController(StubController(version = "1.19.32")) { controller ->
            controller.assertRejected("version differs")
            assertEquals(listOf("GET /version"), controller.routes)
        }

    @Test
    fun `temporarily unavailable version endpoint is retried before checking contracts`() {
        var attempts = 0
        withController(StubController(intercept = { request ->
            if (request.route() == "GET /version" && attempts++ == 0) httpError() else null
        })) { controller ->
            controller.verify()
            assertEquals(2, controller.routes.count { it == "GET /version" })
            assertTrue(controller.trafficFrameSent)
        }
    }

    @Test
    fun `early version waits for two empty proxy maps before selecting a proxy`() {
        var proxyRequests = 0
        withController(StubController(intercept = { request ->
            if (request.route() == "GET /proxies" && ++proxyRequests <= 2) json("""{"proxies":{}}""") else null
        })) { controller ->
            controller.verify()

            assertEquals(
                listOf(
                    "GET /version", "GET /proxies", "GET /proxies", "GET /proxies",
                    "GET /configs", "GET /proxies"
                ),
                controller.routes.takeWhile { it != "PUT /proxies/$GROUP" }
            )
            assertEquals(1, controller.routes.count { it == "PUT /proxies/$GROUP" })
            assertEquals(5, proxyRequests)
            assertTrue(controller.trafficFrameSent)
        }
    }

    @Test
    fun `proxy map that never loads fails at the production readiness timeout`() {
        StubController(responses = mapOf("GET /proxies" to json("""{"proxies":{}}"""))).use { controller ->
            runBlocking {
                withTimeout(12_000) {
                    val started = System.nanoTime()
                    val failure = runCatching { controller.verify() }.exceptionOrNull()
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000

                    assertTrue("Expected readiness failure, got $failure", failure is IllegalStateException)
                    assertFalse("Outer timeout must not cause the rejection", failure is CancellationException)
                    assertEquals("Candidate controller did not become ready", failure?.message)
                    assertTrue(
                        "Readiness failed too early after ${elapsedMs}ms",
                        elapsedMs >= CoreConstants.COMPATIBILITY_READY_TIMEOUT_MS - 100
                    )
                    val routes = controller.routes
                    assertEquals("GET /version", routes.first())
                    assertTrue(routes.count { it == "GET /proxies" } > 1)
                    assertTrue(routes.drop(1).all { it == "GET /proxies" })
                    assertFalse(routes.contains("GET /configs"))
                    assertFalse(routes.any { it.startsWith("PUT ") })
                }
            }
        }
    }

    @Test
    fun `unavailable configs endpoint rejects candidate`() = assertApiFailure("GET /configs")

    @Test
    fun `failed selection request rejects candidate`() = assertApiFailure("PUT /proxies/$GROUP")

    @Test
    fun `failed mode update rejects candidate`() = assertApiFailure("PATCH /configs")

    @Test
    fun `unavailable connections endpoint rejects candidate`() = assertApiFailure("GET /connections")

    @Test
    fun `failed connection cleanup rejects candidate`() = assertApiFailure("DELETE /connections")

    @Test
    fun `unavailable memory endpoint rejects candidate`() = assertApiFailure("GET /memory")

    @Test
    fun `enabled TUN in probe config rejects candidate before proxy selection`() =
        withController(StubController(responses = mapOf("GET /configs" to json("""{"tun":{"enable":true}}""")))) {
            it.assertRejected("enabled TUN")
            assertEquals(listOf("GET /version", "GET /proxies", "GET /configs"), it.routes)
        }

    @Test
    fun `loaded GLOBAL without the expected selector rejects candidate`() = withController(
        StubController(responses = mapOf("GET /proxies" to json("""{"proxies":{"GLOBAL":{"type":"Selector"}}}""")))
    ) {
        it.assertRejected("client-generated selector")
        assertEquals(listOf("GET /version", "GET /proxies", "GET /configs", "GET /proxies"), it.routes)
    }

    @Test
    fun `selector with different choices rejects candidate`() = withController(
        StubController(responses = mapOf("GET /proxies" to json(
            """{"proxies":{"GLOBAL":{"type":"Selector"},"$GROUP":{"all":["DIRECT"]}}}"""
        )))
    ) {
        it.assertRejected("client-generated selector")
        assertEquals(listOf("GET /version", "GET /proxies", "GET /configs", "GET /proxies"), it.routes)
    }

    @Test
    fun `successful selection response without changed state rejects candidate`() =
        withController(StubController(applySelection = false)) {
            it.assertRejected("did not apply the proxy selection")
            assertEquals(3, it.routes.count { route -> route == "GET /proxies" })
            assertFalse(it.routes.contains("PATCH /configs"))
        }

    @Test
    fun `idle core with explicit null connections passes the complete compatibility check`() = withController(
        StubController(responses = mapOf("GET /connections" to json("""{"connections":null}""")))
    ) {
        it.verify()
        assertTrue(it.trafficFrameSent)
        assertEquals(listOf(204), it.loopbackStatuses)
    }

    @Test
    fun `incompatible connections payload is rejected by actual client model decoding`() = withController(
        StubController(responses = mapOf("GET /connections" to json("""{"connections":"not-a-list"}""")))
    ) {
        it.assertRejected()
        assertEquals("GET /connections", it.routes.last())
    }

    @Test
    fun `negative memory usage rejects candidate even with successful HTTP response`() =
        withController(StubController(responses = mapOf("GET /memory" to json("""{"inuse":-1,"oslimit":0}""")))) {
            it.assertRejected("memory response is incompatible")
            assertEquals("GET /memory", it.routes.last())
        }

    @Test
    fun `initial zero memory sample from an idle core passes the complete check`() = withController(
        StubController(responses = mapOf("GET /memory" to json("""{"inuse":0,"oslimit":0}""")))
    ) {
        it.verify()
        assertTrue(it.trafficFrameSent)
    }

    @Test
    fun `non-success delay response mapped to minus one rejects candidate`() = withController(
        StubController(responses = mapOf("GET /proxies/$GROUP/delay" to httpError()))
    ) {
        it.assertRejected()
        assertEquals("GET /proxies/$GROUP/delay", it.routes.last())
        assertLoopbackClosed(checkNotNull(it.delayUrl.get()))
    }

    @Test
    fun `negative delay rejects candidate after successful loopback exchange`() =
        withController(StubController(delayPayload = """{"delay":-1}""")) {
            it.assertRejected("loopback data-path check")
            assertEquals(listOf(204), it.loopbackStatuses)
            assertFalse(it.routes.contains("GET /traffic"))
        }

    @Test
    fun `malformed delay response rejects candidate after successful loopback exchange`() =
        withController(StubController(delayPayload = """{"delay":"not-a-number"}""")) {
            it.assertRejected()
            assertEquals(listOf(204), it.loopbackStatuses)
            assertFalse(it.routes.contains("GET /traffic"))
        }

    @Test
    fun `positive delay without making loopback request cannot pass compatibility check`() =
        withController(StubController(visitDelayUrl = false)) {
            it.assertRejected()
            assertTrue(it.loopbackStatuses.isEmpty())
            assertFalse(it.routes.contains("GET /traffic"))
            assertLoopbackClosed(checkNotNull(it.delayUrl.get()))
        }

    @Test
    fun `caller cancellation during readiness propagates without becoming compatibility failure`() = withController(
        StubController(responses = mapOf("GET /version" to MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)))
    ) {
        assertCancellation(it, it.versionRequested)
        assertEquals(listOf("GET /version"), it.routes)
    }

    @Test
    fun `caller cancellation while waiting for the proxy map propagates`() = withController(
        StubController(responses = mapOf("GET /proxies" to MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)))
    ) {
        assertCancellation(it, it.proxyMapRequested)
        assertEquals(listOf("GET /version", "GET /proxies"), it.routes)
    }

    @Test
    fun `caller cancellation while loopback waits closes listening socket`() =
        withController(StubController(visitDelayUrl = false)) {
            assertCancellation(it, it.delayRequested)
            assertLoopbackClosed(checkNotNull(it.delayUrl.get()))
            assertFalse(it.routes.contains("GET /traffic"))
        }

    @Test
    fun `caller cancellation with a connected slow-drip peer closes the socket and finishes promptly`() = withController(
        StubController(responses = mapOf("GET /proxies/$GROUP/delay" to MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)))
    ) { controller ->
        coroutineScope {
            val connected = CompletableDeferred<Unit>()
            val peer = Socket().apply { soTimeout = 1_000 }
            val probe = launch { controller.verify() }
            val drip = launch(Dispatchers.IO) {
                controller.delayRequested.await()
                val url = checkNotNull(controller.delayUrl.get())
                peer.connect(InetSocketAddress(url.host, url.port), 500)
                val output = peer.getOutputStream()
                repeat(2) {
                    output.write('H'.code)
                    output.flush()
                    delay(100)
                }
                connected.complete(Unit)
                try {
                    while (true) {
                        output.write('H'.code)
                        output.flush()
                        delay(100)
                    }
                } catch (_: IOException) {
                    // Closing the accepted socket may reset the peer connection.
                }
            }
            try {
                withTimeout(3_000) { connected.await() }
                assertTrue("Probe must still be waiting on the connected peer", probe.isActive)
                probe.cancel()
                withTimeout(2_000) {
                    probe.join()
                    val disconnected = withContext(Dispatchers.IO) {
                        try {
                            peer.getInputStream().read() == -1
                        } catch (_: SocketException) {
                            true
                        }
                    }
                    assertTrue("Cancellation must close the accepted socket", disconnected)
                }
                assertTrue(probe.isCancelled)
            } finally {
                // Unblock even the broken reader before coroutineScope waits for its children.
                peer.close()
                drip.cancel()
                probe.cancel()
            }
        }
    }

    @Test
    fun `caller cancellation while traffic waits propagates and leaves provided client usable`() =
        withController(StubController(trafficPayload = null)) {
            assertCancellation(it, it.trafficOpened)
            assertEquals(1, it.routes.count { route -> route == "GET /traffic" })
            assertFalse(it.trafficFrameSent)
            assertEquals(VERSION, it.client.getVersion().getOrThrow().version)
        }

    private fun assertApiFailure(route: String) =
        withController(StubController(responses = mapOf(route to httpError()))) {
            it.assertRejected("HTTP 503")
            assertEquals(route, it.routes.last())
            assertFalse(it.routes.contains("GET /traffic"))
        }

    private suspend fun assertCancellation(controller: StubController, reached: CompletableDeferred<Unit>) = coroutineScope {
        val observed = CompletableDeferred<CancellationException>()
        val probe = launch {
            try {
                controller.verify()
                error("Cancelled probe must not report success")
            } catch (exception: CancellationException) {
                observed.complete(exception)
                throw exception
            }
        }
        try {
            withTimeout(3_000) { reached.await() }
            probe.cancel(CancellationException("caller cancelled compatibility probe"))
            withTimeout(2_000) { probe.join() }
            assertTrue(probe.isCancelled)
            assertEquals("caller cancelled compatibility probe", observed.await().message)
        } finally {
            probe.cancel()
        }
    }

    private suspend fun StubController.verify() = CoreCompatibilityProbe.verify(client, "core-v$VERSION")

    private suspend fun StubController.assertRejected(message: String? = null) {
        val failure = runCatching { verify() }.exceptionOrNull()
        assertNotNull("Incompatible controller must be rejected", failure)
        assertFalse("Caller cancellation must not masquerade as rejection: $failure", failure is CancellationException)
        if (message != null) assertTrue("Unexpected failure: $failure", failure?.message.orEmpty().contains(message))
    }

    private fun withController(controller: StubController = StubController(), block: suspend (StubController) -> Unit) {
        controller.use { runBlocking { withTimeout(8_000) { block(it) } } }
    }

    private fun assertLoopbackClosed(url: URI) {
        assertThrows(IOException::class.java) {
            Socket().use { it.connect(InetSocketAddress(url.host, url.port), 500) }
        }
    }

    private class StubController(
        private val version: String = VERSION,
        private val applySelection: Boolean = true,
        private val visitDelayUrl: Boolean = true,
        private val delayPayload: String = """{"delay":1}""",
        private val trafficPayload: String? = """{"up":12,"down":34}""",
        private val responses: Map<String, MockResponse> = emptyMap(),
        private val intercept: (RecordedRequest) -> MockResponse? = { null }
    ) : Closeable {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val loopbackStatuses = CopyOnWriteArrayList<Int>()
        val delayUrl = AtomicReference<URI>()
        val versionRequested = CompletableDeferred<Unit>()
        val proxyMapRequested = CompletableDeferred<Unit>()
        val delayRequested = CompletableDeferred<Unit>()
        val trafficOpened = CompletableDeferred<Unit>()
        private val trafficSocket = AtomicReference<WebSocket>()
        private var selected = "REJECT"
        @Volatile var trafficFrameSent = false
            private set
        private val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = respond(request)
            }
            start(InetAddress.getByName(HOST), 0)
        }
        val client = MihomoApiClient(host = HOST, port = server.port, secret = SECRET)
        val routes get() = requests.map { it.route() }

        fun requestJson(route: String) = Json.parseToJsonElement(
            requests.single { it.route() == route }.body.clone().readUtf8()
        ).jsonObject

        private fun respond(request: RecordedRequest): MockResponse {
            requests += request
            if (request.getHeader("Authorization") != "Bearer $SECRET") return MockResponse().setResponseCode(401)
            if (request.route() == "GET /version") versionRequested.complete(Unit)
            if (request.route() == "GET /proxies") proxyMapRequested.complete(Unit)
            if (request.route() == "GET /proxies/$GROUP/delay") {
                delayUrl.set(URI(checkNotNull(request.requestUrl?.queryParameter("url"))))
                delayRequested.complete(Unit)
            }
            return intercept(request) ?: responses[request.route()] ?: when (request.route()) {
                "GET /version" -> json("""{"version":"$version","meta":true}""")
                "GET /configs" -> json("""{"tun":{"enable":false},"mode":"rule"}""")
                "GET /proxies" -> json(
                    """{"proxies":{"GLOBAL":{"name":"GLOBAL","type":"Selector","now":"$GROUP","all":["$GROUP","DIRECT"]},"$GROUP":{"name":"$GROUP","type":"Selector","now":"$selected","all":["REJECT","DIRECT"]}}}"""
                )
                "PUT /proxies/$GROUP" -> select(request)
                "PATCH /configs", "DELETE /connections" -> MockResponse().setResponseCode(204)
                "GET /connections" -> json("""{"downloadTotal":0,"uploadTotal":0,"connections":[]}""")
                "GET /memory" -> json("""{"inuse":1048576,"oslimit":0}""")
                "GET /proxies/$GROUP/delay" -> delayResponse()
                "GET /traffic" -> trafficResponse()
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun select(request: RecordedRequest): MockResponse {
            val name = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject["name"]?.jsonPrimitive?.content
            if (name != "DIRECT") return MockResponse().setResponseCode(400)
            if (applySelection) selected = name
            return MockResponse().setResponseCode(204)
        }

        private fun delayResponse(): MockResponse {
            val url = checkNotNull(delayUrl.get())
            check(url.scheme == "http" && url.host == HOST && url.port > 0 && url.rawQuery == null)
            if (visitDelayUrl) {
                val connection = url.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
                try {
                    connection.requestMethod = "HEAD"
                    connection.connectTimeout = 1_000
                    connection.readTimeout = 1_000
                    loopbackStatuses += connection.responseCode
                } finally {
                    connection.disconnect()
                }
            }
            return json(delayPayload)
        }

        private fun trafficResponse() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trafficSocket.set(webSocket)
                trafficOpened.complete(Unit)
                if (trafficPayload != null) trafficFrameSent = webSocket.send(trafficPayload)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                trafficSocket.compareAndSet(webSocket, null)
                webSocket.close(code, reason)
            }
        })

        override fun close() {
            trafficSocket.getAndSet(null)?.close(1000, "test complete")
            client.close()
            server.shutdown()
        }
    }

    private companion object {
        const val HOST = "127.0.0.1"
        const val SECRET = "compatibility-test-secret"
        const val VERSION = "1.19.33"
        const val GROUP = CoreConstants.COMPATIBILITY_PROBE_GROUP

        fun RecordedRequest.route() = "$method ${requestUrl?.encodedPath}"
        fun httpError() = MockResponse().setResponseCode(503)
        fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    }
}

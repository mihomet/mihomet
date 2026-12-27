package org.mihomet.app.data.api

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import org.mihomet.app.core.network.NodePingTester
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.serialization.kotlinx.json.json
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.Json
import java.io.Closeable

/**
 * Mihomo REST + WebSocket API client.
 *
 * Implements [Closeable]: the underlying Ktor/OkHttp engine holds sockets,
 * threads and a coroutine scope, so [MihomoApiClientProvider] closes the
 * previous instance when it swaps in a rebuilt one (external audit P2.3 —
 * the old code leaked the engine on every port/secret change).
 */
class MihomoApiClient(
    private val host: String = "127.0.0.1",
    private val port: Int = 9090,
    private val secret: String = ""
) : Closeable {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        // Mihomo emits null for empty collections (for example, connections).
        coerceInputValues = true
    }

    @Volatile
    private var closed = false

    private val httpClient = HttpClient {
        install(ContentNegotiation) {
            json(json)
        }
        install(WebSockets)
        install(io.ktor.client.plugins.HttpTimeout) {
            requestTimeoutMillis = 15000
            connectTimeoutMillis = 5000
            socketTimeoutMillis = 15000
        }
    }

    private val baseUrl = "http://$host:$port"
    private val wsUrl = "ws://$host:$port"

    private fun io.ktor.client.request.HttpRequestBuilder.applyAuth() {
        if (secret.isNotBlank()) {
            header("Authorization", "Bearer $secret")
        }
    }

    private suspend fun <T> apiCall(block: suspend () -> T): Result<T> {
        if (closed) return Result.failure(IllegalStateException("Mihomo API client is closed"))
        return try {
            Result.success(block())
        } catch (e: CancellationException) {
            // Closing this client cancels Ktor's engine job. Surface that as a
            // normal Result failure for late callers while preserving caller
            // cancellation for a live client.
            if (closed) Result.failure(e) else throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun HttpResponse.requireSuccessful(): HttpResponse {
        if (status.value !in 200..299) {
            error("Mihomo API returned HTTP ${status.value}")
        }
        return this
    }

    internal suspend fun getCapabilityReport(): Result<org.mihomet.app.core.capabilities.CoreCapabilities.Report> = apiCall {
        val response = httpClient.get("$baseUrl/version") { applyAuth() }.requireSuccessful()
        val channel = response.bodyAsChannel()
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        try {
            while (true) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n < 0) break
                if (output.size() + n > org.mihomet.app.core.capabilities.CoreCapabilities.MAX_REPORT_BYTES) {
                    org.mihomet.app.core.capabilities.CoreCapabilities.refuse(org.mihomet.app.core.AppErrorCode.CORE_DISCOVERY_INVALID)
                }
                output.write(buffer, 0, n)
            }
            org.mihomet.app.core.capabilities.CoreCapabilities.decode(output.toByteArray())
        } finally { channel.cancel(null) }
    }

    suspend fun getVersion(): Result<MihomoVersion> = apiCall {
        httpClient.get("$baseUrl/version") { applyAuth() }.requireSuccessful().body()
    }

    suspend fun getProxies(): Result<ProxiesResponse> = apiCall {
        httpClient.get("$baseUrl/proxies") { applyAuth() }.requireSuccessful().body()
    }

    /** GLOBAL is always published with the initial proxy map; /version can answer before that. */
    suspend fun hasLoadedProxyMap(): Boolean = getProxies().getOrNull()?.proxies?.containsKey("GLOBAL") == true

    suspend fun selectProxyNode(groupName: String, nodeName: String): Result<Unit> = apiCall {
        val encodedGroup = groupName.encodeURLPathPart()
        httpClient.put("$baseUrl/proxies/$encodedGroup") {
            applyAuth()
            contentType(ContentType.Application.Json)
            setBody(UpdateProxyRequest(name = nodeName))
        }.requireSuccessful()
        Unit
    }

    /** Release a manual override on an existing automatic group. */
    suspend fun resetProxySelection(groupName: String): Result<Unit> = apiCall {
        val encodedGroup = groupName.encodeURLPathPart()
        httpClient.delete("$baseUrl/proxies/$encodedGroup") { applyAuth() }.requireSuccessful()
        Unit
    }

    suspend fun testGroupDelay(
        groupName: String,
        testUrl: String = "https://www.gstatic.com/generate_204",
        timeoutMs: Int = 5000
    ): Result<Map<String, Int>> = apiCall {
        val encodedGroup = groupName.encodeURLPathPart()
        httpClient.get("$baseUrl/group/$encodedGroup/delay") {
            applyAuth()
            parameter("url", testUrl)
            parameter("timeout", timeoutMs)
        }.requireSuccessful().body()
    }

    suspend fun testNodeDelay(
        nodeName: String,
        testUrl: String = "https://www.gstatic.com/generate_204",
        timeoutMs: Int = 5000
    ): Result<Int> = requestNodeDelay(nodeName, testUrl, timeoutMs).map { it.first ?: -1 }

    // Only retry a failed built-in destination. Never substitute another site for a custom URL,
    // a missing node, bad authentication or an unavailable controller.
    internal suspend fun measureProxyDelay(nodeName: String, url: String, timeoutMs: Int, useGet: Boolean = true): Long {
        val google = "https://www.gstatic.com/generate_204"
        val cloudflare = "https://cp.cloudflare.com/generate_204"
        val primary = url.ifBlank { google }
        val fallback = when (primary) {
            google -> cloudflare
            cloudflare -> google
            else -> null
        }
        val first = requestNodeDelay(nodeName, primary, timeoutMs, useGet).getOrNull() ?: return NodePingTester.PROBE_FAILED
        val result = if (first.second in 503..504 && fallback != null) {
            requestNodeDelay(nodeName, fallback, timeoutMs, useGet).getOrNull() ?: return NodePingTester.PROBE_FAILED
        } else first
        return result.first?.takeIf { it > 0 }?.toLong()
            ?: if (result.second == 504 && first.second == 504) -1L else NodePingTester.PROBE_FAILED
    }

    private suspend fun requestNodeDelay(nodeName: String, testUrl: String, timeoutMs: Int, useGet: Boolean = false): Result<Pair<Int?, Int>> = apiCall {
        val encodedNode = nodeName.encodeURLPathPart()
        val budget = timeoutMs.coerceIn(1, Short.MAX_VALUE.toInt())
        val response = httpClient.get("$baseUrl/proxies/$encodedNode/delay") {
            applyAuth()
            parameter("url", testUrl)
            parameter("timeout", budget)
            if (useGet) parameter("method", "GET")
            timeout {
                requestTimeoutMillis = budget + 3000L
                socketTimeoutMillis = budget + 3000L
            }
        }
        val code = response.status.value
        val delay = if (code in 200..299) response.body<DelayResponse>().delay else null
        delay to code
    }

    suspend fun getConnections(): Result<ConnectionsResponse> = apiCall {
        httpClient.get("$baseUrl/connections") { applyAuth() }.requireSuccessful().body()
    }

    /** Read one sample from Mihomo's ongoing NDJSON memory stream, then close it. */
    suspend fun getMemory(): Result<MemoryInfo> = apiCall {
        httpClient.prepareGet("$baseUrl/memory") { applyAuth() }.execute { response ->
            val sample = response.requireSuccessful().bodyAsChannel().readUTF8Line(65_536)
                ?: error("Mihomo memory stream ended without a sample")
            json.decodeFromString<MemoryInfo>(sample)
        }
    }

    suspend fun closeConnection(id: String): Result<Unit> = apiCall {
        val encodedId = id.encodeURLPathPart()
        httpClient.delete("$baseUrl/connections/$encodedId") { applyAuth() }.requireSuccessful()
        Unit
    }

    suspend fun closeAllConnections(): Result<Unit> = apiCall {
        httpClient.delete("$baseUrl/connections") { applyAuth() }.requireSuccessful()
        Unit
    }

    /** Flush cached answers before apps reconnect. Existing fake IP mappings remain valid. */
    internal suspend fun resetForNetworkChange(isCurrent: () -> Boolean): Result<Unit> {
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return Result.success(Unit)
        val dns = apiCall<Unit> {
            httpClient.post("$baseUrl/cache/dns/flush") {
                applyAuth()
                // The fork also retires old observatory probes. Older cores still flush DNS.
                header("X-Mihomet-Network-Change", "1")
                timeout { requestTimeoutMillis = 2_000 }
            }.requireSuccessful()
        }
        // A slow or older controller must not prevent connection cleanup, or close a new session.
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return dns
        val connections = closeAllConnections()
        return if (connections.isFailure) connections else dns
    }

    suspend fun getConfigs(): Result<ConfigsState> = apiCall {
        httpClient.get("$baseUrl/configs") { applyAuth() }.requireSuccessful().body()
    }

    suspend fun updateMode(mode: String): Result<Unit> = apiCall {
        httpClient.patch("$baseUrl/configs") {
            applyAuth()
            contentType(ContentType.Application.Json)
            setBody(ConfigsUpdateRequest(mode = mode))
        }.requireSuccessful()
        Unit
    }

    private companion object {
        const val WS_RETRY_INITIAL_DELAY_MS = 1_000L
        const val WS_RETRY_MAX_DELAY_MS = 10_000L
    }

    /**
     * Streams decoded [Frame.Text] messages from a Mihomo WebSocket endpoint,
     * reconnecting with exponential backoff (1s → 10s) until the collector is
     * cancelled. Without this, a dropped connection silently ends the flow.
     */
    private fun <T> streamWebSocket(path: String, decode: (String) -> T): Flow<T> = flow {
        var retryDelayMs = WS_RETRY_INITIAL_DELAY_MS
        while (currentCoroutineContext().isActive && !closed) {
            try {
                httpClient.webSocket(
                    urlString = "$wsUrl$path",
                    request = { applyAuth() }
                ) {
                    while (isActive) {
                        val frame = incoming.receive()
                        if (frame is Frame.Text) {
                            emit(decode(frame.readText()))
                        }
                    }
                }
                // Session ended normally — start over with the short delay
                retryDelayMs = WS_RETRY_INITIAL_DELAY_MS
            } catch (e: ClosedReceiveChannelException) {
                // WS closed — reconnect
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Connection error or Mihomo not running yet — reconnect
            }
            currentCoroutineContext().ensureActive()
            if (closed) return@flow
            delay(retryDelayMs)
            retryDelayMs = (retryDelayMs * 2).coerceAtMost(WS_RETRY_MAX_DELAY_MS)
        }
    }.flowOn(Dispatchers.IO)

    fun streamTraffic(): Flow<TrafficSample> = streamWebSocket("/traffic") { text ->
        json.decodeFromString<TrafficSample>(text)
    }

    fun streamLogs(): Flow<LogEntry> = streamWebSocket("/logs") { text ->
        json.decodeFromString<LogEntry>(text)
    }

    fun streamMemory(): Flow<MemoryInfo> = streamWebSocket("/memory") { text ->
        json.decodeFromString<MemoryInfo>(text)
    }

    /**
     * Releases the HTTP engine (sockets, connection pool, WS scope). Idempotent
     * and safe to call while requests are in flight — Ktor cancels them.
     */
    override fun close() {
        if (closed) return
        closed = true
        runCatching { httpClient.close() }
    }
}

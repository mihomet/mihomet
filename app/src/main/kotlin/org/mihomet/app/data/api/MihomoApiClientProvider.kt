package org.mihomet.app.data.api

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.SettingsRepository
import java.util.concurrent.atomic.AtomicReference

/**
 * Holds the live [MihomoApiClient] instance and recreates it only when the
 * controller port or secret actually changes, so unrelated settings updates
 * (e.g. theme switches) never tear down active WebSocket streams.
 *
 * Resource lifecycle (external audit P2.3): every swapped-out client is
 * [closed][MihomoApiClient.close] — the Ktor/OkHttp engine owns sockets and
 * threads, so a port/secret change must not leak it. The close is scheduled
 * after a short grace period instead of running synchronously inside the
 * swap: ViewModels capture `current()` once and may still hold the previous
 * client for a streaming collection or an in-flight request; the grace delay
 * lets those finish before the engine goes away. [dispose] cancels the
 * internal scope and closes the current client for callers owning the
 * provider's whole lifetime ([android.app.Application.onTerminate]).
 */
class MihomoApiClientProvider(
    settingsFlow: Flow<AppSettings>
) {
    constructor(settingsRepository: SettingsRepository) : this(settingsRepository.settingsFlow)

    private data class ClientKey(val port: Int, val secret: String)

    /** Grace period before a swapped-out client's engine is released. */
    private companion object {
        const val CLIENT_CLOSE_GRACE_MS = 30_000L
        const val FIRST_SETTINGS_TIMEOUT_MS = 5_000L
    }

    private val _clientFlow = MutableStateFlow(
        MihomoApiClient(
            host = CoreConstants.DEFAULT_CONTROLLER_HOST,
            port = CoreConstants.DEFAULT_CONTROLLER_PORT,
            secret = ""
        )
    )
    val clientFlow: StateFlow<MihomoApiClient> = _clientFlow.asStateFlow()

    private val lastKey = AtomicReference(ClientKey(CoreConstants.DEFAULT_CONTROLLER_PORT, ""))
    private val keyLock = Any()
    private var runtimeKey: ClientKey? = null
    private var latestSettingsKey = ClientKey(CoreConstants.DEFAULT_CONTROLLER_PORT, "")
    private val retiredClients = mutableSetOf<MihomoApiClient>()

    /** Handle for the settings collector + scheduled closes; cancelled by [dispose]. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val firstSettingsSnapshot = CompletableDeferred<Unit>()

    @Volatile
    private var disposed = false

    init {
        scope.launch {
            settingsFlow.collect { settings ->
                onSettingsChanged(settings)
                firstSettingsSnapshot.complete(Unit)
            }
        }
    }

    fun current(): MihomoApiClient = _clientFlow.value

    /**
     * Waits briefly for the first DataStore snapshot before a backend probe uses
     * the controller. This prevents startup from probing the temporary 9090/
     * empty-secret client while the real port and secret are still loading.
     */
    suspend fun awaitCurrent(): MihomoApiClient {
        withTimeoutOrNull(FIRST_SETTINGS_TIMEOUT_MS) {
            firstSettingsSnapshot.await()
        }
        return current()
    }

    internal fun bindRuntime(port: Int, secret: String) {
        require(secret.isNotBlank())
        synchronized(keyLock) {
            runtimeKey = ClientKey(port, secret)
            swapClient(requireNotNull(runtimeKey))
        }
    }

    internal fun clearRuntime() {
        synchronized(keyLock) { runtimeKey = null; swapClient(latestSettingsKey) }
    }

    private fun onSettingsChanged(settings: AppSettings) {
        synchronized(keyLock) {
            latestSettingsKey = ClientKey(settings.controllerPort, settings.controllerSecret)
            swapClient(runtimeKey ?: latestSettingsKey)
        }
    }

    private fun swapClient(newKey: ClientKey) {
        synchronized(keyLock) {
            if (disposed) return
            if (newKey != lastKey.get()) {
                lastKey.set(newKey)
                val oldClient = _clientFlow.value
                val newClient = MihomoApiClient(
                    host = CoreConstants.DEFAULT_CONTROLLER_HOST,
                    port = newKey.port,
                    secret = newKey.secret
                )
                retiredClients.add(oldClient)
                _clientFlow.value = newClient
                // Release the previous engine after the grace period (see class
                // KDoc): callers that captured the old reference get a window to
                // finish; the close itself is idempotent and failure-tolerant.
                scope.launch {
                    delay(CLIENT_CLOSE_GRACE_MS)
                    synchronized(keyLock) {
                        if (retiredClients.remove(oldClient)) runCatching { oldClient.close() }
                    }
                }
            }
        }
    }

    /**
     * Stops the settings collector and pending grace closes, then closes the
     * current and retired clients. The provider must not be used afterwards. Wired from
     * [android.app.Application.onTerminate] — the last-resort lifecycle hook
     * (not called on real devices in normal operation, but the correct place
     * to release process-singleton resources).
     */
    fun dispose() {
        val clients = synchronized(keyLock) {
            if (disposed) return
            disposed = true
            (retiredClients + _clientFlow.value).also { retiredClients.clear() }
        }
        scope.cancel()
        clients.forEach { runCatching { it.close() } }
    }
}

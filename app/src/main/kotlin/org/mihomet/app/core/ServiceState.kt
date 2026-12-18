package org.mihomet.app.core

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RunningService {
    NONE,
    VPN,
    ROOT
}

enum class ConnectionPhase {
    DISCONNECTED, CONNECTING, CONNECTED, DISCONNECTING;

    val isTransitioning: Boolean
        get() = this == CONNECTING || this == DISCONNECTING
}

object ServiceState {
    private val stateLock = Any()

    @Volatile
    private var preferences: SharedPreferences? = null

    @Volatile
    private var contentResolver: ContentResolver? = null

    private val _runningService = MutableStateFlow(RunningService.NONE)
    val runningService = _runningService.asStateFlow()

    private var sessionGeneration = 0L
    internal data class ReadySession(val service: RunningService, val generation: Long)

    private val _routeOwners = MutableStateFlow<Pair<ReadySession, Map<String, Int>>?>(null)
    internal val routeOwners = _routeOwners.asStateFlow()

    private fun bindRouteOwners(owners: Map<String, Int>) {
        _routeOwners.value = if (owners.isEmpty()) null else checkNotNull(readySession()) to owners
    }

    internal fun readySession(): ReadySession? = synchronized(stateLock) {
        if (_connectionPhase.value == ConnectionPhase.CONNECTED) ReadySession(_runningService.value, sessionGeneration) else null
    }

    internal fun setStoppingIfReady(expected: ReadySession): Boolean = synchronized(stateLock) {
        if (readySession() != expected) return false
        setStopping(expected.service)
        true
    }

    private var transitionService = RunningService.NONE
    private val _connectionPhase = MutableStateFlow(ConnectionPhase.DISCONNECTED)
    val connectionPhase = _connectionPhase.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning = _isRunning.asStateFlow()

    /** Monotonic elapsed-realtime timestamp, valid only during the current boot. */
    private val _connectionStartTime = MutableStateFlow<Long?>(null)
    val connectionStartTime = _connectionStartTime.asStateFlow()

    /** Initialize the small durable session marker before either service can report state. */
    fun initialize(context: Context) {
        val appContext = context.applicationContext
        preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        contentResolver = appContext.contentResolver
    }

    val connectionService: RunningService
        get() = synchronized(stateLock) {
            _runningService.value.takeIf { it != RunningService.NONE } ?: transitionService
        }

    /** Admission is shared by service handlers; a foreign owner must finish stopping first. */
    fun setStarting(service: RunningService): Boolean {
        require(service != RunningService.NONE)
        synchronized(stateLock) {
            if (_runningService.value != RunningService.NONE && _runningService.value != service) return false
            if (transitionService != RunningService.NONE && transitionService != service) return false
            if (_connectionPhase.value == ConnectionPhase.DISCONNECTING) return false
            if (_runningService.value == service && _connectionPhase.value == ConnectionPhase.CONNECTED) return false
            transitionService = service
            _connectionPhase.value = ConnectionPhase.CONNECTING
            return true
        }
    }

    /** Keep ownership and session time while a watchdog waits for readiness again. */
    fun setReconnecting(service: RunningService) {
        require(service != RunningService.NONE)
        synchronized(stateLock) {
            if (_runningService.value != service || _connectionPhase.value == ConnectionPhase.DISCONNECTING) return
            transitionService = service
            _isRunning.value = false
            _connectionPhase.value = ConnectionPhase.CONNECTING
        }
    }

    fun setStopping(service: RunningService) {
        require(service != RunningService.NONE)
        synchronized(stateLock) {
            if (_runningService.value != RunningService.NONE && _runningService.value != service) return
            if (transitionService != RunningService.NONE && transitionService != service) return
            transitionService = service
            _connectionPhase.value = ConnectionPhase.DISCONNECTING
        }
    }

    /** Adopt a surviving ROOT daemon only while no start or stop owns the process. */
    internal fun adoptRootIfDisconnected(owners: Map<String, Int> = emptyMap()): Boolean = synchronized(stateLock) {
        if (_connectionPhase.value != ConnectionPhase.DISCONNECTED || connectionService != RunningService.NONE) return false
        setRunning(RunningService.ROOT)
        bindRouteOwners(owners)
        true
    }

    /** Readiness cannot revive an already cancelled or replaced session. */
    fun setReady(service: RunningService, owners: Map<String, Int>? = null): Boolean = synchronized(stateLock) {
        if (service == RunningService.NONE || connectionService != service ||
            _connectionPhase.value == ConnectionPhase.DISCONNECTING) return false
        setRunning(service)
        if (owners != null) bindRouteOwners(owners)
        true
    }

    fun setRunning(service: RunningService) {
        android.util.Log.d("MihometVpn", "ServiceState.setRunning(service=$service)")
        synchronized(stateLock) {
            if (service == RunningService.NONE) {
                clearRunningState()
                return
            }

            val nowElapsed = SystemClock.elapsedRealtime().coerceAtLeast(1L)
            val currentBootCount = readBootCount()
            val prefs = preferences
            val storedService = prefs?.getString(KEY_SERVICE, null)
            val storedStartElapsed = prefs?.getLong(KEY_START_ELAPSED, 0L)?.takeIf { it > 0L }
            val storedBootCount = prefs?.getInt(KEY_BOOT_COUNT, -1)?.takeIf { it >= 0 }
            val startTime = resolveConnectionStartElapsed(
                currentService = _runningService.value,
                requestedService = service,
                currentStartTime = _connectionStartTime.value,
                persistedService = storedService,
                persistedStartElapsed = storedStartElapsed,
                persistedBootCount = storedBootCount,
                currentBootCount = currentBootCount,
                nowElapsed = nowElapsed
            )

            if (_runningService.value != service || _connectionStartTime.value == null) {
                _routeOwners.value = null
                sessionGeneration++
            }
            _runningService.value = service
            _isRunning.value = true
            _connectionStartTime.value = startTime
            transitionService = RunningService.NONE
            _connectionPhase.value = ConnectionPhase.CONNECTED

            val edit = prefs?.edit()
                ?.putString(KEY_SERVICE, service.name)
                ?.putLong(KEY_START_ELAPSED, startTime)
            if (currentBootCount != null) {
                edit?.putInt(KEY_BOOT_COUNT, currentBootCount)
            } else {
                edit?.remove(KEY_BOOT_COUNT)
            }
            edit?.apply()
        }
    }

    fun stopService(service: RunningService) {
        android.util.Log.d("MihometVpn", "ServiceState.stopService(service=$service, current=${_runningService.value})")
        synchronized(stateLock) {
            if (_runningService.value == service || transitionService == service || service == RunningService.NONE) {
                clearRunningState()
            }
        }
    }

    private fun clearRunningState() {
        _routeOwners.value = null
        sessionGeneration++
        _runningService.value = RunningService.NONE
        _isRunning.value = false
        _connectionStartTime.value = null
        transitionService = RunningService.NONE
        _connectionPhase.value = ConnectionPhase.DISCONNECTED
        preferences?.edit()
            ?.remove(KEY_SERVICE)
            ?.remove(KEY_START_ELAPSED)
            ?.remove(KEY_BOOT_COUNT)
            ?.apply()
    }

    private fun readBootCount(): Int? = runCatching {
        contentResolver?.let { Settings.Global.getInt(it, Settings.Global.BOOT_COUNT, -1) }
            ?.takeIf { it >= 0 }
    }.getOrNull()

    /** A monotonic timestamp is reusable only when Android confirms the same boot. */
    internal fun resolveConnectionStartElapsed(
        currentService: RunningService,
        requestedService: RunningService,
        currentStartTime: Long?,
        persistedService: String?,
        persistedStartElapsed: Long?,
        persistedBootCount: Int?,
        currentBootCount: Int?,
        nowElapsed: Long
    ): Long {
        if (currentService == requestedService && currentStartTime != null) return currentStartTime

        val previousService = persistedService?.let { name ->
            runCatching { RunningService.valueOf(name) }.getOrNull()
        }
        if (currentService != RunningService.NONE || previousService != requestedService) return nowElapsed

        return persistedStartElapsed?.takeIf { start ->
            persistedBootCount != null && persistedBootCount == currentBootCount &&
                start in 1L..nowElapsed
        } ?: nowElapsed
    }

    private const val PREFS_NAME = "connection_session"
    private const val KEY_SERVICE = "service"
    private const val KEY_START_ELAPSED = "start_elapsed"
    private const val KEY_BOOT_COUNT = "boot_count"

    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val s = totalSec % 60
        val m = (totalSec / 60) % 60
        val h = totalSec / 3600
        return if (h > 0) {
            String.format(java.util.Locale.ROOT, "%02d:%02d:%02d", h, m, s)
        } else {
            String.format(java.util.Locale.ROOT, "%02d:%02d", m, s)
        }
    }
}

package org.mihomet.app.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RunningService {
    NONE,
    VPN,
    ROOT
}

object ServiceState {
    private val stateLock = Any()
    @Volatile
    private var preferences: SharedPreferences? = null

    private val _runningService = MutableStateFlow(RunningService.NONE)
    val runningService = _runningService.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning = _isRunning.asStateFlow()

    private val _connectionStartTime = MutableStateFlow<Long?>(null)
    val connectionStartTime = _connectionStartTime.asStateFlow()

    /** Initialize the small durable session marker before either service can report state. */
    fun initialize(context: Context) {
        preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun setRunning(service: RunningService) {
        android.util.Log.d("MihometVpn", "ServiceState.setRunning(service=$service)")
        synchronized(stateLock) {
            if (service == RunningService.NONE) {
                clearRunningState()
                return
            }

            val prefs = preferences
            val storedService = prefs?.getString(KEY_SERVICE, null)
            val storedStart = prefs?.getLong(KEY_START_TIME, 0L)?.takeIf { it > 0L }
            val startTime = resolveConnectionStartTime(
                currentService = _runningService.value,
                requestedService = service,
                currentStartTime = _connectionStartTime.value,
                persistedService = storedService,
                persistedStartTime = storedStart,
                now = System.currentTimeMillis()
            )

            _runningService.value = service
            _isRunning.value = true
            _connectionStartTime.value = startTime
            prefs?.edit()
                ?.putString(KEY_SERVICE, service.name)
                ?.putLong(KEY_START_TIME, startTime)
                ?.apply()
        }
    }

    fun stopService(service: RunningService) {
        android.util.Log.d("MihometVpn", "ServiceState.stopService(service=$service, current=${_runningService.value})")
        synchronized(stateLock) {
            if (_runningService.value == service || service == RunningService.NONE) {
                clearRunningState()
            }
        }
    }

    private fun clearRunningState() {
        _runningService.value = RunningService.NONE
        _isRunning.value = false
        _connectionStartTime.value = null
        preferences?.edit()
            ?.remove(KEY_SERVICE)
            ?.remove(KEY_START_TIME)
            ?.apply()
    }

    internal fun resolveConnectionStartTime(
        currentService: RunningService,
        requestedService: RunningService,
        currentStartTime: Long?,
        persistedService: String?,
        persistedStartTime: Long?,
        now: Long
    ): Long {
        if (currentService == requestedService && currentStartTime != null) return currentStartTime

        val previousService = persistedService?.let { name ->
            runCatching { RunningService.valueOf(name) }.getOrNull()
        }
        return persistedStartTime
            ?.takeIf { currentService == RunningService.NONE && previousService == requestedService && it > 0L }
            ?: now
    }

    private const val PREFS_NAME = "connection_session"
    private const val KEY_SERVICE = "service"
    private const val KEY_START_TIME = "start_time"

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

package org.mihomet.app.core.vpn

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.mihomet.app.data.api.MihomoApiClientProvider

/**
 * Readiness gate for the spawned core process: the controller port may already
 * be bound while the core is still booting, and a spawned process alone proves
 * nothing — only a `/configs` answer WITH `tun` enabled means the core (TUN fd
 * handed over, API up) is actually usable. Until then the UI must NOT show
 * "connected".
 *
 * Extracted verbatim from [MihometVpnService] — pure move, no behavior change.
 */
class CoreReadinessProbe(private val apiClientProvider: MihomoApiClientProvider) {

    companion object {
        /** Total budget for the core REST API readiness gate after the process spawns. */
        const val TIMEOUT_MS = 15_000L

        /** Per-probe cap so a hanging /configs call cannot stretch the readiness budget. */
        const val PROBE_TIMEOUT_MS = 2_000L

        /** Interval between core REST API readiness probes. */
        const val INTERVAL_MS = 500L
    }

    /**
     * Polls the core REST API (`GET /configs` + TUN flag) until it answers, the
     * caller reports an abort via [isAborted], the core process goes away, or
     * [TIMEOUT_MS] elapses. Called with the start mutex held, so the watchdog
     * restart path cannot race a readiness probe.
     */
    suspend fun await(proc: Process, isAborted: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (!isAborted() && proc.isAlive) {
            if (isReady()) return true
            if (SystemClock.elapsedRealtime() >= deadline) break
            delay(INTERVAL_MS)
        }
        return false
    }

    /** One bounded readiness probe for watchdog stability checks. */
    suspend fun isReady(): Boolean = try {
        withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            val configs = apiClientProvider.awaitCurrent().getConfigs().getOrNull()
            configs != null && configs.tunEnabled
        } ?: false
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}

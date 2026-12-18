package org.mihomet.app.core

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.mihomet.app.core.root.RootTProxyService
import org.mihomet.app.core.vpn.MihometVpnService
import kotlin.coroutines.coroutineContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The target service keeps its admitted executable and settings until readiness. */
internal class ModeHandoff private constructor(
    private val target: RunningService,
    private val previous: ServiceState.ReadySession?
) {
    val ownsState: Boolean get() = previous == null

    /** Called inside executable ownership, after post-override admission and -t. */
    suspend fun claim(context: Context, stopping: () -> Boolean): Boolean = claim(stopping) { previous ->
        requestStop(previous) { id ->
            when (previous.service) {
                RunningService.VPN -> MihometVpnService.stopForHandoff(context, id)
                RunningService.ROOT -> RootTProxyService.stopForHandoff(context, id)
                RunningService.NONE -> error("No active session")
            }
        }
    }

    internal suspend fun claim(stopping: () -> Boolean, stop: suspend (ServiceState.ReadySession) -> Boolean): Boolean {
        coroutineContext.ensureActive()
        if (stopping()) return false
        if (previous != null) {
            if (ServiceState.readySession() != previous) return false
            if (withTimeoutOrNull(10_000L) { stop(previous) } != true) return false
            coroutineContext.ensureActive()
            if (stopping() || ServiceState.connectionService != RunningService.NONE) return false
        }
        return !stopping() && ServiceState.setStarting(target)
    }

    internal class StopRequest(val expected: ServiceState.ReadySession) {
        val completion = CompletableDeferred<Boolean>()
    }

    companion object {
        private val pendingStops = ConcurrentHashMap<String, StopRequest>()
        const val EXTRA_HANDOFF_STOP = "org.mihomet.app.extra.HANDOFF_STOP"

        internal suspend fun requestStop(expected: ServiceState.ReadySession, dispatch: (String) -> Unit): Boolean {
            val id = UUID.randomUUID().toString()
            val request = StopRequest(expected)
            pendingStops[id] = request
            try {
                dispatch(id)
                return request.completion.await()
            } finally { pendingStops.remove(id) }
        }

        /** Validate in the receiving handler, where a queued STOP can finally affect its owner. */
        fun acceptStop(id: String?, service: RunningService): StopRequest? {
            val request = id?.let { pendingStops.remove(it) } ?: return null
            if (request.expected.service != service || !ServiceState.setStoppingIfReady(request.expected)) {
                request.completion.complete(false)
                return null
            }
            return request
        }

        const val EXTRA_ALLOW_HANDOFF = "org.mihomet.app.extra.ALLOW_MODE_HANDOFF"

        fun prepare(target: RunningService, allowHandoff: Boolean): ModeHandoff? {
            val previous = ServiceState.runningService.value
            if (previous != RunningService.NONE && previous != target) {
                val snapshot = ServiceState.readySession() ?: return null
                if (!allowHandoff || snapshot.service != previous) return null
                return ModeHandoff(target, snapshot)
            }
            if (!ServiceState.setStarting(target)) return null
            return ModeHandoff(target, null)
        }
    }
}

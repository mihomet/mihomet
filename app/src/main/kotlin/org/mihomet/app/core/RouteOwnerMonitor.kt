package org.mihomet.app.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.mihomet.app.core.root.RootTProxyService
import org.mihomet.app.core.vpn.MihometVpnService
import org.mihomet.app.data.preferences.ProfileRoutes

/** A removed package's numeric UID can be reused while the tunnel is still active. */
internal object RouteOwnerMonitor {
    fun start(context: Context, scope: CoroutineScope) = scope.launch {
        val packages = ProfileRoutes(context)
        combine(ServiceState.routeOwners, ServiceState.connectionPhase) { binding, phase ->
            binding.takeIf { phase == ConnectionPhase.CONNECTED }
        }.collectLatest { binding ->
            if (binding == null) return@collectLatest
            val (session, owners) = binding
            callbackFlow<String?> {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val name = intent.data?.schemeSpecificPart ?: return
                        // An update temporarily removes the package. Verify its final installed UID.
                        if (intent.action == Intent.ACTION_PACKAGE_REMOVED && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
                        if (name in owners) trySend(name)
                    }
                }
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addDataScheme("package")
                }
                ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                // Recheck after registration, including sessions adopted after the UI process died.
                trySend(null)
                awaitClose { context.unregisterReceiver(receiver) }
            }.first { name ->
                if (name == null) owners.any { (pkg, uid) -> packages.packageUid(pkg) != uid }
                else packages.packageUid(name) != owners[name]
            }
            // The receiving service rejects the stop if another session won the race.
            if (ServiceState.readySession() != session) return@collectLatest
            try {
                ModeHandoff.requestStop(session) { id ->
                    when (session.service) {
                        RunningService.VPN -> MihometVpnService.stopForHandoff(context, id)
                        RunningService.ROOT -> RootTProxyService.stopForHandoff(context, id)
                        RunningService.NONE -> error("Missing route owner")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                android.util.Log.w("Mihomet", "Android refused a route-owner stop request")
            }
        }
    }
}

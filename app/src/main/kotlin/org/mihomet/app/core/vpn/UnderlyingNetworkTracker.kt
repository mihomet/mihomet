package org.mihomet.app.core.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mihomet.app.core.network.PhysicalNetworkState
import org.mihomet.app.data.api.MihomoApiClientProvider

/**
 * Observes Android's best physical network and closes stale connections only
 * when that selection changes, not when its capabilities are refreshed.
 */
class UnderlyingNetworkTracker(
    private val service: android.net.VpnService,
    private val scope: CoroutineScope,
    private val apiClientProvider: MihomoApiClientProvider,
    private val isStopping: () -> Boolean = { false }
) {

    private data class NetworkChange(
        val registration: Long,
        val sequence: Long
    )

    private val stateLock = Any()
    private val updateMutex = Mutex()
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var isRegistering = false
    private var registrationGeneration = 0L
    private var changeSequence = 0L
    private var physicalNetworkState = PhysicalNetworkState<Network>()

    fun register() {
        val registration = synchronized(stateLock) {
            if (networkCallback != null || isRegistering) return
            isRegistering = true
            registrationGeneration++
            changeSequence = 0L
            physicalNetworkState = PhysicalNetworkState()
            registrationGeneration
        }
        var callbackRegistered = false
        var registeredCallback: ConnectivityManager.NetworkCallback? = null
        try {
            val cm = service.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val abortedBeforeCallback = synchronized(stateLock) {
                if (registrationGeneration != registration || !isRegistering) {
                    true
                } else {
                    connectivityManager = cm
                    false
                }
            }
            if (abortedBeforeCallback) return

            fun publishNetworkChange(network: Network, available: Boolean) {
                val change = synchronized(stateLock) {
                    if (registrationGeneration != registration || networkCallback == null) return
                    val changed = if (available) {
                        physicalNetworkState.available(network)
                    } else {
                        physicalNetworkState.lost(network)
                    }
                    if (!changed) return
                    changeSequence++
                    NetworkChange(registration, changeSequence)
                }
                android.util.Log.d("MihometVpn", "Physical upstream changed: $network, available=$available")
                scheduleUpdate(change)
            }

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = publishNetworkChange(network, available = true)

                override fun onLost(network: Network) = publishNetworkChange(network, available = false)
            }
            registeredCallback = callback

            // Hold the state lock across platform registration so a concurrent
            // unregister cannot run after the generation check but before registration.
            val abortedDuringCallback = synchronized(stateLock) {
                if (registrationGeneration != registration || !isRegistering) {
                    true
                } else {
                    val request = NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build()
                    // Observe the system's best match, not every background mobile/Wi-Fi network.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        cm.registerBestMatchingNetworkCallback(request, callback, Handler(Looper.getMainLooper()))
                    } else {
                        // Older Android has no passive best-match API; keep the upstream requested while VPN runs.
                        cm.requestNetwork(request, callback)
                    }
                    callbackRegistered = true
                    networkCallback = callback
                    isRegistering = false
                    false
                }
            }
            if (abortedDuringCallback) return

            // A null list tells Android to track the actual system-selected
            // underlying network; the VPN-visible activeNetwork can be the VPN itself.
            runCatching { service.setUnderlyingNetworks(null) }
                .onFailure {
                    android.util.Log.w("MihometVpn", "Could not defer underlying network selection to Android", it)
                }
        } catch (e: Exception) {
            val (cm, callbackToUnregister) = synchronized(stateLock) {
                val state = connectivityManager to (if (callbackRegistered) registeredCallback else networkCallback)
                if (registrationGeneration == registration) {
                    registrationGeneration++
                    isRegistering = false
                    networkCallback = null
                    connectivityManager = null
                }
                state
            }
            runCatching { callbackToUnregister?.let { cm?.unregisterNetworkCallback(it) } }
            android.util.Log.w("MihometVpn", "Failed to register network callback: ${e.message}")
        }
    }

    fun unregister() {
        val (cm, callback) = synchronized(stateLock) {
            registrationGeneration++
            changeSequence++
            val state = connectivityManager to networkCallback
            networkCallback = null
            isRegistering = false
            connectivityManager = null
            state
        }
        runCatching { callback?.let { cm?.unregisterNetworkCallback(it) } }
    }

    private fun scheduleUpdate(change: NetworkChange) {
        scope.launch {
            updateMutex.withLock {
                if (!isCurrent(change)) return@withLock
                try {
                    val client = apiClientProvider.awaitCurrent()
                    client.resetForNetworkChange {
                        isCurrent(change) && apiClientProvider.current() === client
                    }.onFailure {
                        android.util.Log.d("MihometVpn", "Network reset failed: ${it.message}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.d("MihometVpn", "Network reset failed: ${e.message}")
                }
            }
        }
    }

    private fun isCurrent(change: NetworkChange): Boolean = synchronized(stateLock) {
        !isStopping() && registrationGeneration == change.registration &&
            changeSequence == change.sequence &&
            networkCallback != null
    }
}

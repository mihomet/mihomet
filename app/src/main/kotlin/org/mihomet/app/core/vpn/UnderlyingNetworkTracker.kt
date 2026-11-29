package org.mihomet.app.core.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mihomet.app.data.api.MihomoApiClientProvider

/**
 * Lets Android select the VPN's underlying default network and closes stale
 * core connections when physical network state changes.
 */
class UnderlyingNetworkTracker(
    private val service: android.net.VpnService,
    private val scope: CoroutineScope,
    private val apiClientProvider: MihomoApiClientProvider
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

    fun register() {
        val registration = synchronized(stateLock) {
            if (networkCallback != null || isRegistering) return
            isRegistering = true
            registrationGeneration++
            changeSequence = 0L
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

            fun publishNetworkChange() {
                val change = synchronized(stateLock) {
                    if (registrationGeneration != registration || networkCallback == null) return
                    changeSequence++
                    NetworkChange(registration, changeSequence)
                }
                scheduleUpdate(change)
            }

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = publishNetworkChange()

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                    publishNetworkChange()

                override fun onLost(network: Network) = publishNetworkChange()
            }
            registeredCallback = callback

            // Hold the state lock across platform registration so a concurrent
            // unregister cannot run after the generation check but before registration.
            val abortedDuringCallback = synchronized(stateLock) {
                if (registrationGeneration != registration || !isRegistering) {
                    true
                } else {
                    cm.registerNetworkCallback(
                        NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            .build(),
                        callback
                    )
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
                    apiClientProvider.awaitCurrent().closeAllConnections()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.d("MihometVpn", "Connection flush after network change failed: ${e.message}")
                }
            }
        }
    }

    private fun isCurrent(change: NetworkChange): Boolean = synchronized(stateLock) {
        registrationGeneration == change.registration &&
            changeSequence == change.sequence &&
            networkCallback != null
    }
}

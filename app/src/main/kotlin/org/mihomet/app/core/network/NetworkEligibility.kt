package org.mihomet.app.core.network

import android.net.Network
import android.net.NetworkCapabilities

/**
 * A usable upstream for the proxy must be an Internet-capable non-VPN network.
 * Keeping this predicate separate makes callback filtering identical in VPN and
 * root modes and prevents either service from selecting its own tunnel.
 */
internal object NetworkEligibility {
    fun isUsable(capabilities: NetworkCapabilities?): Boolean = isUsable(
        hasInternet = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
        isNotVpn = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
    )

    internal fun isUsable(hasInternet: Boolean, isNotVpn: Boolean): Boolean =
        hasInternet && isNotVpn

    /**
     * Selects only Android's actual active network when it is in the usable
     * physical-network set. A stable but arbitrary fallback can pin root-mode
     * traffic to a secondary Wi-Fi/cellular network.
     */
    fun choose(
        activeNetwork: Network?,
        candidates: Map<Network, NetworkCapabilities>
    ): Network? {
        val usable = candidates.filterValues(::isUsable).keys
        return chooseActive(activeNetwork, usable)
    }

    internal fun <T> chooseActive(activeNetwork: T?, usableNetworks: Set<T>): T? =
        activeNetwork?.takeIf(usableNetworks::contains)
}

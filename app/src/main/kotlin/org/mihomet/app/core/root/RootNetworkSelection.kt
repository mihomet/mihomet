package org.mihomet.app.core.root

/**
 * Stable routing-relevant snapshot of Android LinkProperties.
 * Ignores volatile fields (tcpBufferSizes, MTU, route/address lifetimes, domains)
 * so LTE/5G signal/buffer updates do not kill live connections or wipe observatory samples.
 */
internal data class RootLinkFingerprint(
    val interfaceName: String?,
    val stackedInterfaces: List<String>,
    val addresses: Set<String>,
    val routes: Set<String>,
    val dnsServers: Set<String>
) {
    fun candidateInterfaces(): List<String> =
        (listOfNotNull(interfaceName) + stackedInterfaces).distinct()
}

/** One registration, serialized by the network tracker lock. Each publication owns a distinct token. */
internal class RootNetworkSelection<N : Any, L : Any> {
    class Change<N : Any>(val network: N?)

    private var current: Change<N>? = null
    private var resetDone = false
    private var resetLink: L? = null

    fun publish(network: N?, refresh: L? = null): Change<N>? {
        val unchanged = current != null && current?.network == network
        if (unchanged && refresh == null) return null
        // Invalidate at publication, even if the worker for B never runs before A returns.
        if (!unchanged || refresh != resetLink) resetDone = false
        return Change(network).also { current = it }
    }

    fun isCurrent(change: Change<N>): Boolean = current === change

    fun needsReset(change: Change<N>, link: L?): Boolean {
        if (!isCurrent(change)) return false
        if (link != resetLink) resetDone = false
        return !resetDone
    }

    fun markReset(change: Change<N>, link: L?) {
        if (!isCurrent(change)) return
        resetLink = link
        resetDone = true
    }
}

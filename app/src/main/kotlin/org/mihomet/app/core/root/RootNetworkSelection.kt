package org.mihomet.app.core.root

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

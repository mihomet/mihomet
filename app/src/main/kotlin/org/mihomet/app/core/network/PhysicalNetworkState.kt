package org.mihomet.app.core.network

/** Connection resets follow changes of the selected upstream, never its capability updates. */
internal class PhysicalNetworkState<T : Any> {
    private var selected: T? = null
    private var hasConnected = false

    fun available(network: T): Boolean {
        if (selected == network) return false
        selected = network
        val changed = hasConnected
        hasConnected = true
        return changed
    }

    fun lost(network: T): Boolean {
        if (selected != network) return false
        selected = null
        return true
    }
}

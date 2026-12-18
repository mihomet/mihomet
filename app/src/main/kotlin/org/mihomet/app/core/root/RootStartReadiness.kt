package org.mihomet.app.core.root

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Boot networking can take longer than an ordinary foreground connection. */
internal suspend fun awaitRootNetworkInterface(
    isBootStart: Boolean,
    isStopping: () -> Boolean,
    resolveInterface: () -> String?
): String? = withTimeoutOrNull(if (isBootStart) 60_000L else 8_000L) {
    while (!isStopping()) {
        resolveInterface()?.takeIf { it.isNotBlank() }?.let { return@withTimeoutOrNull it }
        delay(250L)
    }
    null
}

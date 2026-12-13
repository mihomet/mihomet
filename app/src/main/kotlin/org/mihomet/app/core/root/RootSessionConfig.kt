package org.mihomet.app.core.root

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.data.preferences.AppSettings

internal data class RootDaemonRestart(val settings: AppSettings, val yaml: String)

/** The settings that established this session's listeners and firewall rules. */
internal class RootSessionConfig private constructor(
    val settings: AppSettings
) {
    val binding = TProxyBinding(settings.tproxyPort, settings.ipv6Enabled)

    fun restart(savedYaml: String): RootDaemonRestart {
        // Preferences may change while the installed firewall still belongs to this session.
        val restartSettings = settings.copy(controllerSecret = CoreConstants.generateRandomHexSecret())
        // The saved runtime already contains these prepended rules; do not add them on every crash.
        val yaml = ConfigGenerator.generateRuntimeConfig(savedYaml, restartSettings.copy(userDirectDomains = emptySet()))
        return RootDaemonRestart(restartSettings, yaml)
    }

    /** Both restart callers keep their executable lease through replacement and authenticated readiness. */
    suspend fun restartIfAdmitted(
        savedYaml: String,
        admit: suspend (String) -> Unit,
        stillOwned: () -> Boolean,
        replace: suspend (RootDaemonRestart) -> Unit
    ) {
        val candidate = restart(savedYaml)
        admit(candidate.yaml)
        currentCoroutineContext().ensureActive()
        if (stillOwned()) replace(candidate)
    }

    companion object {
        suspend fun capture(preferences: Flow<AppSettings>): RootSessionConfig = RootSessionConfig(
            preferences.first().copy(controllerSecret = CoreConstants.generateRandomHexSecret())
        )
    }
}

package org.mihomet.app.core.root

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
    fun restart(savedYaml: String): RootDaemonRestart {
        // Preferences may change while the installed firewall still belongs to this session.
        val restartSettings = settings.copy(controllerSecret = CoreConstants.generateRandomHexSecret())
        // The saved runtime already contains these prepended rules; do not add them on every crash.
        val yaml = ConfigGenerator.generateRuntimeConfig(savedYaml, restartSettings.copy(userDirectDomains = emptySet()))
        return RootDaemonRestart(restartSettings, yaml)
    }

    companion object {
        suspend fun capture(preferences: Flow<AppSettings>): RootSessionConfig = RootSessionConfig(
            preferences.first().copy(controllerSecret = CoreConstants.generateRandomHexSecret())
        )
    }
}

package org.mihomet.app.data.subs

import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.MihomoProfileChecks
import org.mihomet.app.data.preferences.AppSettings

/** Every import and refresh validates the same native shape before any write. */
object ProfileValidation {
    fun isValid(yaml: String): Boolean = runCatching {
        val (root, _) = org.mihomet.app.core.capabilities.CoreRequirements.parseValidated(yaml)
        MihomoProfileChecks.valid(root)
    }.getOrDefault(false)

    fun isValidRuntime(yaml: String, settings: AppSettings, overridePatch: String = ""): Boolean =
        isValid(yaml) && runCatching {
            isValid(ConfigGenerator.generateRuntimeConfig(yaml, settings, overridePatch = overridePatch))
        }.getOrDefault(false)
}

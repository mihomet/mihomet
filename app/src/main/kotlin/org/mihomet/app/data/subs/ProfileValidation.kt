package org.mihomet.app.data.subs

import org.mihomet.app.core.config.ConverterSupport
import org.mihomet.app.core.config.MihomoProfileChecks

/** Every import and refresh validates the same native shape before any write. */
object ProfileValidation {
    fun isValid(yaml: String): Boolean = runCatching {
        val root = ConverterSupport.newYaml().load<Any>(yaml) as? Map<*, *> ?: return false
        MihomoProfileChecks.valid(root)
    }.getOrDefault(false)
}

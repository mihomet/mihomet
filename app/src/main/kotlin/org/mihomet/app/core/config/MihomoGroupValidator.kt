package org.mihomet.app.core.config

/** Structural validation for proxy group declarations. */
internal object MihomoGroupValidator {
    private val groupTypes = setOf("select", "url-test", "fallback", "load-balance")

    fun valid(group: Map<*, *>): Boolean = !(group["name"] as? String).isNullOrBlank() &&
        group["type"] in groupTypes && listOf("proxies", "use").all { key ->
            group[key].let { value -> value == null || value is List<*> && value.all { it is String } }
        }
}

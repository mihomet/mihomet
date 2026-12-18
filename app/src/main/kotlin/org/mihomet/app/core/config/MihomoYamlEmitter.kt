package org.mihomet.app.core.config

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/** Shared deterministic block-style output for every converted Mihomo profile. */
internal object MihomoYamlEmitter {
    private fun yaml(feature: Boolean = false) = Yaml(DumperOptions().apply {
        defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
        indent = 2
        isPrettyFlow = true
        if (feature) nonPrintableStyle = DumperOptions.NonPrintableStyle.ESCAPE
    })

    fun emit(document: Map<*, *>): String {
        val requirements = org.mihomet.app.core.capabilities.CoreRequirements.derive(document)
        if (requirements.isEmpty()) return yaml().dump(document)
        val output = document.entries.associate { it.key.toString() to requireNotNull(it.value) }.toMutableMap()
        org.mihomet.app.core.capabilities.CoreRequirements.apply(output)
        return yaml(feature = true).dump(output)
    }
}

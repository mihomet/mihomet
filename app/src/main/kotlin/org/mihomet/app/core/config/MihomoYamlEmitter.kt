package org.mihomet.app.core.config

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/** Shared deterministic block-style output for every converted Mihomo profile. */
internal object MihomoYamlEmitter {
    private fun yaml() = Yaml(DumperOptions().apply {
        defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
        indent = 2
        isPrettyFlow = true
    })

    fun emit(document: Map<*, *>): String = yaml().dump(document)
}

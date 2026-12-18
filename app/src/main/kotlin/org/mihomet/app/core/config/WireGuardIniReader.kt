package org.mihomet.app.core.config

/** Parsed INI sections retain raw values until protocol-aware validation. */
internal data class WireGuardIniDocument(
    val interfaceFields: Map<String, String>,
    val peers: List<Map<String, String>>
)

/** Handles comments, section boundaries and repeated list-valued INI keys. */
internal object WireGuardIniReader {
    fun isWireGuardConf(content: String): Boolean =
        Regex("(?im)^\\s*\\[interface]\\s*(?:[#;].*)?$").containsMatchIn(content)

    fun read(content: String, issues: MutableList<ConversionIssue>): WireGuardIniDocument {
        val interfaceFields = linkedMapOf<String, String>()
        val peers = mutableListOf<MutableMap<String, String>>()
        var current: MutableMap<String, String>? = null
        content.lineSequence().forEach { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isBlank() || line.startsWith(';')) return@forEach
            when {
                line.equals("[Interface]", true) -> current = interfaceFields
                line.equals("[Peer]", true) -> current = linkedMapOf<String, String>().also(peers::add)
                line.startsWith('[') -> {
                    current = null
                    issues.add(ConversionIssue(ConversionIssueCode.UNSUPPORTED_FIELD, "sections"))
                }
                '=' in line -> current?.let { fields ->
                    val key = line.substringBefore('=').trim().lowercase()
                    val value = line.substringAfter('=').trim()
                    fields[key] = if (key in listOf("address", "allowedips", "dns") && key in fields) {
                        fields.getValue(key) + "," + value
                    } else value
                }
            }
        }
        return WireGuardIniDocument(interfaceFields, peers)
    }
}

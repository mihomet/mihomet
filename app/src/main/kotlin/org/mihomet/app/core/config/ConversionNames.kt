package org.mihomet.app.core.config

/** Display labels become rule targets; reserve built-ins and strip rule delimiters. */
internal class ConversionNames(reserved: Set<String> = emptySet()) {
    private val used = mutableSetOf("DIRECT", "REJECT", "GLOBAL", "COMPATIBLE", "REJECT-DROP", "PASS").apply { addAll(reserved) }
    private val next = mutableMapOf<String, Int>()

    fun allocate(raw: String): String {
        val base = raw.filterNot { it.isISOControl() }.replace(',', '，').trim()
            .take(160).trimEnd { it.isHighSurrogate() }.ifBlank { "Node" }
        if (used.add(base)) return base
        var suffix = next[base] ?: 2
        var result: String
        do { result = "$base (${suffix++})" } while (!used.add(result))
        next[base] = suffix
        return result
    }
}

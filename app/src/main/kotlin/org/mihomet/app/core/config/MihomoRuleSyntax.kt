package org.mihomet.app.core.config

/** Native rule syntax shared by source-specific routing translators. */
internal object MihomoRuleSyntax {
    private val unicodeCategories = setOf("L", "Lu", "Ll", "Lt", "Lm", "Lo", "M", "Mn", "Mc", "Me", "N", "Nd", "Nl", "No",
        "P", "Pc", "Pd", "Ps", "Pe", "Pi", "Pf", "Po", "S", "Sm", "Sc", "Sk", "So", "Z", "Zs", "Zl", "Zp", "C", "Cc", "Cf", "Cs", "Co", "Cn")

    fun nativeRegex(expression: String): String? {
        val normalized = StringBuilder()
        var inClass = false
        var index = 0
        while (index < expression.length) {
            val char = expression[index++]
            if (char == '\\' && index < expression.length) {
                val escaped = expression[index++]
                if (escaped == 'Q') return null // The pinned core's regexp2 dialect has no quoted-literal blocks.
                if (escaped in setOf('p', 'P') && expression.getOrNull(index) == '{') {
                    val end = expression.indexOf('}', index)
                    if (end < 0 || expression.substring(index + 1, end) !in unicodeCategories) return null
                }
                if (escaped == '(' || escaped == ')') normalized.append(if (escaped == '(') "\\x28" else "\\x29")
                else normalized.append('\\').append(escaped)
            } else if (char == '(' && !inClass && expression.startsWith("?P<", index)) {
                normalized.append("(?<")
                index += 3
            } else {
                if (char == '[') inClass = true
                if (char == ']') inClass = false
                if (inClass && (char == '(' || char == ')')) normalized.append(if (char == '(') "\\x28" else "\\x29")
                else normalized.append(char)
            }
        }
        val pattern = normalized.toString()
        if (Regex("""\(\?[imsU-]*U[imsU-]*[:)]""").containsMatchIn(pattern) || pattern.contains("[:") || runCatching { Regex(pattern) }.isFailure) return null
        // Native logical rules count literal parentheses, and DOMAIN-REGEX otherwise forces ignore-case.
        return "(?-i:$pattern)"
    }

    fun ipTerm(source: Boolean, value: String): String? {
        if (value.startsWith("geoip:")) {
            val region = value.substringAfter(':')
            val negated = region.startsWith('!')
            val name = region.removePrefix("!")
            if (!name.matches(Regex("[a-zA-Z0-9_-]+"))) return null
            val clause = "${if (source) "SRC-GEOIP" else "GEOIP"},$name"
            return if (negated) "NOT,(($clause))" else clause
        }
        val address = value.substringBefore('/')
        val ipv6 = ':' in address
        if (!address.matches(if (ipv6) Regex("[0-9a-fA-F:.]+") else Regex("(?:\\d{1,3}\\.){3}\\d{1,3}"))) return null
        if (ipv6 && runCatching { java.net.InetAddress.getByName(address) }.isFailure) return null
        if (!ipv6 && address.split('.').any { it.toInt() > 255 }) return null
        val prefix = value.substringAfter('/', if (ipv6) "128" else "32").toIntOrNull() ?: return null
        if (prefix !in 0..if (ipv6) 128 else 32) return null
        return "${if (source) "SRC-IP-CIDR" else if (ipv6) "IP-CIDR6" else "IP-CIDR"},$address/$prefix"
    }
}

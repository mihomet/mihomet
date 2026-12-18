package org.mihomet.app.core.config

/** Compatibility facade for WireGuard and AmneziaWG INI imports. */
object WireGuardConfParser {
    fun isWireGuardConf(content: String): Boolean = WireGuardIniReader.isWireGuardConf(content)

    fun parse(content: String, name: String): Map<String, Any> {
        val issues = mutableListOf<ConversionIssue>()
        return WireGuardProxyMapper.convert(WireGuardIniReader.read(content, issues), name, issues)
            ?: throw IllegalArgumentException("Invalid WireGuard interface")
    }

    internal fun convert(content: String): ConversionOutcome {
        val issues = mutableListOf<ConversionIssue>()
        val document = WireGuardIniReader.read(content, issues)
        val proxy = runCatching { WireGuardProxyMapper.convert(document, "WireGuard", issues) }.getOrNull()
        if (proxy == null && issues.isEmpty()) issues.add(ConversionIssue(ConversionIssueCode.INVALID_NODE, "interface"))
        val report = ConversionReport("wireguard", 1, if (proxy == null) 0 else 1, issues = issues.distinct())
        val yaml = if (proxy == null) "" else MihomoYamlEmitter.emit(mapOf("proxies" to listOf(proxy)))
        return ConversionOutcome(yaml, report.issues.map { ConversionWarning.ConversionLoss(it) }, report, "wireguard")
    }
}

package org.mihomet.app.ui.screens.profiles

import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.appExceptionOrNull
import org.mihomet.app.core.sourcePayloadOrNull
import org.mihomet.app.core.config.ConversionReport
import org.mihomet.app.core.config.ConversionWarning

/** Source values and exception excerpts must never reach a shared diagnostic. */
data class ConversionDiagnostic(
    val report: ConversionReport? = null,
    val warnings: List<ConversionWarning> = emptyList(),
    val failureCode: AppErrorCode? = null,
    /** Sensitive source is excluded from normal diagnostics and exports. */
    val sourcePayload: String? = null,
    val localPorts: org.mihomet.app.core.config.LocalProxyPorts? = null
) {
    override fun toString(): String =
        "ConversionDiagnostic(failureCode=$failureCode, sourcePayloadPresent=${sourcePayload != null})"

    // Live converters also mirror losses in the persisted report. Match one for
    // one: distinct() would hide repeated occurrences within a single source.
    val safeWarnings: List<ConversionWarning> by lazy {
        val safe = warnings.mapTo(mutableListOf()) { warning ->
            when (warning) {
                is ConversionWarning.UnrecognizedNode -> ConversionWarning.UnrecognizedNode("[omitted]")
                is ConversionWarning.ProxyParseError -> ConversionWarning.ProxyParseError("[omitted]")
                is ConversionWarning.YamlError -> ConversionWarning.YamlError(null)
                is ConversionWarning.XrayError -> ConversionWarning.XrayError(null)
                is ConversionWarning.SingBoxError -> ConversionWarning.SingBoxError(null)
                is ConversionWarning.UnsupportedOutbound -> ConversionWarning.UnsupportedOutbound("[omitted]", "[omitted]")
                is ConversionWarning.ProfileKeyDropped -> ConversionWarning.ProfileKeyDropped("[omitted]")
                else -> warning
            }
        }
        if (report != null && report.issues.isNotEmpty()) {
            val mirrored = safe.groupingBy { it }.eachCount().toMutableMap()
            for (issue in report.issues) {
                val warning = if (report.format == "xray") ConversionWarning.XrayLoss(issue)
                    else ConversionWarning.ConversionLoss(issue)
                val count = mirrored[warning] ?: 0
                if (count > 0) mirrored[warning] = count - 1 else safe.add(warning)
            }
        }
        safe
    }

    internal val warningGroups: List<ConversionWarningGroup> by lazy {
        safeWarnings.groupBy { it.groupKey() }.map { (key, details) ->
            ConversionWarningGroup(details.singleOrNull() ?: key, details)
        }
    }
}

internal data class ConversionWarningGroup(val summary: ConversionWarning, val details: List<ConversionWarning>)

private val arrayIndex = Regex("""\[[0-9]+]""")

/** Only the presentation key loses indices. Never group by translated text or field name alone. */
private fun ConversionWarning.groupKey(): ConversionWarning = when (this) {
    is ConversionWarning.XrayLoss -> copy(issue = issue.copy(path = issue.path.replace(arrayIndex, "[*]")))
    is ConversionWarning.ConversionLoss -> copy(issue = issue.copy(path = issue.path.replace(arrayIndex, "[*]")))
    else -> this
}

/** A shared UI report may belong to another operation; only the failure owns its context. */
internal fun buildConversionFailureDiagnostic(error: Throwable): ConversionDiagnostic {
    val typed = error.appExceptionOrNull()
    return ConversionDiagnostic(
        report = typed?.conversionReport,
        warnings = typed?.conversionWarnings.orEmpty(),
        failureCode = typed?.code ?: AppErrorCode.IMPORT_FAILED,
        sourcePayload = error.sourcePayloadOrNull()
    )
}

fun buildConversionDiagnosticText(
    diagnostic: ConversionDiagnostic,
    appVersion: String,
    descriptions: List<String>,
    includeSource: Boolean = false,
    sourceOmittedText: String = "[omitted: unsupported or invalid format]"
): String = buildString {
    appendConversionDiagnostic(this, diagnostic, appVersion, descriptions, includeSource, sourceOmittedText)
}

fun appendConversionDiagnostic(
    output: Appendable,
    diagnostic: ConversionDiagnostic,
    appVersion: String,
    descriptions: List<String>,
    includeSource: Boolean = false,
    sourceOmittedText: String = "[omitted: unsupported or invalid format]"
) {
    output.append("Mihomet v").append(appVersion).append(" — conversion report\n")
    diagnostic.failureCode?.let { output.append("Failure: ").append(it.name).append('\n') }
    diagnostic.report?.let { output.append(it.toJson()).append('\n') }
    diagnostic.safeWarnings.forEach { output.append(it.toStableKey()).append('\n') }
    descriptions.forEach { output.append(it).append('\n') }
    if (includeSource) {
        diagnostic.sourcePayload?.let { source ->
            output.append("Source payload (anonymized):\n")
            output.append(anonymizeDiagnosticSource(source) ?: sourceOmittedText).append('\n')
        }
    }
}

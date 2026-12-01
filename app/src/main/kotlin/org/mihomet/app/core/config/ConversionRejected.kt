package org.mihomet.app.core.config

/** Internal rejection metadata contains only an allowlisted schema field, never parser text. */
internal class ConversionRejected(val code: ConversionIssueCode, val field: String) : IllegalArgumentException()

internal fun requirePortable(condition: Boolean, field: String, code: ConversionIssueCode = ConversionIssueCode.UNSUPPORTED_FIELD) {
    if (!condition) throw ConversionRejected(code, field)
}

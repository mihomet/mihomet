package org.mihomet.app.ui.screens.logs

/** Free-form core messages may contain any source value; exports use fixed summaries only. */
internal fun diagnosticLogSummary(payload: String): String {
    val text = payload.lowercase(java.util.Locale.ROOT)
    return logSummaries.firstOrNull { (pattern, _) -> pattern in text }?.second ?: "[message omitted]"
}

private val logSummaries = listOf(
    "connection refused" to "connection refused",
    "network is unreachable" to "network is unreachable",
    "no route to host" to "no route to host",
    "no such host" to "DNS name unavailable",
    "dns resolve failed" to "dns resolve failed",
    "certificate" to "Certificate error or event",
    "tls handshake" to "TLS handshake error or event",
    "timeout" to "Operation timed out",
    "deadline exceeded" to "Operation timed out",
    "canceled" to "Operation canceled",
    "cancelled" to "Operation canceled",
    "start initial" to "Core startup",
    "initial configuration complete" to "Core configuration loaded",
    "match " to "Rule match",
    "eof" to "Stream ended"
)

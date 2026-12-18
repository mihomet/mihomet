package org.mihomet.app.core.config

/** Shared URI-list syntax checks used by detection, parsing and accounting. */
internal object UriListSyntax {
    private val scheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    private val expiry = Regex("^[a-zA-Z0-9]+://.*--\\d{4}\\.\\d{2}\\.\\d{2}\\.time:\\d+")

    fun isUriList(content: String): Boolean = content.lineSequence().map(String::trim)
        .filter { it.isNotBlank() && !it.startsWith('#') }.any { scheme.containsMatchIn(it) }

    fun isExpiryPseudoLink(uri: String): Boolean = expiry.containsMatchIn(uri)
}

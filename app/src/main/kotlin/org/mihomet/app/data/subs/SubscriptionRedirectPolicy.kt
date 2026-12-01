package org.mihomet.app.data.subs

import java.net.URI
import java.util.Locale

/** Redirect rules for subscription requests carrying device or panel identity. */
internal object SubscriptionRedirectPolicy {
    const val MAX_REDIRECTS = 5
    val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)

    fun resolve(currentUrl: String, location: String): String? = runCatching {
        val current = URI(currentUrl)
        val next = current.resolve(URI(location)).normalize()
        val scheme = next.scheme?.lowercase(Locale.ROOT)
        if (scheme !in setOf("http", "https") || next.host.isNullOrBlank() || next.userInfo != null) {
            return null
        }
        if (current.scheme.equals("https", ignoreCase = true) && scheme == "http") return null
        next.toASCIIString()
    }.getOrNull()

    /** Cross-origin redirects retain only User-Agent; x-hwid and panel tokens stay private. */
    fun headersForRedirect(
        currentUrl: String,
        nextUrl: String,
        headers: Map<String, String>
    ): Map<String, String> = if (sameOrigin(currentUrl, nextUrl)) {
        headers
    } else {
        headers.filterKeys { it.equals("User-Agent", ignoreCase = true) }
    }

    /** A persistent relocation must not turn the next refresh into a credentialed cross-origin request.
     * Cross-origin changes require the user to edit the subscription URL explicitly.
     */
    fun persistentUrl(currentUrl: String, proposedUrl: String?): String {
        val next = proposedUrl?.let { resolve(currentUrl, it) } ?: return currentUrl
        return if (sameOrigin(currentUrl, next)) next else currentUrl
    }

    private fun sameOrigin(first: String, second: String): Boolean = runCatching {
        val a = URI(first)
        val b = URI(second)
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            effectivePort(a) == effectivePort(b)
    }.getOrDefault(false)

    private fun effectivePort(uri: URI): Int = when {
        uri.port >= 0 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }
}

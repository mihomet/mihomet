package org.mihomet.app.core.config

import kotlinx.serialization.Serializable
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.PerAppMode
import java.net.IDN

@Serializable
enum class RouteMatch { SUFFIX, EXACT, APPLICATION, ALL }

@Serializable
enum class RouteTarget { SERVER, GROUP, CHAIN, DIRECT, REJECT }

/** One rule in top-down order. Persist only package names and references into this profile. */
@Serializable
data class ProfileRoute(
    val match: RouteMatch,
    val value: String,
    val target: RouteTarget,
    val hops: List<String> = emptyList(),
    val enabled: Boolean = true
) {
    fun valid(): Boolean {
        val validMatch = when (match) {
            RouteMatch.SUFFIX, RouteMatch.EXACT -> routeDomain(value) == value
            RouteMatch.APPLICATION -> value.isNotBlank() && value.none { it.isWhitespace() || it.isISOControl() }
            RouteMatch.ALL -> value.isEmpty()
        }
        return validMatch && hops.none(String::isBlank) && when (target) {
            RouteTarget.SERVER, RouteTarget.GROUP -> hops.size == 1
            RouteTarget.CHAIN -> hops.size >= 2 && hops.distinct().size == hops.size
            RouteTarget.DIRECT, RouteTarget.REJECT -> hops.isEmpty()
        }
    }
}

/** A site can be pasted as a URL. Only a canonical ASCII hostname enters the rule grammar. */
internal fun routeDomain(input: String): String? {
    val authority = input.trim().substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    if (':' in authority && authority.substringAfter(':').toIntOrNull() !in 1..65535) return null
    val host = authority.substringBefore(':').trimEnd('.')
    if (host.isBlank() || host.all { it.isDigit() || it == '.' }) return null
    val ascii = try { IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES) } catch (_: IllegalArgumentException) { return null }
    return UserRules.sanitizeDomain(ascii)
}

internal fun AppSettings.capturesApp(uid: Int): Boolean = when (perAppMode) {
    PerAppMode.ALL -> true
    PerAppMode.BLACKLIST -> uid !in selectedAppUids
    PerAppMode.WHITELIST -> selectedAppUids.isEmpty() || uid in selectedAppUids
}

/** Resolve packages afresh for each start. A UID from a removed app can be reused by Android. */
class RuntimeRoutes private constructor(
    val rules: List<ProfileRoute>,
    val uids: Map<String, Int>,
    val ownerLookup: Boolean
) {
    // Apps using the system HTTP proxy would otherwise skip the original TUN socket.
    internal fun vpnSettings(settings: AppSettings): AppSettings =
        if (uids.isNotEmpty() && settings.vpnHttpProxy) settings.copy(vpnHttpProxy = false) else settings

    companion object {
        val Empty = RuntimeRoutes(emptyList(), emptyMap(), false)

        fun resolve(
            rules: List<ProfileRoute>, settings: AppSettings, useOwnerLookup: Boolean,
            uidForPackage: (String) -> Int?
        ): RuntimeRoutes {
            val uids = mutableMapOf<String, Int>()
            val active = rules.filter { rule ->
                if (!rule.enabled) return@filter false
                require(rule.valid())
                if (rule.match != RouteMatch.APPLICATION) return@filter true
                val uid = uidForPackage(rule.value)?.takeIf { it > 0 && settings.capturesApp(it) } ?: return@filter false
                uids[rule.value] = uid
                true
            }
            return RuntimeRoutes(active, uids, useOwnerLookup && uids.isNotEmpty())
        }
    }
}

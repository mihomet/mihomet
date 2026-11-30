package org.mihomet.app.data.subs

/**
 * Headers for one subscription request. User-Agent and x-hwid overrides belong
 * to that subscription's profile; missing values use the built-in UA chain and
 * this device's id respectively.
 */
data class SubscriptionRequestPlan(
    /** User-Agent chain to try in order (first successful response wins). */
    val userAgentsToTry: List<String>,
    /** `x-hwid` value to send, or null = the profile explicitly disables it. */
    val hwidHeader: String?,
    /** Other profile headers (already sanitized, excluding UA / x-hwid). */
    val extraHeaders: Map<String, String>
) {
    companion object {
        /**
         * Builds the request plan for one subscription download.
         *
         * [profileHeaders] must already be sanitized by
         * [SubscriptionHeaders.sanitizeForRequest]. An absent x-hwid uses the
         * device id; a present blank x-hwid suppresses it for this profile.
         */
        fun build(
            profileHeaders: Map<String, String>,
            deviceHwid: String
        ): SubscriptionRequestPlan {
            val profileUa = profileHeaders.entries
                .firstOrNull { it.key.equals(USER_AGENT_HEADER, ignoreCase = true) }?.value
            val userAgentsToTry = if (profileUa.isNullOrBlank()) {
                SubscriptionRepository.UA_FALLBACK_CHAIN
            } else {
                listOf(profileUa)
            }

            val profileHwidEntry = profileHeaders.entries
                .firstOrNull { it.key.equals(HWID_HEADER, ignoreCase = true) }
            val hwidHeader = when {
                profileHwidEntry == null -> deviceHwid
                profileHwidEntry.value.isBlank() -> null
                else -> profileHwidEntry.value
            }

            val extraHeaders = profileHeaders.filterKeys { key ->
                !key.equals(USER_AGENT_HEADER, ignoreCase = true) &&
                    !key.equals(HWID_HEADER, ignoreCase = true)
            }

            return SubscriptionRequestPlan(userAgentsToTry, hwidHeader, extraHeaders)
        }

        /** Freeze old global overrides into existing profiles; never replace a profile override. */
        internal fun migrateLegacyHeaders(
            headers: Map<String, String>, userAgent: String, sendHwid: Boolean, customHwid: String
        ): Map<String, String> = headers.toMutableMap().apply {
            if (keys.none { it.equals(USER_AGENT_HEADER, ignoreCase = true) } && userAgent.isNotBlank()) {
                put(USER_AGENT_HEADER, userAgent)
            }
            if (keys.none { it.equals(HWID_HEADER, ignoreCase = true) }) {
                if (!sendHwid) put(HWID_HEADER, "")
                else if (customHwid.isNotBlank()) put(HWID_HEADER, customHwid)
            }
        }

        /** Happ/Incy panel device-binding header (see HwidProvider). */
        const val HWID_HEADER: String = "x-hwid"
        const val USER_AGENT_HEADER: String = "User-Agent"
    }
}

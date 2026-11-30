package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.data.subs.SubscriptionRepository
import org.mihomet.app.data.subs.SubscriptionRequestPlan

class SubscriptionRequestPlanTest {
    private val deviceHwid = "device-hwid-0123456789abcdef"

    @Test fun `default identity is independent of other profiles`() {
        val first = SubscriptionRequestPlan.build(mapOf("User-Agent" to "Panel-A/1", "x-hwid" to "a"), deviceHwid)
        val second = SubscriptionRequestPlan.build(mapOf("user-agent" to "Panel-B/2", "X-HWID" to "b"), deviceHwid)
        val defaults = SubscriptionRequestPlan.build(emptyMap(), deviceHwid)
        assertEquals(listOf("Panel-A/1"), first.userAgentsToTry)
        assertEquals("a", first.hwidHeader)
        assertEquals(listOf("Panel-B/2"), second.userAgentsToTry)
        assertEquals("b", second.hwidHeader)
        assertEquals(SubscriptionRepository.UA_FALLBACK_CHAIN, defaults.userAgentsToTry)
        assertEquals(SubscriptionRepository.APP_USER_AGENT, defaults.userAgentsToTry.first())
        assertEquals(deviceHwid, defaults.hwidHeader)
    }

    @Test fun `explicit blank x-hwid disables it for this profile only`() {
        assertNull(SubscriptionRequestPlan.build(mapOf("X-HWID" to ""), deviceHwid).hwidHeader)
        assertEquals(deviceHwid, SubscriptionRequestPlan.build(emptyMap(), deviceHwid).hwidHeader)
    }

    @Test fun `blank UA uses defaults and special headers are not duplicated`() {
        val plan = SubscriptionRequestPlan.build(mapOf("User-Agent" to "", "x-hwid" to "h", "Authorization" to "Bearer t"), deviceHwid)
        assertEquals(SubscriptionRepository.UA_FALLBACK_CHAIN, plan.userAgentsToTry)
        assertEquals(mapOf("Authorization" to "Bearer t"), plan.extraHeaders)
    }

    @Test fun `legacy migration preserves binding and retries without replacing profile overrides`() {
        val original = mapOf("Authorization" to "Bearer token")
        val migrated = SubscriptionRequestPlan.migrateLegacyHeaders(original, "OldAgent/1", true, "old-device")
        val plan = SubscriptionRequestPlan.build(migrated, deviceHwid)
        assertEquals(listOf("OldAgent/1"), plan.userAgentsToTry)
        assertEquals("old-device", plan.hwidHeader)
        assertEquals(original, plan.extraHeaders)
        assertEquals(migrated, SubscriptionRequestPlan.migrateLegacyHeaders(migrated, "NewAgent/2", false, "new-device"))
        val explicit = mapOf("user-agent" to "Profile/1", "X-HWID" to "")
        assertEquals(explicit, SubscriptionRequestPlan.migrateLegacyHeaders(explicit, "OldAgent/1", true, "old-device"))
    }

    @Test fun `legacy disabled HWID stays disabled without affecting new profiles`() {
        val migrated = SubscriptionRequestPlan.migrateLegacyHeaders(emptyMap(), "", false, "ignored")
        assertNull(SubscriptionRequestPlan.build(migrated, deviceHwid).hwidHeader)
        assertEquals(deviceHwid, SubscriptionRequestPlan.build(emptyMap(), deviceHwid).hwidHeader)
        assertEquals(emptyMap<String, String>(), SubscriptionRequestPlan.migrateLegacyHeaders(emptyMap(), "", true, ""))
    }

    @Test fun `legacy identity sanitizers prevent header injection`() {
        assertEquals("ClashMeta/1.18.0 Host: evil", SettingsRepository.sanitizeUserAgent("ClashMeta/1.18.0\r\nHost: evil"))
        assertEquals("a b", SettingsRepository.sanitizeUserAgent("a\u0000\u0007b"))
        assertEquals("u".repeat(SettingsRepository.MAX_USER_AGENT_LENGTH), SettingsRepository.sanitizeUserAgent("u".repeat(10000)))
        assertEquals("abc123", SettingsRepository.sanitizeHwid(" abc123 \n"))
        assertEquals("h".repeat(SettingsRepository.MAX_HWID_LENGTH), SettingsRepository.sanitizeHwid("h".repeat(999)))
    }
}

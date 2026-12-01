package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.data.subs.SubscriptionRedirectPolicy

class SubscriptionRedirectPolicyTest {
    @Test
    fun `resolves relative and absolute HTTP redirects`() {
        assertEquals(
            "https://panel.example.com/sub/next",
            SubscriptionRedirectPolicy.resolve("https://panel.example.com/sub/start", "next")
        )
        assertEquals(
            "https://cdn.example.net/config.yaml",
            SubscriptionRedirectPolicy.resolve("https://panel.example.com/sub", "https://cdn.example.net/config.yaml")
        )
    }

    @Test
    fun `cross origin redirect strips device and custom credentials but retains user agent`() {
        val headers = mapOf(
            "User-Agent" to "Mihomet/test",
            "x-hwid" to "device-id",
            "Authorization" to "Bearer panel-token",
            "X-Panel-Key" to "panel-key"
        )

        assertEquals(
            mapOf("User-Agent" to "Mihomet/test"),
            SubscriptionRedirectPolicy.headersForRedirect(
                "https://panel.example.com/sub",
                "https://cdn.example.net/sub",
                headers
            )
        )
    }

    @Test
    fun `same origin redirect retains panel headers`() {
        val headers = mapOf("User-Agent" to "Mihomet/test", "x-hwid" to "device-id")

        assertEquals(
            headers,
            SubscriptionRedirectPolicy.headersForRedirect(
                "https://panel.example.com/sub",
                "https://panel.example.com/next",
                headers
            )
        )
    }

    @Test
    fun `rejects unsafe schemes userinfo and HTTPS downgrade`() {
        assertNull(SubscriptionRedirectPolicy.resolve("https://panel.example.com/sub", "javascript:alert(1)"))
        assertNull(SubscriptionRedirectPolicy.resolve("https://panel.example.com/sub", "https://user:pass@evil.example/sub"))
        assertNull(SubscriptionRedirectPolicy.resolve("https://panel.example.com/sub", "http://panel.example.com/sub"))
        assertTrue(SubscriptionRedirectPolicy.REDIRECT_STATUSES.containsAll(listOf(301, 302, 303, 307, 308)))
    }
    @Test
    fun `persistent migration never changes origin including default ports and scheme`() {
        val original = "https://panel.example.com/sub/token"
        for (target in listOf("https://other.example/sub", "http://panel.example.com/sub", "https://panel.example.com:444/sub", "https://user:pass@panel.example.com/sub")) {
            assertEquals(original, SubscriptionRedirectPolicy.persistentUrl(original, target))
        }
        assertEquals("https://panel.example.com:443/next", SubscriptionRedirectPolicy.persistentUrl(original, "https://panel.example.com:443/next"))
        assertEquals("https://panel.example.com/next", SubscriptionRedirectPolicy.persistentUrl(original, "/next"))
        assertEquals(original, SubscriptionRedirectPolicy.persistentUrl(original, null))
        assertEquals("", SubscriptionRedirectPolicy.persistentUrl("", "https://other.example/sub"))
    }

}

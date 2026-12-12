package org.mihomet.app

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.preferences.AppSettings

class MihomoApiClientProviderLifecycleTest {
    @Test fun `dispose closes engines retired during the grace period`() = runBlocking {
        val server = MockWebServer().apply { start() }
        val settings = MutableStateFlow(AppSettings(controllerPort = server.port))
        val provider = MihomoApiClientProvider(settings)
        try {
            val old = provider.awaitCurrent()
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"version":"fixture"}"""))
            assertTrue(old.getVersion().isSuccess)
            settings.value = settings.value.copy(controllerSecret = "synthetic-new-secret")
            val current = withTimeout(5000) { provider.clientFlow.first { it !== old } }
            provider.dispose()
            // Enqueue a response so an accidentally live retired engine fails the assertion, not a timeout.
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"version":"fixture"}"""))
            assertTrue("Retired engine survived provider disposal", old.getVersion().isFailure)
            assertTrue(current.getVersion().isFailure)
        } finally {
            provider.dispose()
            server.shutdown()
        }
    }

    @Test fun `unrelated settings retain the current client and its live connection`() = runBlocking {
        val server = MockWebServer().apply { start() }
        val settings = MutableSharedFlow<AppSettings>()
        val provider = MihomoApiClientProvider(settings)
        try {
            val initial = AppSettings(controllerPort = server.port)
            withTimeout(5000) { settings.subscriptionCount.first { it > 0 } }
            settings.emit(initial)
            val client = provider.awaitCurrent()
            settings.emit(initial.copy(persistentLogging = true))
            assertSame(client, provider.current())
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"version":"fixture"}"""))
            assertTrue(client.getVersion().isSuccess)
            assertEquals(1, server.requestCount)
        } finally {
            provider.dispose()
            server.shutdown()
        }
    }
    @Test fun `runtime identity overrides settings until owner releases it`() = runBlocking {
        val server = MockWebServer().apply { start() }
        val settings = MutableStateFlow(AppSettings(controllerPort = server.port, controllerSecret = "settings-secret"))
        val provider = MihomoApiClientProvider(settings)
        try {
            provider.awaitCurrent()
            provider.bindRuntime(server.port, "owned-launch-secret")
            val owned = provider.current()
            settings.value = settings.value.copy(controllerSecret = "later-settings")
            delay(100)
            assertSame(owned, provider.current())
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"version":"fixture"}"""))
            assertTrue(owned.getVersion().isSuccess)
            assertEquals("Bearer owned-launch-secret", server.takeRequest().getHeader("Authorization"))
            provider.clearRuntime()
            assertNotSame(owned, provider.current())
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"version":"fixture"}"""))
            assertTrue(provider.current().getVersion().isSuccess)
            assertEquals("Bearer later-settings", server.takeRequest().getHeader("Authorization"))
        } finally { provider.dispose(); server.shutdown() }
    }

}

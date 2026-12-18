package org.mihomet.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.vpn.UnderlyingNetworkTracker
import org.mihomet.app.data.api.MihomoApiClientProvider
import org.mihomet.app.data.db.AppDatabase
import org.mihomet.app.data.preferences.SettingsRepository
import java.util.concurrent.TimeUnit

/** Exercises the actual platform registration on both sides of the API 31 boundary. */
@RunWith(AndroidJUnit4::class)
class UnderlyingNetworkTrackerInstrumentedTest {
    private class ContextVpnService(context: Context) : VpnService() {
        init { attachBaseContext(context) }
    }

    private fun network(id: Int): Network = if (Build.VERSION.SDK_INT >= 28) {
        Network.fromNetworkHandle((id.toLong() shl 32) or 0xcafed00dL)!!
    } else {
        // The public handle factory was added in API 28; the old platform exposes this constructor.
        Network::class.java.getConstructor(Int::class.javaPrimitiveType).newInstance(id)
    }

    @Test fun capabilityRefreshAndObsoleteNetworkLossDoNotCloseConnections() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val settings = SettingsRepository(context, db.profileDao())
        val original = settings.settingsFlow.first()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(204)
            }
            start()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        settings.updatePorts(original.mixedPort, original.tproxyPort, original.dnsPort, server.port)
        val provider = MihomoApiClientProvider(settings)
        val tracker = UnderlyingNetworkTracker(ContextVpnService(context), scope, provider)
        try {
            provider.awaitCurrent()
            tracker.register()
            // Access the registered callback, without exposing a production API just for tests.
            val callback = UnderlyingNetworkTracker::class.java.getDeclaredField("networkCallback").apply { isAccessible = true }
                .get(tracker) as? ConnectivityManager.NetworkCallback
            assertNotNull("Physical-network callback registration failed", callback)
            val state = UnderlyingNetworkTracker::class.java.getDeclaredField("physicalNetworkState").apply { isAccessible = true }.get(tracker)
            val selected = state.javaClass.getDeclaredField("selected").apply { isAccessible = true }
            val lock = UnderlyingNetworkTracker::class.java.getDeclaredField("stateLock").apply { isAccessible = true }.get(tracker)
            fun selectedNetwork() = synchronized(lock) { selected.get(state) as? Network }
            val upstream = withTimeout(5000) {
                while (selectedNetwork() == null) delay(20)
                selectedNetwork()!!
            }
            repeat(20) {
                callback!!.onCapabilitiesChanged(upstream, NetworkCapabilities())
                callback.onAvailable(upstream)
                callback.onLost(network(99999))
            }
            assertNull("Same-network updates flushed connections", server.takeRequest(250, TimeUnit.MILLISECONDS))
            callback!!.onAvailable(network(12345))
            val flush = server.takeRequest(5, TimeUnit.SECONDS)
            assertEquals("POST", flush?.method)
            assertEquals("/cache/dns/flush", flush?.path)
            assertEquals("1", flush?.getHeader("X-Mihomet-Network-Change"))
            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull("A real upstream change must flush stale connections", request)
            assertEquals("DELETE", request!!.method)
            assertEquals("/connections", request.path)
            callback.onLost(upstream)
            callback.onCapabilitiesChanged(network(12345), NetworkCapabilities())
            assertNull("Obsolete network flushed new connections", server.takeRequest(250, TimeUnit.MILLISECONDS))
            tracker.unregister()
            callback.onAvailable(upstream)
            assertNull("An unregistered callback flushed connections", server.takeRequest(250, TimeUnit.MILLISECONDS))
        } finally {
            tracker.unregister()
            scope.cancel()
            provider.dispose()
            settings.updatePorts(original.mixedPort, original.tproxyPort, original.dnsPort, original.controllerPort)
            server.shutdown()
            db.close()
        }
    }
}

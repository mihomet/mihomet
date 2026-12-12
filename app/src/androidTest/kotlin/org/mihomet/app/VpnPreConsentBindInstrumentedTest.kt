package org.mihomet.app

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.IBinder
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.vpn.MihometVpnService

/** Uses the actual platform bind path on a fresh task-owned AVD before VPN consent. */
@RunWith(AndroidJUnit4::class)
class VpnPreConsentBindInstrumentedTest {
    @Test fun actualUnconsentedCommandsAcknowledgeForegroundAndRejectCoreWork() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(android.os.Build.HARDWARE.contains("ranchu") || android.os.Build.HARDWARE.contains("goldfish"))
        try {
            File(context.getExternalFilesDir(null), "vpn-unconsented-commands.json").writeText(
                VpnServiceLifecycleChecks.rejectUnconsentedCommands(context).toString(2))
        } finally { ServiceState.stopService(RunningService.NONE) }
    }

    @Test fun vpnInterfaceBindBeforeConsentDoesNotEnterForegroundOrStartConnection() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(android.os.Build.HARDWARE.contains("ranchu") || android.os.Build.HARDWARE.contains("goldfish"))
        assertNotNull("Requires a fresh owned AVD without VPN consent", VpnService.prepare(context))
        assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
        val connected = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { connected.countDown() }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent(context, MihometVpnService::class.java).setAction(VpnService.SERVICE_INTERFACE)
        assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        try {
            assertTrue("Platform VPN binder was not delivered", connected.await(10, TimeUnit.SECONDS))
            @Suppress("DEPRECATION")
            val service = context.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
                .single { it.service.className == MihometVpnService::class.java.name }
            assertFalse("Binding before consent entered foreground", service.foreground)
            assertFalse("Binding before consent started VPN work", service.started)
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertEquals(RunningService.NONE, ServiceState.connectionService)
            assertNotNull(VpnService.prepare(context))
            File(context.getExternalFilesDir(null), "vpn-pre-consent-bind.json").writeText(JSONObject()
                .put("api", android.os.Build.VERSION.SDK_INT).put("pid", android.os.Process.myPid())
                .put("actualPlatformBind", true).put("binderDelivered", true)
                .put("foreground", service.foreground).put("started", service.started)
                .put("consentStillRequired", true).put("phase", ServiceState.connectionPhase.value.name)
                .put("passed", true).toString(2))
        } finally { context.unbindService(connection) }
        val deadline = SystemClock.elapsedRealtime() + 5000
        @Suppress("DEPRECATION")
        while (context.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
                .any { it.service.className == MihometVpnService::class.java.name } && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100)
        }
        @Suppress("DEPRECATION")
        assertFalse(context.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
            .any { it.service.className == MihometVpnService::class.java.name })
        assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
    }
}

package org.mihomet.app

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.ConnectionPhase
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.ServiceState
import org.mihomet.app.core.vpn.MihometVpnService
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real Android service/FGS delivery; the blocked startup and its pipe FD are controlled fixtures. */
@RunWith(AndroidJUnit4::class)
class VpnOwnedAdmissionInstrumentedTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun unconsentedOwnedCommandsKeepAdmissionUntilSerializedResourceCleanup() = runTest {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(android.os.Build.HARDWARE.contains("ranchu") || android.os.Build.HARDWARE.contains("goldfish"))
        assertNotNull("Run before the first consent on the owned AVD", VpnService.prepare(context))
        ServiceState.stopService(RunningService.NONE)
        val connected = CountDownLatch(1)
        var callback: IBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { callback = binder; connected.countDown() }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(context.bindService(Intent(context, MihometVpnService::class.java)
            .setAction(VpnService.SERVICE_INTERFACE), connection, Context.BIND_AUTO_CREATE))
        val pipe = ParcelFileDescriptor.createPipe()
        var pausedScope: CoroutineScope? = null
        var heldMutex: Mutex? = null
        try {
            assertTrue(connected.await(10, TimeUnit.SECONDS))
            requireNotNull(callback)
            // Android versions use different private Binder callback implementations.
            // Read the instance registered by this actual service's onCreate instead.
            val current = MihometVpnService::class.java.getDeclaredField("currentInstance")
                .apply { isAccessible = true }.get(null) as java.lang.ref.WeakReference<*>
            val service = current.get() as MihometVpnService
            val scope = MihometVpnService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }
            (scope.get(service) as CoroutineScope).cancel()
            val paused = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
            pausedScope = paused
            scope.set(service, paused)
            val mutex = MihometVpnService::class.java.getDeclaredField("vpnMutex").apply { isAccessible = true }.get(service) as Mutex
            mutex.lock()
            heldMutex = mutex
            MihometVpnService::class.java.getDeclaredField("ownsSession").apply { isAccessible = true; setBoolean(service, true) }
            MihometVpnService::class.java.getDeclaredField("vpnInterface").apply { isAccessible = true; set(service, pipe[0]) }
            assertTrue(ServiceState.setStarting(RunningService.VPN))
            val stopping = MihometVpnService::class.java.getDeclaredField("isStopping").apply { isAccessible = true }
            context.startForegroundService(Intent(context, MihometVpnService::class.java).setAction(MihometVpnService.ACTION_START))
            val deadline = SystemClock.elapsedRealtime() + 5000
            while (!stopping.getBoolean(service) && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
            assertTrue("Actual unconsented foreground command was not delivered", stopping.getBoolean(service))
            instrumentation.waitForIdleSync()
            assertEquals("Unconsented owned command reopened admission before startup cleanup",
                ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
            assertEquals(RunningService.VPN, ServiceState.connectionService)
            assertTrue(pipe[0].fileDescriptor.valid())
            assertTrue(mutex.isLocked)
            assertFalse(ServiceState.setStarting(RunningService.ROOT))
            assertFalse(MihometVpnService.start(context))
            repeat(2) { MihometVpnService.stop(context) }
            runCurrent()
            assertEquals("Companion permission precheck cleared the owned transition",
                ConnectionPhase.DISCONNECTING, ServiceState.connectionPhase.value)
            assertTrue(pipe[0].fileDescriptor.valid())
            assertFalse(ServiceState.setStarting(RunningService.ROOT))
            mutex.unlock()
            heldMutex = null
            runCurrent()
            assertFalse("Serialized cleanup did not close the owned FD", pipe[0].fileDescriptor.valid())
            assertEquals(ConnectionPhase.DISCONNECTED, ServiceState.connectionPhase.value)
            assertTrue(ServiceState.setStarting(RunningService.ROOT))
            File(context.getExternalFilesDir(null), "vpn-owned-unconsented-admission.json").writeText(JSONObject()
                .put("api", android.os.Build.VERSION.SDK_INT).put("actualPlatformBind", true)
                .put("actualForegroundCommand", true).put("companionStartRejected", true)
                .put("repeatedCompanionStops", 2).put("admissionBlockedUntilCleanup", true)
                .put("fdClosedAfterMutexRelease", true).put("passed", true)
                .put("scope", "Real Android service lifecycle with simulated blocked startup/pipe FD; not a reproduced platform permission race or physical TUN/firewall test")
                .toString(2))
        } finally {
            heldMutex?.unlock()
            runCurrent()
            pausedScope?.cancel()
            context.unbindService(connection)
            context.stopService(Intent(context, MihometVpnService::class.java))
            pipe.forEach { runCatching { it.close() } }
            ServiceState.stopService(RunningService.NONE)
        }
        val deadline = SystemClock.elapsedRealtime() + 5000
        @Suppress("DEPRECATION")
        while (context.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
                .any { it.service.className == MihometVpnService::class.java.name } && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50)
        }
    }
}

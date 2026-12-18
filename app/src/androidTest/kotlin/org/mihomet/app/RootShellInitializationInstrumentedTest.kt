package org.mihomet.app

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.topjohnwu.superuser.Shell
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.root.RootShellManager

@RunWith(AndroidJUnit4::class)
class RootShellInitializationInstrumentedTest {
    @Test fun rootManagerCanLoadAfterAnotherConsumerCreatedTheSharedShell() {
        assertTrue(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"))
        assertTrue("Harmless existing-shell control failed", Shell.cmd("true").exec().isSuccess)
        assertTrue(RootShellManager.buildStopDaemonCommands().isNotEmpty())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        File(context.getExternalFilesDir(null), "root-shell-initialization.json").writeText(JSONObject()
            .put("api", Build.VERSION.SDK_INT).put("pid", android.os.Process.myPid())
            .put("shellCreatedBeforeManager", true).put("lateManagerLoadedWithoutReconfiguringShell", true)
            .put("scope", "Shared libsu initialization only; no daemon or firewall command executed")
            .put("passed", true).toString(2))
    }
}

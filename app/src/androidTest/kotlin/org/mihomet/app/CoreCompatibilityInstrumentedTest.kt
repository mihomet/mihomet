package org.mihomet.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.RunningService
import org.mihomet.app.core.root.RootTProxyService
import org.mihomet.app.core.root.shouldRestartRootAfterCoreUpdate
import org.mihomet.app.core.update.CoreCompatibilityProbe

@RunWith(AndroidJUnit4::class)
class CoreCompatibilityInstrumentedTest {
    @Test
    fun rootUpdateRestartRequiresAnExistingUnchangedRootSession() {
        val token = 42L
        assertNull(RootTProxyService.restartAfterCoreUpdate(token))
        assertTrue(shouldRestartRootAfterCoreUpdate(false, RunningService.ROOT, token, token))
        assertFalse(shouldRestartRootAfterCoreUpdate(true, RunningService.ROOT, token, token))
        assertFalse(shouldRestartRootAfterCoreUpdate(false, RunningService.NONE, token, token))
        assertFalse(shouldRestartRootAfterCoreUpdate(false, RunningService.VPN, token, token))
        assertFalse(shouldRestartRootAfterCoreUpdate(false, RunningService.ROOT, null, token))
        assertFalse(shouldRestartRootAfterCoreUpdate(false, RunningService.ROOT, token + 1, token))
    }

    @Test
    fun bundledCandidatePassesTheActualClientContractAndLocalForwarding() = runBlocking {
        val manager = CoreManager(InstrumentationRegistry.getInstrumentation().targetContext)
        manager.runTemporaryCoreProbe(CoreCompatibilityProbe.profileYaml) { client ->
            val version = client.getVersion().getOrThrow().version
            CoreCompatibilityProbe.verify(client, version)
        }.getOrThrow()
    }

    @Test
    fun candidateWithAnUnexpectedVersionIsRejected() = runBlocking {
        val manager = CoreManager(InstrumentationRegistry.getInstrumentation().targetContext)
        val result = manager.runTemporaryCoreProbe(CoreCompatibilityProbe.profileYaml) { client ->
            CoreCompatibilityProbe.verify(client, "v0.0.0-wrong-candidate")
        }
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("version differs"))
    }

    @Test
    fun candidateThatDidNotLoadTheClientConfigurationIsRejected() = runBlocking {
        val manager = CoreManager(InstrumentationRegistry.getInstrumentation().targetContext)
        val result = manager.runTemporaryCoreProbe("rules: ['MATCH,DIRECT']") { client ->
            CoreCompatibilityProbe.verify(client, client.getVersion().getOrThrow().version)
        }
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("selector"))
    }
}

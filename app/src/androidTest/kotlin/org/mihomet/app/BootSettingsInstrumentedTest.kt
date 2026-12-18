package org.mihomet.app

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.mihomet.app.data.preferences.LastRunMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.data.preferences.dataStore

class BootSettingsInstrumentedTest {
    @Test
    fun bootStartRequiresOptInAndAKnownSuccessfulMode() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = GlobalContext.get().get<SettingsRepository>()
        val enabled = booleanPreferencesKey("auto_start_on_boot")
        val mode = stringPreferencesKey("last_mode")
        val persistent = booleanPreferencesKey("root_persistent_mode")
        val previous = context.dataStore.data.first()
        try {
            repository.updateLastMode(LastRunMode.ROOT)
            repository.updateRootPersistentMode(true)
            assertTrue(repository.settingsFlow.first().rootPersistentMode)
            repository.updateAutoStartOnBoot(false)
            assertNull(repository.getBootStartMode())
            repository.updateAutoStartOnBoot(true)
            assertEquals(LastRunMode.ROOT, repository.getBootStartMode())
            repository.updateLastMode(LastRunMode.VPN)
            assertEquals(LastRunMode.VPN, repository.getBootStartMode())
            context.dataStore.edit { it[mode] = "unknown" }
            assertNull(repository.getBootStartMode())
            context.dataStore.edit { it.remove(mode) }
            assertNull(repository.getBootStartMode())
        } finally {
            context.dataStore.edit { prefs ->
                previous[enabled]?.let { prefs[enabled] = it } ?: prefs.remove(enabled)
                previous[mode]?.let { prefs[mode] = it } ?: prefs.remove(mode)
                previous[persistent]?.let { prefs[persistent] = it } ?: prefs.remove(persistent)
            }
        }
    }
}

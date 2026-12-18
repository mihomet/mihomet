package org.mihomet.app

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.crypto.SecretsCipher
import org.mihomet.app.data.db.AppDatabase
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.data.preferences.dataStore
import org.mihomet.app.data.subs.SubscriptionDownload
import org.mihomet.app.data.subs.SubscriptionRepository
import java.io.File
import java.security.Security

/** Fault injection is confined to this emulator instrumentation process and restored in finally. */
@RunWith(AndroidJUnit4::class)
class SecureStorageInstrumentedTest {
    @Test fun unavailableKeystoreNeverPersistsNewPlaintextAndPreservesExistingValues() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        GlobalContext.get().get<SettingsRepository>().settingsFlow.first()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val secretKey = stringPreferencesKey("controller_secret")
        val previous = context.dataStore.data.first()[secretKey]
        val ipv6Key = booleanPreferencesKey("ipv6_enabled")
        val previousIpv6 = context.dataStore.data.first()[ipv6Key]
        val provider = requireNotNull(Security.getProvider("AndroidKeyStore"))
        val position = Security.getProviders().indexOf(provider) + 1
        val cache = SecretsCipher::class.java.getDeclaredField("cachedKey").apply { isAccessible = true }
        val filesBefore = File(context.filesDir, "profiles").list().orEmpty().toSet()
        try {
            val encrypted = SecretsCipher.encrypt("previous-synthetic-secret")
            assertTrue(encrypted.startsWith(SecretsCipher.MARKER))
            Security.removeProvider(provider.name)
            cache.set(null, null) // Simulate a fresh process while the provider is unavailable.
            context.dataStore.edit { it.remove(secretKey) }
            assertTrue(runCatching { SecretsCipher.encrypt("new-synthetic-secret") }.exceptionOrNull() is SecretsCipher.SecretEncryptException)
            val settings = SettingsRepository(context, db.profileDao())
            val ephemeral = settings.settingsFlow.first().controllerSecret
            assertTrue(ephemeral.length >= 32)
            settings.updateIpv6Enabled(true)
            assertEquals(ephemeral, settings.settingsFlow.first().controllerSecret)
            assertNull(context.dataStore.data.first()[secretKey])
            val repo = SubscriptionRepository(context, db.profileDao(), settings)
            val download = SubscriptionDownload(UniversalConfigConverter.convertToMihomoYamlWithOutcome("vless://fixture@127.0.0.1:443"))
            val error = runCatching { repo.addProfile("Refused", ProfileType.REMOTE, download, "https://fixture.invalid/private") }.exceptionOrNull()
            assertTrue(error is AppException)
            assertEquals(AppErrorCode.SUBSCRIPTION_ENCRYPT_FAILED, (error as AppException).code)
            assertTrue(db.profileDao().getAllProfilesOnce().isEmpty())
            assertEquals(filesBefore, File(context.filesDir, "profiles").list().orEmpty().toSet())
            context.dataStore.edit { it[secretKey] = encrypted }
            val unavailable = SettingsRepository(context, db.profileDao())
            val replacement = unavailable.settingsFlow.first().controllerSecret
            assertEquals(replacement, unavailable.settingsFlow.first().controllerSecret)
            assertEquals(encrypted, context.dataStore.data.first()[secretKey])
            Security.insertProviderAt(provider, position)
            val recovered = SettingsRepository(context, db.profileDao()).settingsFlow.first().controllerSecret
            assertEquals("previous-synthetic-secret", recovered)
            assertEquals(encrypted, context.dataStore.data.first()[secretKey])
        } finally {
            cache.set(null, null)
            if (Security.getProvider(provider.name) == null) Security.insertProviderAt(provider, position)
            context.dataStore.edit { if (previous == null) it.remove(secretKey) else it[secretKey] = previous }
            context.dataStore.edit { if (previousIpv6 == null) it.remove(ipv6Key) else it[ipv6Key] = previousIpv6 }
            db.close()
        }
    }
}

package org.mihomet.app

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.ConverterSupport
import org.mihomet.app.data.db.*
import org.mihomet.app.data.preferences.*
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files

class CoreUpgradeDataTest {
    @Test fun `old settings profile override and saved report survive newer admission and older refusal`() = runBlocking {
        val directory = Files.createTempDirectory("core-upgrade-data").toFile()
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
        val selected = ProfileEntity(id = 37, name = "Synthetic legacy profile", type = ProfileType.LOCAL,
            filePath = File(directory, "legacy.yaml").path, isSelected = true,
            overridePatch = "required-capabilities: [{id: ${CoreCapabilities.SCOPED}, revision: 1}]",
            conversionReport = "{\"schema\":1,\"skippedRules\":1}")
        val dao = Proxy.newProxyInstance(ProfileDao::class.java.classLoader, arrayOf(ProfileDao::class.java)) { _, method, _ ->
            when (method.name) {
                "getAllProfilesOnce" -> listOf(selected)
                "getSelectedProfile" -> selected
                else -> error("Upgrade must not change the profile database: ${method.name}")
            }
        } as ProfileDao
        val profile = File(selected.filePath).apply {
            writeText("proxies: [{name: manual, type: socks5, server: 127.0.0.1, port: 19876}]\nproxy-groups: [{name: choose, type: select, proxies: [manual]}]\nrules: ['MATCH,choose']\n")
        }
        val originalFile = profile.readBytes()
        val store = context.dataStore
        val originalSettings = store.data.first()
        try {
            // Existing stable key names and a nondefault selection, ports, DNS, IPv6, per-app policy.
            store.edit { p ->
                p.clear()
                p[booleanPreferencesKey("is_root_mode")] = true
                p[stringPreferencesKey("selected_node_name")] = "manual"
                p[stringPreferencesKey("per_app_mode")] = PerAppMode.WHITELIST.name
                p[stringSetPreferencesKey("selected_app_uids")] = setOf("10079", "10080")
                p[stringPreferencesKey("custom_dns")] = "1.1.1.1"
                p[stringPreferencesKey("controller_secret")] = "synthetic-local-secret"
                p[intPreferencesKey("mixed_port")] = 17890
                p[intPreferencesKey("tproxy_port")] = 17893
                p[intPreferencesKey("dns_port")] = 11053
                p[intPreferencesKey("controller_port")] = 19090
                p[booleanPreferencesKey("ipv6_enabled")] = true
                p[booleanPreferencesKey("auto_balancer_enabled")] = false
            }
            val snapshot = store.data.first()
            val repository = SettingsRepository(context, dao)
            val settings = repository.settingsFlow.first()
            assertEquals("manual", settings.selectedNodeName)
            assertEquals(setOf(10079, 10080), settings.selectedAppUids)
            assertTrue(settings.isRootMode && settings.ipv6Enabled)
            val yaml = ConfigGenerator.generateRuntimeConfig(profile.readText(), settings, overridePatch = selected.overridePatch)
            val runtime = ConverterSupport.newYaml().load<Map<*, *>>(yaml)
            assertEquals("127.0.0.1:19090", runtime["external-controller"])
            assertEquals(settings.controllerSecret, runtime["secret"])
            assertEquals(mapOf(CoreCapabilities.SCOPED to 1L), CoreRequirements.forYaml(yaml))
            CoreCapabilities.Report("v1.19.35-mihomet.2", mapOf(CoreCapabilities.SCOPED to 1L)).require(CoreRequirements.forYaml(yaml))
            val refusal = runCatching { CoreCapabilities.requireForAdoption(CoreRequirements.forYaml(yaml), null) }.exceptionOrNull()
            assertEquals(AppErrorCode.CORE_CAPABILITY_MISSING, (refusal as? AppException)?.code)
            // Legacy content still needs no native capability when its additive override is absent.
            assertTrue(CoreRequirements.forYaml(ConfigGenerator.generateRuntimeConfig(profile.readText(), settings)).isEmpty())
            assertArrayEquals(originalFile, profile.readBytes())
            assertEquals(snapshot, store.data.first())
            assertEquals(selected, dao.getSelectedProfile())
            assertEquals(settings, SettingsRepository(context, dao).settingsFlow.first())
        } finally {
            store.updateData { originalSettings }
            directory.deleteRecursively()
        }
    }
}

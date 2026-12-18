package org.mihomet.app

import android.os.Build
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.koin.core.context.GlobalContext
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.db.ProfileEntity
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.subs.SubscriptionDownload
import org.mihomet.app.data.subs.SubscriptionRepository
import org.mihomet.app.ui.MainActivity
import java.io.File

class ServersUiInstrumentedTest {
    @get:Rule(order = 0)
    val permissionRule: TestRule = if (Build.VERSION.SDK_INT >= 33) {
        GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)
    } else TestRule { base, _ -> base }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    @Test fun hiddenGroupsKeepAllNodesAndTheSubscriptionAutomaticChoice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dao = GlobalContext.get().get<ProfileDao>()
        val settings = GlobalContext.get().get<SettingsRepository>()
        val previous = runBlocking { settings.settingsFlow.first() }
        val previousProfile = runBlocking { dao.getSelectedProfile() }
        val file = File(context.cacheDir, "servers-ui-fixture.yaml")
        var fixtureId: Long? = null
        try {
            file.writeText("""
                proxies:
                - {name: Fixture one, type: socks5, server: 127.0.0.1, port: 10001}
                - {name: Fixture two, type: socks5, server: 127.0.0.1, port: 10002}
                proxy-groups:
                - {name: PROXY, type: select, proxies: [Provider auto, TIER]}
                - {name: TIER, type: select, proxies: [Fixture one, Fixture two]}
                - {name: Provider auto, type: url-test, proxies: [Fixture one, Fixture two], url: 'http://127.0.0.1/probe', interval: 300}
                rules: ['MATCH,PROXY']
            """.trimIndent())
            runBlocking {
                settings.updateAutoBalancerEnabled(false)
                settings.updateProxyMode(ProxyMode.RULE)
                settings.updateSelectedNodeName("")
                fixtureId = dao.insertProfile(ProfileEntity(name = "UI fixture", type = ProfileType.LOCAL, filePath = file.path))
                dao.selectProfile(requireNotNull(fixtureId))
            }
            compose.waitForIdle()
            val later = context.getString(R.string.batt_later)
            if (compose.onAllNodesWithText(later).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithText(later).performClick()
            }
            compose.onNode(hasText(context.getString(R.string.nav_proxies)) and hasClickAction()).performClick()
            compose.waitUntil(15_000) { server("Fixture two").isDisplayed() }
            compose.onNodeWithText("PROXY").assertDoesNotExist()
            compose.onNodeWithText("TIER").assertDoesNotExist()
            server("Fixture one").assertIsDisplayed()
            server("Provider auto").assertIsDisplayed()
            saveScreen("server-cards.png")
            server("Fixture two").performClick()
            compose.waitUntil(5000) { runBlocking { settings.settingsFlow.first().selectedNodeName == "Fixture two" } }
            server("Provider auto").performClick()
            compose.waitUntil(5000) { runBlocking { settings.settingsFlow.first().selectedNodeName == "Provider auto" } }
            server("Fixture one").performClick()
            compose.waitUntil(5000) { runBlocking { settings.settingsFlow.first().selectedNodeName == "Fixture one" } }
            server("Provider auto").performClick()
            compose.waitUntil(5000) { runBlocking { settings.settingsFlow.first().selectedNodeName == "Provider auto" } }

            // A second profile has no automatic choice; the UI must not invent one.
            file.writeText("""
                proxies:
                - {name: Plain one, type: socks5, server: 127.0.0.1, port: 10001}
                - {name: Plain two, type: socks5, server: 127.0.0.1, port: 10002}
                proxy-groups:
                - {name: PROXY, type: select, proxies: [TIER]}
                - {name: TIER, type: select, proxies: [Plain one, Plain two]}
                rules: ['MATCH,PROXY']
            """.trimIndent())
            runBlocking {
                val profile = requireNotNull(dao.getProfileById(requireNotNull(fixtureId)))
                dao.updateProfile(profile.copy(lastUpdated = profile.lastUpdated + 1))
            }
            compose.waitUntil(15_000) { server("Plain two").isDisplayed() }
            server("Plain one").assertIsDisplayed()
            compose.onNodeWithText("Provider auto").assertDoesNotExist()
            compose.onNodeWithText("AUTO").assertDoesNotExist()
            compose.onNodeWithText("PROXY").assertDoesNotExist()
            compose.onNodeWithText("TIER").assertDoesNotExist()
            server("Plain two").performClick()
            compose.waitUntil(5000) { runBlocking { settings.settingsFlow.first().selectedNodeName == "Plain two" } }
        } finally {
            runBlocking {
                fixtureId?.let { id -> dao.getProfileById(id)?.let { dao.deleteProfile(it) } }
                if (previousProfile != null) dao.selectProfile(previousProfile.id) else dao.clearSelection()
                settings.updateAutoBalancerEnabled(previous.autoBalancerEnabled)
                settings.updateProxyMode(previous.proxyMode)
                settings.updateSelectedNodeName(previous.selectedNodeName)
            }
            file.delete()
        }
    }

    @Test fun localWireGuardImportRemainsVisibleAndSelectable() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dao = GlobalContext.get().get<ProfileDao>()
        val settings = GlobalContext.get().get<SettingsRepository>()
        val repository = GlobalContext.get().get<SubscriptionRepository>()
        val previous = runBlocking { settings.settingsFlow.first() }
        val previousProfile = runBlocking { dao.getSelectedProfile() }
        val imported = mutableListOf<ProfileEntity>()
        try {
            val source = instrumentation.context.assets.open("wireguard/wg-client-keepalive.conf")
                .bufferedReader().use { it.readText() }
            runBlocking {
                settings.updateAutoBalancerEnabled(false)
                settings.updateSelectedNodeName("")
                val download = SubscriptionDownload(UniversalConfigConverter.convertToMihomoYamlWithOutcome(source))
                imported += repository.addProfile("Local WireGuard", ProfileType.LOCAL, download).profile
                imported += repository.addProfile("Subscription fixture", ProfileType.REMOTE, download,
                    url = "https://subscription.example/config").profile
                dao.selectProfile(imported.first().id)
            }
            compose.waitForIdle()
            val later = context.getString(R.string.batt_later)
            if (compose.onAllNodesWithText(later).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithText(later).performClick()
            }
            compose.onNode(hasText(context.getString(R.string.nav_proxies)) and hasClickAction()).performClick()
            compose.waitUntil(15_000) { server("WireGuard").isDisplayed() }
            compose.onNodeWithText(context.getString(R.string.proxies_empty)).assertDoesNotExist()
            server("WireGuard").performClick()
            compose.waitUntil(5_000) { runBlocking { settings.settingsFlow.first().selectedNodeName == "WireGuard" } }
            saveScreen("wireguard-server-card.png")
            compose.onNode(hasText(context.getString(R.string.nav_profiles)) and hasClickAction()).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Subscription fixture").fetchSemanticsNodes().isNotEmpty() }
            saveScreen("profile-cards.png")
        } finally {
            runBlocking {
                for (profile in imported) {
                    dao.getProfileById(profile.id)?.let { dao.deleteProfile(it) }
                    File(profile.filePath).delete()
                }
                if (previousProfile != null) dao.selectProfile(previousProfile.id) else dao.clearSelection()
                settings.updateAutoBalancerEnabled(previous.autoBalancerEnabled)
                settings.updateSelectedNodeName(previous.selectedNodeName)
            }
        }
    }

    private fun saveScreen(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.waitForIdle()
        instrumentation.uiAutomation.waitForIdle(250, 5_000)
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try {
            File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun server(name: String) = compose.onNode(hasAnyDescendant(hasText(name)) and hasClickAction())
}

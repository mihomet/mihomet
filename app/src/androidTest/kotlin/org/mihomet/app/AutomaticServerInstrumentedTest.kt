package org.mihomet.app

import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.koin.core.context.GlobalContext
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.db.ProfileEntity
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.preferences.ProxyMode
import org.mihomet.app.data.preferences.SettingsRepository
import org.mihomet.app.ui.MainActivity
import java.io.File

/** The real Servers screen must offer AUTO without counting it as another node. */
class AutomaticServerInstrumentedTest {
    @get:Rule(order = 0)
    val permissionRule: TestRule = if (Build.VERSION.SDK_INT >= 33) {
        GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)
    } else TestRule { base, _ -> base }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dao get() = GlobalContext.get().get<ProfileDao>()
    private val settings get() = GlobalContext.get().get<SettingsRepository>()
    private var previousProfile: ProfileEntity? = null
    private lateinit var previousSettings: AppSettings
    private var insertedId = 0L
    private lateinit var file: File

    @Before fun setUp() {
        compose.waitForIdle()
        val later = context.getString(R.string.batt_later)
        if (compose.onAllNodesWithText(later).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithText(later).performClick()
        }
        file = File(context.cacheDir, "automatic-screen-test.yaml")
        file.writeText("""
            proxies:
            - {name: first-node, type: socks5, server: first.example, port: 1080}
            - {name: second-node, type: socks5, server: second.example, port: 1080}
        """.trimIndent())
        runBlocking {
            previousProfile = dao.getSelectedProfile()
            previousSettings = settings.settingsFlow.first()
            settings.updateSelectedNodeName("")
            settings.updateProxyMode(ProxyMode.RULE)
            settings.updateAutoBalancerEnabled(true)
            settings.updateAutoBalancerExcludes("")
            insertedId = dao.insertProfile(ProfileEntity(name = "Automatic screen test", type = ProfileType.LOCAL, filePath = file.absolutePath))
            dao.selectProfile(insertedId)
        }
        tab(R.string.nav_proxies).performClick()
        waitForAuto()
    }

    @After fun tearDown() = runBlocking {
        dao.getProfileById(insertedId)?.let { dao.deleteProfile(it) }
        previousProfile?.let { dao.selectProfile(it.id) }
        settings.updateSelectedNodeName(previousSettings.selectedNodeName)
        settings.updateProxyMode(previousSettings.proxyMode)
        settings.updateAutoBalancerEnabled(previousSettings.autoBalancerEnabled)
        settings.updateAutoBalancerExcludes(previousSettings.autoBalancerExcludes)
        file.delete()
        Unit
    }

    private fun tab(label: Int) = compose.onNode(hasText(context.getString(label)) and hasClickAction())
    private fun server(name: String) = compose.onNode(hasAnyDescendant(hasText(name)) and hasClickAction())
    private fun auto() = server("AUTO")
    private fun waitForAuto() {
        compose.waitUntil(15_000) {
            auto().isDisplayed()
        }
        compose.waitForIdle()
    }

    @Test fun automaticChoiceSurvivesProfileRefreshAndActivityRecreation() {
        auto().assertIsDisplayed().assertIsSelected()
        // There are two real nodes; AUTO must not turn this counter into three.
        compose.onNodeWithText("2").assertIsDisplayed()
        server("second-node").performClick()
        compose.waitUntil(5000) { runBlocking { settings.settingsFlow.first().selectedNodeName == "second-node" } }
        auto().assertIsNotSelected().performClick()
        compose.waitUntil(5000) { runBlocking { settings.settingsFlow.first().selectedNodeName == "AUTO" } }
        auto().assertIsSelected()
        runBlocking {
            val profile = requireNotNull(dao.getProfileById(insertedId))
            dao.updateProfile(profile.copy(lastUpdated = profile.lastUpdated + 1))
        }
        waitForAuto()
        auto().assertIsSelected()
        compose.activityRule.scenario.recreate()
        tab(R.string.nav_proxies).performClick()
        waitForAuto()
        auto().assertIsSelected()
        compose.onNodeWithText("2").assertIsDisplayed()
        File(context.getExternalFilesDir(null), "automatic-server.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        assertEquals("AUTO", runBlocking { settings.settingsFlow.first().selectedNodeName })
    }
}

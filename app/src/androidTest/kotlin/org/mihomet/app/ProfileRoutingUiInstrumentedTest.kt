package org.mihomet.app

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.mihomet.app.core.config.ProfileRoute
import org.mihomet.app.core.config.RouteMatch
import org.mihomet.app.core.config.RouteTarget
import org.mihomet.app.data.db.ProfileDao
import org.mihomet.app.data.db.ProfileEntity
import org.mihomet.app.data.db.ProfileType
import org.mihomet.app.data.preferences.ProfileRoutes
import org.mihomet.app.ui.MainActivity
import java.io.File

/** Runs on the disposable profile-routing AVD, including its small 320dp layout. */
class ProfileRoutingUiInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext
    private val store by lazy { ProfileRoutes(context) }
    private fun text(id: Int) = context.getString(id)
    private fun find(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.waitUntil(8000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        return compose.onAllNodes(matcher).onFirst()
    }
    private fun tap(id: Int) = find(hasText(text(id)) and hasClickAction()).apply {
        if (id != R.string.action_save) performScrollTo()
        performClick()
    }
    private fun choose(value: String) {
        // Search text can equal a result exactly. Only the option belongs to the dialog list.
        val list = hasScrollToIndexAction() and hasAnyAncestor(isDialog())
        val option = hasText(value) and hasClickAction() and hasAnyAncestor(list)
        find(list).performScrollToNode(hasText(value) and hasClickAction())
        find(option).assertIsDisplayed().performClick()
    }
    private fun capture(name: String) {
        compose.waitForIdle()
        val out = File(context.getExternalFilesDir(null), "route-screens").apply { mkdirs() }
        val image = checkNotNull(instrument.uiAutomation.takeScreenshot())
        try { File(out, "$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { image.recycle() }
    }
    private fun saved(id: Long, expected: List<ProfileRoute>) {
        compose.waitUntil(8000) { runBlocking { store.observe(id).first() } == expected }
        compose.waitForIdle()
    }

    @Test fun editChainAndAppAndSwitchProfile() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("proof_profileRoutes") == "true")
        check(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"))
        val dao = GlobalContext.get().get<ProfileDao>()
        val prior = runBlocking { dao.getSelectedProfile() }
        val file = File(context.filesDir, "route-ui.yaml").apply {
            writeText("""
                proxies:
                  - {name: Orbit, type: socks5, server: 127.0.0.1, port: 9091}
                  - {name: Delta, type: socks5, server: 127.0.0.1, port: 9092}
                rules: ['MATCH,DIRECT']
            """.trimIndent())
        }
        fun profile(name: String) = runBlocking { dao.insertProfile(ProfileEntity(name = name, filePath = file.path, type = ProfileType.LOCAL)) }
        val first = profile("Matrix A")
        val second = profile("Matrix B")
        val app = "org.mihomet.coreintegration.probe"
        val domain = ProfileRoute(RouteMatch.SUFFIX, "example.test", RouteTarget.CHAIN, listOf("Delta", "Orbit"))
        val pkg = ProfileRoute(RouteMatch.APPLICATION, app, RouteTarget.REJECT)
        try {
            runBlocking { dao.selectProfile(first) }
            compose.waitForIdle()
            val later = text(R.string.batt_later)
            if (compose.onAllNodesWithText(later).fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithText(later).performClick()
            find(hasText(text(R.string.nav_settings)) and hasClickAction()).performClick()
            tap(R.string.settings_routing_section)
            tap(R.string.nav_site_rules)
            find(hasText("Matrix A")).assertIsDisplayed()
            tap(R.string.route_new)
            find(hasSetTextAction()).performTextInput("example.test")
            compose.activityRule.scenario.onActivity { it.currentFocus?.clearFocus() }
            tap(R.string.route_target)
            choose(text(R.string.route_chain))
            for (name in listOf("Orbit", "Delta")) {
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text(R.string.route_add_hop)))
                tap(R.string.route_add_hop)
                choose(name)
            }
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription(text(R.string.route_move_down)) and isEnabled())
            find(hasContentDescription(text(R.string.route_move_down)) and isEnabled()).performScrollTo().performClick()
            // A configuration change must retain the unsaved match, target and ordered hops.
            compose.waitForIdle()
            compose.activityRule.scenario.recreate()
            find(hasText(text(R.string.action_save)) and hasClickAction()).assertIsDisplayed().assertIsEnabled()
            // Restored scroll offsets vary by API. Check both ends of the draft with bounded jumps,
            // including the actual content, before submitting anything to DataStore.
            val editor = compose.onNode(hasScrollToIndexAction())
            editor.performScrollToIndex(0)
            find(hasText(domain.value) and hasSetTextAction()).performScrollTo().assertIsDisplayed()
            capture("restored")
            editor.performScrollToIndex(2 + domain.hops.size)
            find(hasText(domain.hops.joinToString(" → "))).assertIsDisplayed()
            saved(first, emptyList())
            capture("chain")
            tap(R.string.action_save)
            saved(first, listOf(domain))
            tap(R.string.route_new)
            tap(R.string.route_match)
            choose(text(R.string.route_app))
            tap(R.string.route_pick_app)
            find(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextInput(app)
            compose.waitUntil(8000) {
                compose.onAllNodes(hasText(app) and hasAnyAncestor(hasScrollToIndexAction())).fetchSemanticsNodes().isNotEmpty()
            }
            choose(app)
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text(R.string.route_target)))
            tap(R.string.route_target)
            choose(text(R.string.route_block))
            tap(R.string.action_save)
            saved(first, listOf(domain, pkg))
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription(text(R.string.route_move_down)) and isEnabled())
            find(hasContentDescription(text(R.string.route_move_down)) and isEnabled()).performScrollTo().performClick()
            saved(first, listOf(pkg, domain))
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(2)
            find(hasContentDescription(text(R.string.route_enabled))).performScrollTo().performClick()
            val current = listOf(pkg.copy(enabled = false), domain)
            saved(first, current)
            capture("list")
            runBlocking { dao.selectProfile(second) }
            find(hasText("Matrix B")).assertIsDisplayed()
            // The empty state follows the header and the profile card, outside a small viewport.
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(2)
            find(hasText(text(R.string.route_no_rules))).assertIsDisplayed()
            saved(second, emptyList())
            runBlocking { dao.selectProfile(first) }
            find(hasText("Matrix A")).assertIsDisplayed()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(2)
            find(hasContentDescription(text(R.string.route_enabled))).assertIsOff()
            saved(first, current)
        } catch (failure: Throwable) {
            runCatching { android.util.Log.e("ProfileRoutesTest", compose.onRoot().printToString()) }
            runCatching { capture("failure") }
            throw failure
        } finally {
            runBlocking {
                prior?.let { dao.selectProfile(it.id) } ?: dao.clearSelection()
                for (id in listOf(first, second)) {
                    store.clear(id)
                    dao.getProfileById(id)?.let { dao.deleteProfile(it) }
                }
            }
            file.delete()
        }
    }
}

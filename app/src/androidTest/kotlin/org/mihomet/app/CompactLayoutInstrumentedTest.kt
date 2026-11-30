package org.mihomet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import android.graphics.Bitmap
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.mihomet.app.ui.components.D2BackHeader
import org.mihomet.app.ui.components.CountBadge
import org.mihomet.app.ui.screens.logs.LogLevelSelector
import org.mihomet.app.ui.design2.*
import org.mihomet.app.ui.theme.MihometTheme
import org.mihomet.app.ui.screens.dashboard.ConnectionHero
import org.mihomet.app.ui.screens.dashboard.DashboardUiState

class CompactLayoutInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun journalAtRegularWidth() = assertJournalFits(1f, 411.dp)
    @Test fun journalAtDefaultFontScale() = assertJournalFits(1f)
    @Test fun journalAtLargeFontScale() = assertJournalFits(1.5f)
    @Test fun journalAtMaximumFontScale() = assertJournalFits(2f)

    @Test fun connectingUsesSelectedAccent() {
        var expected = Color.Unspecified
        compose.setContent {
            MihometTheme(dynamicColor = false, darkTheme = false, accentColorId = "teal") {
                expected = MaterialTheme.colorScheme.primaryContainer
                ConnectionHero(DashboardUiState(isConnecting = true)) {}
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = compose.onNodeWithContentDescription(context.getString(R.string.action_cancel)).captureToImage()
        val pixel = image.toPixelMap()[image.width / 4, image.height / 2]
        assertEquals("Connecting must retain the selected primary accent", expected.toArgb(), pixel.toArgb())
    }

    @Test fun serverCounterSharesTheTitleRow() {
        compose.setContent {
            MihometTheme(dynamicColor = false) {
                D2ScreenTitle("Серверы", Modifier.width(320.dp).padding(16.dp)) { CountBadge(42) }
            }
        }
        val title = compose.onNodeWithText("Серверы").fetchSemanticsNode().boundsInRoot
        val counter = compose.onNodeWithText("42").fetchSemanticsNode().boundsInRoot
        assertEquals("Counter and title must be vertically aligned", title.center.y, counter.center.y, 1f)
    }

    @Test fun settingsRootTitleKeepsItsOriginalPosition() {
        compose.setContent {
            MihometTheme(dynamicColor = false) {
                Box(Modifier.width(320.dp)) {
                    Column(Modifier.testTag("original"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth()) {}
                        androidx.compose.material3.Text("Настройки", style = MaterialTheme.typography.headlineMedium,
                            modifier = Modifier.padding(vertical = 4.dp))
                    }
                    Box(Modifier.testTag("current")) {
                        D2ScreenTitle("Настройки", Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
        val original = compose.onNode(hasText("Настройки") and hasAnyAncestor(hasTestTag("original"))).fetchSemanticsNode().boundsInRoot
        val current = compose.onNode(hasText("Настройки") and hasAnyAncestor(hasTestTag("current"))).fetchSemanticsNode().boundsInRoot
        assertEquals("Settings root heading must not move", original.top, current.top, 0.5f)
    }

    private fun assertJournalFits(fontScale: Float, width: Dp = 320.dp) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var selected by mutableStateOf("all")
        var selections = 0
        fun label(id: Int) = context.getString(R.string.logs_level_filter, context.getString(id))
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MihometTheme(dynamicColor = false) {
                    Column(Modifier.width(width).padding(16.dp)) {
                        D2BackHeader("Журнал", "Назад", {}) {
                            D2IconAction(Icons.Default.ContentCopy, "Копировать", {})
                            Spacer(Modifier.width(10.dp))
                            D2IconAction(Icons.Default.Share, "Поделиться", {})
                            Spacer(Modifier.width(10.dp))
                            D2IconAction(Icons.Default.Delete, "Очистить", {})
                        }
                        LogLevelSelector(selected, { selected = it; selections++ })
                    }
                }
            }
        }
        compose.waitForIdle()
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(context.getExternalFilesDir(null), "compact-$fontScale-${width.value}.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        val title = compose.onNodeWithText("Журнал").fetchSemanticsNode().boundsInRoot
        val back = compose.onNodeWithContentDescription("Назад").fetchSemanticsNode().boundsInRoot
        assertEquals("Heading must be beside Back, above any wrapped actions", back.center.y, title.center.y, 1f)
        val copy = compose.onNodeWithContentDescription("Копировать").fetchSemanticsNode().boundsInRoot
        if (kotlin.math.abs(copy.center.y - title.center.y) < 1f) {
            assertTrue("Actions must have space after the heading", copy.left > title.right + 1f)
        } else {
            assertTrue("Wrapped actions must be below the heading", copy.top >= title.bottom)
        }
        val titleLayout = textLayouts("Журнал").single()
        // Intrinsic FlowRow measurement can flag fractional paragraph-width overflow;
        // check the actual rendered line and ellipsis, including height clipping.
        assertFalse(titleLayout.didOverflowHeight)
        assertFalse(titleLayout.isLineEllipsized(0))
        assertTrue("Heading text must fit its measured width",
            titleLayout.getLineRight(0) <= titleLayout.size.width + 0.5f)
        assertEquals(1, textLayouts("Журнал").single().lineCount)
        compose.onNodeWithText(label(R.string.logs_level_all)).assertIsDisplayed()
        assertFalse(textLayouts(label(R.string.logs_level_all)).single().hasVisualOverflow)
        compose.onNodeWithText(context.getString(R.string.logs_level_warning)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.logs_level_all)).performClick()
        listOf(R.string.logs_level_all, R.string.logs_level_info, R.string.logs_level_warning,
            R.string.logs_level_error, R.string.logs_level_debug).forEach { id ->
            compose.onNodeWithText(context.getString(id)).assertIsDisplayed()
        }
        assertEquals("Opening the selector must not change the value", 0, selections)
        compose.onNodeWithText(context.getString(R.string.logs_level_error)).performClick()
        compose.onNodeWithText(label(R.string.logs_level_error)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.logs_level_warning)).assertDoesNotExist()
        assertEquals("error", selected)
        assertEquals(1, selections)
    }

    private fun textLayouts(text: String): List<TextLayoutResult> =
        compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().flatMap { node ->
            val results = mutableListOf<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            results
        }
}

package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Test
import org.mihomet.app.service.WidgetSize

class WidgetSizeTest {
    @Test
    fun `resizing chooses a layout that fits both dimensions`() {
        val cases = listOf(
            Triple(48f, 48f, WidgetSize.TILE),
            Triple(80f, 110f, WidgetSize.TILE),
            Triple(120f, 48f, WidgetSize.TILE),
            Triple(140f, 48f, WidgetSize.STRIP),
            Triple(300f, 80f, WidgetSize.STRIP),
            Triple(96f, 110f, WidgetSize.PORTRAIT),
            Triple(170f, 400f, WidgetSize.PORTRAIT),
            Triple(180f, 132f, WidgetSize.CARD),
            Triple(500f, 200f, WidgetSize.CARD),
            Triple(280f, 220f, WidgetSize.EXPANDED),
            Triple(600f, 480f, WidgetSize.EXPANDED)
        )
        for ((width, height, expected) in cases) {
            val actual = WidgetSize.forBounds(width, height)
            assertEquals("${width}x$height", expected, actual)
        }
    }
}

package org.mihomet.app.service

/** Content breakpoints in dp; the launcher still owns the cell grid and outer bounds. */
internal enum class WidgetSize(val minWidth: Float, val minHeight: Float) {
    TILE(48f, 48f),
    STRIP(140f, 48f),
    PORTRAIT(96f, 110f),
    CARD(180f, 132f),
    EXPANDED(280f, 220f);

    companion object {
        fun forBounds(width: Float, height: Float): WidgetSize = when {
            width >= EXPANDED.minWidth && height >= EXPANDED.minHeight -> EXPANDED
            width >= CARD.minWidth && height >= CARD.minHeight -> CARD
            width >= PORTRAIT.minWidth && height >= PORTRAIT.minHeight -> PORTRAIT
            width >= STRIP.minWidth -> STRIP
            else -> TILE
        }
    }
}

package org.mihomet.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.core.shouldCopyBundledCore

class CoreUpgradeSelectionTest {
    private val previous = "core-v1.19.34-mihomet.1"
    private val current = "v1.19.35-mihomet.2"

    @Test
    fun `old downloaded root does not pin the previous APK generation`() {
        assertTrue(shouldCopyBundledCore(previous, current, 68_550_232, 69_415_840))
        assertTrue(shouldCopyBundledCore(previous, current, 100, 100))
    }

    @Test
    fun `fork revision orders releases numerically even for equal size images`() {
        val later = "core-v1.19.35-mihomet.10"
        assertTrue(shouldCopyBundledCore(current, later, 100, 100))
        assertFalse(shouldCopyBundledCore(later, current, 100, 120))
    }

    @Test
    fun `release tag and runtime version of the same release allow damaged copy repair`() {
        assertTrue(shouldCopyBundledCore("core-$current", current, 1, 100))
        assertFalse(shouldCopyBundledCore("core-$current", current, 100, 100))
    }

    @Test
    fun `newer installed root survives older bundled and separate VPN core`() {
        assertFalse(shouldCopyBundledCore(current, previous, 69_415_840, 68_550_232))
    }
}

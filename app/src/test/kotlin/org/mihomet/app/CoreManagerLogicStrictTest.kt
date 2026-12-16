package org.mihomet.app

import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.AppException
import org.mihomet.app.core.shouldCopyBundledCore

class CoreManagerLogicStrictTest {
    private val bundled = "v1.19.35-mihomet.2"
    private val updated = "v1.19.35-mihomet.3"

    @Test fun `first bootstrap with no installed binary always provisions the bundled candidate`() {
        assertTrue(shouldCopyBundledCore(null, bundled, 0, 100))
        assertTrue(shouldCopyBundledCore(updated, bundled, -1, 100))
    }

    @Test fun `actual version must be known before overwriting a nonempty install`() {
        for ((installed, bundle) in listOf(null to bundled, updated to null, "v1.19.13" to bundled)) {
            for (size in listOf(1L, 100L)) {
                assertTrue(runCatching { shouldCopyBundledCore(installed, bundle, size, 100) }.exceptionOrNull() is AppException)
            }
        }
    }

    @Test fun `same installed release repairs unequal bytes or size`() {
        assertTrue(shouldCopyBundledCore(bundled, bundled, 1, 100))
        assertTrue(shouldCopyBundledCore(bundled, bundled, 100, 100, sameDigest = false))
        assertFalse(shouldCopyBundledCore(bundled, bundled, 100, 100))
    }

    @Test fun `newer downloaded core is never rolled back even when sizes differ`() {
        assertFalse(shouldCopyBundledCore(updated, bundled, 1, 100))
        assertFalse(shouldCopyBundledCore(updated, bundled, 100, 100))
    }
}

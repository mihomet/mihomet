package org.mihomet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.AppException
import org.mihomet.app.core.capabilities.CapabilityDiscovery
import org.mihomet.app.core.update.CoreVersion
import org.mihomet.app.core.update.CoreVersions

class CoreVersionTest {
    @Test fun `release and executable labels normalize and include fork revision`() {
        val version = CoreVersion.parse("core-v1.19.35-mihomet.2")!!
        assertEquals(version, CoreVersion.parse("v1.19.35-mihomet.2"))
        assertEquals(version, CoreVersion.parse("1.19.35-mihomet.2"))
        assertTrue(CoreVersion.parse("v1.19.35-mihomet.10")!! > version)
        for (bad in listOf("v1.19.35", "xv1.19.35-mihomet.2", "v1.19.35-mihomet.02", "v1.19.35-mihomet.-1",
            "v1.19.35-mihomet.999999999999999", "v1.19.35-mihomet.2-tail", "v1.19.35-mihomet.2 PRIVATE")) {
            assertNull(bad, CoreVersion.parse(bad))
        }
    }

    @Test fun `download floor includes bundled and installed images while equal reinstall is permitted`() {
        val old = CoreVersion.parse("v1.19.34-mihomet.1")!!
        val new = CoreVersion.parse("v1.19.35-mihomet.2")!!
        for (versions in listOf(CoreVersions(new, old), CoreVersions(old, new), CoreVersions(new, null))) {
            assertEquals(new, versions.root)
            assertEquals(new, versions.requireInstallable("core-$new"))
            for (bad in listOf(old.toString(), "PRIVATE", "v1.19.35-mihomet.1")) {
                assertTrue(runCatching { versions.requireInstallable(bad) }.exceptionOrNull() is AppException)
            }
        }
    }

    @Test fun `bounded version discovery rejects banner noise stderr failed commands and floods`() = runBlocking {
        suspend fun read(script: String) = CapabilityDiscovery.version(listOf("/bin/sh", "-c", script))
        assertEquals(CoreVersion.parse("v1.19.35-mihomet.2"), read("echo 'Mihomo Meta v1.19.35-mihomet.2 linux amd64'"))
        for (script in listOf("echo 'PRIVATE v1.19.35-mihomet.2'", "echo 'Mihomo Meta v1.19.35-mihomet.2'; exit 1",
            "echo 'Mihomo Meta v1.19.35-mihomet.2'; echo PRIVATE >&2", "while :; do echo overflow; done")) {
            assertTrue(script, runCatching { read(script) }.exceptionOrNull() is AppException)
        }
    }
}

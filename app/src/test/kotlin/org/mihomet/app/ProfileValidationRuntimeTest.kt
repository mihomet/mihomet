package org.mihomet.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mihomet.app.data.preferences.AppSettings
import org.mihomet.app.data.subs.ProfileValidation
import java.nio.file.Files

class ProfileValidationRuntimeTest {
    @Test fun `invalid feature override rejects refreshed YAML before stored bytes or metadata change`() {
        val profile = "proxies: [{name: node, type: direct}]\nrules: ['MATCH,DIRECT']\n"
        val patch = """xray-observatories:
  observer:
    mode: basic
    subject-selector: [missing]
    max-nodes: 1
proxy-groups:
  - name: choose
    type: load-balance
    strategy: least-load
    fallback: DIRECT
    least-load: {observatory: observer, selector: [missing]}
"""
        val settings = AppSettings(controllerSecret = "test-only-secret")
        assertTrue(ProfileValidation.isValidRuntime(profile, settings))

        val directory = Files.createTempDirectory("refresh-validation").toFile()
        try {
            val storedFile = directory.resolve("profile.yaml").apply { writeText(profile) }
            val metadataBefore = "row-version=17; lastUpdated=1234; quota=9000"
            val metadata = directory.resolve("metadata.txt").apply { writeText(metadataBefore) }

            assertFalse(ProfileValidation.isValidRuntime(profile, settings, patch))

            assertTrue(storedFile.readText() == profile)
            assertTrue(metadata.readText() == metadataBefore)
        } finally {
            directory.deleteRecursively()
        }
    }
}

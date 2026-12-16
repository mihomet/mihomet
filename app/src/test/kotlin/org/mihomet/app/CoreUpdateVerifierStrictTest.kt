package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.update.CoreUpdateVerifier
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/**
 * Strict tests for the runtime core-update verification chain (audit P0 §1.2).
 *
 * The chain is pure JVM (JCA only): manifest signature (RSA-4096 SHA256withRSA
 * against the embedded public key) → manifest sanity → app compatibility → exact size + sha256 of the
 * downloaded binary. The updater must install NOTHING unless every step passes.
 */
class CoreUpdateVerifierStrictTest {

    private lateinit var testPublicKeyBase64: String
    private lateinit var testPrivateKey: java.security.PrivateKey

    @Before
    fun setUp() {
        // Fresh 2048-bit test keypair (verification logic is size-agnostic; the
        // embedded release key is RSA-4096 and is checked separately below).
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val keyPair = generator.generateKeyPair()
        testPrivateKey = keyPair.private
        testPublicKeyBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)
    }

    private fun sign(bytes: ByteArray, key: java.security.PrivateKey = testPrivateKey): ByteArray =
        Signature.getInstance("SHA256withRSA").apply {
            initSign(key)
            update(bytes)
        }.sign()

    private fun buildManifest(sha: String, size: Long): ByteArray = """
        {
          "schema": 1,
          "version": "core-v1.19.33-mihomet.4",
          "minAppVersion": "1.2.0",
          "artifacts": {
            "arm64-v8a":   { "file": "libmihomo-arm64-v8a.so",   "sha256": "$sha", "size": $size },
            "armeabi-v7a": { "file": "libmihomo-armeabi-v7a.so", "sha256": "$sha", "size": $size },
            "x86_64":      { "file": "libmihomo-x86_64.so",      "sha256": "$sha", "size": $size }
          }
        }
    """.trimIndent().toByteArray(Charsets.UTF_8)

    // ---------------------------------------------------------------------
    // Embedded release public key
    // ---------------------------------------------------------------------

    @Test
    fun `embedded public key parses as RSA-4096`() {
        val key = CoreUpdateVerifier.parsePublicKey(CoreConstants.CORE_UPDATE_PUBLIC_KEY_B64).getOrThrow()
        assertEquals("RSA", key.algorithm)
        assertEquals(4096, (key as RSAPublicKey).modulus.bitLength())
    }

    @Test
    fun `embedded public key verifies the published core manifest fixture`() {
        val proof = requireNotNull(javaClass.getResourceAsStream("/core-update/manifest.json"))
            .use { it.readBytes() }
        val signature = requireNotNull(javaClass.getResourceAsStream("/core-update/manifest.json.sig"))
            .use { it.readBytes() }
        CoreUpdateVerifier.verifySignature(proof, signature, CoreConstants.CORE_UPDATE_PUBLIC_KEY_B64).getOrThrow()
        val manifest = CoreUpdateVerifier.parseManifest(proof).getOrThrow()
        // This saved signed release remains a trust fixture when a new bundle is qualified.
        CoreUpdateVerifier.checkManifestVersion(manifest, "core-v1.19.34-mihomet.1").getOrThrow()
        assertTrue(CoreUpdateVerifier.checkManifestVersion(manifest, "core-v0.0.0-mihomet.0").isFailure)
        assertEquals("1.3.10-beta1", manifest.minAppVersion)
        assertEquals(CoreUpdateVerifier.SUPPORTED_ABIS, manifest.artifacts.keys)
        for (abi in CoreUpdateVerifier.SUPPORTED_ABIS) {
            assertEquals("libmihomo-$abi.so", CoreUpdateVerifier.selectArtifact(manifest, abi).getOrThrow().file)
        }
        CoreUpdateVerifier.checkAppCompatibility(manifest, BuildConfig.VERSION_NAME).getOrThrow()
        assertTrue(CoreUpdateVerifier.checkAppCompatibility(manifest, "1.3.9").isFailure)
        assertEquals(BuildConfig.MIHOMO_CORE_VERSION, org.mihomet.app.ui.screens.settings.SettingsUiState().coreVersion)
        assertTrue(
            CoreUpdateVerifier.verifySignature(
                proof + byteArrayOf(0), signature, CoreConstants.CORE_UPDATE_PUBLIC_KEY_B64
            ).isFailure
        )
    }

    @Test
    fun `rotated core minimum requires the new client`() {
        val manifest = CoreUpdateVerifier.CoreManifest(minAppVersion = "1.3.10-beta1")
        assertTrue(CoreUpdateVerifier.checkAppCompatibility(manifest, "1.3.9").isFailure)
        CoreUpdateVerifier.checkAppCompatibility(manifest, "1.3.10-beta1").getOrThrow()
        CoreUpdateVerifier.checkAppCompatibility(manifest, "1.3.10").getOrThrow()
    }

    @Test
    fun `embedded public key rejects a foreign signature`() {
        // Manifest signed by an attacker key must NOT verify against the embedded key.
        val attacker = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val manifest = "{\"schema\":1,\"version\":\"x\",\"artifacts\":{}}".toByteArray()
        val forged = sign(manifest, attacker.private)

        val result = CoreUpdateVerifier.verifySignature(
            manifest, forged, CoreConstants.CORE_UPDATE_PUBLIC_KEY_B64
        )
        assertTrue("forged signature must be refused", result.isFailure)
    }

    // ---------------------------------------------------------------------
    // Signature verification
    // ---------------------------------------------------------------------

    @Test
    fun `valid signature verifies against the matching public key`() {
        val manifest = "{\"schema\":1,\"version\":\"v1\",\"artifacts\":{}}".toByteArray()
        val signature = sign(manifest)
        assertTrue(CoreUpdateVerifier.verifySignature(manifest, signature, testPublicKeyBase64).isSuccess)
    }

    @Test
    fun `tampered manifest fails signature verification`() {
        val manifest = "{\"schema\":1,\"version\":\"v1\",\"artifacts\":{}}".toByteArray()
        val signature = sign(manifest)
        val tampered = "{\"schema\":1,\"version\":\"v1-evil\",\"artifacts\":{}}".toByteArray()
        assertTrue(CoreUpdateVerifier.verifySignature(tampered, signature, testPublicKeyBase64).isFailure)
    }

    @Test
    fun `wrong key or garbage signature fails`() {
        val manifest = "{\"schema\":1}".toByteArray()
        val other = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        assertTrue(
            CoreUpdateVerifier.verifySignature(manifest, sign(manifest), Base64.getEncoder().encodeToString(other.public.encoded)).isFailure
        )
        assertTrue(CoreUpdateVerifier.verifySignature(manifest, "not-a-signature".toByteArray(), testPublicKeyBase64).isFailure)
    }

    // ---------------------------------------------------------------------
    // Manifest parsing
    // ---------------------------------------------------------------------

    @Test
    fun `parseManifest accepts a valid schema-1 manifest`() {
        val bytes = "{\"schema\":1,\"version\":\"core-v1\",\"artifacts\":{\"arm64-v8a\":{\"file\":\"a.so\",\"sha256\":\"${"a".repeat(64)}\",\"size\":10}}}".toByteArray()
        val manifest = CoreUpdateVerifier.parseManifest(bytes).getOrThrow()
        assertEquals("core-v1", manifest.version)
        assertEquals("a.so", manifest.artifacts.getValue("arm64-v8a").file)
    }

    @Test
    fun `parseManifest refuses unknown schema missing version or empty artifacts`() {
        val badSchema = "{\"schema\":2,\"version\":\"x\",\"artifacts\":{\"a\":{\"file\":\"f\",\"sha256\":\"${"a".repeat(64)}\",\"size\":1}}}".toByteArray()
        val noVersion = "{\"schema\":1,\"artifacts\":{\"a\":{\"file\":\"f\",\"sha256\":\"${"a".repeat(64)}\",\"size\":1}}}".toByteArray()
        val noArtifacts = "{\"schema\":1,\"version\":\"x\"}".toByteArray()
        val garbage = "not json at all".toByteArray()

        assertTrue(CoreUpdateVerifier.parseManifest(badSchema).isFailure)
        assertTrue(CoreUpdateVerifier.parseManifest(noVersion).isFailure)
        assertTrue(CoreUpdateVerifier.parseManifest(noArtifacts).isFailure)
        assertTrue(CoreUpdateVerifier.parseManifest(garbage).isFailure)
    }

    @Test
    fun `checkManifestVersion enforces the release tag`() {
        val manifest = CoreUpdateVerifier.CoreManifest(
            schema = 1,
            version = "core-v1.19.33-mihomet.4",
            artifacts = mapOf("arm64-v8a" to CoreUpdateVerifier.CoreArtifact("a.so", "a".repeat(64), 1))
        )
        assertTrue(CoreUpdateVerifier.checkManifestVersion(manifest, "core-v1.19.33-mihomet.4").isSuccess)
        assertTrue(CoreUpdateVerifier.checkManifestVersion(manifest, "core-v1.19.33-mihomet.3").isFailure)
    }

    // ---------------------------------------------------------------------
    // Signed minimum app version
    // ---------------------------------------------------------------------

    @Test
    fun `checkAppCompatibility preserves manifests without a minimum app version`() {
        val manifest = CoreUpdateVerifier.parseManifest(
            """{"schema":1,"version":"core-v1","artifacts":{"arm64-v8a":{"file":"a.so","sha256":"${"a".repeat(64)}","size":1}}}""".toByteArray()
        ).getOrThrow()
        assertNull(manifest.minAppVersion)
        assertTrue(CoreUpdateVerifier.checkAppCompatibility(manifest, "1.0.0").isSuccess)
        assertTrue(CoreUpdateVerifier.checkAppCompatibility(manifest, "legacy-build").isSuccess)
    }

    @Test
    fun `checkAppCompatibility accepts equal and newer apps and refuses older apps`() {
        val manifest = CoreUpdateVerifier.CoreManifest(minAppVersion = "1.3.9")
        for (current in listOf("1.3.9", "1.3.10", "1.10.0", "2.0.0")) {
            assertTrue(current, CoreUpdateVerifier.checkAppCompatibility(manifest, current).isSuccess)
        }
        for (current in listOf("1.3.8", "1.2.99", "0.99.99")) {
            assertTrue(current, CoreUpdateVerifier.checkAppCompatibility(manifest, current).isFailure)
        }
        assertTrue(
            CoreUpdateVerifier.checkAppCompatibility(manifest.copy(minAppVersion = "1.3.10"), "1.3.9").isFailure
        )
    }

    @Test
    fun `checkAppCompatibility permits app version prefixes whitespace and build metadata`() {
        val manifest = CoreUpdateVerifier.CoreManifest(minAppVersion = " v1.3.9+build.001 ")
        for (current in listOf("1.3.9", " V1.3.9+other.002 ", "v1.3.10")) {
            assertTrue(current, CoreUpdateVerifier.checkAppCompatibility(manifest, current).isSuccess)
        }
    }

    @Test
    fun `checkAppCompatibility follows semantic prerelease precedence`() {
        val versions = listOf(
            "1.3.9-alpha", "1.3.9-alpha.1", "1.3.9-alpha.beta", "1.3.9-beta",
            "1.3.9-beta.2", "1.3.9-beta.11", "1.3.9-rc.1", "1.3.9"
        )
        for ((requiredIndex, minimum) in versions.withIndex()) {
            val manifest = CoreUpdateVerifier.CoreManifest(minAppVersion = minimum)
            for ((currentIndex, current) in versions.withIndex()) {
                assertEquals(
                    "$current compared with $minimum", currentIndex >= requiredIndex,
                    CoreUpdateVerifier.checkAppCompatibility(manifest, current).isSuccess
                )
            }
        }
        assertTrue(
            CoreUpdateVerifier.checkAppCompatibility(
                CoreUpdateVerifier.CoreManifest(minAppVersion = "1.3.9"), "1.3.10-alpha.1"
            ).isSuccess
        )
    }

    @Test
    fun `checkAppCompatibility compares numeric identifiers without overflow`() {
        val older = "9".repeat(40)
        val newer = "1" + "0".repeat(40)
        for ((minimum, current) in listOf(
            "$older.0.0" to "$newer.0.0",
            "1.$older.0" to "1.$newer.0",
            "1.3.$older" to "1.3.$newer",
            "1.3.9-rc.$older" to "1.3.9-rc.$newer",
            "1.3.9-$newer" to "1.3.9-alpha"
        )) {
            assertTrue(
                "$current must meet $minimum",
                CoreUpdateVerifier.checkAppCompatibility(
                    CoreUpdateVerifier.CoreManifest(minAppVersion = minimum), current
                ).isSuccess
            )
            assertTrue(
                "$minimum must not meet $current",
                CoreUpdateVerifier.checkAppCompatibility(
                    CoreUpdateVerifier.CoreManifest(minAppVersion = current), minimum
                ).isFailure
            )
        }
    }

    @Test
    fun `checkAppCompatibility permits valid hyphenated and alphanumeric identifiers`() {
        for (version in listOf("1.3.9-0", "1.3.9-01a", "1.3.9--1", "1.3.9-a-b+build-001.00")) {
            assertTrue(
                version,
                CoreUpdateVerifier.checkAppCompatibility(
                    CoreUpdateVerifier.CoreManifest(minAppVersion = version), version
                ).isSuccess
            )
        }
        assertTrue(
            CoreUpdateVerifier.checkAppCompatibility(
                CoreUpdateVerifier.CoreManifest(minAppVersion = "1.3.9-0"), "1.3.9--1"
            ).isSuccess
        )
    }

    @Test
    fun `checkAppCompatibility refuses malformed declared limits and installed versions`() {
        val manifest = CoreUpdateVerifier.CoreManifest(minAppVersion = "1.3.9")
        val malformed = listOf(
            "", " ", "latest", "v", "1", "1.3", "1.3.9.0", "1.3.9 (Bundled)",
            "01.3.9", "1.03.9", "1.3.09", "1.3.9-", "1.3.9-01", "1.3.9-rc.01",
            "1.3.9-rc..1", "1.3.9-rc.", "1.3.9-rc_1", "1.3.9+", "1.3.9+build..1",
            "1.3.9+build.", "1.3.9+build_1", "1.3.9+build+1", "1.3.9\n1.3.10", "١.3.9"
        )
        for (version in malformed) {
            assertTrue(
                "declared minimum '$version' must fail closed",
                CoreUpdateVerifier.checkAppCompatibility(manifest.copy(minAppVersion = version), "1.3.9").isFailure
            )
            assertTrue(
                "installed version '$version' must fail closed",
                CoreUpdateVerifier.checkAppCompatibility(manifest, version).isFailure
            )
        }
    }

    // ---------------------------------------------------------------------
    // Artifact selection + binary integrity
    // ---------------------------------------------------------------------

    @Test
    fun `deviceArtifactKey maps device ABIs to manifest keys`() {
        assertEquals("arm64-v8a", CoreUpdateVerifier.deviceArtifactKey("arm64-v8a"))
        assertEquals("armeabi-v7a", CoreUpdateVerifier.deviceArtifactKey("armeabi-v7a"))
        assertEquals("x86_64", CoreUpdateVerifier.deviceArtifactKey("x86_64"))
        assertNull(CoreUpdateVerifier.deviceArtifactKey(null))
    }

    @Test
    fun `deviceArtifactKey rejects 32-bit x86 aliases and unknown ABI names`() {
        for (abi in listOf(
            "x86", "i386", "i686", "amd64", "x64", "aarch64", "arm64", "arm64-v9a",
            "armeabi", "v7a", "armv7", "mips", "mips64", "riscv64", "", " ",
            "ARM64-V8A", " arm64-v8a", "x86_64 ", "not-x86_64", "unknown-armeabi-v7a"
        )) {
            assertNull(abi, CoreUpdateVerifier.deviceArtifactKey(abi))
        }
    }

    @Test
    fun `selectArtifact refuses missing ABI malformed sha256 missing file or zero size`() {
        val good = CoreUpdateVerifier.CoreArtifact("lib.so", "a".repeat(64), 100)
        val manifest = CoreUpdateVerifier.CoreManifest(
            schema = 1, version = "v", artifacts = mapOf("arm64-v8a" to good)
        )
        assertEquals("lib.so", CoreUpdateVerifier.selectArtifact(manifest, "arm64-v8a").getOrThrow().file)
        assertTrue(CoreUpdateVerifier.selectArtifact(manifest, "x86_64").isFailure)

        val badSha = manifest.copy(artifacts = mapOf("arm64-v8a" to good.copy(sha256 = "zz")))
        assertTrue(CoreUpdateVerifier.selectArtifact(badSha, "arm64-v8a").isFailure)
        val noFile = manifest.copy(artifacts = mapOf("arm64-v8a" to good.copy(file = "")))
        assertTrue(CoreUpdateVerifier.selectArtifact(noFile, "arm64-v8a").isFailure)
        val zeroSize = manifest.copy(artifacts = mapOf("arm64-v8a" to good.copy(size = 0)))
        assertTrue(CoreUpdateVerifier.selectArtifact(zeroSize, "arm64-v8a").isFailure)
    }

    @Test
    fun `verifyBinary enforces exact size and sha256`() {
        val binary = ByteArray(128) { (it % 251).toByte() }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(binary)
            .joinToString("") { "%02x".format(it) }
        val manifest = CoreUpdateVerifier.CoreManifest(
            schema = 1,
            version = "v",
            artifacts = mapOf("arm64-v8a" to CoreUpdateVerifier.CoreArtifact("a.so", sha, binary.size.toLong()))
        )

        // Exact match passes and returns the artifact
        val artifact = CoreUpdateVerifier.verifyBinary(manifest, "arm64-v8a", binary).getOrThrow()
        assertEquals(sha, artifact.sha256)

        // Truncated binary must NEVER pass (audit: no truncated binary may be installed)
        assertTrue(
            "truncated binary must be refused",
            CoreUpdateVerifier.verifyBinary(manifest, "arm64-v8a", binary.copyOf(binary.size - 1)).isFailure
        )
        // One flipped byte must be caught by sha256
        val flipped = binary.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertTrue(CoreUpdateVerifier.verifyBinary(manifest, "arm64-v8a", flipped).isFailure)
    }

    // ---------------------------------------------------------------------
    // End-to-end: manifest → sign → verify → integrity (the release pipeline shape)
    // ---------------------------------------------------------------------

    @Test
    fun `full chain mirrors the release pipeline and catches any tampering`() {
        val binary = ByteArray(1024) { (it % 256).toByte() }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(binary)
            .joinToString("") { "%02x".format(it) }
        val manifestBytes = buildManifest(sha, binary.size.toLong())
        val signature = sign(manifestBytes)

        // 1. signature
        CoreUpdateVerifier.verifySignature(manifestBytes, signature, testPublicKeyBase64).getOrThrow()
        // 2. parse
        val manifest = CoreUpdateVerifier.parseManifest(manifestBytes).getOrThrow()
        // 3. tag
        CoreUpdateVerifier.checkManifestVersion(manifest, "core-v1.19.33-mihomet.4").getOrThrow()
        // 4. signed app-version compatibility
        CoreUpdateVerifier.checkAppCompatibility(manifest, "1.3.9").getOrThrow()
        assertTrue(CoreUpdateVerifier.checkAppCompatibility(manifest, "1.1.9").isFailure)
        val loweredMinimum = manifestBytes.toString(Charsets.UTF_8)
            .replace("\"minAppVersion\": \"1.2.0\"", "\"minAppVersion\": \"1.0.0\"")
            .toByteArray(Charsets.UTF_8)
        assertTrue(CoreUpdateVerifier.verifySignature(loweredMinimum, signature, testPublicKeyBase64).isFailure)
        // 5. integrity
        val artifact = CoreUpdateVerifier.verifyBinary(manifest, "arm64-v8a", binary).getOrThrow()
        assertEquals("libmihomo-arm64-v8a.so", artifact.file)

        // Any byte flip in the manifest must break the signature (the sha256 inside
        // it is then untrusted and the update is refused before download).
        val tamperedManifest = manifestBytes.copyOf().also { it[10] = 'x'.code.toByte() }
        assertTrue(
            CoreUpdateVerifier.verifySignature(tamperedManifest, signature, testPublicKeyBase64).isFailure
        )
    }

    @Test
    fun `openssl-style raw signature format is accepted`() {
        // scripts/sign-core-manifest.sh emits RAW PKCS#1 v1.5 signature bytes
        // (openssl dgst -sha256 -sign); java.security.Signature.sign() produces the
        // same encoding — this test documents the contract.
        val manifest = "{\"schema\":1}".toByteArray()
        val raw = sign(manifest)
        assertEquals(256, raw.size) // 2048-bit key → 256-byte raw signature
        assertTrue(CoreUpdateVerifier.verifySignature(manifest, raw, testPublicKeyBase64).isSuccess)
    }

    // ---------------------------------------------------------------------
    // Download URL pinning (defense in depth)
    // ---------------------------------------------------------------------

    @Test
    fun `only mihomet core GitHub URLs are trusted for downloads`() {
        assertTrue(
            CoreUpdateVerifier.isTrustedCoreUrl(
                "https://github.com/mihomet/core/releases/download/core-v1.19.33-mihomet.4/libmihomo-arm64-v8a.so"
            )
        )
        assertTrue(
            CoreUpdateVerifier.isTrustedCoreUrl(
                "https://api.github.com/repos/mihomet/core/releases/latest"
            )
        )
        // A tampered API response must not redirect the fetch elsewhere
        assertFalse(CoreUpdateVerifier.isTrustedCoreUrl("https://evil.example/libmihomo.so"))
        assertFalse(CoreUpdateVerifier.isTrustedCoreUrl("http://github.com/mihomet/core/releases/download/x/y"))
        assertFalse(
            CoreUpdateVerifier.isTrustedCoreUrl(
                "https://github.com/MetaCubeX/mihomo/releases/download/v1.19.33/mihomo-android-arm64-v8a.gz"
            )
        )
        assertFalse(CoreUpdateVerifier.isTrustedCoreUrl(""))
    }
}

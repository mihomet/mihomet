package org.mihomet.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.CoreConstants
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.capabilities.CapabilityDiscovery
import org.mihomet.app.core.capabilities.CoreCapabilities
import org.mihomet.app.core.capabilities.CoreRequirements
import org.mihomet.app.core.config.ConfigGenerator
import org.mihomet.app.core.config.ConverterSupport
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.data.preferences.AppSettings
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.ConnectException
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The pinned core may support balancing but not the additional DNS contract. */
@RunWith(AndroidJUnit4::class)
class DnsPolicyInstrumentedTest {
    @Test fun installedImageEnforcesImportedDnsPolicyOrRefusesBeforeLaunch(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        val manager = CoreManager(context)
        val required = mapOf(CoreCapabilities.DNS_NON_IP to 1L, CoreCapabilities.DNS_CAPTURE to 1L)
        val profile = UniversalConfigConverter.convertToMihomoYamlWithOutcome("""{
          "outbounds":[{"protocol":"http","tag":"p","settings":{"servers":[{"address":"127.0.0.1","port":9}]}},
                       {"protocol":"dns","tag":"service","settings":{"nonIPQuery":"reject"}}],
          "routing":{"rules":[{"type":"field","port":"53","outboundTag":"service"}]}
        }""".trimIndent()).yaml
        assertEquals(required, CoreRequirements.forYaml(profile))
        val port = CoreConstants.findFreePort()
        val settings = AppSettings(controllerPort = CoreConstants.findFreePort(), customDns = "127.0.0.1:9")
        // Exercise the real capture listener without root, a VPN or a transparent proxy.
        // Production probes must remain listener-free.
        val probe = ConfigGenerator.generateProbeConfig(profile, settings)
        val yaml = ConverterSupport.newYaml()
        val config = yaml.load<MutableMap<String, Any>>(probe)
        val dns = config.getValue("dns") as Map<*, *>
        assertFalse("listen" in dns)
        config["dns"] = dns + ("listen" to "127.0.0.1:$port")
        val testConfig = yaml.dump(config)
        assertEquals(required, CoreRequirements.forYaml(testConfig))
        manager.withBundledExecutable { image ->
            assertEquals(args.getString("expectedCoreSha256"), image.sha256)
            val advertised = CapabilityDiscovery.discover(listOf(image.path, "-capabilities"))
            val supported = required.all { (id, revision) -> advertised.revisions[id] == revision }
            args.getString("expectDnsCapture")?.let { assertEquals(it, supported.toString()) }
            if (!supported) {
                try {
                    image.admit(testConfig)
                    fail("Unsupported DNS capture was silently admitted")
                } catch (error: AppException) {
                    assertEquals(AppErrorCode.CORE_CAPABILITY_MISSING, error.code)
                }
                return@withBundledExecutable
            }
            image.admit(testConfig)
            val dir = File(context.cacheDir, "dns-policy-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                image.checkConfig(testConfig, dir)
                val input = File(dir, "config.yaml").apply { writeText(testConfig) }
                val process = ProcessBuilder(image.path, "-d", dir.path, "-f", input.path)
                    .redirectErrorStream(true).redirectOutput(File(dir, "test.log")).start()
                try {
                    connect(process, port).use { socket ->
                        socket.soTimeout = 3000
                        val reader = DataInputStream(socket.getInputStream())
                        val writer = DataOutputStream(socket.getOutputStream())
                        for (type in listOf(16, 65)) {
                            // TXT and HTTPS for a.invalid; exact empty REFUSED, original question and ID.
                            val question = byteArrayOf(1, type.toByte(), 1, 0, 0, 1, 0, 0, 0, 0, 0, 0,
                                1, 97, 7, 105, 110, 118, 97, 108, 105, 100, 0, 0, type.toByte(), 0, 1)
                            writer.writeShort(question.size)
                            writer.write(question)
                            writer.flush()
                            val reply = ByteArray(reader.readUnsignedShort()).also { reader.readFully(it) }
                            val expected = question.copyOf().apply { this[2] = 0x85.toByte(); this[3] = 0x85.toByte() }
                            assertArrayEquals(expected, reply)
                        }
                    }
                } finally {
                    process.destroy()
                    if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
                }
            } finally { dir.deleteRecursively() }
        }
    }

    private fun connect(process: Process, port: Int): Socket {
        repeat(100) {
            check(process.isAlive) { "Test core stopped before DNS was ready" }
            try { return Socket("127.0.0.1", port) }
            catch (_: ConnectException) { Thread.sleep(50) }
        }
        error("DNS listener was not ready")
    }
}

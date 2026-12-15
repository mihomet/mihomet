package org.mihomet.app

import android.os.Bundle
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.CoreManager
import org.mihomet.app.core.resolveSelectedProxyName
import org.mihomet.app.core.config.UniversalConfigConverter
import org.mihomet.app.core.config.ConversionIssueCode
import java.io.File

/** Opt-in wire tests driven by scripts/test-xray-loopback.py; all traffic stays on the test host. */
@RunWith(AndroidJUnit4::class)
class XrayLoopbackInstrumentedTest {
    private fun supportsFastOpenConnect(): Boolean {
        val socket = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, OsConstants.IPPROTO_TCP)
        return try {
            // Linux UAPI TCP_FASTOPEN_CONNECT; the pinned core uses this option without a fallback.
            Os.setsockoptInt(socket, OsConstants.IPPROTO_TCP, 30, 1)
            true
        } catch (_: ErrnoException) {
            false
        } finally {
            Os.close(socket)
        }
    }

    @Test
    fun convertedClientsReachTheLocalHttpServer() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val fileName = args.getString("xrayLoopbackFixture")
        assumeTrue("Run scripts/test-xray-loopback.py to provide the local Xray server", fileName != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.cacheDir, fileName!!)
        try {
            val root = Json.parseToJsonElement(fixture.readText()).jsonObject
            val destination = root.getValue("destination").jsonPrimitive.content
            val clients = root.getValue("clients").jsonArray
            for (item in clients) {
                val client = item.jsonObject
                val name = client.getValue("name").jsonPrimitive.content
                val needsTfo = client["requiresTfo"]?.jsonPrimitive?.booleanOrNull == true
                val tfoAvailable = !needsTfo || supportsFastOpenConnect()
                if (!tfoAvailable) InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                    putString("stream", "TFO_UNAVAILABLE: $name\n")
                })
                val expectSuccess = (client["expectSuccess"]?.jsonPrimitive?.booleanOrNull ?: true) && tfoAvailable
                val config = client.getValue("config")
                val source = if (config is JsonPrimitive) config.content else config.toString()
                val nativeSubscription = client["nativeSubscription"]?.jsonPrimitive?.content
                val yaml = if (nativeSubscription != null) {
                    val selection = client["defaultSelected"]?.let { ", default-selected: $it" }.orEmpty()
                    // This provider invokes common/convert in the actual bundled binary, bypassing our parser.
                    """
                        proxy-providers:
                          fixture: {type: http, url: ${JsonPrimitive(nativeSubscription)}, path: ./native-provider.txt}
                        proxy-groups:
                          - {name: ${JsonPrimitive(name)}, type: select, use: [fixture]$selection}
                        rules: ['MATCH,$name']
                    """.trimIndent()
                } else {
                    val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
                    if (client["expectImport"]?.jsonPrimitive?.booleanOrNull == false) {
                        val report = requireNotNull(outcome.report)
                        assertTrue("$name: incompatible node was imported", outcome.yaml.isBlank() && report.importedNodes == 0 && report.skippedNodes == 1)
                        val expectedIssue = client["expectedIssue"]?.jsonPrimitive?.content ?: ConversionIssueCode.UNSUPPORTED_TRANSPORT.name
                        assertTrue("$name: conversion loss was hidden", report.issues.any { it.code.name == expectedIssue })
                        continue
                    }
                    val partialIssue = client["partialIssue"]?.jsonPrimitive?.content
                    if (partialIssue != null) {
                        val report = requireNotNull(outcome.report)
                        assertEquals(name, 3, report.sourceNodes)
                        assertEquals(name, 2, report.importedNodes)
                        assertEquals(name, 1, report.skippedNodes)
                        assertTrue(name, outcome.warnings.isNotEmpty() && report.issues.any { it.code.name == partialIssue })
                    } else {
                        assertEquals(name, 1, outcome.report?.importedNodes ?: 1)
                    }
                    assertTrue("$name: ${outcome.warnings}", outcome.yaml.isNotBlank())
                    outcome.yaml
                }
                val expectedNow = client["expectedNow"]?.jsonPrimitive?.content
                val result = CoreManager(context).runTemporaryCoreProbe(yaml) { api ->
                    if (nativeSubscription != null) {
                        val member = client.getValue("providerNode").jsonPrimitive.content
                        withTimeout(5000) {
                            while (api.getProxies().getOrThrow().proxies[name]?.all?.contains(member) != true) delay(50)
                        }
                        if (expectedNow != null) {
                            val graph = api.getProxies().getOrThrow().proxies
                            val members = client.getValue("expectedMembers").jsonArray.map { it.jsonPrimitive.content }
                            assertEquals(name, members, graph.getValue(name).all)
                            assertEquals(name, expectedNow, graph.getValue(name).now)
                            assertEquals(name, expectedNow, resolveSelectedProxyName(graph, name, member))
                        }
                    }
                    val delay = api.testNodeDelay(client["node"]?.jsonPrimitive?.content ?: name, "${client["destination"]?.jsonPrimitive?.content ?: destination}/$name", 7000).getOrThrow()
                    if (expectSuccess && delay < 0) {
                        val logs = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("core_probe_") }
                            .joinToString("\n") { File(it, "probe.log").takeIf(File::exists)?.readText().orEmpty().takeLast(2500) }
                        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "PROBE_FAILURE: $name\n$logs\n") })
                    }
                    delay
                }
                // A startup error or a failed membership assertion cannot prove that the route blocked.
                if (expectedNow != null) result.getOrThrow()
                if (expectSuccess) {
                    assertTrue("$name: ${result.exceptionOrNull()?.javaClass?.simpleName}", result.isSuccess)
                    assertTrue("$name: native URL test returned ${result.getOrNull()}", result.getOrThrow() >= 0)
                } else {
                    assertTrue("$name: unsupported socket option or invalid certificate was accepted", result.isFailure || result.getOrThrow() < 0)
                }
            }
        } finally {
            fixture.delete()
        }
    }
}

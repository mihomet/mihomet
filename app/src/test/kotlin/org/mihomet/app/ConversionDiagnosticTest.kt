package org.mihomet.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.withConversionContext
import org.mihomet.app.core.config.*
import org.mihomet.app.ui.screens.profiles.ConversionDiagnostic
import org.mihomet.app.ui.screens.profiles.appendConversionDiagnostic
import org.mihomet.app.ui.screens.profiles.buildConversionDiagnosticText
import org.mihomet.app.ui.screens.profiles.buildConversionFailureDiagnostic

class ConversionDiagnosticTest {
    @Test fun `partial report exports counts schema paths and issue codes`() {
        val report = ConversionReport(format = "xray", sourceNodes = 3, importedNodes = 2,
            alternativeRules = 7,
            issues = listOf(ConversionIssue(ConversionIssueCode.UNSUPPORTED_TRANSPORT, "outbounds[2].streamSettings.network")))
        val text = buildConversionDiagnosticText(ConversionDiagnostic(report), "1.3.8", listOf("Unsupported transport"))
        assertTrue(text.contains("Mihomet v1.3.8"))
        assertTrue(text.contains("\"sourceNodes\":3"))
        assertTrue(text.contains("\"alternativeRules\":7"))
        assertTrue(text.contains("UNSUPPORTED_TRANSPORT"))
        assertTrue(text.contains("outbounds[2].streamSettings.network"))
        assertTrue(text.contains("Unsupported transport"))
    }

    @Test fun `failed imports export without needing a saved profile`() {
        val diagnostic = ConversionDiagnostic(failureCode = AppErrorCode.IMPORT_NO_COMPATIBLE_CONFIG)
        val text = buildConversionDiagnosticText(diagnostic, "1.3.8", emptyList())
        assertTrue(text.contains("Failure: IMPORT_NO_COMPATIBLE_CONFIG"))
    }

    @Test fun `warning export never includes source credentials names or parser excerpts`() {
        val secret = "VERY_PRIVATE_123"
        val diagnostic = ConversionDiagnostic(warnings = listOf(
            ConversionWarning.UnrecognizedNode("vless://$secret@host"),
            ConversionWarning.ProxyParseError("ss://$secret@host", "bad password $secret"),
            ConversionWarning.YamlError("password: $secret"),
            ConversionWarning.XrayError("token=$secret"),
            ConversionWarning.SingBoxError("secret=$secret"),
            ConversionWarning.UnsupportedOutbound(secret, secret),
            ConversionWarning.ProfileKeyDropped(secret)
        ))
        val text = buildConversionDiagnosticText(diagnostic, "1.3.8", emptyList())
        assertFalse(text.contains(secret))
        assertFalse(text.contains("vless://"))
        assertFalse(text.contains("ss://"))
        assertTrue(text.contains("proxy_parse_error"))
        assertTrue(text.contains("yaml_error"))
    }

    @Test fun `sensitive source export preserves skipped entry while safe diagnostics omit credentials`() {
        val importedCredential = "11111111-2222-4333-8444-555555555555"
        val skippedCredential = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        val skippedEntry = """{"tag":"unsupported-kcp","protocol":"vless","settings":{"address":"skipped.example","port":443,"id":"$skippedCredential"},"streamSettings":{"network":"kcp"}}"""
        val source = """{
  "outbounds": [
    {"tag":"imported-tcp","protocol":"vless","settings":{"address":"imported.example","port":443,"id":"$importedCredential"}},
    $skippedEntry
  ]
}"""
        val outcome = UniversalConfigConverter.convertToMihomoYamlWithOutcome(source)
        val report = requireNotNull(outcome.report)
        val diagnostic = ConversionDiagnostic(
            report = report,
            warnings = outcome.warnings,
            sourcePayload = source
        )

        assertEquals(2, report.sourceNodes)
        assertEquals(1, report.importedNodes)
        assertEquals(1, report.skippedNodes)
        assertTrue(outcome.yaml.contains(importedCredential))
        assertFalse(outcome.yaml.contains(skippedCredential))
        assertTrue(report.issues.any { it.code == ConversionIssueCode.UNSUPPORTED_TRANSPORT })

        val safe = buildConversionDiagnosticText(diagnostic, "1.3.8", emptyList())
        val sensitive = buildConversionDiagnosticText(
            diagnostic,
            "1.3.8",
            emptyList(),
            includeSource = true
        )

        assertFalse(safe.contains(importedCredential))
        assertFalse(safe.contains(skippedCredential))
        assertTrue(safe.contains("UNSUPPORTED_TRANSPORT"))
        assertFalse(sensitive.contains(importedCredential))
        assertFalse(sensitive.contains(skippedCredential))
        assertFalse(sensitive.contains("imported.example"))
        assertFalse(sensitive.contains("skipped.example"))
        assertFalse(sensitive.contains("imported-tcp"))
        assertFalse(sensitive.contains("unsupported-kcp"))
        val anonymized = sensitive.substringAfter("Source payload (anonymized):\n").trim()
        assertEquals(2, ConverterSupport.json.parseToJsonElement(anonymized).jsonObject["outbounds"]!!.jsonArray.size)
        assertTrue(anonymized.contains("\"protocol\": \"vless\""))
    }

    @Test fun `source payload is omitted by default and anonymized only explicitly`() {
        val source = """{"outbounds":[{"tag":"private-tag","protocol":"vless","settings":{"address":"private.example","port":443,"id":"11111111-2222-4333-8444-555555555555"}}]}"""
        val diagnostic = ConversionDiagnostic(sourcePayload = source)

        val safe = buildConversionDiagnosticText(diagnostic, "1.3.8", emptyList())
        val sensitive = buildConversionDiagnosticText(
            diagnostic,
            "1.3.8",
            emptyList(),
            includeSource = true
        )

        assertFalse(safe.contains(source))
        assertFalse(safe.contains("Source payload"))
        assertTrue(sensitive.contains("Source payload (anonymized)"))
        assertFalse(sensitive.contains("private-tag"))
        assertFalse(sensitive.contains("private.example"))
        assertFalse(sensitive.contains("11111111-2222-4333-8444-555555555555"))
        assertTrue(sensitive.contains("\"protocol\": \"vless\""))
        assertFalse(diagnostic.toString().contains(source))
    }

    @Test fun `anonymized Xray source keeps balancer tag prefix relationships`() {
        val source = """{"outbounds":[{"tag":"TIER1","protocol":"vless"},{"tag":"TIER1-2","protocol":"vless"}],"routing":{"balancers":[{"selector":["TIER1"]}]}}"""
        val diagnostic = ConversionDiagnostic(sourcePayload = source)
        val exported = buildConversionDiagnosticText(diagnostic, "1.3.8", emptyList(), includeSource = true)
        val sanitized = ConverterSupport.json.parseToJsonElement(
            exported.substringAfter("Source payload (anonymized):\n").trim()
        ).jsonObject
        val tags = sanitized["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        val selector = sanitized["routing"]!!.jsonObject["balancers"]!!.jsonArray[0]
            .jsonObject["selector"]!!.jsonArray.single().jsonPrimitive.content

        assertTrue(tags.all { it.startsWith(selector) })
        assertFalse(exported.contains("TIER1"))
    }

    @Test fun `anonymized tags hide private suffixes and preserve nested prefix relationships`() {
        val source = """{"outbounds":[{"tag":"pool-private-user-42","protocol":"vless"},{"tag":"pool-private-admin-7","protocol":"vless"}],"routing":{"balancers":[{"selector":["pool-","pool-private-"]}]}}"""
        val exported = buildConversionDiagnosticText(
            ConversionDiagnostic(sourcePayload = source), "1.3.8", emptyList(), includeSource = true
        )
        val sanitized = ConverterSupport.json.parseToJsonElement(
            exported.substringAfter("Source payload (anonymized):\n").trim()
        ).jsonObject
        val tags = sanitized["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        val selectors = sanitized["routing"]!!.jsonObject["balancers"]!!.jsonArray[0]
            .jsonObject["selector"]!!.jsonArray.map { it.jsonPrimitive.content }

        assertTrue(selectors[1].startsWith(selectors[0]))
        assertTrue(tags.all { it.startsWith(selectors[0]) })
        assertTrue(tags.all { it.startsWith(selectors[1]) })
        assertFalse(exported.contains("private-user-42"))
        assertFalse(exported.contains("private-admin-7"))
        assertFalse(exported.contains("pool-private"))
    }

    @Test fun `anonymized balancer matchers stay related to anonymized selectors`() {
        val source = """{"outbounds":[{"tag":"pool-private-user-42","protocol":"vless"}],"routing":{"balancers":[{"selector":["pool-"],"strategy":{"type":"leastLoad","settings":{"costs":[{"match":"pool-","value":10,"regexp":false}]}}}]}}"""
        val exported = buildConversionDiagnosticText(
            ConversionDiagnostic(sourcePayload = source), "1.3.8", emptyList(), includeSource = true
        )
        val sanitized = ConverterSupport.json.parseToJsonElement(
            exported.substringAfter("Source payload (anonymized):\n").trim()
        ).jsonObject
        val selector = sanitized["routing"]!!.jsonObject["balancers"]!!.jsonArray[0]
            .jsonObject["selector"]!!.jsonArray.single().jsonPrimitive.content
        val matcher = sanitized["routing"]!!.jsonObject["balancers"]!!.jsonArray[0]
            .jsonObject["strategy"]!!.jsonObject["settings"]!!.jsonObject["costs"]!!.jsonArray[0]
            .jsonObject["match"]!!.jsonPrimitive.content

        assertEquals(selector, matcher)
        assertFalse(exported.contains("pool-private"))
    }

    @Test fun `anonymized URI source retains rejected entries and redacts their credentials`() {
        val accepted = "vless://11111111-2222-4333-8444-555555555555@synthetic.example:443?type=tcp#good"
        val rejected = "vless://aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee@synthetic.example:443?type=kcp#bad"
        val export = buildConversionDiagnosticText(
            ConversionDiagnostic(sourcePayload = "$accepted\n$rejected"), "1.3.8", emptyList(), includeSource = true
        )
        val sanitized = ConverterSupport.json.parseToJsonElement(
            export.substringAfter("Source payload (anonymized):\n").trim()
        ).jsonArray

        assertEquals(2, sanitized.size)
        assertEquals("tcp", sanitized[0].jsonObject["options"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("kcp", sanitized[1].jsonObject["options"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertFalse(export.contains("11111111-2222-4333-8444-555555555555"))
        assertFalse(export.contains("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"))
        assertFalse(export.contains("synthetic.example"))
    }

    @Test fun `anonymized URI options hide arbitrary transport plugin seed and DNS values`() {
        val source = listOf(
            "vless://11111111-2222-4333-8444-555555555555@synthetic.example:443?type=grpc&serviceName=private-user-42&seed=private-seed-42&dns=private-dns.example#good",
            "ss://YWVzLTI1Ni1nY206c2VjcmV0@synthetic.example:443?plugin=v2ray-plugin%3Bhost%3Dprivate-origin.example%3Bpath%3D%2Fprivate-token-42",
            "vless://11111111-2222-4333-8444-555555555555@synthetic.example:443?type=private-type-42&alpn=private-alpn-42"
        ).joinToString("\n")
        val export = buildConversionDiagnosticText(
            ConversionDiagnostic(sourcePayload = source), "1.3.8", emptyList(), includeSource = true
        )
        val sanitized = ConverterSupport.json.parseToJsonElement(
            export.substringAfter("Source payload (anonymized):\n").trim()
        ).jsonArray

        assertEquals(3, sanitized.size)
        assertEquals("grpc", sanitized[0].jsonObject["options"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        listOf("private-user-42", "private-seed-42", "private-dns.example", "private-origin.example",
            "private-token-42", "private-type-42", "private-alpn-42", "secret").forEach {
            assertFalse("Export leaked $it", export.contains(it))
        }
    }

    @Test fun `anonymized independent selectors do not acquire each others members`() {
        val selectors = (0..10).map { "zone${it.toString().padStart(2, '0')}-" }
        val source = buildJsonObject {
            put("outbounds", buildJsonArray {
                selectors.forEach { selector -> add(buildJsonObject {
                    put("tag", selector + "node")
                    put("protocol", "vless")
                }) }
            })
            put("routing", buildJsonObject {
                put("balancers", buildJsonArray {
                    selectors.forEach { selector -> add(buildJsonObject {
                        put("selector", buildJsonArray { add(selector) })
                    }) }
                })
            })
        }
        val export = buildConversionDiagnosticText(
            ConversionDiagnostic(sourcePayload = source.toString()), "1.3.8", emptyList(), includeSource = true
        )
        val sanitized = ConverterSupport.json.parseToJsonElement(
            export.substringAfter("Source payload (anonymized):\n").trim()
        ).jsonObject
        val tags = sanitized["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        val mappedSelectors = sanitized["routing"]!!.jsonObject["balancers"]!!.jsonArray.map {
            it.jsonObject["selector"]!!.jsonArray.single().jsonPrimitive.content
        }

        mappedSelectors.forEachIndexed { selectorIndex, selector ->
            tags.forEachIndexed { tagIndex, tag ->
                assertEquals("Selector $selectorIndex changed membership of tag $tagIndex",
                    selectorIndex == tagIndex, tag.startsWith(selector))
            }
        }
    }

    @Test fun `anonymized regexp costs preserve matched outbound sets`() {
        val tags = listOf("pool-eu", "pool-us", "other-eu")
        val patterns = listOf("^pool-eu$", "^pool-", "missing-pool", "[")
        val source = buildJsonObject {
            put("outbounds", buildJsonArray {
                tags.forEach { tag -> add(buildJsonObject {
                    put("tag", tag)
                    put("protocol", "vless")
                }) }
            })
            put("routing", buildJsonObject {
                put("balancers", buildJsonArray { add(buildJsonObject {
                    put("selector", buildJsonArray { add("pool-") })
                    put("strategy", buildJsonObject {
                        put("type", "leastLoad")
                        put("settings", buildJsonObject {
                            put("costs", buildJsonArray {
                                patterns.forEach { pattern -> add(buildJsonObject {
                                    put("match", pattern)
                                    put("regexp", true)
                                    put("value", 10)
                                }) }
                            })
                        })
                    })
                }) })
            })
        }
        val export = buildConversionDiagnosticText(
            ConversionDiagnostic(sourcePayload = source.toString()), "1.3.8", emptyList(), includeSource = true
        )
        val sanitized = ConverterSupport.json.parseToJsonElement(
            export.substringAfter("Source payload (anonymized):\n").trim()
        ).jsonObject
        val mappedTags = sanitized["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        val costs = sanitized["routing"]!!.jsonObject["balancers"]!!.jsonArray[0].jsonObject["strategy"]!!
            .jsonObject["settings"]!!.jsonObject["costs"]!!.jsonArray

        patterns.forEachIndexed { index, pattern ->
            val cost = costs[index].jsonObject
            assertEquals(true, cost["regexp"]!!.jsonPrimitive.boolean)
            val mappedPattern = Regex(cost["match"]!!.jsonPrimitive.content)
            tags.forEachIndexed { tagIndex, tag ->
                assertEquals("Cost $index changed membership of tag $tagIndex",
                    runCatching { Regex(pattern).containsMatchIn(tag) }.getOrDefault(false),
                    mappedPattern.containsMatchIn(mappedTags[tagIndex]))
            }
        }
        assertFalse(export.contains("pool-eu"))
    }

    @Test fun `unsupported source format is omitted instead of copied`() {
        val privateText = "secret subscription body"
        val export = buildConversionDiagnosticText(
            ConversionDiagnostic(sourcePayload = privateText), "1.3.8", emptyList(), includeSource = true
        )

        assertFalse(export.contains(privateText))
        assertTrue(export.contains("omitted: unsupported or invalid format"))
    }

    @Test fun `anonymized URI subscriptions retain proxy structure but redact links`() {
        val source = "vless://11111111-2222-4333-8444-555555555555@example.com:443?encryption=none#Finland"
        val export = buildConversionDiagnosticText(
            ConversionDiagnostic(sourcePayload = source), "1.3.8", emptyList(), includeSource = true
        )

        assertFalse(export.contains(source))
        assertFalse(export.contains("example.com"))
        assertFalse(export.contains("11111111-2222-4333-8444-555555555555"))
        assertTrue(export.contains("\"type\": \"vless\""))
        assertTrue(export.contains("\"server\": \"server-1.example.invalid\""))
    }

    @Test fun `anonymized YAML retains proxy and group structure`() {
        val source = listOf(
            "proxies:",
            "  - name: Finland",
            "    type: vless",
            "    server: private.example",
            "    port: 443",
            "    uuid: 11111111-2222-4333-8444-555555555555",
            "proxy-groups:",
            "  - name: Main",
            "    type: select",
            "    proxies: [Finland]",
            "rules: [MATCH,Main]"
        ).joinToString("\n")
        val export = buildConversionDiagnosticText(
            ConversionDiagnostic(sourcePayload = source), "1.3.8", emptyList(), includeSource = true
        )
        val sanitized = export.substringAfter("Source payload (anonymized):\n")

        assertFalse(sanitized.contains("private.example"))
        assertFalse(sanitized.contains("Finland"))
        assertFalse(sanitized.contains("11111111-2222-4333-8444-555555555555"))
        assertTrue(sanitized.contains("\"type\": \"vless\""))
        assertTrue(sanitized.contains("\"type\": \"select\""))
    }

    @Test fun `diagnostic can append source directly to a streaming destination`() {
        val diagnostic = ConversionDiagnostic(
            failureCode = AppErrorCode.IMPORT_NO_COMPATIBLE_CONFIG,
            sourcePayload = "large synthetic source"
        )
        val expected = buildConversionDiagnosticText(diagnostic, "1.3.8", emptyList(), includeSource = true)
        val actual = StringBuilder()

        appendConversionDiagnostic(actual, diagnostic, "1.3.8", emptyList(), includeSource = true)

        assertEquals(expected, actual.toString())
    }

    @Test fun `profile B failure without a body replaces profile A report without inheriting context`() {
        val profileASource = "vless://profile-a-secret@example.com:443"
        val profileADiagnostic = ConversionDiagnostic(
            report = ConversionReport(format = "xray", sourceNodes = 2, importedNodes = 1),
            warnings = listOf(ConversionWarning.ProfileKeyDropped("listeners")),
            sourcePayload = profileASource
        )
        val failuresWithoutBody = listOf(
            AppException(AppErrorCode.SUBSCRIPTION_TOO_LARGE) to AppErrorCode.SUBSCRIPTION_TOO_LARGE,
            java.io.IOException("Profile B failed before receiving a body") to AppErrorCode.IMPORT_FAILED
        )

        for ((failure, expectedCode) in failuresWithoutBody) {
            // A finishes while B is pending, then B fails before reading a response body.
            val reportFlow = MutableStateFlow<ConversionDiagnostic?>(profileADiagnostic)
            reportFlow.value = buildConversionFailureDiagnostic(failure)
            val diagnostic = requireNotNull(reportFlow.value)

            assertEquals(expectedCode, diagnostic.failureCode)
            assertNull(diagnostic.sourcePayload)
            assertNull(diagnostic.report)
            assertTrue(diagnostic.warnings.isEmpty())
            assertTrue(diagnostic.safeWarnings.isEmpty())
            val export = buildConversionDiagnosticText(diagnostic, "1.3.8", emptyList(), includeSource = true)
            assertFalse(export.contains(profileASource))
            assertFalse(export.contains("Source payload"))
        }
    }

    @Test fun `wrapped failure preserves its own operation source report and warnings`() {
        val profileBSource = "vless://profile-b-secret@example.com:443"
        val profileBReport = ConversionReport(format = "xray", sourceNodes = 3, importedNodes = 2)
        val profileBWarnings = listOf(ConversionWarning.ProfileKeyDropped("listeners"))
        val failure = AppException(AppErrorCode.SUBSCRIPTION_ENCRYPT_FAILED)
            .withConversionContext(profileBSource, profileBReport, profileBWarnings)
        val wrapped = IllegalStateException("Profile B persistence failed", failure)

        val staleProfileADiagnostic = ConversionDiagnostic(
            report = ConversionReport(format = "xray", sourceNodes = 2, importedNodes = 1),
            warnings = listOf(ConversionWarning.ProfileKeyDropped("listeners")),
            sourcePayload = "vless://profile-a-secret@example.com:443"
        )
        val reportFlow = MutableStateFlow<ConversionDiagnostic?>(staleProfileADiagnostic)
        reportFlow.value = buildConversionFailureDiagnostic(wrapped)
        val diagnostic = requireNotNull(reportFlow.value)

        assertEquals(AppErrorCode.SUBSCRIPTION_ENCRYPT_FAILED, diagnostic.failureCode)
        assertEquals(profileBSource, diagnostic.sourcePayload)
        assertSame(profileBReport, diagnostic.report)
        assertSame(profileBWarnings, diagnostic.warnings)
        val export = buildConversionDiagnosticText(diagnostic, "1.3.8", emptyList(), includeSource = true)
        assertFalse(export.contains(profileBSource))
        assertTrue(export.contains("Source payload (anonymized)"))
    }
}

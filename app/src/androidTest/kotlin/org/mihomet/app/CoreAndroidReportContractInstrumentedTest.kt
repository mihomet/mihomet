package org.mihomet.app

import android.os.Build
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.capabilities.CoreCapabilities
import java.io.File

/** Synthetic report data on Android's production decoder; not native CLI discovery evidence. */
@RunWith(AndroidJUnit4::class)
class CoreAndroidReportContractInstrumentedTest {
    @Test fun strictDiscoverySchemaAndMissingCapabilityRefuseSafely() {
        val id = CoreCapabilities.SCOPED
        fun report(entries: String = "[]", schema: String = "1") =
            """{"meta":true,"schemaVersion":$schema,"implementation":"mihomet-core","version":"synthetic","capabilities":$entries}"""
        val accepted = report("""[{"id":"$id","revision":1}]""")
        CoreCapabilities.decode(accepted.toByteArray()).require(mapOf(id to 1L))
        val cases = linkedMapOf(
            "extra-report-field" to accepted.replaceFirst("{", "{\"extra\":\"PRIVATE\","),
            "extra-capability-field" to accepted.replace("\"revision\":1", "\"revision\":1,\"extra\":\"PRIVATE\""),
            "future-schema" to report(schema = "2"),
            "quoted-schema" to report(schema = "\"1\""),
            "missing-schema" to report().replace("\"schemaVersion\":1,", ""),
            "duplicate-schema" to report().replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1"),
            "unknown-id" to report("""[{"id":"mihomet.unknown","revision":1}]"""),
            "duplicate-id" to report("""[{"id":"$id","revision":1},{"id":"$id","revision":1}]"""),
            "quoted-revision" to report("""[{"id":"$id","revision":"1"}]"""),
            "oversize" to " ".repeat(CoreCapabilities.MAX_REPORT_BYTES + 1)
        )
        val refused = JSONArray()
        for ((label, raw) in cases) {
            try {
                CoreCapabilities.decode(raw.toByteArray())
                fail("Accepted synthetic invalid report: $label")
            } catch (error: AppException) {
                assertEquals(label, AppErrorCode.CORE_DISCOVERY_INVALID, error.code)
                assertTrue("Diagnostics must not echo report values", error.args.isEmpty())
                assertNull(error.sourcePayload)
                assertEquals(error.code.name, error.message)
                refused.put(JSONObject().put("case", label).put("code", error.code.name))
            }
        }
        for ((label, raw) in listOf("missing-capability" to report(), "future-revision" to
            report("""[{"id":"$id","revision":2}]"""))) {
            try {
                CoreCapabilities.decode(raw.toByteArray()).require(mapOf(id to 1L))
                fail("Accepted unsupported synthetic requirement: $label")
            } catch (error: AppException) {
                assertEquals(label, AppErrorCode.CORE_CAPABILITY_MISSING, error.code)
                assertTrue(error.args.isEmpty())
                assertNull(error.sourcePayload)
                assertEquals(error.code.name, error.message)
                refused.put(JSONObject().put("case", label).put("code", error.code.name))
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        File(context.getExternalFilesDir(null), "core-android-integration/report-contract.json").apply {
            parentFile?.mkdirs()
            writeText(JSONObject().put("result", "PASS").put("api", Build.VERSION.SDK_INT)
                .put("uid", Process.myUid()).put("scope", "synthetic-report-production-Android-decoder")
                .put("positiveRevision", 1).put("refusals", refused).toString(2))
        }
    }
}

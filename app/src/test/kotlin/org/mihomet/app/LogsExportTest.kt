package org.mihomet.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.mihomet.app.data.api.LogEntry
import org.mihomet.app.ui.screens.logs.buildLogExportText
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Strict tests for the log export format produced by [buildLogExportText]
 * (used by LogsViewModel.buildLogExport / exportLogs): header with app version,
 * export timestamp and entry count, followed by one `[LEVEL] payload` line per
 * buffered entry, in order.
 */
class LogsExportTest {

    private fun dateOf(timestamp: String) =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse(timestamp)!!

    @Test
    fun `export writes header then one uppercase level line per entry in order`() {
        val logs = listOf(
            LogEntry(type = "info", payload = "Start initial routine in http://127.0.0.1:9090"),
            LogEntry(type = "warning", payload = "dns resolve failed"),
            LogEntry(type = "error", payload = "dial tcp 1.2.3.4:443: connect: connection refused"),
            LogEntry(type = "debug", payload = "match RuleSet(proxy) using PROXY")
        )

        val text = buildLogExportText(
            logs = logs,
            now = dateOf("2026-10-30 12:34:56"),
            appVersion = "1.1.0"
        )

        val lines = text.lines()
        // Header: app + version, export timestamp, entry count
        assertTrue(lines[0].startsWith("Mihomet"))
        assertTrue("version must be in the header, got: ${lines[0]}", lines[0].contains("v1.1.0"))
        assertEquals("2026-10-30 12:34:56", lines[1])
        assertEquals("Entries: 4", lines[2])
        // Entries: [LEVEL] payload, order preserved, level uppercased
        assertEquals("[INFO] Core startup", lines[3])
        assertEquals("[WARNING] dns resolve failed", lines[4])
        assertEquals("[ERROR] connection refused", lines[5])
        assertEquals("[DEBUG] Rule match", lines[6])
        // Trailing newline terminates the last entry
        assertTrue(text.endsWith("\n"))
    }

    @Test
    fun `empty log keeps header only`() {
        val text = buildLogExportText(
            logs = emptyList(),
            now = dateOf("2026-10-30 00:00:00"),
            appVersion = "1.1.0"
        )

        val lines = text.lines()
        assertTrue(lines[0].startsWith("Mihomet"))
        assertTrue(lines[0].contains("v1.1.0"))
        assertEquals("2026-10-30 00:00:00", lines[1])
        assertEquals("Entries: 0", lines[2])
        assertEquals(4, lines.size) // header (3 lines) + trailing empty line
    }

    @Test
    fun `missing entry type falls back to INFO and free form multiline text is omitted`() {
        val text = buildLogExportText(
            logs = listOf(
                LogEntry(payload = "start initial routine"),
                LogEntry(type = "info", payload = "line one\nline two")
            ),
            now = dateOf("2026-10-30 10:00:00"),
            appVersion = "9.9.9"
        )

        assertTrue(text.contains("[INFO] Core startup"))
        assertTrue(text.contains("[INFO] [message omitted]"))
        assertTrue(text.contains("Entries: 2"))
    }
    @Test
    fun `shared logs never contain credentials endpoints headers or unknown text`() {
        val secrets = listOf("11111111-2222-4333-8444-555555555555", "canary-password-8421", "canary-psk-8421",
            "canary-hwid-8421", "canary-header-8421", "canary-token-8421", "private.example", "192.0.2.84",
            "canary-field-8421", "9876543210123", "canary-user-8421")
        val payload = """dial tcp vless://${secrets[0]}@private.example:443?token=canary-token-8421: connection refused
Authorization: Bearer canary-header-8421
password=canary-password-8421 psk=canary-psk-8421 x-hwid=canary-hwid-8421
canary-field-8421=9876543210123 user=canary-user-8421 ip=192.0.2.84"""
        val text = buildLogExportText(listOf(LogEntry(type = "error", payload = payload),
            LogEntry(type = "canary-header-8421", payload = "unrecognized private message")), dateOf("2026-12-11 12:00:00"), "1.3.10")
        secrets.forEach { assertFalse("Export leaked $it", text.contains(it, ignoreCase = true)) }
        assertFalse(text.contains("unrecognized private message"))
        assertTrue(text.contains("connection refused"))
        assertEquals(6, text.lines().size)
    }

}

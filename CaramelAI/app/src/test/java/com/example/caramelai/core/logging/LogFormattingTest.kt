package com.example.caramelai.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogFormattingTest {
    @Test
    fun oneLineCollapsesNewlinesAndTabs() {
        assertEquals("a\\nb\\tc", LogFormat.oneLine("a\r\nb\tc"))
    }

    @Test
    fun oneLineTruncatesWithSuffix() {
        val result = LogFormat.oneLine("x".repeat(20), maxChars = 10)

        assertEquals("xxxxxxxxxx…(+10 chars)", result)
    }

    @Test
    fun redactHidesSecrets() {
        assertEquals("<redacted>", LogFormat.redact("apiKey", "super-secret"))
        assertEquals("<redacted>", LogFormat.redact("api_key", "super-secret"))
        assertEquals("<redacted>", LogFormat.redact("Authorization", "Bearer token"))
    }

    @Test
    fun redactKeepsNormalFields() {
        assertEquals("42", LogFormat.redact("ms", 42))
        assertEquals("-", LogFormat.redact("finish", null))
        assertEquals("stop", LogFormat.redact("finish", "stop"))
    }

    @Test
    fun formatLineIncludesLevelCategoryAndFields() {
        val line = LogFormat.formatLine(
            level = LogLevel.I,
            category = LogCategory.NET,
            thread = "main",
            message = "sse.done",
            fields = mapOf("chunks" to 3, "apiKey" to "leak"),
            timestamp = "2026-01-01T00:00:00.000",
        )

        assertTrue(line.startsWith("2026-01-01T00:00:00.000 I NET   [main] sse.done"))
        assertTrue(line.contains("chunks=3"))
        assertTrue(line.contains("apiKey=<redacted>"))
        assertFalse(line.contains("leak"))
    }

    @Test
    fun formatLineIndentsStackTrace() {
        val line = LogFormat.formatLine(
            level = LogLevel.E,
            category = LogCategory.APP,
            thread = "main",
            message = "uncaught",
            throwable = IllegalStateException("boom"),
            timestamp = "t",
        )

        assertTrue(line.contains("\n    java.lang.IllegalStateException: boom"))
    }

    @Test
    fun memoryStatsExposeHeapNumbers() {
        val stats = MemoryStats.current()

        assertTrue(stats.containsKey("heapUsedMb"))
        assertTrue(stats.containsKey("heapAllocMb"))
        assertTrue(stats.containsKey("heapMaxMb"))
    }
}

package com.example.caramelai.core.logging

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object LogFormat {
    private val timestampFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS")
    private val secretKeyParts = listOf("apikey", "api_key", "authorization", "password", "secret", "bearer")
    private const val MAX_THROWABLE_CHARS = 6000

    fun timestamp(): String = timestampFormatter.format(LocalDateTime.now())

    /** Collapses newlines/tabs so every log entry stays on a single, greppable line. */
    fun oneLine(text: String, maxChars: Int = Int.MAX_VALUE): String {
        val collapsed = text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("\n", "\\n")
            .replace("\t", "\\t")
        if (collapsed.length <= maxChars) return collapsed
        return collapsed.take(maxChars) + "…(+" + (collapsed.length - maxChars) + " chars)"
    }

    fun redact(key: String, value: Any?): String {
        val normalized = key.lowercase()
        if (secretKeyParts.any { normalized.contains(it) }) return "<redacted>"
        return when (value) {
            null -> "-"
            is String -> if (value.isEmpty()) "-" else oneLine(value, 500)
            else -> value.toString()
        }
    }

    fun formatLine(
        level: LogLevel,
        category: LogCategory,
        thread: String,
        message: String,
        throwable: Throwable? = null,
        fields: Map<String, Any?> = emptyMap(),
        timestamp: String = timestamp(),
    ): String {
        val builder = StringBuilder(192)
        builder.append(timestamp)
            .append(' ')
            .append(level.letter)
            .append(' ')
            .append(category.tag.padEnd(6))
            .append('[')
            .append(oneLine(thread, 48))
            .append("] ")
            .append(oneLine(message, 500))
        for ((key, value) in fields) {
            builder.append(' ').append(key).append('=').append(redact(key, value))
        }
        if (throwable != null) {
            builder.append('\n').append(indent(stackTraceText(throwable)))
        }
        return builder.toString()
    }

    fun elapsedMs(startNanos: Long, nowNanos: Long = System.nanoTime()): Long =
        (nowNanos - startNanos) / 1_000_000L

    private fun stackTraceText(throwable: Throwable): String {
        val text = throwable.stackTraceToString()
        if (text.length <= MAX_THROWABLE_CHARS) return text
        return text.take(MAX_THROWABLE_CHARS) + "\n… stack trace truncated"
    }

    private fun indent(text: String): String =
        text.lineSequence().joinToString("\n") { "    $it" }
}

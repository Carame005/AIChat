package com.example.caramelai.data.remote

import java.util.concurrent.atomic.AtomicLong

/** Token / timing stats returned by llama-server when available. */
data class LlmUsageStats(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null,
    val promptPerSecond: Double? = null,
    val predictedPerSecond: Double? = null,
    val promptMs: Double? = null,
    val predictedMs: Double? = null,
    val cacheTokens: Int? = null,
) {
    fun toLogFields(prefix: String = ""): Map<String, Any?> {
        val cacheHit = if (promptTokens != null && cacheTokens != null && promptTokens > 0) {
            "%.2f".format(cacheTokens.toDouble() / promptTokens.toDouble())
        } else {
            null
        }
        val freshPrompt = if (promptTokens != null && cacheTokens != null) {
            (promptTokens - cacheTokens).coerceAtLeast(0)
        } else {
            null
        }
        return linkedMapOf(
            "${prefix}promptN" to promptTokens,
            "${prefix}completionN" to completionTokens,
            "${prefix}totalN" to totalTokens,
            "${prefix}pp" to promptPerSecond?.let { "%.1f".format(it) },
            "${prefix}tg" to predictedPerSecond?.let { "%.1f".format(it) },
            "${prefix}promptMs" to promptMs?.let { "%.0f".format(it) },
            "${prefix}predMs" to predictedMs?.let { "%.0f".format(it) },
            "${prefix}cacheN" to cacheTokens,
            "${prefix}cacheHit" to cacheHit,
            "${prefix}freshN" to freshPrompt,
        ).filterValues { it != null }
    }
}

object LlmRequestIds {
    private val counter = AtomicLong(0)

    fun next(prefix: String = "r"): String {
        val n = counter.incrementAndGet()
        val time = Integer.toHexString((System.currentTimeMillis() and 0xFFFFF).toInt())
        return "$prefix$time-${n.toString(16)}"
    }
}

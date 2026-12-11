package com.example.caramelai.domain

import com.example.caramelai.core.logging.AppLogger
import com.example.caramelai.core.logging.LogCategory
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Applies a safety margin to the app context budget and calibrates the
 * character-based token heuristic against real llama-server usage.
 */
class ContextBudgetManager(
    private val logger: AppLogger = AppLogger.noop(),
) {
    private val calibration = ConcurrentHashMap<String, Calibration>()

    data class Calibration(
        /** EMA of actualPromptTokens / estimatedTokens. */
        val ratio: Float = 1.0f,
        val samples: Int = 0,
    )

    /**
     * Effective prompt budget after subtracting maxTokens and a safety margin.
     * [contextSize] is the raw app/server min context (e.g. 8192).
     */
    fun promptBudget(
        contextSize: Int,
        maxTokens: Int,
        safetyMarginTokens: Int = DEFAULT_SAFETY_MARGIN,
    ): Int {
        val margin = safetyMarginTokens.coerceAtLeast(0)
        return (contextSize - maxTokens - margin).coerceAtLeast(MIN_PROMPT_BUDGET)
    }

    /** Scale a character-heuristic estimate using the per-model calibration. */
    fun calibrateEstimate(modelId: String, estimatedTokens: Int): Int {
        if (estimatedTokens <= 0) return estimatedTokens
        val ratio = calibration[modelId]?.ratio ?: 1.0f
        val clamped = ratio.coerceIn(MIN_RATIO, MAX_RATIO)
        return (estimatedTokens * clamped).roundToInt().coerceAtLeast(1)
    }

    fun observeActual(
        modelId: String,
        estimatedTokens: Int,
        actualPromptTokens: Int,
    ) {
        if (estimatedTokens <= 0 || actualPromptTokens <= 0) return
        val observed = actualPromptTokens.toFloat() / estimatedTokens.toFloat()
        if (observed !in MIN_RATIO..MAX_RATIO * 1.5f) return
        calibration.compute(modelId) { _, existing ->
            val prev = existing ?: Calibration()
            val alpha = if (prev.samples < 3) 0.5f else EMA_ALPHA
            val nextRatio = if (prev.samples == 0) observed else {
                prev.ratio * (1f - alpha) + observed * alpha
            }
            Calibration(ratio = nextRatio.coerceIn(MIN_RATIO, MAX_RATIO), samples = prev.samples + 1)
        }
        val state = calibration[modelId]
        logger.d(
            LogCategory.PROMPT,
            "budget.calibrate",
            fields = linkedMapOf(
                "model" to modelId,
                "est" to estimatedTokens,
                "actual" to actualPromptTokens,
                "ratio" to state?.ratio?.let { "%.3f".format(it) },
                "n" to state?.samples,
            ),
        )
    }

    fun ratio(modelId: String): Float = calibration[modelId]?.ratio ?: 1.0f

    companion object {
        /** Leaves headroom for template tokens + estimation drift inside an 8192 budget. */
        const val DEFAULT_SAFETY_MARGIN = 512
        const val MIN_PROMPT_BUDGET = 256
        private const val EMA_ALPHA = 0.25f
        private const val MIN_RATIO = 0.7f
        private const val MAX_RATIO = 1.4f
    }
}

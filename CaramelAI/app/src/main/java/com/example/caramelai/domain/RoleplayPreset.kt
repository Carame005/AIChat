package com.example.caramelai.domain

import com.example.caramelai.data.remote.GenerationParams
import com.example.caramelai.data.settings.AppSettings

/**
 * Roleplay tone preset: optional system prefix + depth-1 post-history note,
 * plus sampler overrides for INTENSE mode.
 *
 * STANDARD leaves samplers to AppSettings (no override). INTENSE overrides
 * temperature / min_p / top_p / repeat_penalty / dry_multiplier and fixes
 * dry_base / dry_allowed_length. Prompt texts live in DataStore, not here.
 */
data class RoleplayPreset(
    val systemPrefix: String,
    val postHistoryDepth1: String,
    val temperature: Float,
    val minP: Float,
    val topP: Float,
    val repeatPenalty: Float,
    val dryMultiplier: Float,
) {
    companion object {
        val STANDARD = RoleplayPreset(
            systemPrefix = "",
            postHistoryDepth1 = "",
            temperature = 0.75f,
            minP = 0.05f,
            topP = 0.90f,
            repeatPenalty = 1.08f,
            dryMultiplier = 0.0f,
        )

        /** Sampler values only; texts come from [intense]. */
        val INTENSE = RoleplayPreset(
            systemPrefix = "",
            postHistoryDepth1 = "",
            temperature = 1.05f,
            minP = 0.08f,
            topP = 0.96f,
            repeatPenalty = 1.11f,
            dryMultiplier = 0.6f,
        )

        const val DRY_BASE = 1.75f
        const val DRY_ALLOWED_LENGTH = 2

        fun intense(settings: AppSettings): RoleplayPreset = INTENSE.copy(
            systemPrefix = settings.intenseSystemPrefix,
            postHistoryDepth1 = settings.intensePostHistory,
        )
    }
}

/** Override the five INTENSE sampler fields plus fixed dry_base / dry_allowed_length. */
fun GenerationParams.withPreset(preset: RoleplayPreset): GenerationParams = copy(
    temperature = preset.temperature,
    minP = preset.minP,
    topP = preset.topP,
    repeatPenalty = preset.repeatPenalty,
    dryMultiplier = preset.dryMultiplier,
    dryBase = RoleplayPreset.DRY_BASE,
    dryAllowedLength = RoleplayPreset.DRY_ALLOWED_LENGTH,
)

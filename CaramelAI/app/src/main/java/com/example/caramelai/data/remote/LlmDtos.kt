package com.example.caramelai.data.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

@Serializable
data class ChatMessageDto(
    val role: String,
    val content: String,
)

@Serializable
data class ChatCompletionRequest(
    val model: String,
    val messages: List<ChatMessageDto>,
    val stream: Boolean = true,
    val temperature: Double? = null,
    @SerialName("top_p") val topP: Double? = null,
    @SerialName("top_k") val topK: Int? = null,
    @SerialName("min_p") val minP: Double? = null,
    @SerialName("repeat_penalty") val repeatPenalty: Double? = null,
    @SerialName("repeat_last_n") val repeatLastN: Int? = null,
    @SerialName("dry_multiplier") val dryMultiplier: Double? = null,
    @SerialName("dry_base") val dryBase: Double? = null,
    @SerialName("dry_allowed_length") val dryAllowedLength: Int? = null,
    @SerialName("dry_penalty_last_n") val dryPenaltyLastN: Int? = null,
    @SerialName("xtc_probability") val xtcProbability: Double? = null,
    @SerialName("xtc_threshold") val xtcThreshold: Double? = null,
    @SerialName("cache_prompt") val cachePrompt: Boolean? = true,
    @SerialName("max_tokens") val maxTokens: Int? = null,
    /** Prefer a specific llama-server parallel slot (chat vs summary). */
    @SerialName("id_slot") val idSlot: Int? = null,
)

@Serializable
data class ServerPropsResponse(
    /** llama-server divides -c by this when multiple slots run (-np). */
    @SerialName("total_slots") val totalSlots: Int? = null,
    @SerialName("default_generation_settings")
    val defaultGenerationSettings: DefaultGenerationSettings? = null,
)

@Serializable
data class DefaultGenerationSettings(
    @SerialName("n_ctx") val nCtx: Int? = null,
)

@Serializable
data class ModelsListResponse(
    val data: List<RemoteModelInfo> = emptyList(),
)

@Serializable
data class RemoteModelInfo(
    val id: String,
)

@Serializable
data class ChatCompletionChunk(
    val choices: List<ChatChoiceDelta> = emptyList(),
    val usage: CompletionUsageDto? = null,
    val timings: JsonObject? = null,
)

@Serializable
data class ChatChoiceDelta(
    val delta: ChatDelta = ChatDelta(),
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
data class ChatDelta(
    val content: String? = null,
    val role: String? = null,
)

@Serializable
data class ChatCompletionResponse(
    val choices: List<ChatCompletionChoice> = emptyList(),
    val usage: CompletionUsageDto? = null,
    val timings: JsonObject? = null,
)

@Serializable
data class ChatCompletionChoice(
    val message: ChatMessageDto? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
data class CompletionUsageDto(
    @SerialName("prompt_tokens") val promptTokens: Int? = null,
    @SerialName("completion_tokens") val completionTokens: Int? = null,
    @SerialName("total_tokens") val totalTokens: Int? = null,
)

internal fun mergeUsageStats(
    usage: CompletionUsageDto?,
    timings: JsonObject?,
): LlmUsageStats? {
    if (usage == null && timings == null) return null
    return LlmUsageStats(
        promptTokens = usage?.promptTokens ?: timings.intField("prompt_n", "n_prompt"),
        completionTokens = usage?.completionTokens ?: timings.intField("predicted_n", "n_predicted"),
        totalTokens = usage?.totalTokens,
        promptPerSecond = timings.doubleField("prompt_per_second"),
        predictedPerSecond = timings.doubleField("predicted_per_second"),
        promptMs = timings.doubleField("prompt_ms"),
        predictedMs = timings.doubleField("predicted_ms"),
        cacheTokens = timings.intField("cache_n", "n_cache", "prompt_n_cache"),
    )
}

private fun JsonObject?.intField(vararg keys: String): Int? {
    val element = firstField(*keys) ?: return null
    return when (element) {
        is JsonPrimitive -> element.intOrNull ?: element.doubleOrNull?.toInt()
        else -> null
    }
}

private fun JsonObject?.doubleField(vararg keys: String): Double? {
    val element = firstField(*keys) ?: return null
    return when (element) {
        is JsonPrimitive -> element.doubleOrNull ?: element.intOrNull?.toDouble()
        else -> null
    }
}

private fun JsonObject?.firstField(vararg keys: String): JsonElement? {
    if (this == null) return null
    for (key in keys) {
        val value = this[key] ?: continue
        if (value is JsonPrimitive && value.content.isBlank()) continue
        return value
    }
    return null
}

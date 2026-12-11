package com.example.caramelai.domain

/**
 * Global reply-length preference. Drives both [maxTokens] sent to the server
 * and the paragraph-target wording injected into the system prompt / depth-1
 * pacing anchor.
 */
enum class ReplyLength(
    val maxTokens: Int,
    val paragraphTarget: String,
) {
    Short(
        maxTokens = 160,
        paragraphTarget = "1–2 short paragraphs",
    ),
    Medium(
        maxTokens = 260,
        paragraphTarget = "2–3 concise paragraphs",
    ),
    Long(
        maxTokens = 420,
        paragraphTarget = "3–4 paragraphs",
    );

    companion object {
        fun fromName(name: String?): ReplyLength =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: Medium
    }
}

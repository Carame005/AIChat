package com.example.caramelai.data.remote

/**
 * Coarse classification of LLM failures for logging and recovery.
 * Never includes response bodies or conversation content.
 */
enum class LlmErrorClass {
    NETWORK,
    HTTP_503,
    CONTEXT_EXCEEDED,
    HTTP_4XX,
    HTTP_5XX,
    EMPTY,
    PARSE,
    CANCELLED,
    UNKNOWN,
    ;

    companion object {
        fun from(
            status: Int?,
            body: String?,
            throwable: Throwable?,
        ): LlmErrorClass {
            if (throwable is java.util.concurrent.CancellationException ||
                throwable is kotlinx.coroutines.CancellationException ||
                (throwable is java.io.IOException && throwable.message.equals("Canceled", true))
            ) {
                return CANCELLED
            }
            val haystack = buildString {
                if (!body.isNullOrBlank()) append(body)
                append(' ')
                append(throwable?.message.orEmpty())
            }.lowercase()
            if (status == 503) return HTTP_503
            if (looksLikeContextExceeded(haystack)) return CONTEXT_EXCEEDED
            if (status != null) {
                return when {
                    status in 400..499 -> HTTP_4XX
                    status in 500..599 -> HTTP_5XX
                    else -> UNKNOWN
                }
            }
            if (throwable is java.io.IOException) {
                val msg = throwable.message.orEmpty()
                if (msg.startsWith("HTTP 503")) return HTTP_503
                if (looksLikeContextExceeded(msg)) return CONTEXT_EXCEEDED
                val httpMatch = Regex("""HTTP (\d{3})""").find(msg)
                if (httpMatch != null) {
                    val code = httpMatch.groupValues[1].toIntOrNull()
                    return from(code, body = msg, throwable = null)
                }
                return NETWORK
            }
            return UNKNOWN
        }

        private fun looksLikeContextExceeded(text: String): Boolean {
            if (text.isBlank()) return false
            return text.contains("context") && (
                text.contains("exceed") ||
                    text.contains("too long") ||
                    text.contains("too large") ||
                    text.contains("n_ctx") ||
                    text.contains("kv cache") ||
                    text.contains("no space")
                ) ||
                text.contains("prompt is too long") ||
                text.contains("request exceeds") ||
                text.contains("tokens exceed")
        }
    }
}

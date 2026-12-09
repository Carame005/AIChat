package com.example.caramelai.data.remote

import com.example.caramelai.core.logging.AppLogger
import com.example.caramelai.core.logging.LogCategory
import com.example.caramelai.core.logging.LogFormat
import com.example.caramelai.core.logging.RedactingHttpInterceptor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class GenerationParams(
    val temperature: Float,
    val topP: Float,
    val topK: Int,
    val minP: Float,
    val repeatPenalty: Float,
    val maxTokens: Int,
    val repeatLastN: Int = 64,
    val dryMultiplier: Float = 0.8f,
    val dryBase: Float = 1.75f,
    val dryAllowedLength: Int = 2,
    val dryPenaltyLastN: Int = -1,
    val xtcProbability: Float = 0.5f,
    val xtcThreshold: Float = 0.1f,
    val cachePrompt: Boolean = true,
    val idSlot: Int? = null,
) {
    fun toRequest(
        model: String,
        messages: List<ChatMessageDto>,
        stream: Boolean,
    ): ChatCompletionRequest = ChatCompletionRequest(
        model = model,
        messages = messages,
        stream = stream,
        temperature = temperature.toDouble(),
        topP = topP.toDouble(),
        topK = topK,
        minP = minP.toDouble(),
        repeatPenalty = repeatPenalty.toDouble(),
        repeatLastN = repeatLastN.takeIf { it >= 0 },
        dryMultiplier = dryMultiplier.toDouble(),
        dryBase = dryBase.toDouble(),
        dryAllowedLength = dryAllowedLength,
        // llama-server OpenAI schema rejects -1 (0..INT_MAX only). Omit so the
        // server keeps its internal default (whole context).
        dryPenaltyLastN = dryPenaltyLastN.takeIf { it >= 0 },
        xtcProbability = xtcProbability.toDouble(),
        xtcThreshold = xtcThreshold.toDouble(),
        cachePrompt = cachePrompt,
        maxTokens = maxTokens,
        idSlot = idSlot,
    )
}

sealed interface ChatStreamEvent {
    data class Chunk(val text: String) : ChatStreamEvent
    data class Done(val finishReason: String?) : ChatStreamEvent
}

data class CompletionResult(
    val text: String,
    val finishReason: String?,
)

class LlmClient(
    private val logger: AppLogger = AppLogger.noop(),
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    },
) {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(RedactingHttpInterceptor(logger))
        .build()

    private val healthClient: OkHttpClient = client.newBuilder()
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    /** Completions may wait for router model load + generation. */
    private val completeClient: OkHttpClient = client.newBuilder()
        .readTimeout(5, TimeUnit.MINUTES)
        .build()

    suspend fun fetchServerContext(baseUrl: String, apiKey: String): Result<Int> {
        val base = normalizeBaseUrl(baseUrl).getOrElse { return Result.failure(it) }
        val url = "$base/props"
        return getJson(url, apiKey, healthClient).mapCatching { body ->
            // With --kv-unified every slot reports the full n_ctx (verified via
            // /slots: both slots return 12288), so use it directly. The router
            // reports n_ctx=0 before a model is loaded — ignore that.
            val props = json.decodeFromString(ServerPropsResponse.serializer(), body)
            props.defaultGenerationSettings?.nCtx?.takeIf { it > 0 }
                ?: error("n_ctx not available in /props")
        }.onSuccess { nCtx ->
            logger.i(LogCategory.NET, "props.nctx", fields = mapOf("nCtx" to nCtx))
        }
    }

    suspend fun health(baseUrl: String, apiKey: String): Result<String> {
        val base = normalizeBaseUrl(baseUrl).getOrElse { return Result.failure(it) }
        val url = "$base/health"
        return getJson(url, apiKey, healthClient).fold(
            onSuccess = { body ->
                logger.d(LogCategory.NET, "health.ok", fields = mapOf("host" to base))
                Result.success(body.ifBlank { "ok" })
            },
            onFailure = { err ->
                logger.w(LogCategory.NET, "health.fail", err, fields = mapOf("host" to base))
                val msg = err.message.orEmpty()
                if (msg.startsWith("HTTP ")) {
                    Result.failure(err)
                } else {
                    val detail = msg.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    Result.failure(
                        IOException(
                            "Cannot reach $url ($detail). Use the PC LAN IP and port, e.g. http://192.168.x.x:8081",
                            err,
                        ),
                    )
                }
            },
        )
    }

    suspend fun listModels(baseUrl: String, apiKey: String): Result<List<String>> {
        val base = normalizeBaseUrl(baseUrl).getOrElse { return Result.failure(it) }
        val url = "$base/v1/models"
        return getJson(url, apiKey, healthClient).mapCatching { body ->
            json.decodeFromString(ModelsListResponse.serializer(), body)
                .data.map { model -> model.id }
        }.onSuccess { models ->
            logger.d(LogCategory.NET, "models.count", fields = mapOf("n" to models.size))
        }
    }

    suspend fun complete(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessageDto>,
        params: GenerationParams,
    ): Result<String> = completeDetailed(baseUrl, apiKey, model, messages, params)
        .map { it.text }

    suspend fun completeDetailed(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessageDto>,
        params: GenerationParams,
    ): Result<CompletionResult> {
        val base = normalizeBaseUrl(baseUrl).getOrElse {
            logger.w(LogCategory.NET, "complete.badUrl", fields = mapOf("error" to it.message))
            return Result.failure(it)
        }
        val requestBody = params.toRequest(model = model, messages = messages, stream = false)
        val payload = json.encodeToString(ChatCompletionRequest.serializer(), requestBody)
        // autoload=true: llama-server router loads the model on first request if needed
        val url = "$base/v1/chat/completions?autoload=true"
        val startedAt = System.nanoTime()
        logger.i(
            LogCategory.NET,
            "complete.start",
            fields = linkedMapOf(
                "host" to base,
                "model" to model,
                "slot" to params.idSlot,
                "msgs" to messages.size,
                "chars" to messages.sumOf { it.content.length },
                "maxTokens" to params.maxTokens,
            ),
        )
        return suspendCancellableCoroutine { cont ->
            val builder = Request.Builder()
                .url(url)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
            if (apiKey.isNotBlank()) {
                builder.header("Authorization", "Bearer $apiKey")
            }
            val call = completeClient.newCall(builder.build())
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isActive) return
                    logger.e(
                        LogCategory.NET,
                        "complete.fail",
                        e,
                        fields = linkedMapOf(
                            "ms" to LogFormat.elapsedMs(startedAt),
                            "cancelled" to call.isCanceled(),
                        ),
                    )
                    cont.resume(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val body = it.body?.string().orEmpty()
                        val elapsedMs = LogFormat.elapsedMs(startedAt)
                        if (!it.isSuccessful) {
                            logger.e(
                                LogCategory.NET,
                                "complete.fail",
                                fields = linkedMapOf(
                                    "status" to it.code,
                                    "ms" to elapsedMs,
                                    "body" to LogFormat.oneLine(body, 200),
                                ),
                            )
                            cont.resume(
                                Result.failure(IOException("HTTP ${it.code}: $body")),
                            )
                            return
                        }
                        runCatching {
                            val parsed = json.decodeFromString(
                                ChatCompletionResponse.serializer(),
                                body,
                            )
                            val choice = parsed.choices.firstOrNull()
                            val text = choice?.message?.content?.trim().orEmpty()
                            CompletionResult(
                                text = text,
                                finishReason = choice?.finishReason,
                            )
                        }.fold(
                            onSuccess = { result ->
                                if (result.text.isBlank()) {
                                    logger.w(
                                        LogCategory.NET,
                                        "complete.empty",
                                        fields = mapOf("ms" to elapsedMs),
                                    )
                                    cont.resume(Result.failure(IOException("Empty completion")))
                                } else {
                                    logger.i(
                                        LogCategory.NET,
                                        "complete.ok",
                                        fields = linkedMapOf(
                                            "chars" to result.text.length,
                                            "finish" to result.finishReason,
                                            "ms" to elapsedMs,
                                        ),
                                    )
                                    cont.resume(Result.success(result))
                                }
                            },
                            onFailure = { err ->
                                logger.e(
                                    LogCategory.NET,
                                    "complete.parseFail",
                                    err,
                                    fields = mapOf("ms" to elapsedMs),
                                )
                                cont.resume(Result.failure(IOException(err.message, err)))
                            },
                        )
                    }
                }
            })
        }
    }

    fun streamChat(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessageDto>,
        params: GenerationParams,
    ): Flow<ChatStreamEvent> = callbackFlow {
        val base = normalizeBaseUrl(baseUrl).getOrElse {
            logger.w(LogCategory.NET, "sse.badUrl", fields = mapOf("error" to it.message))
            close(it)
            return@callbackFlow
        }
        val startedAt = System.nanoTime()
        var chunkCount = 0
        var streamedChars = 0
        var firstChunkMs = -1L
        val requestBody = params.toRequest(model = model, messages = messages, stream = true)
        val payload = json.encodeToString(ChatCompletionRequest.serializer(), requestBody)
        val url = "$base/v1/chat/completions?autoload=true"
        val builder = Request.Builder()
            .url(url)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .header("Accept", "text/event-stream")
        if (apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        val request = builder.build()

        logger.i(
            LogCategory.NET,
            "sse.start",
            fields = linkedMapOf(
                "host" to base,
                "model" to model,
                "slot" to params.idSlot,
                "msgs" to messages.size,
                "chars" to messages.sumOf { it.content.length },
                "maxTokens" to params.maxTokens,
                "temp" to params.temperature,
            ),
        )

        var finishReason: String? = null
        var completed = false
        fun completeDone() {
            if (completed) return
            completed = true
            logger.i(
                LogCategory.NET,
                "sse.done",
                fields = linkedMapOf(
                    "chunks" to chunkCount,
                    "chars" to streamedChars,
                    "finish" to finishReason,
                    "ms" to LogFormat.elapsedMs(startedAt),
                ),
            )
            trySend(ChatStreamEvent.Done(finishReason))
            close()
        }
        val factory = EventSources.createFactory(client)
        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String,
            ) {
                if (data == "[DONE]") {
                    completeDone()
                    return
                }
                chunkCount++
                if (firstChunkMs < 0L) {
                    firstChunkMs = LogFormat.elapsedMs(startedAt)
                    logger.d(
                        LogCategory.NET,
                        "sse.firstChunk",
                        fields = mapOf("ttftMs" to firstChunkMs),
                    )
                }
                try {
                    val chunk = json.decodeFromString(ChatCompletionChunk.serializer(), data)
                    val choice = chunk.choices.firstOrNull()
                    val reason = choice?.finishReason
                    if (!reason.isNullOrBlank()) {
                        finishReason = reason
                    }
                    val content = choice?.delta?.content
                    if (!content.isNullOrEmpty()) {
                        streamedChars += content.length
                        trySend(ChatStreamEvent.Chunk(content))
                    }
                } catch (_: Exception) {
                    // Ignore malformed intermediate chunks
                    logger.w(
                        LogCategory.NET,
                        "sse.badChunk",
                        fields = linkedMapOf(
                            "len" to data.length,
                            "head" to LogFormat.oneLine(data, 80),
                        ),
                    )
                }
            }

            override fun onFailure(
                eventSource: EventSource,
                t: Throwable?,
                response: Response?,
            ) {
                val body = response?.let { resp ->
                    runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                }.orEmpty()
                val message = when {
                    response != null && body.isNotBlank() ->
                        "HTTP ${response.code}: $body"
                    response != null ->
                        "HTTP ${response.code}"
                    !t?.message.isNullOrBlank() ->
                        t!!.message!!
                    else ->
                        "Streaming failed"
                }
                logger.e(
                    LogCategory.NET,
                    "sse.fail",
                    t,
                    fields = linkedMapOf(
                        "status" to response?.code,
                        "chunks" to chunkCount,
                        "chars" to streamedChars,
                        "ms" to LogFormat.elapsedMs(startedAt),
                        "body" to LogFormat.oneLine(body, 200),
                    ),
                )
                close(IOException(message, t))
            }

            override fun onClosed(eventSource: EventSource) {
                completeDone()
            }
        }

        val eventSource = factory.newEventSource(request, listener)
        awaitClose {
            logger.d(
                LogCategory.NET,
                "sse.close",
                fields = linkedMapOf(
                    "completed" to completed,
                    "chunks" to chunkCount,
                    "chars" to streamedChars,
                    "ms" to LogFormat.elapsedMs(startedAt),
                ),
            )
            eventSource.cancel()
        }
    }

    private fun normalizeBaseUrl(baseUrl: String): Result<String> {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) {
            return Result.failure(IOException("Base URL is empty"))
        }
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return Result.failure(
                IOException("Base URL must start with http:// (got: $trimmed)"),
            )
        }
        return Result.success(trimmed)
    }

    private suspend fun getJson(
        url: String,
        apiKey: String,
        httpClient: OkHttpClient,
    ): Result<String> = suspendCancellableCoroutine { cont ->
        val builder = Request.Builder().url(url).get()
        if (apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        val call = httpClient.newCall(builder.build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isActive) return
                cont.resume(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val body = it.body?.string().orEmpty()
                    if (it.isSuccessful) {
                        cont.resume(Result.success(body))
                    } else {
                        cont.resume(
                            Result.failure(IOException("HTTP ${it.code} from $url: $body")),
                        )
                    }
                }
            }
        })
    }

    companion object {
        const val CHAT_SLOT = 0
        const val SUMMARY_SLOT = 1
    }
}

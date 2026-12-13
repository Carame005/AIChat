package com.example.caramelai.core.logging

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.example.caramelai.data.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Tails [RotatingLogFile.ACTIVE_NAME] and POSTs new lines to the PC log receiver
 * (server [caramel-log-receiver.py], port 8082 by default).
 */
class PcLogSync(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val logger: AppLogger = AppLogger.noop(),
    private val json: Json = Json { encodeDefaults = true },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val logDir = context.getExternalFilesDir("logs") ?: File(context.filesDir, "logs")
    private val activeLog = File(logDir, RotatingLogFile.ACTIVE_NAME)
    private val offsetFile = File(logDir, OFFSET_FILE_NAME)
    private val uploadMutex = Mutex()
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private var loopJob: Job? = null

    fun start() {
        if (loopJob != null) return
        loopJob = scope.launch {
            while (isActive) {
                delay(POLL_MS)
                runCatching { uploadPending() }
                    .onFailure { err ->
                        logger.d(
                            LogCategory.APP,
                            "pcLogSync.skip",
                            fields = mapOf("reason" to (err.message ?: err::class.simpleName)),
                        )
                    }
            }
        }
    }

    suspend fun uploadPending() = withContext(Dispatchers.IO) {
        val settings = settingsRepository.settings.first()
        val baseUrl = settings.baseUrl.trim()
        if (baseUrl.isBlank()) return@withContext
        uploadMutex.withLock {
            doUpload(baseUrl, settings.apiKey)
        }
    }

    private fun doUpload(baseUrl: String, apiKey: String) {
        if (!activeLog.exists()) return
        var offset = readOffset()
        val length = activeLog.length()
        if (offset > length) offset = 0
        if (offset >= length) return
        val maxChunk = min(length - offset, MAX_CHUNK_BYTES.toLong())
        val chunk = readChunk(offset, maxChunk.toInt()) ?: return
        val url = logReceiverUrl(baseUrl)
            ?: throw IOException("Invalid base URL for log sync")
        val body = json.encodeToString(
            ClientLogPayload(
                deviceId = deviceId(),
                device = "${Build.MANUFACTURER} ${Build.MODEL}",
                sessionPid = android.os.Process.myPid(),
                offset = offset,
                fileName = RotatingLogFile.ACTIVE_NAME,
                chunk = chunk,
            ),
        )
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON_MEDIA))
            .header("Accept", "application/json")
        if (apiKey.isNotBlank()) {
            request.header("Authorization", "Bearer $apiKey")
        }
        http.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful && response.code != 204) {
                throw IOException("HTTP ${response.code}")
            }
        }
        writeOffset(offset + chunk.toByteArray(Charsets.UTF_8).size)
        logger.d(
            LogCategory.APP,
            "pcLogSync.ok",
            fields = mapOf("bytes" to chunk.length, "offset" to offset),
        )
    }

    private fun readChunk(offset: Long, maxBytes: Int): String? =
        activeLog.inputStream().use { stream ->
            stream.skip(offset)
            val buf = ByteArray(maxBytes)
            val read = stream.read(buf)
            if (read <= 0) null else String(buf, 0, read, Charsets.UTF_8)
        }

    private fun readOffset(): Long =
        if (!offsetFile.exists()) 0L else offsetFile.readText().trim().toLongOrNull() ?: 0L

    private fun writeOffset(value: Long) {
        logDir.mkdirs()
        offsetFile.writeText(value.toString())
    }

    private fun deviceId(): String {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
        ) ?: "unknown"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(androidId.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val DEFAULT_RECEIVER_PORT = 8082
        private const val POLL_MS = 15_000L
        private const val MAX_CHUNK_BYTES = 256 * 1024
        private const val OFFSET_FILE_NAME = "pc_sync.offset"
        private val JSON_MEDIA = "application/json".toMediaType()

        /**
         * Same host/scheme as llama-server [baseUrl], dedicated log receiver port.
         * `http://192.168.1.10:8081` → `http://192.168.1.10:8082/v1/client-logs`
         */
        fun logReceiverUrl(baseUrl: String): String? {
            val trimmed = baseUrl.trim().trimEnd('/')
            if (trimmed.isBlank()) return null
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return null
            return runCatching {
                val uri = URI(trimmed)
                val host = uri.host ?: return null
                val scheme = uri.scheme ?: "http"
                "$scheme://$host:$DEFAULT_RECEIVER_PORT/v1/client-logs"
            }.getOrNull()
        }
    }
}

@Serializable
private data class ClientLogPayload(
    val deviceId: String,
    val device: String,
    val sessionPid: Int,
    val offset: Long,
    val fileName: String,
    val chunk: String,
)
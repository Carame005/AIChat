package com.example.caramelai.core.logging

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class AppLogger(
    private val config: LogConfig = LogConfig(),
    private val fileWriter: FileLogWriter? = null,
) {
    fun v(
        category: LogCategory,
        message: String,
        throwable: Throwable? = null,
        fields: Map<String, Any?> = emptyMap(),
    ) = log(LogLevel.V, category, message, throwable, fields)

    fun d(
        category: LogCategory,
        message: String,
        throwable: Throwable? = null,
        fields: Map<String, Any?> = emptyMap(),
    ) = log(LogLevel.D, category, message, throwable, fields)

    fun i(
        category: LogCategory,
        message: String,
        throwable: Throwable? = null,
        fields: Map<String, Any?> = emptyMap(),
    ) = log(LogLevel.I, category, message, throwable, fields)

    fun w(
        category: LogCategory,
        message: String,
        throwable: Throwable? = null,
        fields: Map<String, Any?> = emptyMap(),
    ) = log(LogLevel.W, category, message, throwable, fields)

    fun e(
        category: LogCategory,
        message: String,
        throwable: Throwable? = null,
        fields: Map<String, Any?> = emptyMap(),
    ) = log(LogLevel.E, category, message, throwable, fields)

    fun log(
        level: LogLevel,
        category: LogCategory,
        message: String,
        throwable: Throwable? = null,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        if (!level.enabledBy(config.minLevel)) return
        val line = LogFormat.formatLine(
            level = level,
            category = category,
            thread = Thread.currentThread().name,
            message = message,
            throwable = throwable,
            fields = fields,
        )
        if (config.logcat) {
            Log.println(level.androidPriority(), "Caramel/${category.tag}", line.take(MAX_LOGCAT_CHARS))
        }
        if (config.file) {
            fileWriter?.enqueue(line)
        }
    }

    fun preview(text: String, maxChars: Int = config.previewChars): String =
        LogFormat.oneLine(text, maxChars)

    fun memory(
        category: LogCategory,
        label: String,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        log(LogLevel.D, category, label, fields = MemoryStats.current() + fields)
    }

    suspend fun <T> timed(
        category: LogCategory,
        label: String,
        fields: Map<String, Any?> = emptyMap(),
        block: suspend () -> T,
    ): T {
        val startNanos = System.nanoTime()
        return try {
            val result = block()
            d(category, "$label.ok", fields = fields + mapOf("ms" to LogFormat.elapsedMs(startNanos)))
            result
        } catch (cancelled: CancellationException) {
            i(category, "$label.cancelled", fields = fields + mapOf("ms" to LogFormat.elapsedMs(startNanos)))
            throw cancelled
        } catch (error: Throwable) {
            e(category, "$label.fail", error, fields = fields + mapOf("ms" to LogFormat.elapsedMs(startNanos)))
            throw error
        }
    }

    fun sessionStart(info: Map<String, Any?>) {
        i(LogCategory.APP, "session.start", fields = info)
        memory(LogCategory.MEMORY, "session.memory")
    }

    /** Flushes the queue synchronously; safe to call from an uncaught-exception handler. */
    fun flushBlocking(timeoutMs: Long = 400L) {
        val writer = fileWriter ?: return
        runCatching {
            runBlocking { withTimeoutOrNull(timeoutMs) { writer.drainNow() } }
        }
    }

    companion object {
        private const val MAX_LOGCAT_CHARS = 4000

        fun create(context: Context, config: LogConfig = LogConfig()): AppLogger {
            val dir = context.getExternalFilesDir("logs") ?: File(context.filesDir, "logs")
            val writer = if (config.file) FileLogWriter(dir, config) else null
            return AppLogger(config, writer)
        }

        /** Never writes anywhere; keeps optional logger params source-compatible. */
        fun noop(): AppLogger = AppLogger(
            config = LogConfig(minLevel = LogLevel.E, logcat = false, file = false),
            fileWriter = null,
        )
    }
}

private fun LogLevel.androidPriority(): Int = when (this) {
    LogLevel.V -> Log.VERBOSE
    LogLevel.D -> Log.DEBUG
    LogLevel.I -> Log.INFO
    LogLevel.W -> Log.WARN
    LogLevel.E -> Log.ERROR
}

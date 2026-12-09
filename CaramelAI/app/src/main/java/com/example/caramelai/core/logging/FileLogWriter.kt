package com.example.caramelai.core.logging

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Queues formatted lines and writes them on a single IO coroutine so callers (UI,
 * OkHttp, Dispatchers.Default) never touch the disk. Never blocks: when the queue
 * is full the oldest line is dropped instead of stalling request/stream threads.
 */
class FileLogWriter(
    dir: File,
    config: LogConfig,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val file = RotatingLogFile(dir, config.maxFileBytes, config.maxFiles)
    private val channel = Channel<String>(capacity = QUEUE_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val writeLock = Any()
    private var dropped = 0L

    init {
        scope.launch {
            for (line in channel) {
                writeSafely(line)
            }
        }
    }

    fun enqueue(line: String) {
        if (channel.trySend(line).isFailure) {
            dropped++
        }
    }

    /** Writes everything queued right now. Used before a crash lets the process die. */
    suspend fun drainNow() {
        while (true) {
            val line = channel.tryReceive().getOrNull() ?: break
            writeSafely(line)
        }
    }

    private fun writeSafely(line: String) {
        synchronized(writeLock) {
            runCatching {
                flushDroppedNotice()
                file.append(line)
            }
        }
    }

    private fun flushDroppedNotice() {
        if (dropped <= 0L) return
        val count = dropped
        dropped = 0L
        file.append(
            LogFormat.formatLine(
                level = LogLevel.W,
                category = LogCategory.APP,
                thread = "log-writer",
                message = "queueOverflow",
                fields = mapOf("dropped" to count),
            ),
        )
    }

    companion object {
        private const val QUEUE_CAPACITY = 1024
    }
}

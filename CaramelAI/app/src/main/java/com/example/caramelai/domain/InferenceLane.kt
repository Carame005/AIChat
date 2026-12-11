package com.example.caramelai.domain

import com.example.caramelai.core.logging.AppLogger
import com.example.caramelai.core.logging.LogCategory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Serializes chat generation ahead of summary completions without blocking the UI.
 *
 * Chat holds the lane while streaming. Summary requests wait for idle and may be
 * cancelled (preempted) if chat starts mid-request; the fold then requeues.
 */
class InferenceLane(
    private val logger: AppLogger = AppLogger.noop(),
) {
    private val chatHolders = AtomicInteger(0)
    private val _chatActive = MutableStateFlow(false)
    val chatActive: StateFlow<Boolean> = _chatActive.asStateFlow()

    private val summaryMutex = Mutex()
    private val activeSummary = AtomicReference<ActiveSummary?>(null)

    private class ActiveSummary(
        val preempted: AtomicBoolean = AtomicBoolean(false),
        val cancelHttp: AtomicReference<(() -> Unit)?> = AtomicReference(null),
    ) {
        fun cancel() {
            preempted.set(true)
            cancelHttp.get()?.invoke()
        }
    }

    fun beginChat(genId: String? = null) {
        val n = chatHolders.incrementAndGet()
        _chatActive.value = true
        val cancelled = preemptSummary()
        logger.d(
            LogCategory.NET,
            "lane.chatBegin",
            fields = linkedMapOf(
                "genId" to genId,
                "holders" to n,
                "preempted" to cancelled,
            ),
        )
    }

    fun endChat(genId: String? = null) {
        val n = chatHolders.decrementAndGet().coerceAtLeast(0)
        if (n == 0) {
            chatHolders.set(0)
            _chatActive.value = false
        } else {
            _chatActive.value = true
        }
        logger.d(
            LogCategory.NET,
            "lane.chatEnd",
            fields = linkedMapOf("genId" to genId, "holders" to n),
        )
    }

    val isChatActive: Boolean get() = chatHolders.get() > 0

    suspend fun awaitIdle() {
        if (!isChatActive) return
        chatActive.first { !it }
    }

    /**
     * Runs [block] only while chat is idle. [block] receives an [AtomicBoolean]
     * that flips if chat preempts, plus a registrar for an HTTP cancel callback.
     */
    suspend fun <T> runSummaryWhenIdle(
        foldId: String,
        block: suspend (preempted: AtomicBoolean, registerHttpCancel: (() -> Unit) -> Unit) -> T,
    ): T {
        awaitIdle()
        return summaryMutex.withLock {
            awaitIdle()
            val active = ActiveSummary()
            activeSummary.set(active)
            logger.d(
                LogCategory.SUMMARY,
                "lane.summaryBegin",
                fields = mapOf("foldId" to foldId, "overlap" to isChatActive),
            )
            try {
                if (active.preempted.get() || isChatActive) {
                    error(PREEMPTED_MESSAGE)
                }
                val result = block(active.preempted) { cancel ->
                    active.cancelHttp.set(cancel)
                }
                if (active.preempted.get()) {
                    error(PREEMPTED_MESSAGE)
                }
                result
            } finally {
                activeSummary.compareAndSet(active, null)
                logger.d(
                    LogCategory.SUMMARY,
                    "lane.summaryEnd",
                    fields = linkedMapOf(
                        "foldId" to foldId,
                        "preempted" to active.preempted.get(),
                    ),
                )
            }
        }
    }

    private fun preemptSummary(): Boolean {
        val active = activeSummary.getAndSet(null) ?: return false
        active.cancel()
        logger.i(LogCategory.SUMMARY, "lane.preempt", fields = emptyMap())
        return true
    }

    companion object {
        const val PREEMPTED_MESSAGE = "summary-preempted-by-chat"
        const val MAX_PREEMPTIONS_PER_FOLD = 3
    }
}

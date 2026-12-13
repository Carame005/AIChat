package com.example.caramelai.domain

import com.example.caramelai.core.logging.AppLogger
import com.example.caramelai.core.logging.LogCategory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
    /** Elapsed realtime when the last chat holder released (0 = never). */
    private val lastChatEndedAt = AtomicLong(0L)
    private val preemptCount = AtomicInteger(0)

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
            lastChatEndedAt.set(System.currentTimeMillis())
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

    /** Total summary preemptions since process start (diagnostics). */
    fun preemptTotal(): Int = preemptCount.get()

    suspend fun awaitIdle() {
        if (!isChatActive) return
        chatActive.first { !it }
    }

    /**
     * Waits until chat has been idle for at least [minIdleMs] so a summary fold
     * can finish between rapid user turns instead of being cancelled in a loop.
     */
    suspend fun awaitIdleFor(minIdleMs: Long) {
        while (true) {
            awaitIdle()
            if (minIdleMs <= 0L) return
            val endedAt = lastChatEndedAt.get()
            val waited = if (endedAt <= 0L) minIdleMs else System.currentTimeMillis() - endedAt
            val remaining = minIdleMs - waited
            if (remaining <= 0L) {
                if (!isChatActive) return
                continue
            }
            delay(remaining)
            if (!isChatActive) return
        }
    }

    /**
     * Runs [block] only while chat is idle. [block] receives an [AtomicBoolean]
     * that flips if chat preempts, plus a registrar for an HTTP cancel callback.
     */
    suspend fun <T> runSummaryWhenIdle(
        foldId: String,
        block: suspend (preempted: AtomicBoolean, registerHttpCancel: (() -> Unit) -> Unit) -> T,
    ): T {
        awaitIdleFor(MIN_IDLE_BEFORE_SUMMARY_MS)
        return summaryMutex.withLock {
            awaitIdleFor(MIN_IDLE_BEFORE_SUMMARY_MS)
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
        val n = preemptCount.incrementAndGet()
        logger.i(
            LogCategory.SUMMARY,
            "lane.preempt",
            fields = linkedMapOf("total" to n),
        )
        return true
    }

    companion object {
        const val PREEMPTED_MESSAGE = "summary-preempted-by-chat"
        const val MAX_PREEMPTIONS_PER_FOLD = 5
        /** Pause after chat ends before starting a summary so folds can finish. */
        const val MIN_IDLE_BEFORE_SUMMARY_MS = 1_500L
        /** Cap for idle wait after repeated preemptions (must count after chat ends). */
        const val MAX_IDLE_BEFORE_SUMMARY_MS = 60_000L

        /**
         * Idle required after chat before retrying a fold. Grows with [preemptions]
         * (`minIdleMs * 2^preemptions`) so a busy chat does not cancel the same
         * summary every 1.5s.
         */
        fun idleBeforeSummaryMs(
            preemptions: Int,
            minIdleMs: Long = MIN_IDLE_BEFORE_SUMMARY_MS,
            maxIdleMs: Long = MAX_IDLE_BEFORE_SUMMARY_MS,
        ): Long {
            if (minIdleMs <= 0L) return 0L
            val shift = preemptions.coerceIn(0, 20)
            return minOf(minIdleMs * (1L shl shift), maxIdleMs)
        }
    }
}

package com.example.caramelai.domain

import com.example.caramelai.core.logging.AppLogger
import com.example.caramelai.core.logging.LogCategory
import com.example.caramelai.data.db.MessageEntity
import com.example.caramelai.data.remote.LlmErrorClass
import com.example.caramelai.data.remote.LlmRequestIds
import com.example.caramelai.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs conversation summaries on an app-scoped scope so chat generation
 * cancel/stop does not abort in-flight memory updates. One mutex per
 * conversation serializes folds and avoids duplicate work.
 *
 * While a fold is queued or running, a shadow cut hides already-pending drops
 * from the next prompt build so chatting mid-update does not re-schedule the
 * same overflow in a loop.
 *
 * Summary LLM calls wait for [InferenceLane] idle and may be preempted by chat;
 * failed folds use a cooldown so the same range is not retried every turn.
 * After [InferenceLane.MAX_PREEMPTIONS_PER_FOLD] preemptions the fold is parked
 * until that conversation [register]s again, so a stale fold cannot fight
 * another bot's chat for the server KV cache.
 */
class SummaryCoordinator internal constructor(
    private val promptBuilder: PromptBuilder,
    private val inferenceLane: InferenceLane = InferenceLane(),
    private val logger: AppLogger = AppLogger.noop(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val store: SummaryStore,
    private val minIdleAfterPreemptMs: Long = InferenceLane.MIN_IDLE_BEFORE_SUMMARY_MS,
) {
    constructor(
        chatRepository: ChatRepository,
        promptBuilder: PromptBuilder,
        inferenceLane: InferenceLane = InferenceLane(),
        logger: AppLogger = AppLogger.noop(),
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        promptBuilder = promptBuilder,
        inferenceLane = inferenceLane,
        logger = logger,
        scope = scope,
        store = ChatSummaryStore(chatRepository),
    )
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val _active = MutableStateFlow<Set<String>>(emptySet())
    val active: StateFlow<Set<String>> = _active.asStateFlow()

    /** Farthest cut id we intend to apply; used as effective cut before DB lands. */
    private val shadowCuts = ConcurrentHashMap<String, String>()

    /** Messages waiting to be folded, keyed by conversation. */
    private val queued = ConcurrentHashMap<String, QueuedFold>()

    /** Work currently inside applySummaryUpdate (removed from [queued]). */
    private val inFlight = ConcurrentHashMap<String, QueuedFold>()

    /** Ensures only one drain loop runs per conversation. */
    private val draining = ConcurrentHashMap<String, Boolean>()

    /** After give-up, suppress re-queue of the same cut until cooldown expires. */
    private val cooldowns = ConcurrentHashMap<String, Cooldown>()

    /**
     * Folds that exceeded the preemption budget. Work stays in [queued] (shadow
     * cut intact) but drain does not restart until [register] for this conversation.
     */
    private val parked = ConcurrentHashMap<String, Boolean>()

    private data class Cooldown(
        val cutId: String?,
        val untilElapsedRealtime: Long,
        val errorClass: LlmErrorClass?,
    )

    private data class QueuedFold(
        val settings: AppSettings,
        val characterId: String,
        val cutId: String?,
        val dropped: List<MessageEntity>,
        val foldId: String = LlmRequestIds.next("f"),
        val preemptions: Int = 0,
        /** Chunk index → already-folded background text (survives preemption). */
        val chunkCache: Map<Int, String> = emptyMap(),
        val chunkMaxChars: Int = SummaryChunker.DEFAULT_MAX_CHARS,
    )

    /**
     * Cut that prompt building should honor: DB cut, or a farther in-flight
     * shadow cut so mid-update chats do not rediscover the same overflow.
     */
    suspend fun effectiveCut(
        conversationId: String,
        history: List<MessageEntity>,
    ): String? {
        val dbCut = store.getSummaryCut(conversationId)
        val shadow = shadowCuts[conversationId] ?: return dbCut
        return if (promptBuilder.isCutAhead(history, dbCut, shadow)) shadow else dbCut
    }

    /**
     * Runs [block] under the same per-conversation mutex used by folds,
     * so dialog saves cannot race background summarization.
     */
    suspend fun <T> withConversationLock(
        conversationId: String,
        block: suspend () -> T,
    ): T {
        val mutex = locks.getOrPut(conversationId) { Mutex() }
        return scope.async {
            mutex.withLock { block() }
        }.await()
    }

    /**
     * Queues the fold and registers the shadow cut without starting the LLM work.
     * Call before streaming so later turns do not rediscover the same overflow;
     * follow with [startDraining] once the reply is saved.
     */
    fun register(
        conversationId: String,
        settings: AppSettings,
        characterId: String,
        cutId: String?,
        dropped: List<MessageEntity>,
    ) {
        if (dropped.isEmpty() && cutId == null) return
        if (isCoolingDown(conversationId, cutId)) {
            logger.d(
                LogCategory.SUMMARY,
                "queue.cooldown",
                fields = linkedMapOf(
                    "conv" to conversationId.take(8),
                    "cut" to (cutId != null),
                ),
            )
            return
        }
        parked.remove(conversationId)
        enqueue(
            conversationId,
            settings,
            characterId,
            cutId,
            dropped,
            resetPreempts = true,
        )
    }

    /** Starts any fold work queued by [register]. No-op while the fold is parked. */
    fun startDraining(conversationId: String) {
        if (parked[conversationId] == true) {
            logger.d(
                LogCategory.SUMMARY,
                "drain.parked",
                fields = mapOf("conv" to conversationId.take(8)),
            )
            return
        }
        startDrainIfNeeded(conversationId)
    }

    internal fun isParked(conversationId: String): Boolean = parked[conversationId] == true

    internal fun hasQueuedWork(conversationId: String): Boolean = queued.containsKey(conversationId)

    internal fun isDraining(conversationId: String): Boolean = draining.containsKey(conversationId)

    private fun isCoolingDown(conversationId: String, cutId: String?): Boolean {
        val cool = cooldowns[conversationId] ?: return false
        val now = System.currentTimeMillis()
        if (now >= cool.untilElapsedRealtime) {
            cooldowns.remove(conversationId, cool)
            return false
        }
        return cool.cutId == cutId || (cutId == null && cool.cutId == null)
    }

    private fun enqueue(
        conversationId: String,
        settings: AppSettings,
        characterId: String,
        cutId: String?,
        dropped: List<MessageEntity>,
        foldId: String = LlmRequestIds.next("f"),
        preemptions: Int = 0,
        chunkCache: Map<Int, String> = emptyMap(),
        chunkMaxChars: Int = SummaryChunker.DEFAULT_MAX_CHARS,
        resetPreempts: Boolean = false,
    ) {
        queued.compute(conversationId) { _, existing ->
            if (existing == null) {
                QueuedFold(
                    settings = settings,
                    characterId = characterId,
                    cutId = cutId,
                    dropped = dropped,
                    foldId = foldId,
                    preemptions = if (resetPreempts) 0 else preemptions,
                    chunkCache = chunkCache,
                    chunkMaxChars = chunkMaxChars,
                )
            } else {
                val mergedById = LinkedHashMap<String, MessageEntity>()
                for (message in existing.dropped) mergedById[message.id] = message
                for (message in dropped) mergedById[message.id] = message
                QueuedFold(
                    settings = settings,
                    characterId = characterId,
                    cutId = cutId ?: existing.cutId,
                    dropped = mergedById.values.toList(),
                    foldId = existing.foldId,
                    preemptions = if (resetPreempts) {
                        0
                    } else {
                        maxOf(existing.preemptions, preemptions)
                    },
                    chunkCache = existing.chunkCache + chunkCache,
                    chunkMaxChars = minOf(existing.chunkMaxChars, chunkMaxChars),
                )
            }
        }
        val shadow = cutId ?: queued[conversationId]?.cutId
        if (shadow != null) {
            shadowCuts[conversationId] = shadow
        }
        logger.d(
            LogCategory.SUMMARY,
            "queue",
            fields = linkedMapOf(
                "conv" to conversationId.take(8),
                "foldId" to (queued[conversationId]?.foldId ?: foldId),
                "dropped" to dropped.size,
                "cut" to (cutId != null),
                "preempts" to preemptions,
            ),
        )
    }

    private fun startDrainIfNeeded(conversationId: String) {
        if (draining.putIfAbsent(conversationId, true) != null) return
        val mutex = locks.getOrPut(conversationId) { Mutex() }
        scope.launch {
            try {
                var attempt = 0
                while (true) {
                    val outcome = mutex.withLock {
                        val work = queued.remove(conversationId)
                            ?: return@withLock DrainOutcome.Idle
                        inFlight[conversationId] = work
                        val result = try {
                            foldUnderLock(conversationId, work)
                        } finally {
                            inFlight.remove(conversationId)
                        }
                        when (result) {
                            is FoldResult.Ok -> {
                                clearShadowIfCovered(conversationId)
                                cooldowns.remove(conversationId)
                                DrainOutcome.Continue
                            }
                            is FoldResult.Preempted -> {
                                val nextPreempts = work.preemptions + 1
                                enqueue(
                                    conversationId = conversationId,
                                    settings = work.settings,
                                    characterId = work.characterId,
                                    cutId = work.cutId,
                                    dropped = work.dropped,
                                    foldId = work.foldId,
                                    preemptions = nextPreempts,
                                    chunkCache = result.chunkCache.ifEmpty { work.chunkCache },
                                    chunkMaxChars = work.chunkMaxChars,
                                )
                                if (nextPreempts > InferenceLane.MAX_PREEMPTIONS_PER_FOLD) {
                                    parked[conversationId] = true
                                    logger.w(
                                        LogCategory.SUMMARY,
                                        "park",
                                        fields = linkedMapOf(
                                            "conv" to conversationId.take(8),
                                            "foldId" to work.foldId,
                                            "preempts" to nextPreempts,
                                            "laneTotal" to inferenceLane.preemptTotal(),
                                        ),
                                    )
                                    DrainOutcome.Idle
                                } else {
                                    DrainOutcome.RetryPreempt(nextPreempts)
                                }
                            }
                            is FoldResult.Failed -> {
                                if (result.errorClass == LlmErrorClass.CONTEXT_EXCEEDED &&
                                    work.chunkMaxChars > SummaryChunker.MIN_CHARS_ON_OVERFLOW
                                ) {
                                    val halved = (work.chunkMaxChars / 2)
                                        .coerceAtLeast(SummaryChunker.MIN_CHARS_ON_OVERFLOW)
                                    logger.w(
                                        LogCategory.SUMMARY,
                                        "rechunk",
                                        fields = linkedMapOf(
                                            "foldId" to work.foldId,
                                            "from" to work.chunkMaxChars,
                                            "to" to halved,
                                        ),
                                    )
                                    enqueue(
                                        conversationId = conversationId,
                                        settings = work.settings,
                                        characterId = work.characterId,
                                        cutId = work.cutId,
                                        dropped = work.dropped,
                                        foldId = work.foldId,
                                        preemptions = work.preemptions,
                                        chunkCache = emptyMap(),
                                        chunkMaxChars = halved,
                                    )
                                    DrainOutcome.Retry
                                } else if (attempt < MAX_RETRIES) {
                                    enqueue(
                                        conversationId,
                                        work.settings,
                                        work.characterId,
                                        work.cutId,
                                        work.dropped,
                                        foldId = work.foldId,
                                        preemptions = work.preemptions,
                                        chunkCache = work.chunkCache,
                                        chunkMaxChars = work.chunkMaxChars,
                                    )
                                    DrainOutcome.Retry
                                } else {
                                    shadowCuts.remove(conversationId)
                                    queued.remove(conversationId)
                                    enterCooldown(conversationId, work.cutId, result.errorClass)
                                    logger.w(
                                        LogCategory.SUMMARY,
                                        "giveup",
                                        fields = linkedMapOf(
                                            "conv" to conversationId.take(8),
                                            "foldId" to work.foldId,
                                            "attempt" to attempt,
                                            "dropped" to work.dropped.size,
                                            "errClass" to result.errorClass?.name,
                                        ),
                                    )
                                    DrainOutcome.Idle
                                }
                            }
                        }
                    }
                    when (outcome) {
                        DrainOutcome.Idle -> break
                        DrainOutcome.Continue -> {
                            attempt = 0
                        }
                        is DrainOutcome.RetryPreempt -> {
                            attempt++
                            val idleMs = InferenceLane.idleBeforeSummaryMs(
                                preemptions = outcome.preemptions,
                                minIdleMs = minIdleAfterPreemptMs,
                            )
                            logger.w(
                                LogCategory.SUMMARY,
                                "retry.preempt",
                                fields = linkedMapOf(
                                    "attempt" to attempt,
                                    "preempts" to outcome.preemptions,
                                    "idleMs" to idleMs,
                                    "laneTotal" to inferenceLane.preemptTotal(),
                                ),
                            )
                            inferenceLane.awaitIdleFor(idleMs)
                        }
                        DrainOutcome.Retry -> {
                            attempt++
                            val delayMs = RETRY_BASE_DELAY_MS * attempt
                            logger.w(
                                LogCategory.SUMMARY,
                                "retry",
                                fields = mapOf("attempt" to attempt, "delayMs" to delayMs),
                            )
                            delay(delayMs)
                        }
                    }
                }
            } finally {
                draining.remove(conversationId)
                releaseIfIdle(conversationId)
                if (parked[conversationId] != true && queued.containsKey(conversationId)) {
                    startDrainIfNeeded(conversationId)
                }
            }
        }
    }

    private fun enterCooldown(
        conversationId: String,
        cutId: String?,
        errorClass: LlmErrorClass?,
    ) {
        cooldowns[conversationId] = Cooldown(
            cutId = cutId,
            untilElapsedRealtime = System.currentTimeMillis() + COOLDOWN_MS,
            errorClass = errorClass,
        )
    }

    /** Drops the per-conversation mutex once nothing is pending (avoids a slow leak). */
    private fun releaseIfIdle(conversationId: String) {
        if (queued.containsKey(conversationId) ||
            inFlight.containsKey(conversationId) ||
            draining.containsKey(conversationId) ||
            shadowCuts.containsKey(conversationId) ||
            parked[conversationId] == true
        ) {
            return
        }
        logger.d(
            LogCategory.SUMMARY,
            "release",
            fields = linkedMapOf(
                "locks" to locks.size,
                "queued" to queued.size,
                "inFlight" to inFlight.size,
                "draining" to draining.size,
                "shadow" to shadowCuts.size,
                "active" to _active.value.size,
            ),
        )
        locks.remove(conversationId)
    }

    private sealed class DrainOutcome {
        data object Idle : DrainOutcome()
        data object Continue : DrainOutcome()
        data object Retry : DrainOutcome()
        data class RetryPreempt(val preemptions: Int) : DrainOutcome()
    }

    private sealed class FoldResult {
        data object Ok : FoldResult()
        data class Preempted(val chunkCache: Map<Int, String> = emptyMap()) : FoldResult()
        data class Failed(
            val errorClass: LlmErrorClass? = null,
            val chunkCache: Map<Int, String> = emptyMap(),
        ) : FoldResult()
    }

    private suspend fun clearShadowIfCovered(conversationId: String) {
        val shadow = shadowCuts[conversationId] ?: return
        val history = store.getMessagesSnapshot(conversationId)
        val dbCut = store.getSummaryCut(conversationId)
        if (!promptBuilder.isCutAhead(history, dbCut, shadow)) {
            shadowCuts.remove(conversationId)
        }
    }

    private suspend fun foldUnderLock(
        conversationId: String,
        work: QueuedFold,
    ): FoldResult {
        val currentCut = store.getSummaryCut(conversationId)
        val history = store.getMessagesSnapshot(conversationId)
        val pending = promptBuilder.pendingSummaryWork(
            history = history,
            currentCut = currentCut,
            proposedCut = work.cutId,
            dropped = work.dropped,
        )
        if (!pending.hasWork) {
            logger.d(
                LogCategory.SUMMARY,
                "skip",
                fields = mapOf("foldId" to work.foldId, "reason" to "noWork"),
            )
            return FoldResult.Ok
        }
        val foldCut = pending.cutId ?: pending.dropped.lastOrNull()?.id
        _active.update { it + conversationId }
        try {
            val outcome = store.applySummaryUpdate(
                conversationId = conversationId,
                settings = work.settings,
                characterId = work.characterId,
                newCutId = foldCut,
                dropped = pending.dropped,
                foldId = work.foldId,
                chunkCache = work.chunkCache,
                chunkMaxChars = work.chunkMaxChars,
                inferenceLane = inferenceLane,
            )
            return when (outcome.status) {
                ChatRepository.SummaryStatus.OK -> FoldResult.Ok
                ChatRepository.SummaryStatus.PREEMPTED ->
                    FoldResult.Preempted(outcome.chunkCache)
                ChatRepository.SummaryStatus.FAILED ->
                    FoldResult.Failed(outcome.errorClass, outcome.chunkCache)
            }
        } finally {
            _active.update { it - conversationId }
        }
    }

    companion object {
        private const val MAX_RETRIES = 2
        private const val RETRY_BASE_DELAY_MS = 2_500L
        /** After give-up, do not re-register the same cut for this long. */
        private const val COOLDOWN_MS = 120_000L
    }
}

internal interface SummaryStore {
    suspend fun getSummaryCut(conversationId: String): String?
    suspend fun getMessagesSnapshot(conversationId: String): List<MessageEntity>
    suspend fun applySummaryUpdate(
        conversationId: String,
        settings: AppSettings,
        characterId: String,
        newCutId: String?,
        dropped: List<MessageEntity>,
        foldId: String,
        chunkCache: Map<Int, String>,
        chunkMaxChars: Int,
        inferenceLane: InferenceLane,
    ): ChatRepository.SummaryOutcome
}

internal class ChatSummaryStore(
    private val chatRepository: ChatRepository,
) : SummaryStore {
    override suspend fun getSummaryCut(conversationId: String): String? =
        chatRepository.getSummaryCut(conversationId)

    override suspend fun getMessagesSnapshot(conversationId: String): List<MessageEntity> =
        chatRepository.getMessagesSnapshot(conversationId)

    override suspend fun applySummaryUpdate(
        conversationId: String,
        settings: AppSettings,
        characterId: String,
        newCutId: String?,
        dropped: List<MessageEntity>,
        foldId: String,
        chunkCache: Map<Int, String>,
        chunkMaxChars: Int,
        inferenceLane: InferenceLane,
    ): ChatRepository.SummaryOutcome = chatRepository.applySummaryUpdate(
        conversationId = conversationId,
        settings = settings,
        characterId = characterId,
        newCutId = newCutId,
        dropped = dropped,
        foldId = foldId,
        chunkCache = chunkCache,
        chunkMaxChars = chunkMaxChars,
        inferenceLane = inferenceLane,
    )
}

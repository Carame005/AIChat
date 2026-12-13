package com.example.caramelai.domain

import androidx.room.withTransaction
import com.example.caramelai.core.logging.AppLogger
import com.example.caramelai.core.logging.LogCategory
import com.example.caramelai.core.logging.LogFormat
import com.example.caramelai.data.db.AppDatabase
import com.example.caramelai.data.db.ConversationDao
import com.example.caramelai.data.db.ConversationEntity
import com.example.caramelai.data.db.MessageDao
import com.example.caramelai.data.db.MessageEntity
import com.example.caramelai.data.db.MessageRole
import com.example.caramelai.data.db.MessageVariants
import com.example.caramelai.data.db.PersonaEntity
import com.example.caramelai.data.remote.ChatMessageDto
import com.example.caramelai.data.remote.ChatStreamEvent
import com.example.caramelai.data.remote.GenerationParams
import com.example.caramelai.data.remote.LlmClient
import com.example.caramelai.data.remote.LlmErrorClass
import com.example.caramelai.data.remote.LlmException
import com.example.caramelai.data.remote.LlmRequestIds
import com.example.caramelai.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class ChatRepository(
    private val characterRepository: CharacterRepository,
    private val personaRepository: PersonaRepository,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val llmClient: LlmClient,
    private val promptBuilder: PromptBuilder,
    private val database: AppDatabase,
    private val logger: AppLogger = AppLogger.noop(),
    private val contextBudget: ContextBudgetManager = ContextBudgetManager(logger),
    private val inferenceLane: InferenceLane = InferenceLane(logger),
) {
    /** Last firstKeptMessageId per conversation — detects sliding-window KV breaks. */
    private val lastFirstKeptId = ConcurrentHashMap<String, String>()
    enum class SummaryStatus { OK, FAILED, PREEMPTED }

    data class SummaryOutcome(
        val status: SummaryStatus,
        val errorClass: LlmErrorClass? = null,
        val chunkCache: Map<Int, String> = emptyMap(),
    ) {
        val ok: Boolean get() = status == SummaryStatus.OK
    }
    fun observeConversations(characterId: String): Flow<List<ConversationEntity>> =
        conversationDao.observeByCharacter(characterId)

    fun observeConversation(id: String): Flow<ConversationEntity?> =
        conversationDao.observeById(id)

    fun observeMessages(conversationId: String): Flow<List<MessageEntity>> =
        messageDao.observeByConversation(conversationId)

    suspend fun createConversation(
        characterId: String,
        personaId: String? = null,
        useDarkPreset: Boolean = false,
    ): ConversationEntity {
        val character = characterRepository.getById(characterId)
            ?: error("Character not found")
        val now = System.currentTimeMillis()
        val conversation = ConversationEntity(
            id = UUID.randomUUID().toString(),
            characterId = characterId,
            title = "Chat with ${character.name}",
            personaId = personaId,
            createdAt = now,
            updatedAt = now,
            useDarkPreset = useDarkPreset,
        )
        conversationDao.upsert(conversation)
        val greetings = buildList {
            if (character.greeting.isNotBlank()) add(character.greeting)
            addAll(
                MessageVariants.decode(character.alternateGreetingsJson)
                    .filter { it.isNotBlank() },
            )
        }
        if (greetings.isNotEmpty()) {
            val base = MessageEntity(
                id = UUID.randomUUID().toString(),
                conversationId = conversation.id,
                role = MessageRole.ASSISTANT,
                content = greetings.first(),
                createdAt = now,
            )
            messageDao.upsert(
                if (greetings.size == 1) base
                else MessageVariants.withActive(base, greetings, activeIndex = 0),
            )
        }
        return conversation
    }

    suspend fun findOrCreateLatestConversation(
        characterId: String,
        defaultPersonaId: String? = null,
        useDarkPreset: Boolean = false,
    ): ConversationEntity {
        return conversationDao.getLatestForCharacter(characterId)
            ?: createConversation(characterId, defaultPersonaId, useDarkPreset)
    }

    suspend fun deleteConversation(id: String) {
        conversationDao.deleteById(id)
    }

    suspend fun setConversationPersona(conversationId: String, personaId: String?) {
        conversationDao.updatePersona(
            id = conversationId,
            personaId = personaId,
            updatedAt = System.currentTimeMillis(),
        )
    }

    suspend fun setDarkPreset(conversationId: String, enabled: Boolean) {
        conversationDao.updateDarkPreset(
            id = conversationId,
            enabled = enabled,
            updatedAt = System.currentTimeMillis(),
        )
    }

    sealed interface MemoryUpdateResult {
        data object Updated : MemoryUpdateResult
        data class Conflict(val current: ConversationEntity) : MemoryUpdateResult
    }

    /**
     * Compare-and-set memory write. Fails if [expectedSummary]/[expectedCut] no longer
     * match the row (e.g. a background fold landed while the dialog was open).
     * Blank [summary] also clears the cut so older turns become visible again.
     */
    suspend fun updateConversationMemory(
        conversationId: String,
        summary: String,
        pinnedMemory: String,
        expectedSummary: String,
        expectedCut: String?,
    ): MemoryUpdateResult = database.withTransaction {
        val current = conversationDao.getById(conversationId)
            ?: return@withTransaction MemoryUpdateResult.Conflict(
                ConversationEntity(
                    id = conversationId,
                    characterId = "",
                    title = "",
                ),
            )
        if (current.summary != expectedSummary || current.summaryUpToMessageId != expectedCut) {
            return@withTransaction MemoryUpdateResult.Conflict(current)
        }
        val trimmed = summary.trim()
        val pinned = pinnedMemory.trim()
        val now = System.currentTimeMillis()
        if (trimmed.isEmpty()) {
            conversationDao.updateMemoryAndCut(
                id = conversationId,
                summary = "",
                cutId = null,
                pinned = pinned,
                updatedAt = now,
            )
        } else {
            conversationDao.updateMemoryAndCut(
                id = conversationId,
                summary = trimmed,
                cutId = current.summaryUpToMessageId,
                pinned = pinned,
                updatedAt = now,
            )
        }
        MemoryUpdateResult.Updated
    }

    suspend fun addUserMessage(conversationId: String, content: String): MessageEntity {
        val message = MessageEntity(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            role = MessageRole.USER,
            content = content.trim(),
            createdAt = System.currentTimeMillis(),
        )
        messageDao.upsert(message)
        touchConversation(conversationId)
        return message
    }

    /**
     * Updates a message and removes every message that came after it so the
     * model never keeps answering a superseded branch of the chat.
     */
    suspend fun editMessage(
        conversationId: String,
        messageId: String,
        content: String,
    ): MessageEntity? = database.withTransaction {
        val messages = messageDao.getByConversation(conversationId)
        val index = messages.indexOfFirst { it.id == messageId }
        if (index < 0) return@withTransaction null
        val existing = messages[index]
        val trimmed = content.trim()
        val updated = if (existing.role == MessageRole.ASSISTANT) {
            val variants = MessageVariants.listOf(existing).toMutableList()
            val active = existing.activeVariantIndex.coerceIn(0, variants.lastIndex)
            variants[active] = trimmed
            MessageVariants.withActive(existing, variants, active)
        } else {
            MessageVariants.withActive(
                existing,
                variants = listOf(trimmed),
                activeIndex = 0,
            )
        }
        messageDao.update(updated)
        deleteMessagesFrom(messages, index + 1)
        invalidateSummaryIfNeeded(conversationId, messages, index)
        touchConversation(conversationId)
        updated
    }

    /**
     * Deletes [messageId] and every later message. Removing only a middle
     * message leaves a broken turn order that gets merged and makes the model
     * answer the wrong prompt.
     */
    suspend fun deleteMessage(conversationId: String, messageId: String) {
        database.withTransaction {
            val messages = messageDao.getByConversation(conversationId)
            val index = messages.indexOfFirst { it.id == messageId }
            if (index < 0) return@withTransaction
            invalidateSummaryIfNeeded(conversationId, messages, index)
            deleteMessagesFrom(messages, index)
            touchConversation(conversationId)
        }
    }

    suspend fun deleteLastAssistantMessage(conversationId: String): Boolean {
        val last = messageDao.getLast(conversationId) ?: return false
        if (last.role != MessageRole.ASSISTANT) return false
        messageDao.deleteById(last.id)
        touchConversation(conversationId)
        return true
    }

    suspend fun getLastMessage(conversationId: String): MessageEntity? =
        messageDao.getLast(conversationId)

    suspend fun renameConversation(conversationId: String, title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        conversationDao.updateTitle(
            id = conversationId,
            title = trimmed,
            updatedAt = System.currentTimeMillis(),
        )
    }

    suspend fun getMessagesSnapshot(conversationId: String): List<MessageEntity> =
        messageDao.getByConversation(conversationId)

    suspend fun getSummaryCut(conversationId: String): String? =
        conversationDao.getById(conversationId)?.summaryUpToMessageId

    suspend fun appendToAssistantMessage(
        conversationId: String,
        messageId: String,
        addition: String,
    ): MessageEntity? {
        val existing = messageDao.getById(messageId) ?: return null
        if (existing.conversationId != conversationId) return null
        if (existing.role != MessageRole.ASSISTANT) return null
        val cleaned = sanitizeAssistantOutput(conversationId, addition)
        val joined = promptBuilder.joinAssistantContinuation(existing.content, cleaned)
        val variants = MessageVariants.listOf(existing).toMutableList()
        val index = existing.activeVariantIndex.coerceIn(0, variants.lastIndex)
        variants[index] = joined
        val updated = MessageVariants.withActive(existing, variants, index)
        messageDao.update(updated)
        touchConversation(conversationId)
        return updated
    }

    /** Appends a regenerated reply as a new variant and selects it. */
    suspend fun addAssistantVariant(
        conversationId: String,
        messageId: String,
        content: String,
    ): MessageEntity? {
        val existing = messageDao.getById(messageId) ?: return null
        if (existing.conversationId != conversationId) return null
        if (existing.role != MessageRole.ASSISTANT) return null
        val cleaned = sanitizeAssistantOutput(conversationId, content)
        if (cleaned.isBlank()) return existing
        val variants = MessageVariants.listOf(existing) + cleaned
        val updated = MessageVariants.withActive(existing, variants, variants.lastIndex)
        messageDao.update(updated)
        touchConversation(conversationId)
        return updated
    }

    suspend fun setActiveVariant(
        conversationId: String,
        messageId: String,
        index: Int,
    ): MessageEntity? {
        val existing = messageDao.getById(messageId) ?: return null
        if (existing.conversationId != conversationId) return null
        if (existing.role != MessageRole.ASSISTANT) return null
        val variants = MessageVariants.listOf(existing)
        if (variants.isEmpty()) return existing
        val updated = MessageVariants.withActive(existing, variants, index)
        messageDao.update(updated)
        touchConversation(conversationId)
        return updated
    }

    suspend fun branchConversation(
        sourceConversationId: String,
        upToMessageId: String,
    ): ConversationEntity = database.withTransaction {
        val source = conversationDao.getById(sourceConversationId)
            ?: error("Conversation not found")
        val messages = messageDao.getByConversation(sourceConversationId)
        val cutIndex = messages.indexOfFirst { it.id == upToMessageId }
        if (cutIndex < 0) error("Message not found")
        val kept = messages.take(cutIndex + 1)
        val now = System.currentTimeMillis()
        val idMap = kept.associate { it.id to UUID.randomUUID().toString() }
        val branchedSummaryCut = source.summaryUpToMessageId
            ?.takeIf { cutId -> kept.any { it.id == cutId } }
            ?.let { idMap[it] }
        // Cut after the branch point (or missing) would leave future facts in memory.
        val keepSummary = branchedSummaryCut != null && source.summary.isNotBlank()
        val branched = ConversationEntity(
            id = UUID.randomUUID().toString(),
            characterId = source.characterId,
            title = source.title + " (branch)",
            personaId = source.personaId,
            createdAt = now,
            updatedAt = now,
            summary = if (keepSummary) source.summary else "",
            summaryUpToMessageId = if (keepSummary) branchedSummaryCut else null,
            pinnedMemory = source.pinnedMemory,
            previousSummary = "",
            useDarkPreset = source.useDarkPreset,
        )
        conversationDao.upsert(branched)
        val copies = kept.mapIndexed { index, message ->
            message.copy(
                id = idMap[message.id] ?: UUID.randomUUID().toString(),
                conversationId = branched.id,
                createdAt = now + index,
            )
        }
        messageDao.upsertAll(copies)
        branched
    }

    data class StreamReplyPlan(
        val events: Flow<ChatStreamEvent>,
        val newSummaryUpToMessageId: String?,
        val droppedForSummary: List<MessageEntity>,
        val estTokens: Int = 0,
        val reqId: String? = null,
        val modelId: String? = null,
    )

    fun streamReply(
        conversationId: String,
        settings: AppSettings,
        characterId: String,
        continueMode: Boolean = false,
        excludeMessageId: String? = null,
        avoidTexts: List<String> = emptyList(),
        revisionInstruction: String? = null,
        strengthenStyleNote: Boolean = false,
        continueRejectedOpening: String? = null,
    ): Flow<ChatStreamEvent> = flow {
        val plan = prepareStreamReply(
            conversationId = conversationId,
            settings = settings,
            characterId = characterId,
            continueMode = continueMode,
            excludeMessageId = excludeMessageId,
            avoidTexts = avoidTexts,
            revisionInstruction = revisionInstruction,
            strengthenStyleNote = strengthenStyleNote,
            continueRejectedOpening = continueRejectedOpening,
        )
        plan.events.collect { emit(it) }
    }

    suspend fun prepareStreamReply(
        conversationId: String,
        settings: AppSettings,
        characterId: String,
        continueMode: Boolean = false,
        excludeMessageId: String? = null,
        avoidTexts: List<String> = emptyList(),
        revisionInstruction: String? = null,
        strengthenStyleNote: Boolean = false,
        continueRejectedOpening: String? = null,
        /**
         * In-flight / shadow cut from [SummaryCoordinator]. When set (and ahead of
         * the DB cut), history after this id is used so mid-update chats do not
         * rediscover the same overflow.
         */
        effectiveSummaryCut: String? = null,
    ): StreamReplyPlan = withContext(Dispatchers.Default) {
        val character = characterRepository.getById(characterId)
            ?: error("Character not found")
        val conversation = conversationDao.getById(conversationId)
        val persona = resolvePersona(conversation?.personaId, settings)
        val userName = persona?.name?.takeIf { it.isNotBlank() } ?: settings.userName
        val history = messageDao.getByConversation(conversationId)
            .filter { excludeMessageId == null || it.id != excludeMessageId }
        val positionById = promptBuilder.buildPositionIndex(history)

        // Hard overflow only (ratio 1.0) advances the summary cut. Soft-trim must not.
        val dbCut = conversation?.summaryUpToMessageId
        val cutForBuild = when {
            effectiveSummaryCut != null &&
                promptBuilder.isCutAhead(history, dbCut, effectiveSummaryCut, positionById) ->
                effectiveSummaryCut
            else -> dbCut
        }
        // Regen / revise-by-prompt discard the current reply; they must not advance
        // the summary cut (avoid-texts would otherwise shrink the budget and "count").
        val isRewrite = excludeMessageId != null

        fun resolveCut(latestDbCut: String?): String? = when {
            cutForBuild != null &&
                promptBuilder.isCutAhead(history, latestDbCut, cutForBuild, positionById) -> cutForBuild
            else -> latestDbCut
        }

        val useDarkPreset = conversation?.useDarkPreset == true
        val activePreset = if (useDarkPreset) {
            RoleplayPreset.intense(settings)
        } else {
            null
        }
        val budgetedContext = settings.budgetedContextSize()
        val built = promptBuilder.buildDetailed(
            character = character,
            history = history,
            persona = persona,
            fallbackUserName = settings.userName,
            contextSize = budgetedContext,
            maxTokens = settings.maxTokens,
            continueMode = continueMode,
            globalBehavior = settings.globalBehavior,
            avoidTexts = avoidTexts,
            revisionInstruction = revisionInstruction,
            summary = conversation?.summary.orEmpty(),
            pinnedMemory = conversation?.pinnedMemory.orEmpty(),
            summaryUpToMessageId = resolveCut(dbCut),
            strengthenStyleNote = strengthenStyleNote,
            softTargetRatio = 1.0f,
            continueRejectedOpening = continueRejectedOpening,
            systemPrefix = activePreset?.systemPrefix.orEmpty(),
            postHistoryNote = activePreset?.postHistoryDepth1.orEmpty(),
            replyLength = settings.replyLength,
        )

        // Hard overflow: fold in the background when warranted. The prompt keeps the
        // persisted memory block; no raw transcript is injected anywhere.
        val plan = if (isRewrite || built.droppedForSummary.isEmpty()) {
            built.copy(
                newSummaryUpToMessageId = if (isRewrite) null else built.newSummaryUpToMessageId,
                droppedForSummary = if (isRewrite) emptyList() else built.droppedForSummary,
            )
        } else {
            val shouldFold = promptBuilder.shouldAdvanceSummaryCut(
                history = history,
                currentCut = dbCut ?: cutForBuild,
                dropped = built.droppedForSummary,
                userName = userName,
                characterName = character.name,
                positionById = positionById,
            )
            if (shouldFold) {
                built
            } else {
                // Not folding yet — nothing to fold, but the cut must not move.
                logger.d(
                    LogCategory.SUMMARY,
                    "fold.defer",
                    fields = mapOf("dropped" to built.droppedForSummary.size),
                )
                built.copy(
                    newSummaryUpToMessageId = null,
                    droppedForSummary = emptyList(),
                )
            }
        }

        val revising = !revisionInstruction.isNullOrBlank()
        val regenerating = avoidTexts.isNotEmpty() && !revising
        // Base samplers from Settings; INTENSE overrides the five fields + dryBase/length.
        // Regen/revise adjustments still apply on top of that base.
        val baseParams = GenerationParams(
            temperature = settings.temperature,
            topP = settings.topP,
            topK = settings.topK,
            minP = settings.minP,
            repeatPenalty = settings.repeatPenalty,
            maxTokens = settings.maxTokens,
            repeatLastN = settings.repeatLastN,
            dryMultiplier = settings.dryMultiplier,
            dryBase = settings.dryBase,
            dryAllowedLength = settings.dryAllowedLength,
            dryPenaltyLastN = settings.dryPenaltyLastN,
            xtcProbability = settings.xtcProbability,
            xtcThreshold = settings.xtcThreshold,
            idSlot = LlmClient.CHAT_SLOT,
        ).let { if (activePreset != null) it.withPreset(activePreset) else it }
        val params = baseParams.copy(
            temperature = when {
                // Instruction-following needs lower entropy than free regen.
                revising -> (baseParams.temperature * 0.7f).coerceIn(0.45f, 0.85f)
                regenerating -> (baseParams.temperature + 0.15f).coerceAtMost(1.5f)
                else -> baseParams.temperature
            },
            dryMultiplier = when {
                revising -> (baseParams.dryMultiplier * 0.5f).coerceAtLeast(0f)
                regenerating -> (baseParams.dryMultiplier + 0.2f).coerceAtMost(2.0f)
                else -> baseParams.dryMultiplier
            },
            xtcProbability = if (revising) {
                (baseParams.xtcProbability * 0.5f).coerceAtLeast(0f)
            } else {
                baseParams.xtcProbability
            },
        )
        val modelId = com.example.caramelai.data.remote.LlmModels.normalizeId(settings.modelId)
        val rawEstTokens = plan.messages.sumOf { promptBuilder.estimateTokens(it.content) + 8 }
        val estTokens = contextBudget.calibrateEstimate(modelId, rawEstTokens)
        val reqId = LlmRequestIds.next("s")
        val events = llmClient.streamChat(
            baseUrl = settings.baseUrl,
            apiKey = settings.apiKey,
            model = modelId,
            messages = plan.messages,
            params = params,
            reqId = reqId,
        )
        val mode = when {
            revising -> "revise"
            regenerating -> "regen"
            continueMode -> "continue"
            else -> "new"
        }
        val firstKept = built.firstKeptMessageId
        val prevFirstKept = lastFirstKeptId[conversationId]
        val prefixStable = when {
            firstKept == null -> true
            prevFirstKept == null -> true
            else -> firstKept == prevFirstKept
        }
        if (firstKept != null) {
            lastFirstKeptId[conversationId] = firstKept
        }
        logger.d(
            LogCategory.PROMPT,
            "prompt.build",
            fields = linkedMapOf(
                "reqId" to reqId,
                "hist" to history.size,
                "out" to plan.messages.size,
                "chars" to plan.messages.sumOf { it.content.length },
                "estTokens" to estTokens,
                "rawEst" to rawEstTokens,
                "drop" to plan.droppedForSummary.size,
                "trunc" to built.recentTruncated,
                "fold" to (plan.newSummaryUpToMessageId != null),
                "mode" to mode,
                "avoid" to avoidTexts.size,
                "ctx" to budgetedContext,
                "ctxRaw" to settings.effectiveContextSize(),
                "margin" to settings.contextSafetyMargin,
                "maxTokens" to settings.maxTokens,
                "overlap" to inferenceLane.isChatActive,
                "preset" to if (useDarkPreset) "intense" else "standard",
                "firstKeptId" to firstKept?.take(8),
                "prefixStable" to prefixStable,
            ),
        )
        StreamReplyPlan(
            events = events,
            newSummaryUpToMessageId = plan.newSummaryUpToMessageId,
            droppedForSummary = plan.droppedForSummary,
            estTokens = estTokens,
            reqId = reqId,
            modelId = modelId,
        )
    }

    suspend fun saveAssistantMessage(conversationId: String, content: String): MessageEntity {
        val message = MessageEntity(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            role = MessageRole.ASSISTANT,
            content = sanitizeAssistantOutput(conversationId, content),
            createdAt = System.currentTimeMillis(),
        )
        messageDao.upsert(message)
        touchConversation(conversationId)
        return message
    }

    /**
     * Saves a "skip my turn" reply as a new assistant message, stripping any
     * echoed overlap with the previous assistant text.
     */
    suspend fun saveContinuationMessage(
        conversationId: String,
        previousContent: String,
        content: String,
    ): MessageEntity? {
        val cleaned = sanitizeAssistantOutput(conversationId, content)
        val deduped = promptBuilder.trimContinuationOverlap(previousContent, cleaned)
        if (deduped.isBlank()) return null
        return saveAssistantMessage(conversationId, deduped)
    }

    suspend fun updatePinnedMemory(conversationId: String, pinnedMemory: String) {
        conversationDao.updatePinned(
            id = conversationId,
            pinned = pinnedMemory.trim(),
            updatedAt = System.currentTimeMillis(),
        )
    }

    /**
     * Folds [dropped] into the conversation summary after a block trim.
     * Safe to call after the user-facing reply is already saved.
     * Does not write on failure/preemption so the previous summary stays valid.
     */
    suspend fun applySummaryUpdate(
        conversationId: String,
        settings: AppSettings,
        characterId: String,
        newCutId: String?,
        dropped: List<MessageEntity>,
        foldId: String = LlmRequestIds.next("f"),
        chunkCache: Map<Int, String> = emptyMap(),
        chunkMaxChars: Int = SummaryChunker.DEFAULT_MAX_CHARS,
        inferenceLane: InferenceLane = this.inferenceLane,
    ): SummaryOutcome {
        if (dropped.isEmpty() && newCutId == null) {
            return SummaryOutcome(SummaryStatus.OK)
        }
        val conversation = conversationDao.getById(conversationId)
            ?: return abortSummary("noConversation", dropped, foldId)
        val expectedCut = conversation.summaryUpToMessageId
        val history = messageDao.getByConversation(conversationId)
        if (newCutId != null && !promptBuilder.isCutAhead(history, expectedCut, newCutId)) {
            return abortSummary("cutNotAhead", dropped, foldId)
        }
        val character = characterRepository.getById(characterId)
        val persona = resolvePersona(conversation.personaId, settings)
        val userName = persona?.name?.takeIf { it.isNotBlank() } ?: settings.userName
        val charName = character?.name ?: "Character"

        val foldState = FoldState(chunkCache.toMutableMap())
        val mergedSummary = if (dropped.isEmpty()) {
            SummaryText.sanitize(conversation.summary)
        } else {
            val closingBeat = SummaryText.closingBeatFromDropped(
                dropped = dropped,
                userName = userName,
                characterName = charName,
            )
            val foldResult = summarizeDropped(
                settings = settings,
                characterName = charName,
                userName = userName,
                previousSummary = SummaryText.stripPresentClosing(
                    SummaryText.stripForPersistence(conversation.summary),
                ),
                dropped = dropped,
                closingBeat = closingBeat,
                foldId = foldId,
                foldState = foldState,
                chunkMaxChars = chunkMaxChars,
                inferenceLane = inferenceLane,
            )
            when (foldResult.status) {
                SummaryStatus.OK -> Unit
                SummaryStatus.PREEMPTED ->
                    return SummaryOutcome(
                        SummaryStatus.PREEMPTED,
                        chunkCache = foldState.chunkCache.toMap(),
                    )
                SummaryStatus.FAILED ->
                    return SummaryOutcome(
                        SummaryStatus.FAILED,
                        errorClass = foldResult.errorClass,
                        chunkCache = foldState.chunkCache.toMap(),
                    )
            }
            val folded = foldResult.text
                ?: return abortSummary("foldFailed", dropped, foldId, foldResult.errorClass)
            val present = summarizePresentBeat(
                settings = settings,
                closingBeat = closingBeat,
                foldId = foldId,
                inferenceLane = inferenceLane,
            )
            if (present.status == SummaryStatus.PREEMPTED) {
                return SummaryOutcome(
                    SummaryStatus.PREEMPTED,
                    chunkCache = foldState.chunkCache.toMap(),
                )
            }
            val withPresent = if (present.text.isNullOrBlank()) {
                SummaryText.sanitize(folded)
            } else {
                SummaryText.ensurePresentClosing(folded, present.text)
            }
            finalizeSummaryText(settings, withPresent, foldId, inferenceLane)
        }

        logger.d(
            LogCategory.SUMMARY,
            "apply.start",
            fields = linkedMapOf(
                "foldId" to foldId,
                "dropped" to dropped.size,
                "cut" to (newCutId != null),
                "prevChars" to conversation.summary.length,
                "newChars" to mergedSummary.length,
                "overlap" to inferenceLane.isChatActive,
            ),
        )

        val fresh = conversationDao.getById(conversationId)
            ?: return abortSummary("noConversationAfter", dropped, foldId)
        if (fresh.summaryUpToMessageId != expectedCut) {
            return abortSummary("cutMoved", dropped, foldId)
        }
        if (fresh.summary != conversation.summary) {
            return abortSummary("summaryChanged", dropped, foldId)
        }
        if (newCutId != null) {
            val stillExists = messageDao.getById(newCutId) != null
            if (!stillExists) return abortSummary("cutMessageMissing", dropped, foldId)
            val freshHistory = messageDao.getByConversation(conversationId)
            if (!promptBuilder.isCutAhead(freshHistory, fresh.summaryUpToMessageId, newCutId)) {
                return abortSummary("cutNotAheadAfter", dropped, foldId)
            }
        }

        conversationDao.updateSummary(
            id = conversationId,
            summary = mergedSummary,
            cutId = newCutId ?: fresh.summaryUpToMessageId,
            updatedAt = System.currentTimeMillis(),
        )
        logger.d(
            LogCategory.SUMMARY,
            "apply.ok",
            fields = linkedMapOf(
                "foldId" to foldId,
                "chars" to mergedSummary.length,
                "cut" to (newCutId != null),
            ),
        )
        return SummaryOutcome(SummaryStatus.OK, chunkCache = foldState.chunkCache.toMap())
    }

    private fun abortSummary(
        reason: String,
        dropped: List<MessageEntity>,
        foldId: String? = null,
        errorClass: LlmErrorClass? = null,
    ): SummaryOutcome {
        logger.w(
            LogCategory.SUMMARY,
            "apply.abort",
            fields = linkedMapOf(
                "foldId" to foldId,
                "reason" to reason,
                "dropped" to dropped.size,
                "errClass" to errorClass?.name,
            ),
        )
        return SummaryOutcome(SummaryStatus.FAILED, errorClass = errorClass)
    }

    private data class FoldState(
        val chunkCache: MutableMap<Int, String> = mutableMapOf(),
    )

    private data class TextFoldResult(
        val status: SummaryStatus,
        val text: String? = null,
        val errorClass: LlmErrorClass? = null,
    )

    private suspend fun finalizeSummaryText(
        settings: AppSettings,
        text: String,
        foldId: String,
        inferenceLane: InferenceLane,
    ): String {
        val parsed = MemoryFormat.parse(text)
        var structured = MemoryFormat.capByPriority(parsed, SummaryText.MAX_SUMMARY_CHARS)
        var result = MemoryFormat.render(structured)
        if (result.length > (SummaryText.MAX_SUMMARY_CHARS * 6) / 5) {
            val condensed = condenseSummary(settings, result, foldId, inferenceLane)
            if (condensed != null) {
                val before = result.length
                structured = MemoryFormat.capByPriority(
                    MemoryFormat.parse(condensed),
                    SummaryText.MAX_SUMMARY_CHARS,
                )
                result = MemoryFormat.render(structured)
                logger.d(
                    LogCategory.SUMMARY,
                    "condense",
                    fields = linkedMapOf(
                        "foldId" to foldId,
                        "before" to before,
                        "after" to result.length,
                    ),
                )
            }
        }
        return result
    }

    private suspend fun summarizePresentBeat(
        settings: AppSettings,
        closingBeat: String,
        foldId: String,
        inferenceLane: InferenceLane,
    ): TextFoldResult {
        if (closingBeat.isBlank()) return TextFoldResult(SummaryStatus.OK, text = null)
        val first = runPresentBeatCompletion(
            settings, closingBeat, strict = false, foldId, inferenceLane,
        )
        when (first.status) {
            SummaryStatus.PREEMPTED, SummaryStatus.FAILED -> return first
            SummaryStatus.OK -> Unit
        }
        val firstText = first.text ?: return TextFoldResult(SummaryStatus.OK, text = null)
        if (SummaryText.presentOverlapsBeat(firstText, closingBeat)) {
            return TextFoldResult(SummaryStatus.OK, text = firstText)
        }
        val retry = runPresentBeatCompletion(
            settings, closingBeat, strict = true, foldId, inferenceLane,
        )
        when (retry.status) {
            SummaryStatus.PREEMPTED, SummaryStatus.FAILED -> return retry
            SummaryStatus.OK -> Unit
        }
        val retryText = retry.text?.takeIf {
            SummaryText.presentOverlapsBeat(it, closingBeat)
        }
        return TextFoldResult(SummaryStatus.OK, text = retryText)
    }

    private suspend fun runPresentBeatCompletion(
        settings: AppSettings,
        closingBeat: String,
        strict: Boolean,
        foldId: String,
        inferenceLane: InferenceLane,
    ): TextFoldResult {
        val prompt = buildString {
            appendLine("Write ONLY 2–4 sentences of third-person past-tense story memory.")
            appendLine("State concrete facts: who is where, what just happened, what is still open.")
            appendLine("Reuse key names, places, and objects from the beats below.")
            if (strict) {
                appendLine("STRICT: every sentence must reflect those beats — no generic filler.")
            }
            appendLine("No dialogue, no speaker labels, no quotes, no markdown.")
            appendLine("Finish every sentence.")
            appendLine()
            appendLine("Latest beats to paraphrase:")
            appendLine(closingBeat.trim())
            appendLine()
            appendLine(SummaryText.PRESENT_MARKER)
        }
        val result = runSummaryCompletion(
            settings, prompt, maxTokens = 200, foldId, inferenceLane,
        )
        when (result.status) {
            SummaryStatus.PREEMPTED ->
                return TextFoldResult(SummaryStatus.PREEMPTED, errorClass = result.errorClass)
            SummaryStatus.FAILED ->
                return TextFoldResult(SummaryStatus.FAILED, errorClass = result.errorClass)
            SummaryStatus.OK -> Unit
        }
        val completion = result.completion ?: return TextFoldResult(SummaryStatus.OK, text = null)
        if (completion.finishReason.equals("length", ignoreCase = true)) {
            return TextFoldResult(SummaryStatus.OK, text = null)
        }
        var text = completion.text.trim()
        text = text.removePrefix(SummaryText.PRESENT_MARKER).trim()
        text = text.removePrefix(SummaryText.LEGACY_PRESENT_MARKER).trim()
        if (text.isBlank() || SummaryText.looksLikeDialogue(text)) {
            return TextFoldResult(SummaryStatus.OK, text = null)
        }
        return TextFoldResult(SummaryStatus.OK, text = text)
    }

    private suspend fun summarizeDropped(
        settings: AppSettings,
        characterName: String,
        userName: String,
        previousSummary: String,
        dropped: List<MessageEntity>,
        closingBeat: String = "",
        foldId: String,
        foldState: FoldState,
        chunkMaxChars: Int,
        inferenceLane: InferenceLane,
    ): TextFoldResult {
        val chunks = SummaryChunker.chunk(
            dropped = dropped,
            userName = userName,
            characterName = characterName,
            maxChars = chunkMaxChars,
        )
        logger.d(
            LogCategory.SUMMARY,
            "chunks",
            fields = linkedMapOf(
                "foldId" to foldId,
                "n" to chunks.size,
                "dropped" to dropped.size,
                "chunkMax" to chunkMaxChars,
                "cached" to foldState.chunkCache.size,
            ),
        )
        if (chunks.isEmpty()) {
            return TextFoldResult(
                SummaryStatus.OK,
                text = previousSummary.trim().takeIf { it.isNotBlank() },
            )
        }
        var running = previousSummary
        val previousMemory = MemoryFormat.parse(previousSummary)
        for ((index, chunk) in chunks.withIndex()) {
            val cached = foldState.chunkCache[index]
            if (cached != null) {
                running = cached
                continue
            }
            val transcript = SummaryText.compactPendingTranscript(
                dropped = chunk,
                userName = userName,
                characterName = characterName,
                maxChars = chunkMaxChars,
            )
            if (transcript.isBlank()) continue
            val isLast = index == chunks.lastIndex
            val step = summarizeTranscript(
                settings = settings,
                previousSummary = running,
                previousMemory = previousMemory,
                transcript = transcript,
                closingBeat = if (isLast) closingBeat else "",
                wordLimit = 220,
                foldId = foldId,
                inferenceLane = inferenceLane,
            )
            when (step.status) {
                SummaryStatus.OK -> {
                    val text = step.text ?: return TextFoldResult(
                        SummaryStatus.FAILED,
                        errorClass = step.errorClass,
                    )
                    running = text
                    foldState.chunkCache[index] = text
                }
                SummaryStatus.PREEMPTED ->
                    return TextFoldResult(SummaryStatus.PREEMPTED, errorClass = step.errorClass)
                SummaryStatus.FAILED ->
                    return TextFoldResult(SummaryStatus.FAILED, errorClass = step.errorClass)
            }
        }
        return TextFoldResult(SummaryStatus.OK, text = running)
    }

    private suspend fun summarizeTranscript(
        settings: AppSettings,
        previousSummary: String,
        previousMemory: MemoryFormat.StructuredMemory,
        transcript: String,
        closingBeat: String = "",
        wordLimit: Int = 220,
        foldId: String,
        inferenceLane: InferenceLane,
    ): TextFoldResult {
        val prompt = buildSummaryPrompt(
            previousSummary, previousMemory, transcript, wordLimit, closingBeat,
        )
        val completion = runSummaryCompletion(
            settings, prompt, maxTokens = 450, foldId, inferenceLane,
        )
        when (completion.status) {
            SummaryStatus.PREEMPTED ->
                return TextFoldResult(SummaryStatus.PREEMPTED, errorClass = completion.errorClass)
            SummaryStatus.FAILED ->
                return TextFoldResult(SummaryStatus.FAILED, errorClass = completion.errorClass)
            SummaryStatus.OK -> Unit
        }
        val first = completion.completion
        if (first != null && !first.finishReason.equals("length", ignoreCase = true)) {
            return TextFoldResult(
                SummaryStatus.OK,
                text = mergeStructuredSummary(previousMemory, first.text),
            )
        }
        val condensedPrompt = buildSummaryPrompt(
            previousSummary,
            previousMemory,
            transcript,
            wordLimit = 140,
            closingBeat = closingBeat,
        )
        val retry = runSummaryCompletion(
            settings, condensedPrompt, maxTokens = 350, foldId, inferenceLane,
        )
        when (retry.status) {
            SummaryStatus.PREEMPTED ->
                return TextFoldResult(SummaryStatus.PREEMPTED, errorClass = retry.errorClass)
            SummaryStatus.FAILED ->
                return TextFoldResult(SummaryStatus.FAILED, errorClass = retry.errorClass)
            SummaryStatus.OK -> Unit
        }
        val second = retry.completion
            ?: return TextFoldResult(SummaryStatus.FAILED, errorClass = retry.errorClass)
        if (second.finishReason.equals("length", ignoreCase = true)) {
            return TextFoldResult(SummaryStatus.FAILED, errorClass = LlmErrorClass.CONTEXT_EXCEEDED)
        }
        return TextFoldResult(
            SummaryStatus.OK,
            text = mergeStructuredSummary(previousMemory, second.text),
        )
    }

    private fun mergeStructuredSummary(
        previous: MemoryFormat.StructuredMemory,
        modelOutput: String,
    ): String {
        val updates = MemoryFormat.parseSectionUpdates(modelOutput)
        val present = SummaryText.extractPresentClosing(modelOutput)
        val merged = MemoryFormat.merge(previous, updates, presentClosing = present)
        return MemoryFormat.render(MemoryFormat.capByPriority(merged, SummaryText.MAX_SUMMARY_CHARS))
    }

    private fun buildSummaryPrompt(
        previousSummary: String,
        previousMemory: MemoryFormat.StructuredMemory,
        transcript: String,
        wordLimit: Int,
        closingBeat: String = "",
    ): String = buildString {
        appendLine("You are a concise story memory writer for a roleplay chat.")
        appendLine("Write BACKGROUND-ONLY memory in third person, past tense. No quoted dialogue.")
        appendLine(MemoryFormat.promptSectionInstructions())
        appendLine("Keep names, relationships, locations, promises, and facts still relevant.")
        appendLine("Update existing sections instead of appending a chronological dump.")
        appendLine("Do NOT write the live-scene cut beat; another step handles that.")
        appendLine("Aim for at most $wordLimit words total across sections. Finish every sentence.")
        appendLine()
        if (previousSummary.isNotBlank()) {
            appendLine("Previous memory (update in place; drop only truly stale facts):")
            appendLine(
                if (previousMemory.sections.isNotEmpty() || previousMemory.legacyBody.isNotBlank()) {
                    MemoryFormat.render(previousMemory.copy(presentClosing = null))
                } else {
                    previousSummary.trim()
                },
            )
            appendLine()
        }
        appendLine("NEW events to fold into background (newest last):")
        appendLine(transcript.trim())
        appendLine()
        if (closingBeat.isNotBlank()) {
            appendLine("Note (do not write the cut beat yourself — another step will):")
            appendLine(closingBeat.trim())
            appendLine()
        }
        appendLine("Updated background memory (use ## section headers):")
    }

    private suspend fun condenseSummary(
        settings: AppSettings,
        summary: String,
        foldId: String,
        inferenceLane: InferenceLane,
    ): String? {
        val prompt = buildString {
            appendLine("Condense this roleplay BACKGROUND memory.")
            appendLine(MemoryFormat.promptSectionInstructions())
            appendLine("Keep names, relationships, locations, promises, and plot facts.")
            appendLine("If you must shorten, drop the lowest-priority / oldest events first.")
            appendLine("Do not invent a new live-scene ending — background only.")
            appendLine("Write in third person, past tense. Finish every sentence. No dialogue.")
            appendLine("Aim for at most 150 words.")
            appendLine()
            appendLine(summary.trim())
            appendLine()
            appendLine("Condensed background:")
        }
        val result = runSummaryCompletion(
            settings, prompt, maxTokens = 400, foldId, inferenceLane,
        )
        if (result.status != SummaryStatus.OK) return null
        val completion = result.completion ?: return null
        if (completion.finishReason.equals("length", ignoreCase = true)) return null
        return completion.text
    }

    private data class CompletionFoldResult(
        val status: SummaryStatus,
        val completion: com.example.caramelai.data.remote.CompletionResult? = null,
        val errorClass: LlmErrorClass? = null,
        val text: String? = null,
    )

    private suspend fun runSummaryCompletion(
        settings: AppSettings,
        prompt: String,
        maxTokens: Int,
        foldId: String,
        inferenceLane: InferenceLane,
    ): CompletionFoldResult {
        val messages = listOf(
            ChatMessageDto(role = MessageRole.USER, content = prompt),
        )
        val params = summaryGenerationParams(maxTokens)
        val reqId = LlmRequestIds.next("c")
        val startedAt = System.nanoTime()
        return try {
            inferenceLane.runSummaryWhenIdle(foldId) { preempted, registerHttpCancel ->
                if (preempted.get() || inferenceLane.isChatActive) {
                    error(InferenceLane.PREEMPTED_MESSAGE)
                }
                coroutineScope {
                    val job = async {
                        completeWithRetry(
                            settings,
                            messages,
                            params,
                            reqId,
                            foldId,
                            maxTokens,
                            prompt,
                            startedAt,
                            preempted,
                        )
                    }
                    registerHttpCancel { job.cancel(CancellationException(InferenceLane.PREEMPTED_MESSAGE)) }
                    if (preempted.get() || inferenceLane.isChatActive) {
                        job.cancel(CancellationException(InferenceLane.PREEMPTED_MESSAGE))
                    }
                    try {
                        job.await()
                    } catch (cancelled: CancellationException) {
                        if (preempted.get()) {
                            error(InferenceLane.PREEMPTED_MESSAGE)
                        }
                        throw cancelled
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            if (t.message == InferenceLane.PREEMPTED_MESSAGE) {
                logger.i(
                    LogCategory.SUMMARY,
                    "fold.preempted",
                    fields = linkedMapOf("foldId" to foldId, "reqId" to reqId),
                )
                CompletionFoldResult(SummaryStatus.PREEMPTED)
            } else {
                val errClass = (t as? LlmException)?.errorClass
                    ?: LlmErrorClass.from(null, null, t)
                logger.e(
                    LogCategory.SUMMARY,
                    "fold.fail",
                    t,
                    fields = linkedMapOf(
                        "foldId" to foldId,
                        "reqId" to reqId,
                        "maxTokens" to maxTokens,
                        "promptChars" to prompt.length,
                        "errClass" to errClass.name,
                        "overlap" to inferenceLane.isChatActive,
                        "ms" to LogFormat.elapsedMs(startedAt),
                    ),
                )
                CompletionFoldResult(SummaryStatus.FAILED, errorClass = errClass)
            }
        }
    }

    private suspend fun completeWithRetry(
        settings: AppSettings,
        messages: List<ChatMessageDto>,
        params: GenerationParams,
        reqId: String,
        foldId: String,
        maxTokens: Int,
        prompt: String,
        startedAt: Long,
        preempted: AtomicBoolean? = null,
    ): CompletionFoldResult {
        var attempt = 0
        while (true) {
            if (preempted?.get() == true) {
                error(InferenceLane.PREEMPTED_MESSAGE)
            }
            val result = llmClient.completeDetailed(
                baseUrl = settings.baseUrl,
                apiKey = settings.apiKey,
                model = com.example.caramelai.data.remote.LlmModels.normalizeId(settings.modelId),
                messages = messages,
                params = params,
                reqId = if (attempt == 0) reqId else LlmRequestIds.next("c"),
            )
            result.fold(
                onSuccess = { completion ->
                    if (completion.text.isBlank()) {
                        logger.w(
                            LogCategory.SUMMARY,
                            "fold.empty",
                            fields = linkedMapOf(
                                "foldId" to foldId,
                                "reqId" to completion.reqId,
                                "maxTokens" to maxTokens,
                                "ms" to LogFormat.elapsedMs(startedAt),
                            ),
                        )
                        return CompletionFoldResult(
                            SummaryStatus.FAILED,
                            errorClass = LlmErrorClass.EMPTY,
                        )
                    }
                    logger.d(
                        LogCategory.SUMMARY,
                        "fold.ok",
                        fields = linkedMapOf(
                            "foldId" to foldId,
                            "reqId" to completion.reqId,
                            "chars" to completion.text.length,
                            "finish" to completion.finishReason,
                            "ms" to LogFormat.elapsedMs(startedAt),
                        ) + (completion.usage?.toLogFields() ?: emptyMap()),
                    )
                    return CompletionFoldResult(SummaryStatus.OK, completion = completion)
                },
                onFailure = { failure ->
                    if (preempted?.get() == true) {
                        error(InferenceLane.PREEMPTED_MESSAGE)
                    }
                    val errClass = (failure as? LlmException)?.errorClass
                        ?: LlmErrorClass.from(null, failure.message, failure)
                    if (errClass == LlmErrorClass.HTTP_503 && attempt < 1) {
                        attempt++
                        logger.w(
                            LogCategory.SUMMARY,
                            "fold.retry503",
                            fields = linkedMapOf("foldId" to foldId, "attempt" to attempt),
                        )
                        delay(2_000L * attempt)
                        return@fold
                    }
                    logger.e(
                        LogCategory.SUMMARY,
                        "fold.fail",
                        failure,
                        fields = linkedMapOf(
                            "foldId" to foldId,
                            "reqId" to reqId,
                            "maxTokens" to maxTokens,
                            "promptChars" to prompt.length,
                            "errClass" to errClass.name,
                            "ms" to LogFormat.elapsedMs(startedAt),
                        ),
                    )
                    return CompletionFoldResult(SummaryStatus.FAILED, errorClass = errClass)
                },
            )
        }
    }

    /** Observe real prompt tokens from a finished chat stream for calibration. */
    fun observePromptUsage(modelId: String, estTokens: Int, actualPromptTokens: Int?) {
        if (actualPromptTokens == null) return
        contextBudget.observeActual(modelId, estTokens, actualPromptTokens)
    }

    fun inferenceLane(): InferenceLane = inferenceLane

    fun contextBudget(): ContextBudgetManager = contextBudget

    private suspend fun invalidateSummaryIfNeeded(
        conversationId: String,
        messages: List<MessageEntity>,
        affectedIndex: Int,
    ) {
        val conversation = conversationDao.getById(conversationId) ?: return
        val cutId = conversation.summaryUpToMessageId ?: return
        val cutIndex = messages.indexOfFirst { it.id == cutId }
        if (cutIndex < 0 || affectedIndex <= cutIndex) {
            conversationDao.clearSummarySavingPrevious(
                id = conversationId,
                previousSummary = conversation.summary,
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    private suspend fun sanitizeAssistantOutput(conversationId: String, content: String): String {
        val conversation = conversationDao.getById(conversationId) ?: return content
        val character = characterRepository.getById(conversation.characterId) ?: return content
        val withoutSpeaker = promptBuilder.stripSpeakerPrefix(character.name, content)
        return promptBuilder.stripLeakedOoc(withoutSpeaker)
    }

    private suspend fun deleteMessagesFrom(messages: List<MessageEntity>, fromIndex: Int) {
        if (fromIndex >= messages.size) return
        val fromCreatedAt = messages[fromIndex].createdAt
        val conversationId = messages[fromIndex].conversationId
        messageDao.deleteFrom(conversationId, fromCreatedAt)
    }

    private suspend fun resolvePersona(
        conversationPersonaId: String?,
        settings: AppSettings,
    ): PersonaEntity? {
        val id = conversationPersonaId ?: settings.defaultPersonaId ?: return null
        return personaRepository.getById(id)
    }

    private suspend fun touchConversation(conversationId: String) {
        conversationDao.touch(conversationId, System.currentTimeMillis())
    }

    companion object {
        const val MAX_SUMMARY_CHARS = SummaryText.MAX_SUMMARY_CHARS
        const val PENDING_TRANSCRIPT_CHARS = SummaryText.PENDING_TRANSCRIPT_CHARS
        /** Fixed low temperature for factual memory folds; never uses the chat preset. */
        const val SUMMARY_TEMPERATURE = 0.25f

        /** Neutral sampler for background summary folds (slot 1). */
        fun summaryGenerationParams(maxTokens: Int): GenerationParams = GenerationParams(
            temperature = SUMMARY_TEMPERATURE,
            topP = 1.0f,
            topK = 0,
            minP = 0.05f,
            repeatPenalty = 1.0f,
            maxTokens = maxTokens,
            dryMultiplier = 0f,
            xtcProbability = 0f,
            idSlot = LlmClient.SUMMARY_SLOT,
        )
    }
}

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
import com.example.caramelai.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.util.UUID

class ChatRepository(
    private val characterRepository: CharacterRepository,
    private val personaRepository: PersonaRepository,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val llmClient: LlmClient,
    private val promptBuilder: PromptBuilder,
    private val database: AppDatabase,
    private val logger: AppLogger = AppLogger.noop(),
) {
    fun observeConversations(characterId: String): Flow<List<ConversationEntity>> =
        conversationDao.observeByCharacter(characterId)

    fun observeConversation(id: String): Flow<ConversationEntity?> =
        conversationDao.observeById(id)

    fun observeMessages(conversationId: String): Flow<List<MessageEntity>> =
        messageDao.observeByConversation(conversationId)

    suspend fun createConversation(
        characterId: String,
        personaId: String? = null,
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
        )
        conversationDao.upsert(conversation)
        if (character.greeting.isNotBlank()) {
            messageDao.upsert(
                MessageEntity(
                    id = UUID.randomUUID().toString(),
                    conversationId = conversation.id,
                    role = MessageRole.ASSISTANT,
                    content = character.greeting,
                    createdAt = now,
                ),
            )
        }
        return conversation
    }

    suspend fun findOrCreateLatestConversation(
        characterId: String,
        defaultPersonaId: String? = null,
    ): ConversationEntity {
        return conversationDao.getLatestForCharacter(characterId)
            ?: createConversation(characterId, defaultPersonaId)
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
        val messages = messageDao.getByConversation(conversationId)
        val last = messages.lastOrNull() ?: return false
        if (last.role != MessageRole.ASSISTANT) return false
        messageDao.deleteById(last.id)
        touchConversation(conversationId)
        return true
    }

    suspend fun getLastMessage(conversationId: String): MessageEntity? =
        messageDao.getByConversation(conversationId).lastOrNull()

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

        val built = promptBuilder.buildDetailed(
            character = character,
            history = history,
            persona = persona,
            fallbackUserName = settings.userName,
            contextSize = settings.effectiveContextSize(),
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
        val params = GenerationParams(
            temperature = when {
                // Instruction-following needs lower entropy than free regen.
                revising -> (settings.temperature * 0.7f).coerceIn(0.45f, 0.85f)
                regenerating -> (settings.temperature + 0.15f).coerceAtMost(1.5f)
                else -> settings.temperature
            },
            topP = settings.topP,
            topK = settings.topK,
            minP = settings.minP,
            repeatPenalty = settings.repeatPenalty,
            maxTokens = settings.maxTokens,
            repeatLastN = settings.repeatLastN,
            dryMultiplier = when {
                revising -> (settings.dryMultiplier * 0.5f).coerceAtLeast(0f)
                regenerating -> (settings.dryMultiplier + 0.2f).coerceAtMost(2.0f)
                else -> settings.dryMultiplier
            },
            dryBase = settings.dryBase,
            dryAllowedLength = settings.dryAllowedLength,
            dryPenaltyLastN = settings.dryPenaltyLastN,
            xtcProbability = if (revising) {
                (settings.xtcProbability * 0.5f).coerceAtLeast(0f)
            } else {
                settings.xtcProbability
            },
            xtcThreshold = settings.xtcThreshold,
            idSlot = LlmClient.CHAT_SLOT,
        )
        val events = llmClient.streamChat(
            baseUrl = settings.baseUrl,
            apiKey = settings.apiKey,
            model = com.example.caramelai.data.remote.LlmModels.normalizeId(settings.modelId),
            messages = plan.messages,
            params = params,
        )
        val mode = when {
            revising -> "revise"
            regenerating -> "regen"
            continueMode -> "continue"
            else -> "new"
        }
        logger.d(
            LogCategory.PROMPT,
            "prompt.build",
            fields = linkedMapOf(
                "hist" to history.size,
                "out" to plan.messages.size,
                "chars" to plan.messages.sumOf { it.content.length },
                "drop" to plan.droppedForSummary.size,
                "trunc" to built.recentTruncated,
                "fold" to (plan.newSummaryUpToMessageId != null),
                "mode" to mode,
                "avoid" to avoidTexts.size,
                "ctx" to settings.effectiveContextSize(),
                "maxTokens" to settings.maxTokens,
            ),
        )
        plan.messages.lastOrNull()?.let { tail ->
            logger.d(
                LogCategory.PROMPT,
                "prompt.tail",
                fields = linkedMapOf("role" to tail.role, "text" to logger.preview(tail.content)),
            )
        }
        StreamReplyPlan(
            events = events,
            newSummaryUpToMessageId = plan.newSummaryUpToMessageId,
            droppedForSummary = plan.droppedForSummary,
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
     * Returns false if summarization failed or the cut was invalidated mid-flight
     * (so the cut point is left untouched for a later retry).
     */
    suspend fun applySummaryUpdate(
        conversationId: String,
        settings: AppSettings,
        characterId: String,
        newCutId: String?,
        dropped: List<MessageEntity>,
    ): Boolean {
        if (dropped.isEmpty() && newCutId == null) return true
        val conversation = conversationDao.getById(conversationId)
            ?: return abortSummary("noConversation", dropped)
        val expectedCut = conversation.summaryUpToMessageId
        val history = messageDao.getByConversation(conversationId)
        if (newCutId != null && !promptBuilder.isCutAhead(history, expectedCut, newCutId)) {
            return abortSummary("cutNotAhead", dropped)
        }
        val character = characterRepository.getById(characterId)
        val persona = resolvePersona(conversation.personaId, settings)
        val userName = persona?.name?.takeIf { it.isNotBlank() } ?: settings.userName
        val charName = character?.name ?: "Character"

        val mergedSummary = if (dropped.isEmpty()) {
            SummaryText.sanitize(conversation.summary)
        } else {
            // Closing beat feeds a dedicated present micro-pass — never persist raw dialogue.
            val closingBeat = SummaryText.closingBeatFromDropped(
                dropped = dropped,
                userName = userName,
                characterName = charName,
            )
            val folded = summarizeDropped(
                settings = settings,
                characterName = charName,
                userName = userName,
                previousSummary = SummaryText.stripPresentClosing(
                    SummaryText.stripForPersistence(conversation.summary),
                ),
                dropped = dropped,
                closingBeat = closingBeat,
            ) ?: return abortSummary("foldFailed", dropped)
            // A failed present micro-pass must not discard the background fold: that
            // left the cut frozen and re-summarized the same range on every message.
            // Do NOT fall back to the previous present beat — it describes the old cut
            // and would misreport the current situation. The live turns carry the now.
            val present = summarizePresentBeat(settings, closingBeat)
            val withPresent = if (present.isNullOrBlank()) {
                SummaryText.sanitize(folded)
            } else {
                SummaryText.ensurePresentClosing(folded, present)
            }
            finalizeSummaryText(settings, withPresent)
        }

        logger.d(
            LogCategory.SUMMARY,
            "apply.start",
            fields = linkedMapOf(
                "dropped" to dropped.size,
                "cut" to (newCutId != null),
                "prevChars" to conversation.summary.length,
                "newChars" to mergedSummary.length,
            ),
        )

        // Re-read: discard if edit/delete or a manual memory edit raced us.
        val fresh = conversationDao.getById(conversationId)
            ?: return abortSummary("noConversationAfter", dropped)
        if (fresh.summaryUpToMessageId != expectedCut) return abortSummary("cutMoved", dropped)
        if (fresh.summary != conversation.summary) return abortSummary("summaryChanged", dropped)
        if (newCutId != null) {
            val stillExists = messageDao.getById(newCutId) != null
            if (!stillExists) return abortSummary("cutMessageMissing", dropped)
            val freshHistory = messageDao.getByConversation(conversationId)
            if (!promptBuilder.isCutAhead(freshHistory, fresh.summaryUpToMessageId, newCutId)) {
                return abortSummary("cutNotAheadAfter", dropped)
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
            fields = linkedMapOf("chars" to mergedSummary.length, "cut" to (newCutId != null)),
        )
        return true
    }

    private fun abortSummary(reason: String, dropped: List<MessageEntity>): Boolean {
        logger.w(
            LogCategory.SUMMARY,
            "apply.abort",
            fields = linkedMapOf("reason" to reason, "dropped" to dropped.size),
        )
        return false
    }

    private suspend fun finalizeSummaryText(settings: AppSettings, text: String): String {
        val present = SummaryText.extractPresentClosing(text)
        val body = SummaryText.stripPresentClosing(text)
        var result = SummaryText.sanitize(body)
        // Deterministic capping handles the normal case; only pay for an extra LLM
        // pass when the summary is far over budget. Previously this fired on every
        // fold once the summary saturated, so fold cost grew with conversation age.
        if (result.length > (SummaryText.MAX_SUMMARY_CHARS * 6) / 5) {
            val condensed = condenseSummary(settings, result)
            if (condensed != null) {
                val before = result.length
                result = SummaryText.sanitize(condensed)
                logger.d(
                    LogCategory.SUMMARY,
                    "condense",
                    fields = linkedMapOf("before" to before, "after" to result.length),
                )
            }
        }
        return if (present.isNullOrBlank()) {
            result
        } else {
            SummaryText.ensurePresentClosing(result, present)
        }
    }

    /**
     * Tiny third-person beat for the fold cut. Returns null if the model fails,
     * truncates, emits labeled dialogue, or does not overlap the source beat.
     */
    private suspend fun summarizePresentBeat(
        settings: AppSettings,
        closingBeat: String,
    ): String? {
        if (closingBeat.isBlank()) return null
        val first = runPresentBeatCompletion(settings, closingBeat, strict = false) ?: return null
        if (SummaryText.presentOverlapsBeat(first, closingBeat)) return first
        val retry = runPresentBeatCompletion(settings, closingBeat, strict = true) ?: return null
        return retry.takeIf { SummaryText.presentOverlapsBeat(it, closingBeat) }
    }

    private suspend fun runPresentBeatCompletion(
        settings: AppSettings,
        closingBeat: String,
        strict: Boolean,
    ): String? {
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
            appendLine("${SummaryText.PRESENT_MARKER}")
        }
        val result = runSummaryCompletion(settings, prompt, maxTokens = 200) ?: return null
        if (result.finishReason.equals("length", ignoreCase = true)) return null
        var text = result.text.trim()
        text = text.removePrefix(SummaryText.PRESENT_MARKER).trim()
        text = text.removePrefix(SummaryText.LEGACY_PRESENT_MARKER).trim()
        if (text.isBlank() || SummaryText.looksLikeDialogue(text)) return null
        return text
    }

    private suspend fun summarizeDropped(
        settings: AppSettings,
        characterName: String,
        userName: String,
        previousSummary: String,
        dropped: List<MessageEntity>,
        closingBeat: String = "",
    ): String? {
        // Split the dropped range so every message is actually seen by the model.
        // A single tail-only transcript silently lost the start of long folds while
        // still advancing the cut past it — the "bot forgot the current situation" bug.
        val chunks = SummaryChunker.chunk(
            dropped = dropped,
            userName = userName,
            characterName = characterName,
        )
        logger.d(
            LogCategory.SUMMARY,
            "chunks",
            fields = linkedMapOf("n" to chunks.size, "dropped" to dropped.size),
        )
        if (chunks.isEmpty()) {
            return previousSummary.trim().takeIf { it.isNotBlank() }
        }
        var running = previousSummary
        for ((index, chunk) in chunks.withIndex()) {
            val transcript = SummaryText.compactPendingTranscript(
                dropped = chunk,
                userName = userName,
                characterName = characterName,
                maxChars = SummaryChunker.DEFAULT_MAX_CHARS,
            )
            if (transcript.isBlank()) continue
            val isLast = index == chunks.lastIndex
            running = summarizeTranscript(
                settings = settings,
                previousSummary = running,
                transcript = transcript,
                // The beat only closes the newest chunk (closest to the live thread).
                closingBeat = if (isLast) closingBeat else "",
                wordLimit = 220,
            ) ?: return null
        }
        return running
    }

    private suspend fun summarizeTranscript(
        settings: AppSettings,
        previousSummary: String,
        transcript: String,
        closingBeat: String = "",
        wordLimit: Int = 220,
    ): String? {
        val prompt = buildSummaryPrompt(previousSummary, transcript, wordLimit, closingBeat)
        val completion = runSummaryCompletion(settings, prompt, maxTokens = 700) ?: return null
        if (!completion.finishReason.equals("length", ignoreCase = true)) {
            return completion.text
        }
        val condensedPrompt = buildSummaryPrompt(
            previousSummary,
            transcript,
            wordLimit = 140,
            closingBeat = closingBeat,
        )
        val retry = runSummaryCompletion(settings, condensedPrompt, maxTokens = 450) ?: return null
        if (retry.finishReason.equals("length", ignoreCase = true)) return null
        return retry.text
    }

    private fun buildSummaryPrompt(
        previousSummary: String,
        transcript: String,
        wordLimit: Int,
        closingBeat: String = "",
    ): String = buildString {
        appendLine("You are a concise story memory writer for a roleplay chat.")
        appendLine("Write ONE BACKGROUND-ONLY summary in third person, past tense. No quoted dialogue.")
        appendLine("Keep names, relationships, locations, promises, and facts still relevant.")
        appendLine("Fold NEW events into the background timeline — do NOT close on the live scene.")
        appendLine("A separate step writes the beat at the memory cut; leave that out here.")
        appendLine("Aim for at most $wordLimit words. Finish every sentence.")
        appendLine()
        if (previousSummary.isNotBlank()) {
            appendLine("Previous summary (background only — shorten or drop stale parts):")
            appendLine(previousSummary.trim())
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
        appendLine("Updated background summary:")
    }

    private suspend fun condenseSummary(settings: AppSettings, summary: String): String? {
        val prompt = buildString {
            appendLine("Condense this roleplay BACKGROUND summary.")
            appendLine("Keep names, relationships, locations, promises, and plot facts.")
            appendLine("If you must shorten, drop the OLDEST background first.")
            appendLine("Do not invent a new live-scene ending — background only.")
            appendLine("Write in third person, past tense. Finish every sentence. No dialogue.")
            appendLine("Aim for at most 150 words.")
            appendLine()
            appendLine(summary.trim())
            appendLine()
            appendLine("Condensed background:")
        }
        val result = runSummaryCompletion(settings, prompt, maxTokens = 500) ?: return null
        if (result.finishReason.equals("length", ignoreCase = true)) return null
        return result.text
    }

    private suspend fun runSummaryCompletion(
        settings: AppSettings,
        prompt: String,
        maxTokens: Int,
    ): com.example.caramelai.data.remote.CompletionResult? {
        val messages = listOf(
            ChatMessageDto(role = MessageRole.USER, content = prompt),
        )
        val params = GenerationParams(
            temperature = 0.3f,
            topP = 1.0f,
            topK = 0,
            minP = 0.05f,
            repeatPenalty = 1.0f,
            maxTokens = maxTokens,
            dryMultiplier = 0f,
            xtcProbability = 0f,
            // Dedicated slot: measured that requesting the chat slot here serialized
            // the next chat request behind the fold (42s → 83s). Slot 1 can run in
            // parallel, so a fold never delays the user's next message.
            idSlot = LlmClient.SUMMARY_SLOT,
        )
        val startedAt = System.nanoTime()
        return llmClient.completeDetailed(
            baseUrl = settings.baseUrl,
            apiKey = settings.apiKey,
            model = com.example.caramelai.data.remote.LlmModels.normalizeId(settings.modelId),
            messages = messages,
            params = params,
        ).fold(
            onSuccess = { completion ->
                if (completion.text.isBlank()) {
                    logger.w(
                        LogCategory.SUMMARY,
                        "fold.empty",
                        fields = linkedMapOf(
                            "maxTokens" to maxTokens,
                            "ms" to LogFormat.elapsedMs(startedAt),
                        ),
                    )
                    null
                } else {
                    logger.d(
                        LogCategory.SUMMARY,
                        "fold.ok",
                        fields = linkedMapOf(
                            "chars" to completion.text.length,
                            "finish" to completion.finishReason,
                            "ms" to LogFormat.elapsedMs(startedAt),
                        ),
                    )
                    completion
                }
            },
            onFailure = { error ->
                logger.e(
                    LogCategory.SUMMARY,
                    "fold.fail",
                    error,
                    fields = linkedMapOf(
                        "maxTokens" to maxTokens,
                        "promptChars" to prompt.length,
                        "ms" to LogFormat.elapsedMs(startedAt),
                    ),
                )
                null
            },
        )
    }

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
    }
}

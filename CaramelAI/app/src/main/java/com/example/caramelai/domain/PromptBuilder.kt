package com.example.caramelai.domain

import com.example.caramelai.data.db.CharacterEntity
import com.example.caramelai.data.db.MessageEntity
import com.example.caramelai.data.db.MessageRole
import com.example.caramelai.data.db.PersonaEntity
import com.example.caramelai.data.remote.ChatMessageDto

data class PromptBuildResult(
    val messages: List<ChatMessageDto>,
    /** Message id that should become the new summary cut-point, if trimming occurred. */
    val newSummaryUpToMessageId: String? = null,
    /** Messages dropped from the prompt window that should be folded into the summary. */
    val droppedForSummary: List<MessageEntity> = emptyList(),
    /** True when the live recent window did not fit and was truncated for this prompt. */
    val recentTruncated: Boolean = false,
    /** Oldest kept history message id (null when history empty); used for KV prefix stability logs. */
    val firstKeptMessageId: String? = null,
)

class PromptBuilder {
    fun build(
        character: CharacterEntity,
        history: List<MessageEntity>,
        persona: PersonaEntity?,
        fallbackUserName: String,
        contextSize: Int,
        maxTokens: Int,
        continueMode: Boolean = false,
        globalBehavior: String = "",
        avoidTexts: List<String> = emptyList(),
        revisionInstruction: String? = null,
        summary: String = "",
        pinnedMemory: String = "",
        summaryUpToMessageId: String? = null,
        strengthenStyleNote: Boolean = false,
        systemPrefix: String = "",
        postHistoryNote: String = "",
        replyLength: ReplyLength = ReplyLength.Medium,
    ): List<ChatMessageDto> = buildDetailed(
        character = character,
        history = history,
        persona = persona,
        fallbackUserName = fallbackUserName,
        contextSize = contextSize,
        maxTokens = maxTokens,
        continueMode = continueMode,
        globalBehavior = globalBehavior,
        avoidTexts = avoidTexts,
        revisionInstruction = revisionInstruction,
        summary = summary,
        pinnedMemory = pinnedMemory,
        summaryUpToMessageId = summaryUpToMessageId,
        strengthenStyleNote = strengthenStyleNote,
        systemPrefix = systemPrefix,
        postHistoryNote = postHistoryNote,
        replyLength = replyLength,
    ).messages

    fun buildDetailed(
        character: CharacterEntity,
        history: List<MessageEntity>,
        persona: PersonaEntity?,
        fallbackUserName: String,
        contextSize: Int,
        maxTokens: Int,
        continueMode: Boolean = false,
        globalBehavior: String = "",
        avoidTexts: List<String> = emptyList(),
        revisionInstruction: String? = null,
        summary: String = "",
        pinnedMemory: String = "",
        summaryUpToMessageId: String? = null,
        strengthenStyleNote: Boolean = false,
        softTargetRatio: Float = HISTORY_SOFT_TARGET_RATIO,
        continueRejectedOpening: String? = null,
        systemPrefix: String = "",
        postHistoryNote: String = "",
        replyLength: ReplyLength = ReplyLength.Medium,
    ): PromptBuildResult {
        val userName = persona?.name?.takeIf { it.isNotBlank() } ?: fallbackUserName
        val includeExamples = history.size < EXAMPLE_DIALOGUE_MESSAGE_LIMIT
        val baseSystem = buildSystemPrompt(
            character = character,
            persona = persona,
            userName = userName,
            globalBehavior = globalBehavior,
            includeExampleDialogue = includeExamples,
            replyLength = replyLength,
        )
        val prefix = systemPrefix.trim()
        val system = if (prefix.isNotEmpty()) {
            applyPlaceholders(prefix, character.name, userName) + "\n\n" + baseSystem
        } else {
            baseSystem
        }
        val systemTokens = estimateTokens(system)
        val reservedForReply = maxTokens
        val remainingAfterSystem = contextSize - reservedForReply - systemTokens
        if (remainingAfterSystem < MIN_HISTORY_BUDGET) {
            error(
                "System prompt (~$systemTokens tokens) does not fit in context " +
                    "($contextSize) with maxTokens=$maxTokens. Shorten the character card or raise context.",
            )
        }

        val visibleHistory = historyAfterCut(history, summaryUpToMessageId)
        val recentAssistant = visibleHistory
            .asReversed()
            .filter { it.role == MessageRole.ASSISTANT }
            .take(3)
            .map { it.content }
            .reversed()

        val continuing = continueMode &&
            visibleHistory.lastOrNull()?.role == MessageRole.ASSISTANT

        // Standing notes sit before the latest user message so the real reply
        // stays closest to generation. Action cues (continue/regen/revise) stay last.
        val standingNotes = mutableListOf<String>()
        standingNotes += buildStyleNote(recentAssistant, strengthen = strengthenStyleNote)
        if (continuing) {
            standingNotes += buildContinueTurnNote(character.name, userName)
        } else {
            standingNotes += buildTurnNote(character.name, userName)
        }

        val actionNotes = mutableListOf<String>()
        val lastVisible = visibleHistory.lastOrNull()
        val lastAssistantContent = visibleHistory
            .asReversed()
            .firstOrNull { it.role == MessageRole.ASSISTANT }
            ?.content
            .orEmpty()
        if (!continuing &&
            lastVisible?.role == MessageRole.USER &&
            isShortOrAmbiguousReply(lastVisible.content) &&
            lastAssistantContent.isNotBlank()
        ) {
            actionNotes += buildShortReplyAnchorCue(
                characterName = character.name,
                userName = userName,
                lastAssistantReply = lastAssistantContent,
            )
        }
        if (continuing) {
            actionNotes += buildContinueCue(
                characterName = character.name,
                userName = userName,
                rejectedOpening = continueRejectedOpening,
            )
        }
        if (avoidTexts.isNotEmpty() && revisionInstruction.isNullOrBlank()) {
            actionNotes += buildRegenerateAvoidCue(character.name, userName, avoidTexts)
        }
        val revision = revisionInstruction?.trim().orEmpty()
        if (revision.isNotEmpty()) {
            // Absolute last: instruction-following beats style/turn notes.
            actionNotes += buildReviseCue(character.name, userName, revision, avoidTexts)
        }

        val standingBlock = joinStandingNotes(character.name, standingNotes)
        val memoryBlock = buildMemoryBlock(summary, pinnedMemory)
        val pacingAnchor = buildPacingAnchor(
            characterName = character.name,
            userName = userName,
            replyLength = replyLength,
            continuing = continuing,
        )
        val presetNoteRaw = postHistoryNote.trim()
        val presetNote = if (presetNoteRaw.isNotEmpty()) {
            applyPlaceholders(presetNoteRaw, character.name, userName)
        } else {
            ""
        }
        // Single depth-1 user block: always-on pacing + optional Intense note.
        val depth1Block = if (presetNote.isNotEmpty()) {
            "$pacingAnchor\n\n$presetNote"
        } else {
            pacingAnchor
        }
        val notesCost = estimateTokens(standingBlock) + 8 +
            actionNotes.sumOf { estimateTokens(it) + 8 } +
            (memoryBlock?.let { estimateTokens(it) + 8 } ?: 0) +
            estimateTokens(depth1Block) + 8
        val historyBudget = (remainingAfterSystem - notesCost)
            .coerceAtLeast(MIN_HISTORY_BUDGET)

        val selection = selectHistoryWithinBudget(
            history = visibleHistory,
            characterName = character.name,
            userName = userName,
            budget = historyBudget,
            softTargetRatio = softTargetRatio,
        )

        val chatMessages = selection.kept.map { message ->
            val speaker = if (message.role == MessageRole.USER) userName else character.name
            val role = if (message.role == MessageRole.USER) MessageRole.USER else MessageRole.ASSISTANT
            val body = applyPlaceholders(message.content, character.name, userName)
            ChatMessageDto(
                role = role,
                content = withSpeakerPrefix(speaker, body),
            )
        }.toMutableList()

        val standingDto = ChatMessageDto(role = MessageRole.USER, content = standingBlock)
        val depth1Dto = ChatMessageDto(role = MessageRole.USER, content = depth1Block)
        val lastUserIndex = chatMessages.indexOfLast { it.role == MessageRole.USER }
        // Only bury notes under the latest user turn when that turn is last in history.
        // If history ends on assistant, notes must trail so the prompt still ends on user.
        val insertBeforeUser = lastUserIndex >= 0 &&
            visibleHistory.lastOrNull()?.role == MessageRole.USER
        // Memory sits right after system (prepended below) so between folds the
        // system+memory prefix stays byte-stable and KV-cacheable. Only standing
        // notes / depth-1 / action cues stay in the live tail.
        val memoryDto = memoryBlock?.let {
            ChatMessageDto(
                role = MessageRole.USER,
                content = applyPlaceholders(it, character.name, userName),
            )
        }
        if (insertBeforeUser) {
            var insertAt = lastUserIndex
            chatMessages.add(insertAt, standingDto)
            insertAt++
            // Depth-1: immediately before the final user message.
            chatMessages.add(insertAt, depth1Dto)
        } else {
            chatMessages += standingDto
            // Continue / assistant-ended: after standing notes, before action cues.
            chatMessages += depth1Dto
        }
        for (note in actionNotes) {
            chatMessages += ChatMessageDto(role = MessageRole.USER, content = note)
        }
        if (selection.recentTruncated) {
            // The live window had to be shortened; tell the model so it does not
            // treat the clipped turn as complete context.
            chatMessages += ChatMessageDto(
                role = MessageRole.USER,
                content = "(OOC: ${SummaryText.lengthOmitNotice()})",
            )
        }

        val hasPriorContext = summary.isNotBlank() || !summaryUpToMessageId.isNullOrBlank()
        val systemMessage = ChatMessageDto(role = MessageRole.SYSTEM, content = system)
        val afterSystem = buildList {
            if (memoryDto != null) add(memoryDto)
            addAll(chatMessages)
        }
        return PromptBuildResult(
            messages = listOf(systemMessage) + normalizeAlternatingRoles(
                afterSystem,
                hasPriorContext = hasPriorContext,
            ),
            newSummaryUpToMessageId = selection.newCutMessageId,
            droppedForSummary = selection.dropped,
            recentTruncated = selection.recentTruncated,
            firstKeptMessageId = selection.kept.firstOrNull()?.id,
        )
    }

    /**
     * True when [newCut] is strictly after [currentCut] in [history] order.
     * Missing ids are treated as not ahead (reject the update).
     */
    fun isCutAhead(
        history: List<MessageEntity>,
        currentCut: String?,
        newCut: String?,
        positionById: Map<String, Int> = buildPositionIndex(history),
    ): Boolean {
        if (newCut.isNullOrBlank()) return false
        val newIndex = positionById[newCut] ?: return false
        if (currentCut.isNullOrBlank()) return true
        val currentIndex = positionById[currentCut] ?: return true
        return newIndex > currentIndex
    }

    data class PendingSummaryWork(
        val cutId: String?,
        val dropped: List<MessageEntity>,
    ) {
        val hasWork: Boolean get() = dropped.isNotEmpty() || !cutId.isNullOrBlank()
    }

    /**
     * Drops already behind [currentCut], or a [proposedCut] that is not ahead,
     * are cleared so callers do not re-schedule a no-op fold.
     */
    fun pendingSummaryWork(
        history: List<MessageEntity>,
        currentCut: String?,
        proposedCut: String?,
        dropped: List<MessageEntity>,
        positionById: Map<String, Int> = buildPositionIndex(history),
    ): PendingSummaryWork {
        if (dropped.isEmpty() && proposedCut.isNullOrBlank()) {
            return PendingSummaryWork(cutId = null, dropped = emptyList())
        }
        val cutIndex = currentCut?.let { positionById[it] } ?: -1
        val visibleIds = if (cutIndex < 0) {
            history.mapTo(HashSet()) { it.id }
        } else {
            history.asSequence().drop(cutIndex + 1).mapTo(HashSet()) { it.id }
        }
        val stillNeeded = dropped.filter { it.id in visibleIds }
        if (stillNeeded.isEmpty()) {
            return PendingSummaryWork(cutId = null, dropped = emptyList())
        }
        if (proposedCut != null && !isCutAhead(history, currentCut, proposedCut, positionById)) {
            return PendingSummaryWork(cutId = null, dropped = emptyList())
        }
        return PendingSummaryWork(cutId = proposedCut, dropped = stillNeeded)
    }

    /**
     * True when overflow is large enough to advance the summary cut / run an LLM fold.
     * Tiny overflows (1–2 turns past the recent window) must stay raw so we do not
     * fold the live scene every message and wipe current context into a lossy summary.
     */
    fun isSignificantFold(
        dropped: List<MessageEntity>,
        userName: String,
        characterName: String,
    ): Boolean {
        if (dropped.isEmpty()) return false
        if (dropped.size >= MIN_FOLD_MESSAGES) return true
        val tokens = dropped.sumOf { message ->
            val speaker = if (message.role == MessageRole.USER) userName else characterName
            messageTokenCost(message.content, speaker)
        }
        return tokens >= MIN_FOLD_TOKENS
    }

    /**
     * After a cut exists, require a long enough live thread before folding again so
     * memory does not update on every few messages.
     */
    fun shouldAdvanceSummaryCut(
        history: List<MessageEntity>,
        currentCut: String?,
        dropped: List<MessageEntity>,
        userName: String,
        characterName: String,
        positionById: Map<String, Int> = buildPositionIndex(history),
    ): Boolean {
        if (!isSignificantFold(dropped, userName, characterName)) return false
        if (currentCut.isNullOrBlank()) return true
        val cutIndex = positionById[currentCut] ?: -1
        val liveCount = if (cutIndex < 0) {
            history.count { it.role != MessageRole.SYSTEM }
        } else {
            var count = 0
            for (index in cutIndex + 1 until history.size) {
                if (history[index].role != MessageRole.SYSTEM) count++
            }
            count
        }
        return liveCount >= MIN_MESSAGES_AFTER_CUT_BEFORE_REFOLD
    }

    data class HistorySelection(
        val kept: List<MessageEntity>,
        /** Hard-overflow only: safe to fold into long-term memory / advance the cut. */
        val dropped: List<MessageEntity>,
        val newCutMessageId: String?,
        /** True when the protected recent window itself did not fit the budget. */
        val recentTruncated: Boolean = false,
    )

    /**
     * Fills from newest to oldest. A recent window is never soft-trimmed so the
     * live thread stays in the prompt.
     *
     * Permanent [HistorySelection.dropped] / cut only reflect **hard** overflow.
     * On hard overflow the older region is shrunk in one **block** down to
     * [HISTORY_SOFT_TARGET_RATIO] (hysteresis) so the next turns grow into
     * headroom instead of sliding 1–2 messages each request (KV thrash).
     * [softTargetRatio] below 1.0 may omit extra older turns from
     * [HistorySelection.kept] without advancing the summary cut.
     */
    fun selectHistoryWithinBudget(
        history: List<MessageEntity>,
        characterName: String,
        userName: String,
        budget: Int,
        softTargetRatio: Float = HISTORY_SOFT_TARGET_RATIO,
        positionById: Map<String, Int> = buildPositionIndex(history),
    ): HistorySelection {
        if (history.isEmpty()) {
            return HistorySelection(emptyList(), emptyList(), null)
        }

        val recent = selectRecentWindow(history, characterName, userName, budget)
        val recentIds = recent.map { it.id }.toSet()
        var recentUsed = recent.sumOf { message ->
            val speaker = if (message.role == MessageRole.USER) userName else characterName
            messageTokenCost(message.content, speaker)
        }
        // Recent floor does not fit: trim the prompt, but never fold live-thread
        // messages into memory. Only messages older than the recent window may cut.
        if (recentUsed > budget) {
            val fitted = mutableListOf<MessageEntity>()
            var used = 0
            for (message in recent.asReversed()) {
                val speaker = if (message.role == MessageRole.USER) userName else characterName
                val cost = messageTokenCost(message.content, speaker)
                if (used + cost > budget && fitted.isNotEmpty()) {
                    // Keep the host turn in the prompt as a shortened tail instead of
                    // dropping it into neither kept nor dropped (silent memory hole).
                    val remaining = (budget - used).coerceAtLeast(0)
                    val clipped = clipToTokenBudget(message, speaker, remaining)
                    if (clipped != null) fitted.add(0, clipped)
                    break
                }
                fitted.add(0, message)
                used += cost
            }
            val olderDropped = history.filter {
                it.id !in recentIds && it.role != MessageRole.SYSTEM
            }
            return HistorySelection(
                kept = fitted,
                dropped = olderDropped,
                newCutMessageId = olderDropped.lastOrNull()?.id,
                recentTruncated = true,
            )
        }

        val older = history.filter { it.id !in recentIds && it.role != MessageRole.SYSTEM }
        val olderBudget = (budget - recentUsed).coerceAtLeast(0)
        val olderKept = mutableListOf<MessageEntity>()
        var olderUsed = 0
        var overflowed = false
        for (message in older.asReversed()) {
            val speaker = if (message.role == MessageRole.USER) userName else characterName
            val cost = messageTokenCost(message.content, speaker)
            if (olderUsed + cost > olderBudget) {
                overflowed = true
                break
            }
            olderKept.add(0, message)
            olderUsed += cost
        }

        // Hard-overflow hysteresis: once we must drop, shrink olderKept down to the
        // soft target in one block so the next many turns grow into headroom instead
        // of sliding 1–2 messages each request (full KV re-prefill every turn).
        if (overflowed) {
            val blockTarget = (olderBudget * HISTORY_SOFT_TARGET_RATIO).toInt().coerceAtLeast(0)
            while (olderKept.isNotEmpty() && olderUsed > blockTarget) {
                val removed = olderKept.removeAt(0)
                val speaker = if (removed.role == MessageRole.USER) userName else characterName
                olderUsed -= messageTokenCost(removed.content, speaker)
            }
        }

        val hardKeptIds = (olderKept + recent).map { it.id }.toSet()
        val hardDropped = if (overflowed) {
            history.filter { it.id !in hardKeptIds && it.role != MessageRole.SYSTEM }.toMutableList()
        } else {
            mutableListOf()
        }

        // Soft-trim only affects this prompt's kept window — never the permanent cut.
        if (softTargetRatio < 1.0f) {
            val softBudget = (olderBudget * softTargetRatio).toInt().coerceAtLeast(0)
            while (olderKept.isNotEmpty() && olderUsed > softBudget) {
                val removed = olderKept.removeAt(0)
                val speaker = if (removed.role == MessageRole.USER) userName else characterName
                olderUsed -= messageTokenCost(removed.content, speaker)
            }
        }

        if (!overflowed && softTargetRatio >= 1.0f && olderKept.size == older.size) {
            return HistorySelection(olderKept + recent, emptyList(), null)
        }

        val aligned = preferUserLedWindow(olderKept + recent, recent.size, history, positionById)
        // Only fold alignment strips into permanent memory on hard overflow.
        // Soft-trim must never advance the summary cut.
        if (overflowed) {
            val droppedIds = hardDropped.mapTo(HashSet()) { it.id }
            for (message in aligned.removed) {
                if (droppedIds.add(message.id)) hardDropped += message
            }
            val keptIds = aligned.kept.mapTo(HashSet()) { it.id }
            hardDropped.removeAll { it.id in keptIds }
            hardDropped.sortBy { msg -> positionById[msg.id] ?: Int.MAX_VALUE }
        }
        val hardCut = hardDropped.lastOrNull()?.id
        return HistorySelection(aligned.kept, hardDropped, hardCut)
    }

    /** id → position map so selection never rescans the whole history per message. */
    fun buildPositionIndex(history: List<MessageEntity>): Map<String, Int> {
        if (history.isEmpty()) return emptyMap()
        return HashMap<String, Int>(history.size * 2).apply {
            history.forEachIndexed { index, message -> putIfAbsent(message.id, index) }
        }
    }

    /** Shortens [message] to roughly [tokenBudget] tokens, or null if nothing meaningful fits. */
    private fun clipToTokenBudget(
        message: MessageEntity,
        speaker: String,
        tokenBudget: Int,
    ): MessageEntity? {
        // estimateTokensOfLength is linear: tokens ≈ length/3*1.08 (+8 overhead).
        val maxChars = (((tokenBudget - 8).coerceAtLeast(0)) / 1.08 * 3).toInt()
        if (maxChars < 32) return null
        val body = message.content
        if (body.length <= maxChars) return message
        val clipped = body.take(maxChars).trimEnd() + " …"
        return message.copy(content = clipped)
    }

    data class UserLedAlignment(
        val kept: List<MessageEntity>,
        val removed: List<MessageEntity>,
    )

    /** Prefer starting the kept window on a user turn (never strip the recent floor). */
    private fun preferUserLedWindow(
        messages: List<MessageEntity>,
        recentSize: Int,
        history: List<MessageEntity>,
        positionById: Map<String, Int> = buildPositionIndex(history),
    ): UserLedAlignment {
        val kept = messages.toMutableList()
        val removed = mutableListOf<MessageEntity>()
        while (
            kept.size > recentSize &&
            kept.size > 1 &&
            kept.first().role == MessageRole.ASSISTANT
        ) {
            removed += kept.removeAt(0)
        }
        if (kept.isNotEmpty() && kept.first().role == MessageRole.ASSISTANT) {
            val firstId = kept.first().id
            val indexInHistory = positionById[firstId] ?: -1
            if (indexInHistory > 0) {
                val previous = history[indexInHistory - 1]
                if (previous.role == MessageRole.USER && kept.none { it.id == previous.id }) {
                    kept.add(0, previous)
                }
            }
        }
        return UserLedAlignment(kept, removed)
    }

    /** Newest messages that must stay in the prompt (live thread). */
    fun selectRecentWindow(
        history: List<MessageEntity>,
        characterName: String,
        userName: String,
        totalBudget: Int,
    ): List<MessageEntity> {
        val floor = RECENT_TOKEN_FLOOR.coerceAtMost((totalBudget * 0.55f).toInt().coerceAtLeast(MIN_HISTORY_BUDGET))
        val recent = ArrayList<MessageEntity>(MAX_RECENT_MESSAGES)
        var used = 0
        for (index in history.indices.reversed()) {
            val message = history[index]
            if (message.role == MessageRole.SYSTEM) continue
            val speaker = if (message.role == MessageRole.USER) userName else characterName
            val cost = messageTokenCost(message.content, speaker)
            val hitFloor = used + cost > floor && recent.size >= MIN_RECENT_MESSAGES
            if (hitFloor) break
            recent.add(message)
            used += cost
            if (recent.size >= MAX_RECENT_MESSAGES && used >= floor) break
        }
        // Collected newest→oldest; restore chronological order once instead of
        // inserting at index 0 for every message.
        recent.reverse()
        return recent
    }

    fun historyAfterCut(
        history: List<MessageEntity>,
        summaryUpToMessageId: String?,
        positionById: Map<String, Int> = buildPositionIndex(history),
    ): List<MessageEntity> {
        if (summaryUpToMessageId.isNullOrBlank()) return history
        val index = positionById[summaryUpToMessageId] ?: return history
        return history.drop(index + 1)
    }

    /** OOC cue so regenerations do not copy prior variants word-for-word. */
    fun buildRegenerateAvoidCue(
        characterName: String,
        userName: String,
        avoidTexts: List<String>,
    ): String {
        val last = avoidTexts
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .lastOrNull()
            ?.take(MAX_AVOID_CHARS_PER_VARIANT)
            .orEmpty()
        val openings = avoidTexts
            .map { openingPhrase(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_AVOID_VARIANTS)
        return buildString {
            append("(OOC: Regenerate your last reply as $characterName. ")
            append("Write a fresh alternative with different wording, details, pacing, or angle, ")
            append("while staying in character and answering $userName's latest message. ")
            if (openings.isNotEmpty()) {
                append("Do not start like: ")
                append(openings.joinToString("; ") { "\"$it\"" })
                append(". ")
            }
            if (last.isNotEmpty()) {
                append("Avoid echoing this rejected draft:\n---\n")
                append(last)
                append("\n---)")
            } else {
                append(')')
            }
        }
    }

    /**
     * OOC cue for Continue: the user wants the bot to keep talking — a new
     * assistant message that carries the thread forward (not a mid-sentence patch).
     * The previous reply is already in history; we do not quote it (avoids echo).
     */
    fun buildContinueCue(
        characterName: String,
        userName: String,
        rejectedOpening: String? = null,
    ): String = buildString {
        append("(OOC: $userName wants you to KEEP TALKING as $characterName. ")
        append("Write a NEW in-character message that continues the same thread — ")
        append("develop the moment, add the next beat, action, feeling, or dialogue. ")
        append("Do not wait for $userName. Do not speak as $userName. ")
        append("Do not repeat, rephrase, or summarize your previous message; ")
        append("do not restart the scene or re-answer an older $userName line.")
        val rejected = rejectedOpening?.trim().orEmpty()
        if (rejected.isNotEmpty()) {
            append(" Do not start like: \"$rejected\".")
        }
        append(')')
    }

    /**
     * OOC cue for prompt-guided rewrite: follow user instructions and treat prior
     * variants as feedback rather than the final answer.
     */
    fun buildReviseCue(
        characterName: String,
        userName: String,
        instruction: String,
        previousVariants: List<String>,
    ): String {
        val last = previousVariants
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .lastOrNull()
            ?.take(MAX_AVOID_CHARS_PER_VARIANT)
            .orEmpty()
        return buildString {
            append("(OOC: PRIORITY — rewrite your last reply as $characterName. ")
            append("You MUST apply this change (it overrides style habits): \"${instruction.trim()}\". ")
            append("Stay in character. Answer $userName's latest message. Output ONLY the new reply. ")
            if (last.isNotEmpty()) {
                append("Previous version is feedback only — change what the instruction asks for; ")
                append("do not copy it word-for-word.\nPrevious:\n---\n$last\n---)")
            } else {
                append(')')
            }
        }
    }

    fun joinStandingNotes(characterName: String, notes: List<String>): String {
        val body = notes.joinToString(" ") { it.trim() }.trim()
        return "[Notes for $characterName: $body]"
    }

    fun buildStyleNote(
        recentAssistantReplies: List<String>,
        strengthen: Boolean = false,
    ): String {
        val openings = if (strengthen) {
            recentAssistantReplies
                .map { openingPhrase(it) }
                .filter { it.isNotEmpty() }
                .distinct()
        } else {
            emptyList()
        }
        return buildString {
            append("(OOC: ")
            if (strengthen) {
                append("Your recent replies were too similar. Strongly vary sentence structure, ")
                append("pacing, and opening words. ")
            } else {
                append("Vary sentence structure and openings. ")
            }
            if (openings.isNotEmpty()) {
                append("Recent replies began with: ")
                append(openings.joinToString(", ") { "\"$it\"" })
                append(". Start differently. ")
            }
            append("Do not summarize the chat or repeat large parts of your last reply. ")
            append("Never write OOC notes, self-critique, or [Notes] blocks in your reply.)")
        }
    }

    fun buildTurnNote(characterName: String, userName: String): String =
        "(OOC: Continue as $characterName, reacting to $userName's last message. " +
            "$characterName makes their own choices and acts on them; " +
            "only $userName's own words and actions are off-limits. " +
            "Output only in-character text — never (OOC:...) or Notes.)"

    /** Standing note used instead of [buildTurnNote] when Continue follows an assistant turn. */
    fun buildContinueTurnNote(characterName: String, userName: String): String =
        "(OOC: Keep talking as $characterName — continue your own thread. " +
            "Do not re-answer an older $userName line. " +
            "$characterName makes their own choices and acts on them; " +
            "only $userName's own words and actions are off-limits.)"

    /**
     * True when [content] looks like a short acknowledgment / onomatopoeia / gesture
     * that needs an explicit anchor to the previous assistant turn.
     */
    fun isShortOrAmbiguousReply(content: String): Boolean {
        val normalized = normalizeShortReply(content)
        if (normalized.isEmpty()) return false
        val words = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val shortEnough = normalized.length <= SHORT_REPLY_MAX_CHARS ||
            words.size <= SHORT_REPLY_MAX_WORDS
        if (!shortEnough) return false
        if (matchesAckLexicon(normalized)) return true
        if (isShortAsteriskAction(normalized)) return true
        if (isMostlyReactionNoise(normalized)) return true
        return false
    }

    /**
     * OOC cue: treat a short user ack/reaction as referring to the last assistant message.
     */
    fun buildShortReplyAnchorCue(
        characterName: String,
        userName: String,
        lastAssistantReply: String,
    ): String {
        val snippet = anchorSnippet(lastAssistantReply)
        return buildString {
            append("(OOC: $userName's last message is a short acknowledgment or reaction ")
            append("(okay, onomatopoeia, laugh, gesture). ")
            append("Treat it as responding to YOUR immediately previous message — ")
            append("especially any offer, question, or suggested action. ")
            append("Stay on that beat; do not reopen an older topic or invent a new scene.")
            if (snippet.isNotEmpty()) {
                append(" They are reacting to: \"$snippet\".")
            }
            append(')')
        }
    }

    /** Clip of [reply] for short-reply anchoring (prefer last complete sentence). */
    fun anchorSnippet(reply: String, maxChars: Int = SHORT_REPLY_ANCHOR_MAX_CHARS): String {
        val flat = reply
            .trim()
            .replace(Regex("[\\r\\n]+"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        if (flat.isEmpty()) return ""
        val sentenceEnds = flat.mapIndexedNotNull { index, ch ->
            if (ch == '.' || ch == '!' || ch == '?' || ch == '…') index else null
        }
        // Prefer a trailing question (offers / asks), then the last complete sentence.
        fun sentenceAt(end: Int): String {
            val start = (sentenceEnds.lastOrNull { it < end } ?: -1) + 1
            return flat.substring(start, end + 1).trim()
        }
        for (end in sentenceEnds.asReversed()) {
            if (flat[end] != '?') continue
            val sentence = sentenceAt(end)
            if (sentence.length in 1..maxChars) return sentence
        }
        for (end in sentenceEnds.asReversed()) {
            val sentence = sentenceAt(end)
            if (sentence.length in 1..maxChars) return sentence
        }
        if (flat.length <= maxChars) return flat
        return flat.takeLast(maxChars).trimStart().let { tail ->
            val space = tail.indexOf(' ')
            if (space in 1..20) tail.substring(space + 1) else tail
        }
    }

    private fun normalizeShortReply(content: String): String {
        var text = content.trim()
        if (text.isEmpty()) return ""
        // Drop a leading "Name:" label if the stored turn already had one.
        val colon = text.indexOf(':')
        if (colon in 1..40) {
            val maybeName = text.substring(0, colon).trim()
            if (maybeName.isNotEmpty() &&
                maybeName.all { it.isLetter() || it.isWhitespace() || it == '\'' || it == '-' } &&
                maybeName.split(Regex("\\s+")).size <= 4
            ) {
                text = text.substring(colon + 1).trim()
            }
        }
        return text
    }

    private fun matchesAckLexicon(normalized: String): Boolean {
        val lower = normalized.lowercase()
        // Whole-message match against multi-word and single-token acks.
        for (phrase in ACK_PHRASES) {
            if (lower == phrase || lower.removeSurrounding("*") == phrase) return true
        }
        val tokens = lower
            .split(Regex("[\\s,.;!?…\"'“”]+"))
            .map { it.trim('*').trim() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        // Every token is an ack/laugh token (allows "okay okay", "sí sí", "jaja ok").
        return tokens.all { token ->
            token in ACK_TOKENS ||
                token.matches(LAUGH_TOKEN) ||
                token.matches(HUM_TOKEN) ||
                token == "..." ||
                token == "…"
        }
    }

    private fun isShortAsteriskAction(normalized: String): Boolean {
        val trimmed = normalized.trim()
        if (!trimmed.startsWith('*') || !trimmed.endsWith('*')) return false
        if (trimmed.length > SHORT_REPLY_MAX_CHARS) return false
        val inner = trimmed.trim('*').trim()
        if (inner.isEmpty() || inner.length > 40) return false
        // Single short *action* / *gesture* beat, not a long narrated paragraph.
        return !inner.contains('\n') && inner.split(Regex("\\s+")).size <= SHORT_REPLY_MAX_WORDS
    }

    private fun isMostlyReactionNoise(normalized: String): Boolean {
        val letters = normalized.count { it.isLetter() }
        if (letters == 0) {
            // Pure punctuation / emoji / ellipsis.
            return normalized.any { !it.isWhitespace() }
        }
        val contentLetters = normalized.filter { it.isLetter() }.lowercase()
        // Only onomatopoeia / hum runs — not short real words like "Hi!" or "Sure".
        return contentLetters.matches(LAUGH_LETTER_RUN) ||
            contentLetters.matches(HUM_LETTER_RUN)
    }

    fun openingPhrase(text: String, maxWords: Int = 5): String {
        val cleaned = text
            .trim()
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
            .trim()
        if (cleaned.isEmpty()) return ""
        return cleaned.split(Regex("\\s+")).take(maxWords).joinToString(" ")
    }

    /** Glue a continuation onto a possibly mid-sentence truncated assistant reply. */
    fun joinAssistantContinuation(existing: String, addition: String): String {
        if (existing.isEmpty()) return addition
        if (addition.isEmpty()) return existing
        val cleaned = trimContinuationOverlap(existing, addition)
        if (cleaned.isEmpty()) return existing
        val endsComplete = existing.trimEnd().lastOrNull() in COMPLETE_ENDINGS
        return if (endsComplete && !existing.endsWith("\n") && !cleaned.startsWith("\n")) {
            existing.trimEnd() + "\n\n" + cleaned.trimStart()
        } else {
            existing.trimEnd() + cleaned
        }
    }

    /**
     * Drops echoed tails/restarts so "continue" does not paste the previous reply again.
     * Returns empty when a full restart is still mostly a copy of [existing].
     */
    fun trimContinuationOverlap(existing: String, addition: String): String {
        var cleaned = addition.trimStart()
        if (cleaned.isEmpty() || existing.isBlank()) return cleaned

        val previous = existing.trimEnd()
        val maxCheck = minOf(previous.length, cleaned.length, MAX_CONTINUE_OVERLAP_CHARS)

        // Model may echo the ending of the previous assistant message.
        for (len in maxCheck downTo MIN_CONTINUE_OVERLAP_CHARS) {
            if (cleaned.startsWith(previous.takeLast(len))) {
                cleaned = cleaned.substring(len).trimStart()
                break
            }
        }
        if (cleaned.isEmpty()) return cleaned

        // Full restart: continuation begins like the original reply.
        val prefixCheck = minOf(previous.length, cleaned.length, MAX_CONTINUE_RESTART_CHARS)
        var restarted = false
        val beforeRestartStrip = cleaned
        for (len in prefixCheck downTo MIN_CONTINUE_RESTART_CHARS) {
            if (cleaned.startsWith(previous.take(len))) {
                cleaned = cleaned.substring(len).trimStart()
                restarted = true
                break
            }
        }
        if (restarted &&
            RepetitionDetector.repetitionScore(beforeRestartStrip, listOf(previous)) >=
            RepetitionDetector.STRENGTHEN_THRESHOLD
        ) {
            return ""
        }
        return cleaned
    }

    /**
     * Labels each turn so the model cannot confuse who said what.
     * Skips if the content already starts with "Name:".
     */
    fun withSpeakerPrefix(speaker: String, content: String): String {
        val trimmed = content.trimStart()
        if (trimmed.isEmpty()) return "$speaker: "
        val prefix = "$speaker:"
        if (trimmed.startsWith(prefix, ignoreCase = true)) return content
        return "$speaker: $content"
    }

    /** Removes a leading "Name:" the model may copy from labeled history. */
    fun stripSpeakerPrefix(speaker: String, content: String): String {
        val trimmed = content.trimStart()
        val prefix = "$speaker:"
        if (trimmed.startsWith(prefix, ignoreCase = true)) {
            return trimmed.substring(prefix.length).trimStart()
        }
        return content
    }

    /**
     * Removes leaked prompt meta the model sometimes echoes: `(OOC:...)`,
     * `[Notes for ...]` blocks, trailing `P.S.:` cue paraphrases, and similar
     * self-critique tails.
     */
    fun stripLeakedOoc(content: String): String {
        if (content.isEmpty()) return content
        var result = content
        result = stripBracketNotesBlocks(result)
        result = stripParentheticalOocBlocks(result)
        // Bare "OOC:" line without wrapping parens.
        result = result.replace(BARE_OOC_LINE, "")
        result = stripTrailingMetaPs(result)
        result = stripTrailingMetaParagraphs(result)
        return result.trimEnd().trimEnd('\n').trimEnd()
    }

    /**
     * Drops a trailing `P.S.:` / `PS:` / `**P.S.:**` block (often a paraphrased
     * short-reply anchor cue the model pasted into the reply).
     */
    private fun stripTrailingMetaPs(text: String): String {
        val match = TRAILING_PS_BLOCK.find(text) ?: return text
        return text.substring(0, match.range.first).trimEnd()
    }

    /**
     * Drops a final paragraph that clearly restates OOC / short-reply meta
     * ("user's last message is just an acknowledgment…") even without a P.S. label.
     */
    private fun stripTrailingMetaParagraphs(text: String): String {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return trimmed
        val split = trimmed.split(PARAGRAPH_SPLIT)
        if (split.size < 2) return trimmed
        val last = split.last().trim()
        if (!looksLikeLeakedPromptMeta(last)) return trimmed
        return split.dropLast(1).joinToString("\n\n").trimEnd()
    }

    private fun looksLikeLeakedPromptMeta(paragraph: String): Boolean {
        val lower = paragraph.lowercase()
        if (lower.length > MAX_META_PARAGRAPH_CHARS) return false
        val hasAckCue = META_ACK_PHRASES.any { it in lower }
        val hasDirective = META_DIRECTIVE_PHRASES.any { it in lower }
        return hasAckCue && hasDirective
    }

    private fun stripParentheticalOocBlocks(text: String): String {
        val marker = "(ooc"
        var result = text
        var searchFrom = 0
        while (true) {
            val lower = result.lowercase()
            val idx = lower.indexOf(marker, searchFrom)
            if (idx < 0) break
            // Require "(OOC" or "(OOC:" — avoid eating "(oocyte" etc.
            val after = idx + marker.length
            if (after < result.length) {
                val ch = result[after]
                if (ch != ':' && ch != ' ' && ch != '\n' && ch != '\t') {
                    searchFrom = after
                    continue
                }
            }
            val close = findBalancedCloseParen(result, idx)
            if (close < 0) {
                // Unclosed leak: drop from marker to end.
                result = result.substring(0, idx).trimEnd()
                break
            }
            val before = result.substring(0, idx).trimEnd()
            val afterBlock = result.substring(close + 1).trimStart()
            result = if (before.isEmpty()) {
                afterBlock
            } else if (afterBlock.isEmpty()) {
                before
            } else {
                before + "\n\n" + afterBlock
            }
            searchFrom = 0
        }
        return result
    }

    private fun stripBracketNotesBlocks(text: String): String {
        var result = text
        val pattern = NOTES_BLOCK
        while (true) {
            val match = pattern.find(result) ?: break
            val before = result.substring(0, match.range.first).trimEnd()
            val after = result.substring(match.range.last + 1).trimStart()
            result = when {
                before.isEmpty() -> after
                after.isEmpty() -> before
                else -> before + "\n\n" + after
            }
        }
        return result
    }

    private fun findBalancedCloseParen(text: String, openIndex: Int): Int {
        var depth = 0
        for (i in openIndex until text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    /**
     * Makes history safe for llama-server --jinja with Mistral-style templates:
     * - merge consecutive same-role turns
     * - ensure the first turn after system is user
     */
    fun normalizeAlternatingRoles(
        messages: List<ChatMessageDto>,
        hasPriorContext: Boolean = false,
    ): List<ChatMessageDto> {
        if (messages.isEmpty()) return emptyList()

        val merged = mutableListOf<ChatMessageDto>()
        for (message in messages) {
            val role = if (message.role == MessageRole.USER) MessageRole.USER else MessageRole.ASSISTANT
            val content = message.content
            val last = merged.lastOrNull()
            if (last != null && last.role == role) {
                merged[merged.lastIndex] = last.copy(
                    content = (last.content.trimEnd() + "\n\n" + content.trimStart()).trim(),
                )
            } else {
                merged += ChatMessageDto(role = role, content = content)
            }
        }

        if (merged.first().role == MessageRole.ASSISTANT) {
            val filler = if (hasPriorContext) {
                "(Continue the story.)"
            } else {
                "(Begin the scene.)"
            }
            merged.add(
                0,
                ChatMessageDto(
                    role = MessageRole.USER,
                    content = filler,
                ),
            )
        }

        return merged
    }

    /**
     * Static per-conversation instructions. Deliberately excludes the rolling
     * summary so the prompt prefix stays byte-identical between folds; memory is
     * injected by [buildMemoryBlock] as a separate turn.
     */
    fun buildSystemPrompt(
        character: CharacterEntity,
        persona: PersonaEntity?,
        userName: String,
        globalBehavior: String = "",
        includeExampleDialogue: Boolean = true,
        replyLength: ReplyLength = ReplyLength.Medium,
    ): String {
        val paragraphTarget = replyLength.paragraphTarget
        val raw = buildString {
            if (character.systemPrompt.isNotBlank()) {
                appendLine(character.systemPrompt.trim())
                appendLine()
            }
            appendLine("You are ${character.name}. Stay in character.")
            if (character.description.isNotBlank()) {
                appendLine("Description: ${character.description.trim()}")
            }
            if (character.personality.isNotBlank()) {
                appendLine("Personality: ${character.personality.trim()}")
            }
            if (character.scenario.isNotBlank()) {
                appendLine("Scenario: ${character.scenario.trim()}")
            }
            if (includeExampleDialogue && character.exampleDialogue.isNotBlank()) {
                appendLine()
                appendLine("Example dialogue:")
                appendLine(character.exampleDialogue.trim())
            }
            appendLine()
            appendLine("The user is named $userName.")
            if (!persona?.description.isNullOrBlank()) {
                appendLine("User persona: ${persona!!.description.trim()}")
            }
            appendLine()
            appendLine("Turn-taking rules (critical):")
            appendLine("- Chat history lines are labeled \"$userName:\" (user) and \"${character.name}:\" (you).")
            appendLine("- Reply only as ${character.name}; do not write $userName's dialogue, actions, or decisions.")
            appendLine("- ${character.name} makes their own choices and acts on them; only $userName's own words and actions are off-limits.")
            appendLine("- Keep each reply to $paragraphTarget.")
            appendLine(
                "- Stop as soon as ${character.name} asks a question or completes one action beat. " +
                    "Never skip time, change location, or assume $userName's response in the same reply.",
            )
            appendLine("- Do not summarize the chat or repeat large parts of your last reply.")
            appendLine("- Never write (OOC:...), [Notes ...], or self-critique about how you wrote the reply.")
            appendLine()
            appendLine("Roleplay formatting:")
            appendLine("- Put ALL actions and narration in *asterisks* (italic). Plain narration without asterisks is wrong.")
            appendLine("- Write spoken dialogue in \"quotation marks\".")
            appendLine("- Use **double asterisks** for emphasis when appropriate.")
            appendLine("- Mirror the user's formatting style when they use *, **, or quotes.")
            // Preferences + memory near the end so long character cards do not bury them.
            if (globalBehavior.isNotBlank()) {
                appendLine()
                appendLine("USER PREFERENCES (follow every reply; tone/pacing/NSFW/SFW/style):")
                appendLine(globalBehavior.trim())
            }
            // Memory is NOT placed here: it changes on every fold and would
            // invalidate the KV prefix cache. See buildMemoryBlock(), which carries
            // its own "older than the live turns" warning.
            appendLine()
            appendLine("Write only ${character.name}'s next reply. Do not narrate for $userName.")
        }
        return applyPlaceholders(raw.trim(), character.name, userName)
    }

    /** Backwards-compatible helper used by older tests. */
    fun buildSystemPrompt(character: CharacterEntity, userName: String): String =
        buildSystemPrompt(character, persona = null, userName = userName, globalBehavior = "")

    /**
     * Always-on depth-1 pacing reminder. Merged with the Intense post-history note
     * into a single user-role block (Mistral templates reject mid-chat system turns).
     */
    fun buildPacingAnchor(
        characterName: String,
        userName: String,
        replyLength: ReplyLength = ReplyLength.Medium,
        continuing: Boolean = false,
    ): String {
        val target = replyLength.paragraphTarget
        val stopClause = if (replyLength == ReplyLength.Long) {
            "Stop immediately after $characterName asks a question or completes one beat—" +
                "still stopping after one beat or question; do not advance the scene or assume $userName's reply."
        } else {
            "Stop immediately after $characterName asks a question or completes one beat—" +
                "do not advance the scene or assume $userName's reply."
        }
        val lead = if (continuing) {
            "Continue $characterName's current thread in $target."
        } else {
            "Respond to $userName's last message in $target."
        }
        return "$lead $stopClause"
    }

    /**
     * When a generation hits max_tokens mid-sentence, trim back to the last complete
     * sentence (or closing punctuation). Returns [text] unchanged when it already ends
     * cleanly or when no complete sentence exists.
     */
    fun trimToLastCompleteSentence(text: String): String {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return text
        val last = trimmed.last()
        if (last in COMPLETE_ENDINGS) return text

        var cut = -1
        var asteriskCount = 0
        var doubleQuoteCount = 0
        var curlyQuoteCount = 0
        for (i in trimmed.indices) {
            val ch = trimmed[i]
            when (ch) {
                '*' -> asteriskCount++
                '"' -> doubleQuoteCount++
                '\u201d' -> curlyQuoteCount++
            }
            val isSentenceEnd = ch == '.' || ch == '!' || ch == '?' || ch == '…'
            if (isSentenceEnd) {
                cut = i
                continue
            }
            // Closing * / " / ” only count when they close a span (even count) and
            // are not preceded by whitespace (avoids cutting to "She smiles. *").
            val isCloser = when (ch) {
                '*' -> asteriskCount % 2 == 0
                '"' -> doubleQuoteCount % 2 == 0
                '\u201d' -> curlyQuoteCount % 2 == 0
                else -> false
            }
            if (isCloser && i > 0 && !trimmed[i - 1].isWhitespace()) {
                cut = i
            }
        }
        if (cut < 0) return text

        // Include trailing closers that immediately follow the boundary (." .* ").
        var end = cut
        while (end + 1 < trimmed.length) {
            val next = trimmed[end + 1]
            if (next == '"' || next == '\u201d' || next == '*' || next == '\'' || next == '\u2019') {
                end++
            } else {
                break
            }
        }
        return trimmed.take(end + 1).trimEnd()
    }

    /**
     * Rolling memory as its own prompt turn. Kept out of the system message and
     * placed immediately after it so system+memory stays a stable KV prefix between
     * folds; only this block is rewritten when a fold lands.
     */
    fun buildMemoryBlock(summary: String, pinnedMemory: String): String? {
        val cleanSummary = SummaryText.stripDialogueLines(
            SummaryText.stripEphemeralSections(summary),
        ).trim()
        val pinned = SummaryText.stripDialogueLines(pinnedMemory).trim()
        if (cleanSummary.isEmpty() && pinned.isEmpty()) return null
        return buildString {
            appendLine(
                "$MEMORY_BLOCK_HEADER — older than every chat turn after this point. " +
                    "Background knowledge only; never treat it as the latest message.",
            )
            if (cleanSummary.isNotEmpty()) {
                appendLine()
                appendLine("--- story so far ---")
                appendLine(cleanSummary)
            }
            if (pinned.isNotEmpty()) {
                appendLine()
                appendLine("--- key facts (absolute; never contradict) ---")
                appendLine(pinned)
            }
        }.trim()
    }

    private fun applyPlaceholders(text: String, charName: String, userName: String): String =
        text
            .replace("{{char}}", charName, ignoreCase = true)
            .replace("{{user}}", userName, ignoreCase = true)
            .replace("<CHAR>", charName, ignoreCase = true)
            .replace("<USER>", userName, ignoreCase = true)

    /**
     * Token cost of a labeled turn without building the labeled string.
     * Mirrors [withSpeakerPrefix] exactly so budgets stay identical.
     */
    fun messageTokenCost(content: String, speaker: String): Int {
        val prefix = "$speaker:"
        val length = when {
            content.trimStart().isEmpty() -> prefix.length + 1
            content.trimStart().startsWith(prefix, ignoreCase = true) -> content.length
            else -> prefix.length + 1 + content.length
        }
        return estimateTokensOfLength(length) + 8
    }

    /** Rough token estimate for English/Spanish mixed RP text (conservative). */
    fun estimateTokens(text: String): Int = estimateTokensOfLength(text.length)

    private fun estimateTokensOfLength(length: Int): Int {
        val raw = (length / 3).coerceAtLeast(1)
        return (raw * 1.08).toInt().coerceAtLeast(1)
    }

    companion object {
        /** Label of the rolling-memory turn (see [buildMemoryBlock]). */
        const val MEMORY_BLOCK_HEADER = "BACKGROUND MEMORY"

        const val HISTORY_SOFT_TARGET_RATIO = 0.65f
        /** Always keep at least this many newest non-system messages when possible. */
        const val MIN_RECENT_MESSAGES = 12
        const val MAX_RECENT_MESSAGES = 24
        /** Soft token floor for the live thread (~last several RP turns). */
        const val RECENT_TOKEN_FLOOR = 4000
        /**
         * Do not advance the summary cut / run a fold LLM until at least this many
         * messages (or [MIN_FOLD_TOKENS]) sit past the recent window.
         * Tuned to match hard-overflow block eviction (~35% of older budget).
         */
        const val MIN_FOLD_MESSAGES = 4
        const val MIN_FOLD_TOKENS = 800
        /** After a cut exists, wait until the live thread is this long before refolding. */
        const val MIN_MESSAGES_AFTER_CUT_BEFORE_REFOLD = 12

        const val SHORT_REPLY_MAX_CHARS = 48
        const val SHORT_REPLY_MAX_WORDS = 6
        const val SHORT_REPLY_ANCHOR_MAX_CHARS = 160

        private val COMPLETE_ENDINGS = setOf('.', '!', '?', '…', '"', '\u201d', '*')
        private const val MAX_AVOID_VARIANTS = 3
        private const val MAX_AVOID_CHARS_PER_VARIANT = 300
        private const val MAX_CONTINUE_OVERLAP_CHARS = 220
        private const val MIN_CONTINUE_OVERLAP_CHARS = 16
        private const val MAX_CONTINUE_RESTART_CHARS = 160
        private const val MIN_CONTINUE_RESTART_CHARS = 24
        private const val EXAMPLE_DIALOGUE_MESSAGE_LIMIT = 6
        private const val MIN_HISTORY_BUDGET = 64

        private val ACK_PHRASES = setOf(
            "ok", "okay", "k", "kk", "yes", "yep", "yeah", "yup",
            "sí", "si", "vale", "vamos", "dale", "claro", "de acuerdo",
            "mmh", "mmm", "mm", "mhm", "ahh", "aha", "ah", "oh",
            "jajaja", "jaja", "jeje", "haha", "hahaha", "lol", "lmao",
            "...", "…",
        )
        private val ACK_TOKENS = setOf(
            "ok", "okay", "k", "kk", "yes", "yep", "yeah", "yup",
            "sí", "si", "vale", "vamos", "dale", "claro",
            "mmh", "mmm", "mm", "mhm", "ahh", "aha", "ah", "oh",
            "jajaja", "jaja", "jeje", "haha", "hahaha", "lol", "lmao",
            "acuerdo", // for "de acuerdo" tokenized
        )
        private val LAUGH_TOKEN = Regex("""^(ja)+$|^(je)+$|^(ha)+$|^(he)+$""")
        private val HUM_TOKEN = Regex("""^m+h*$|^a+h+$|^o+h+$""")
        private val LAUGH_LETTER_RUN = Regex("""^(ja)+$|^(je)+$|^(ha)+$|^(he)+$""")
        private val HUM_LETTER_RUN = Regex("""^m+h*$|^a+h+$|^o+h+$""")
        private val NOTES_BLOCK = Regex(
            """\[Notes\s+for\s+[^\]]+\]""",
            RegexOption.IGNORE_CASE,
        )
        private val BARE_OOC_LINE = Regex(
            """(?m)^\s*OOC\s*:.*$""",
            RegexOption.IGNORE_CASE,
        )
        /** Trailing P.S. / PS block, optionally markdown-bolded, to end of string. */
        private val TRAILING_PS_BLOCK = Regex(
            """\s*(?:\*{1,2})?\s*P\.?\s*S\.?\s*:.*\z""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val PARAGRAPH_SPLIT = Regex("""\n\s*\n""")
        private const val MAX_META_PARAGRAPH_CHARS = 600
        private val META_ACK_PHRASES = listOf(
            "user's last message is just an acknowledgment",
            "user's last message is a short acknowledgment",
            "last message is just an acknowledgment",
            "last message is a short acknowledgment",
            "short acknowledgment or reaction",
            "like \"okay\" or \"mmh\"",
            "like \"okay\" or \"mmm\"",
            "el último mensaje del usuario es solo un reconocimiento",
            "el último mensaje del usuario es un reconocimiento",
        )
        private val META_DIRECTIVE_PHRASES = listOf(
            "treat it as",
            "continue building on that moment",
            "rather than starting a new topic",
            "do not reopen an older topic",
            "stay on that beat",
            "responding to your immediately previous",
            "trátalo como",
            "no abras un tema",
        )
    }
}

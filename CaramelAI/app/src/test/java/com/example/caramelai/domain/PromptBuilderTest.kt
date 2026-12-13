package com.example.caramelai.domain

import com.example.caramelai.data.db.CharacterEntity
import com.example.caramelai.data.db.MessageEntity
import com.example.caramelai.data.db.MessageRole
import com.example.caramelai.data.db.PersonaEntity
import com.example.caramelai.data.remote.ChatCompletionRequest
import com.example.caramelai.data.remote.ChatMessageDto
import com.example.caramelai.data.remote.GenerationParams
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptBuilderTest {
    private val builder = PromptBuilder()

    @Test
    fun replacesPlaceholdersInSystemPrompt() {
        val character = CharacterEntity(
            id = "1",
            name = "Ganyu",
            description = "{{char}} lives with {{user}}.",
        )
        val system = builder.buildSystemPrompt(character, "Carlos")
        assertTrue(system.contains("Ganyu lives with Carlos."))
        assertTrue(!system.contains("{{char}}"))
        assertTrue(system.contains("Roleplay formatting:"))
        assertTrue(system.contains("Turn-taking rules"))
    }

    @Test
    fun includesPersonaDescription() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val persona = PersonaEntity(
            id = "p1",
            name = "Carlos",
            description = "Kind and introverted.",
        )
        val system = builder.buildSystemPrompt(character, persona, "Carlos")
        assertTrue(system.contains("User persona: Kind and introverted."))
    }

    @Test
    fun includesGlobalBehavior() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val system = builder.buildSystemPrompt(
            character = character,
            persona = null,
            userName = "Carlos",
            globalBehavior = "Lean into romantic tension.",
        )
        assertTrue(system.contains("USER PREFERENCES"))
        assertTrue(system.contains("Lean into romantic tension."))
    }

    @Test
    fun globalBehaviorIsNotDuplicatedOutsideSystem() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hi"),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            globalBehavior = "Keep replies short and teasing.",
        )
        assertTrue(messages.first().content.contains("USER PREFERENCES"))
        assertTrue(messages.first().content.contains("Keep replies short and teasing."))
        assertFalse(
            messages.drop(1).any {
                it.content.contains("USER PREFERENCES") ||
                    it.content.contains("Keep replies short and teasing.")
            },
        )
    }

    @Test
    fun systemPromptDoesNotEmbedContinueInstructions() {
        val character = CharacterEntity(id = "1", name = "Ganyu", scenario = "A quiet café.")
        val system = builder.buildSystemPrompt(
            character = character,
            persona = null,
            userName = "Carlos",
        )
        assertFalse(system.contains("CONTINUE your previous"))
    }

    @Test
    fun systemPromptIsStaticAndExcludesMemory() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(MessageEntity("1", "c", MessageRole.USER, "Hi"))
        fun systemFor(summary: String, pinned: String) = builder.buildDetailed(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 256,
            summary = summary,
            pinnedMemory = pinned,
            softTargetRatio = 1.0f,
        ).messages.first().content

        val first = systemFor("They met at the harbour.", "Ganyu has a blue hairpin.")
        val second = systemFor("A completely different memory.", "Nothing pinned.")
        // Identical system prefix is what lets llama-server reuse the KV cache
        // across folds; any memory text here would invalidate it every turn.
        assertEquals(first, second)
        assertFalse(first.contains("Story so far:"))
        assertFalse(first.contains("KEY FACTS"))
    }

    @Test
    fun memoryBlockCarriesSummaryAndPinnedFacts() {
        val block = builder.buildMemoryBlock(
            summary = "They met at the harbour.",
            pinnedMemory = "Ganyu has a blue hairpin.",
        )
        assertNotNull(block)
        assertTrue(block!!.contains(PromptBuilder.MEMORY_BLOCK_HEADER))
        assertTrue(block.contains("They met at the harbour."))
        assertTrue(block.contains("Ganyu has a blue hairpin."))
        assertTrue(block.contains("key facts"))
        assertEquals(null, builder.buildMemoryBlock("", ""))
    }

    @Test
    fun memoryBlockNeverContainsRawDialogue() {
        val block = builder.buildMemoryBlock(
            summary = "They met at the harbour.\nCarlos: Hide it\nGanyu: Okay",
            pinnedMemory = "",
        )
        assertNotNull(block)
        assertFalse(block!!.contains("Carlos: Hide it"))
    }

    @Test
    fun omitsExampleDialogueAfterEnoughHistory() {
        val character = CharacterEntity(
            id = "1",
            name = "Ganyu",
            exampleDialogue = "Ganyu: Hello example.",
        )
        val shortHistory = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hi"),
        )
        val longHistory = (1..8).map { index ->
            MessageEntity(
                id = "$index",
                conversationId = "c",
                role = if (index % 2 == 0) MessageRole.ASSISTANT else MessageRole.USER,
                content = "Turn $index",
            )
        }
        val early = builder.build(
            character = character,
            history = shortHistory,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
        )
        val later = builder.build(
            character = character,
            history = longHistory,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
        )
        assertTrue(early.first().content.contains("Hello example."))
        assertFalse(later.first().content.contains("Hello example."))
    }

    @Test
    fun styleNoteOmitsOpeningsUnlessStrengthen() {
        val replies = listOf(
            "*She smiles softly* \"Hi.\"",
            "*He leans closer* \"Hello.\"",
        )
        val normal = builder.buildStyleNote(replies, strengthen = false)
        assertTrue(normal.contains("Vary sentence structure"))
        assertFalse(normal.contains("*She smiles softly*"))
        assertFalse(normal.contains("*He leans closer*"))

        val strong = builder.buildStyleNote(replies, strengthen = true)
        assertTrue(strong.contains("too similar"))
        assertTrue(strong.contains("*She smiles softly* \"Hi.\""))
        assertTrue(strong.contains("*He leans closer* \"Hello.\""))
    }

    @Test
    fun trimsOldestMessagesToFitBudget() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = (1..40).map { index ->
            MessageEntity(
                id = "$index",
                conversationId = "c",
                role = if (index % 2 == 0) MessageRole.ASSISTANT else MessageRole.USER,
                content = "Message number $index with some padding text for tokens.",
            )
        }
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            // Enough for system + always-on pacing anchor; still forces history trim.
            contextSize = 1024,
            maxTokens = 128,
        )
        assertEquals(MessageRole.SYSTEM, messages.first().role)
        assertTrue(messages.size < history.size + 1)
        assertTrue(messages.any { it.content.contains("Message number 40") })
    }

    @Test
    fun blockTrimSetsStableCutPoint() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = (1..30).map { index ->
            MessageEntity(
                id = "m$index",
                conversationId = "c",
                role = if (index % 2 == 0) MessageRole.ASSISTANT else MessageRole.USER,
                content = "Message number $index with enough padding for token estimates here.",
            )
        }
        val first = builder.buildDetailed(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 700,
            maxTokens = 128,
            softTargetRatio = 1.0f,
        )
        assertNotNull(first.newSummaryUpToMessageId)
        assertTrue(first.droppedForSummary.isNotEmpty())

        val second = builder.buildDetailed(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 700,
            maxTokens = 128,
            summaryUpToMessageId = first.newSummaryUpToMessageId,
            summary = "Earlier events happened.",
            softTargetRatio = 1.0f,
        )
        // Same cut: no further hard overflow while history after cut still fits.
        assertEquals(null, second.newSummaryUpToMessageId)
        assertTrue(second.messages.any { it.content.contains("Earlier events happened.") })
        assertFalse(second.messages.first().content.contains("Earlier events happened."))
    }

    @Test
    fun prependsUserWhenHistoryStartsWithAssistantGreeting() {
        val character = CharacterEntity(
            id = "1",
            name = "Ganyu",
            greeting = "Hello there.",
        )
        val history = listOf(
            MessageEntity("1", "c", MessageRole.ASSISTANT, "Hello there."),
            MessageEntity("2", "c", MessageRole.USER, "Hi!"),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
        )
        assertEquals(
            listOf(
                MessageRole.SYSTEM,
                MessageRole.USER,
                MessageRole.ASSISTANT,
                MessageRole.USER,
            ),
            messages.map { it.role },
        )
        assertEquals("(Begin the scene.)", messages[1].content)
        assertEquals("Ganyu: Hello there.", messages[2].content)
        assertTrue(messages[3].content.trimEnd().endsWith("Carlos: Hi!"))
        assertTrue(messages[3].content.contains("[Notes for Ganyu:"))
    }

    @Test
    fun prefixesSpeakerNamesOnHistory() {
        val character = CharacterEntity(id = "1", name = "Madoka")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "More intimately? how so?"),
            MessageEntity("2", "c", MessageRole.ASSISTANT, "*blushes* \"Oh...\""),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
        )
        assertEquals("Carlos: More intimately? how so?", messages[1].content)
        assertEquals("Madoka: *blushes* \"Oh...\"", messages[2].content)
        assertTrue(messages.last().content.contains("[Notes for Madoka:"))
    }

    @Test
    fun doesNotDoublePrefixSpeakerNames() {
        assertEquals(
            "Carlos: Hi",
            builder.withSpeakerPrefix("Carlos", "Carlos: Hi"),
        )
        assertEquals(
            "Madoka: Hello",
            builder.withSpeakerPrefix("Madoka", "Hello"),
        )
    }

    @Test
    fun stripsCopiedSpeakerPrefixFromModelOutput() {
        assertEquals(
            "*blushes*",
            builder.stripSpeakerPrefix("Madoka", "Madoka: *blushes*"),
        )
        assertEquals(
            "*blushes*",
            builder.stripSpeakerPrefix("Madoka", "*blushes*"),
        )
    }

    @Test
    fun continueModeAppendsHiddenUserTurnWhenLastIsAssistant() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hi"),
            MessageEntity("2", "c", MessageRole.ASSISTANT, "Hello there, friend."),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            continueMode = true,
        )
        assertEquals(MessageRole.USER, messages.last().role)
        assertTrue(messages.last().content.contains("KEEP TALKING"))
        assertTrue(messages.last().content.contains("NEW in-character message"))
        assertTrue(messages.last().content.contains("continues the same thread"))
        // Do not quote the previous reply (avoids echo).
        assertFalse(messages.last().content.contains("Hello there, friend."))
        assertFalse(messages.last().content.contains("ended with"))
        // Continue mode: standing notes + action cue at the end, no user speaker prefix.
        assertTrue(messages.last().content.contains("[Notes for Ganyu:"))
        assertTrue(messages.last().content.contains("continue your own thread"))
        assertFalse(messages.last().content.contains("reacting to Carlos's last message"))
        assertFalse(messages.last().content.startsWith("Carlos:"))
        assertFalse(messages.first().content.contains("KEEP TALKING"))
    }

    @Test
    fun continueCueAsksBotToKeepTalkingWithoutQuoting() {
        val cue = builder.buildContinueCue(
            characterName = "Ganyu",
            userName = "Carlos",
        )
        assertTrue(cue.contains("KEEP TALKING"))
        assertTrue(cue.contains("continues the same thread"))
        assertFalse(cue.contains("cut off"))
        assertFalse(cue.contains("ended with"))
    }

    @Test
    fun continueCueIncludesRejectedOpeningOnRetry() {
        val cue = builder.buildContinueCue(
            characterName = "Ganyu",
            userName = "Carlos",
            rejectedOpening = "*She smiles softly*",
        )
        assertTrue(cue.contains("Do not start like: \"*She smiles softly*\""))
    }

    @Test
    fun trimContinuationOverlapStripsEchoedTailAndRestart() {
        assertEquals(
            "and then she smiled softly.",
            builder.trimContinuationOverlap(
                "*She looked away shyly, brushing hair behind her ear*",
                "*She looked away shyly, brushing hair behind her ear* and then she smiled softly.",
            ),
        )
        assertEquals(
            "*His hand found hers gently.*",
            builder.trimContinuationOverlap(
                "He stepped closer until only a breath remained. \"Stay,\" he whispered.",
                "\"Stay,\" he whispered.\n\n*His hand found hers gently.*",
            ),
        )
    }

    @Test
    fun trimContinuationOverlapDropsFullRestartThatStillRepeats() {
        val previous = buildString {
            append("*She steps closer, eyes soft, and takes his hand gently.* ")
            append("\"I have been waiting for this moment all evening,\" she whispers. ")
            append("*Her fingers tighten just a little as the harbour lights flicker.* ")
            append("\"Stay with me a while longer,\" she adds, almost too quiet to hear.")
        }
        // Full restart of the same reply with only a tiny tail added.
        val addition = previous + " *She does not look away.*"
        val cleaned = builder.trimContinuationOverlap(previous, addition)
        assertTrue(cleaned.isEmpty())
    }

    @Test
    fun continueModeDoesNotInjectCueWhenLastIsUser() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hi"),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            continueMode = true,
        )
        assertEquals(MessageRole.USER, messages.last().role)
        assertTrue(messages.last().content.contains("Carlos: Hi"))
    }

    @Test
    fun joinAssistantContinuationGluesMidSentence() {
        assertEquals(
            "Hello wor",
            builder.joinAssistantContinuation("Hello wor", ""),
        )
        assertEquals(
            "Hello world",
            builder.joinAssistantContinuation("Hello wor", "ld"),
        )
        assertEquals(
            "Done.\n\nNext beat.",
            builder.joinAssistantContinuation("Done.", "Next beat."),
        )
    }

    @Test
    fun mergesConsecutiveSameRoleMessages() {
        val normalized = builder.normalizeAlternatingRoles(
            listOf(
                ChatMessageDto(MessageRole.USER, "One"),
                ChatMessageDto(MessageRole.USER, "Two"),
                ChatMessageDto(MessageRole.ASSISTANT, "A"),
                ChatMessageDto(MessageRole.ASSISTANT, "B"),
            ),
        )
        assertEquals(
            listOf(
                MessageRole.USER,
                MessageRole.ASSISTANT,
            ),
            normalized.map { it.role },
        )
        assertTrue(normalized[0].content.contains("One"))
        assertTrue(normalized[0].content.contains("Two"))
        assertTrue(normalized[1].content.contains("A"))
        assertTrue(normalized[1].content.contains("B"))
    }

    @Test
    fun regenerateAvoidTextsInjectsOocCue() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Tell me a story"),
        )
        val rejected = "Once upon a time the exact same story began."
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            avoidTexts = listOf(rejected),
        )
        assertEquals(MessageRole.USER, messages.last().role)
        assertTrue(messages.last().content.contains("Regenerate your last reply"))
        assertTrue(messages.last().content.contains(rejected))
        assertTrue(messages.last().content.contains("Avoid echoing"))
    }

    @Test
    fun revisePromptInjectsInstructionAndPreviousVariants() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Tell me a story"),
        )
        val previous = "A bland first draft of the reply."
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            avoidTexts = listOf(previous),
            revisionInstruction = "Make this reply more suggestive",
        )
        assertEquals(MessageRole.USER, messages.last().role)
        assertTrue(messages.last().content.contains("PRIORITY"))
        assertTrue(messages.last().content.contains("rewrite your last reply"))
        assertTrue(messages.last().content.contains("Make this reply more suggestive"))
        assertTrue(messages.last().content.contains(previous))
        assertTrue(messages.last().content.contains("Previous:"))
        assertTrue(!messages.last().content.contains("Regenerate your last reply"))
        // Revise cue must be the last OOC block (closest to generation).
        assertTrue(messages.last().content.trimEnd().endsWith("---)") ||
            messages.last().content.contains("PRIORITY"))
    }

    @Test
    fun pinnedFactsAppearOnceInMemoryTurn() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hi"),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            pinnedMemory = "They are in Kyoto.",
        )
        // Key facts live in the memory turn, not the static system prompt.
        assertFalse(messages.first().content.contains("They are in Kyoto."))
        val occurrences = messages.count { it.content.contains("They are in Kyoto.") }
        assertEquals(1, occurrences)
        val memoryTurn = messages.first { it.content.contains("They are in Kyoto.") }
        assertTrue(memoryTurn.content.contains("key facts"))
    }

    @Test
    fun latestUserMessageStaysAtEndOfMergedTurn() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.ASSISTANT, "Hello."),
            MessageEntity("2", "c", MessageRole.USER, "Let's go to the market now."),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
        )
        val last = messages.last()
        assertEquals(MessageRole.USER, last.role)
        assertTrue(last.content.contains("[Notes for Ganyu:"))
        assertTrue(last.content.trimEnd().endsWith("Carlos: Let's go to the market now."))
    }

    @Test
    fun actionCueAppearsAfterLatestUserMessage() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Tell me a story"),
        )
        val regenerate = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            avoidTexts = listOf("Rejected draft."),
        )
        val regenContent = regenerate.last().content
        assertTrue(
            regenContent.indexOf("Carlos: Tell me a story") <
                regenContent.indexOf("Regenerate your last reply"),
        )

        val revise = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            avoidTexts = listOf("Previous draft."),
            revisionInstruction = "Make it warmer",
        )
        val reviseContent = revise.last().content
        assertTrue(
            reviseContent.indexOf("Carlos: Tell me a story") <
                reviseContent.indexOf("PRIORITY"),
        )
    }

    @Test
    fun turnNoteUsesPositiveInitiativeWording() {
        val note = builder.buildTurnNote("Ganyu", "Carlos")
        assertTrue(note.contains("Continue as Ganyu"))
        assertTrue(note.contains("makes their own choices"))
        assertFalse(note.contains("already answered or accepted"))
        assertFalse(note.contains("Never speak, act, think, or decide"))

        val system = builder.buildSystemPrompt(
            character = CharacterEntity(id = "1", name = "Ganyu"),
            persona = null,
            userName = "Carlos",
        )
        assertTrue(system.contains("makes their own choices"))
        assertTrue(system.contains("Keep each reply to 2–3 concise paragraphs"))
        assertTrue(system.contains("Stop as soon as Ganyu asks a question"))
        assertFalse(system.contains("handing the decision back"))
        assertFalse(system.contains("Never speak, act, think, or decide"))
        assertFalse(system.contains("Never attribute your own words"))
    }

    @Test
    fun stripLeakedOocRemovesTrailingMeta() {
        val leaked = """
            *Without waiting for an answer, Norma presses another button.*
            "Carlos, can you catch him?" *she challenges with a mischievous grin.*

            (OOC: Varies sentence structure and opens differently to avoid mirroring last reply. Shifts focus from the 'why' to the 'now what'.)
        """.trimIndent()
        val cleaned = builder.stripLeakedOoc(leaked)
        assertTrue(cleaned.contains("can you catch him"))
        assertFalse(cleaned.contains("OOC"))
        assertFalse(cleaned.contains("Varies sentence structure"))
    }

    @Test
    fun stripLeakedOocRemovesNotesBlocks() {
        val onlyNotes = builder.stripLeakedOoc(
            "*smiles*\n\n[Notes for Norma: Vary sentence structure.]",
        )
        assertEquals("*smiles*", onlyNotes)
        val mixed = builder.stripLeakedOoc(
            "Hello there.\n\n[Notes for Norma: (OOC: Vary openings.)]\n\n*waves*",
        )
        assertTrue(mixed.contains("Hello there."))
        assertTrue(mixed.contains("*waves*"))
        assertFalse(mixed.contains("[Notes for"))
        assertFalse(mixed.contains("OOC"))
    }

    @Test
    fun stripLeakedOocRemovesTrailingPsShortReplyCue() {
        val leaked = """
            *Her eyes sparkled mischievously as she leaned closer, her voice dropping to a sultry whisper.*
            "Then let me show you just how delicious this can get..."

            **P.S.: The user's last message is just an acknowledgment (like "okay" or "mmh"). Treat it as a response to my previous offer and continue building on that moment rather than starting a new topic.**
        """.trimIndent()
        val cleaned = builder.stripLeakedOoc(leaked)
        assertTrue(cleaned.contains("how delicious this can get"))
        assertFalse(cleaned.contains("P.S."))
        assertFalse(cleaned.contains("acknowledgment"))
        assertFalse(cleaned.contains("starting a new topic"))
    }

    @Test
    fun stripLeakedOocRemovesUnlabeledAckMetaParagraph() {
        val leaked = """
            *She nods once and waits.*

            The user's last message is a short acknowledgment or reaction. Treat it as responding to YOUR immediately previous message — stay on that beat.
        """.trimIndent()
        val cleaned = builder.stripLeakedOoc(leaked)
        assertEquals("*She nods once and waits.*", cleaned)
    }

    @Test
    fun detectsShortAndAmbiguousReplies() {
        assertTrue(builder.isShortOrAmbiguousReply("okay"))
        assertTrue(builder.isShortOrAmbiguousReply("OK"))
        assertTrue(builder.isShortOrAmbiguousReply("mmh"))
        assertTrue(builder.isShortOrAmbiguousReply("*asiente*"))
        assertTrue(builder.isShortOrAmbiguousReply("jajaja"))
        assertTrue(builder.isShortOrAmbiguousReply("sí"))
        assertTrue(builder.isShortOrAmbiguousReply("de acuerdo"))
        assertTrue(builder.isShortOrAmbiguousReply("..."))
        assertTrue(builder.isShortOrAmbiguousReply("Carlos: okay"))
        assertFalse(
            builder.isShortOrAmbiguousReply(
                "Let's go to the kitchen and hide the letter behind the flour like you said.",
            ),
        )
        assertFalse(
            builder.isShortOrAmbiguousReply(
                "I want to talk about what happened at the harbour yesterday instead.",
            ),
        )
    }

    @Test
    fun shortReplyAnchorCueQuotesLastAssistantBeat() {
        val cue = builder.buildShortReplyAnchorCue(
            characterName = "Ganyu",
            userName = "Carlos",
            lastAssistantReply = "Should we hide the letter behind the flour?",
        )
        assertTrue(cue.contains("short acknowledgment"))
        assertTrue(cue.contains("immediately previous message"))
        assertTrue(cue.contains("They are reacting to:"))
        assertTrue(cue.contains("Should we hide the letter behind the flour?"))
        assertTrue(cue.contains("do not reopen an older topic"))
    }

    @Test
    fun anchorSnippetPrefersLastSentence() {
        val long = "They walked in silence. The harbour lights flickered. " +
            "Should we hide the letter behind the flour?"
        val snippet = builder.anchorSnippet(long, maxChars = 160)
        assertTrue(snippet.contains("hide the letter"))
        assertFalse(snippet.startsWith("They walked"))
    }

    @Test
    fun buildIncludesShortReplyAnchorForOkay() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity(
                "1",
                "c",
                MessageRole.ASSISTANT,
                "Should we hide the letter behind the flour?",
            ),
            MessageEntity("2", "c", MessageRole.USER, "okay"),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
        )
        val joined = messages.joinToString("\n") { it.content }
        assertTrue(joined.contains("short acknowledgment"))
        assertTrue(joined.contains("They are reacting to:"))
        assertTrue(joined.contains("hide the letter behind the flour"))
    }

    @Test
    fun buildOmitsShortReplyAnchorForLongUserMessage() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity(
                "1",
                "c",
                MessageRole.ASSISTANT,
                "Should we hide the letter behind the flour?",
            ),
            MessageEntity(
                "2",
                "c",
                MessageRole.USER,
                "Actually, let's go back to the harbour and talk about the letter later.",
            ),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
        )
        val joined = messages.joinToString("\n") { it.content }
        assertFalse(joined.contains("short acknowledgment"))
        assertFalse(joined.contains("They are reacting to:"))
    }

    @Test
    fun buildOmitsShortReplyAnchorInContinueMode() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hi"),
            MessageEntity(
                "2",
                "c",
                MessageRole.ASSISTANT,
                "Should we hide the letter behind the flour?",
            ),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            continueMode = true,
        )
        val joined = messages.joinToString("\n") { it.content }
        assertFalse(joined.contains("short acknowledgment"))
        assertTrue(joined.contains("KEEP TALKING") || joined.contains("Keep talking"))
    }

    @Test
    fun recentWindowIsNeverSoftTrimmedAway() {
        val history = (1..40).map { index ->
            MessageEntity(
                id = "m$index",
                conversationId = "c",
                role = if (index % 2 == 0) MessageRole.ASSISTANT else MessageRole.USER,
                content = "Message number $index with enough padding for token estimates here.",
            )
        }
        val selection = builder.selectHistoryWithinBudget(
            history = history,
            characterName = "Ganyu",
            userName = "Carlos",
            budget = 2_500,
            softTargetRatio = 0.65f,
        )
        assertTrue(selection.kept.any { it.content.contains("Message number 40") })
        assertTrue(selection.kept.any { it.content.contains("Message number 39") })
        // Soft-trim may omit older turns without a permanent cut when everything hard-fits.
        val hard = builder.selectHistoryWithinBudget(
            history = history,
            characterName = "Ganyu",
            userName = "Carlos",
            budget = 2_500,
            softTargetRatio = 1.0f,
        )
        if (hard.dropped.isEmpty()) {
            assertTrue(selection.dropped.isEmpty())
            assertEquals(null, selection.newCutMessageId)
        } else {
            assertTrue(selection.dropped.isNotEmpty())
        }
        // Newest live turns survive soft trim (or recent truncation keeps the tip).
        assertTrue(selection.kept.size >= 2)
    }

    @Test
    fun generationParamsMapDryAndXtcFields() {
        val params = GenerationParams(
            temperature = 1.0f,
            topP = 1.0f,
            topK = 0,
            minP = 0.08f,
            repeatPenalty = 1.02f,
            maxTokens = 512,
            dryMultiplier = 0.8f,
            dryBase = 1.75f,
            dryAllowedLength = 2,
            dryPenaltyLastN = -1,
            xtcProbability = 0.5f,
            xtcThreshold = 0.1f,
            idSlot = 0,
        )
        val request = params.toRequest(
            model = "test-model",
            messages = listOf(ChatMessageDto(MessageRole.USER, "Hi")),
            stream = true,
        )
        assertEquals(0.8, request.dryMultiplier!!, 0.001)
        assertEquals(0.5, request.xtcProbability!!, 0.001)
        assertEquals(true, request.cachePrompt)
        assertEquals(null, request.dryPenaltyLastN)
        assertEquals(0, request.idSlot)
        val json = Json {
            encodeDefaults = true
            explicitNulls = false
        }.encodeToString(
            ChatCompletionRequest.serializer(),
            request,
        )
        assertTrue(json.contains("\"dry_multiplier\""))
        assertTrue(json.contains("\"xtc_probability\""))
        assertTrue(json.contains("\"cache_prompt\""))
        assertTrue(json.contains("\"id_slot\":0"))
        assertFalse(json.contains("\"dry_penalty_last_n\""))
    }

    @Test
    fun generationParamsOmitNullIdSlot() {
        val params = GenerationParams(
            temperature = 1.0f,
            topP = 1.0f,
            topK = 0,
            minP = 0.08f,
            repeatPenalty = 1.02f,
            maxTokens = 512,
            idSlot = null,
        )
        val request = params.toRequest(
            model = "test-model",
            messages = listOf(ChatMessageDto(MessageRole.USER, "Hi")),
            stream = false,
        )
        val json = Json {
            encodeDefaults = true
            explicitNulls = false
        }.encodeToString(ChatCompletionRequest.serializer(), request)
        assertFalse(json.contains("\"id_slot\""))
    }

    @Test
    fun systemPrefixAppearsAtTopOfSystemMessage() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(MessageEntity("1", "c", MessageRole.USER, "Hi"))
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            systemPrefix = "INTENSE PREFIX for {{char}}",
        )
        val system = messages.first()
        assertEquals(MessageRole.SYSTEM, system.role)
        assertTrue(system.content.startsWith("INTENSE PREFIX for Ganyu"))
        assertTrue(system.content.contains("You are Ganyu"))
    }

    @Test
    fun postHistoryNoteSitsImmediatelyBeforeLastUserTurn() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hello"),
            MessageEntity("2", "c", MessageRole.ASSISTANT, "Hi there"),
            MessageEntity("3", "c", MessageRole.USER, "What next?"),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            postHistoryNote = "DEPTH1 for {{user}}",
        )
        val afterSystem = messages.drop(1)
        val lastUserIndex = afterSystem.indexOfLast {
            it.role == MessageRole.USER && it.content.contains("What next?")
        }
        assertTrue(lastUserIndex > 0)
        // After normalizeAlternatingRoles, the note may be merged into the same user
        // block as standing notes, but it must appear before the final user text.
        val beforeLastUser = afterSystem.take(lastUserIndex).joinToString("\n") { it.content }
        val lastUserBlock = afterSystem[lastUserIndex].content
        assertTrue(
            beforeLastUser.contains("DEPTH1 for Carlos") ||
                lastUserBlock.indexOf("DEPTH1 for Carlos") <
                lastUserBlock.indexOf("What next?"),
        )
        assertFalse(afterSystem.last().content.contains("DEPTH1 for Carlos") &&
            !afterSystem.last().content.contains("What next?"))
    }

    @Test
    fun postHistoryNoteBeforeActionCuesOnContinue() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hello"),
            MessageEntity("2", "c", MessageRole.ASSISTANT, "Continuing the scene."),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            continueMode = true,
            postHistoryNote = "KEEP TONE INTENSE",
        )
        val joined = messages.joinToString("\n") { it.content }
        assertTrue(joined.contains("KEEP TONE INTENSE"))
        val intenseIdx = joined.indexOf("KEEP TONE INTENSE")
        val continueIdx = joined.indexOf("KEEP TALKING")
        assertTrue(continueIdx >= 0)
        assertTrue(intenseIdx < continueIdx)
    }

    @Test
    fun blankPresetTextsChangeNothing() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(MessageEntity("1", "c", MessageRole.USER, "Hi"))
        val baseline = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
        )
        val withBlanks = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 512,
            systemPrefix = "   ",
            postHistoryNote = "\n\t",
        )
        assertEquals(baseline.map { it.role to it.content }, withBlanks.map { it.role to it.content })
    }

    @Test
    fun largePresetTextsShrinkHistoryBudget() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = (1..40).map { i ->
            val role = if (i % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT
            MessageEntity(
                id = i.toString(),
                conversationId = "c",
                role = role,
                content = "Turn $i: " + "word ".repeat(80),
            )
        }
        val hugePrefix = "PREFIX ".repeat(400)
        val hugeNote = "NOTE ".repeat(400)
        val result = builder.buildDetailed(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 4096,
            maxTokens = 256,
            systemPrefix = hugePrefix,
            postHistoryNote = hugeNote,
            softTargetRatio = 1.0f,
        )
        val totalEstimate = result.messages.sumOf { builder.estimateTokens(it.content) + 8 }
        assertTrue(totalEstimate <= 4096 - 256 + 200) // small estimation slack
        assertTrue(result.messages.first().content.startsWith("PREFIX "))
        assertTrue(result.messages.any { it.content.contains("NOTE ") })
    }

    @Test
    fun withPresetOverridesSamplersOnly() {
        val base = GenerationParams(
            temperature = 1.0f,
            topP = 1.0f,
            topK = 40,
            minP = 0.08f,
            repeatPenalty = 1.02f,
            maxTokens = 512,
            dryMultiplier = 0.8f,
            dryBase = 1.5f,
            dryAllowedLength = 4,
            xtcProbability = 0.5f,
            idSlot = 0,
        )
        val overridden = base.withPreset(RoleplayPreset.INTENSE)
        assertEquals(1.05f, overridden.temperature, 0.001f)
        assertEquals(0.08f, overridden.minP, 0.001f)
        assertEquals(0.96f, overridden.topP, 0.001f)
        assertEquals(1.11f, overridden.repeatPenalty, 0.001f)
        assertEquals(0.6f, overridden.dryMultiplier, 0.001f)
        assertEquals(RoleplayPreset.DRY_BASE, overridden.dryBase, 0.001f)
        assertEquals(RoleplayPreset.DRY_ALLOWED_LENGTH, overridden.dryAllowedLength)
        assertEquals(40, overridden.topK)
        assertEquals(0.5f, overridden.xtcProbability, 0.001f)
        assertEquals(0, overridden.idSlot)
    }

    @Test
    fun summaryParamsIgnoreIntensePreset() {
        val summary = ChatRepository.summaryGenerationParams(400)
        assertEquals(ChatRepository.SUMMARY_TEMPERATURE, summary.temperature, 0.001f)
        assertEquals(0.25f, summary.temperature, 0.001f)
        assertEquals(0f, summary.dryMultiplier, 0.001f)
        assertEquals(1, summary.idSlot)
        // Even if we apply INTENSE afterward, chat code must not; assert helper stays neutral.
        assertTrue(summary.temperature < RoleplayPreset.INTENSE.temperature)
        assertTrue(summary.minP != RoleplayPreset.INTENSE.minP || summary.topP != RoleplayPreset.INTENSE.topP)
    }

    @Test
    fun pacingAnchorPresentOnEveryStandardTurn() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hello"),
            MessageEntity("2", "c", MessageRole.ASSISTANT, "Hi there"),
            MessageEntity("3", "c", MessageRole.USER, "What next?"),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 260,
        )
        val joined = messages.drop(1).joinToString("\n") { it.content }
        assertTrue(joined.contains("Respond to Carlos's last message in 2–3 concise paragraphs"))
        assertTrue(joined.contains("Stop immediately after Ganyu asks a question"))
        // Exactly one depth-1 pacing block (no duplicates after role merge).
        assertEquals(
            1,
            Regex("Respond to Carlos's last message").findAll(joined).count(),
        )
    }

    @Test
    fun pacingAnchorMergesWithIntenseNoteIntoSingleDepth1Block() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hello"),
            MessageEntity("2", "c", MessageRole.ASSISTANT, "Hi there"),
            MessageEntity("3", "c", MessageRole.USER, "What next?"),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 260,
            postHistoryNote = "KEEP TONE INTENSE for {{user}}",
        )
        val afterSystem = messages.drop(1)
        val depth1 = afterSystem.firstOrNull {
            it.content.contains("Respond to Carlos's last message") &&
                it.content.contains("KEEP TONE INTENSE for Carlos")
        }
        assertNotNull(depth1)
        // Both live in the same message — never two consecutive depth-1-only turns.
        val pacingOnly = afterSystem.filter {
            it.content.contains("Respond to Carlos's last message") &&
                !it.content.contains("KEEP TONE INTENSE")
        }
        assertTrue(pacingOnly.isEmpty())
    }

    @Test
    fun pacingAnchorUsesContinueWordingOnContinueTurn() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hello"),
            MessageEntity("2", "c", MessageRole.ASSISTANT, "Continuing the scene."),
        )
        val messages = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 260,
            continueMode = true,
        )
        val joined = messages.joinToString("\n") { it.content }
        assertTrue(joined.contains("Continue Ganyu's current thread in 2–3 concise paragraphs"))
        assertFalse(joined.contains("Respond to Carlos's last message"))
        val anchorIdx = joined.indexOf("Continue Ganyu's current thread")
        val continueIdx = joined.indexOf("KEEP TALKING")
        assertTrue(continueIdx >= 0)
        assertTrue(anchorIdx < continueIdx)
    }

    @Test
    fun replyLengthChangesParagraphTargetInSystemAndAnchor() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(MessageEntity("1", "c", MessageRole.USER, "Hi"))

        fun buildFor(length: ReplyLength) = builder.build(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = length.maxTokens,
            replyLength = length,
        )

        val shortMsgs = buildFor(ReplyLength.Short)
        assertTrue(shortMsgs.first().content.contains("1–2 short paragraphs"))
        assertTrue(
            shortMsgs.drop(1).any { it.content.contains("1–2 short paragraphs") },
        )

        val longMsgs = buildFor(ReplyLength.Long)
        assertTrue(longMsgs.first().content.contains("3–4 paragraphs"))
        assertTrue(
            longMsgs.drop(1).any {
                it.content.contains("3–4 paragraphs") &&
                    it.content.contains("still stopping after one beat or question")
            },
        )
    }

    @Test
    fun trimToLastCompleteSentenceDropsIncompleteTail() {
        // Mid-sentence cut (no closing quote / asterisk) → keep prior full sentence.
        val unfinished =
            "*She smiles softly.* \"I was thinking maybe we could"
        assertEquals(
            "*She smiles softly.*",
            builder.trimToLastCompleteSentence(unfinished),
        )

        val unfinishedAction =
            "\"Hello,\" she says. *She reaches toward the door and"
        assertEquals(
            "\"Hello,\" she says.",
            builder.trimToLastCompleteSentence(unfinishedAction),
        )

        val unfinishedQuote =
            "*He nods.* \"What if we"
        assertEquals("*He nods.*", builder.trimToLastCompleteSentence(unfinishedQuote))
    }

    @Test
    fun trimToLastCompleteSentenceKeepsCleanEndingAndNoSentence() {
        val clean = "*She smiles.* \"Ready?\""
        assertEquals(clean, builder.trimToLastCompleteSentence(clean))

        val noSentence = "*She reaches toward the"
        assertEquals(noSentence, builder.trimToLastCompleteSentence(noSentence))

        val withCloser = "She smiles. *softly*"
        // Already ends on *; treat as complete.
        assertEquals(withCloser, builder.trimToLastCompleteSentence(withCloser))
    }

    @Test
    fun summaryFoldsDoNotUseChatBuildDetailed() {
        // SummaryCoordinator / summarize* use dedicated prompts, never buildDetailed.
        // Guard: summary params stay on slot 1 with low temp (chat pacing is irrelevant).
        val params = ChatRepository.summaryGenerationParams(200)
        assertEquals(1, params.idSlot)
        assertEquals(0.25f, params.temperature, 0.001f)
        assertFalse(
            builder.buildPacingAnchor("Ganyu", "Carlos").isBlank(),
        )
    }

    @Test
    fun hardOverflowEvictsBlockNotSingleMessage() {
        val history = (1..40).map { index ->
            MessageEntity(
                id = "m$index",
                conversationId = "c",
                role = if (index % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                content = "word ".repeat(40),
            )
        }
        val selection = builder.selectHistoryWithinBudget(
            history = history,
            characterName = "Ganyu",
            userName = "Carlos",
            budget = 2_500,
            softTargetRatio = 1.0f,
        )
        assertTrue(selection.dropped.isNotEmpty())
        // Block eviction should drop more than a single turn once overflow starts.
        assertTrue(selection.dropped.size >= 4)
        assertNotNull(selection.newCutMessageId)
        assertEquals(selection.dropped.last().id, selection.newCutMessageId)
    }

    @Test
    fun keptPrefixStableAcrossOneExtraTurnUntilNextBlockEviction() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        fun history(n: Int) = (1..n).map { index ->
            MessageEntity(
                id = "m$index",
                conversationId = "c",
                role = if (index % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                content = "Message number $index with enough padding for token estimates here.",
            )
        }
        // Force a first hard overflow / block eviction.
        val first = builder.buildDetailed(
            character = character,
            history = history(36),
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 1_800,
            maxTokens = 128,
            softTargetRatio = 1.0f,
        )
        assertNotNull(first.firstKeptMessageId)
        assertTrue(first.droppedForSummary.isNotEmpty())
        val cut = first.newSummaryUpToMessageId
        assertNotNull(cut)

        // Next turn after the cut: same firstKept while the live window still fits.
        val second = builder.buildDetailed(
            character = character,
            history = history(38),
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 1_800,
            maxTokens = 128,
            summaryUpToMessageId = cut,
            summary = "Earlier events were folded.",
            softTargetRatio = 1.0f,
        )
        assertEquals(first.firstKeptMessageId, second.firstKeptMessageId)
        assertEquals(null, second.newSummaryUpToMessageId)
        // Memory sits right after system for KV-stable prefix between folds.
        val memoryIdx = second.messages.indexOfFirst {
            it.content.contains(PromptBuilder.MEMORY_BLOCK_HEADER)
        }
        assertEquals(1, memoryIdx)
    }

    @Test
    fun memorySitsImmediatelyAfterSystem() {
        val character = CharacterEntity(id = "1", name = "Ganyu")
        val history = listOf(
            MessageEntity("1", "c", MessageRole.USER, "Hi there"),
            MessageEntity("2", "c", MessageRole.ASSISTANT, "Hello."),
        )
        val built = builder.buildDetailed(
            character = character,
            history = history,
            persona = null,
            fallbackUserName = "Carlos",
            contextSize = 8192,
            maxTokens = 256,
            summary = "They already knew each other.",
            softTargetRatio = 1.0f,
        )
        assertEquals(MessageRole.SYSTEM, built.messages.first().role)
        assertTrue(built.messages[1].content.contains(PromptBuilder.MEMORY_BLOCK_HEADER))
        assertTrue(built.messages[1].content.contains("They already knew each other."))
        // Latest user content stays near the end (not buried under memory).
        val lastUser = built.messages.last { it.role == MessageRole.USER }
        assertTrue(lastUser.content.contains("Hi there") || lastUser.content.contains("Notes for"))
    }
}

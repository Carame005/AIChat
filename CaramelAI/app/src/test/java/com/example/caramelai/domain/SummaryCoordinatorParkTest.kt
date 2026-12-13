package com.example.caramelai.domain

import com.example.caramelai.data.db.MessageEntity
import com.example.caramelai.data.db.MessageRole
import com.example.caramelai.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryCoordinatorParkTest {
    private val conversationId = "conv-park"
    private val history = listOf(
        MessageEntity("1", conversationId, MessageRole.USER, "hello"),
        MessageEntity("2", conversationId, MessageRole.ASSISTANT, "hi"),
        MessageEntity("3", conversationId, MessageRole.USER, "more"),
        MessageEntity("4", conversationId, MessageRole.ASSISTANT, "ok"),
    )
    private val dropped = history.take(2)
    private val settings = AppSettings()

    @Test
    fun parksAfterMaxPreemptionsAndDoesNotRelaunchUntilRegister() = runBlocking {
        val store = FakeSummaryStore(history)
        val coordinator = coordinator(store)

        coordinator.register(conversationId, settings, "char", "2", dropped)
        coordinator.startDraining(conversationId)
        waitUntil { coordinator.isParked(conversationId) }

        val appliesWhenParked = store.applyCount
        assertTrue(coordinator.isParked(conversationId))
        assertTrue(coordinator.hasQueuedWork(conversationId))
        assertFalse(coordinator.isDraining(conversationId))
        assertEquals(InferenceLane.MAX_PREEMPTIONS_PER_FOLD + 1, appliesWhenParked)

        coordinator.startDraining(conversationId)
        delay(20)
        assertEquals(appliesWhenParked, store.applyCount)
        assertTrue(coordinator.isParked(conversationId))

        coordinator.register(conversationId, settings, "char", "2", dropped)
        assertFalse(coordinator.isParked(conversationId))
        coordinator.startDraining(conversationId)
        waitUntil { store.applyCount > appliesWhenParked }
        assertTrue(store.applyCount > appliesWhenParked)
    }

    private fun coordinator(store: FakeSummaryStore): SummaryCoordinator =
        SummaryCoordinator(
            promptBuilder = PromptBuilder(),
            inferenceLane = InferenceLane(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            store = store,
            minIdleAfterPreemptMs = 0L,
        )

    private suspend fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("timed out waiting for condition")
            }
            delay(5)
        }
    }

    private class FakeSummaryStore(
        private val history: List<MessageEntity>,
    ) : SummaryStore {
        var applyCount: Int = 0
            private set

        override suspend fun getSummaryCut(conversationId: String): String? = null

        override suspend fun getMessagesSnapshot(conversationId: String): List<MessageEntity> =
            history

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
        ): ChatRepository.SummaryOutcome {
            applyCount++
            return ChatRepository.SummaryOutcome(ChatRepository.SummaryStatus.PREEMPTED)
        }
    }
}

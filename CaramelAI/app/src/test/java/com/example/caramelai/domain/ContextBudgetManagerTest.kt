package com.example.caramelai.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextBudgetManagerTest {
    @Test
    fun promptBudgetSubtractsMarginAndMaxTokens() {
        val budget = ContextBudgetManager()
        // 8192 - 512 maxTokens - 512 margin = 7168
        assertEquals(7168, budget.promptBudget(8192, maxTokens = 512, safetyMarginTokens = 512))
    }

    @Test
    fun calibrationMovesEstimateTowardActual() {
        val budget = ContextBudgetManager()
        budget.observeActual("model-a", estimatedTokens = 1000, actualPromptTokens = 1200)
        val calibrated = budget.calibrateEstimate("model-a", 1000)
        assertTrue(calibrated > 1000)
        assertTrue(calibrated < 1400)
    }

    @Test
    fun unknownModelLeavesEstimateUnchanged() {
        val budget = ContextBudgetManager()
        assertEquals(500, budget.calibrateEstimate("fresh", 500))
    }
}

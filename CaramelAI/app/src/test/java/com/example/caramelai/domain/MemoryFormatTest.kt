package com.example.caramelai.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryFormatTest {
    @Test
    fun parseAndRenderRoundTrip() {
        val raw = """
            ## Character Information and Traits
            Aria is cautious and loyal.

            ## Permanent Facts and Important Agreements
            They agreed to meet at dawn.

            ${SummaryText.PRESENT_MARKER}
            They stand at the gate.
        """.trimIndent()
        val parsed = MemoryFormat.parse(raw)
        assertEquals("Aria is cautious and loyal.", parsed.sections[MemoryFormat.Section.CHARACTER])
        assertEquals(
            "They agreed to meet at dawn.",
            parsed.sections[MemoryFormat.Section.FACTS],
        )
        assertEquals("They stand at the gate.", parsed.presentClosing)
        val rendered = MemoryFormat.render(parsed)
        assertTrue(rendered.contains("## Character Information and Traits"))
        assertTrue(rendered.contains(SummaryText.PRESENT_MARKER))
    }

    @Test
    fun legacyProseBecomesLegacyBody() {
        val parsed = MemoryFormat.parse("Once upon a time they fled the city.")
        assertTrue(parsed.sections.isEmpty())
        assertEquals("Once upon a time they fled the city.", parsed.legacyBody)
    }

    @Test
    fun mergeUpdatesSectionsWithoutWipingOthers() {
        val previous = MemoryFormat.StructuredMemory(
            sections = mapOf(
                MemoryFormat.Section.CHARACTER to "Brave.",
                MemoryFormat.Section.FACTS to "Owes a debt.",
            ),
        )
        val merged = MemoryFormat.merge(
            previous,
            mapOf(MemoryFormat.Section.CHARACTER to "Brave and tired."),
        )
        assertEquals("Brave and tired.", merged.sections[MemoryFormat.Section.CHARACTER])
        assertEquals("Owes a debt.", merged.sections[MemoryFormat.Section.FACTS])
    }

    @Test
    fun capByPriorityDropsLowPriorityFirst() {
        val memory = MemoryFormat.StructuredMemory(
            sections = mapOf(
                MemoryFormat.Section.EVENTS to "x".repeat(800),
                MemoryFormat.Section.FACTS to "Keep this fact.",
                MemoryFormat.Section.CHARACTER to "Keep character.",
            ),
        )
        val capped = MemoryFormat.capByPriority(memory, maxChars = 200)
        val rendered = MemoryFormat.render(capped, maxChars = 200)
        assertTrue(rendered.contains("Keep this fact.") || rendered.contains("Keep character."))
        assertFalse(rendered.length > 220)
    }

    @Test
    fun seededFactsSurviveMergeCycle() {
        var memory = MemoryFormat.StructuredMemory(
            sections = mapOf(
                MemoryFormat.Section.FACTS to "Promise: never leave the lighthouse.",
                MemoryFormat.Section.CHARACTER to "Mira distrusts strangers.",
            ),
        )
        repeat(5) { index ->
            memory = MemoryFormat.merge(
                memory,
                mapOf(
                    MemoryFormat.Section.EVENTS to "Day $index: watched the sea.",
                    MemoryFormat.Section.LOCATION to "Lighthouse, dusk.",
                ),
            )
            memory = MemoryFormat.capByPriority(memory, SummaryText.MAX_SUMMARY_CHARS)
        }
        val rendered = MemoryFormat.render(memory)
        assertTrue(
            "Permanent fact must survive repeated merges",
            rendered.contains("lighthouse", ignoreCase = true),
        )
        assertTrue(rendered.contains("Mira distrusts strangers."))
    }
}

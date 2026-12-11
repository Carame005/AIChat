package com.example.caramelai.domain

/**
 * Structured story memory stored inside the existing `conversations.summary` string.
 * Legacy free-form summaries are treated as a single Background blob until rewritten.
 *
 * Section order and retention priority (higher = keep longer when capping):
 * 1. Permanent facts / agreements
 * 2. Character info
 * 3. Relationships
 * 4. Active plot / goals
 * 5. Important events
 * 6. Location / time / situation (present beat stays under SummaryText.PRESENT_MARKER)
 */
object MemoryFormat {
    enum class Section(val title: String, val priority: Int) {
        LOCATION("Location / Time / Situation", 1),
        CHARACTER("Character Information and Traits", 5),
        RELATIONSHIPS("Character Relationships and Dynamics", 4),
        EVENTS("Important Events and Consequences", 2),
        PLOT("Active Plot / Goals / Pending Events", 3),
        FACTS("Permanent Facts and Important Agreements", 6),
    }

    data class StructuredMemory(
        val sections: Map<Section, String> = emptyMap(),
        /** Unparsed legacy prose (no section headers). */
        val legacyBody: String = "",
        val presentClosing: String? = null,
    ) {
        fun isEmpty(): Boolean =
            sections.values.all { it.isBlank() } &&
                legacyBody.isBlank() &&
                presentClosing.isNullOrBlank()
    }

    fun parse(raw: String): StructuredMemory {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return StructuredMemory()
        val present = SummaryText.extractPresentClosing(trimmed)
        val body = SummaryText.stripPresentClosing(trimmed).trim()
        if (body.isEmpty()) {
            return StructuredMemory(presentClosing = present)
        }
        val sections = linkedMapOf<Section, String>()
        var current: Section? = null
        val buffer = StringBuilder()
        val legacy = StringBuilder()
        fun flush() {
            val text = buffer.toString().trim()
            buffer.clear()
            if (current == null) {
                if (text.isNotEmpty()) {
                    if (legacy.isNotEmpty()) legacy.append("\n\n")
                    legacy.append(text)
                }
                return
            }
            if (text.isNotEmpty()) sections[current!!] = text
        }
        for (line in body.lines()) {
            val header = matchHeader(line)
            if (header != null) {
                flush()
                current = header
                continue
            }
            if (buffer.isNotEmpty()) buffer.append('\n')
            buffer.append(line)
        }
        flush()
        return StructuredMemory(
            sections = sections,
            legacyBody = legacy.toString().trim(),
            presentClosing = present,
        )
    }

    fun render(memory: StructuredMemory, maxChars: Int = SummaryText.MAX_SUMMARY_CHARS): String {
        if (memory.isEmpty()) return ""
        val parts = mutableListOf<String>()
        if (memory.legacyBody.isNotBlank()) {
            parts += memory.legacyBody.trim()
        }
        for (section in Section.entries) {
            val body = memory.sections[section]?.trim().orEmpty()
            if (body.isEmpty()) continue
            parts += "## ${section.title}\n$body"
        }
        var combined = parts.joinToString("\n\n").trim()
        val withPresent = if (memory.presentClosing.isNullOrBlank()) {
            combined
        } else {
            SummaryText.ensurePresentClosing(combined, memory.presentClosing)
        }
        return SummaryText.sanitize(withPresent, maxChars)
    }

    /**
     * Merge a newly generated section map into [previous], preferring non-blank
     * updates. Empty new sections leave the previous text intact.
     */
    fun merge(
        previous: StructuredMemory,
        updates: Map<Section, String>,
        presentClosing: String? = null,
    ): StructuredMemory {
        val merged = previous.sections.toMutableMap()
        for ((section, text) in updates) {
            val clean = text.trim()
            if (clean.isNotEmpty()) merged[section] = clean
        }
        return StructuredMemory(
            sections = merged,
            legacyBody = previous.legacyBody,
            presentClosing = presentClosing?.takeIf { it.isNotBlank() } ?: previous.presentClosing,
        )
    }

    /** Cap by dropping lowest-priority section bodies first, then truncating. */
    fun capByPriority(memory: StructuredMemory, maxChars: Int): StructuredMemory {
        var current = memory
        var rendered = render(current, maxChars = Int.MAX_VALUE)
        if (rendered.length <= maxChars) return current
        val order = Section.entries.sortedBy { it.priority }
        for (section in order) {
            if (rendered.length <= maxChars) break
            if (!current.sections.containsKey(section)) continue
            val trimmed = current.sections.toMutableMap()
            trimmed.remove(section)
            current = current.copy(sections = trimmed)
            rendered = render(current, maxChars = Int.MAX_VALUE)
        }
        if (rendered.length > maxChars && current.legacyBody.isNotBlank()) {
            current = current.copy(legacyBody = "")
            rendered = render(current, maxChars = Int.MAX_VALUE)
        }
        return if (rendered.length <= maxChars) {
            current
        } else {
            // Last resort: keep present + highest-priority leftovers via sanitize.
            parse(SummaryText.sanitize(render(current, Int.MAX_VALUE), maxChars))
        }
    }

    fun parseSectionUpdates(modelOutput: String): Map<Section, String> {
        val parsed = parse(SummaryText.stripPresentClosing(modelOutput))
        if (parsed.sections.isNotEmpty()) return parsed.sections
        // Free-form fallback: treat whole body as events + plot blend into EVENTS.
        val body = parsed.legacyBody.ifBlank {
            SummaryText.stripPresentClosing(modelOutput).trim()
        }
        return if (body.isBlank()) emptyMap() else mapOf(Section.EVENTS to body)
    }

    fun promptSectionInstructions(): String = buildString {
        appendLine("Update the BACKGROUND memory using these sections (omit empty ones):")
        for (section in Section.entries) {
            appendLine("## ${section.title}")
        }
        appendLine("Rewrite each section with current facts; do not append a chronological dump.")
        appendLine("Prefer updating existing facts over repeating them. No dialogue.")
    }

    private fun matchHeader(line: String): Section? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("##")) return null
        val title = trimmed.removePrefix("##").trim()
        return Section.entries.firstOrNull {
            it.title.equals(title, ignoreCase = true) ||
                title.equals(it.name, ignoreCase = true)
        }
    }

    /** Approximate token ceiling for persistent summary (~1200 tokens ≈ 3500 chars). */
    const val TARGET_SUMMARY_TOKENS = 1200
}

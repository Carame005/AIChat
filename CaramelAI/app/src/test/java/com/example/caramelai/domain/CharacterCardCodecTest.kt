package com.example.caramelai.domain

import com.example.caramelai.data.db.CharacterEntity
import com.example.caramelai.data.db.MessageVariants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CharacterCardCodecTest {
    @Test
    fun exportAndImport_roundTripsAlternateGreetings() {
        val original = CharacterEntity(
            id = "char-1",
            name = "Ganyu",
            greeting = "Hello there.",
            alternateGreetingsJson = MessageVariants.encode(
                listOf("Another opening.", "A third greeting."),
            ),
            description = "A calm adeptus.",
        )

        val json = CharacterCardCodec.export(original)
        assertTrue(json.contains("alternate_greetings"))
        assertTrue(json.contains("Another opening."))

        val imported = CharacterCardCodec.import(json, existingId = "char-1")
        assertEquals("Ganyu", imported.name)
        assertEquals("Hello there.", imported.greeting)
        assertEquals(
            listOf("Another opening.", "A third greeting."),
            MessageVariants.decode(imported.alternateGreetingsJson),
        )
    }

    @Test
    fun import_readsAlternateGreetingsFromDataBlock() {
        val raw = """
            {
              "spec": "chara_card_v2",
              "spec_version": "2.0",
              "name": "Root",
              "first_mes": "Root hello",
              "data": {
                "name": "Nested",
                "first_mes": "Nested hello",
                "alternate_greetings": ["Alt A", "Alt B"]
              }
            }
        """.trimIndent()

        val imported = CharacterCardCodec.import(raw)
        assertEquals("Nested", imported.name)
        assertEquals("Nested hello", imported.greeting)
        assertEquals(
            listOf("Alt A", "Alt B"),
            MessageVariants.decode(imported.alternateGreetingsJson),
        )
    }
}

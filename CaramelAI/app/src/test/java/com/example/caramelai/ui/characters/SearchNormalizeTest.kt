package com.example.caramelai.ui.characters

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchNormalizeTest {
    @Test
    fun normalizeForSearch_stripsAccentsAndLowercases() {
        assertEquals("jose", CharacterListViewModel.normalizeForSearch("José"))
        assertEquals("maria", CharacterListViewModel.normalizeForSearch("  MARÍA "))
        assertEquals("nino", CharacterListViewModel.normalizeForSearch("Niño"))
    }

    @Test
    fun normalizeForSearch_matchesAccentInsensitiveContains() {
        val haystack = CharacterListViewModel.normalizeForSearch("José María")
        val needle = CharacterListViewModel.normalizeForSearch("jose")
        assertTrue(haystack.contains(needle))
    }
}

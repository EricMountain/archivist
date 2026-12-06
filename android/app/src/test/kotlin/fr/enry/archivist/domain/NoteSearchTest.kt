package fr.enry.archivist.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Notes plan step 4: matching, against sample-data.md's notes (A1, A4) plus a third. */
class NoteSearchTest {
    private fun entry(
        id: String,
        takenAt: String,
        text: String,
    ) = NoteIndexEntry(id, takenAt, PlaceFold.fold(text))

    private val a1 = entry("A1", "2026-07-14T09:22:05.000Z", "Fushimi Inari at dawn")
    private val a4 = entry("A4", "2011-03-02T19:44:10.000Z", "Cousins' wedding, église Saint-Étienne, June 1998")
    private val beach = entry("B", "2026-08-02T16:05:33.000Z", "Mum at the beach")
    private val all = listOf(a4, a1, beach)

    private fun ids(query: String) = matchNotes(all, query).map { it.photoId }

    @Test
    fun `part of a word, any case`() {
        assertEquals(listOf("A1"), ids("inari"))
        assertEquals(listOf("A1"), ids("INARI"))
        assertEquals(listOf("A1"), ids("nar"))
    }

    @Test
    fun `accents fold on both sides`() {
        assertEquals(listOf("A4"), ids("etienne"))
        assertEquals(listOf("A4"), ids("ÉGLISE"))
    }

    @Test
    fun `every word must match, in any order`() {
        assertEquals(listOf("A1"), ids("dawn inari"))
        assertEquals(listOf("B"), ids("beach mum"))
        assertEquals(emptyList<String>(), ids("dawn 1998"))
    }

    @Test
    fun `matches come newest first`() {
        // "a" is in all three.
        assertEquals(listOf("B", "A1", "A4"), ids("a"))
    }

    @Test
    fun `a blank query matches nothing`() {
        assertEquals(emptyList<String>(), ids(""))
        assertEquals(emptyList<String>(), ids("   "))
    }
}

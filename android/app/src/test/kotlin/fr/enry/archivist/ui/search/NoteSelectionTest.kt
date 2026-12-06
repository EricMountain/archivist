package fr.enry.archivist.ui.search

import fr.enry.archivist.data.remote.PlaceCountryDto
import fr.enry.archivist.data.remote.PlaceLocalityDto
import fr.enry.archivist.data.remote.PlaceRegionDto
import fr.enry.archivist.data.remote.PlacesResponse
import fr.enry.archivist.data.repo.NOTE_STREAM_TYPE
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Notes plan step 6 (N4): the separate "Search notes" field, alone and with places
 * (both apply). */
class NoteSelectionTest {
    private val en = Locale.ENGLISH
    private val vocabulary =
        PlacesResponse(
            countries = listOf(PlaceCountryDto("JP", 3), PlaceCountryDto("FR", 5)),
            regions = listOf(PlaceRegionDto("JP.22", "Kyoto", "JP", 2)),
            localities = listOf(PlaceLocalityDto("1857910", "Kyoto", "Kyoto", "JP", 2)),
        )

    private fun state(
        places: String,
        notes: String,
        count: Int,
    ) = SelectionState.initial(places, selectionTreeFor(vocabulary, places, en)).withNoteQuery(notes, count)

    @Test
    fun `a note search alone is one unscoped NOTE stream with an exact count`() {
        val filter = state("", "Harb", 3).toFilter()!!
        assertTrue(filter.places.isEmpty())
        assertEquals(NoteFilter("harb", "Harb", 3, scope = null), filter.notes)
        assertEquals(listOf("$NOTE_STREAM_TYPE##harb"), filter.streams.map { it.key })
        assertEquals(3, filter.photoCount)
        assertTrue(filter.photoCountExact)
    }

    @Test
    fun `with places too, both apply - one NOTE stream scoped to the maximal places`() {
        val s = state("kyo", "harb", 3)
        val filter = s.toFilter()!!
        // Kyoto region is maximal (it implies the town): the scope is its key.
        assertEquals(setOf("REGION:JP.22"), filter.notes!!.scope)
        assertEquals(listOf("$NOTE_STREAM_TYPE#REGION:JP.22#harb"), filter.streams.map { it.key })
        // An upper bound: min(notes 3, places 2).
        assertEquals(2, filter.photoCount)
        assertFalse(filter.photoCountExact)
    }

    @Test
    fun `quick picks scope a note search too, and an unticked place query scopes it to nothing`() {
        val picked = SelectionState.initial("", selectionTreeFor(vocabulary, "", en)).toggle("COUNTRY#FR").withNoteQuery("harb", 3)
        assertEquals(setOf("COUNTRY:FR"), picked.toFilter()!!.notes!!.scope)

        val none = state("zzz", "harb", 3).toFilter()!!
        assertEquals(emptySet<String>(), none.notes!!.scope)
        assertTrue(none.isEmptySelection)
    }

    @Test
    fun `a note search matching nothing is an empty filter, not no filter`() {
        val filter = state("", "zzz", 0).toFilter()!!
        assertTrue(filter.isEmptySelection)
    }

    @Test
    fun `typing in either field keeps the other`() {
        val s = state("kyo", "harb", 3).withQuery("kyot", selectionTreeFor(vocabulary, "kyot", en))
        assertEquals("harb", s.noteQuery)
        assertEquals(3, s.noteCount)
        val t = s.withNoteQuery("harbo", 2)
        assertEquals("kyot", t.query)
    }

    @Test
    fun `both fields must clear the 2-character floor to apply live, and clearing both is no filter`() {
        assertFalse(state("", "h", 9).liveApplicable)
        assertFalse(state("k", "harb", 3).liveApplicable)
        assertTrue(state("kyo", "ha", 3).liveApplicable)
        assertNull(state("kyo", "harb", 3).withQuery("", selectionTreeFor(vocabulary, "", en)).withNoteQuery("", 0).toFilter())
    }

    @Test
    fun `the notes field's status line`() {
        assertNull(noteStatusLine(state("", "", 0), unlocked = true, en))
        assertEquals("3 photos with a matching note", noteStatusLine(state("", "harb", 3), unlocked = true, en))
        assertEquals("1 photo with a matching note, before the places narrow them", noteStatusLine(state("kyo", "harb", 1), unlocked = true, en))
        assertEquals("No notes match", noteStatusLine(state("", "zzz", 0), unlocked = true, en))
        assertEquals("Unlock the app to search notes", noteStatusLine(state("", "harb", 0), unlocked = false, en))
    }
}

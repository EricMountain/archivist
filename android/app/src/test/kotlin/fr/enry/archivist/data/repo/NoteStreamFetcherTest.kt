package fr.enry.archivist.data.repo

import fr.enry.archivist.data.remote.PhotosBatchResponse
import fr.enry.archivist.data.remote.PlaceDto
import fr.enry.archivist.data.remote.PlaceRefDto
import fr.enry.archivist.data.remote.TimelineEntryDto
import fr.enry.archivist.domain.NoteIndexEntry
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

/** Notes plan step 6 (N3): the note stream's keyset paging over the local matches, and
 * ids the batch says are gone. */
class NoteStreamFetcherTest {
    private fun at(day: Int) = "2026-07-%02dT10:00:00.000Z".format(day)

    private fun dto(
        id: String,
        place: PlaceDto? = null,
    ) = TimelineEntryDto(
            photoId = id,
            takenAt = "x",
            thumbs = emptyMap(),
            encDek = "ZGVr",
            encKeyId = "mk-1",
            width = 1,
            height = 1,
            mime = "image/jpeg",
            tzOffsetMin = 0,
            status = "ready",
            place = place,
        )

    /** A repository whose matches are [matches] (the current list on each call), and whose
     * batch returns every requested id but those in [gone]. */
    private fun notes(
        matches: () -> List<NoteIndexEntry>,
        gone: Set<String> = emptySet(),
        batches: MutableList<List<String>> = mutableListOf(),
        places: Map<String, PlaceDto> = emptyMap(),
    ): NoteRepository =
        mock {
            on { matches(any()) } doAnswer { matches() }
            onBlocking { batch(any()) } doAnswer { inv ->
                @Suppress("UNCHECKED_CAST")
                val ids = inv.arguments[0] as List<String>
                batches += ids
                PhotosBatchResponse(ids.filter { it !in gone }.map { dto(it, places[it]) }, ids.filter { it in gone })
            }
        }

    private val five = (5 downTo 1).map { NoteIndexEntry("P$it", at(it), "x") }

    @Test
    fun `pages newest first with a takenAt#photoId cursor, ending with null`() =
        runTest {
            val batches = mutableListOf<List<String>>()
            val fetcher = IndexNoteStreamFetcher(notes({ five }, batches = batches))
            val p1 = fetcher.fetch("#x", null, 2)
            assertEquals(listOf("P5", "P4"), p1.items.map { it.photoId })
            assertEquals("${at(4)}#P4", p1.cursor)
            val p2 = fetcher.fetch("#x", p1.cursor, 2)
            assertEquals(listOf("P3", "P2"), p2.items.map { it.photoId })
            val p3 = fetcher.fetch("#x", p2.cursor, 2)
            assertEquals(listOf("P1"), p3.items.map { it.photoId })
            assertNull(p3.cursor)
            assertEquals(listOf(listOf("P5", "P4"), listOf("P3", "P2"), listOf("P1")), batches)
        }

    @Test
    fun `an index that changes between pages neither repeats nor skips`() =
        runTest {
            var current = five
            val fetcher = IndexNoteStreamFetcher(notes({ current }))
            val p1 = fetcher.fetch("#x", null, 2)
            // P5 edited away, a newer P6 added: neither is past the cursor.
            current = listOf(NoteIndexEntry("P6", at(6), "x")) + five.drop(1)
            val p2 = fetcher.fetch("#x", p1.cursor, 2)
            assertEquals(listOf("P3", "P2"), p2.items.map { it.photoId })
        }

    @Test
    fun `a trashed or unknown id is just not a row`() =
        runTest {
            val fetcher = IndexNoteStreamFetcher(notes({ five }, gone = setOf("P4")))
            val page = fetcher.fetch("#x", null, 3)
            assertEquals(listOf("P5", "P3"), page.items.map { it.photoId })
            assertEquals("${at(3)}#P3", page.cursor)
        }

    @Test
    fun `no matches is one empty last page and no batch call`() =
        runTest {
            val repo = notes({ emptyList() })
            val page = IndexNoteStreamFetcher(repo).fetch("#x", null, 60)
            assertEquals(emptyList<TimelineEntryDto>(), page.items)
            assertNull(page.cursor)
            verify(repo, never()).batch(any())
        }

    private val kyoto = PlaceDto(cc = "JP", region = PlaceRefDto("JP.22", "Kyoto"), locality = PlaceRefDto("1857910", "Kyoto"), src = "test")
    private val paris = PlaceDto(cc = "FR", region = PlaceRefDto("FR.11", "Île-de-France"), locality = PlaceRefDto("2988507", "Paris"), src = "test")

    @Test
    fun `a scoped stream keeps only photos in its places, reading on past pages that keep none`() =
        runTest {
            val batches = mutableListOf<List<String>>()
            // P5, P4, P3 in Paris; P2 in Kyoto; P1 nowhere.
            val places = mapOf("P5" to paris, "P4" to paris, "P3" to paris, "P2" to kyoto)
            val fetcher = IndexNoteStreamFetcher(notes({ five }, batches = batches, places = places))
            val page = fetcher.fetch("REGION:JP.22#x", null, 2)
            assertEquals(listOf("P2"), page.items.map { it.photoId })
            // Two batches: P5,P4 kept nothing, so it read on to P3,P2.
            assertEquals(listOf(listOf("P5", "P4"), listOf("P3", "P2")), batches)
            assertEquals("${at(2)}#P2", page.cursor)
            val last = fetcher.fetch("REGION:JP.22#x", page.cursor, 2)
            assertEquals(emptyList<TimelineEntryDto>(), last.items)
            assertNull(last.cursor)
        }

    @Test
    fun `scope keys match every level the server files a PLACE facet under`() {
        val deep = kyoto.copy(sub = PlaceRefDto("s1", "Gion"), areas = listOf(PlaceRefDto("a1", "Higashiyama")), feature = PlaceRefDto("f1", "Kamo"))
        for (key in listOf("COUNTRY:JP", "REGION:JP.22", "PLACE:1857910", "PLACE:s1", "PLACE:a1", "PLACE:f1")) {
            assertEquals(true, placeInScope(deep, setOf(key)), key)
        }
        assertEquals(false, placeInScope(deep, setOf("COUNTRY:FR", "PLACE:2988507")))
        assertEquals(false, placeInScope(null, setOf("COUNTRY:JP")))
    }
}

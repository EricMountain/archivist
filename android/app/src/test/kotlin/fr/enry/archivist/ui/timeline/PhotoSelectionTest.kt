package fr.enry.archivist.ui.timeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Share-originals plan step 6: the selection reducer. */
class PhotoSelectionTest {
    @Test
    fun `selection mode starts empty, and the last removal stays in it`() {
        assertFalse(PhotoSelection().active)
        val started = startSelection()
        assertTrue(started.active)
        assertEquals(emptySet<String>(), started.ids)
        val one = started.toggle("a")
        assertTrue(one.active)
        val two = one.toggle("b")
        assertEquals(listOf("a", "b"), two.ids.toList())
        val back = two.toggle("a").toggle("b")
        assertTrue(back.active)
        assertEquals(emptySet<String>(), back.ids)
    }

    @Test
    fun `toggling past the cap is refused and flagged`() {
        val full = PhotoSelection(setOf("a", "b"))
        val refused = full.toggle("c", cap = 2)
        assertEquals(setOf("a", "b"), refused.ids)
        assertTrue(refused.capped)
        assertTrue(refused.active)
        // Removing still works at the cap, and clears the flag.
        val removed = refused.toggle("a", cap = 2)
        assertEquals(setOf("b"), removed.ids)
        assertFalse(removed.capped)
    }

    @Test
    fun `a sweep adds to the selection it started from and can shrink back`() {
        val base = setOf("x")
        assertEquals(listOf("x", "a", "b", "c"), sweepSelection(base, listOf("a", "b", "c")).ids.toList())
        assertTrue(sweepSelection(emptySet(), emptyList()).active)
        // Finger moved back: only the sweep shrinks, base stays.
        assertEquals(listOf("x", "a"), sweepSelection(base, listOf("a")).ids.toList())
        // Sweeping over an already-selected photo keeps it once.
        assertEquals(listOf("x", "a"), sweepSelection(base, listOf("x", "a")).ids.toList())
    }

    @Test
    fun `a sweep stops at the cap`() {
        val s = sweepSelection(setOf("x"), listOf("a", "b", "c"), cap = 3)
        assertEquals(listOf("x", "a", "b"), s.ids.toList())
        assertTrue(s.capped)
        assertFalse(sweepSelection(setOf("x"), listOf("a", "b"), cap = 3).capped)
    }

    @Test
    fun `swept indices run anchor to finger either way`() {
        assertEquals(3..7, sweptIndices(3, 7))
        assertEquals(3..7, sweptIndices(7, 3))
        assertEquals(5..5, sweptIndices(5, 5))
    }
}

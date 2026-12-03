package fr.enry.archivist.ui.timeline

import fr.enry.archivist.data.local.db.DevicePhotoEntity
import fr.enry.archivist.data.local.db.devicePhotoId
import fr.enry.archivist.data.repo.TimelineHistogram
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FollowDevicePhotosTest {
    private val device = devicePhotoId("content://media/1")

    @Test
    fun `device photos arriving, leaving or being replaced at the top count, server pages don't`() {
        assertTrue(deviceChangeAtTop(listOf("A", "B"), listOf(device, "A", "B")))
        assertTrue(deviceChangeAtTop(listOf(device, "A"), listOf("A")))
        assertTrue(deviceChangeAtTop(listOf(device, "A"), listOf("S", "A")))
        assertFalse(deviceChangeAtTop(listOf("A", "B"), listOf("A", "B", "C")))
        assertFalse(deviceChangeAtTop(listOf("A"), listOf("N", "A")))
        assertFalse(deviceChangeAtTop(listOf("A"), listOf(device, "N", "A")))
        assertFalse(deviceChangeAtTop(listOf("A", "B"), listOf("B")))
        assertFalse(deviceChangeAtTop(emptyList(), listOf(device)))
    }

    /** Seen on the Pixel_8a: three blank cells before the newest photo after its upload. */
    @Test
    fun `replacing the top photo's id keeps the lead`() {
        assertEquals(0, carriedLead(listOf(device, "A", "B"), 0, 4, listOf("S", "A", "B"), 4))
        assertEquals(2, carriedLead(listOf(device, "A", "B"), 3, 4, listOf("S", "T", "A"), 4))
    }

    @Test
    fun `at the newest photo the lead restarts at zero`() {
        val tracker = LeadTracker()
        tracker.leadFor(listOf("A", "B"), 4) { 0 }
        assertEquals(0, tracker.leadFor(listOf(device, "A", "B"), 4, atNewest = true) { 3 })
    }

    @Test
    fun `the histogram counts pending photos on their own local day`() {
        val pending = listOf(DevicePhotoEntity(device, "u", "2026-07-14T23:30:00.000Z", 120, "image/jpeg", 1, 1))
        assertEquals(
            TimelineHistogram(mapOf("2026-07-14" to 3, "2026-07-15" to 1), 4),
            TimelineHistogram(mapOf("2026-07-14" to 3), 3).including(pending),
        )
    }
}

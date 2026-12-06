package fr.enry.archivist.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class NoteCodecTest {
    private val dek = ByteArray(32) { it.toByte() }
    private val photoId = "01K5A2Q8ZCV1D9KXM3BQNR7T2F"

    private fun assertRejects(block: () -> Unit) {
        try {
            block()
            fail("expected a rejection")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `pads to the next 32-byte block and always adds at least one byte`() {
        assertEquals(32, NoteCodec.pad("a").size)
        assertEquals(32, NoteCodec.pad("a".repeat(31)).size)
        // 32 bytes of text leave no room for the marker: a whole extra block.
        assertEquals(64, NoteCodec.pad("a".repeat(32)).size)
        val padded = NoteCodec.pad("abc")
        assertEquals(0x80.toByte(), padded[3])
        assertArrayEquals(ByteArray(28), padded.copyOfRange(4, 32))
    }

    @Test
    fun `unpad inverts pad, including text ending in a NUL-free multi-byte character`() {
        for (text in listOf("a", "a".repeat(31), "a".repeat(32), "église Saint-Étienne", "🎉", "x\u0000y")) {
            assertEquals(text, NoteCodec.unpad(NoteCodec.pad(text)))
        }
    }

    @Test
    fun `pad normalises to NFC`() {
        assertArrayEquals(NoteCodec.pad("é"), NoteCodec.pad("é"))
    }

    @Test
    fun `unpad rejects a missing marker, all zeros and invalid UTF-8`() {
        assertRejects { NoteCodec.unpad(ByteArray(32)) }
        assertRejects { NoteCodec.unpad("abc".toByteArray() + ByteArray(29)) }
        assertRejects { NoteCodec.unpad(byteArrayOf(0xC3.toByte(), 0x80.toByte()) + ByteArray(30)) }
        assertRejects { NoteCodec.unpad(ByteArray(0)) }
    }

    @Test
    fun `encrypt and decrypt round-trip, ciphertext is the padded length plus the tag`() {
        val note = NoteCodec.encrypt(dek, photoId, "Fushimi Inari at dawn")
        assertEquals(48, note.ciphertext.size)
        assertEquals("Fushimi Inari at dawn", NoteCodec.decrypt(dek, photoId, note.iv, note.ciphertext))
    }

    @Test
    fun `a note moved to another photo fails`() {
        val note = NoteCodec.encrypt(dek, photoId, "hello")
        try {
            NoteCodec.decrypt(dek, "01K5A2QF7NKD3VYB8MQXTG5HW9", note.iv, note.ciphertext)
            fail("expected decryption to fail")
        } catch (_: Exception) {
        }
    }

    @Test
    fun `encrypt refuses an empty note and one over 2,000 characters`() {
        assertRejects { NoteCodec.encrypt(dek, photoId, "") }
        assertRejects { NoteCodec.encrypt(dek, photoId, "🎉".repeat(2_001)) }
        NoteCodec.encrypt(dek, photoId, "🎉".repeat(2_000))
    }
}

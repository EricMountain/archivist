package fr.enry.archivist.crypto

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.text.Normalizer

/** An encrypted note: `noteEnc`'s ciphertext and `noteIv`, raw (callers base64 them). */
class EncryptedNote(val iv: ByteArray, val ciphertext: ByteArray)

/**
 * A photo's note, crypto-format.md "Notes": the text as NFC UTF-8, padded with `0x80` and
 * zeros to a multiple of [BLOCK] bytes (ISO/IEC 7816-4), encrypted whole-object under the
 * asset's DEK with object ref `n` and a fresh IV per write. The padding means the server
 * learns a note's length only to the nearest 32 bytes.
 */
object NoteCodec {
    const val BLOCK = 32

    /** The longest note, in Unicode code points. */
    const val MAX_CODE_POINTS = 2_000

    /** NFC, UTF-8, `0x80`, then zeros to a multiple of [BLOCK]. Always adds at least one
     * byte, so the marker is never ambiguous. */
    fun pad(text: String): ByteArray {
        val raw = Normalizer.normalize(text, Normalizer.Form.NFC).toByteArray(StandardCharsets.UTF_8)
        val unpadded = raw.size + 1
        val total = unpadded + (BLOCK - unpadded % BLOCK) % BLOCK
        val out = ByteArray(total)
        raw.copyInto(out)
        out[raw.size] = 0x80.toByte()
        return out
    }

    /** Strips the trailing zeros and exactly one `0x80`. Throws [IllegalArgumentException]
     * when there's no marker or the rest isn't valid UTF-8. */
    fun unpad(padded: ByteArray): String {
        var end = padded.size
        while (end > 0 && padded[end - 1] == 0.toByte()) end--
        require(end > 0 && padded[end - 1] == 0x80.toByte()) { "note has no padding marker" }
        val decoder =
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(padded, 0, end - 1)).toString()
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException("note is not valid UTF-8", e)
        }
    }

    fun encrypt(dek: ByteArray, photoId: String, text: String): EncryptedNote {
        require(text.isNotEmpty()) { "an empty note is never stored; clear it instead" }
        require(text.codePointCount(0, text.length) <= MAX_CODE_POINTS) { "note is longer than $MAX_CODE_POINTS characters" }
        val iv = EnvelopeCrypto.generateIv()
        return EncryptedNote(iv, WholeObjectCipher.encrypt(dek, iv, Aad.of(photoId, ObjectRef.Note), pad(text)))
    }

    /** Throws on a wrong key, a tampered or relabelled note, or bad padding. */
    fun decrypt(dek: ByteArray, photoId: String, iv: ByteArray, ciphertext: ByteArray): String =
        unpad(WholeObjectCipher.decrypt(dek, iv, Aad.of(photoId, ObjectRef.Note), ciphertext))
}

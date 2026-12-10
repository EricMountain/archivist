package fr.enry.archivist.share

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fr.enry.archivist.domain.Ulid
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Share-originals plan step 3: a prepared file read back through the share
 * `FileProvider` the way a receiving app would. */
@RunWith(AndroidJUnit4::class)
class ShareIntentsInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    // A real, fresh ULID: the app's own startup sweep (ArchivistApplication) deletes any
    // batch whose name isn't one, and can run while this test does.
    private val batch = File(context.cacheDir, "share/${Ulid.generate()}")

    @After
    fun tearDown() {
        batch.deleteRecursively()
    }

    private fun prepared(
        index: Int,
        name: String,
        bytes: ByteArray,
        mime: String,
    ): SharedFile {
        val file = File(batch, "$index/$name")
        file.parentFile!!.mkdirs()
        file.writeBytes(bytes)
        return SharedFile(file, mime, name)
    }

    @Test
    fun aSharedUriReadsBackWithNameAndSize() {
        val bytes = ByteArray(4096) { (it * 31).toByte() }
        val shared = prepared(0, "IMG_0001.JPG", bytes, "image/jpeg")
        val uri = ShareIntents.uriFor(context, shared)

        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            assertEquals("IMG_0001.JPG", it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(4096L, it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
        val read = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        assertArrayEquals(bytes, read)
    }

    @Test
    fun severalFilesGoAsSendMultipleWithEveryUriGranted() {
        val a = prepared(0, "IMG_0001.JPG", byteArrayOf(1), "image/jpeg")
        val b = prepared(1, "IMG_0001.JPG", byteArrayOf(2), "image/heic")
        val chooser = ShareIntents.chooser(context, listOf(a, b))
        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!

        assertEquals(Intent.ACTION_SEND_MULTIPLE, send.action)
        assertEquals("image/*", send.type)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        @Suppress("DEPRECATION")
        val streams = send.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals(2, streams.size)
        assertEquals(2, send.clipData!!.itemCount)
        assertEquals(streams.toSet(), (0 until 2).map { send.clipData!!.getItemAt(it).uri }.toSet())
        assertTrue(send.getStringExtra(Intent.EXTRA_TEXT) == null)
    }

    @Test
    fun oneFileGoesAsSend() {
        val a = prepared(0, "clip.mp4", byteArrayOf(1), "video/mp4")
        @Suppress("DEPRECATION")
        val send = ShareIntents.chooser(context, listOf(a)).getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("video/mp4", send.type)
    }
}

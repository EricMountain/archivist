package fr.enry.archivist.share

import android.content.Context
import fr.enry.archivist.crypto.ImageLockedException
import fr.enry.archivist.crypto.MasterKey
import fr.enry.archivist.data.local.db.AppDatabase
import fr.enry.archivist.data.local.db.buildTestDatabase
import fr.enry.archivist.data.repo.MasterKeyHolder
import fr.enry.archivist.data.repo.OriginalDownloader
import fr.enry.archivist.data.repo.PhotoDetail
import fr.enry.archivist.domain.Ulid
import fr.enry.archivist.sync.LocalFileInfo
import fr.enry.archivist.testutil.FakeMediaStoreSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** Share-originals plan step 2. */
class ShareRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var cacheDir: File
    private val media = FakeMediaStoreSource()
    private val keyHolder = MasterKeyHolder()
    private val detailsById = mutableMapOf<String, PhotoDetail>()
    private val downloads = mutableListOf<String>()
    private val stripped = mutableListOf<String>()

    /** Content the fake server "decrypts" to, per renditionId. */
    private val serverBytes = mutableMapOf<String, ByteArray>()
    private var downloadGate: CompletableDeferred<Unit>? = null
    private val downloadStarted = CompletableDeferred<Unit>()
    private val failingDownloads = mutableSetOf<String>()

    private val downloader =
        OriginalDownloader { _, _, rendition, target ->
            downloadStarted.complete(Unit)
            downloadGate?.await()
            downloads += rendition.renditionId
            if (rendition.renditionId in failingDownloads) throw IOException("GET failed: HTTP 404")
            target.writeBytes(serverBytes.getValue(rendition.renditionId))
        }

    private fun repo(): ShareRepository {
        val context = mock<Context>()
        whenever(context.cacheDir).thenReturn(cacheDir)
        return ShareRepository(
            context = context,
            details = PhotoDetailSource { id -> detailsById[id] ?: throw IOException("HTTP 404 for $id") },
            downloader = downloader,
            uploadQueueDao = db.uploadQueueDao(),
            mediaStoreSource = media,
            stripper =
                InPlaceLocationStripper { file, mime ->
                    if (!canStripLocation(mime)) return@InPlaceLocationStripper false
                    stripped += file.name
                    true
                },
            masterKeyHolder = keyHolder,
        )
    }

    @BeforeEach
    fun setUp() {
        db = buildTestDatabase()
        cacheDir = Files.createTempDirectory("share-repo-test").toFile()
        keyHolder.set(MasterKey.of(ByteArray(32) { it.toByte() }))
    }

    @AfterEach
    fun tearDown() {
        db.close()
        cacheDir.deleteRecursively()
    }

    private fun addPhoto(
        photoId: String,
        renditionId: String,
        content: ByteArray,
        mime: String = "image/jpeg",
        ext: String = "jpg",
        name: String = "IMG_$photoId.$ext",
    ) {
        val r = rendition(renditionId, mime = mime, ext = ext, path = "-1/$name", plainBytes = content.size.toLong())
        detailsById[photoId] = detail(listOf(r), primary = renditionId, photoId = photoId)
        serverBytes[renditionId] = content
    }

    @Test
    fun `inspect sizes the share and reports photos it can't find`() =
        runTest {
            addPhoto("P1", "r1", ByteArray(10))
            addPhoto("P2", "r2", ByteArray(30), mime = "image/x-adobe-dng", ext = "dng")
            val inspection = repo().inspect(listOf(ShareRequest("P1"), ShareRequest("P2"), ShareRequest("GONE")))
            assertEquals(listOf("P1", "P2"), inspection.candidates.map { it.photoId })
            assertEquals(40L, inspection.totalBytes)
            assertEquals(listOf(false), inspection.candidates.filter { !it.canStripLocation }.map { it.canStripLocation })
            assertEquals(listOf("GONE"), inspection.failures.map { it.photoId })
        }

    @Test
    fun `a named rendition is shared instead of the primary`() =
        runTest {
            val jpeg = rendition("rj", path = "-1/IMG_1.JPG", plainBytes = 5)
            val raw = rendition("rr", mime = "image/x-adobe-dng", ext = "dng", path = "-1/IMG_1.DNG", plainBytes = 7)
            detailsById["P1"] = detail(listOf(jpeg, raw), primary = "rj", photoId = "P1")
            val c = repo().inspect(listOf(ShareRequest("P1", renditionId = "rr"))).candidates.single()
            assertEquals("IMG_1.DNG", c.fileName)
        }

    @Test
    fun `files are downloaded into one batch, same names kept apart`() =
        runTest {
            addPhoto("P1", "r1", "one".toByteArray(), name = "IMG_0001.JPG")
            addPhoto("P2", "r2", "two".toByteArray(), name = "IMG_0001.JPG")
            val repo = repo()
            val progress = mutableListOf<ShareProgress>()
            val result =
                repo.prepare(repo.inspect(listOf(ShareRequest("P1"), ShareRequest("P2"))).candidates, removeLocation = false) {
                    progress += it
                } as PrepareResult.Prepared
            assertEquals(listOf("one", "two"), result.files.map { it.file.readText() })
            assertEquals(listOf("IMG_0001.JPG", "IMG_0001.JPG"), result.files.map { it.file.name })
            assertTrue(result.files.all { it.file.parentFile?.parentFile == result.batchDir })
            assertEquals(File(cacheDir, "share"), result.batchDir.parentFile)
            assertEquals(ShareProgress(0, 2, 0, 6), progress.first())
            assertEquals(ShareProgress(2, 2, 6, 6), progress.last())
            assertTrue(stripped.isEmpty())
        }

    @Test
    fun `the local original is copied when it is unchanged, downloaded otherwise`() =
        runTest {
            val bytes = "local-and-archived".toByteArray()
            addPhoto("P1", "r1", bytes)
            addPhoto("P2", "r2", "server".toByteArray())
            db.uploadQueueDao().insert(row("r1", bytes.size.toLong(), 50, photoId = "P1", localUri = "content://media/1"))
            db.uploadQueueDao().insert(row("r2", 6, 50, photoId = "P2", localUri = "content://media/2"))
            media.putContent("content://media/1", bytes)
            media.fileInfos["content://media/1"] = LocalFileInfo(bytes.size.toLong(), 50)
            media.putContent("content://media/2", "edited".toByteArray())
            media.fileInfos["content://media/2"] = LocalFileInfo(6, 99) // edited since upload

            val repo = repo()
            val result =
                repo.prepare(repo.inspect(listOf(ShareRequest("P1"), ShareRequest("P2"))).candidates, false) as PrepareResult.Prepared
            assertEquals(listOf("r2"), downloads)
            assertEquals(listOf("local-and-archived", "server"), result.files.map { it.file.readText() })
        }

    @Test
    fun `remove location strips what it can and sends the rest as the user accepted`() =
        runTest {
            addPhoto("P1", "r1", ByteArray(3))
            addPhoto("P2", "r2", ByteArray(4), mime = "video/mp4", ext = "mp4")
            addPhoto("P3", "r3", ByteArray(5), mime = "image/x-adobe-dng", ext = "dng")
            val repo = repo()
            val reqs = listOf(ShareRequest("P1"), ShareRequest("P2"), ShareRequest("P3"))
            val result = repo.prepare(repo.inspect(reqs).candidates, removeLocation = true) as PrepareResult.Prepared
            assertEquals(3, result.files.size)
            assertEquals(setOf("IMG_P1.jpg", "IMG_P2.mp4"), stripped.toSet())
        }

    @Test
    fun `one failed photo doesn't sink the batch`() =
        runTest {
            addPhoto("P1", "r1", ByteArray(3))
            addPhoto("P2", "r2", ByteArray(4))
            failingDownloads += "r2"
            val repo = repo()
            val result =
                repo.prepare(repo.inspect(listOf(ShareRequest("P1"), ShareRequest("P2"))).candidates, false) as PrepareResult.Prepared
            assertEquals(1, result.files.size)
            assertEquals(listOf("P2"), result.failures.map { it.photoId })
            assertFalse(File(result.batchDir, "1/IMG_P2.jpg").exists())
        }

    @Test
    fun `locked fails before anything is written`() =
        runTest {
            addPhoto("P1", "r1", ByteArray(3))
            val repo = repo()
            val candidates = repo.inspect(listOf(ShareRequest("P1"))).candidates
            keyHolder.clear()
            assertThrows<ImageLockedException> { repo.prepare(candidates, false) }
            assertTrue(downloads.isEmpty())
            assertTrue(File(cacheDir, "share").list().isNullOrEmpty())
        }

    @Test
    fun `cancelling deletes the batch`() =
        runTest {
            addPhoto("P1", "r1", ByteArray(3))
            val repo = repo()
            val candidates = repo.inspect(listOf(ShareRequest("P1"))).candidates
            downloadGate = CompletableDeferred()
            val job = async { repo.prepare(candidates, false) }
            downloadStarted.await()
            assertEquals(1, File(cacheDir, "share").list()?.size)
            job.cancel()
            job.join()
            assertTrue(File(cacheDir, "share").list().isNullOrEmpty())
        }

    @Test
    fun `not enough space downloads nothing`() =
        runTest {
            val r = rendition("r1", plainBytes = Long.MAX_VALUE / 2)
            detailsById["P1"] = detail(listOf(r), primary = "r1", photoId = "P1")
            val repo = repo()
            val result = repo.prepare(repo.inspect(listOf(ShareRequest("P1"))).candidates, false)
            assertTrue(result is PrepareResult.NotEnoughSpace)
            assertTrue(downloads.isEmpty())
        }

    @Test
    fun `sweep drops day-old batches, wipe drops all`() =
        runTest {
            val now = 1_800_000_000_000L
            val root = File(cacheDir, "share")
            val old = File(root, Ulid.generate(now - SHARE_BATCH_TTL_MS - 1)).apply { mkdirs() }
            val fresh = File(root, Ulid.generate(now - 1000)).apply { mkdirs() }
            File(fresh, "0").mkdirs()
            File(fresh, "0/a.jpg").writeText("x")
            val repo = repo()
            repo.sweep(now)
            assertFalse(old.exists())
            assertTrue(fresh.exists())
            repo.wipe()
            assertFalse(root.exists())
        }
}

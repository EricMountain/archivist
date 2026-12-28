package fr.enry.archivist.data.repo

import fr.enry.archivist.data.local.db.AppDatabase
import fr.enry.archivist.data.local.db.AssetStatus
import fr.enry.archivist.data.local.db.FolderSelectionEntity
import fr.enry.archivist.data.local.db.PhotoEntity
import fr.enry.archivist.data.local.db.TimelineCursorEntity
import fr.enry.archivist.data.local.db.UploadQueueEntity
import fr.enry.archivist.data.local.db.UploadState
import fr.enry.archivist.data.local.db.buildTestDatabase
import fr.enry.archivist.data.local.db.devicePhotoId
import fr.enry.archivist.testutil.FakeMediaStoreSource
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

private const val SELECTED_AT = "2026-01-01T00:00:00.000Z"
private val selectedSec = Instant.parse(SELECTED_AT).epochSecond

internal fun queueRow(
    uri: String,
    state: UploadState,
    photoId: String? = null,
    takenAt: String? = null,
    updatedAt: String = "2026-01-01T00:00:00.000Z",
) = UploadQueueEntity(
    localUri = uri, displayName = "a.jpg", folderUri = "camera", contentHash = uri, state = state,
    plainBytes = 1, fileMtimeEpochSec = 0, takenAt = takenAt, tzOffsetMin = null, takenAtSrc = null, tzSrc = null,
    mime = null, width = null, height = null, photoId = photoId, renditionId = null, attempts = 0, lastError = null,
    createdAt = updatedAt, updatedAt = updatedAt,
)

class DevicePhotoRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var media: FakeMediaStoreSource
    private lateinit var repository: DevicePhotoRepository
    private lateinit var queries: TimelinePageQueries

    @BeforeEach
    fun setUp() {
        db = buildTestDatabase()
        media = FakeMediaStoreSource()
        repository = DevicePhotoRepository(db, media)
        queries = TimelinePageQueries(db.devicePhotoDao())
    }

    @AfterEach
    fun tearDown() = db.close()

    private suspend fun selectCamera(
        skipBefore: Long? = null,
        enabled: Boolean = true,
    ) = db.folderSelectionDao().upsert(FolderSelectionEntity("camera", "Camera", enabled, SELECTED_AT, skipBefore))

    private fun file(
        n: Int,
        addedAfterSelection: Long = n.toLong(),
        takenAt: String = "2026-02-01T00:00:0$n.000Z",
    ) = media.addFile(
        "camera", "Camera", "uri$n", "$n.jpg", byteArrayOf(n.toByte()),
        dateAdded = selectedSec + addedAfterSelection, dateTakenMs = Instant.parse(takenAt).toEpochMilli(),
    )

    private fun photo(
        id: String,
        takenAt: String,
    ) = PhotoEntity(id, takenAt, 0, "image/jpeg", 1, 1, AssetStatus.READY, emptyMap(), "dek", "mk-1")

    private suspend fun shown() = db.devicePhotoDao().getAll().map { it.localUri }.toSet()

    private suspend fun grid() = queries.pageFromStart(100).map { it.photoId }

    @Test
    fun `a new file shows with MediaStore's own time, without hashing or a key`() =
        runTest {
            selectCamera()
            file(1)
            repository.refresh()
            assertEquals("2026-02-01T00:00:01.000Z", db.devicePhotoDao().getAll().single().takenAt)
            assertEquals(listOf(devicePhotoId("uri1")), grid())
        }

    @Test
    fun `files from before the folder was selected never show, queued or not`() =
        runTest {
            selectCamera()
            file(1, addedAfterSelection = -5)
            file(2, addedAfterSelection = -5)
            db.uploadQueueDao().insert(queueRow("uri2", UploadState.PENDING))
            repository.refresh()
            assertEquals(emptySet<String>(), shown())
        }

    @Test
    fun `cancelled, failed, already archived and disabled-folder files don't show`() =
        runTest {
            // uri1: scanned, then cancelled (no queue row, behind the cutoff).
            selectCamera(skipBefore = selectedSec + 4)
            (1..5).forEach { file(it) }
            db.uploadQueueDao().insert(queueRow("uri2", UploadState.FAILED))
            db.uploadQueueDao().insert(queueRow("uri3", UploadState.DONE))
            db.uploadQueueDao().insert(queueRow("uri4", UploadState.PENDING))
            repository.refresh()
            // uri4 was queued by a scan while the app was closed; uri5 hasn't been scanned.
            assertEquals(setOf("uri4", "uri5"), shown())

            selectCamera(skipBefore = selectedSec + 4, enabled = false)
            repository.refresh()
            // Already queued: its upload goes ahead, so it stays.
            assertEquals(setOf("uri4"), shown())
        }

    @Test
    fun `a video that was still recording during the last scan shows`() =
        runTest {
            selectCamera(skipBefore = selectedSec + 20)
            media.addFile(
                "camera", "Camera", "uri1", "1.mp4", byteArrayOf(1),
                dateAdded = selectedSec + 5, dateModified = selectedSec + 65,
            )
            repository.refresh()
            assertEquals(setOf("uri1"), shown())
        }

    @Test
    fun `a file deleted from the phone goes`() =
        runTest {
            selectCamera()
            file(1)
            repository.refresh()
            media.removeFile("uri1")
            repository.refresh()
            assertEquals(emptySet<String>(), shown())
        }

    @Test
    fun `an upload is one row in the grid at every stage`() =
        runTest {
            selectCamera()
            file(1)
            repository.refresh()
            val id = db.uploadQueueDao().insert(queueRow("uri1", UploadState.UPLOADING))
            assertEquals(listOf(devicePhotoId("uri1")), grid())

            // POST /uploads made the asset, and another upload's top-up cached it.
            db.uploadQueueDao().setPhotoId(id, "P1")
            db.photoDao().upsertAll(listOf(photo("P1", "2026-02-01T00:00:01.000Z")))
            assertEquals(listOf(devicePhotoId("uri1")), grid())

            db.uploadQueueDao().update(db.uploadQueueDao().getById(id)!!.copy(state = UploadState.DONE))
            assertEquals(listOf("P1"), grid())

            // Done, but its server row isn't cached yet: no gap.
            db.photoDao().clear()
            repository.refresh()
            assertEquals(listOf(devicePhotoId("uri1")), grid())
        }

    @Test
    fun `paging over both tables gives every row once, in order, ties included`() =
        runTest {
            selectCamera()
            (1..6).forEach { file(it) }
            repository.refresh()
            db.photoDao().upsertAll((1..6).map { photo("P$it", "2026-02-01T00:00:0$it.000Z") })
            val all = queries.pageFromStart(100)
            assertEquals((6 downTo 1).flatMap { listOf(devicePhotoId("uri$it"), "P$it") }, all.map { it.photoId })

            for (limit in 1..5) {
                val forward = queries.pageFromStart(limit).toMutableList()
                while (true) forward += queries.pageAfter(forward.last().takenAt, forward.last().photoId, limit).ifEmpty { break }
                assertEquals(all, forward)
                val backward = queries.pageFromKey(all.last().takenAt, all.last().photoId, limit).toMutableList()
                while (true) backward.addAll(0, queries.pageBefore(backward.first().takenAt, backward.first().photoId, limit).ifEmpty { break })
                assertEquals(all, backward)
            }
        }

    @Test
    fun `device photos outside the cached window are hidden`() =
        runTest {
            selectCamera()
            file(1, takenAt = "2026-02-01T00:00:00.000Z")
            file(2, takenAt = "2020-01-01T00:00:00.000Z")
            repository.refresh()
            db.photoDao().upsertAll(listOf(photo("P", "2021-06-01T00:00:00.000Z")))
            db.timelineWindowDao().setCompleteThrough("2021-06-15T00:00:00.000Z")
            db.timelineCursorDao().set(TimelineCursorEntity(cursor = "older", updatedAt = SELECTED_AT))
            assertEquals(listOf("P"), grid())

            db.timelineCursorDao().clear()
            assertEquals(listOf("P", devicePhotoId("uri2")), grid())
            db.timelineWindowDao().setCompleteThrough(null)
            assertEquals(listOf(devicePhotoId("uri1"), "P", devicePhotoId("uri2")), grid())
        }
}

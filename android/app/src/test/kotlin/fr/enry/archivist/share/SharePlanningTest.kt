package fr.enry.archivist.share

import fr.enry.archivist.data.local.db.UploadQueueEntity
import fr.enry.archivist.data.local.db.UploadState
import fr.enry.archivist.data.repo.RenditionSummary
import fr.enry.archivist.domain.Ulid
import fr.enry.archivist.sync.LocalFileInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Share-originals plan step 1. */
class SharePlanningTest {
    @Test
    fun `primary rendition is shared, else the first`() {
        val jpeg = rendition("r-jpeg", mime = "image/jpeg")
        val raw = rendition("r-raw", mime = "image/x-adobe-dng")
        assertEquals("r-jpeg", sharedRendition(detail(listOf(raw, jpeg), primary = "r-jpeg"))?.renditionId)
        assertEquals("r-raw", sharedRendition(detail(listOf(raw, jpeg), primary = null))?.renditionId)
        assertEquals("r-raw", sharedRendition(detail(listOf(raw, jpeg), primary = "gone"))?.renditionId)
        assertNull(sharedRendition(detail(emptyList(), primary = null)))
    }

    @Test
    fun `mime type reduces to exact, family, or anything`() {
        assertEquals("image/jpeg", shareMimeType(listOf("image/jpeg", "image/jpeg")))
        assertEquals("image/jpeg", shareMimeType(listOf("IMAGE/JPEG ", "image/jpeg")))
        assertEquals("image/*", shareMimeType(listOf("image/jpeg", "image/heic")))
        assertEquals("video/*", shareMimeType(listOf("video/mp4", "video/quicktime")))
        assertEquals("*/*", shareMimeType(listOf("image/jpeg", "video/mp4")))
        assertEquals("*/*", shareMimeType(listOf("image/jpeg", "")))
        assertEquals("*/*", shareMimeType(listOf("garbage")))
        assertEquals("*/*", shareMimeType(emptyList()))
    }

    @Test
    fun `location strippable set matches the upload strippers`() {
        assertTrue(canStripLocation("image/jpeg"))
        assertTrue(canStripLocation("image/HEIC"))
        assertTrue(canStripLocation("video/mp4"))
        assertTrue(canStripLocation("video/quicktime"))
        assertFalse(canStripLocation("image/x-adobe-dng"))
        assertFalse(canStripLocation("video/x-matroska"))
    }

    @Test
    fun `fast path needs a finished row for this rendition and an unchanged file`() {
        val r = rendition("r1", plainBytes = 1000)
        val good = row(renditionId = "r1", plainBytes = 1000, mtime = 50)
        val local = LocalFileInfo(size = 1000, dateModifiedEpochSec = 50)
        assertTrue(localFastPathApplies(good, r, local))

        assertFalse(localFastPathApplies(null, r, local), "no row")
        assertFalse(localFastPathApplies(good, r, null), "file gone from MediaStore")
        assertFalse(localFastPathApplies(good.copy(state = UploadState.UPLOADING), r, local), "not finished")
        assertFalse(localFastPathApplies(good.copy(renditionId = "r2"), r, local), "other rendition")
        assertFalse(localFastPathApplies(good, r, local.copy(dateModifiedEpochSec = 51)), "edited since")
        assertFalse(localFastPathApplies(good, r, local.copy(size = 999)), "size changed")
        assertFalse(localFastPathApplies(good.copy(plainBytes = null), r, local), "never sized")
        assertFalse(localFastPathApplies(good.copy(fileMtimeEpochSec = null), r, local), "never timed")
    }

    @Test
    fun `fast path refused when the archive holds a location-stripped copy`() {
        // Uploaded with stripLocationOnUpload on: the archived bytes are smaller than the
        // local file, which still has its GPS. Sharing the local file would send something
        // the archive doesn't hold.
        val r = rendition("r1", plainBytes = 940)
        val row = row(renditionId = "r1", plainBytes = 1000, mtime = 50)
        assertFalse(localFastPathApplies(row, r, LocalFileInfo(1000, 50)))
    }

    @Test
    fun `file names stay intact but cannot escape the batch`() {
        assertEquals("IMG_0001.JPG", safeShareFileName("IMG_0001.JPG", "jpg"))
        assertEquals("IMG_0001.JPG", safeShareFileName("2026/summer/IMG_0001.JPG", "jpg"))
        assertEquals("x.jpg", safeShareFileName("..\\..\\x.jpg", "jpg"))
        assertEquals("photo.jpg", safeShareFileName("..", "jpg"))
        assertEquals("photo.jpg", safeShareFileName("", "jpg"))
        assertEquals("photo.jpg", safeShareFileName("dir/", "jpg"))
        assertEquals("photo", safeShareFileName("  ", ""))
        assertEquals("ab.jpg", safeShareFileName("a\u0000\nb.jpg", "jpg"))
        val long = safeShareFileName("a".repeat(300) + ".jpeg", "jpeg")
        assertEquals(200, long.length)
        assertTrue(long.endsWith(".jpeg"))
    }

    @Test
    fun `colliding names each get their own directory`() {
        assertEquals(
            listOf("0/IMG_0001.JPG", "1/IMG_0001.JPG", "2/clip.mp4"),
            batchLayout(listOf("IMG_0001.JPG", "IMG_0001.JPG", "clip.mp4")),
        )
    }

    @Test
    fun `space check keeps a tenth spare`() {
        assertTrue(hasRoomFor(1000, 1100))
        assertFalse(hasRoomFor(1000, 1099))
        assertTrue(hasRoomFor(0, 0))
    }

    @Test
    fun `batches expire after a day, and junk names at once`() {
        val now = 1_800_000_000_000L
        val fresh = Ulid.generate(now - 1000)
        val edge = Ulid.generate(now - SHARE_BATCH_TTL_MS)
        val old = Ulid.generate(now - SHARE_BATCH_TTL_MS - 1)
        assertEquals(setOf(edge, old, "junk"), expiredBatches(listOf(fresh, edge, old, "junk"), now).toSet())
    }

    @Test
    fun `ulid timestamp round trips`() {
        assertEquals(1_800_000_000_123L, Ulid.timestampOf(Ulid.generate(1_800_000_000_123L)))
        assertNull(Ulid.timestampOf("short"))
        assertNull(Ulid.timestampOf("U".repeat(26)))
    }
}

internal fun rendition(
    id: String,
    mime: String = "image/jpeg",
    ext: String = "jpg",
    path: String = "-1/IMG_$id.$ext",
    plainBytes: Long = 100,
) = RenditionSummary(
    renditionId = id,
    role = "display",
    path = path,
    ext = ext,
    mime = mime,
    s3Key = "raw/o/$id",
    contentHash = "hmac-sha256:$id",
    bytes = plainBytes + 16,
    plainBytes = plainBytes,
    width = 1,
    height = 1,
    encIv = "iv",
    encChunkSize = 0,
    addedAt = "2026-01-01T00:00:00.000Z",
)

internal fun detail(
    renditions: List<RenditionSummary>,
    primary: String?,
    photoId: String = "P1",
) = fr.enry.archivist.data.repo.PhotoDetail(
    photoId = photoId,
    stem = "stem",
    encDek = "dek",
    takenAt = "2026-01-01T00:00:00.000Z",
    tzOffsetMin = 0,
    takenAtSrc = "exif",
    tzSrc = "exif",
    mime = renditions.firstOrNull()?.mime ?: "image/jpeg",
    width = 1,
    height = 1,
    primaryRend = primary,
    renditionsCount = renditions.size,
    groupSrc = "stem",
    deviceKey = null,
    status = "ready",
    uploadedAt = "2026-01-01T00:00:00.000Z",
    deletedAt = null,
    deletedBy = null,
    cameraMake = null,
    cameraModel = null,
    exifDecryptFailed = false,
    renditions = renditions,
)

internal fun row(
    renditionId: String,
    plainBytes: Long?,
    mtime: Long?,
    photoId: String = "P1",
    localUri: String = "content://media/external/file/1",
) = UploadQueueEntity(
    localUri = localUri,
    displayName = "IMG.jpg",
    folderUri = "1",
    contentHash = "h-$renditionId",
    state = UploadState.DONE,
    plainBytes = plainBytes,
    fileMtimeEpochSec = mtime,
    takenAt = null,
    tzOffsetMin = null,
    takenAtSrc = null,
    tzSrc = null,
    mime = "image/jpeg",
    width = null,
    height = null,
    photoId = photoId,
    renditionId = renditionId,
    attempts = 0,
    lastError = null,
    createdAt = "2026-01-01T00:00:00.000Z",
    updatedAt = "2026-01-01T00:00:00.000Z",
)

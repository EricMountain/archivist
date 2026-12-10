package fr.enry.archivist.data.local.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

private const val DEVICE_ID_PREFIX = "device:"

/**
 * A photo or video on this phone that isn't in the archive yet, shown in the timeline
 * until its upload lands (android.md, "Photos not uploaded yet"). Purely local, and
 * deliberately not a row in `photos`: that table is a contiguous cache of *server* rows,
 * which the mediator, the window and the jump logic all reason about.
 *
 * Holds only what MediaStore already knows, so filling it reads no file, needs no key and
 * makes no request ([fr.enry.archivist.data.repo.DevicePhotoRepository]). Upload progress
 * isn't copied here: the queries below join `upload_queue` on [localUri].
 */
@Entity(tableName = "device_photos", indices = [Index("localUri", unique = true), Index("takenAt")])
data class DevicePhotoEntity(
    /** `device:<localUri>`: can't collide with a server ULID, and is recognisable
     * wherever a grid row's id turns up ([deviceUri]). */
    @PrimaryKey val photoId: String,
    val localUri: String,
    val takenAt: String,
    val tzOffsetMin: Int,
    val mime: String,
    val width: Int,
    val height: Int,
)

fun devicePhotoId(localUri: String): String = DEVICE_ID_PREFIX + localUri

/** Whether this grid row id names a photo that exists only on this phone. */
fun isDevicePhotoId(photoId: String): Boolean = photoId.startsWith(DEVICE_ID_PREFIX)

/** The `content://` URI behind a not-yet-uploaded row, null for an archived photo. */
val PhotoEntity.deviceUri: String?
    get() = if (isDevicePhotoId(photoId)) photoId.removePrefix(DEVICE_ID_PREFIX) else null

/** The shape the grid draws. No thumbnails and no key: `PhotoCell` checks [deviceUri]. */
fun DevicePhotoEntity.toPhotoEntity(): PhotoEntity =
    PhotoEntity(
        photoId = photoId,
        takenAt = takenAt,
        tzOffsetMin = tzOffsetMin,
        mime = mime,
        width = width,
        height = height,
        status = AssetStatus.READY,
        thumbs = emptyMap(),
        encDek = "",
        encKeyId = "",
    )

private const val ACTIVE_STATES = "('PENDING', 'EXTRACTING', 'THUMBNAILING', 'UPLOADING')"

/**
 * Which device rows the grid shows: not given up on, not already represented by a cached
 * server row, and inside the cached window. The window matters at both ends: today's
 * photos don't belong next to a 2019 window, and a row older than everything cached would
 * sit beside photos it isn't adjacent to.
 */
private const val VISIBLE =
    """
    NOT EXISTS (
        SELECT 1 FROM upload_queue q WHERE q.localUri = d.localUri AND (
            q.state = 'FAILED'
            OR (q.state = 'DONE' AND (q.photoId IS NULL OR q.photoId IN (SELECT photoId FROM photos)))
        )
    )
    AND ((SELECT completeThrough FROM timeline_window WHERE id = 0) IS NULL
        OR d.takenAt <= (SELECT completeThrough FROM timeline_window WHERE id = 0))
    AND ((SELECT cursor FROM timeline_cursor WHERE id = 0) IS NULL
        OR d.takenAt >= COALESCE((SELECT MIN(takenAt) FROM photos), ''))
    """

/** The server row of an upload still in flight exists from `POST /uploads` on, before its
 * thumbnails do. The device row stands for it until the upload is done. */
private const val NOT_IN_FLIGHT =
    """
    photoId NOT IN (
        SELECT q.photoId FROM device_photos d JOIN upload_queue q ON q.localUri = d.localUri
        WHERE q.photoId IS NOT NULL AND q.state IN $ACTIVE_STATES
    )
    """

/** The `photos` queries mirror [PhotoDao]'s keyset ones (same order, same inclusive and
 * exclusive keys) minus in-flight uploads; the mediator keeps using [PhotoDao]'s. */
@Dao
interface DevicePhotoDao {
    @Query("SELECT * FROM device_photos")
    suspend fun getAll(): List<DevicePhotoEntity>

    /** Rows the server's histogram doesn't count yet (give or take one in flight). */
    @Query(
        """
        SELECT * FROM device_photos d WHERE NOT EXISTS (
            SELECT 1 FROM upload_queue q WHERE q.localUri = d.localUri AND q.state IN ('DONE', 'FAILED')
        ) ORDER BY takenAt DESC, photoId DESC
        """,
    )
    fun observePending(): Flow<List<DevicePhotoEntity>>

    /** The newest of [observePending]'s rows: where "back to the present" starts. */
    @Query(
        """
        SELECT * FROM device_photos d WHERE NOT EXISTS (
            SELECT 1 FROM upload_queue q WHERE q.localUri = d.localUri AND q.state IN ('DONE', 'FAILED')
        ) ORDER BY takenAt DESC, photoId DESC LIMIT 1
        """,
    )
    suspend fun newestPending(): DevicePhotoEntity?

    /** Not `@Upsert` — see the note on `PhotoDao.upsertOne`. */
    @Query(
        """
        INSERT INTO device_photos (photoId, localUri, takenAt, tzOffsetMin, mime, width, height)
        VALUES (:photoId, :localUri, :takenAt, :tzOffsetMin, :mime, :width, :height)
        ON CONFLICT(photoId) DO UPDATE SET
            takenAt = excluded.takenAt,
            tzOffsetMin = excluded.tzOffsetMin,
            mime = excluded.mime,
            width = excluded.width,
            height = excluded.height
        """,
    )
    suspend fun upsertOne(
        photoId: String,
        localUri: String,
        takenAt: String,
        tzOffsetMin: Int,
        mime: String,
        width: Int,
        height: Int,
    )

    @Query("DELETE FROM device_photos WHERE localUri = :localUri")
    suspend fun deleteByLocalUri(localUri: String)

    @Transaction
    suspend fun apply(
        upserts: List<DevicePhotoEntity>,
        deletedUris: List<String>,
    ) {
        deletedUris.forEach { deleteByLocalUri(it) }
        upserts.forEach { upsertOne(it.photoId, it.localUri, it.takenAt, it.tzOffsetMin, it.mime, it.width, it.height) }
    }

    /** The detail pager's halves of the merged timeline ([observeVisible] and
     * [observePhotosNotInFlight]): same rows as the grid's pages, all of them, live. */
    @Query("SELECT d.* FROM device_photos d WHERE $VISIBLE ORDER BY d.takenAt DESC, d.photoId DESC")
    fun observeVisible(): Flow<List<DevicePhotoEntity>>

    @Query("SELECT * FROM photos WHERE $NOT_IN_FLIGHT ORDER BY takenAt DESC, photoId DESC")
    fun observePhotosNotInFlight(): Flow<List<PhotoEntity>>

    @Query("SELECT d.* FROM device_photos d WHERE $VISIBLE ORDER BY d.takenAt DESC, d.photoId DESC LIMIT :limit")
    suspend fun devicePageFromStart(limit: Int): List<DevicePhotoEntity>

    @Query(
        "SELECT d.* FROM device_photos d WHERE (d.takenAt < :takenAt OR (d.takenAt = :takenAt AND d.photoId <= :photoId)) " +
            "AND $VISIBLE ORDER BY d.takenAt DESC, d.photoId DESC LIMIT :limit",
    )
    suspend fun devicePageFromKey(
        takenAt: String,
        photoId: String,
        limit: Int,
    ): List<DevicePhotoEntity>

    @Query(
        "SELECT d.* FROM device_photos d WHERE (d.takenAt < :takenAt OR (d.takenAt = :takenAt AND d.photoId < :photoId)) " +
            "AND $VISIBLE ORDER BY d.takenAt DESC, d.photoId DESC LIMIT :limit",
    )
    suspend fun devicePageAfter(
        takenAt: String,
        photoId: String,
        limit: Int,
    ): List<DevicePhotoEntity>

    /** Nearest first (ascending): the caller re-sorts. */
    @Query(
        "SELECT d.* FROM device_photos d WHERE (d.takenAt > :takenAt OR (d.takenAt = :takenAt AND d.photoId > :photoId)) " +
            "AND $VISIBLE ORDER BY d.takenAt ASC, d.photoId ASC LIMIT :limit",
    )
    suspend fun devicePageBefore(
        takenAt: String,
        photoId: String,
        limit: Int,
    ): List<DevicePhotoEntity>

    @Query("SELECT * FROM photos WHERE $NOT_IN_FLIGHT ORDER BY takenAt DESC, photoId DESC LIMIT :limit")
    suspend fun photoPageFromStart(limit: Int): List<PhotoEntity>

    @Query(
        "SELECT * FROM photos WHERE (takenAt < :takenAt OR (takenAt = :takenAt AND photoId <= :photoId)) " +
            "AND $NOT_IN_FLIGHT ORDER BY takenAt DESC, photoId DESC LIMIT :limit",
    )
    suspend fun photoPageFromKey(
        takenAt: String,
        photoId: String,
        limit: Int,
    ): List<PhotoEntity>

    @Query(
        "SELECT * FROM photos WHERE (takenAt < :takenAt OR (takenAt = :takenAt AND photoId < :photoId)) " +
            "AND $NOT_IN_FLIGHT ORDER BY takenAt DESC, photoId DESC LIMIT :limit",
    )
    suspend fun photoPageAfter(
        takenAt: String,
        photoId: String,
        limit: Int,
    ): List<PhotoEntity>

    /** Nearest first (ascending): the caller re-sorts. */
    @Query(
        "SELECT * FROM photos WHERE (takenAt > :takenAt OR (takenAt = :takenAt AND photoId > :photoId)) " +
            "AND $NOT_IN_FLIGHT ORDER BY takenAt ASC, photoId ASC LIMIT :limit",
    )
    suspend fun photoPageBefore(
        takenAt: String,
        photoId: String,
        limit: Int,
    ): List<PhotoEntity>
}

package fr.enry.archivist.data.local.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * One row of `GET /notes` (design.md "Notes (query 17)"), **as the server sent it**: the
 * note is still ciphertext. The decrypted, folded text lives only in memory
 * ([fr.enry.archivist.data.repo.NoteRepository.index]), rebuilt from these rows while the
 * master key is unlocked (notes plan N2), so the search path never writes a plaintext note
 * to disk.
 */
@Entity(tableName = "note_rows")
data class NoteRowEntity(
    @PrimaryKey val photoId: String,
    val takenAt: String,
    val tzOffsetMin: Int,
    val enc: String,
    val iv: String,
    val encDek: String,
    val encKeyId: String,
)

/** The `ETag` the cached [NoteRowEntity] set arrived with (`"nt-<version>"`), replayed as
 * `If-None-Match`. One row. */
@Entity(tableName = "note_sync")
data class NoteSyncEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val etag: String?,
) {
    companion object {
        const val SINGLETON_ID = 0
    }
}

@Dao
interface NoteDao {
    @Query("SELECT * FROM note_rows")
    fun observeRows(): Flow<List<NoteRowEntity>>

    @Query("SELECT * FROM note_rows")
    suspend fun rows(): List<NoteRowEntity>

    @Query("SELECT etag FROM note_sync WHERE id = 0")
    suspend fun etag(): String?

    @Query("DELETE FROM note_rows")
    suspend fun clearRows()

    @Upsert
    suspend fun upsertRows(rows: List<NoteRowEntity>)

    @Query("DELETE FROM note_rows WHERE photoId = :photoId")
    suspend fun deleteRow(photoId: String)

    /** `ON CONFLICT DO UPDATE`, not `@Upsert` — see [HistogramDao.setOne]. */
    @Query("INSERT INTO note_sync (id, etag) VALUES (0, :etag) ON CONFLICT(id) DO UPDATE SET etag = excluded.etag")
    suspend fun setEtag(etag: String?)

    /** Replaces every row with a fresh `GET /notes` walk, and records its `ETag`. */
    @Transaction
    suspend fun replaceAll(
        rows: List<NoteRowEntity>,
        etag: String?,
    ) {
        clearRows()
        upsertRows(rows)
        setEtag(etag)
    }
}

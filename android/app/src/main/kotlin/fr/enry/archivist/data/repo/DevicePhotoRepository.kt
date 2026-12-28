package fr.enry.archivist.data.repo

import android.util.Log
import fr.enry.archivist.data.local.db.AppDatabase
import fr.enry.archivist.data.local.db.DevicePhotoEntity
import fr.enry.archivist.data.local.db.FolderSelectionEntity
import fr.enry.archivist.data.local.db.UploadState
import fr.enry.archivist.data.local.db.devicePhotoId
import fr.enry.archivist.sync.DeviceMediaFile
import fr.enry.archivist.sync.MediaStoreSource
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** How many unfinished uploads a refresh looks up in MediaStore, newest first. */
private const val ACTIVE_LOOKUP_LIMIT = 500

/**
 * Keeps `device_photos` matching what's on the phone and not archived yet, so new photos
 * show in the timeline at once (android.md, "Photos not uploaded yet").
 *
 * Separate from [fr.enry.archivist.sync.Scanner] on purpose: this only lists MediaStore
 * rows, so it can run on every app start whatever the network, battery, pause setting or
 * lock state. It decides nothing about uploading.
 */
@Singleton
class DevicePhotoRepository
    @Inject
    constructor(
        private val db: AppDatabase,
        private val mediaStoreSource: MediaStoreSource,
    ) {
        private val dao = db.devicePhotoDao()
        private val mutex = Mutex()

        /** Emits now, then whenever a [refresh] could change something: a file was queued,
         * finished, failed or cancelled, or the folder selection changed. */
        fun changes(): Flow<Any> =
            combine(
                db.uploadQueueDao().observeStateCounts().distinctUntilChanged(),
                db.folderSelectionDao().observeAll().distinctUntilChanged(),
            ) { counts, folders -> counts to folders }

        /** Not-yet-archived photos, for the rail's counts and range. */
        fun pending(): Flow<List<DevicePhotoEntity>> = dao.observePending().distinctUntilChanged()

        /** Writes only differences, so an unchanged phone never restarts the pager. Never
         * throws: on failure the rows stay as they were until the next refresh. */
        suspend fun refresh() {
            try {
                withContext(Dispatchers.IO) { mutex.withLock { refreshLocked() } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("DevicePhotoRepository", "couldn't refresh device photos", e)
            }
        }

        private suspend fun refreshLocked() {
            val folders = db.folderSelectionDao().observeAll().first().associateBy { it.folderUri }
            val existing = dao.getAll().associateBy { it.localUri }

            val found = LinkedHashMap<String, DeviceMediaFile>()
            for (folder in folders.values.filter { it.enabled }) {
                val cutoff = maxOf(folder.addedAtEpochSec(), folder.skipBeforeEpochSec ?: 0L)
                mediaStoreSource.listFiles(folder.folderUri, arrivedAfterEpochSec = cutoff).forEach { found[it.contentUri] = it }
            }
            // Files a scan has already been past (queued while the app was closed, say),
            // and rows shown now, which may have been deleted from the phone since.
            val known = existing.keys + db.uploadQueueDao().getNewestActiveUris(ACTIVE_LOOKUP_LIMIT)
            mediaStoreSource.filesByUri((known - found.keys).toList()).forEach { found[it.contentUri] = it }

            val wanted =
                found.values
                    .filter { file -> folders[file.bucketId]?.let { isWanted(file, it, file.contentUri in existing) } == true }
                    .map { it.toEntity() }
                    .associateBy { it.localUri }
            val upserts = wanted.values.filter { existing[it.localUri] != it }
            val deleted = (existing.keys - wanted.keys).toList()
            if (upserts.isNotEmpty() || deleted.isNotEmpty()) dao.apply(upserts, deleted)
        }

        private suspend fun isWanted(
            file: DeviceMediaFile,
            folder: FolderSelectionEntity,
            alreadyShown: Boolean,
        ): Boolean {
            // What was in the folder before it was selected is a backlog, not new photos.
            // On a reinstall most of it is archived already, and nothing here has a hash
            // to tell with: it would all show twice.
            if (file.dateAdded <= folder.addedAtEpochSec()) return false
            val queued = db.uploadQueueDao().getByLocalUri(file.contentUri)
            return when (queued?.state) {
                // Same rule as Scanner: what a complete scan went past and didn't keep was
                // cancelled, or is a copy of something else.
                null -> folder.enabled && file.arrivedAt > (folder.skipBeforeEpochSec ?: -1L)
                UploadState.FAILED -> false
                // Kept only until PhotoRepository.syncFinishedUploads has its server row.
                UploadState.DONE -> alreadyShown && queued.photoId != null
                else -> true
            }
        }
    }

private fun FolderSelectionEntity.addedAtEpochSec(): Long = Instant.parse(addedAt).epochSecond

/** MediaStore's own idea of the capture time, in the phone's timezone. The uploaded photo
 * gets the real one, from EXIF, so a row can move slightly when it's replaced. */
private fun DeviceMediaFile.toEntity(): DevicePhotoEntity {
    val taken = dateTakenMs?.takeIf { it > 0 }?.let(Instant::ofEpochMilli) ?: Instant.ofEpochSecond(dateModified)
    return DevicePhotoEntity(
        photoId = devicePhotoId(contentUri),
        localUri = contentUri,
        takenAt = ISO_MILLIS_UTC.format(taken),
        tzOffsetMin = ZoneId.systemDefault().rules.getOffset(taken).totalSeconds / 60,
        mime = mime ?: "application/octet-stream",
        width = width,
        height = height,
    )
}

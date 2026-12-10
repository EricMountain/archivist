package fr.enry.archivist.share

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import fr.enry.archivist.crypto.ImageLockedException
import fr.enry.archivist.data.local.db.UploadQueueDao
import fr.enry.archivist.data.repo.MasterKeyHolder
import fr.enry.archivist.data.repo.OriginalDownloader
import fr.enry.archivist.data.repo.PhotoDetail
import fr.enry.archivist.data.repo.PhotoDetailRepository
import fr.enry.archivist.data.repo.RenditionSummary
import fr.enry.archivist.domain.Ulid
import fr.enry.archivist.sync.LocationStripper
import fr.enry.archivist.sync.MediaStoreSource
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import retrofit2.HttpException

/** One thing to share: a photo's primary rendition, or (from the detail screen's rendition
 * list) one named rendition. */
data class ShareRequest(val photoId: String, val renditionId: String? = null)

/** A photo whose detail was fetched and whose file is ready to prepare. */
data class ShareCandidate(
    val photoId: String,
    val encDek: String,
    val rendition: RenditionSummary,
    /** What the receiver sees: the rendition's own file name, made safe. */
    val fileName: String,
) {
    val canStripLocation: Boolean get() = canStripLocation(rendition.mime)
}

data class ShareFailure(val photoId: String, val message: String)

/** What the sheet shows before anything is downloaded. */
data class ShareInspection(
    val candidates: List<ShareCandidate>,
    val failures: List<ShareFailure>,
) {
    val totalBytes: Long get() = candidates.sumOf { it.rendition.plainBytes }
}

/** Coarse progress: advances as each file finishes. */
data class ShareProgress(val filesDone: Int, val filesTotal: Int, val bytesDone: Long, val bytesTotal: Long)

data class SharedFile(val file: File, val mime: String, val displayName: String)

sealed interface PrepareResult {
    /** [files] in the order requested; [failures] for the photos that couldn't be prepared. */
    data class Prepared(val batchDir: File, val files: List<SharedFile>, val failures: List<ShareFailure>) : PrepareResult

    data class NotEnoughSpace(val neededBytes: Long) : PrepareResult
}

/** What the share sheet needs from [ShareRepository]; a fake in the view model's tests. */
interface SharePreparer {
    suspend fun inspect(requests: List<ShareRequest>): ShareInspection

    suspend fun prepare(
        candidates: List<ShareCandidate>,
        removeLocation: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        onProgress: (ShareProgress) -> Unit = {},
    ): PrepareResult
}

/** Fetches one photo's detail; [PhotoDetailRepository] in the app, a fake in tests. */
fun interface PhotoDetailSource {
    suspend fun fetchDetail(photoId: String): PhotoDetail
}

/** Strips location from the app's own copy of a file; false when the MIME has no stripper. */
fun interface InPlaceLocationStripper {
    suspend fun stripInPlace(
        file: File,
        mime: String,
    ): Boolean
}

/** The plaintext share batches on disk, for the sweep and the sign-out wipe. */
interface SharedFilesCache {
    /** Deletes batches older than [SHARE_BATCH_TTL_MS]. */
    suspend fun sweep(nowMs: Long = System.currentTimeMillis())

    /** Deletes every batch. */
    suspend fun wipe()
}

/**
 * Share-originals plan step 2 (android.md "Sharing originals"). Turns photo ids into
 * plaintext files in `cacheDir/share/<batch ULID>/<n>/<name>`, for the `FileProvider` to
 * hand to the app the user picks. Two phases, matching the sheet: [inspect] fetches the
 * details (for the size and the files that can't lose their location), [prepare] makes
 * the files: copied from MediaStore when the phone still holds the identical original,
 * else downloaded and decrypted, then location-stripped if asked and possible.
 */
@Singleton
class ShareRepository
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val details: PhotoDetailSource,
        private val downloader: OriginalDownloader,
        private val uploadQueueDao: UploadQueueDao,
        private val mediaStoreSource: MediaStoreSource,
        private val stripper: InPlaceLocationStripper,
        private val masterKeyHolder: MasterKeyHolder,
    ) : SharedFilesCache, SharePreparer {
        private val root: File get() = File(context.cacheDir, SHARE_DIR)

        /** Serialises the sweep and the wipe against a batch being created. */
        private val dirLock = Mutex()

        override suspend fun inspect(requests: List<ShareRequest>): ShareInspection =
            coroutineScope {
                val permits = Semaphore(CONCURRENCY)
                val results =
                    requests.map { req ->
                        async {
                            permits.withPermit {
                                try {
                                    val detail = details.fetchDetail(req.photoId)
                                    val rendition =
                                        if (req.renditionId != null) {
                                            detail.renditions.find { it.renditionId == req.renditionId }
                                        } else {
                                            sharedRendition(detail)
                                        }
                                    if (rendition == null) {
                                        Result.failure(ShareError(ShareFailure(req.photoId, "nothing to share")))
                                    } else {
                                        val name = safeShareFileName(rendition.path.substringAfterLast('/'), rendition.ext)
                                        Result.success(ShareCandidate(detail.photoId, detail.encDek, rendition, name))
                                    }
                                } catch (e: IOException) {
                                    Result.failure(ShareError(ShareFailure(req.photoId, e.message ?: "network error")))
                                } catch (e: HttpException) {
                                    Result.failure(ShareError(ShareFailure(req.photoId, "HTTP ${e.code()}")))
                                }
                            }
                        }
                    }.awaitAll()
                ShareInspection(
                    candidates = results.mapNotNull { it.getOrNull() },
                    failures = results.mapNotNull { (it.exceptionOrNull() as? ShareError)?.failure },
                )
            }

        /**
         * Makes the files for [candidates] in a new batch. Fails with [ImageLockedException]
         * before touching anything when the master key isn't in memory. Cancelling deletes
         * the batch. [onProgress] is called once at the start and after each file.
         */
        override suspend fun prepare(
            candidates: List<ShareCandidate>,
            removeLocation: Boolean,
            nowMs: Long,
            onProgress: (ShareProgress) -> Unit,
        ): PrepareResult {
            if (masterKeyHolder.current.value == null) throw ImageLockedException()
            sweep(nowMs)
            val total = candidates.sumOf { it.rendition.plainBytes }
            val batchDir =
                dirLock.withLock {
                    withContext(Dispatchers.IO) {
                        root.mkdirs()
                        if (!hasRoomFor(total, root.usableSpace)) return@withContext null
                        File(root, Ulid.generate(nowMs)).also { it.mkdirs() }
                    }
                } ?: return PrepareResult.NotEnoughSpace(total)

            val paths = batchLayout(candidates.map { it.fileName })
            val progressLock = Mutex()
            var filesDone = 0
            var bytesDone = 0L
            onProgress(ShareProgress(0, candidates.size, 0, total))

            try {
                val results =
                    coroutineScope {
                        val permits = Semaphore(CONCURRENCY)
                        candidates.mapIndexed { i, c ->
                            async {
                                val outcome =
                                    permits.withPermit {
                                        val target = File(batchDir, paths[i])
                                        try {
                                            prepareOne(c, target, removeLocation)
                                            Result.success(SharedFile(target, c.rendition.mime, c.fileName))
                                        } catch (e: ImageLockedException) {
                                            throw e
                                        } catch (e: IOException) {
                                            target.delete()
                                            Result.failure(ShareError(ShareFailure(c.photoId, e.message ?: "couldn't prepare")))
                                        } catch (e: HttpException) {
                                            target.delete()
                                            Result.failure(ShareError(ShareFailure(c.photoId, "HTTP ${e.code()}")))
                                        } catch (e: java.security.GeneralSecurityException) {
                                            target.delete()
                                            Result.failure(ShareError(ShareFailure(c.photoId, "couldn't decrypt")))
                                        }
                                    }
                                progressLock.withLock {
                                    filesDone++
                                    bytesDone += c.rendition.plainBytes
                                    onProgress(ShareProgress(filesDone, candidates.size, bytesDone, total))
                                }
                                outcome
                            }
                        }.awaitAll()
                    }
                return PrepareResult.Prepared(
                    batchDir = batchDir,
                    files = results.mapNotNull { it.getOrNull() },
                    failures = results.mapNotNull { (it.exceptionOrNull() as? ShareError)?.failure },
                )
            } catch (e: CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { batchDir.deleteRecursively() }
                throw e
            } catch (e: ImageLockedException) {
                // The key went away mid-batch (sign-out from another screen): nothing half-made stays.
                withContext(Dispatchers.IO) { batchDir.deleteRecursively() }
                throw e
            }
        }

        private suspend fun prepareOne(
            c: ShareCandidate,
            target: File,
            removeLocation: Boolean,
        ) {
            withContext(Dispatchers.IO) { target.parentFile?.mkdirs() }
            val row = uploadQueueDao.getByPhotoId(c.photoId).find { it.renditionId == c.rendition.renditionId }
            val local = row?.let { mediaStoreSource.fileInfo(it.localUri) }
            if (row != null && localFastPathApplies(row, c.rendition, local)) {
                withContext(Dispatchers.IO) {
                    mediaStoreSource.openInputStream(row.localUri).use { input ->
                        target.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                    }
                }
                if (target.length() != c.rendition.plainBytes) {
                    // Changed between the MediaStore look-up and the copy: download instead.
                    downloader.downloadOriginalToFile(c.photoId, c.encDek, c.rendition, target)
                }
            } else {
                downloader.downloadOriginalToFile(c.photoId, c.encDek, c.rendition, target)
            }
            if (removeLocation && c.canStripLocation) {
                try {
                    stripper.stripInPlace(target, c.rendition.mime)
                } catch (e: RuntimeException) {
                    // A file the stripper can't parse must not go out with its location
                    // when the user asked for it removed.
                    throw IOException("couldn't remove the location", e)
                }
            }
        }

        override suspend fun sweep(nowMs: Long) {
            dirLock.withLock {
                withContext(Dispatchers.IO) {
                    val names = root.list()?.toList() ?: return@withContext
                    expiredBatches(names, nowMs).forEach { File(root, it).deleteRecursively() }
                }
            }
        }

        override suspend fun wipe() {
            dirLock.withLock { withContext(Dispatchers.IO) { root.deleteRecursively() } }
        }

        private class ShareError(val failure: ShareFailure) : Exception(failure.message)

        companion object {
            /** Under `cacheDir`; `res/xml/share_paths.xml` exposes exactly this directory. */
            const val SHARE_DIR = "share"

            /** Photos fetched or prepared at once. */
            const val CONCURRENCY = 3
        }
    }

@Module
@InstallIn(SingletonComponent::class)
abstract class ShareModule {
    @Binds
    abstract fun bindPhotoDetailSource(impl: PhotoDetailRepository): PhotoDetailSource

    @Binds
    abstract fun bindInPlaceLocationStripper(impl: LocationStripper): InPlaceLocationStripper

    @Binds
    abstract fun bindSharedFilesCache(impl: ShareRepository): SharedFilesCache

    @Binds
    abstract fun bindSharePreparer(impl: ShareRepository): SharePreparer
}

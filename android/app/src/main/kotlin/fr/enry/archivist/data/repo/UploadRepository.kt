package fr.enry.archivist.data.repo

import fr.enry.archivist.crypto.Aad
import fr.enry.archivist.crypto.EnvelopeCrypto
import fr.enry.archivist.crypto.MasterKey
import fr.enry.archivist.crypto.ObjectRef
import fr.enry.archivist.crypto.StreamingCipher
import fr.enry.archivist.crypto.WholeObjectCipher
import fr.enry.archivist.data.local.EnrolmentStore
import fr.enry.archivist.data.local.InstanceStore
import fr.enry.archivist.data.local.StoredInstance
import fr.enry.archivist.data.local.db.LocalTombstoneDao
import fr.enry.archivist.data.local.db.LocalTombstoneEntity
import fr.enry.archivist.data.local.db.UploadQueueDao
import fr.enry.archivist.data.local.db.UploadQueueEntity
import fr.enry.archivist.data.local.db.UploadState
import fr.enry.archivist.data.remote.ArchivistApi
import fr.enry.archivist.data.remote.ArchivistApiFactory
import fr.enry.archivist.data.remote.PlaceDto
import fr.enry.archivist.data.remote.PostUploadRequest
import fr.enry.archivist.data.remote.PostUploadResponse
import fr.enry.archivist.data.remote.ThumbDescriptorDto
import fr.enry.archivist.data.remote.TransactionConflictRetry
import fr.enry.archivist.domain.ExifBlob
import fr.enry.archivist.domain.ExifData
import fr.enry.archivist.domain.ExifExtractor
import fr.enry.archivist.domain.Iso6709
import fr.enry.archivist.domain.Timestamps
import fr.enry.archivist.domain.Ulid
import fr.enry.archivist.sync.LocationStripper
import fr.enry.archivist.sync.MediaStoreSource
import fr.enry.archivist.sync.PreviewClip
import fr.enry.archivist.sync.PreviewGenerator
import fr.enry.archivist.sync.Thumbnailer
import fr.enry.archivist.sync.VideoLocationReader
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink

/** What [UploadRepository.uploadOne] did, mapped onto WorkManager's `Result` by
 * [fr.enry.archivist.sync.UploadWorker] — kept as its own type rather than `Result<T>`/
 * `WorkManager.Result` directly so the repository stays testable without a WorkManager
 * dependency. */
sealed interface UploadOutcome {
    data object Success : UploadOutcome

    /** Network error, a `5xx`, or anything else that might resolve itself — retry with
     * backoff, per plan step 2.10's "distinguish permanent failures... from transient
     * ones". */
    data object Retry : UploadOutcome

    /** Same retry-with-backoff semantics as [Retry], kept as its own case specifically
     * so [fr.enry.archivist.sync.UploadWorker] can tell "no master key" apart from an
     * ordinary transient failure and (per the user's "Sync" setting) surface a
     * low-priority notification asking them to open the app — a queue stuck on this
     * outcome will otherwise just retry-and-fail silently forever, since nothing in the
     * background can re-derive the key on its own (see `MasterKeyHolder`'s own doc). */
    data object NeedsUnlock : UploadOutcome

    data class PermanentFailure(val message: String) : UploadOutcome
}

/** 32 MiB — crypto-format.md's own default threshold, "pure client policy" recorded
 * per-object via `encChunkSize`, so retuning this later never invalidates anything
 * already uploaded. */
private const val STREAMING_THRESHOLD_BYTES = 33_554_432L
private const val STREAMING_CHUNK_SIZE = 1_048_576L

/**
 * Plan step 2.10: "extract metadata → thumbnails → `POST /uploads` → stream-encrypt and
 * PUT → mark done" for exactly one [UploadQueueEntity] row — [fr.enry.archivist.sync.UploadWorker]
 * is the WorkManager wrapper that calls [uploadOne] once per file.
 *
 * **Why the crypto is generated *before* the metadata POST, not after, despite the
 * plan text's ordering.** `crypto-format.md`'s AAD embeds `photoId`, and thumbnails/
 * EXIF have to be encrypted (to fill the POST body's `exifEnc`/`thumbs[*].iv`) before
 * the call that would otherwise mint one — so this class always generates its own
 * candidate `photoId`/DEK first. `created`/`resumed` on the response then say whether
 * that candidate survived:
 * - `created`: a brand-new asset, using this device's candidate exactly as generated —
 *   everything already encrypted is valid, PUT it all.
 * - `resumed`: this device's own asset, already committed by an earlier attempt that
 *   died before its bytes arrived (a process kill, lost connectivity — exactly what
 *   this step's "Done when" tests). The candidate DEK is discarded for the *real* one
 *   (`encDek`/`encKeyId`), and the rendition's `encIv`/`encChunkSize` are reused
 *   bit-for-bit from the response rather than regenerated, since they were already
 *   fixed by whichever attempt actually committed. Thumbnails are re-encrypted under
 *   the real DEK and re-uploaded — safe, because the server re-records `#META.thumbs`
 *   to match on every `resumed` response.
 * - neither: attached to a *different*, already-existing asset (e.g. a RAW+JPEG
 *   stem match). The candidate is entirely wrong (bound to a photoId/DEK this asset
 *   never used) and discarded; only the original rendition is re-encrypted under the
 *   real DEK and PUT. Thumbnails are only re-encrypted and re-uploaded when the
 *   response's `becomesPrimary` is true — that's the one case `uploads.ts`'s
 *   `attachAndRespond` also persists `#META.thumbs` to match, e.g. a JPEG attaching
 *   after its RAW sibling already created the asset (raw formats this client can't
 *   decode create an asset with no thumbnails at all otherwise, permanently). When
 *   `becomesPrimary` is false, these thumbs are encrypted under a *different*,
 *   still-correctly-referenced rendition's descriptors, and PUTting them would
 *   silently overwrite what `#META.thumbs` actually points at — so they're skipped.
 *
 * See "Resuming an interrupted upload" and "Why the client gets to propose a photoId"
 * in design.md for the server-side half of this.
 */
@Singleton
class UploadRepository
    @Inject
    constructor(
        private val uploadQueueDao: UploadQueueDao,
        private val localTombstoneDao: LocalTombstoneDao,
        private val mediaStoreSource: MediaStoreSource,
        private val thumbnailer: Thumbnailer,
        private val previewGenerator: PreviewGenerator,
        private val instanceStore: InstanceStore,
        private val archivistApiFactory: ArchivistApiFactory,
        private val enrolmentStore: EnrolmentStore,
        private val masterKeyHolder: MasterKeyHolder,
        private val deviceRepository: DeviceRepository,
        private val ownerSettingsRepository: OwnerSettingsRepository,
        private val locationStripper: LocationStripper,
        private val baseOkHttpClient: OkHttpClient,
        private val uploadEvents: UploadEvents,
        private val videoLocationReader: VideoLocationReader,
        private val placeGeocoder: PlaceGeocoder,
    ) {
        /** The current master key version (`mk-<n>`) rarely changes (only on
         * rotation, which nothing in this app triggers yet) — cached for the life of
         * the process rather than fetched via `GET /keys` before every single file. */
        @Volatile
        private var cachedMasterKeyVer: String? = null

        /** Streaming a large file's ciphertext can run well past the base client's
         * short timeouts (`NetworkModule`'s 10s connect/read is sized for small JSON
         * calls) — no fixed cap here instead, since a slow-but-alive connection
         * shouldn't be treated as failed just because a video takes a while. */
        private val putClient: OkHttpClient by lazy {
            baseOkHttpClient.newBuilder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(0, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .build()
        }

        suspend fun uploadOne(queueId: Long): UploadOutcome {
            var row = uploadQueueDao.getById(queueId) ?: return UploadOutcome.Success
            if (row.state == UploadState.DONE) return UploadOutcome.Success

            val contentHash = row.contentHash ?: return failPermanently(row, "no content hash recorded")
            val plainBytes = row.plainBytes ?: return failPermanently(row, "no file size recorded")

            val masterKey = masterKeyHolder.current.value ?: return UploadOutcome.NeedsUnlock
            val instance = instanceStore.current.first() ?: return UploadOutcome.Retry
            val api = apiFor(instance)
            val apiBase = instance.document.apiBase

            var strippedFile: File? = null
            return try {
                row = persist(row.copy(state = UploadState.EXTRACTING))

                val mime = ExifExtractor.mimeFromDisplayName(row.displayName) ?: "application/octet-stream"
                // Plan step 2.18: strip before extraction, not after — so the offset
                // ladder's GPS-delta rung and exifEnc's gpsDateTimeUtc field are both
                // naturally absent when this is on, never produced rather than
                // filtered out afterward. See "Stripping location on upload" in
                // design.md.
                val stripLocation = ownerSettingsRepository.stripLocationOnUpload().getOrDefault(false)
                if (stripLocation) {
                    strippedFile = locationStripper.strip(row.localUri, mime)
                }

                val exif =
                    withLocation(
                        exif =
                            withContext(Dispatchers.IO) {
                                effectiveInputStream(strippedFile, row.localUri).use { ExifExtractor.extract(it) }
                            },
                        mime = mime,
                        localUri = row.localUri,
                        strippedFile = strippedFile,
                        stripLocation = stripLocation,
                    )
                // Geolocation plan step 5: geocoded on the device, from whatever
                // coordinates survived the strip above. No coordinates, no place.
                val place = exif.location?.let { geocode(it.lat, it.lon) }
                val fileMtime = row.fileMtimeEpochSec?.let(Instant::ofEpochSecond) ?: Instant.now()
                val deviceKey =
                    ExifExtractor.deviceKey(exif.cameraMake, exif.cameraModel, exif.cameraSerial).takeUnless { it == "-|-|-" }
                // Plan step 2.14: the real per-camera default from Settings > Devices
                // (local cache, no network round trip here) — see DeviceRepository's
                // own doc for what this used before that setting existed (this
                // device's own current system timezone, which design.md's ladder
                // never actually specifies as a rung and which isn't "the device" the
                // ladder means at all).
                val deviceOffsetMin = deviceKey?.let { deviceRepository.tzOffsetMinFor(it) }
                val resolved =
                    Timestamps.resolve(exif = exif, fileMtime = fileMtime, deviceDefaultOffsetMin = deviceOffsetMin)
                val (takenAt, takenAtSrc, tzOffsetMin, tzSrc) =
                    if (resolved != null) {
                        TimestampFields(resolved.takenAt.toString(), resolved.takenAtSrc.wireValue, resolved.tzOffsetMin, resolved.tzSrc.wireValue)
                    } else {
                        // Neither client-side rung produced anything plausible.
                        // design.md's ladder has server-side rungs (s3-mtime/upload)
                        // for exactly this, but uploads.ts doesn't yet accept an
                        // omitted takenAt to fall through to them — send "upload"
                        // (now) directly rather than blocking on a backend change
                        // this step doesn't otherwise need.
                        TimestampFields(nowIso(), "upload", 0, "assumed-utc")
                    }

                row =
                    persist(
                        row.copy(
                            state = UploadState.THUMBNAILING,
                            mime = mime,
                            width = exif.widthPx,
                            height = exif.heightPx,
                            takenAt = takenAt,
                            tzOffsetMin = tzOffsetMin,
                            takenAtSrc = takenAtSrc,
                            tzSrc = tzSrc,
                        ),
                    )

                val thumbnails = thumbnailer.generate(row.localUri, mime)
                // The video preview clip (design.md, "Video preview clip"): strictly
                // best-effort -- a video whose preview couldn't be produced still
                // uploads, with its stills and no `preview` descriptor.
                val previewClip = if (mime.startsWith("video/")) generatePreviewOrNull(row.localUri) else null
                // A source no wider/taller than the largest rung comes back at its own
                // real size (Thumbnailer never upscales) — a reasonable stand-in for
                // the original's own dimensions when EXIF had none. When the source
                // *exceeds* the largest rung and EXIF also had nothing, this
                // under-reports — a known, narrow gap, not silently assumed correct;
                // see this step's STATUS.md note.
                val largest = thumbnails.maxByOrNull { it.longestEdge }
                val width = exif.widthPx ?: largest?.width ?: 1
                val height = exif.heightPx ?: largest?.height ?: 1

                row = persist(row.copy(state = UploadState.UPLOADING, width = width, height = height))

                val masterKeyVer = currentMasterKeyVer(api, apiBase, instance) ?: return UploadOutcome.Retry

                val candidatePhotoId = Ulid.generate()
                val candidateDek = EnvelopeCrypto.generateDek()
                val chunkSize = if (plainBytes > STREAMING_THRESHOLD_BYTES) STREAMING_CHUNK_SIZE else 0L
                val candidateIv = if (chunkSize == 0L) EnvelopeCrypto.generateIv() else null

                val encryptedExif = ExifBlob.from(exif)?.let { ExifCrypto.encrypt(candidateDek, candidatePhotoId, it) }

                val encryptedThumbs =
                    thumbnails.map { t ->
                        val iv = EnvelopeCrypto.generateIv()
                        val ciphertext =
                            WholeObjectCipher.encrypt(
                                candidateDek,
                                iv,
                                Aad.of(candidatePhotoId, ObjectRef.Thumbnail(t.longestEdge)),
                                t.bytes,
                            )
                        EncryptedThumb(t.longestEdge, plaintext = t.bytes, iv = iv, ciphertext = ciphertext)
                    }

                val encryptedPreview =
                    previewClip?.let { clip ->
                        val iv = EnvelopeCrypto.generateIv()
                        EncryptedPreview(
                            plaintext = clip.bytes,
                            iv = iv,
                            ciphertext =
                                WholeObjectCipher.encrypt(candidateDek, iv, Aad.of(candidatePhotoId, ObjectRef.Preview), clip.bytes),
                        )
                    }

                val request =
                    PostUploadRequest(
                        path = "${row.folderUri}/${row.displayName}",
                        plainBytes = plainBytes,
                        bytes = ciphertextLength(plainBytes, chunkSize),
                        mime = mime,
                        width = width,
                        height = height,
                        contentHash = contentHash,
                        takenAt = takenAt,
                        takenAtSrc = takenAtSrc,
                        tzOffsetMin = tzOffsetMin,
                        tzSrc = tzSrc,
                        deviceKey = deviceKey,
                        exifEnc = encryptedExif?.ciphertext?.let(::encode),
                        exifIv = encryptedExif?.iv?.let(::encode),
                        encDek = encode(masterKey.wrapDek(candidateDek)),
                        encKeyId = masterKeyVer,
                        encIv = candidateIv?.let(::encode),
                        encChunkSize = chunkSize,
                        thumbs =
                            encryptedThumbs.associate {
                                it.size.toString() to ThumbDescriptorDto(it.ciphertext.size.toLong(), encode(it.iv))
                            }.ifEmpty { null },
                        preview = encryptedPreview?.let { ThumbDescriptorDto(it.ciphertext.size.toLong(), encode(it.iv)) },
                        photoId = candidatePhotoId,
                        place = place?.let(PlaceDto::forUpload),
                    )

                // Concurrent uploads contend for the same counter rows server-side; a
                // 409 TRANSACTION_CONFLICT is retried here, a few hundred ms apart,
                // rather than through WorkManager, whose first backoff is 10s and
                // whose retry redoes extraction, thumbnailing and encryption. If the
                // attempts run out it falls back to that ordinary transient retry.
                val attempted =
                    TransactionConflictRetry.run {
                        api.postUpload(uploadsUrl(apiBase), request)
                    }
                val httpResponse = attempted.response
                if (attempted.transactionConflict) {
                    return recordAttempt(row, "server busy (HTTP 409 transaction conflict after ${attempted.attempts} tries)")
                }
                if (!httpResponse.isSuccessful) return classifyHttpFailure(row, httpResponse.code())
                val response = httpResponse.body() ?: return recordAttempt(row, "empty response body")

                handleResponse(
                    row = row,
                    response = response,
                    contentHash = contentHash,
                    mime = mime,
                    plainBytes = plainBytes,
                    chunkSize = chunkSize,
                    candidateDek = candidateDek,
                    candidateIv = candidateIv,
                    encryptedThumbs = encryptedThumbs,
                    encryptedPreview = encryptedPreview,
                    masterKey = masterKey,
                    strippedFile = strippedFile,
                )
            } catch (e: CancellationException) {
                // Found live while diagnosing the "Pause uploads" toggle: this is what
                // WorkManager cancelling a mid-flight worker (Settings > Sync's pause,
                // or the app/OS killing the job) actually throws here, and the broad
                // `catch (e: Exception)` below used to swallow it -- recording a bogus
                // attempt/lastError for a deliberate stop, and (worse) suppressing the
                // cancellation itself, which every coroutines guide calls out as the
                // one exception a catch block must never absorb: doing so can leave the
                // coroutine's structured-concurrency bookkeeping thinking work is still
                // in flight after its Job already finished. Rethrown, not recorded --
                // WorkManager's own state tracking is what "Pause uploads" actually
                // relies on ([UploadWorker], `WorkManagerUploadScheduler.cancelAll`),
                // and it's correct independently of what this function does here.
                throw e
            } catch (e: IOException) {
                recordAttempt(row, e.message ?: "network error")
            } catch (e: Exception) {
                recordAttempt(row, e.message ?: (e::class.simpleName ?: "unknown error"))
            } finally {
                // Deleted here rather than left for the OS to reclaim from cacheDir
                // eventually — this is a full plaintext copy of a personal photo or
                // video, and a WorkManager retry creates a fresh one each attempt, so
                // leaving old ones around would leak one per retry.
                strippedFile?.delete()
            }
        }

        private suspend fun handleResponse(
            row: UploadQueueEntity,
            response: PostUploadResponse,
            contentHash: String,
            mime: String,
            plainBytes: Long,
            chunkSize: Long,
            candidateDek: ByteArray,
            candidateIv: ByteArray?,
            encryptedThumbs: List<EncryptedThumb>,
            encryptedPreview: EncryptedPreview?,
            masterKey: MasterKey,
            strippedFile: File?,
        ): UploadOutcome {
            if (response.skipped == true) {
                // kind: purged, no reAddDeleted -- design.md's "Purge tombstones":
                // deliberately quiet on the wire, but never retried again locally.
                localTombstoneDao.upsert(LocalTombstoneEntity(contentHash, nowIso()))
                markDone(row, photoId = null, renditionId = null)
                return UploadOutcome.Success
            }

            val photoId = response.photoId ?: return recordAttempt(row, "response missing photoId")
            val renditionId = response.renditionId

            val original = response.originalUpload
            if (original == null || renditionId == null) {
                // duplicate / restored (trashed-and-recorded, or a bare live dup):
                // nothing left for this device to upload.
                markDone(row, photoId, renditionId)
                return UploadOutcome.Success
            }

            val created = response.created == true
            val resumed = response.resumed == true
            // Only for an asset this upload brings into being: an attach's photoId is an
            // asset that's already in the timeline in its own right.
            if (created || resumed) uploadQueueDao.setPhotoId(row.id, photoId)

            val dek: ByteArray
            val effectiveChunkSize: Long
            val iv: ByteArray?
            val uploadThumbs: Boolean

            if (created) {
                dek = candidateDek
                effectiveChunkSize = chunkSize
                iv = candidateIv
                uploadThumbs = true
            } else {
                val encDekB64 = response.encDek ?: return recordAttempt(row, "resume/attach response missing encDek")
                dek = masterKey.unwrapDek(decode(encDekB64))
                if (resumed) {
                    effectiveChunkSize = response.encChunkSize ?: return recordAttempt(row, "resumed response missing encChunkSize")
                    iv =
                        if (effectiveChunkSize == 0L) {
                            response.encIv?.let(::decode) ?: return recordAttempt(row, "resumed response missing encIv")
                        } else {
                            null
                        }
                    uploadThumbs = true
                } else {
                    // Attached to a different, already-existing asset. The DEK
                    // changes (the asset's real one, not the candidate) but the IV
                    // doesn't: this rendition item is brand new either way, and
                    // buildRendition (uploads.ts) records encIv/encChunkSize straight
                    // off *this same request's body* regardless of create-vs-attach --
                    // so whatever candidateIv/chunkSize this call already sent is
                    // exactly what the server just committed, and must be reused, not
                    // regenerated. Thumbnails are only safe to (re-)upload when this
                    // rendition just became primary -- the server only persists
                    // #META.thumbs to match in that case (see attachAndRespond in
                    // uploads.ts); otherwise these thumbs are encrypted under a
                    // different, still-correctly-referenced rendition's descriptors
                    // and PUTting them would silently overwrite what #META.thumbs
                    // actually points at.
                    effectiveChunkSize = chunkSize
                    iv = candidateIv
                    uploadThumbs = response.becomesPrimary == true
                }
            }

            // The preview goes *before* the original, deliberately. It never gates the
            // asset reaching `ready` (server-side), so a preview PUT that failed *after*
            // the original landed would leave `#META.preview` pointing at an object that
            // doesn't exist, permanently -- a retry would then find a ready asset and a
            // bare `duplicate`. Failing here instead leaves the asset `processing`, so the
            // retry takes the `resumed` path, which re-presigns and re-records it.
            val previewUrl = response.previewUpload
            if (encryptedPreview != null && previewUrl != null) {
                // Same reasoning as the thumbnails below: `created` means the candidate
                // DEK already encrypted this correctly; otherwise re-encrypt the same
                // plaintext under the real DEK, reusing the IV the descriptor already
                // told the server.
                val bytes =
                    if (created) {
                        encryptedPreview.ciphertext
                    } else {
                        WholeObjectCipher.encrypt(dek, encryptedPreview.iv, Aad.of(photoId, ObjectRef.Preview), encryptedPreview.plaintext)
                    }
                putBytes(previewUrl, "video/mp4", bytes)
            }

            putOriginal(
                url = original.url,
                mime = mime,
                plainBytes = plainBytes,
                chunkSize = effectiveChunkSize,
                dek = dek,
                iv = iv,
                photoId = photoId,
                renditionId = renditionId,
                localUri = row.localUri,
                strippedFile = strippedFile,
            )

            if (uploadThumbs) {
                val thumbUploads = response.thumbUploads ?: emptyMap()
                for (t in encryptedThumbs) {
                    val url = thumbUploads[t.size.toString()] ?: continue
                    // created: the candidate DEK already encrypted these correctly.
                    // resumed: the candidate DEK was wrong (a different real DEK just
                    // came back) -- re-encrypt the same plaintext under it, reusing
                    // the *same* t.iv rather than a fresh one. That's safe (GCM only
                    // needs IV uniqueness per key, and this is a different key) and
                    // necessary: t.iv is exactly what this same request's `thumbs`
                    // descriptor already told the server, and `resumeUpload` just
                    // re-recorded #META.thumbs[size].iv to match it -- reusing it here
                    // keeps what's about to land in S3 consistent with what the
                    // metadata now claims decrypts it.
                    val bytes =
                        if (created) {
                            t.ciphertext
                        } else {
                            WholeObjectCipher.encrypt(dek, t.iv, Aad.of(photoId, ObjectRef.Thumbnail(t.size)), t.plaintext)
                        }
                    putBytes(url, "image/webp", bytes)
                }
            }

            markDone(row, photoId, renditionId)
            return UploadOutcome.Success
        }

        /**
         * [exif] with its [ExifData.location] settled. A video has no EXIF, so its location
         * comes from the container instead ([VideoLocationReader], read from the same
         * stripped copy the PUT uses). With [stripLocation] on, no location survives at
         * all, whichever the file type: that also covers a file [LocationStripper] can't
         * strip (it returns no copy for a mime it doesn't know), whose original still
         * carries its GPS but which then still gets no coordinates and no `place`.
         */
        private suspend fun withLocation(
            exif: ExifData,
            mime: String,
            localUri: String,
            strippedFile: File?,
            stripLocation: Boolean,
        ): ExifData =
            when {
                stripLocation -> exif.copy(location = null)
                mime.startsWith("video/") -> exif.copy(location = Iso6709.parse(videoLocationReader.read(localUri, strippedFile)))
                else -> exif
            }

        /** Best-effort, like the preview clip: a gazetteer that can't be read (a corrupt
         * asset) must not stop the backup itself, so it logs and uploads without a place.
         * Region packs that can't be fetched already degrade to the gazetteer alone inside
         * [PlaceGeocoder]. */
        private suspend fun geocode(
            lat: Double,
            lon: Double,
        ) = try {
            placeGeocoder.lookup(lat, lon)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("UploadRepository", "reverse geocoding failed, uploading without a place", e)
            null
        }

        private suspend fun generatePreviewOrNull(localUri: String): PreviewClip? =
            try {
                previewGenerator.generate(localUri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("UploadRepository", "preview generation failed, uploading without one", e)
                null
            }

        private suspend fun putOriginal(
            url: String,
            mime: String,
            plainBytes: Long,
            chunkSize: Long,
            dek: ByteArray,
            iv: ByteArray?,
            photoId: String,
            renditionId: String,
            localUri: String,
            strippedFile: File?,
        ) {
            val aad = Aad.of(photoId, ObjectRef.Rendition(renditionId))
            val length = ciphertextLength(plainBytes, chunkSize)
            val body =
                object : RequestBody() {
                    override fun contentType() = mime.toMediaTypeOrNull()

                    override fun contentLength() = length

                    override fun writeTo(sink: BufferedSink) {
                        val cipherOut =
                            if (chunkSize == 0L) {
                                WholeObjectCipher.encryptingStream(dek, requireNotNull(iv), aad, sink.outputStream())
                            } else {
                                StreamingCipher.encryptingStream(dek, aad, sink.outputStream())
                            }
                        effectiveInputStream(strippedFile, localUri).use { input -> cipherOut.use { out -> input.copyTo(out) } }
                    }
                }
            put(url, body)
        }

        /** The bytes to actually read for this upload attempt — [strippedFile] when
         * plan step 2.18's location stripping ran for this file, the untouched
         * MediaStore original otherwise. Used for both the EXIF re-extraction in
         * [uploadOne] and the encrypting PUT in [putOriginal], which previously read
         * [localUri] independently and would otherwise need to agree by coincidence. */
        private fun effectiveInputStream(
            strippedFile: File?,
            localUri: String,
        ): InputStream = strippedFile?.let { FileInputStream(it) } ?: mediaStoreSource.openInputStream(localUri)

        private suspend fun putBytes(
            url: String,
            mime: String,
            bytes: ByteArray,
        ) {
            put(url, bytes.toRequestBody(mime.toMediaTypeOrNull()))
        }

        private suspend fun put(
            url: String,
            body: RequestBody,
        ) {
            withContext(Dispatchers.IO) {
                val request = Request.Builder().url(url).put(body).build()
                putClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("PUT to $url failed: HTTP ${resp.code}")
                }
            }
        }

        private suspend fun currentMasterKeyVer(
            api: ArchivistApi,
            apiBase: String,
            instance: StoredInstance,
        ): String? {
            cachedMasterKeyVer?.let { return it }
            val wrapId = enrolmentStore.deviceWrapId(instance.host) ?: return null
            val wrap = api.getKeys(keysUrl(apiBase), wrapId = wrapId).wraps.find { it.wrapId == wrapId } ?: return null
            return wrap.masterKeyVer.also { cachedMasterKeyVer = it }
        }

        private fun apiFor(instance: StoredInstance): ArchivistApi =
            archivistApiFactory.create(instance.host, instance.document.region, instance.document.cognito.clientId)

        private suspend fun persist(entry: UploadQueueEntity): UploadQueueEntity {
            val updated = entry.copy(updatedAt = nowIso())
            uploadQueueDao.update(updated)
            return updated
        }

        private suspend fun markDone(
            row: UploadQueueEntity,
            photoId: String?,
            renditionId: String?,
        ) {
            persist(row.copy(state = UploadState.DONE, photoId = photoId, renditionId = renditionId, lastError = null))
            // Timeline's `photos` table only refills on a RemoteMediator REFRESH, which
            // otherwise only happens on cold start -- see UploadEvents' own doc.
            uploadEvents.notifyUploadCompleted()
        }

        /** [persist] writes the whole row, and [row] may predate the photoId
         * [handleResponse] recorded. */
        private suspend fun recordedPhotoId(row: UploadQueueEntity): String? = uploadQueueDao.getById(row.id)?.photoId ?: row.photoId

        private suspend fun recordAttempt(
            row: UploadQueueEntity,
            error: String,
        ): UploadOutcome {
            persist(row.copy(photoId = recordedPhotoId(row), attempts = row.attempts + 1, lastError = error))
            return UploadOutcome.Retry
        }

        private suspend fun failPermanently(
            row: UploadQueueEntity,
            error: String,
        ): UploadOutcome {
            persist(row.copy(photoId = recordedPhotoId(row), state = UploadState.FAILED, attempts = row.attempts + 1, lastError = error))
            return UploadOutcome.PermanentFailure(error)
        }

        private suspend fun classifyHttpFailure(
            row: UploadQueueEntity,
            code: Int,
        ): UploadOutcome =
            if (code in 400..499) {
                failPermanently(row, "server rejected upload (HTTP $code)")
            } else {
                recordAttempt(row, "server error (HTTP $code)")
            }
    }

private data class TimestampFields(val takenAt: String, val takenAtSrc: String, val tzOffsetMin: Int, val tzSrc: String)

private class EncryptedThumb(val size: Int, val plaintext: ByteArray, val iv: ByteArray, val ciphertext: ByteArray)

/** The video preview clip, encrypted under the candidate DEK. [plaintext] is kept for the
 * same reason [EncryptedThumb] keeps it: a `resumed`/attach response swaps in the real
 * DEK, and the same plaintext has to be re-encrypted under it (reusing [iv]). */
private class EncryptedPreview(val plaintext: ByteArray, val iv: ByteArray, val ciphertext: ByteArray)

private fun ciphertextLength(
    plainBytes: Long,
    chunkSize: Long,
): Long =
    if (chunkSize == 0L) {
        plainBytes + WholeObjectCipher.TAG_LEN_BYTES
    } else {
        StreamingCipher.ciphertextLength(plainBytes)
    }

private fun uploadsUrl(apiBase: String) = "$apiBase/uploads"

private fun keysUrl(apiBase: String) = "$apiBase/keys"

private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

private fun decode(b64: String): ByteArray = Base64.getDecoder().decode(b64)

private fun nowIso(): String = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()


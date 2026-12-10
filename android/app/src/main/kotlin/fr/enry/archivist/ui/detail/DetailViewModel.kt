package fr.enry.archivist.ui.detail

import android.content.IntentSender
import dagger.hilt.android.lifecycle.HiltViewModel
import fr.enry.archivist.data.local.InstanceStore
import fr.enry.archivist.data.local.db.PhotoEntity
import fr.enry.archivist.data.local.db.isDevicePhotoId
import fr.enry.archivist.data.repo.DeleteMode
import fr.enry.archivist.data.repo.DeleteOutcome
import fr.enry.archivist.data.repo.DeleteRepository
import fr.enry.archivist.data.repo.LocationUpdateOutcome
import fr.enry.archivist.data.repo.LocationUpdateRepository
import fr.enry.archivist.data.repo.NoteRepository
import fr.enry.archivist.data.repo.NoteSaveOutcome
import fr.enry.archivist.data.repo.NoteTarget
import fr.enry.archivist.data.repo.PhotoDetail
import fr.enry.archivist.data.repo.PhotoDetailRepository
import fr.enry.archivist.data.repo.PhotoRepository
import fr.enry.archivist.data.repo.FacetStreamSpec
import fr.enry.archivist.data.repo.PlaceFilterRepository
import fr.enry.archivist.data.repo.RenditionSummary
import fr.enry.archivist.data.repo.RepairOutcome
import fr.enry.archivist.data.repo.RepairRepository
import fr.enry.archivist.data.repo.RotateDirection
import fr.enry.archivist.data.repo.RotateOutcome
import fr.enry.archivist.data.repo.RotateRepository
import fr.enry.archivist.data.repo.TakenAtOutcome
import fr.enry.archivist.data.repo.TakenAtRepository
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.launch
import androidx.lifecycle.ViewModel
import java.io.File
import dagger.hilt.android.qualifiers.ApplicationContext
import android.content.Context
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import retrofit2.HttpException

/** Plan step 2.13's delete flow, keyed by nothing — only one delete is ever in flight
 * at a time (the dialog is modal), unlike [PhotoDetailUiState]/[OriginalUiState] which
 * are per-photo/per-rendition. */
sealed interface DeleteUiState {
    data object Idle : DeleteUiState

    data object InProgress : DeleteUiState

    /** The caller must launch [intentSender] via
     * `ActivityResultContracts.StartIntentSenderForResult` and report the result back
     * via [DetailViewModel.finishMediaDelete] — see [DeleteOutcome.NeedsMediaConfirmation]'s
     * own doc for why approving it is itself the deletion. */
    data class NeedsMediaConfirmation(val intentSender: IntentSender, val photoId: String) : DeleteUiState

    data object Done : DeleteUiState

    data class Error(val message: String) : DeleteUiState
}

/** The "Repair thumbnails" menu action's state, keyed by nothing — same reasoning as
 * [DeleteUiState]: only one repair is ever in flight at a time from this menu. */
sealed interface RepairUiState {
    data object Idle : RepairUiState

    data object InProgress : RepairUiState

    data object Done : RepairUiState

    /** The repair itself succeeded, but [RepairOutcome.Warning]'s own doc applies: the
     * local original wasn't found, so a temporary copy downloaded from the server was
     * used instead. Distinct from [Error] on purpose — nothing actually failed. */
    data class Warning(val message: String) : RepairUiState

    data class Error(val message: String) : RepairUiState
}

/** The "Edit date" dialog's state, keyed by nothing — same reasoning as
 * [DeleteUiState]/[RepairUiState]: only one edit is ever in flight at a time. */
sealed interface TakenAtUiState {
    data object Idle : TakenAtUiState

    data object InProgress : TakenAtUiState

    data object Done : TakenAtUiState

    data class Error(val message: String) : TakenAtUiState
}

/** The "Rotate" submenu's state, keyed by nothing — same reasoning
 * as [DeleteUiState]/[RepairUiState]/[TakenAtUiState]. */
sealed interface RotateUiState {
    data object Idle : RotateUiState

    data object InProgress : RotateUiState

    data object Done : RotateUiState

    data class Error(val message: String) : RotateUiState
}

/** The "Update location" menu action's state (geolocation plan step 9), keyed by nothing,
 * like [TakenAtUiState]: one update at a time. */
sealed interface LocationUiState {
    data object Idle : LocationUiState

    data object InProgress : LocationUiState

    data object Updated : LocationUiState

    /** Coordinates found and saved, but no place within the geocoder's range (a photo
     * taken at sea, say): the detail shows coordinates only. */
    data object NoPlaceNearby : LocationUiState

    data object NoLocation : LocationUiState

    data class Error(val message: String) : LocationUiState
}

/** The note editor's save (notes plan step 5), keyed by nothing: one save at a time. */
sealed interface NoteUiState {
    data object Idle : NoteUiState

    data object InProgress : NoteUiState

    data object Saved : NoteUiState

    /** Another device changed the note first; the detail now shows its version. */
    data object Conflict : NoteUiState

    data class Error(val message: String) : NoteUiState
}

/** One photo's detail fetch/decrypt, keyed by photoId in [DetailViewModel.details] —
 * a page the pager has already scrolled past keeps whatever it last had rather than
 * reverting to [Loading] on every swipe back. */
sealed interface PhotoDetailUiState {
    data object Loading : PhotoDetailUiState

    data class Loaded(val detail: PhotoDetail) : PhotoDetailUiState

    data class Error(val message: String) : PhotoDetailUiState
}

/** What tapping "view original" on one rendition produced, keyed by renditionId in
 * [DetailViewModel.originals] — see that field's own doc for why per-rendition rather
 * than per-photo. */
sealed interface OriginalUiState {
    data object Loading : OriginalUiState

    /** [mime]/[ext]/[fileName] come from the [RenditionSummary] this was downloaded for
     * -- carried alongside the bytes (rather than looked up again from the rendition
     * list at render time) so [fr.enry.archivist.ui.detail.OriginalOverlay] can tell a
     * video rendition from an image one, and show its file name, without needing the
     * rendition itself in scope. */
    data class Ready(
        /** A still image, held whole. `null` for a video, which lives in [file] instead. */
        val bytes: ByteArray?,
        val mime: String,
        val ext: String,
        val fileName: String,
        /** A video's decrypted plaintext, streamed to a private cache file rather than held in
         * memory (a phone video can be hundreds of MB -- that OOM'd the app). The player that
         * shows it deletes it when it leaves the screen. */
        val file: File? = null,
    ) : OriginalUiState {
        init {
            require(bytes != null || file != null) { "an original needs bytes or a file" }
        }
    }

    data class Error(val message: String) : OriginalUiState
}

/**
 * What the detail pager swipes over (place filter step 7): the timeline ([photos], all of
 * Room's `photos`), or the filter the photo was opened from, live over the stream cache
 * ([PlaceFilterRepository.loadedPhotos]), so a swipe stays inside the filter and loads
 * more at its end ([DetailViewModel.onReachedEnd]).
 */
sealed interface DetailSwipeSource {
    data object Timeline : DetailSwipeSource

    data class Filter(val streams: List<FacetStreamSpec>) : DetailSwipeSource
}

/**
 * Plan step 2.12. [photos] is the swipe order the detail pager works with —
 * [PhotoRepository.observeTimeline]'s plain list, not the grid's `Paging` flow, see
 * that function's own doc. [details] is fetched lazily, one photo at a time
 * ([ensureDetail]), as the pager settles on each page — fetching every photo's detail
 * up front would mean one `GET /photos/{id}` call per photo before the user ever swipes
 * to most of them.
 */
@HiltViewModel
class DetailViewModel
    @Inject
    constructor(
        photoRepository: PhotoRepository,
        private val photoDetailRepository: PhotoDetailRepository,
        private val deleteRepository: DeleteRepository,
        private val repairRepository: RepairRepository,
        private val takenAtRepository: TakenAtRepository,
        private val rotateRepository: RotateRepository,
        private val locationUpdateRepository: LocationUpdateRepository,
        private val noteRepository: NoteRepository,
        private val placeFilterRepository: PlaceFilterRepository,
        instanceStore: InstanceStore,
        @ApplicationContext private val context: Context,
    ) : ViewModel() {
        val photos: StateFlow<List<PhotoEntity>> =
            photoRepository.observeTimeline()
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

        /** The swipe list for [source]: [photos] for the timeline, the filter's loaded rows
         * for a filter. Not shared: each detail screen collects its own. */
        fun swipePhotos(source: DetailSwipeSource): Flow<List<PhotoEntity>> =
            when (source) {
                DetailSwipeSource.Timeline -> photos
                is DetailSwipeSource.Filter -> placeFilterRepository.loadedPhotos(source.streams)
            }

        private var appending = false

        /** The pager is on the last loaded photo of [source]: for a filter, one more page,
         * on demand, as a scroll to the end of the grid would (F1). The timeline's list is
         * all of Room, with nothing to append. One at a time; a failure waits for the next
         * swipe. */
        fun onReachedEnd(source: DetailSwipeSource) {
            if (source !is DetailSwipeSource.Filter || appending) return
            appending = true
            viewModelScope.launch {
                try {
                    placeFilterRepository.loadOlder(source.streams)
                } finally {
                    appending = false
                }
            }
        }

        /** The CDN host the 2048 thumbnail is fetched from — same source as
         * `TimelineViewModel.cdnHost`. */
        val cdnHost: StateFlow<String?> =
            instanceStore.current
                .map { it?.host }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

        private val _details = MutableStateFlow<Map<String, PhotoDetailUiState>>(emptyMap())
        val details: StateFlow<Map<String, PhotoDetailUiState>> = _details.asStateFlow()

        /** Keyed by renditionId, not photoId: an asset can have more than one rendition
         * (JPEG + RAW), and "view original" is a per-rendition action. */
        private val _originals = MutableStateFlow<Map<String, OriginalUiState>>(emptyMap())
        val originals: StateFlow<Map<String, OriginalUiState>> = _originals.asStateFlow()

        /** No-op if already loading or loaded — the pager calls this on every settle,
         * including swiping back to a photo it's already fetched. */
        fun ensureDetail(photoId: String) {
            // Not uploaded yet: the server has no such asset.
            if (isDevicePhotoId(photoId) || _details.value.containsKey(photoId)) return
            _details.update { it + (photoId to PhotoDetailUiState.Loading) }
            viewModelScope.launch {
                val state =
                    try {
                        PhotoDetailUiState.Loaded(photoDetailRepository.fetchDetail(photoId))
                    } catch (e: IOException) {
                        PhotoDetailUiState.Error(e.message ?: "network error")
                    } catch (e: HttpException) {
                        PhotoDetailUiState.Error("HTTP ${e.code()}")
                    }
                _details.update { it + (photoId to state) }
            }
        }

        fun viewOriginal(
            photoId: String,
            encDek: String,
            rendition: RenditionSummary,
        ) {
            if (_originals.value[rendition.renditionId] is OriginalUiState.Ready) return
            _originals.update { it + (rendition.renditionId to OriginalUiState.Loading) }
            viewModelScope.launch {
                val state =
                    try {
                        if (rendition.mime.startsWith("video/")) {
                            context.cacheDir.mkdirs()
                            val file = File.createTempFile("original-", ".${rendition.ext}", context.cacheDir)
                            photoDetailRepository.downloadOriginalToFile(photoId, encDek, rendition, file)
                            OriginalUiState.Ready(null, mime = rendition.mime, ext = rendition.ext, fileName = rendition.fileName(), file = file)
                        } else {
                            val bytes = photoDetailRepository.downloadOriginal(photoId, encDek, rendition)
                            OriginalUiState.Ready(bytes, mime = rendition.mime, ext = rendition.ext, fileName = rendition.fileName())
                        }
                    } catch (e: IOException) {
                        OriginalUiState.Error(e.message ?: "couldn't download the original")
                    } catch (e: HttpException) {
                        OriginalUiState.Error("HTTP ${e.code()}")
                    }
                _originals.update { it + (rendition.renditionId to state) }
            }
        }

        fun dismissOriginal(renditionId: String) {
            _originals.update { it - renditionId }
        }

        private val _deleteState = MutableStateFlow<DeleteUiState>(DeleteUiState.Idle)
        val deleteState: StateFlow<DeleteUiState> = _deleteState.asStateFlow()

        fun deletePhoto(
            photoId: String,
            mode: DeleteMode,
        ) {
            _deleteState.value = DeleteUiState.InProgress
            viewModelScope.launch {
                _deleteState.value =
                    when (val outcome = deleteRepository.delete(photoId, mode)) {
                        DeleteOutcome.Done -> DeleteUiState.Done
                        is DeleteOutcome.NeedsMediaConfirmation ->
                            DeleteUiState.NeedsMediaConfirmation(outcome.intentSender, outcome.photoId)
                        is DeleteOutcome.Error -> DeleteUiState.Error(outcome.message)
                    }
            }
        }

        /** Called once the caller's `StartIntentSenderForResult` launch for a
         * [DeleteUiState.NeedsMediaConfirmation] returns. Both outcomes land on
         * [DeleteUiState.Done]: [approved] performs the `upload_queue` cleanup (the file
         * is genuinely gone — approving the system dialog is itself the deletion, see
         * [DeleteRepository]'s own doc); a cancel leaves that row alone, since the local
         * file still exists and the row is still an accurate record of it — the already-
         * written tombstone is what prevents a re-upload either way, this is just about
         * not discarding a still-accurate `upload_queue` row for nothing. */
        fun finishMediaDelete(
            photoId: String,
            approved: Boolean,
        ) {
            viewModelScope.launch {
                if (approved) deleteRepository.finishMediaDelete(photoId)
                _deleteState.value = DeleteUiState.Done
            }
        }

        fun dismissDelete() {
            _deleteState.value = DeleteUiState.Idle
        }

        private val _repairState = MutableStateFlow<RepairUiState>(RepairUiState.Idle)
        val repairState: StateFlow<RepairUiState> = _repairState.asStateFlow()

        /** Needs the full [PhotoDetail] (renditions, encDek), not just the grid's own
         * [PhotoEntity] — [RepairRepository] picks which rendition to regenerate from
         * ([PhotoDetail.primaryRend]) and needs its `s3Key`/`encIv` for the
         * server-fallback download; see that class's own doc. */
        fun repairPhoto(detail: PhotoDetail) {
            _repairState.value = RepairUiState.InProgress
            viewModelScope.launch {
                _repairState.value =
                    when (val outcome = repairRepository.repairThumbnails(detail)) {
                        RepairOutcome.Done -> RepairUiState.Done
                        is RepairOutcome.Warning -> RepairUiState.Warning(outcome.message)
                        is RepairOutcome.Error -> RepairUiState.Error(outcome.message)
                    }
            }
        }

        fun dismissRepair() {
            _repairState.value = RepairUiState.Idle
        }

        private val _takenAtState = MutableStateFlow<TakenAtUiState>(TakenAtUiState.Idle)
        val takenAtState: StateFlow<TakenAtUiState> = _takenAtState.asStateFlow()

        fun editTakenAt(
            photoId: String,
            takenAt: String,
            tzOffsetMin: Int,
        ) {
            _takenAtState.value = TakenAtUiState.InProgress
            viewModelScope.launch {
                _takenAtState.value =
                    when (val outcome = takenAtRepository.correct(photoId, takenAt, tzOffsetMin)) {
                        TakenAtOutcome.Done -> {
                            // ensureDetail's own "already cached, no-op" guard would skip a
                            // plain re-call here, so refetch directly rather than through it
                            // -- the cached PhotoDetailUiState.Loaded still carries the old
                            // takenAt/takenAtSrc otherwise, and nothing else would prompt a
                            // refresh until this page happened to scroll out and back in.
                            val refreshed =
                                try {
                                    PhotoDetailUiState.Loaded(photoDetailRepository.fetchDetail(photoId))
                                } catch (e: IOException) {
                                    PhotoDetailUiState.Error(e.message ?: "network error")
                                } catch (e: HttpException) {
                                    PhotoDetailUiState.Error("HTTP ${e.code()}")
                                }
                            _details.update { it + (photoId to refreshed) }
                            TakenAtUiState.Done
                        }
                        is TakenAtOutcome.Error -> TakenAtUiState.Error(outcome.message)
                    }
            }
        }

        fun dismissTakenAt() {
            _takenAtState.value = TakenAtUiState.Idle
        }

        private val _rotateState = MutableStateFlow<RotateUiState>(RotateUiState.Idle)
        val rotateState: StateFlow<RotateUiState> = _rotateState.asStateFlow()

        /** Needs the full [PhotoDetail] for the same reason [repairPhoto] does — see
         * [RotateRepository]'s own doc for what it does with it. */
        fun rotatePhoto(
            detail: PhotoDetail,
            direction: RotateDirection,
        ) {
            _rotateState.value = RotateUiState.InProgress
            viewModelScope.launch {
                val outcome = rotateRepository.rotate(detail, direction)
                if (outcome is RotateOutcome.Done) {
                    // Same reasoning as editTakenAt: the cached PhotoDetailUiState.Loaded
                    // still carries the pre-rotation width/height/thumbs otherwise.
                    val refreshed =
                        try {
                            PhotoDetailUiState.Loaded(photoDetailRepository.fetchDetail(detail.photoId))
                        } catch (e: IOException) {
                            PhotoDetailUiState.Error(e.message ?: "network error")
                        } catch (e: HttpException) {
                            PhotoDetailUiState.Error("HTTP ${e.code()}")
                        }
                    _details.update { it + (detail.photoId to refreshed) }
                }
                _rotateState.value =
                    when (outcome) {
                        RotateOutcome.Done -> RotateUiState.Done
                        is RotateOutcome.Error -> RotateUiState.Error(outcome.message)
                    }
            }
        }

        fun dismissRotate() {
            _rotateState.value = RotateUiState.Idle
        }

        private val _locationState = MutableStateFlow<LocationUiState>(LocationUiState.Idle)
        val locationState: StateFlow<LocationUiState> = _locationState.asStateFlow()

        /** Whether "Update location" is offered: false (hidden) until [refreshLocationAvailability]
         * has read the owner's setting, and while `stripLocationOnUpload` is on (strip-on
         * wins, design.md "Location"). */
        private val _locationAvailable = MutableStateFlow(false)
        val locationAvailable: StateFlow<Boolean> = _locationAvailable.asStateFlow()

        fun refreshLocationAvailability() {
            viewModelScope.launch { _locationAvailable.value = locationUpdateRepository.isAvailable() }
        }

        /** Runs [LocationUpdateRepository.updateLocation] and, on success, swaps in the
         * refreshed detail it returns (same reason as [editTakenAt]'s refetch). */
        fun updateLocation(detail: PhotoDetail) {
            _locationState.value = LocationUiState.InProgress
            viewModelScope.launch {
                _locationState.value =
                    when (val outcome = locationUpdateRepository.updateLocation(detail)) {
                        is LocationUpdateOutcome.Updated -> {
                            _details.update { it + (detail.photoId to PhotoDetailUiState.Loaded(outcome.detail)) }
                            if (outcome.detail.place == null) LocationUiState.NoPlaceNearby else LocationUiState.Updated
                        }
                        is LocationUpdateOutcome.NoLocation -> {
                            _details.update { it + (detail.photoId to PhotoDetailUiState.Loaded(outcome.detail)) }
                            LocationUiState.NoLocation
                        }
                        is LocationUpdateOutcome.Error -> LocationUiState.Error(outcome.message)
                    }
            }
        }

        fun dismissLocation() {
            _locationState.value = LocationUiState.Idle
        }
    
        private val _noteState = MutableStateFlow<NoteUiState>(NoteUiState.Idle)
        val noteState: StateFlow<NoteUiState> = _noteState.asStateFlow()

        /** Saves [text] as [detail]'s note (blank clears it) and swaps in the result. A
         * conflict refetches the detail, so the screen shows the other device's version
         * rather than letting the user overwrite it unseen. */
        fun saveNote(
            detail: PhotoDetail,
            text: String,
        ) {
            _noteState.value = NoteUiState.InProgress
            viewModelScope.launch {
                val target =
                    NoteTarget(
                        photoId = detail.photoId,
                        encDek = detail.encDek,
                        encKeyId = detail.encKeyId ?: "",
                        takenAt = detail.takenAt,
                        tzOffsetMin = detail.tzOffsetMin,
                        noteRev = detail.noteRev,
                    )
                _noteState.value =
                    when (val outcome = noteRepository.save(target, text)) {
                        is NoteSaveOutcome.Saved -> {
                            _details.update {
                                it + (detail.photoId to PhotoDetailUiState.Loaded(detail.copy(note = outcome.text, noteRev = outcome.noteRev)))
                            }
                            NoteUiState.Saved
                        }
                        NoteSaveOutcome.Conflict -> {
                            try {
                                val fresh = photoDetailRepository.fetchDetail(detail.photoId)
                                _details.update { it + (detail.photoId to PhotoDetailUiState.Loaded(fresh)) }
                            } catch (e: IOException) {
                                // The message still stands; reopening the photo refetches.
                            } catch (e: HttpException) {
                            }
                            NoteUiState.Conflict
                        }
                        is NoteSaveOutcome.Error -> NoteUiState.Error(outcome.message)
                    }
            }
        }

        fun dismissNote() {
            _noteState.value = NoteUiState.Idle
        }
    }

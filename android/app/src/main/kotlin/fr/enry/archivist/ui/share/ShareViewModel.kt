package fr.enry.archivist.ui.share

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import fr.enry.archivist.crypto.ImageLockedException
import fr.enry.archivist.data.local.ShareSettingsStore
import fr.enry.archivist.share.MAX_SHARE_PHOTOS
import fr.enry.archivist.share.PrepareResult
import fr.enry.archivist.share.ShareCandidate
import fr.enry.archivist.share.ShareFailure
import fr.enry.archivist.share.SharePreparer
import fr.enry.archivist.share.ShareProgress
import fr.enry.archivist.share.ShareRequest
import fr.enry.archivist.share.SharedFile
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What the share sheet shows (android.md "Sharing originals"). */
sealed interface ShareUiState {
    /** No share in progress; the sheet is closed. */
    data object Idle : ShareUiState

    /** Fetching the photos' details, to know their sizes. */
    data class Inspecting(val count: Int) : ShareUiState

    /** "Share 12 photos · 84 MB", the Remove location switch, Share. */
    data class Ready(
        val candidates: List<ShareCandidate>,
        /** Photos whose details couldn't be fetched; they won't be shared. */
        val unavailable: List<ShareFailure>,
    ) : ShareUiState {
        val totalBytes: Long get() = candidates.sumOf { it.rendition.plainBytes }

        /** Files no stripper handles: listed so the user decides, never silently sent with
         * their location or silently dropped. */
        val keepLocation: List<String> get() = candidates.filterNot { it.canStripLocation }.map { it.fileName }
    }

    data class Preparing(val progress: ShareProgress) : ShareUiState

    /** Some files are ready, some failed: Retry or Share the rest. */
    data class PartlyFailed(val ready: List<SharedFile>, val failures: List<ShareFailure>) : ShareUiState

    /** Hand these to the chooser, then call [ShareViewModel.onLaunched]. */
    data class Launch(val files: List<SharedFile>) : ShareUiState

    data class NotEnoughSpace(val neededBytes: Long) : ShareUiState

    /** The master key isn't in memory: the app's locked state takes over. */
    data object Locked : ShareUiState

    data class Failed(val message: String) : ShareUiState
}

@HiltViewModel
class ShareViewModel
    @Inject
    constructor(
        private val preparer: SharePreparer,
        private val settings: ShareSettingsStore,
    ) : ViewModel() {
        private val _state = MutableStateFlow<ShareUiState>(ShareUiState.Idle)
        val state: StateFlow<ShareUiState> = _state.asStateFlow()

        val removeLocation: StateFlow<Boolean> =
            settings.removeLocation.stateIn(viewModelScope, SharingStarted.Eagerly, true)

        private var job: Job? = null

        /** Opens the sheet for [requests] (at most [MAX_SHARE_PHOTOS]; callers enforce the cap). */
        fun start(requests: List<ShareRequest>) {
            require(requests.size in 1..MAX_SHARE_PHOTOS) { "share 1..$MAX_SHARE_PHOTOS photos, not ${requests.size}" }
            job?.cancel()
            _state.value = ShareUiState.Inspecting(requests.size)
            job =
                viewModelScope.launch {
                    val inspection = preparer.inspect(requests)
                    _state.value =
                        if (inspection.candidates.isEmpty()) {
                            ShareUiState.Failed(
                                if (requests.size == 1) "Couldn't load this photo." else "Couldn't load these photos.",
                            )
                        } else {
                            ShareUiState.Ready(inspection.candidates, inspection.failures)
                        }
                }
        }

        fun setRemoveLocation(remove: Boolean) {
            viewModelScope.launch { settings.setRemoveLocation(remove) }
        }

        /** Share pressed on [ShareUiState.Ready]. */
        fun confirm() {
            val ready = _state.value as? ShareUiState.Ready ?: return
            // The sheet already said which photos couldn't be loaded and won't be shared;
            // pressing Share accepts that, so they don't come back as a failure afterwards.
            prepare(ready.candidates, alreadyReady = emptyList(), earlierFailures = emptyList())
        }

        /** Retry pressed on [ShareUiState.PartlyFailed]: prepares the failed photos again and
         * shares them together with the ones already ready. */
        fun retry() {
            val partly = _state.value as? ShareUiState.PartlyFailed ?: return
            _state.value = ShareUiState.Inspecting(partly.failures.size)
            job =
                viewModelScope.launch {
                    val inspection = preparer.inspect(partly.failures.map { ShareRequest(it.photoId) })
                    if (inspection.candidates.isEmpty()) {
                        _state.value = ShareUiState.PartlyFailed(partly.ready, inspection.failures)
                    } else {
                        prepare(inspection.candidates, alreadyReady = partly.ready, earlierFailures = inspection.failures)
                    }
                }
        }

        /** "Share the rest" on [ShareUiState.PartlyFailed]. */
        fun shareReady() {
            val partly = _state.value as? ShareUiState.PartlyFailed ?: return
            _state.value = if (partly.ready.isEmpty()) ShareUiState.Idle else ShareUiState.Launch(partly.ready)
        }

        /** The chooser was started; the sheet closes. */
        fun onLaunched() {
            if (_state.value is ShareUiState.Launch) _state.value = ShareUiState.Idle
        }

        /** Cancel or dismiss, at any point: stops the work, and [ShareRepository] deletes
         * a batch whose preparation was cancelled. */
        fun dismiss() {
            job?.cancel()
            job = null
            _state.value = ShareUiState.Idle
        }

        private fun prepare(
            candidates: List<ShareCandidate>,
            alreadyReady: List<SharedFile>,
            earlierFailures: List<ShareFailure>,
        ) {
            val remove = removeLocation.value
            job?.cancel()
            job =
                viewModelScope.launch {
                    _state.value = ShareUiState.Preparing(ShareProgress(0, candidates.size, 0, candidates.sumOf { it.rendition.plainBytes }))
                    val result =
                        try {
                            preparer.prepare(candidates, remove) { p -> _state.value = ShareUiState.Preparing(p) }
                        } catch (e: ImageLockedException) {
                            _state.value = ShareUiState.Locked
                            return@launch
                        }
                    _state.value =
                        when (result) {
                            is PrepareResult.NotEnoughSpace -> ShareUiState.NotEnoughSpace(result.neededBytes)
                            is PrepareResult.Prepared -> {
                                val files = alreadyReady + result.files
                                val failures = earlierFailures + result.failures
                                when {
                                    failures.isNotEmpty() -> ShareUiState.PartlyFailed(files, failures)
                                    files.isEmpty() -> ShareUiState.Failed("Nothing could be prepared.")
                                    else -> ShareUiState.Launch(files)
                                }
                            }
                        }
                }
        }
    }

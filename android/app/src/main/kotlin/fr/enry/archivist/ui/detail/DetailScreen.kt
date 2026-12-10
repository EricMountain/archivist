package fr.enry.archivist.ui.detail

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.exifinterface.media.ExifInterface
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import fr.enry.archivist.R
import fr.enry.archivist.crypto.EncryptedThumbRef
import fr.enry.archivist.share.ShareRequest
import fr.enry.archivist.ui.preview.VideoPreview
import fr.enry.archivist.ui.preview.previewRef
import fr.enry.archivist.data.local.db.PhotoEntity
import fr.enry.archivist.data.local.db.deviceUri
import fr.enry.archivist.data.repo.PhotoDetail
import fr.enry.archivist.data.repo.RenditionSummary
import fr.enry.archivist.data.repo.RotateDirection
import fr.enry.archivist.ui.share.ShareSheet
import fr.enry.archivist.ui.share.ShareViewModel
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * [initialPhoto] is the grid cell that was tapped, passed whole rather than as an id:
 * [DetailViewModel.photos] is retained across opens and can be stale (missing photos the
 * grid has since loaded, e.g. after a far jump on the timeline rail), so the pager can't
 * assume it contains the tapped photo. Until it does, the pager runs over just
 * [initialPhoto] -- same layout, same (already Coil-cached) thumbnail as the grid cell,
 * so nothing visibly changes when the real list arrives; the pager's keyed items
 * carry the position over.
 *
 * Plan step 2.12: full-screen single-photo view reached by tapping a grid cell in
 * [fr.enry.archivist.ui.timeline.TimelineScreen]. Swiping is over
 * [DetailViewModel.photos] (Room's plain timeline order), not the grid's own `Paging`
 * flow — see that field's doc.
 *
 * [swipeSource] says what to swipe over (place filter step 7): the timeline, or, opened
 * from the filtered grid, the filter's loaded photos, live, so a swipe stays inside the
 * filter, an edit or delete shows at once, and reaching the last loaded photo loads the
 * next page ([DetailViewModel.onReachedEnd]). Those photos need not be in `photos` at all.
 *
 * [onShowInTimeline], when given (opened from a search), adds "Show in timeline" to the
 * menu: leave the search and find the current photo in the unfiltered timeline.
 */
@Composable
fun DetailScreen(
    initialPhoto: PhotoEntity,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    swipeSource: DetailSwipeSource = DetailSwipeSource.Timeline,
    onShowInTimeline: ((PhotoEntity) -> Unit)? = null,
    viewModel: DetailViewModel = hiltViewModel(),
    shareViewModel: ShareViewModel = hiltViewModel(),
) {
    // The system back gesture/button has nothing else to consume here (see
    // MainActivity's own doc: no nav library, no back stack) -- without this it falls
    // through to the Activity default and exits the app instead of returning to the
    // grid. OriginalOverlay's own Dialog owns back while it's showing (a platform
    // Dialog window claims the back key ahead of the Activity), so this doesn't
    // interfere with dismissing that.
    BackHandler(onBack = onBack)

    val swipeFlow = remember(swipeSource) { viewModel.swipePhotos(swipeSource) }
    val photos by swipeFlow.collectAsStateWithLifecycle(
        initialValue = remember(swipeSource) { if (swipeSource == DetailSwipeSource.Timeline) viewModel.photos.value else emptyList() },
    )
    val details by viewModel.details.collectAsStateWithLifecycle()
    val originals by viewModel.originals.collectAsStateWithLifecycle()
    val host by viewModel.cdnHost.collectAsStateWithLifecycle()
    val deleteState by viewModel.deleteState.collectAsStateWithLifecycle()
    val repairState by viewModel.repairState.collectAsStateWithLifecycle()
    val takenAtState by viewModel.takenAtState.collectAsStateWithLifecycle()
    val rotateState by viewModel.rotateState.collectAsStateWithLifecycle()
    val locationState by viewModel.locationState.collectAsStateWithLifecycle()
    val locationAvailable by viewModel.locationAvailable.collectAsStateWithLifecycle()
    val noteState by viewModel.noteState.collectAsStateWithLifecycle()

    // DetailViewModel is retained across opens (hiltViewModel() resolves to the
    // Activity's own ViewModelStore — see the deleteState reset below for the same
    // gotcha), so a Done/Error left over from repairing a *previous* photo would
    // otherwise still be showing the moment this screen opens on a different one.
    // Unlike deleteState, nothing else here ever transitions repairState back to
    // Idle on its own (repair doesn't navigate away), so this has to do it explicitly.
    LaunchedEffect(Unit) { viewModel.dismissRepair() }
    // Same reset, same reasoning: DetailViewModel outlives a single screen visit, and
    // nothing else ever moves takenAtState back to Idle (editing a date doesn't
    // navigate away the way a delete does).
    LaunchedEffect(Unit) { viewModel.dismissTakenAt() }
    LaunchedEffect(Unit) { viewModel.dismissNote() }
    LaunchedEffect(Unit) { viewModel.dismissRotate() }
    LaunchedEffect(Unit) { viewModel.dismissLocation() }
    // "Update location" is hidden while the owner's stripLocationOnUpload is on; re-read
    // on every open, since the setting can change between visits.
    LaunchedEffect(Unit) { viewModel.refreshLocationAvailability() }

    // Latched once the list has caught up so a later removal of this photo (a delete
    // finishing, before the screen closes) doesn't swap the pager back to the placeholder.
    var listReady by remember { mutableStateOf(false) }
    val listHasInitial = photos.any { it.photoId == initialPhoto.photoId }
    if (listHasInitial) listReady = true
    val pagerPhotos = if (listReady || listHasInitial) photos else listOf(initialPhoto)
    // Only reachable once the last photo has been deleted, just before onBack fires.
    if (pagerPhotos.isEmpty()) {
        Box(modifier.fillMaxSize())
        return
    }

    // Computed once, from whichever list is showing at first composition -- a photo
    // arriving or leaving mid-session shifts indices, but the pager's `key` follows the
    // current photo through that.
    val initialPage = remember { pagerPhotos.indexOfFirst { it.photoId == initialPhoto.photoId }.coerceAtLeast(0) }
    val pagerState = rememberPagerState(initialPage = initialPage) { pagerPhotos.size }

    // `initialPage` above is an *index* into whichever list was showing at first
    // composition, and the pager can only follow a photo across a list change by key once
    // it has measured at least once. A `photos` re-emission before that (Room's window
    // shifts a lot after a long scroll) leaves the index pointing at a different photo --
    // reported as "tapped one photo, the preview opened another". So the tapped photo's
    // *identity* is tracked separately: whenever the list changes and the pager isn't on
    // it, snap back. It only follows the user (not the list) once they swipe.
    var focusedId by remember { mutableStateOf(initialPhoto.photoId) }
    LaunchedEffect(pagerPhotos) {
        val target = pagerPhotos.indexOfFirst { it.photoId == focusedId }
        if (target >= 0 && target != pagerState.currentPage) pagerState.scrollToPage(target)
    }
    // Read through rememberUpdatedState: this collector is launched once, so a plain
    // `pagerPhotos` here would be the list from first composition -- often the
    // one-photo placeholder. A swipe then resolved to no photo (or the wrong one),
    // focusedId stayed on the tapped photo, and the next `photos` re-emission (e.g. a
    // repair rewriting the row) snapped the pager back to it.
    val latestPagerPhotos by rememberUpdatedState(pagerPhotos)
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.isScrollInProgress }
            .drop(1)
            .filter { !it }
            .collect { latestPagerPhotos.getOrNull(pagerState.currentPage)?.let { focusedId = it.photoId } }
    }
    val currentPhoto = pagerPhotos.getOrNull(pagerState.currentPage.coerceIn(0, pagerPhotos.lastIndex))
    val currentDetail = currentPhoto?.let { photo -> (details[photo.photoId] as? PhotoDetailUiState.Loaded)?.detail }
    // Not uploaded yet: nothing on the server to share or delete, and no detail to load,
    // so every menu action is off (the detail-gated ones already are: [currentDetail] is
    // never loaded for it).
    val currentIsArchived = currentPhoto != null && currentPhoto.deviceUri == null

    LaunchedEffect(pagerState.currentPage, pagerPhotos.size) {
        pagerPhotos.getOrNull(pagerState.currentPage)?.let { viewModel.ensureDetail(it.photoId) }
    }
    // On the last loaded photo of a filter: load the next page, as the grid would. Re-keyed
    // on the size, so a page that lands while the user is still on the last photo asks again
    // only if the user is still at the end.
    LaunchedEffect(pagerState.currentPage, pagerPhotos.size, listReady) {
        if (listReady && pagerState.currentPage >= pagerPhotos.lastIndex) viewModel.onReachedEnd(swipeSource)
    }

    // The repair / date / rotate / location status lines describe the photo they ran on; once the
    // pager lands on a different one they'd read as if they applied to it. Keyed on the
    // photo id (not the page index) so a list re-emission after a repair or rotate,
    // which keeps the id, doesn't wipe the message that just appeared. The first
    // composition is skipped: the Unit-keyed resets above already cover it.
    var lastStatusPhotoId by remember { mutableStateOf(currentPhoto?.photoId) }
    LaunchedEffect(currentPhoto?.photoId) {
        val id = currentPhoto?.photoId
        if (id != lastStatusPhotoId) {
            lastStatusPhotoId = id
            viewModel.dismissRepair()
            viewModel.dismissTakenAt()
            viewModel.dismissRotate()
            viewModel.dismissLocation()
        }
    }

    // Plan step 2.13: once DeleteRepository.delete succeeds, the photo's Room row is
    // already gone -- staying on this screen would show a stale pager over a photo that
    // no longer exists in [photos], so leaving is the correct response to Done, not
    // something the user has to dismiss first. Resetting to Idle here (not just on the
    // next delete's InProgress) matters because DetailViewModel is retained across
    // opens: this app has no navigation library, so hiltViewModel() here resolves to the
    // Activity's own ViewModelStore, not a fresh instance per visit. Found live: without
    // this reset, deleteState stayed Done after the first delete, and the next time
    // *any* photo's DetailScreen opened, this same LaunchedEffect fired immediately on
    // the stale Done value and bounced straight back to the grid -- invisible in a
    // screenshot since it happened within the same recomposition, indistinguishable
    // from the tap doing nothing at all.
    LaunchedEffect(deleteState) {
        if (deleteState is DeleteUiState.Done) {
            viewModel.dismissDelete()
            onBack()
        }
    }

    var showDeleteDialog by remember { mutableStateOf(false) }
    var showEditTakenAtDialog by remember { mutableStateOf(false) }
    var showEditNoteDialog by remember { mutableStateOf(false) }
    var showDetailsDialog by remember { mutableStateOf(false) }
    val mediaDeleteLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val confirming = deleteState
            if (confirming is DeleteUiState.NeedsMediaConfirmation) {
                viewModel.finishMediaDelete(confirming.photoId, approved = result.resultCode == Activity.RESULT_OK)
            }
        }
    LaunchedEffect(deleteState) {
        val state = deleteState
        if (state is DeleteUiState.NeedsMediaConfirmation) {
            mediaDeleteLauncher.launch(IntentSenderRequest.Builder(state.intentSender).build())
        }
    }

    // Landscape gets the summary as a fixed-width side column so the pager can claim
    // the whole height; portrait keeps it as a fixed-height row underneath so the pager
    // claims the whole width. Fixed-*size*, not just "the non-pager side" -- MetadataPanel
    // itself scrolls internally (see its own verticalScroll) rather than growing/
    // shrinking with how much of the detail has loaded, which is what used to make the
    // pager (and therefore the photo) visibly resize and reposition between the
    // date-only loading state and the fully loaded one on every swipe.
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onBack) { Text("← Back") }
            var showMenu by remember { mutableStateOf(false) }
            // Flattened into the same anchored DropdownMenu rather than a second popup --
            // there's only one submenu in this app's menus, doesn't need general nesting
            // support, and this way it stays anchored to the same "⋮" button. Reset
            // whenever the menu itself closes, whichever way it closed.
            var showRotateSubmenu by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = { showMenu = true }) { Text("⋮") }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = {
                        showMenu = false
                        showRotateSubmenu = false
                    },
                ) {
                    if (showRotateSubmenu) {
                        DropdownMenuItem(
                            text = { Text("← Back") },
                            onClick = { showRotateSubmenu = false },
                        )
                        for ((label, direction) in
                            listOf(
                                "Rotate 90° clockwise" to RotateDirection.CLOCKWISE_90,
                                "Rotate 90° counter-clockwise" to RotateDirection.COUNTERCLOCKWISE_90,
                                "Rotate 180°" to RotateDirection.ROTATE_180,
                            )
                        ) {
                            DropdownMenuItem(
                                text = { Text(label) },
                                // Needs the full detail (renditions/encDek), not just the
                                // grid's own PhotoEntity -- RotateRepository picks the
                                // rendition to rotate from PhotoDetail.primaryRend.
                                enabled = rotateState !is RotateUiState.InProgress && currentDetail != null,
                                onClick = {
                                    showMenu = false
                                    showRotateSubmenu = false
                                    currentDetail?.let { viewModel.rotatePhoto(it, direction) }
                                },
                            )
                        }
                    } else {
                        if (onShowInTimeline != null) {
                            DropdownMenuItem(
                                text = { Text("Show in timeline") },
                                enabled = currentPhoto != null,
                                onClick = {
                                    showMenu = false
                                    currentPhoto?.let(onShowInTimeline)
                                },
                            )
                        }
                        // Sharing originals (android.md): this photo's primary rendition.
                        // Needs only the id; the share dialog fetches the detail itself.
                        DropdownMenuItem(
                            text = { Text("Share") },
                            enabled = currentIsArchived,
                            onClick = {
                                showMenu = false
                                currentPhoto?.let { shareViewModel.start(listOf(ShareRequest(it.photoId))) }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Repair thumbnails") },
                            // Needs the full detail (renditions/encDek), not just the grid's
                            // own PhotoEntity -- briefly disabled right after opening, until
                            // the LaunchedEffect above's ensureDetail() call resolves.
                            enabled = repairState !is RepairUiState.InProgress && currentDetail != null,
                            onClick = {
                                showMenu = false
                                currentDetail?.let { viewModel.repairPhoto(it) }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Rotate ▸") },
                            enabled = rotateState !is RotateUiState.InProgress && currentDetail != null,
                            onClick = { showRotateSubmenu = true },
                        )
                        DropdownMenuItem(
                            text = { Text("Edit date") },
                            enabled = takenAtState !is TakenAtUiState.InProgress && currentDetail != null,
                            onClick = {
                                showMenu = false
                                showEditTakenAtDialog = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(if (currentDetail?.note != null) "Edit note" else "Add note") },
                            enabled = noteState !is NoteUiState.InProgress && currentDetail?.noteDecryptFailed == false,
                            onClick = {
                                showMenu = false
                                showEditNoteDialog = true
                            },
                        )
                        if (locationAvailable) {
                            DropdownMenuItem(
                                text = { Text("Update location") },
                                enabled = locationState !is LocationUiState.InProgress && currentDetail != null,
                                onClick = {
                                    showMenu = false
                                    currentDetail?.let { viewModel.updateLocation(it) }
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            enabled = currentIsArchived && deleteState !is DeleteUiState.InProgress,
                            onClick = {
                                showMenu = false
                                showDeleteDialog = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Details") },
                            enabled = currentDetail != null,
                            onClick = {
                                showMenu = false
                                showDetailsDialog = true
                            },
                        )
                    }
                }
            }
        }

        if (deleteState is DeleteUiState.Error) {
            Text(
                "Couldn't delete: ${(deleteState as DeleteUiState.Error).message}",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }

        when (repairState) {
            is RepairUiState.Error ->
                Text(
                    "Couldn't repair: ${(repairState as RepairUiState.Error).message}",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            RepairUiState.Done ->
                Text(
                    "Thumbnails repaired.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            is RepairUiState.Warning ->
                // Distinct from the Error color above: this repair *succeeded* --
                // tertiary rather than error, since nothing here actually failed.
                Text(
                    (repairState as RepairUiState.Warning).message,
                    color = MaterialTheme.colorScheme.tertiary,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            RepairUiState.InProgress ->
                Text(
                    "Repairing…",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            RepairUiState.Idle -> {}
        }

        when (takenAtState) {
            is TakenAtUiState.Error ->
                Text(
                    "Couldn't save the date: ${(takenAtState as TakenAtUiState.Error).message}",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            TakenAtUiState.Done ->
                Text("Date updated.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            TakenAtUiState.InProgress ->
                Text("Saving…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            TakenAtUiState.Idle -> {}
        }

        when (rotateState) {
            is RotateUiState.Error ->
                Text(
                    (rotateState as RotateUiState.Error).message,
                    // Not always a hard failure -- RotateRepository reports a thumbnail
                    // repair failure the same way even though the original rotation
                    // itself succeeded in that case; tertiary (matching RepairUiState.Warning
                    // above) would be more accurate there, but distinguishing the two
                    // isn't worth a third RotateOutcome variant for a message that already
                    // says "rotated, but..." in that case.
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            RotateUiState.Done ->
                Text("Rotated.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            RotateUiState.InProgress ->
                Text("Rotating…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            RotateUiState.Idle -> {}
        }

        when (noteState) {
            is NoteUiState.Error ->
                Text(
                    "Couldn't save the note: ${(noteState as NoteUiState.Error).message}",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            NoteUiState.Conflict ->
                Text(
                    "This note was changed on another device. It now shows that version; edit it again if needed.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            NoteUiState.Saved ->
                Text("Note saved.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            NoteUiState.InProgress ->
                Text("Saving note…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            NoteUiState.Idle -> {}
        }

        when (locationState) {
            is LocationUiState.Error ->
                Text(
                    "Couldn't update the location: ${(locationState as LocationUiState.Error).message}",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            LocationUiState.Updated ->
                Text("Location updated.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            LocationUiState.NoPlaceNearby ->
                Text("Coordinates saved. No place nearby.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            LocationUiState.NoLocation ->
                Text("No location in this photo.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            LocationUiState.InProgress ->
                Text("Locating…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            LocationUiState.Idle -> {}
        }

        if (isLandscape) {
            Row(Modifier.weight(1f).fillMaxWidth()) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    key = { pagerPhotos[it].photoId },
                ) { page ->
                    PagerPage(photo = pagerPhotos[page], host = host, isCurrent = pagerState.currentPage == page)
                }

                currentPhoto?.let { photo ->
                    MetadataPanel(
                        state = details[photo.photoId],
                        photo = photo,
                        onViewOriginal = { rendition, encDek -> viewModel.viewOriginal(photo.photoId, encDek, rendition) },
                        onShareRendition = { rendition -> shareViewModel.start(listOf(ShareRequest(photo.photoId, rendition.renditionId))) },
                        originals = originals,
                        onEditNote = { showEditNoteDialog = true },
                        modifier = Modifier.width(SummaryPanelSize).fillMaxHeight(),
                    )
                }
            }
        } else {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                key = { pagerPhotos[it].photoId },
            ) { page ->
                PagerPage(photo = pagerPhotos[page], host = host, isCurrent = pagerState.currentPage == page)
            }

            currentPhoto?.let { photo ->
                MetadataPanel(
                    state = details[photo.photoId],
                    photo = photo,
                    onViewOriginal = { rendition, encDek -> viewModel.viewOriginal(photo.photoId, encDek, rendition) },
                    onShareRendition = { rendition -> shareViewModel.start(listOf(ShareRequest(photo.photoId, rendition.renditionId))) },
                    originals = originals,
                    onEditNote = { showEditNoteDialog = true },
                    modifier = Modifier.fillMaxWidth().height(SummaryPanelSize),
                )
            }
        }
    }

    ShareSheet(shareViewModel)

    val activeOriginal = currentDetail?.renditions?.firstNotNullOfOrNull { r -> originals[r.renditionId] }
    if (activeOriginal != null) {
        // Keyed on orientation: a Dialog opens its own separate Android Window (see the
        // class doc below for why), and that window's own size isn't remeasured when the
        // hosting Activity's configuration changes without recreating it -- confirmed
        // live, rotating with an original open left the dialog window at its old
        // (portrait) bounds, offset and too small on the new landscape screen, with
        // DetailScreen visible behind through the gap. Keying forces Compose to dispose
        // and recreate the Dialog (a fresh window, sized for the current orientation)
        // instead of trying to resize the existing one.
        key(isLandscape) {
            OriginalOverlay(
                state = activeOriginal,
                onDismiss = { currentDetail.renditions.forEach { viewModel.dismissOriginal(it.renditionId) } },
            )
        }
    }

    if (showDeleteDialog && currentPhoto != null && currentIsArchived) {
        DeleteDialog(
            onDismiss = { showDeleteDialog = false },
            onConfirm = { mode ->
                showDeleteDialog = false
                viewModel.deletePhoto(currentPhoto.photoId, mode)
            },
        )
    }

    if (showEditTakenAtDialog && currentDetail != null) {
        EditTakenAtDialog(
            currentTakenAt = currentDetail.takenAt,
            tzOffsetMin = currentDetail.tzOffsetMin,
            onDismiss = { showEditTakenAtDialog = false },
            onConfirm = { newTakenAt ->
                showEditTakenAtDialog = false
                viewModel.editTakenAt(currentDetail.photoId, newTakenAt, currentDetail.tzOffsetMin)
            },
        )
    }

    if (showEditNoteDialog && currentDetail != null) {
        EditNoteDialog(
            initialText = currentDetail.note.orEmpty(),
            onDismiss = { showEditNoteDialog = false },
            onConfirm = { text ->
                showEditNoteDialog = false
                viewModel.saveNote(currentDetail, text)
            },
        )
    }

    if (showDetailsDialog && currentDetail != null) {
        PhotoDetailsDialog(
            detail = currentDetail,
            onDismiss = { showDetailsDialog = false },
        )
    }
}

/** A pager page: the archived photo's thumbnail, or, for one not uploaded yet, the file
 * on this phone ([DevicePhotoPage]). */
@Composable
private fun PagerPage(
    photo: PhotoEntity,
    host: String?,
    isCurrent: Boolean,
) {
    val uri = photo.deviceUri
    if (uri != null) {
        DevicePhotoPage(uri = uri, mime = photo.mime, isCurrent = isCurrent)
    } else {
        ZoomableThumb(photo = photo, host = host, playPreview = isCurrent)
    }
}

/** Pinch-zoom over the 2048 rung — the "2048 thumbnail, pinch-zoom" of plan step 2.12's
 * own "Details". Zoom/pan state is local to this composable and resets whenever
 * [HorizontalPager] recomposes it for a different page (each page gets its own
 * composition slot, so there's nothing to reset explicitly). Gesture handling itself is
 * [detectPinchZoom] — see its own doc for why not `detectTransformGestures`, and
 * [OriginalOverlay]'s `Image` for the other place this same helper is used. */
@Composable
private fun ZoomableThumb(
    photo: PhotoEntity,
    host: String?,
    /** Only the pager's *current* page plays its video preview — never a neighbouring
     * page, so swiping doesn't spin up a player per page. */
    playPreview: Boolean,
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    val longestEdge = photo.thumbs.keys.maxOrNull()
    val entry = longestEdge?.let { photo.thumbs[it] }
    if (host == null || entry == null) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant))
        return
    }

    // The pinch-zoom and its transform live on the container so the preview, when one is
    // playing, zooms and pans together with the still it is drawn over.
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectPinchZoom(canPanWithOneFinger = { scale > 1f }) { zoomChange, panChange ->
                    val newScale = (scale * zoomChange).coerceIn(1f, 6f)
                    scale = newScale
                    offset = if (newScale <= 1f) Offset.Zero else offset + panChange
                }
            }
            .graphicsLayer(
                scaleX = scale,
                scaleY = scale,
                translationX = offset.x,
                translationY = offset.y,
            ),
    ) {
        AsyncImage(
            model =
                EncryptedThumbRef(
                    photoId = photo.photoId,
                    longestEdge = longestEdge,
                    url = "https://$host/thumbs/${entry.key}",
                    iv = entry.iv,
                    encDek = photo.encDek,
                ),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )
        if (playPreview) {
            photo.previewRef(host)?.let { ref -> VideoPreview(ref, Modifier.fillMaxSize(), cover = false) }
        }
    }
}

/**
 * Pinch-zoom gesture, shared by [ZoomableThumb] and the zoomed original in
 * [OriginalOverlay]. [onTransform] gets the raw per-frame zoom/pan deltas; each caller
 * owns its own scale/offset state and clamping, since the two callers clamp/reset
 * differently (or might, in the future) even though the detection logic itself doesn't.
 *
 * A second pointer always drives pan+zoom together. A *single* pointer only pans when
 * [canPanWithOneFinger] says so (each caller passes `{ scale > 1f }`) — gated, not
 * unconditional, because at `scale == 1f` a one-finger drag over [ZoomableThumb] needs
 * to fall through untouched to [HorizontalPager]'s own swipe-to-next-photo gesture.
 * Once zoomed in there's nothing left for the pager to do with that drag, so claiming it
 * for panning is what lets a zoomed photo actually be panned around with one finger
 * instead of forcing a zoom-out/zoom-back-in dance to reach a different part of it.
 *
 * **Deliberately not `detectTransformGestures`** — that function treats every
 * single-finger drag as pan unconditionally, with no way to gate it on zoom level, which
 * is exactly the [canPanWithOneFinger] check this needs. Confirmed live, not from
 * documentation: with `detectTransformGestures`, a real one-finger swipe across an
 * unzoomed thumbnail did nothing at all — the pager below it never saw the gesture.
 */
internal suspend fun PointerInputScope.detectPinchZoom(
    canPanWithOneFinger: () -> Boolean,
    onTransform: (zoomChange: Float, panChange: Offset) -> Unit,
) {
    awaitEachGesture {
        var event = awaitPointerEvent()
        while (event.changes.any { it.pressed }) {
            if (event.changes.size >= 2 || (event.changes.size == 1 && canPanWithOneFinger())) {
                onTransform(event.calculateZoom(), event.calculatePan())
                event.changes.forEach { it.consume() }
            }
            event = awaitPointerEvent()
        }
    }
}

@Composable
private fun MetadataPanel(
    state: PhotoDetailUiState?,
    photo: PhotoEntity,
    onViewOriginal: (RenditionSummary, String) -> Unit,
    onShareRendition: (RenditionSummary) -> Unit,
    originals: Map<String, OriginalUiState>,
    onEditNote: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // verticalScroll rather than growing the container: the panel's own size is fixed
    // by the caller (see the "Landscape gets the summary..." note in DetailScreen) so
    // the pager next to/above it never resizes; scrolling is what absorbs a photo with
    // more renditions than the fixed size has room for, instead of overflowing it.
    Column(
        modifier.padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when (state) {
            null, PhotoDetailUiState.Loading -> {
                Text(formatDate(photo.takenAt, photo.tzOffsetMin, approximate = false))
                if (photo.deviceUri != null) {
                    Text(stringResource(R.string.device_photo_not_uploaded), style = MaterialTheme.typography.bodySmall)
                }
            }

            is PhotoDetailUiState.Error ->
                Text("Couldn't load full details: ${state.message}", style = MaterialTheme.typography.bodySmall)

            is PhotoDetailUiState.Loaded -> {
                val detail = state.detail
                Text(
                    // "manual" is exact too -- a human explicitly set it, the opposite of
                    // approximate (design.md "Manually correcting takenAt").
                    formatDate(
                        detail.takenAt,
                        detail.tzOffsetMin,
                        approximate = detail.takenAtSrc != "exif" && detail.takenAtSrc != "manual",
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                locationRow(detail.place, detail.exif)?.let { LocationRow(it) }
                NoteBlock(detail, onEditNote)
                val camera = listOfNotNull(detail.cameraMake, detail.cameraModel).joinToString(" ")
                if (camera.isNotBlank()) Text(camera, style = MaterialTheme.typography.bodySmall)
                Text("${detail.width} × ${detail.height}", style = MaterialTheme.typography.bodySmall)
                if (detail.renditions.isNotEmpty()) {
                    val sizeBytes = primarySizeBytes(detail)
                    Text(
                        detail.renditions.joinToString(" · ") { it.label() } +
                            (sizeBytes?.let { " · ${formatBytes(it)}" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    detail.renditions.forEach { rendition ->
                        Text(rendition.fileName(), style = MaterialTheme.typography.bodySmall)
                        val busy = originals[rendition.renditionId] is OriginalUiState.Loading
                        Row {
                            TextButton(
                                onClick = { onViewOriginal(rendition, detail.encDek) },
                                enabled = !busy,
                            ) { Text(if (busy) "Loading original…" else "View original (${rendition.label()})") }
                            // This exact rendition: how a RAW, or a Live Photo's MOV, is shared.
                            TextButton(onClick = { onShareRendition(rendition) }) { Text("Share") }
                        }
                    }
                }
            }
        }
    }
}

/**
 * **A real Android [Dialog], not a same-tree `Box` overlay** — deliberately, after a
 * plain full-screen `Box` drawn as a sibling of [DetailScreen]'s own `Column` was found
 * live to *look* like a modal (the scrim visibly darkens everything behind it — Compose
 * still draws it on top) but not *behave* like one: with no `pointerInput` of its own
 * covering the whole area, Compose's hit-testing found nothing to claim a tap or drag
 * there and kept walking down to whatever else occupied that same screen position —
 * [ZoomableThumb]'s own pinch/pan gesture underneath, and even the "← Back" button one
 * level up. Confirmed live: pinching over the (visibly frontmost) original image zoomed
 * the *thumbnail page behind it* instead, and tapping where "← Back" sits navigated all
 * the way out of the screen even though the original was still showing on top of it. A
 * `Dialog` opens its own separate Android window, which the platform itself guarantees
 * captures all touch input for as long as it's showing — no amount of Compose-level
 * gesture bookkeeping in the Box underneath can reach through it, which is the actual
 * property a modal viewer needs, not just looking like one. `usePlatformDefaultWidth =
 * false` is what lets the dialog's content fill the screen rather than the platform's
 * default "shrink to content, centered" dialog sizing.
 *
 * `decorFitsSystemWindows = false` is the other half of that, and was missing until a
 * live landscape screenshot showed why: with it left at its default `true`, the
 * dialog's *window* -- a real second Android window, not just this Box -- lays itself
 * out clear of the status/navigation bars the same way a plain (non-edge-to-edge)
 * activity would, leaving a real gap around the edges where the underlying,
 * genuinely-edge-to-edge (`MainActivity.enableEdgeToEdge()`) [DetailScreen] showed
 * through the 90%-opacity scrim -- narrow and easy to miss in portrait (a thin sliver
 * above the gesture bar) but wide in landscape, where a 3-button nav bar can occupy an
 * entire side and the gap read as "the image is offset". `false` here makes the dialog
 * genuinely edge-to-edge like the rest of the app, matching window insets rather than
 * avoiding them -- see the `← Back` button below for the one place that then needs its
 * own inset padding back.
 */
@Composable
private fun OriginalOverlay(
    state: OriginalUiState,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.9f)),
            contentAlignment = Alignment.Center,
        ) {
            when (state) {
                is OriginalUiState.Loading -> CircularProgressIndicator()
                is OriginalUiState.Error ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Couldn't load the original: ${state.message}")
                        TextButton(onClick = onDismiss) { Text("← Back") }
                    }
                is OriginalUiState.Ready -> {
                    val isVideo = state.mime.startsWith("video/")
                    val bitmap =
                        remember(state.bytes, isVideo) {
                            if (isVideo) null else state.bytes?.let { decodeOrientedBitmap(it) }
                        }
                    var scale by remember { mutableFloatStateOf(1f) }
                    var offset by remember { mutableStateOf(Offset.Zero) }
                    // A Box, not a Column with ← Back stacked above the image: a Column
                    // gives each unweighted child the parent's full incoming height, so
                    // the image (fillMaxSize) got the *whole* screen height stacked below
                    // the back row instead of the remainder -- its layout bounds ran
                    // past the bottom of the screen by the back row's height, and since
                    // ContentScale.Fit centers within those (too-tall, too-low) bounds,
                    // the visible image ended up offset and clipped. Confirmed live,
                    // exactly matching the reported bug -- barely visible in portrait
                    // (the back row is a small fraction of a tall screen) but obvious in
                    // landscape, where it's a much bigger fraction of the short screen.
                    // A Box with the image filling it and ← Back layered on top as an
                    // overlay gives the image the true full-screen bounds either way.
                    Box(Modifier.fillMaxSize()) {
                        if (isVideo) {
                            // No pinch-zoom here -- PlayerView owns its own touch
                            // surface (playback controls, scrubbing), and there's no
                            // "zoomed video" concept the way there is for a still image.
                            state.file?.let { VideoPlayer(file = it, modifier = Modifier.fillMaxSize()) }
                        } else if (bitmap != null) {
                            // Same pinch-zoom as ZoomableThumb (see detectPinchZoom's
                            // doc) -- this is the actual "zoom the original" behavior
                            // the previous, pass-through-broken overlay never really
                            // offered: what looked like zooming the original was
                            // always zooming the thumbnail page behind it.
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier =
                                    Modifier
                                        .fillMaxSize()
                                        .pointerInput(Unit) {
                                            detectPinchZoom(canPanWithOneFinger = { scale > 1f }) { zoomChange, panChange ->
                                                val newScale = (scale * zoomChange).coerceIn(1f, 6f)
                                                scale = newScale
                                                offset = if (newScale <= 1f) Offset.Zero else offset + panChange
                                            }
                                        }
                                        .graphicsLayer(
                                            scaleX = scale,
                                            scaleY = scale,
                                            translationX = offset.x,
                                            translationY = offset.y,
                                        ),
                            )
                        } else {
                            // A RAW/sidecar rendition (CR3, DNG, XMP...) has no format
                            // Android's own Bitmap decoder understands -- this is a
                            // real, expected outcome for those, not a bug. design.md
                            // doesn't specify an in-app RAW viewer, so this is as far
                            // as this step goes for that case.
                            Text("This file's format can't be previewed in-app.", modifier = Modifier.align(Alignment.Center))
                        }
                        // decorFitsSystemWindows = false above means this window no
                        // longer clears the status bar for free (see the class doc) --
                        // without this, ← Back renders under the clock/battery icons
                        // again, the same problem the pre-Dialog Box overlay had.
                        // TopStart, not TopEnd: consistency with DetailScreen's and
                        // TimelineScreen's own top bars, both of which put back
                        // navigation on the left.
                        Row(
                            modifier = Modifier.align(Alignment.TopStart).statusBarsPadding(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = onDismiss) { Text("← Back") }
                            Text(state.fileName, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

/** The geometric transform that undoes a given EXIF `Orientation` tag value, as plain
 * rotation/flip data rather than an `android.graphics.Matrix` -- keeps [exifTransform]
 * itself testable on a bare JVM with no Android framework involved, same convention as
 * [DetailFormattingTest]'s pure helpers. Null for [ExifInterface.ORIENTATION_NORMAL]/
 * [ExifInterface.ORIENTATION_UNDEFINED], i.e. "no correction needed". */
internal data class ExifTransform(
    val rotationDegrees: Float,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
)

internal fun exifTransform(orientation: Int): ExifTransform? =
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransform(rotationDegrees = 90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransform(rotationDegrees = 180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransform(rotationDegrees = 270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransform(rotationDegrees = 0f, flipHorizontal = true)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTransform(rotationDegrees = 0f, flipVertical = true)
        ExifInterface.ORIENTATION_TRANSPOSE -> ExifTransform(rotationDegrees = 90f, flipHorizontal = true)
        ExifInterface.ORIENTATION_TRANSVERSE -> ExifTransform(rotationDegrees = 270f, flipHorizontal = true)
        else -> null
    }

/** [BitmapFactory] decodes strictly in on-disk pixel order and never consults EXIF, so
 * a photo whose sensor was rotated relative to storage (the common case for a phone
 * held in portrait) comes back sideways or upside down unless the `Orientation` tag is
 * applied by hand -- this is that step, run once on the full-size original the same way
 * `androidx.exifinterface` is already used for capture-time metadata in
 * [fr.enry.archivist.domain.ExifExtractor]. Coil/[AsyncImage] (the grid/pager
 * thumbnails) apply this for you; `BitmapFactory` alone does not, which is what made
 * this overlay -- the one place still calling it directly -- the one place orientation
 * needed handling explicitly. */
private fun decodeOrientedBitmap(bytes: ByteArray): Bitmap? {
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    val orientation =
        ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    val transform = exifTransform(orientation) ?: return bitmap
    val matrix =
        Matrix().apply {
            postRotate(transform.rotationDegrees)
            if (transform.flipHorizontal) postScale(-1f, 1f)
            if (transform.flipVertical) postScale(1f, -1f)
        }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

/** [MetadataPanel]'s fixed footprint: its height in portrait (stacked below the pager),
 * its width in landscape (beside the pager). One constant for both, since either way
 * it's the dimension along which the panel and the pager compete for space -- fixed so
 * loading more detail (or a fatter rendition list) never resizes the pager, only makes
 * the panel itself scroll. */
internal val SummaryPanelSize = 200.dp

internal fun RenditionSummary.label(): String = if (role == "raw") "RAW" else extensionLabels[ext.lowercase()] ?: ext.uppercase()

/** [path] is `"<folderUri>/<displayName>"` (`UploadRepository`'s own `PostUploadRequest.path`)
 * — the basename is the on-device file name a user actually recognizes, unlike the
 * folder-qualified full path. */
internal fun RenditionSummary.fileName(): String = path.substringAfterLast('/')

internal val extensionLabels =
    mapOf(
        "jpg" to "JPEG",
        "jpeg" to "JPEG",
        "heic" to "HEIC",
        "heif" to "HEIF",
        "png" to "PNG",
        "webp" to "WebP",
        "mp4" to "MP4",
        "mov" to "MOV",
    )

/** The primary rendition's size when known, else the largest rendition's -- there's no
 * single obviously-right answer for "the" size of a multi-rendition asset, and the
 * primary is the one the grid/detail image itself actually shows. */
internal fun primarySizeBytes(detail: PhotoDetail): Long? =
    detail.renditions.find { it.renditionId == detail.primaryRend }?.plainBytes
        ?: detail.renditions.maxByOrNull { it.plainBytes }?.plainBytes

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var unitIndex = 0
    while (value >= 1024.0 && unitIndex < units.lastIndex) {
        value /= 1024.0
        unitIndex++
    }
    return String.format(Locale.getDefault(), "%.1f %s", value, units[unitIndex])
}

internal val DATE_FORMATTER = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.getDefault())

/** Plan step 2.12's own "Done when": an approximate-date marker whenever the date
 * didn't come from EXIF ([approximate]). Local time via [tzOffsetMin], matching the
 * grid's own local-day grouping (`TimelineViewModel.localDate`), not UTC. */
internal fun formatDate(
    takenAt: String,
    tzOffsetMin: Int,
    approximate: Boolean,
): String {
    val formatted = Instant.parse(takenAt).atOffset(ZoneOffset.ofTotalSeconds(tzOffsetMin * 60)).format(DATE_FORMATTER)
    return if (approximate) "$formatted (approximate)" else formatted
}

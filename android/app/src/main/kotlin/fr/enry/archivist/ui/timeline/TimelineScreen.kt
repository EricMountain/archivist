package fr.enry.archivist.ui.timeline

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import fr.enry.archivist.share.ShareRequest
import fr.enry.archivist.ui.search.OverlayEffect
import fr.enry.archivist.ui.search.noteStatusLine
import fr.enry.archivist.ui.search.OverlayEvent
import fr.enry.archivist.ui.search.OverlayMode
import fr.enry.archivist.ui.search.PlaceFilter
import fr.enry.archivist.ui.search.PlaceSearchViewModel
import fr.enry.archivist.ui.search.SuggestionPanel
import fr.enry.archivist.ui.search.overlayHandlesBack
import fr.enry.archivist.ui.search.reduceOverlay
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.runtime.DisposableEffect
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import fr.enry.archivist.R
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemContentType
import androidx.paging.compose.itemKey
import coil3.compose.AsyncImage
import fr.enry.archivist.crypto.EncryptedThumbRef
import androidx.compose.runtime.snapshots.Snapshot
import fr.enry.archivist.data.local.db.PhotoEntity
import fr.enry.archivist.data.local.db.TimelineKey
import fr.enry.archivist.data.local.db.deviceUri
import fr.enry.archivist.data.local.db.isDevicePhotoId
import fr.enry.archivist.data.local.db.localDate
import fr.enry.archivist.data.repo.TimelineBounds
import fr.enry.archivist.data.repo.TimelineHistogram
import fr.enry.archivist.ui.detail.DetailScreen
import fr.enry.archivist.ui.detail.DetailSwipeSource
import fr.enry.archivist.ui.onboarding.EnrolmentScreen
import fr.enry.archivist.ui.onboarding.EnrolmentUiState
import fr.enry.archivist.ui.onboarding.EnrolmentViewModel
import fr.enry.archivist.ui.onboarding.PermissionOnboardingScreen
import fr.enry.archivist.ui.settings.SettingsScreen
import java.time.LocalDate
import androidx.compose.runtime.snapshotFlow
import fr.enry.archivist.ui.preview.GRID_PREVIEW_SETTLE_MS
import fr.enry.archivist.ui.preview.VideoPreview
import fr.enry.archivist.ui.preview.previewRef
import fr.enry.archivist.ui.preview.selectPlayingIndices
import fr.enry.archivist.ui.share.ShareSheet
import fr.enry.archivist.ui.share.ShareUiState
import fr.enry.archivist.ui.share.ShareViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull

/** The rung shown in the grid — matches [fr.enry.archivist.sync.Thumbnailer]'s smallest
 * rung, per android.md's "load the 256 thumbnail for instant paint". */
internal const val GRID_THUMB_SIZE = 256

/** How long after a jump the `jumpCompleted` collector keeps reasserting the scroll
 * position at all. Bounded so it stops fighting the user's own scrolling once real
 * browsing resumes — an ordinary `APPEND` from scrolling also changes `itemCount`, and
 * that must not get snapped back to the top. Comfortably longer than a jump's own
 * settle time in practice (page loads observed finishing within a few hundred ms). */
private const val JUMP_SCROLL_SETTLE_WINDOW_MS = 2000L

/** The longest a jump's pin waits for its landing to arrive in the list before giving up. */
private const val JUMP_LANDING_WAIT_MS = 10_000L

/** The narrowest a grid cell gets; the column count is as many as fit the width. */
private val GRID_MIN_CELL = 96.dp

/**
 * Plan step 2.11: the justified-grid timeline, Paging 3 over Room. Reuses
 * [EnrolmentScreen] wholesale for the locked state's "unlock action" (its own
 * `determineStep()` already tries a silent unlock first) rather than building a second
 * unlock ceremony — see [TimelineViewModel.locked]'s doc for why this screen is what
 * actually checks the master key continuously, rather than trusting a one-shot flag
 * from further up the tree.
 *
 * `MainActivity`'s `ArchivistApp` mounts this screen exactly once, right after sign-in,
 * and never unmounts it again for the rest of the process (see its own doc for why that
 * used to be split into a separate `unlocked` boolean gating a second, separately-
 * mounted `EnrolmentScreen`, and why that split was removed 2026-09-26): everything
 * from "signed in but not yet unlocked" through "unlocked and loaded" is this screen's
 * own concern from here on, including the `PermissionOnboardingScreen` gate further
 * down, not something the caller decides by remounting a different screen underneath.
 */
@OptIn(kotlinx.coroutines.FlowPreview::class, ExperimentalLayoutApi::class)
@Composable
fun TimelineScreen(
    onSessionEnded: () -> Unit,
    contentPadding: PaddingValues = PaddingValues(),
    modifier: Modifier = Modifier,
    viewModel: TimelineViewModel = hiltViewModel(),
) {
    // Every branch but the grid's own CONTENT state sits inside the caller's insets; the
    // grid goes edge to edge, in immersive mode (see [TimelineGrid]).
    val padded = modifier.padding(contentPadding)
    val locked by viewModel.locked.collectAsStateWithLifecycle()

    // hiltViewModel() here resolves to the *same* EnrolmentViewModel instance the
    // original sign-in flow created -- this app has no navigation library, so every
    // call site is keyed only by class name against MainActivity's own ViewModelStore
    // (see AGENTS.md's "hiltViewModel() ... resolves to the Activity's own
    // ViewModelStore" note, same bug class as DetailViewModel's dismissDelete()). Its
    // uiState can therefore still read Unlocked from *before* this lock, and init{}
    // won't rerun on a cached instance -- so this screen has to force a fresh
    // checkStep() itself rather than trust the stale state, or the app hangs on a
    // spinner forever with nothing left to re-check it. checkStep() is what actually
    // re-populates MasterKeyHolder; onUnlocked is deliberately a no-op here since
    // TimelineViewModel.locked flipping back to false (once checkStep() succeeds) is
    // what un-mounts the EnrolmentScreen delegation below on its own.
    //
    // Obtained -- and its state collected -- unconditionally now, not just while
    // locked, so the "Checking"/"Unlocked" sub-states can share the exact same spinner
    // call as the timeline's own loading state further down instead of each mounting
    // their own separate `CircularProgressIndicator`. See [enrolmentIsSpinning]'s own
    // doc for why that sharing is the actual point, not just a style choice.
    val enrolmentViewModel: EnrolmentViewModel = hiltViewModel()
    val enrolmentState by enrolmentViewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(locked) { if (locked) enrolmentViewModel.checkStep() }
    LaunchedEffect(enrolmentState) {
        if (enrolmentState is EnrolmentUiState.SessionExpired) {
            enrolmentViewModel.sessionExpiredHandled()
            onSessionEnded()
        }
    }

    // `Checking` (a silent-unlock attempt in flight) and `Unlocked` (the one-frame
    // terminal state before `TimelineViewModel.locked` itself catches up and flips this
    // screen's own `locked` false) are the only two `EnrolmentUiState`s that render as a
    // bare spinner inside `EnrolmentScreen` -- every other one (recovery code entry, a
    // device-unlock prompt, a network error, ...) needs its own real screen and stays
    // delegated to it below. Folding just these two into this screen's own spinner
    // (further down) instead is what actually makes the unlock-then-load spinner
    // sequence read as one spinner: reported live 2026-09-26 that even after the two
    // were positioned identically (previous pass), they still looked like two distinct
    // spinners -- because they were two distinct `CircularProgressIndicator`
    // composables, each inside its own separately-mounted subtree (one in
    // `EnrolmentScreen`'s own composition, one in this screen's), so each restarted its
    // indeterminate rotation animation from scratch on mount, a visible jump in the
    // spinning arc even at the same screen position. Routing both phases through one
    // shared call site that's never unmounted between them keeps that animation running
    // continuously instead.
    val enrolmentIsSpinning = locked && (enrolmentState is EnrolmentUiState.Checking || enrolmentState is EnrolmentUiState.Unlocked)
    if (locked && !enrolmentIsSpinning) {
        EnrolmentScreen(onUnlocked = {}, modifier = padded, viewModel = enrolmentViewModel)
        return
    }

    // Plan step 2.19's media/notification permission gate. Wrapped around this whole
    // remaining tail (rather than from `ArchivistApp`, which used to wrap this screen
    // from outside) so it applies to both the shared spinner right below and the real
    // grid further down, but *not* the `EnrolmentScreen` delegation just above -- a
    // real, interactive form (recovery code entry, device-unlock prompt, ...) still
    // never gets permission prompts stacked on top of it, matching plan step 2.19's own
    // "not any earlier" than actually needed. The one deliberate, narrow change from
    // before: permissions can now first be requested a little earlier than strict
    // confirmed-unlock -- as early as `enrolmentIsSpinning`'s brief, non-interactive
    // silent-unlock-attempt window -- rather than only once `TimelineViewModel.locked`
    // itself flips false. That's the direct cost of `PermissionOnboardingScreen` no
    // longer living at `ArchivistApp`'s own level: see this function's own top-of-file
    // doc and [enrolmentIsSpinning]'s for why keeping it there was the actual remaining
    // spinner-continuity gap, reported live 2026-09-26 a second time -- `ArchivistApp`
    // used to mount a *second*, separately-composed `EnrolmentScreen` (and, behind it,
    // its own `PermissionOnboardingScreen`) before ever reaching this screen at all, so
    // even a perfectly unified spinner in here still looked like two spinners next to
    // that separate mount. The early exits below are `return@PermissionOnboardingScreen`
    // rather than the bare `return`s they were before this wrapper existed -- a plain
    // `return` from inside this lambda would try to return from `TimelineScreen` itself,
    // which only compiles if `PermissionOnboardingScreen` is `inline`, and it isn't (no
    // need to be: a labelled return out of just this lambda has the identical effect,
    // since the wrapper call is already the last thing `TimelineScreen` does).
    PermissionOnboardingScreen(modifier = padded) {
        // Collected unconditionally -- even while locked, during `enrolmentIsSpinning`
        // -- for the same reason: per `TimelineViewModel.locked`'s own doc, the lock
        // exists purely so thumbnails (which *do* need the master key) are never shown
        // undecryptable, not because metadata fetching needs it. Starting the fetch
        // immediately rather than waiting for unlock to resolve overlaps the two waits
        // instead of serialising them (metadata is often ready before the unlock
        // ceremony finishes), on top of being what lets the loading state below share
        // the spinner used during `enrolmentIsSpinning` in the first place.
        val items = viewModel.timeline.collectAsLazyPagingItems()
        val host by viewModel.cdnHost.collectAsStateWithLifecycle()
        val bounds by viewModel.bounds.collectAsStateWithLifecycle()
        val histogram by viewModel.histogram.collectAsStateWithLifecycle()
        // Timeline place filter (steps 4-6): the filtered grid's pages, collected alongside
        // the unfiltered ones, which keep collecting (F10) so clearing the filter shows
        // the unfiltered grid exactly where it was.
        val filteredItems = viewModel.filteredTimeline.collectAsLazyPagingItems()
        val activeFilter by viewModel.activeFilter.collectAsStateWithLifecycle()
        val filteredRail by viewModel.filteredRail.collectAsStateWithLifecycle()

        // LazyPagingItems starts at NotLoading(false)/itemCount==0 -- the same shape a
        // verified-empty library has -- until the LaunchedEffect inside
        // collectAsLazyPagingItems actually begins collecting the Flow, so without this
        // the "No photos yet." text flashed on every cold start before the real load
        // began (see timelineContentState's own doc). Hoisted at this level, same
        // reasoning as gridState just below: a Settings or Detail round trip un-mounts
        // TimelineGrid, and a `remember` scoped there would forget a real Loading was
        // already observed and get stuck re-showing the spinner forever instead of
        // resolving to "No photos yet." once the genuinely-empty result already
        // arrived. One-way by construction: it only ever reads the current LoadState
        // and latches true, never resets to false.
        //
        // Reads `source`/`mediator` directly rather than the convenience `refresh`
        // field -- see timelineContentState's own doc for why `refresh` alone isn't
        // enough here either.
        var hasStartedLoading by remember { mutableStateOf(false) }
        items.loadState.let { state ->
            if (state.source.refresh is LoadState.Loading || state.mediator?.refresh is LoadState.Loading) {
                hasStartedLoading = true
            }
        }

        val loadState = items.loadState
        val contentState = timelineContentState(items.itemCount, loadState.source.refresh, loadState.mediator?.refresh, hasStartedLoading)

        // Rendered full-screen with no top bar, deliberately matching EnrolmentScreen's
        // own "Checking" spinner (same `modifier`, same plain full-size centering, same
        // shared call site as [enrolmentIsSpinning] above falls through to) rather than
        // nesting it below the 3-dot-menu Row the way TimelineGrid's other three states
        // are -- that Row eats real height, so a loading spinner rendered there used to
        // sit visibly lower than the unlock spinner shown right before it. Checked
        // here, before the DetailScreen/Settings branches below, for the same reason
        // `enrolmentIsSpinning` is checked before them further up: while either spinner
        // condition holds, this screen must never fall through to Detail/Settings even
        // if `selectedPhoto`/`showSettings` happen to still be `true` from before a
        // relock (both survive a lock cycle, since they're `remember`ed at this
        // composable's own top level, not reset by it).
        //
        // Reported live 2026-09-26 that even once the two spinners were positioned
        // identically (previous pass), they still read as two distinct spinners --
        // because they were, literally: two different `CircularProgressIndicator`
        // composables in two different subtrees, each restarting its indeterminate
        // rotation animation from scratch on mount. `enrolmentIsSpinning || contentState
        // == LOADING` is one shared boolean gating one shared call, so once true it
        // stays the same composition node across the whole locked-spinning ->
        // unlocked-loading transition -- no unmount, no animation restart, actually one
        // continuous spinner rather than two aligned ones. Narrowly safe to keep this
        // simple (no extra latch needed): [hasStartedLoading] only ever flips true once
        // per mount, so `contentState` can only be `LOADING` on its own (rather than via
        // `enrolmentIsSpinning`) once per lock cycle too -- not something that recurs
        // mid-browsing with the top bar already up.
        if (enrolmentIsSpinning || contentState == TimelineContentState.LOADING) {
            Box(padded.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@PermissionOnboardingScreen
        }

        // Hoisted above the selectedPhotoId branch below (rather than left for
        // LazyVerticalGrid to create its own default one down in TimelinePhotoGrid) so
        // it survives a round trip through DetailScreen: a composable that leaves
        // composition entirely -- which TimelineGrid does whenever DetailScreen is
        // showing, since the `return` below skips over it -- has its own `remember`ed
        // state discarded and recreated from scratch next time, which without this
        // hoist reset scroll position to the top on every "open a photo, then back
        // out".
        val gridState = rememberLazyGridState()

        // The column count is fixed from the window width here, rather than left to
        // GridCells.Adaptive at measure time, because the lead has to be known *before* the
        // grid first lays out — see leadingCells. The same count Adaptive(GRID_MIN_CELL)
        // would pick: the grid runs edge to edge.
        val columns =
            with(LocalDensity.current) {
                (LocalWindowInfo.current.containerSize.width / GRID_MIN_CELL.toPx()).toInt().coerceAtLeast(1)
            }
        val ranks = remember(histogram) { histogram?.let(::HistogramRanks) }
        // Carried over from the previous list whenever the two share a photo (see
        // carriedLead); from the histogram only for a fresh window.
        val leadTracker = remember { LeadTracker() }
        val ids = items.itemSnapshotList.items.map { it.photoId }
        val staysAtNewest = rememberStaysAtNewest(gridState, ids)
        val lead =
            leadTracker.leadFor(ids, columns, atNewest = staysAtNewest) {
                leadingCells(items.itemCount, columns, ranks) { i -> items.peek(i)?.localDate() }
            }

        // The filtered grid's own state (plan step 5), hoisted for the same Detail round
        // trip. A new set of places is a new grid at its newest photo (F10); a change of
        // query that selects the same places keeps the grid where it is.
        val filterActive = activeFilter != null
        val filterKeys = activeFilter?.streamKeys
        val filteredGridState = remember(filterKeys) { LazyGridState() }
        // The lead from the loaded part's own histogram: it is a prefix of the selection,
        // newest first, so its day ranks are the selection's.
        val filteredRanks = remember(filteredRail?.loaded) { filteredRail?.loaded?.let(::HistogramRanks) }
        val filteredLeadTracker = remember(filterKeys) { LeadTracker() }
        val filteredLead =
            if (!filterActive) {
                0
            } else {
                filteredLeadTracker.leadFor(filteredItems.itemSnapshotList.items.map { it.photoId }, columns) {
                    leadingCells(filteredItems.itemCount, columns, filteredRanks) { i -> filteredItems.peek(i)?.localDate() }
                }
            }

        // A jumped-to window *starts* at the requested instant (TimelineJumpCoordinator), so
        // landing on it used to just mean "go to index 0" once the window was committed to
        // Room. That stopped being true once `TimelineRemoteMediator.loadNewerThanCache`
        // (PREPEND) is taken into account: it inserts newer content *ahead* of the landing by
        // design (so a jumped-to position can be scrolled back out of toward the present, per
        // that mediator's own doc), and — confirmed live, 2026-09-13 — it can start doing so
        // within a couple of hundred milliseconds of the landing committing, sometimes before
        // the very first `scrollToItem` here even runs. "Index 0" is a moving target once
        // that's happening; the landing's *own* identity isn't. [landingIndex] finds where
        // the landing photo currently sits (a bounded `peek`-only scan, never triggers a
        // load) and this scrolls there instead of blindly to 0 — so PREPEND growing the
        // window ahead of it no longer matters at all, rather than being raced against.
        //
        // Deliberately a one-shot event rather than a LaunchedEffect keyed on load state,
        // too: keying on items.itemCount re-ran this on every page that loaded afterwards,
        // yanking the grid back mid-scroll.
        // The live landing, held for JUMP_SCROLL_SETTLE_WINDOW_MS after a jump. A jump's
        // fresh PagingData streams in over several page loads, not one shot, and PREPEND
        // inserts newer content ahead of the landing too, so the landing's index keeps
        // moving for a while. Reported live as "Latest doesn't quite get me to the top", and
        // (2026-09-13) as "the timeline jumps off to a random place" on release.
        //
        // The grid is held there from composition (PinGridTo), which re-requests the
        // landing's current index in the same frame as each list change. This used to be a
        // coroutine re-scrolling on every itemCount change, which always ran a frame late:
        // each page load was drawn once at the stale index before being corrected (logged
        // 2026-09-29: top row 01-24 → 01-25 → 01-31 → 02-06 → 01-13 → back, over ~1.5s),
        // which read as "it takes two moves to settle".
        //
        // Bounded, and dropped the moment the user scrolls the grid themselves: an APPEND
        // from ordinary browsing also changes the list, and must not snap back to the
        // landing. (Requests don't count as scrolling — only a real drag or fling does.)
        //
        // The collector only records the landing: `_jumpCompleted.emit` suspends on it,
        // under the lock every scrub in a drag shares, so it must return at once.
        //
        // A filtered landing (place filter step 6) holds the filtered grid, never the
        // unfiltered one, which keeps its position for when the filter is cleared (F10).
        var pinnedJump by remember { mutableStateOf<JumpLanding?>(null) }
        val filteredGridNow by rememberUpdatedState(filteredGridState)
        LaunchedEffect(Unit) {
            viewModel.jumpCompleted.collect { jump ->
                // A mid-drag scrub into a real day is placed by TimelineScrollbar itself,
                // continuously, from the finger's live position within the day. Landing
                // it here as well — on the day's first photo — is what made dragging the
                // rail snap from one day to the next.
                if (jump.scrub && jump.position.day != null) return@collect
                pinnedJump = jump
            }
        }
        LaunchedEffect(pinnedJump) {
            val jump = pinnedJump ?: return@LaunchedEffect
            val filtered = jump.mode == TimelineMode.FILTERED
            val jumpItems = if (filtered) filteredItems else items
            val jumpGrid = if (filtered) filteredGridNow else gridState
            // The settle window starts once the landing is actually in the list, not when
            // it's announced — a slow fetch could otherwise use it all up before there was
            // anything to hold.
            withTimeoutOrNull(JUMP_LANDING_WAIT_MS) {
                snapshotFlow { landingIndex(jumpItems, jump.focus ?: jump.landing) != null }.first { it }
            }
            withTimeoutOrNull(JUMP_SCROLL_SETTLE_WINDOW_MS) {
                snapshotFlow { jumpGrid.isScrollInProgress }.first { it }
            }
            pinnedJump = null
        }
        // A filtered landing that outlived its filter has nothing left to hold.
        pinnedJump?.takeIf { it.mode == TimelineMode.UNFILTERED || filterActive }?.let { jump ->
            val filtered = jump.mode == TimelineMode.FILTERED
            val jumpItems = if (filtered) filteredItems else items
            // Nothing is requested until the landing is actually in the list. The landing
            // usually arrives before the rebuilt pager's first page does, and this used to
            // fall back to "the top" meanwhile — which scrolled the *old* list to its top
            // for a frame or more: a flash of a completely different part of the timeline
            // (logged 2026-09-29: the old list jumped to 26 Sep, 250ms before the jump's
            // 22 Nov window arrived).
            val jumpLead = if (filtered) filteredLead else lead
            PinGridTo(
                gridState = if (filtered) filteredGridState else gridState,
                target = landingTarget(jumpItems, jump.landing, jump.position, jump.focus, columns, jumpLead),
                lead = jumpLead,
                photoIdAt = { i -> if (i in 0 until jumpItems.itemCount) jumpItems.peek(i)?.photoId else null },
            )
        }

        // After PinGridTo: a landing held at the present must give way too. Requested from
        // composition, like it, so no frame shows the old position.
        if (staysAtNewest) gridState.requestScrollToItem(0)

        // Tells the paging source where the grid is, for its next restart: the middle
        // photo of the last layout, which Paging's own anchor (the last cell *read*) isn't
        // — see TimelineJumpCoordinator.viewportKey. Not while a jump holds the grid: it
        // is then still showing the list being left, and the landing is the anchor.
        // The cell's key is checked against the list, so a layout of a list since
        // replaced reports nothing.
        LaunchedEffect(gridState, items) {
            snapshotFlow {
                if (pinnedJump != null) return@snapshotFlow null
                val visible = gridState.layoutInfo.visibleItemsInfo
                val middle = visible.getOrNull(visible.size / 2) ?: return@snapshotFlow null
                Snapshot.withoutReadObservation {
                    middle.index
                        .takeIf { it < items.itemCount }
                        ?.let(items::peek)
                        ?.takeIf { it.photoId == middle.key }
                        ?.let { TimelineKey(it.takenAt, it.photoId) }
                }
            }.filterNotNull().distinctUntilChanged().collect(viewModel::onViewport)
        }

        // Plan step 2.12: which photo the detail screen is open on, if any. Plain local
        // state, not a nav-library back stack -- this app has none yet (see MainActivity's
        // own note), same pattern every other screen transition here already uses.
        // The whole entity, not just its id: DetailScreen shows this photo's own thumbnail
        // while its swipe list catches up (see DetailScreen's initialPhoto doc).
        var selectedPhoto by remember { mutableStateOf<PhotoEntity?>(null) }
        // Opened from the filtered grid: the filter's loaded photos, live (place filter
        // step 7), so a swipe stays inside the filter and loads more at its end.
        var detailSource by remember { mutableStateOf<DetailSwipeSource>(DetailSwipeSource.Timeline) }
        // "Show in timeline" from a photo opened in filter mode: the photo to find once the
        // grid is back (the LaunchedEffect after dispatch below).
        var showInTimeline by remember { mutableStateOf<PhotoEntity?>(null) }
        // Plan step 2.14: Settings (which now also hosts Trash — see its own doc) is the
        // permanent entry point 2.13 deferred. Same "standalone screen, plain local
        // toggle" pattern as selectedPhotoId above.
        var showSettings by remember { mutableStateOf(false) }
        // Place filter step 4: the `⋮` menu's state, A/B/C (see reduceOverlay). Above the
        // Detail and Settings branches, so it outlives them.
        var overlayMode by remember { mutableStateOf(OverlayMode.COLLAPSED) }
        val searchViewModel: PlaceSearchViewModel = hiltViewModel()

        val openPhoto = selectedPhoto
        if (openPhoto != null) {
            // A repair's own effect on the grid (re-settling on the repaired photo) is
            // handled independently of this navigation -- see
            // TimelineJumpCoordinator.stageAndAnnounceLanding's own doc -- so this stays the
            // plain "close the screen" it always was, with no repair-awareness needed here.
            DetailScreen(
                initialPhoto = openPhoto,
                onBack = { selectedPhoto = null },
                modifier = padded,
                swipeSource = detailSource,
                onShowInTimeline =
                    if (detailSource is DetailSwipeSource.Filter) {
                        { photo ->
                            selectedPhoto = null
                            showInTimeline = photo
                        }
                    } else {
                        null
                    },
            )
            return@PermissionOnboardingScreen
        }

        if (showSettings) {
            SettingsScreen(onBack = { showSettings = false }, onSessionEnded = onSessionEnded, modifier = padded)
            return@PermissionOnboardingScreen
        }

        // The grid is edge to edge and immersive while it is CONTENT, and always in filter
        // mode (whose loading and empty states come and go as you type: the bars mustn't);
        // the unfiltered spinner, error and empty states keep their normal bars, so the
        // menu button clears them.
        val immersive = filterActive || contentState == TimelineContentState.CONTENT
        if (immersive) ImmersiveSystemBars()
        val cutoutTop = WindowInsets.displayCutout.asPaddingValues().calculateTopPadding()
        val topInset = if (immersive) cutoutTop else contentPadding.calculateTopPadding()

        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val imeVisible = WindowInsets.isImeVisible
        val focusRequester = remember { FocusRequester() }
        val selection by searchViewModel.selection.collectAsStateWithLifecycle()
        val vocabularyStatus by searchViewModel.status.collectAsStateWithLifecycle()
        val hasPlaces by searchViewModel.hasPlaces.collectAsStateWithLifecycle()
        val notesUnlocked by searchViewModel.notesUnlocked.collectAsStateWithLifecycle()

        fun dispatch(event: OverlayEvent) {
            val transition = reduceOverlay(overlayMode, activeFilter != null, event)
            overlayMode = transition.mode
            for (effect in transition.effects) {
                when (effect) {
                    OverlayEffect.APPLY_NOW -> viewModel.applyNow()
                    OverlayEffect.CLEAR_FILTER -> {
                        viewModel.clearFilter()
                        searchViewModel.reset()
                    }
                    OverlayEffect.REVALIDATE -> searchViewModel.revalidate()
                    // MenuPanel focuses the field itself on entering C.
                    OverlayEffect.FOCUS_FIELD -> Unit
                    OverlayEffect.HIDE_KEYBOARD -> {
                        focusManager.clearFocus()
                        keyboard?.hide()
                    }
                    OverlayEffect.OPEN_SETTINGS -> showSettings = true
                    OverlayEffect.START_SELECTION -> viewModel.startSelecting()
                }
            }
        }

        // "Show in timeline": move the unfiltered grid to the photo first, then clear the
        // filter, so the filtered grid stays up meanwhile rather than the unfiltered one
        // flashing at its old position. A failed jump (offline, photo not cached) leaves
        // the filter as it was, and says so.
        val context = LocalContext.current
        LaunchedEffect(showInTimeline) {
            val photo = showInTimeline ?: return@LaunchedEffect
            if (viewModel.showInTimeline(photo)) {
                dispatch(OverlayEvent.ChipClear)
            } else {
                Toast.makeText(context, "Couldn't load this photo's place in the timeline. Check your connection.", Toast.LENGTH_LONG).show()
            }
            showInTimeline = null
        }

        // Every keystroke and tick goes to the view model, which debounces it (F6).
        fun reportSelection() = viewModel.onSelectionChanged(searchViewModel.selection.value)

        // With the keyboard open, the IME takes Back itself (it closes the keyboard).
        BackHandler(enabled = overlayHandlesBack(overlayMode, filterActive)) { dispatch(OverlayEvent.Back(imeVisible)) }

        // Sharing originals (android.md): Share in the `⋮` menu enters selection mode, and
        // in it a tap toggles instead of opening the photo. Registered after the overlay's
        // handler so Back leaves selection mode first.
        val photoSelection by viewModel.photoSelection.collectAsStateWithLifecycle()
        val shareViewModel: ShareViewModel = hiltViewModel()
        val shareState by shareViewModel.state.collectAsStateWithLifecycle()
        // The chooser has the files: the selection has done its job.
        LaunchedEffect(shareState is ShareUiState.Launch) {
            if (shareState is ShareUiState.Launch) viewModel.clearSelection()
        }
        BackHandler(enabled = photoSelection.active) { viewModel.clearSelection() }
        val selectionHooks = GridSelectionHooks(photoSelection, viewModel::sweepSelected)

        // The chip hides while the grid moves, while the rail is held, and while the date
        // bubbles linger after either (F9): one shared state, so the two cross-fade.
        val shownGrid = if (filterActive) filteredGridState else gridState
        val scrollActive by rememberScrollActivity(shownGrid)
        var railHeld by remember { mutableStateOf(false) }
        KeepGridOnPhoto(gridState, ids, enabled = pinnedJump == null && !staysAtNewest && !railHeld && !filterActive)

        // As for the unfiltered grid's hasStartedLoading, per set of places.
        var filteredStarted by remember(filterKeys) { mutableStateOf(false) }
        filteredItems.loadState.let { state ->
            if (state.source.refresh is LoadState.Loading || state.mediator?.refresh is LoadState.Loading) filteredStarted = true
        }
        val filteredState =
            activeFilter?.let {
                filteredContentState(it, filteredItems.itemCount, filteredItems.loadState.source.refresh, filteredItems.loadState.mediator?.refresh, filteredStarted)
            }
        val partialScale = remember(filteredRail) { filteredRailScale(filteredRail) }

        BoxWithConstraints(modifier.fillMaxSize()) {
            // The top band: `⋮` tucked into the top-end corner, clear of the screen's
            // rounding and of any cutout (see [placeInTopCorner]); the card and the chip
            // placed by the same rule. A status bar that's showing (the non-immersive
            // states) keeps them below it, as do side bars.
            val density = LocalDensity.current
            val layoutDirection = LocalLayoutDirection.current
            val endAtRight = layoutDirection == LayoutDirection.Ltr
            val geometry = rememberTopCornerGeometry(constraints.maxWidth)
            val marginPx = with(density) { MENU_MARGIN.roundToPx() }
            val buttonPx = with(density) { MENU_BUTTON_SIZE.roundToPx() }
            val barTopPx = if (immersive) 0 else with(density) { contentPadding.calculateTopPadding().roundToPx() }
            val barEndPx = if (immersive) 0 else with(density) { contentPadding.calculateEndPadding(layoutDirection).roundToPx() }
            val barStartPx = if (immersive) 0 else with(density) { contentPadding.calculateStartPadding(layoutDirection).roundToPx() }
            val buttonOffset = placeInTopCorner(geometry, endAtRight, buttonPx, buttonPx, buttonPx / 2f, marginPx, barTopPx, barEndPx)
            val cardOffset =
                placeInTopCorner(
                    geometry,
                    endAtRight,
                    width = { side -> constraints.maxWidth - 2 * side },
                    height = buttonPx,
                    roundness = with(density) { MENU_CARD_CORNER.toPx() },
                    margin = marginPx,
                    minTop = barTopPx,
                    minSide = maxOf(barEndPx, barStartPx),
                )

            val filter = activeFilter
            if (filter == null || filteredState == null) {
                TimelineGrid(
                    items = items,
                    host = host,
                    gridState = gridState,
                    bounds = bounds,
                    histogram = histogram,
                    columns = columns,
                    lead = lead,
                    contentState = contentState,
                    topInset = topInset,
                    contentPadding = contentPadding,
                    bubblesVisible = scrollActive,
                    onPhotoClick = {
                        if (photoSelection.active) {
                            viewModel.toggleSelected(it.photoId)
                        } else {
                            detailSource = DetailSwipeSource.Timeline
                            selectedPhoto = it
                        }
                    },
                    onScrub = viewModel::onScrubTo,
                    onCommit = viewModel::onJumpCommitted,
                    onHeldChange = { railHeld = it },
                    selectionHooks = selectionHooks,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                FilteredTimeline(
                    state = filteredState,
                    messages = filterMessages(activeFilter),
                    items = filteredItems,
                    host = host,
                    gridState = filteredGridState,
                    scale = partialScale,
                    columns = columns,
                    lead = filteredLead,
                    topInset = topInset,
                    bubblesVisible = scrollActive,
                    onPhotoClick = {
                        if (photoSelection.active) {
                            viewModel.toggleSelected(it.photoId)
                        } else {
                            detailSource = DetailSwipeSource.Filter(filter.streams)
                            selectedPhoto = it
                        }
                    },
                    onScrub = viewModel::onScrubTo,
                    onCommit = viewModel::onJumpCommitted,
                    onHeldChange = { railHeld = it },
                    onHoldBeyond = viewModel::loadOlderFiltered,
                    onClearFilter = { dispatch(OverlayEvent.ChipClear) },
                    selectionHooks = selectionHooks,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // F8: the chip, left of `⋮`. Keeps showing the last filter while it fades out.
            var chipFilter by remember { mutableStateOf<PlaceFilter?>(null) }
            if (filter != null) chipFilter = filter
            AnimatedVisibility(
                visible = filter != null && !photoSelection.active && chipVisible(filterActive, overlayMode, scrollActive, railHeld),
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(300)),
                modifier = Modifier.align(Alignment.TopStart),
            ) {
                chipFilter?.let {
                    PlaceFilterChip(
                        it,
                        onEvent = ::dispatch,
                        // Placed by its full label's width: on the button's row if it fits
                        // there beside any cutout, below the cutout if not (placeChip).
                        modifier =
                            Modifier.layout { measurable, _ ->
                                val desired = measurable.maxIntrinsicWidth(buttonPx)
                                val (offset, width) = placeChip(geometry, !endAtRight, desired, buttonPx, buttonOffset, buttonPx, marginPx, barStartPx)
                                val placeable = measurable.measure(Constraints(maxWidth = width))
                                layout(offset.side + placeable.width, offset.top + placeable.height) {
                                    placeable.placeRelative(offset.side, offset.top)
                                }
                            },
                    )
                }
            }

            // B and C: a tap outside the card closes it and goes no further — not to the
            // grid, so in C it never opens a photo. Swipes stop here too. No semantics:
            // TalkBack users close the menu with Back.
            if (overlayMode != OverlayMode.COLLAPSED) {
                Box(
                    Modifier.fillMaxSize().pointerInput(overlayMode) {
                        detectTapGestures {
                            dispatch(if (overlayMode == OverlayMode.EXPANDED) OverlayEvent.OutsideTap else OverlayEvent.GridTap)
                        }
                    },
                )
            }

            if (photoSelection.active) {
                SelectionBar(
                    selection = photoSelection,
                    onClear = viewModel::clearSelection,
                    onShare = { shareViewModel.start(photoSelection.ids.map { ShareRequest(it) }) },
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .offset { IntOffset(cardOffset.side, cardOffset.top) }
                            .width(maxWidth - with(density) { (cardOffset.side * 2).toDp() }),
                )
            }
            ShareSheet(shareViewModel)

            val aboveKeyboard = maxHeight - WindowInsets.ime.asPaddingValues().calculateBottomPadding()
            if (!photoSelection.active) MenuPanel(
                mode = overlayMode,
                query = selection.query,
                availableWidth = maxWidth - with(density) { (cardOffset.side * 2).toDp() },
                button = buttonOffset,
                card = cardOffset,
                focusRequester = focusRequester,
                onEvent = ::dispatch,
                onQueryChange = {
                    searchViewModel.onQueryChange(it)
                    reportSelection()
                },
                panel = {
                    SuggestionPanel(
                        selection = selection,
                        status = vocabularyStatus,
                        hasPlaces = hasPlaces,
                        loading = filteredState == FilteredContentState.LOADING,
                        onToggle = {
                            searchViewModel.toggle(it)
                            reportSelection()
                        },
                        onSetAll = { key, ticked ->
                            searchViewModel.setAll(key, ticked)
                            reportSelection()
                        },
                        onRetry = searchViewModel::revalidate,
                        maxHeight = aboveKeyboard * SUGGESTION_PANEL_HEIGHT_FRACTION,
                    )
                },
                modifier = Modifier.align(Alignment.TopEnd),
                notes =
                    NoteFieldState(
                        query = selection.noteQuery,
                        onQueryChange = {
                            searchViewModel.onNoteQueryChange(it)
                            reportSelection()
                        },
                        status = noteStatusLine(selection, notesUnlocked),
                    ),
            )
        }
    }
}

/** The filtered grid's messages for [filter]: about places, or about a note search
 * (notes plan N4), alone or narrowed by places. */
internal data class FilterMessages(
    val noSelection: String,
    val error: String,
    val empty: String,
)

internal fun filterMessages(filter: PlaceFilter?): FilterMessages {
    val notes = filter?.notes
    return when {
        notes == null -> FilterMessages("No places selected.", "Couldn't load photos for these places.", "No photos in these places any more.")
        notes.scope == null -> FilterMessages("No notes match.", "Couldn't load photos with matching notes.", "No photos with matching notes any more.")
        else ->
            FilterMessages(
                if (notes.scope.isEmpty()) "No places selected." else "No notes match.",
                "Couldn't load photos with matching notes.",
                "No photos in these places have a matching note.",
            )
    }
}

/** The suggestion panel's share of the height above the keyboard (plan state C). */
private const val SUGGESTION_PANEL_HEIGHT_FRACTION = 0.45f

/** The filter chip's visibility rule (F9): a filter is active, the menu is collapsed (A),
 * and the grid is neither scrolling, held by the rail, nor lingering after either. */
internal fun chipVisible(
    filterActive: Boolean,
    mode: OverlayMode,
    scrollActive: Boolean,
    railHeld: Boolean,
): Boolean = filterActive && mode == OverlayMode.COLLAPSED && !scrollActive && !railHeld

/**
 * Immersive while composed: the system bars hidden, a swipe from an edge reveals them
 * transiently, over the content, without re-laying anything out. onDispose brings them
 * back (Detail and Settings, the unfiltered spinner, error and empty states).
 */
@Composable
private fun ImmersiveSystemBars() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { controller?.show(WindowInsetsCompat.Type.systemBars()) }
    }
}


/**
 * Where [landing] currently sits in [items] — a bounded [LazyPagingItems.peek] scan, so
 * it never triggers a page load. `null` for [landing] means "back to the present", which
 * always resolves to `0`, not a search (there's no photo identity to look for). A real
 * `landing` that isn't found at all (fell out of the loaded window entirely — shouldn't
 * happen in practice, but the caller must not misbehave if it does) also returns `null`,
 * distinct from index `0` on purpose.
 *
 * Exists because `TimelineRemoteMediator.loadNewerThanCache` (`PREPEND`) inserts newer
 * content *ahead* of the landing by design — see [jumpCompleted]'s own collector, which
 * scrolls to whatever this resolves to rather than hardcoding index `0`.
 */
private fun landingIndex(
    items: LazyPagingItems<PhotoEntity>,
    landing: TimelineKey?,
): Int? {
    if (landing == null) return 0
    for (i in 0 until items.itemCount) {
        if (items.peek(i)?.photoId == landing.photoId) return i
    }
    return null
}

/** The fractional index to land a jump on: the start of [focus]'s row once it's in
 * [items] ("Show in timeline"; the start, so the grid isn't left partway down the row);
 * otherwise [landing] itself, moved on through its day by [position]'s
 * progress when [landing] is in [position]'s day — so a release rests where the finger
 * was within the day rather than hopping back to the day's first photo. Null when
 * [landing] isn't in [items] (see [landingIndex]). */
private fun landingTarget(
    items: LazyPagingItems<PhotoEntity>,
    landing: TimelineKey?,
    position: RailPosition,
    focus: TimelineKey?,
    columns: Int,
    lead: Int,
): Float? {
    if (focus != null) landingIndex(items, focus)?.let { return rowStartIndex(it, columns, lead).toFloat() }
    val first = landingIndex(items, landing) ?: return null
    val day = position.day ?: return first.toFloat()
    val range = dayRange(items.itemCount, day) { i -> items.peek(i)?.localDate() }
    if (range == null || range.first != first) return first.toFloat()
    return dayTargetIndex(first, range.last - range.first + 1, position, items.itemCount)
}

/** The index of the first cell of [index]'s row, counting the [lead] empty cells before the
 * first photo; negative (down to -[lead]) on the first row. */
internal fun rowStartIndex(
    index: Int,
    columns: Int,
    lead: Int,
): Int {
    val perRow = columns.coerceAtLeast(1)
    return (index + lead) / perRow * perRow - lead
}

/** What [TimelineGrid] should render for the current combination of item count, refresh
 * state, and whether a real load has ever actually started. Pulled out as a pure
 * function — mirrors [fr.enry.archivist.ui.timeline.TimelineScale]/`queueIdleReason`'s
 * own "testable decision table with no Compose in the loop" convention — because this
 * repo has no Compose UI test harness (see `TimelineViewModelTest`'s own gap note in
 * STATUS.md), so the branching itself has to be verifiable without one. */
internal enum class TimelineContentState { LOADING, ERROR, EMPTY, CONTENT }

/**
 * A brand-new library (nothing uploaded yet — the ordinary state right after signing in
 * on a fresh device, per this session's own live check against the `dev` instance's
 * DynamoDB table) looks identical to a stuck loading spinner or a silently-failed
 * `RemoteMediator` unless the three are told apart explicitly. `LazyPagingItems.loadState`
 * is the only signal that distinguishes "still loading page one" from "loaded, and
 * there's truly nothing" from "the fetch failed" — `itemCount == 0` alone can't.
 *
 * Two separate gaps, both reported live against a real cold start, neither fixed by
 * reading the convenience `CombinedLoadStates.refresh` field alone:
 *
 * 1. [LazyPagingItems] starts life at `NotLoading(false)` — the same shape a genuinely
 *    empty, already-resolved library has — for however long it takes the underlying
 *    `Flow<PagingData>` to actually start being collected (a `LaunchedEffect`, so at
 *    least one frame after first composition, longer if the ViewModel/Hilt graph is slow
 *    to spin up). [hasStartedLoading] gates this: it only ever flips true (never back),
 *    once a real `Loading` state has actually been observed on either [sourceRefresh] or
 *    [mediatorRefresh] — see [TimelineScreen]'s own latch for why it has to watch both.
 * 2. Even after that, `CombinedLoadStates.refresh`'s own KDoc admits it "generally defers
 *    to mediator if it exists" — key word *if*: `MutableCombinedLoadStateCollection`'s
 *    actual merge (`computeHelperState` in the Paging 3.5.1 sources) falls straight back
 *    to the *source*'s state whenever `mediator == null`, i.e. whenever the
 *    `RemoteMediator` hasn't reported anything for this `LoadType` yet at all — not
 *    merely "not loading". Room's own local query resolves fast (often to zero rows, on
 *    a device with nothing cached yet) before the `RemoteMediator`'s network `REFRESH`
 *    has been dispatched into that state, so the combined `refresh` genuinely reports
 *    `NotLoading` for a real stretch of wall-clock time — a live 401/network round trip,
 *    not a single frame — while the actual fetch is still in flight. Confirmed against
 *    Paging's own KDoc, which names exactly this: "for use cases that require reacting to
 *    LoadState of source and mediator specifically... LoadStates exposed via source and
 *    mediator should be used directly" instead of the convenience field. Fixed by doing
 *    exactly that: [sourceRefresh] and [mediatorRefresh] are read and checked
 *    independently, so a `Loading` `RemoteMediator` fetch keeps the spinner up even while
 *    Room's own `source.refresh` has already resolved to an empty `NotLoading`.
 */
internal fun timelineContentState(
    itemCount: Int,
    sourceRefresh: LoadState,
    mediatorRefresh: LoadState?,
    hasStartedLoading: Boolean,
): TimelineContentState =
    when {
        itemCount > 0 -> TimelineContentState.CONTENT
        sourceRefresh is LoadState.Loading || mediatorRefresh is LoadState.Loading || !hasStartedLoading ->
            TimelineContentState.LOADING
        sourceRefresh is LoadState.Error || mediatorRefresh is LoadState.Error -> TimelineContentState.ERROR
        else -> TimelineContentState.EMPTY
    }

@Composable
private fun TimelineGrid(
    items: LazyPagingItems<PhotoEntity>,
    host: String?,
    gridState: LazyGridState,
    bounds: TimelineBounds?,
    histogram: TimelineHistogram?,
    columns: Int,
    // Empty cells before the first photo — see leadingCells.
    lead: Int,
    // Computed once by the caller (TimelineScreen), not re-derived here: LOADING is
    // special-cased there to render full-screen with no top bar, before this composable
    // is even reached -- see that call site's own doc for why. Still handled below for
    // TimelineContentState's exhaustiveness and as a defensive fallback, not because
    // this branch is expected to run in practice.
    contentState: TimelineContentState,
    // Top inset of the CONTENT grid (display cutout only, since the bars are hidden).
    topInset: Dp,
    // For the non-grid states, which keep their normal bars and so their normal padding.
    contentPadding: PaddingValues,
    // The date bubbles' visibility (rememberScrollActivity, shared with the filter chip).
    bubblesVisible: Boolean,
    onPhotoClick: (PhotoEntity) -> Unit,
    onScrub: suspend (LocalDate?) -> Unit,
    onCommit: (RailPosition) -> Unit,
    onHeldChange: (Boolean) -> Unit,
    selectionHooks: GridSelectionHooks,
    modifier: Modifier = Modifier,
) {
    when (contentState) {
        TimelineContentState.LOADING ->
            Box(modifier.padding(contentPadding).fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

        TimelineContentState.ERROR ->
            Box(modifier.padding(contentPadding).fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Couldn't load your photos", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Check your connection and try again.",
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                    Button(onClick = items::retry) { Text("Retry") }
                }
            }

        TimelineContentState.EMPTY ->
            Box(modifier.padding(contentPadding).fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Text(
                    "No photos yet. Back up a folder in Settings to get started.",
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                )
            }

        TimelineContentState.CONTENT ->
            GridWithRail(
                items = items,
                host = host,
                gridState = gridState,
                bounds = bounds,
                histogram = histogram,
                scaleOverride = null,
                columns = columns,
                lead = lead,
                topInset = topInset,
                bubblesVisible = bubblesVisible,
                onPhotoClick = onPhotoClick,
                onScrub = onScrub,
                onCommit = onCommit,
                onHeldChange = onHeldChange,
                onHoldBeyond = null,
                onRetryAppend = null,
                selectionHooks = selectionHooks,
                modifier = modifier,
            )
    }
}

/** What the filtered grid shows ("The filtered grid" in the plan). Pure, like
 * [TimelineContentState]. */
internal enum class FilteredContentState {
    /** The filter selects no place (F7's amendment): nothing to load. */
    NO_PLACES,
    LOADING,

    /** The first pages failed: nothing to show. */
    ERROR,

    /** Every selected stream came back empty (the vocabulary was stale). */
    EMPTY,
    CONTENT,
}

/** [timelineContentState]'s rule for the filtered grid, plus the empty selection, which
 * builds no pager at all. */
internal fun filteredContentState(
    filter: PlaceFilter,
    itemCount: Int,
    sourceRefresh: LoadState,
    mediatorRefresh: LoadState?,
    hasStartedLoading: Boolean,
): FilteredContentState {
    if (filter.isEmptySelection) return FilteredContentState.NO_PLACES
    return when (timelineContentState(itemCount, sourceRefresh, mediatorRefresh, hasStartedLoading)) {
        TimelineContentState.LOADING -> FilteredContentState.LOADING
        TimelineContentState.ERROR -> FilteredContentState.ERROR
        TimelineContentState.EMPTY -> FilteredContentState.EMPTY
        TimelineContentState.CONTENT -> FilteredContentState.CONTENT
    }
}

/**
 * Place filter step 5: the main timeline, filtered (F1, owner's point 2). The same grid,
 * bubbles and rail as the unfiltered one, over the filtered pages, with the partial rail
 * ([scale], F2; null hides it) and its own states. Edge to edge in every state: the bars
 * stay hidden while the filter changes under the overlay.
 */
@Composable
private fun FilteredTimeline(
    state: FilteredContentState,
    messages: FilterMessages,
    items: LazyPagingItems<PhotoEntity>,
    host: String?,
    gridState: LazyGridState,
    scale: RailScale?,
    columns: Int,
    lead: Int,
    topInset: Dp,
    bubblesVisible: Boolean,
    onPhotoClick: (PhotoEntity) -> Unit,
    onScrub: suspend (LocalDate?) -> Unit,
    onCommit: (RailPosition) -> Unit,
    onHeldChange: (Boolean) -> Unit,
    onHoldBeyond: suspend () -> Boolean,
    onClearFilter: () -> Unit,
    selectionHooks: GridSelectionHooks,
    modifier: Modifier = Modifier,
) {
    // Below the top band (chip and `⋮`), so a message never sits under them.
    val messagePadding = PaddingValues(top = topInset + MENU_MARGIN * 2 + MENU_BUTTON_SIZE)
    when (state) {
        FilteredContentState.NO_PLACES ->
            FilterMessage(messages.noSelection, null, onRetry = null, onClearFilter, modifier.padding(messagePadding))
        FilteredContentState.LOADING ->
            Box(modifier.padding(messagePadding).fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        FilteredContentState.ERROR ->
            FilterMessage(
                messages.error,
                "Check your connection and try again.",
                onRetry = items::retry,
                onClearFilter,
                modifier.padding(messagePadding),
            )
        FilteredContentState.EMPTY ->
            FilterMessage(messages.empty, null, onRetry = null, onClearFilter, modifier.padding(messagePadding))
        FilteredContentState.CONTENT -> {
            val appendFailed = items.loadState.append is LoadState.Error || items.loadState.mediator?.append is LoadState.Error
            GridWithRail(
                items = items,
                host = host,
                gridState = gridState,
                bounds = null,
                histogram = null,
                scaleOverride = scale,
                columns = columns,
                lead = lead,
                topInset = topInset,
                bubblesVisible = bubblesVisible,
                onPhotoClick = onPhotoClick,
                onScrub = onScrub,
                onCommit = onCommit,
                onHeldChange = onHeldChange,
                onHoldBeyond = onHoldBeyond,
                onRetryAppend = if (appendFailed) items::retry else null,
                selectionHooks = selectionHooks,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun FilterMessage(
    title: String,
    detail: String?,
    onRetry: (() -> Unit)?,
    onClearFilter: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                onRetry?.let { Button(onClick = it) { Text("Retry") } }
                OutlinedButton(onClick = onClearFilter) { Text("Clear filter") }
            }
        }
    }
}

/** The grid with its date bubbles and fast-scroll rail: the CONTENT state of both the
 * unfiltered and the filtered timeline. */
@Composable
private fun GridWithRail(
    items: LazyPagingItems<PhotoEntity>,
    host: String?,
    gridState: LazyGridState,
    bounds: TimelineBounds?,
    histogram: TimelineHistogram?,
    scaleOverride: RailScale?,
    columns: Int,
    lead: Int,
    topInset: Dp,
    bubblesVisible: Boolean,
    onPhotoClick: (PhotoEntity) -> Unit,
    onScrub: suspend (LocalDate?) -> Unit,
    onCommit: (RailPosition) -> Unit,
    onHeldChange: (Boolean) -> Unit,
    onHoldBeyond: (suspend () -> Boolean)?,
    onRetryAppend: (() -> Unit)?,
    selectionHooks: GridSelectionHooks,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize().leaveSystemBarSwipesToTheSystem()) {
        // The host view draws its own fading scroll indicator over any scrollable
        // content, which has nothing to do with (and doesn't agree with) the
        // time-based one below — Compose exposes no way to opt a single lazy
        // layout out of it, so it's turned off at the View that actually draws it.
        val view = LocalView.current
        LaunchedEffect(view) {
            view.isVerticalScrollBarEnabled = false
            view.isHorizontalScrollBarEnabled = false
        }
        TimelineScrollbar(
            gridState = gridState,
            items = items,
            bounds = bounds,
            histogram = histogram,
            lead = lead,
            onScrub = onScrub,
            onCommit = onCommit,
            modifier = Modifier.fillMaxSize(),
            trackTopInset = topInset + MENU_MARGIN + MENU_BUTTON_SIZE + MENU_MARGIN,
            // Ends above the gesture handle: a track flush with the bottom edge put
            // the oldest dates where a finger can barely reach, in the strip whose
            // swipes belong to the system anyway.
            trackBottomInset = with(LocalDensity.current) { gestureBarHeightPx().toDp() },
            scaleOverride = scaleOverride,
            onHeldChange = onHeldChange,
            onHoldBeyond = onHoldBeyond,
        ) {
            Box(Modifier.fillMaxSize()) {
                TimelinePhotoGrid(items, host, gridState, columns, lead, onPhotoClick, onRetryAppend, selectionHooks, Modifier.fillMaxSize())
                // Above the grid, below the rail (which the scrollbar draws after
                // this slot).
                DateBubbleOverlay(items, gridState, topInset, bubblesVisible, Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun TimelinePhotoGrid(
    items: LazyPagingItems<PhotoEntity>,
    host: String?,
    gridState: LazyGridState,
    columns: Int,
    lead: Int,
    onPhotoClick: (PhotoEntity) -> Unit,
    // Non-null when loading the next page failed: a Retry cell at the end of the grid.
    onRetryAppend: (() -> Unit)?,
    selectionHooks: GridSelectionHooks,
    modifier: Modifier = Modifier,
) {
    val selecting = selectionHooks.selection.active
    val gestures =
        rememberGridSelectionGestures(
            gridState,
            // A photo not uploaded yet can't be selected: sharing works on archived ones.
            photoIdAt = { i -> if (i in 0 until items.itemCount) items.peek(i)?.photoId?.takeUnless(::isDevicePhotoId) else null },
            hooks = selectionHooks,
        )

    // Which cells currently play their video preview (design.md, "Video preview clip").
    // Nothing plays while the grid is moving; once it has been still for
    // GRID_PREVIEW_SETTLE_MS, the first few visible cells that have a preview start, and
    // the moment it moves again they are all released. Keyed by photoId, not index: the
    // list can shift underneath as paging loads.
    var playingIds by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(gridState, items) {
        snapshotFlow { gridState.isScrollInProgress to items.itemCount }.collectLatest { (scrolling, _) ->
            if (scrolling) {
                playingIds = emptySet()
                return@collectLatest
            }
            delay(GRID_PREVIEW_SETTLE_MS)
            // Bounds-checked: after a rail commit rebuilds the pager the list can be shorter
            // than the grid's layoutInfo still says, until the next layout pass.
            fun previewPhotoAt(index: Int) =
                if (index !in 0 until items.itemCount) {
                    null
                } else {
                    items.peek(index)?.takeIf { it.preview != null }
                }
            playingIds =
                selectPlayingIndices(
                    visibleIndices = gridState.layoutInfo.visibleItemsInfo.map { it.index },
                    hasPreview = { previewPhotoAt(it) != null },
                    scrolling = false,
                ).mapNotNull { previewPhotoAt(it)?.photoId }.toSet()
        }
    }

    // Paging hears only about cells on screen: the first, last and middle of each layout.
    // A cell renders with `peek`, which Paging doesn't count; `items[index]` there did.
    // The grid also composes cells it doesn't show, and those reads were what kept
    // Paging loading. Found live after "Show in timeline" (2026-12-06, the user's phone):
    // after each page loaded above, cells near the old top were read again, still within
    // the prefetch distance of the list's head. That started the next `PREPEND`, so the
    // timeline fetched newer pages from the server every few seconds, untouched, until it
    // would have reached the present. The list's size is part of the key, so a restart's
    // new list hears about the same cells again.
    LaunchedEffect(gridState, items) {
        snapshotFlow {
            val visible = gridState.layoutInfo.visibleItemsInfo
            val count = items.itemCount
            if (visible.isEmpty() || count == 0) {
                null
            } else {
                Triple(visible.first().index.coerceAtMost(count - 1), visible.last().index.coerceAtMost(count - 1), count)
            }
        }.filterNotNull().distinctUntilChanged().collect { (first, last, _) ->
            items[first]
            items[last]
            // Last, so Paging's anchor is the middle of the screen.
            items[(first + last) / 2]
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = gridState,
        // No top padding for the cutout: it would show as a blank band above row 0 at
        // scroll offset 0 (app start, and wherever a rail jump lands). The grid runs
        // under the cutout; the bubbles and menu clear it via [topInset] instead.
        userScrollEnabled = gestures.userScrollEnabled,
        modifier = modifier.then(gestures.modifier),
    ) {
        items(
            count = items.itemCount,
            key = items.itemKey { it.photoId },
            // The first photo's cell also carries the lead's empty cells, drawn as blank
            // space to its left — so the lead costs no extra grid items, and every index
            // the rest of this screen maps between the grid and [items] stays the same.
            span = { index -> GridItemSpan(if (index == 0) lead + 1 else 1) },
            contentType = items.itemContentType { "photo" },
        ) { index ->
            val photo = items.peek(index)
            val cell: @Composable () -> Unit = {
                if (photo != null) {
                    PhotoCell(
                        photo,
                        host,
                        // Nothing plays while selecting: the badges are the point then.
                        playPreview = !selecting && photo.photoId in playingIds,
                        onClick = { gestures.click { onPhotoClick(photo) } },
                        selected = if (selecting) photo.photoId in selectionHooks.selection.ids else null,
                    )
                } else {
                    PlaceholderCell()
                }
            }
            if (index == 0 && lead > 0) {
                Row {
                    Spacer(Modifier.weight(lead.toFloat()))
                    Box(Modifier.weight(1f)) { cell() }
                }
            } else {
                cell()
            }
        }
        if (onRetryAppend != null) {
            item(key = "append-retry", span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    Button(onClick = onRetryAppend) { Text("Retry") }
                }
            }
        }
    }
}

/** How far a selected cell's image shrinks inside its square. */
private val SELECTED_CELL_INSET = 10.dp

/** Prefers [GRID_THUMB_SIZE]; falls back to the smallest available rung for an asset
 * that's missing it — e.g. a plain-attach rendition, which (per plan step 1.9's own
 * known gap) never gets thumbnails uploaded at all, leaving [PhotoEntity.thumbs] empty. */
@Composable
internal fun PhotoCell(
    photo: PhotoEntity,
    host: String?,
    playPreview: Boolean,
    onClick: () -> Unit,
    // Null outside selection mode; else whether this photo is selected (badge, shrink).
    selected: Boolean? = null,
) {
    photo.deviceUri?.let { uri ->
        DevicePhotoCell(uri, onClick)
        return
    }
    val chosen =
        photo.thumbs[GRID_THUMB_SIZE]?.let { GRID_THUMB_SIZE to it }
            ?: photo.thumbs.entries.minByOrNull { it.key }?.let { it.key to it.value }
    if (host == null || chosen == null) {
        // Still tappable: a photo with no thumbnails (e.g. a video uploaded before video
        // thumbnails existed) must remain reachable, since the detail screen is where
        // "Repair thumbnails" lives. Only the paging placeholder for a not-yet-loaded
        // item stays inert.
        Box {
            PlaceholderCell(onClick = onClick)
            if (selected != null) SelectionBadge(selected)
        }
        return
    }
    val (longestEdge, entry) = chosen
    // The tap handler is on the container, not the image, so it still fires when a
    // preview is playing over the still.
    Box(Modifier.fillMaxWidth().aspectRatio(1f).clickable(onClick = onClick)) {
        // A selected cell shrinks a little inside its square, so the grid shows the
        // selection even where the badge is small.
        val inset = if (selected == true) Modifier.padding(SELECTED_CELL_INSET) else Modifier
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
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize().then(inset),
        )
        if (playPreview) {
            photo.previewRef(host)?.let { ref -> VideoPreview(ref, Modifier.matchParentSize(), cover = true) }
        }
        if (selected != null) SelectionBadge(selected)
    }
}

/** A photo still only on this phone, with a badge saying so. */
@Composable
private fun DevicePhotoCell(
    uri: String,
    onClick: () -> Unit,
) {
    Box(Modifier.fillMaxWidth().aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant).clickable(onClick = onClick)) {
        AsyncImage(
            model = deviceThumbModel(uri),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
        )
        Icon(
            painterResource(R.drawable.ic_not_uploaded),
            contentDescription = stringResource(R.string.device_photo_not_uploaded),
            tint = Color.White,
            modifier =
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .padding(3.dp)
                    .size(14.dp),
        )
    }
}

@Composable
internal fun PlaceholderCell(onClick: (() -> Unit)? = null) {
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
    )
}

/** The hosting [android.app.Activity], unwrapping any [ContextWrapper] on the way. */
private tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

/**
 * Drags that start on the (hidden) status bar's strip or the gesture-handle strip belong
 * to the system — revealing the bars, going home — so the grid must not scroll with them.
 * Seen on the Initial pass, before the grid, and only movement is consumed: a tap there
 * still reaches the photo underneath. The strips are the bars' own sizes, read ignoring
 * visibility (the grid is immersive, so the plain insets are 0), widened to the system
 * gesture insets where those are taller.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Modifier.leaveSystemBarSwipesToTheSystem(): Modifier {
    val density = LocalDensity.current
    val topPx =
        maxOf(
            WindowInsets.statusBarsIgnoringVisibility.getTop(density),
            WindowInsets.systemGestures.getTop(density),
        )
    val bottomPx = gestureBarHeightPx()
    return pointerInput(topPx, bottomPx) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.position.y >= topPx && down.position.y <= size.height - bottomPx) return@awaitEachGesture
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { if (it.positionChange() != Offset.Zero) it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
}

/** The gesture-handle strip at the bottom of the screen: the navigation bar's own height,
 * read ignoring visibility (the grid is immersive), widened to the bottom system gesture
 * inset where that's taller. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun gestureBarHeightPx(): Int {
    val density = LocalDensity.current
    return maxOf(
        WindowInsets.navigationBarsIgnoringVisibility.getBottom(density),
        WindowInsets.systemGestures.getBottom(density),
    )
}

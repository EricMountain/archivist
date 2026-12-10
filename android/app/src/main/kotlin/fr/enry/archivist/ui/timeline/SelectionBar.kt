package fr.enry.archivist.ui.timeline

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import fr.enry.archivist.share.MAX_SHARE_PHOTOS

/** Test tags, shared with `SelectionUiTest`. */
object SelectionTags {
    const val BAR = "selection-bar"
    const val COUNT = "selection-count"
    const val CLEAR = "selection-clear"
    const val SHARE = "selection-share"
    const val CHECK = "selection-check"
}

/** What the grid needs to draw and change the selection (share-originals step 6). */
internal class GridSelectionHooks(
    val selection: PhotoSelection,
    /** Long-press drag: the selection when the press began, plus the photos swept. */
    val onSweep: (base: Set<String>, swept: List<String>) -> Unit,
)

/**
 * In selection mode, long-press a cell and keep the finger down to sweep: every photo
 * between the pressed one and the finger joins the selection the press started from.
 * Outside selection mode a long press does nothing here (it used to enter selection mode,
 * which fought the rail for the same long press). A press in the rail's touch strip
 * ([HIT_TARGET_WIDTH] along the right edge, as the rail measures it) is left to the rail
 * even in selection mode. [photoIdAt] maps a grid index to its photo, null for anything
 * else (a placeholder, the Retry cell). Both lambdas are read at gesture time, so the
 * caller passes ones backed by `rememberUpdatedState` and the detector never restarts
 * mid-drag. No auto-scroll at the grid's edges: a selection longer than a screen is built
 * by sweeping, scrolling, and tapping or sweeping again.
 */
internal fun Modifier.dragToSelect(
    gridState: LazyGridState,
    photoIdAt: (Int) -> String?,
    hooks: () -> GridSelectionHooks,
    // True from the long press until the finger lifts: the caller turns the grid's own
    // scrolling off meanwhile, or the grid takes the drag over and the sweep stops at the
    // first photo (found by SelectionUiTest).
    onSweeping: (Boolean) -> Unit,
): Modifier =
    pointerInput(gridState) {
        var base = emptySet<String>()
        var anchor = -1
        detectDragGesturesAfterLongPress(
            onDragStart = { offset ->
                val inRailStrip = offset.x >= size.width - HIT_TARGET_WIDTH.toPx()
                val index = gridState.indexAt(offset)
                val id = index?.let(photoIdAt)
                if (!hooks().selection.active || inRailStrip || index == null || id == null) {
                    anchor = -1
                } else {
                    anchor = index
                    base = hooks().selection.ids
                    onSweeping(true)
                    hooks().onSweep(base, listOf(id))
                }
            },
            onDrag = { change, _ ->
                if (anchor >= 0) {
                    change.consume()
                    gridState.indexAt(change.position)?.let { index ->
                        hooks().onSweep(base, sweptIndices(anchor, index).mapNotNull(photoIdAt))
                    }
                }
            },
            // Only a sweep that started says it ended: a long press ignored above never
            // turned the grid's scrolling off, nor armed the swallowed tap.
            onDragEnd = {
                if (anchor >= 0) onSweeping(false)
                anchor = -1
            },
            onDragCancel = {
                if (anchor >= 0) onSweeping(false)
                anchor = -1
            },
        )
    }

/**
 * Calls [onDown] at every finger-down on this element, before any child sees it
 * ([PointerEventPass.Initial]), without consuming anything. Used to reset the
 * "swallow the tap that ends a long press" flag, so it can never outlive its gesture.
 */
internal fun Modifier.onEveryDown(onDown: () -> Unit): Modifier =
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.any { it.changedToDownIgnoreConsumed() }) onDown()
            }
        }
    }

/** What [rememberGridSelectionGestures] gives a grid: a modifier for the grid itself,
 * whether its own scrolling is on, and a wrapper for each cell's tap. */
internal class GridSelectionGestures(
    val modifier: Modifier,
    val userScrollEnabled: Boolean,
    private val swallowNextTap: () -> Boolean,
) {
    /** Runs [onTap] unless this tap is the finger lifting after a long press. */
    fun click(onTap: () -> Unit) {
        if (!swallowNextTap()) onTap()
    }
}

/**
 * The selection gestures for one grid (share-originals step 6), shared by the timeline
 * and `SelectionUiTest` so the test drives the real wiring:
 * * in selection mode, long press then drag, through [dragToSelect];
 * * the grid's own scrolling off while sweeping, or it takes the drag over;
 * * the tap that ends a long press swallowed: lifting that finger would otherwise
 *   "tap" the cell and toggle the photo straight back off. The flag resets at every
 *   finger-down ([onEveryDown]), so it can't eat a later, real tap.
 */
@Composable
internal fun rememberGridSelectionGestures(
    gridState: LazyGridState,
    photoIdAt: (Int) -> String?,
    hooks: GridSelectionHooks,
): GridSelectionGestures {
    val latestHooks by rememberUpdatedState(hooks)
    val latestPhotoIdAt by rememberUpdatedState(photoIdAt)
    var sweeping by remember { mutableStateOf(false) }
    val swallow = remember { booleanArrayOf(false) }
    val modifier =
        remember(gridState) {
            Modifier
                .onEveryDown { swallow[0] = false }
                .dragToSelect(
                    gridState = gridState,
                    photoIdAt = { latestPhotoIdAt(it) },
                    hooks = { latestHooks },
                    onSweeping = { now ->
                        sweeping = now
                        if (now) swallow[0] = true
                    },
                )
        }
    return GridSelectionGestures(modifier, userScrollEnabled = !sweeping) {
        swallow[0].also { swallow[0] = false }
    }
}

/** The visible grid item under [offset] (grid-local), if any. */
private fun LazyGridState.indexAt(offset: Offset): Int? =
    layoutInfo.visibleItemsInfo.firstOrNull { item ->
        val o: IntOffset = item.offset
        offset.x >= o.x && offset.x < o.x + item.size.width && offset.y >= o.y && offset.y < o.y + item.size.height
    }?.index

/** A selected cell's check badge (top-start), or an empty ring on an unselected one. */
@Composable
internal fun SelectionBadge(
    selected: Boolean,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    Box(
        modifier
            .padding(6.dp)
            .size(22.dp)
            .semantics { contentDescription = if (selected) "Selected" else "Not selected" }
            .then(
                if (selected) {
                    Modifier.testTag(SelectionTags.CHECK).background(accent, CircleShape)
                } else {
                    Modifier.background(Color.Black.copy(alpha = 0.25f), CircleShape).border(2.dp, Color.White, CircleShape)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) Text("✓", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium)
    }
}

/**
 * The top band in selection mode: `✕`, "3 selected" ("Select photos" before the first),
 * Share (off until something is selected), on the same translucent surface as `⋮` and the
 * filter chip, which it replaces while in selection mode.
 */
@Composable
internal fun SelectionBar(
    selection: PhotoSelection,
    onClear: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = overlaySurfaceColor(),
        shape = RoundedCornerShape(MENU_CARD_CORNER),
        modifier = modifier.testTag(SelectionTags.BAR),
    ) {
        Column {
            Row(
                modifier = Modifier.height(MENU_BUTTON_SIZE).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(
                    onClick = onClear,
                    modifier = Modifier.testTag(SelectionTags.CLEAR).semantics { contentDescription = "Clear selection" },
                ) { Text("✕") }
                Text(
                    if (selection.ids.isEmpty()) "Select photos" else "${selection.ids.size} selected",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f).testTag(SelectionTags.COUNT),
                )
                TextButton(
                    onClick = onShare,
                    enabled = selection.ids.isNotEmpty(),
                    modifier = Modifier.testTag(SelectionTags.SHARE),
                ) { Text("Share") }
            }
            if (selection.capped) {
                Text(
                    "You can share up to $MAX_SHARE_PHOTOS photos at once.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                )
            }
        }
    }
}

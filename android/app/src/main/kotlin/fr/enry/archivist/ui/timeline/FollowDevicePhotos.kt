package fr.enry.archivist.ui.timeline

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import fr.enry.archivist.data.local.db.isDevicePhotoId

/**
 * Whether the top of the list changed only because photos from this phone came, went, or
 * were replaced by their archived selves. Newer *server* photos loaded above a past window
 * don't count: the user is reading that window, and must not be pulled along.
 */
internal fun deviceChangeAtTop(
    previous: List<String>,
    ids: List<String>,
): Boolean {
    val (before, now) = firstShared(previous, ids) ?: return false
    if (before == 0 && now == 0) return false
    val removed = previous.subList(0, before)
    return removed.all(::isDevicePhotoId) && ids.subList(0, now).count { !isDevicePhotoId(it) } <= removed.size
}

/**
 * True in the composition where [ids] changed at the top by [deviceChangeAtTop] while the
 * grid was resting at its very top, where it should then stay ([LeadTracker.leadFor]'s
 * `atNewest`, and a scroll request to 0). The grid's own key-based position keeping would
 * hold the old first photo in place and leave the new ones out of sight, which on app
 * start is the one thing they're for.
 */
@Composable
internal fun rememberStaysAtNewest(
    gridState: LazyGridState,
    ids: List<String>,
): Boolean {
    val previous = remember { arrayOf(emptyList<String>()) }
    val changed = ids != previous[0] && deviceChangeAtTop(previous[0], ids)
    previous[0] = ids
    return changed &&
        Snapshot.withoutReadObservation {
            gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset == 0 && !gridState.isScrollInProgress
        }
}

package fr.enry.archivist.ui.timeline

import fr.enry.archivist.share.MAX_SHARE_PHOTOS

/**
 * Share-originals plan step 6: the timeline's selection, as pure functions over an
 * insertion-ordered set of photo ids (android.md "Sharing originals", "Selecting").
 * Selection mode ([active]) is entered explicitly, from Share in the `⋮` menu, and can
 * hold no photo yet; deselecting the last photo stays in it. Only ✕, Back or a share
 * leaves it (an empty [PhotoSelection]). [capped] says an addition was refused because
 * the set was already at [cap].
 */
data class PhotoSelection(
    val ids: Set<String> = emptySet(),
    val capped: Boolean = false,
    val active: Boolean = ids.isNotEmpty(),
)

/** Share picked in the `⋮` menu: selection mode, nothing selected yet. */
fun startSelection(): PhotoSelection = PhotoSelection(active = true)

/** Tap in selection mode: adds or removes [id]. Adding past [cap] is refused. */
fun PhotoSelection.toggle(
    id: String,
    cap: Int = MAX_SHARE_PHOTOS,
): PhotoSelection =
    when {
        id in ids -> PhotoSelection(ids - id, active = true)
        ids.size >= cap -> copy(capped = true)
        else -> PhotoSelection(ids + id, active = true)
    }

/**
 * Long-press-and-drag, in selection mode: the selection as it was when the press began ([base]) plus every
 * photo swept over ([swept], in grid order, anchor to finger). Dragging back shrinks the
 * sweep again, never [base]. Photos beyond [cap] are left out, and [capped] says so.
 */
fun sweepSelection(
    base: Set<String>,
    swept: List<String>,
    cap: Int = MAX_SHARE_PHOTOS,
): PhotoSelection {
    val result = LinkedHashSet(base)
    var capped = false
    for (id in swept) {
        if (id in result) continue
        if (result.size >= cap) {
            capped = true
            break
        }
        result += id
    }
    return PhotoSelection(result, capped, active = true)
}

/** The grid indices between [anchor] and [current], inclusive, in grid order. */
fun sweptIndices(
    anchor: Int,
    current: Int,
): IntRange = minOf(anchor, current)..maxOf(anchor, current)

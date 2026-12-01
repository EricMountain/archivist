package fr.enry.archivist.share

import fr.enry.archivist.data.local.db.UploadQueueEntity
import fr.enry.archivist.data.local.db.UploadState
import fr.enry.archivist.data.repo.PhotoDetail
import fr.enry.archivist.data.repo.RenditionSummary
import fr.enry.archivist.domain.Ulid
import fr.enry.archivist.sync.LOCATION_STRIPPABLE_MIMES
import fr.enry.archivist.sync.LocalFileInfo

/*
 * Share-originals plan step 1: everything about a share that can be decided without I/O.
 * See android.md "Sharing originals" for the reasoning behind each rule.
 */

/** Most photos a single share may hold (decision S6). */
const val MAX_SHARE_PHOTOS = 100

/** How long a prepared batch is kept before the sweep deletes it: long enough for a
 * receiver that reads lazily (Gmail, from a saved draft) to still find the file. */
const val SHARE_BATCH_TTL_MS = 24L * 60 * 60 * 1000

/** The rendition a photo shares as (decision S1): the primary one, which is the
 * display JPEG/HEIC of a JPEG+RAW pair, the still of a Live Photo, the video of a
 * video. Falls back to the first listed when `primaryRend` is somehow absent, the same
 * way repair does. */
fun sharedRendition(detail: PhotoDetail): RenditionSummary? =
    detail.renditions.find { it.renditionId == detail.primaryRend } ?: detail.renditions.firstOrNull()

/** The intent type for a set of files: the exact MIME when they all share it, else the
 * shared top-level type with a wildcard subtype ("image" + "/" + star), else the
 * all-wildcard type. Blank or malformed MIMEs count as unknown. (Not written literally:
 * a slash followed by a star opens a nested comment and breaks KSP; see AGENTS.md.) */
fun shareMimeType(mimes: Collection<String>): String {
    val clean = mimes.map { it.trim().lowercase() }
    if (clean.isEmpty() || clean.any { it.isEmpty() || '/' !in it }) return "*/*"
    if (clean.toSet().size == 1) return clean.first()
    val tops = clean.map { it.substringBefore('/') }.toSet()
    return if (tops.size == 1) "${tops.first()}/*" else "*/*"
}

/** Whether "Remove location" can be honoured for a file of this MIME — the same set
 * [fr.enry.archivist.sync.LocationStripper] handles on upload. */
fun canStripLocation(mime: String): Boolean = mime.lowercase() in LOCATION_STRIPPABLE_MIMES

/**
 * Whether the phone still holds exactly the archived bytes of [rendition], so they can be
 * copied locally instead of downloaded: the upload row finished for this rendition, the
 * file hasn't changed since it was hashed (size and mtime), and its size is also the
 * archived one, which rules out an upload whose location was stripped on the way.
 */
fun localFastPathApplies(
    row: UploadQueueEntity?,
    rendition: RenditionSummary,
    local: LocalFileInfo?,
): Boolean {
    if (row == null || local == null) return false
    if (row.state != UploadState.DONE || row.renditionId != rendition.renditionId) return false
    val rowBytes = row.plainBytes ?: return false
    val rowMtime = row.fileMtimeEpochSec ?: return false
    return local.size == rowBytes && rowBytes == rendition.plainBytes && local.dateModifiedEpochSec == rowMtime
}

/** A name a receiver sees, safe to use as one path segment: no separators, no `.`/`..`,
 * no control characters, not empty, at most 200 characters (keeping the extension). */
fun safeShareFileName(
    name: String,
    fallbackExt: String,
): String {
    val cleaned =
        name.substringAfterLast('/').substringAfterLast('\\')
            .filter { it >= ' ' && it != '\u007f' }
            .trim()
    val usable = cleaned.isNotEmpty() && cleaned != "." && cleaned != ".."
    val base = if (usable) cleaned else "photo" + (fallbackExt.takeIf { it.isNotBlank() }?.let { ".$it" } ?: "")
    if (base.length <= 200) return base
    val ext = base.substringAfterLast('.', "").take(16)
    return if (ext.isEmpty()) base.take(200) else base.take(200 - ext.length - 1) + "." + ext
}

/** Relative paths inside a batch directory, one per file in order: each file gets its own
 * numbered directory so two `IMG_0001.JPG`s from different cameras both keep their name. */
fun batchLayout(names: List<String>): List<String> = names.mapIndexed { i, name -> "$i/$name" }

/** Whether [freeBytes] can hold [neededBytes] with a 10 % margin. */
fun hasRoomFor(
    neededBytes: Long,
    freeBytes: Long,
): Boolean = freeBytes >= neededBytes + neededBytes / 10

/** The batch directory names (ULIDs) older than [SHARE_BATCH_TTL_MS] at [nowMs]. A name
 * that isn't a ULID is stale too: nothing but this code writes there. */
fun expiredBatches(
    names: Collection<String>,
    nowMs: Long,
): List<String> =
    names.filter { name ->
        val ts = Ulid.timestampOf(name)
        ts == null || nowMs - ts >= SHARE_BATCH_TTL_MS
    }

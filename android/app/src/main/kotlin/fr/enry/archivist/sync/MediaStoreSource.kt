package fr.enry.archivist.sync

import java.io.InputStream

/** One MediaStore "bucket" — a folder-shaped grouping of images/video (Camera,
 * Screenshots, WhatsApp Images, …), identified by [bucketId]
 * (`MediaStore.Files.FileColumns.BUCKET_ID`), not a filesystem path. Plan step 2.7
 * ("List device folders via MediaStore") works at this granularity because MediaStore
 * itself has no folder-tree concept below it — this is a flat file index grouped by a
 * derived bucket, not a SAF document tree. */
data class DeviceFolder(
    val bucketId: String,
    val displayName: String,
    val itemCount: Int,
)

/** One image or video MediaStore already knows about, inside a selected folder. */
data class DeviceMediaFile(
    val contentUri: String,
    val displayName: String,
    val bucketId: String,
    val size: Long,
    val dateModified: Long,
    /** `MediaStore` `DATE_ADDED`, epoch seconds — when it arrived on the device, which
     * (unlike [dateModified]) an edit doesn't change. */
    val dateAdded: Long = 0L,
    /** `DATE_TAKEN`, epoch **milliseconds**; null when MediaStore has none. */
    val dateTakenMs: Long? = null,
    val mime: String? = null,
    val width: Int = 0,
    val height: Int = 0,
) {
    /** When the file was last known to be incomplete, epoch seconds: what a scan cutoff has
     * to be compared with. [dateAdded] alone is too early for a video. The camera inserts
     * the row when recording *starts*, and MediaStore hides it (`IS_PENDING`) until the
     * recording ends, so a scan in between can't see it but does move the cutoff past
     * [dateAdded]. [dateModified] is the last write, just before the file becomes visible. */
    val arrivedAt: Long get() = maxOf(dateAdded, dateModified)
}

/**
 * What [MediaStoreSource.requestDelete] produced — plan step 2.13's "remove from both".
 * Deleting a `MediaStore` entry the app doesn't itself own (the ordinary case: these are
 * the user's own camera-roll photos) requires the user's own confirmation on API 29+, so
 * this can't just return a boolean.
 */
sealed interface MediaDeleteOutcome {
    /** Deleted with no confirmation needed — the only possible outcome below API 29,
     * which predates scoped storage's delete restrictions entirely. */
    data object Deleted : MediaDeleteOutcome

    /** The caller must launch this via
     * `ActivityResultContracts.StartIntentSenderForResult` — approving it *is* the
     * deletion (the system performs it directly), there is no further call to make on a
     * successful result. */
    data class NeedsConfirmation(val intentSender: android.content.IntentSender) : MediaDeleteOutcome

    data class Failed(val message: String) : MediaDeleteOutcome
}

/**
 * The one seam between [Scanner]/the folder-selection UI and the real
 * `ContentResolver` — a fake stands in for tests, the same role
 * [fr.enry.archivist.crypto.DeviceKeyProvider] plays for `AndroidKeyStore`: nothing in
 * this JVM test environment has a real one to query.
 */
interface MediaStoreSource {
    suspend fun listFolders(): List<DeviceFolder>

    /** With [arrivedAfterEpochSec], only files whose [DeviceMediaFile.arrivedAt] is later than it. */
    suspend fun listFiles(
        bucketId: String,
        arrivedAfterEpochSec: Long? = null,
    ): List<DeviceMediaFile>

    /** MediaStore's current row for each of [contentUris] it still has. */
    suspend fun filesByUri(contentUris: List<String>): List<DeviceMediaFile>

    /** Caller closes it. [Scanner] reads the whole file exactly once, computing the
     * content hash from this same stream — see its class doc. */
    fun openInputStream(contentUri: String): InputStream

    /** Plan step 2.13's "remove from both" — deletes one asset's local file(s) (a
     * multi-rendition asset can have more than one) from `MediaStore`. */
    suspend fun requestDelete(contentUris: List<String>): MediaDeleteOutcome

    /** What MediaStore says now about one file, or null when it no longer knows it.
     * Sharing uses it to tell whether the archived original is still on the phone
     * unchanged (android.md "Sharing originals", local fast path). The default answers
     * "unknown", which only ever costs a download. */
    suspend fun fileInfo(contentUri: String): LocalFileInfo? = null
}

/** A local file's MediaStore `SIZE` and `DATE_MODIFIED` (epoch seconds). */
data class LocalFileInfo(val size: Long, val dateModifiedEpochSec: Long)

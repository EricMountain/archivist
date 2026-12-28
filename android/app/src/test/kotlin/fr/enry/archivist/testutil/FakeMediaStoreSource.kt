package fr.enry.archivist.testutil

import fr.enry.archivist.sync.DeviceFolder
import fr.enry.archivist.sync.DeviceMediaFile
import fr.enry.archivist.sync.LocalFileInfo
import fr.enry.archivist.sync.MediaDeleteOutcome
import fr.enry.archivist.sync.MediaStoreSource
import java.io.ByteArrayInputStream
import java.io.InputStream

/** Stands in for [fr.enry.archivist.sync.AndroidMediaStoreSource] — no JVM unit test
 * environment has a real `ContentResolver` to query. */
class FakeMediaStoreSource : MediaStoreSource {
    private val folders = mutableListOf<DeviceFolder>()
    private val filesByBucket = mutableMapOf<String, MutableList<DeviceMediaFile>>()
    private val contentByUri = mutableMapOf<String, ByteArray>()

    /** Set by a test to control what [requestDelete] returns; defaults to immediate
     * success (the API-below-30 no-confirmation-needed path) since most tests don't
     * care about the confirmation branch specifically. */
    var deleteOutcome: MediaDeleteOutcome = MediaDeleteOutcome.Deleted
    val deleteRequests = mutableListOf<List<String>>()

    fun addFile(
        bucketId: String,
        bucketName: String,
        contentUri: String,
        displayName: String,
        content: ByteArray,
        dateAdded: Long = 0L,
        dateTakenMs: Long? = null,
        dateModified: Long = 0L,
    ) {
        val file = DeviceMediaFile(contentUri, displayName, bucketId, content.size.toLong(), dateModified, dateAdded, dateTakenMs, "image/jpeg")
        filesByBucket.getOrPut(bucketId) { mutableListOf() }.add(file)
        contentByUri[contentUri] = content
        val existingIndex = folders.indexOfFirst { it.bucketId == bucketId }
        if (existingIndex == -1) {
            folders.add(DeviceFolder(bucketId, bucketName, 1))
        } else {
            folders[existingIndex] = folders[existingIndex].copy(itemCount = folders[existingIndex].itemCount + 1)
        }
    }

    override suspend fun listFolders(): List<DeviceFolder> = folders.toList()

    override suspend fun listFiles(
        bucketId: String,
        arrivedAfterEpochSec: Long?,
    ): List<DeviceMediaFile> =
        filesByBucket[bucketId].orEmpty().filter { arrivedAfterEpochSec == null || it.arrivedAt > arrivedAfterEpochSec }

    override suspend fun filesByUri(contentUris: List<String>): List<DeviceMediaFile> =
        filesByBucket.values.flatten().filter { it.contentUri in contentUris }

    /** The file is deleted from the phone outside the app. */
    fun removeFile(contentUri: String) {
        filesByBucket.values.forEach { files -> files.removeAll { it.contentUri == contentUri } }
    }

    override fun openInputStream(contentUri: String): InputStream =
        ByteArrayInputStream(contentByUri[contentUri] ?: error("no fake content for $contentUri"))

    /** What [fileInfo] answers per URI; unset URIs answer null (not in MediaStore). */
    val fileInfos = mutableMapOf<String, LocalFileInfo>()

    override suspend fun fileInfo(contentUri: String): LocalFileInfo? = fileInfos[contentUri]

    /** Puts [content] at [contentUri] without listing it in a folder. */
    fun putContent(
        contentUri: String,
        content: ByteArray,
    ) {
        contentByUri[contentUri] = content
    }

    override suspend fun requestDelete(contentUris: List<String>): MediaDeleteOutcome {
        deleteRequests.add(contentUris)
        if (deleteOutcome is MediaDeleteOutcome.Deleted) {
            contentUris.forEach { uri -> contentByUri.remove(uri) }
        }
        return deleteOutcome
    }
}

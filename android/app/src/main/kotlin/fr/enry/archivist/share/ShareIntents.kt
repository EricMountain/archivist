package fr.enry.archivist.share

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider

/**
 * Share-originals plan step 3: the intent that hands prepared files to another app
 * (android.md "Sharing originals", "Handing over"). `ACTION_SEND` for one file,
 * `ACTION_SEND_MULTIPLE` for several; every URI is also in `ClipData`, since a read grant
 * only reaches the app picked in the chooser through `ClipData`. No text extras: nothing
 * but the files leaves.
 */
object ShareIntents {
    fun authority(context: Context): String = "${context.packageName}.share"

    fun uriFor(
        context: Context,
        file: SharedFile,
    ): Uri = FileProvider.getUriForFile(context, authority(context), file.file)

    /** The chooser to start; [files] must be non-empty and live under the share directory. */
    fun chooser(
        context: Context,
        files: List<SharedFile>,
        title: CharSequence? = null,
    ): Intent {
        require(files.isNotEmpty()) { "nothing to share" }
        val uris = files.map { uriFor(context, it) }
        val type = shareMimeType(files.map { it.mime })
        val send =
            if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.single())
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        send.type = type
        send.clipData =
            ClipData.newRawUri(files.first().displayName, uris.first()).also { clip ->
                uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, title)
    }
}

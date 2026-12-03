package fr.enry.archivist.ui.timeline

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Size
import androidx.annotation.RequiresApi
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A grid thumbnail of a file on this phone: the system's own cached one, so a photo or a
 * video costs neither a full decode nor anything in our disk cache. */
data class DeviceThumbRef(
    val uri: String,
)

/** What `AsyncImage` should load for [uri]. `loadThumbnail` is API 29+; below that Coil
 * reads the image itself, and a video shows as an empty cell. */
internal fun deviceThumbModel(uri: String): Any = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) DeviceThumbRef(uri) else uri

class DeviceThumbFetcher(
    private val ref: DeviceThumbRef,
    private val context: Context,
) : Fetcher {
    @RequiresApi(Build.VERSION_CODES.Q)
    override suspend fun fetch(): FetchResult =
        withContext(Dispatchers.IO) {
            val bitmap = context.contentResolver.loadThumbnail(Uri.parse(ref.uri), Size(THUMB_PX, THUMB_PX), null)
            ImageFetchResult(image = bitmap.asImage(), isSampled = true, dataSource = DataSource.DISK)
        }

    class Factory : Fetcher.Factory<DeviceThumbRef> {
        override fun create(
            data: DeviceThumbRef,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher = DeviceThumbFetcher(data, options.context)
    }

    private companion object {
        const val THUMB_PX = 512
    }
}

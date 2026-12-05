package fr.enry.archivist.ui.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import fr.enry.archivist.ui.preview.PauseWhenStopped
import fr.enry.archivist.ui.timeline.deviceThumbModel

/**
 * One page of [DetailScreen]'s pager for a photo or video that's still only on this phone
 * (android.md, "Photos not uploaded yet"). It reads the file in place. Only the current
 * page plays a video; the others show its MediaStore thumbnail, as the grid does.
 */
@Composable
internal fun DevicePhotoPage(
    uri: String,
    mime: String,
    isCurrent: Boolean,
) {
    Box(Modifier.fillMaxSize().clipToBounds()) {
        when {
            !mime.startsWith("video/") -> ZoomableDeviceImage(uri)
            isCurrent -> DeviceVideo(uri)
            else -> AsyncImage(model = deviceThumbModel(uri), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun ZoomableDeviceImage(uri: String) {
    var scale by remember(uri) { mutableFloatStateOf(1f) }
    var offset by remember(uri) { mutableStateOf(Offset.Zero) }
    AsyncImage(
        model = uri,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier =
            Modifier
                .fillMaxSize()
                .pointerInput(uri) {
                    detectPinchZoom(canPanWithOneFinger = { scale > 1f }) { zoomChange, panChange ->
                        scale = (scale * zoomChange).coerceIn(1f, 6f)
                        offset = if (scale <= 1f) Offset.Zero else offset + panChange
                    }
                }
                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
    )
}

/** Unlike [VideoPlayer], never deletes what it plays: this is the user's own file. */
@Composable
private fun DeviceVideo(uri: String) {
    val context = LocalContext.current
    val player =
        remember(uri) {
            ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(uri))
                prepare()
                playWhenReady = true
            }
        }
    PauseWhenStopped(player)
    DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(factory = { PlayerView(it).apply { this.player = player } }, modifier = Modifier.fillMaxSize())
}

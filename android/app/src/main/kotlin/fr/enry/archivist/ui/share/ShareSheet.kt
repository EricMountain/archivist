package fr.enry.archivist.ui.share

import android.content.ActivityNotFoundException
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fr.enry.archivist.share.ShareIntents
import fr.enry.archivist.ui.detail.formatBytes

/** Test tags, shared with `ShareSheetUiTest`. */
object ShareSheetTags {
    const val REMOVE_LOCATION = "share-remove-location"
    const val KEEP_LOCATION = "share-keep-location"
    const val CONFIRM = "share-confirm"
}

/**
 * The share dialog (android.md "Sharing originals"): confirm with Remove location, then
 * progress, then the system chooser. Shows nothing while [ShareViewModel] is idle, so a
 * screen can host it unconditionally and call [ShareViewModel.start] to open it.
 */
@Composable
fun ShareSheet(viewModel: ShareViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val removeLocation by viewModel.removeLocation.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val launch = state as? ShareUiState.Launch
    if (launch != null) {
        LaunchedEffect(launch) {
            try {
                context.startActivity(ShareIntents.chooser(context, launch.files))
            } catch (e: ActivityNotFoundException) {
                // No chooser on this device: nothing more to do than close.
            }
            viewModel.onLaunched()
        }
        return
    }
    if (state is ShareUiState.Idle) return

    ShareDialogContent(
        state = state,
        removeLocation = removeLocation,
        onRemoveLocation = viewModel::setRemoveLocation,
        onConfirm = viewModel::confirm,
        onRetry = viewModel::retry,
        onShareReady = viewModel::shareReady,
        onDismiss = viewModel::dismiss,
    )
}

@Composable
internal fun ShareDialogContent(
    state: ShareUiState,
    removeLocation: Boolean,
    onRemoveLocation: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onRetry: () -> Unit,
    onShareReady: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title(state)) },
        text = { Body(state, removeLocation, onRemoveLocation) },
        confirmButton = {
            when (state) {
                is ShareUiState.Ready ->
                    TextButton(onClick = onConfirm, modifier = Modifier.testTag(ShareSheetTags.CONFIRM)) { Text("Share") }
                is ShareUiState.PartlyFailed ->
                    Row {
                        TextButton(onClick = onRetry) { Text("Retry") }
                        if (state.ready.isNotEmpty()) TextButton(onClick = onShareReady) { Text("Share the rest") }
                    }
                else -> {}
            }
        },
        dismissButton = {
            val label =
                when (state) {
                    is ShareUiState.Ready, is ShareUiState.Inspecting, is ShareUiState.Preparing, is ShareUiState.PartlyFailed -> "Cancel"
                    else -> "Close"
                }
            TextButton(onClick = onDismiss) { Text(label) }
        },
    )
}

private fun title(state: ShareUiState): String =
    when (state) {
        is ShareUiState.Inspecting -> "Share ${photos(state.count)}"
        is ShareUiState.Ready -> "Share ${photos(state.candidates.size)} · ${formatBytes(state.totalBytes)}"
        is ShareUiState.Preparing -> "Preparing ${state.progress.filesDone} of ${state.progress.filesTotal}"
        is ShareUiState.PartlyFailed -> "${photos(state.failures.size)} couldn't be prepared"
        is ShareUiState.NotEnoughSpace -> "Not enough space"
        ShareUiState.Locked -> "Locked"
        is ShareUiState.Failed -> "Couldn't share"
        ShareUiState.Idle, is ShareUiState.Launch -> ""
    }

@Composable
private fun Body(
    state: ShareUiState,
    removeLocation: Boolean,
    onRemoveLocation: (Boolean) -> Unit,
) {
    when (state) {
        is ShareUiState.Inspecting ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("Getting the originals' details…")
            }
        is ShareUiState.Ready ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .testTag(ShareSheetTags.REMOVE_LOCATION)
                            .toggleable(value = removeLocation, role = Role.Switch, onValueChange = onRemoveLocation),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Remove location", modifier = Modifier.weight(1f))
                    Switch(checked = removeLocation, onCheckedChange = null)
                }
                Text(
                    if (removeLocation) {
                        "GPS coordinates are removed from the copies sent. The rest of the original is unchanged."
                    } else {
                        "The originals are sent exactly as stored, including where they were taken."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                val keep = state.keepLocation
                if (removeLocation && keep.isNotEmpty()) {
                    Text(
                        "${files(keep.size)} will keep ${if (keep.size == 1) "its" else "their"} location: " +
                            keep.joinToString(", "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag(ShareSheetTags.KEEP_LOCATION),
                    )
                }
                if (state.unavailable.isNotEmpty()) {
                    Text(
                        "${photos(state.unavailable.size)} couldn't be loaded and won't be shared.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        is ShareUiState.Preparing -> {
            val p = state.progress
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LinearProgressIndicator(
                    progress = { if (p.bytesTotal > 0) p.bytesDone.toFloat() / p.bytesTotal else 0f },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                )
                Text("${formatBytes(p.bytesDone)} of ${formatBytes(p.bytesTotal)}")
            }
        }
        is ShareUiState.PartlyFailed ->
            Text(
                state.failures.joinToString("\n") { it.message }.let { reasons ->
                    "${if (state.ready.isEmpty()) "Nothing" else photos(state.ready.size)} ready to share.\n$reasons"
                },
            )
        is ShareUiState.NotEnoughSpace ->
            Text("Not enough space on this phone to prepare these files (${formatBytes(state.neededBytes)} needed).")
        ShareUiState.Locked -> Text("Unlock the app to share originals.")
        is ShareUiState.Failed -> Text(state.message)
        ShareUiState.Idle, is ShareUiState.Launch -> {}
    }
}

private fun photos(n: Int) = if (n == 1) "1 photo" else "$n photos"

private fun files(n: Int) = if (n == 1) "1 file" else "$n files"

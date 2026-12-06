package fr.enry.archivist.ui.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import fr.enry.archivist.crypto.NoteCodec
import fr.enry.archivist.data.repo.PhotoDetail

/** Characters in [text] as the server and [NoteCodec] count them: code points. */
internal fun noteLength(text: String): Int = text.trim().let { it.codePointCount(0, it.length) }

/**
 * The detail screen's note (notes plan step 5): the text, or "Add a note" when there's
 * none. Tapping it opens [EditNoteDialog]. A note this device couldn't decrypt says so
 * and isn't editable, so it can't be overwritten blind.
 */
@Composable
internal fun NoteBlock(
    detail: PhotoDetail,
    onEdit: () -> Unit,
) {
    when {
        detail.noteDecryptFailed ->
            Text(
                "This photo has a note this device couldn't decrypt.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        detail.note != null ->
            Text(
                detail.note,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.clickable(onClickLabel = "Edit note", role = Role.Button, onClick = onEdit).testTag("note-text"),
            )
        else ->
            TextButton(onClick = onEdit, modifier = Modifier.testTag("note-add")) { Text("Add a note") }
    }
}

/**
 * Writes or edits a photo's note: a multi-line field with a character count. Save is
 * disabled past [NoteCodec.MAX_CODE_POINTS] characters, and saving an empty field clears
 * the note (the server stores no empty note). "Clear" does the same in one tap when there
 * is a note to clear.
 */
@Composable
fun EditNoteDialog(
    initialText: String,
    onDismiss: () -> Unit,
    onConfirm: (text: String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(initialText) }
    val length = noteLength(text)
    val tooLong = length > NoteCodec.MAX_CODE_POINTS
    val unchanged = text.trim() == initialText.trim()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initialText.isEmpty()) "Add a note" else "Edit note") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text("What's in this photo? Who, where, why…") },
                    isError = tooLong,
                    supportingText = {
                        Text(
                            "$length / ${NoteCodec.MAX_CODE_POINTS}" +
                                " · Encrypted on this device; searchable from the timeline.",
                        )
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp).testTag("note-field"),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }, enabled = !tooLong && !unchanged) { Text("Save") }
        },
        dismissButton = {
            Column {
                if (initialText.isNotEmpty()) {
                    TextButton(onClick = { onConfirm("") }) { Text("Clear note") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

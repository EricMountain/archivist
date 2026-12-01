package fr.enry.archivist.ui.share

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.enry.archivist.data.repo.RenditionSummary
import fr.enry.archivist.share.ShareCandidate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Share-originals plan step 4: the dialog's Ready state. */
class ShareSheetUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun candidate(
        name: String,
        mime: String,
        bytes: Long,
    ) = ShareCandidate(
        photoId = name,
        encDek = "d",
        rendition =
            RenditionSummary(
                renditionId = "r$name",
                role = "display",
                path = "-1/$name",
                ext = name.substringAfterLast('.'),
                mime = mime,
                s3Key = "raw/$name",
                contentHash = "h",
                bytes = bytes,
                plainBytes = bytes,
                width = 1,
                height = 1,
                encIv = null,
                encChunkSize = 0,
                addedAt = "2026-01-01T00:00:00.000Z",
            ),
        fileName = name,
    )

    @Test
    fun switchTogglesAndUnstrippableFilesAreListedOnlyWhileRemoving() {
        var remove by mutableStateOf(true)
        var confirmed = 0
        val state =
            ShareUiState.Ready(
                listOf(candidate("IMG_1.JPG", "image/jpeg", 1_048_576), candidate("IMG_1.DNG", "image/x-adobe-dng", 1_048_576)),
                unavailable = emptyList(),
            )
        composeRule.setContent {
            ShareDialogContent(
                state = state,
                removeLocation = remove,
                onRemoveLocation = { remove = it },
                onConfirm = { confirmed++ },
                onRetry = {},
                onShareReady = {},
                onDismiss = {},
            )
        }
        composeRule.onNodeWithText("Share 2 photos · 2.0 MB").assertExists()
        composeRule.onNodeWithTag(ShareSheetTags.REMOVE_LOCATION).assertIsOn()
        composeRule.onNodeWithTag(ShareSheetTags.KEEP_LOCATION).assertTextContains("IMG_1.DNG", substring = true)

        composeRule.onNodeWithTag(ShareSheetTags.REMOVE_LOCATION).performClick()
        composeRule.onNodeWithTag(ShareSheetTags.REMOVE_LOCATION).assertIsOff()
        composeRule.onNodeWithTag(ShareSheetTags.KEEP_LOCATION).assertDoesNotExist()

        composeRule.onNodeWithTag(ShareSheetTags.CONFIRM).performClick()
        composeRule.waitForIdle()
        assertEquals(1, confirmed)
    }
}

package fr.enry.archivist.ui.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import fr.enry.archivist.data.local.db.AssetStatus
import fr.enry.archivist.data.local.db.PhotoEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Share-originals plan step 6: the grid's selection gestures, on the same [PhotoCell] and
 * [dragToSelect] the timeline uses, over a plain grid (no pager, no network: `host` null
 * draws placeholders, which keep their tap handler and badge).
 */
class SelectionUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val photos =
        (0 until 12).map { i ->
            PhotoEntity(
                photoId = "p$i",
                takenAt = "2026-01-01T00:00:${"%02d".format(i)}.000Z",
                tzOffsetMin = 0,
                mime = "image/jpeg",
                width = 1,
                height = 1,
                status = AssetStatus.READY,
                thumbs = emptyMap(),
                encDek = "d",
                encKeyId = "k",
            )
        }

    private var selection by mutableStateOf(PhotoSelection())
    private val opened = mutableListOf<String>()

    private fun setGrid() {
        composeRule.setContent {
            val gridState = rememberLazyGridState()
            val hooks = GridSelectionHooks(selection) { base, swept -> selection = sweepSelection(base, swept) }
            val gestures = rememberGridSelectionGestures(gridState, { i -> photos.getOrNull(i)?.photoId }, hooks)
            Box(Modifier.fillMaxSize()) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    state = gridState,
                    userScrollEnabled = gestures.userScrollEnabled,
                    modifier = Modifier.fillMaxSize().then(gestures.modifier),
                ) {
                    items(photos, key = { it.photoId }) { photo ->
                        Box(Modifier.testTag(photo.photoId)) {
                            PhotoCell(
                                photo,
                                host = null,
                                playPreview = false,
                                onClick = {
                                    gestures.click {
                                        if (selection.active) selection = selection.toggle(photo.photoId) else opened += photo.photoId
                                    }
                                },
                                selected = if (selection.active) photo.photoId in selection.ids else null,
                            )
                        }
                    }
                }
                if (selection.active) {
                    SelectionBar(selection, onClear = { selection = PhotoSelection() }, onShare = {}, modifier = Modifier.align(Alignment.TopCenter))
                }
            }
        }
    }

    @Test
    fun longPressSelectsWithoutOpening_thenTapsToggle() {
        setGrid()
        composeRule.onNodeWithTag("p4").performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(setOf("p4"), selection.ids)
        assertTrue("the long press must not also open the photo", opened.isEmpty())
        composeRule.onNodeWithTag(SelectionTags.COUNT).assertTextEquals("1 selected")

        composeRule.onNodeWithTag("p7").performClick()
        composeRule.onNodeWithTag("p4").performClick()
        composeRule.waitForIdle()
        assertEquals(setOf("p7"), selection.ids)
        assertTrue(opened.isEmpty())

        composeRule.onNodeWithTag(SelectionTags.CLEAR).performClick()
        composeRule.waitForIdle()
        assertEquals(emptySet<String>(), selection.ids)
        composeRule.onNodeWithTag("p1").performClick()
        assertEquals(listOf("p1"), opened)
    }

    @Test
    fun longPressAndDragSweepsARange() {
        setGrid()
        // From p3 (row 1, col 0) down to p8 (row 2, col 2): p3..p8 in grid order.
        val start = composeRule.onNodeWithTag("p3").fetchSemanticsNode().boundsInRoot.center
        val end = composeRule.onNodeWithTag("p8").fetchSemanticsNode().boundsInRoot.center
        composeRule.onNodeWithTag("p3").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            val delta = end - start
            for (step in 1..10) moveTo(center + delta * (step / 10f))
            up()
        }
        composeRule.waitForIdle()
        assertEquals(setOf("p3", "p4", "p5", "p6", "p7", "p8"), selection.ids)
        assertTrue(opened.isEmpty())
    }
}

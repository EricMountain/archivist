package fr.enry.archivist.ui.detail

import android.content.Context
import fr.enry.archivist.data.local.InstanceStore
import fr.enry.archivist.data.repo.DeleteRepository
import fr.enry.archivist.data.repo.LocationUpdateRepository
import fr.enry.archivist.data.repo.NoteRepository
import fr.enry.archivist.data.repo.NoteSaveOutcome
import fr.enry.archivist.data.repo.NoteTarget
import fr.enry.archivist.data.repo.PhotoDetail
import fr.enry.archivist.data.repo.PhotoDetailRepository
import fr.enry.archivist.data.repo.PhotoRepository
import fr.enry.archivist.data.repo.PlaceFilterRepository
import fr.enry.archivist.data.repo.RepairRepository
import fr.enry.archivist.data.repo.RotateRepository
import fr.enry.archivist.data.repo.TakenAtRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.mockito.kotlin.whenever

/** Notes plan step 5: [DetailViewModel]'s note save, over a mocked [NoteRepository]
 * ([NoteRepositoryTest] covers the repository itself). */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailViewModelNoteTest {
    private val dispatcher = StandardTestDispatcher()
    private val noteRepo = mock<NoteRepository>()
    private val detailRepo = mock<PhotoDetailRepository>()

    private fun viewModel(): DetailViewModel {
        val photoRepository = mock<PhotoRepository>().also { whenever(it.observeTimeline()).thenReturn(flowOf(emptyList())) }
        val instanceStore = mock<InstanceStore>().also { whenever(it.current).thenReturn(flowOf(null)) }
        return DetailViewModel(
            photoRepository = photoRepository,
            photoDetailRepository = detailRepo,
            deleteRepository = mock<DeleteRepository>(),
            repairRepository = mock<RepairRepository>(),
            takenAtRepository = mock<TakenAtRepository>(),
            rotateRepository = mock<RotateRepository>(),
            locationUpdateRepository = mock<LocationUpdateRepository>(),
            noteRepository = noteRepo,
            placeFilterRepository = mock<PlaceFilterRepository>(),
            instanceStore = instanceStore,
            context = mock<Context>(),
        )
    }

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val detail =
        PhotoDetail(
            photoId = "p1",
            stem = "IMG_1",
            encDek = "dek",
            takenAt = "2026-08-30T10:00:00.000Z",
            tzOffsetMin = 0,
            takenAtSrc = "exif",
            tzSrc = "exif-offset",
            mime = "image/jpeg",
            width = 1,
            height = 1,
            primaryRend = "r1",
            renditionsCount = 1,
            groupSrc = "stem",
            deviceKey = null,
            status = "ready",
            uploadedAt = "2026-08-30T10:00:00.000Z",
            deletedAt = null,
            deletedBy = null,
            cameraMake = null,
            cameraModel = null,
            exifDecryptFailed = false,
            renditions = emptyList(),
            note = "Fushimi Inari at dawn",
            noteRev = 2,
        )

    @Test
    fun `save sends the detail's rev and swaps in the saved note`() =
        runTest(dispatcher) {
            noteRepo.stub { onBlocking { save(any(), any()) } doReturn NoteSaveOutcome.Saved(3, "Inari, again") }
            val vm = viewModel()
            vm.saveNote(detail, "Inari, again")
            assertEquals(NoteUiState.InProgress, vm.noteState.value)
            advanceUntilIdle()
            assertEquals(NoteUiState.Saved, vm.noteState.value)
            assertEquals(PhotoDetailUiState.Loaded(detail.copy(note = "Inari, again", noteRev = 3)), vm.details.value["p1"])
            val target = argumentCaptor<NoteTarget>()
            verify(noteRepo).save(target.capture(), eq("Inari, again"))
            assertEquals(2, target.firstValue.noteRev)
            assertEquals("dek", target.firstValue.encDek)

            vm.dismissNote()
            assertEquals(NoteUiState.Idle, vm.noteState.value)
        }

    @Test
    fun `clearing leaves no note`() =
        runTest(dispatcher) {
            noteRepo.stub { onBlocking { save(any(), any()) } doReturn NoteSaveOutcome.Saved(3, null) }
            val vm = viewModel()
            vm.saveNote(detail, "")
            advanceUntilIdle()
            assertEquals(PhotoDetailUiState.Loaded(detail.copy(note = null, noteRev = 3)), vm.details.value["p1"])
        }

    @Test
    fun `a conflict reloads the detail, showing the other device's note`() =
        runTest(dispatcher) {
            val theirs = detail.copy(note = "Their version", noteRev = 3)
            noteRepo.stub { onBlocking { save(any(), any()) } doReturn NoteSaveOutcome.Conflict }
            detailRepo.stub { onBlocking { fetchDetail("p1") } doReturn theirs }
            val vm = viewModel()
            vm.saveNote(detail, "Mine")
            advanceUntilIdle()
            assertEquals(NoteUiState.Conflict, vm.noteState.value)
            assertEquals(PhotoDetailUiState.Loaded(theirs), vm.details.value["p1"])
        }

    @Test
    fun `an error leaves the detail alone`() =
        runTest(dispatcher) {
            noteRepo.stub { onBlocking { save(any(), any()) } doReturn NoteSaveOutcome.Error("HTTP 500") }
            val vm = viewModel()
            vm.saveNote(detail, "Mine")
            advanceUntilIdle()
            assertEquals(NoteUiState.Error("HTTP 500"), vm.noteState.value)
            assertEquals(null, vm.details.value["p1"])
        }
}

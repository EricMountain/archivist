package fr.enry.archivist.ui.share

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import fr.enry.archivist.crypto.ImageLockedException
import fr.enry.archivist.data.local.ShareSettingsStore
import fr.enry.archivist.share.PrepareResult
import fr.enry.archivist.share.ShareCandidate
import fr.enry.archivist.share.ShareFailure
import fr.enry.archivist.share.ShareInspection
import fr.enry.archivist.share.SharePreparer
import fr.enry.archivist.share.ShareProgress
import fr.enry.archivist.share.ShareRequest
import fr.enry.archivist.share.SharedFile
import fr.enry.archivist.share.rendition
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Share-originals plan step 4. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShareViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var tempDir: File
    private lateinit var preparer: FakePreparer
    private lateinit var viewModel: ShareViewModel

    private fun candidate(
        id: String,
        mime: String = "image/jpeg",
        bytes: Long = 10,
    ) = ShareCandidate(id, "dek", rendition("r$id", mime = mime, plainBytes = bytes), "IMG_$id")

    private fun shared(id: String) = SharedFile(File(tempDir, id), "image/jpeg", id)

    inner class FakePreparer : SharePreparer {
        var inspections = ArrayDeque<ShareInspection>()
        var results = ArrayDeque<() -> PrepareResult>()
        val prepared = mutableListOf<Pair<List<String>, Boolean>>()
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun inspect(requests: List<ShareRequest>): ShareInspection = inspections.removeFirst()

        override suspend fun prepare(
            candidates: List<ShareCandidate>,
            removeLocation: Boolean,
            nowMs: Long,
            onProgress: (ShareProgress) -> Unit,
        ): PrepareResult {
            prepared += candidates.map { it.photoId } to removeLocation
            onProgress(ShareProgress(1, candidates.size, 5, 20))
            gate?.await()
            return results.removeFirst()()
        }
    }

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        tempDir = Files.createTempDirectory("share-vm-test").toFile()
        preparer = FakePreparer()
        viewModel =
            ShareViewModel(
                preparer,
                ShareSettingsStore(
                    // On the test dispatcher, so advanceUntilIdle covers DataStore's own work and
                    // nothing resumes on Main after resetMain.
                    PreferenceDataStoreFactory.create(
                        scope = CoroutineScope(dispatcher + SupervisorJob()),
                        produceFile = { File(tempDir, "share.preferences_pb") },
                    ),
                ),
            )
    }

    @AfterEach
    fun tearDown() {
        // The switch's DataStore collector would otherwise resume on Main after resetMain.
        viewModel.viewModelScope.cancel()
        Dispatchers.resetMain()
        tempDir.deleteRecursively()
    }

    @Test
    fun `inspect then ready, with sizes, unavailable photos and files keeping location`() =
        runTest(dispatcher) {
            preparer.inspections +=
                ShareInspection(
                    listOf(candidate("A", bytes = 10), candidate("B", mime = "image/x-adobe-dng", bytes = 30)),
                    listOf(ShareFailure("C", "HTTP 404")),
                )
            viewModel.start(listOf(ShareRequest("A"), ShareRequest("B"), ShareRequest("C")))
            assertEquals(ShareUiState.Inspecting(3), viewModel.state.value)
            advanceUntilIdle()
            val ready = viewModel.state.value as ShareUiState.Ready
            assertEquals(40L, ready.totalBytes)
            assertEquals(listOf("IMG_B"), ready.keepLocation)
            assertEquals(listOf("C"), ready.unavailable.map { it.photoId })
            assertTrue(viewModel.removeLocation.value, "on by default")
        }

    @Test
    fun `confirm prepares with the remembered switch and launches`() =
        runTest(dispatcher) {
            preparer.inspections += ShareInspection(listOf(candidate("A")), listOf(ShareFailure("C", "gone")))
            preparer.results += { PrepareResult.Prepared(tempDir, listOf(shared("A")), emptyList()) }
            viewModel.start(listOf(ShareRequest("A"), ShareRequest("C")))
            advanceUntilIdle()
            viewModel.setRemoveLocation(false)
            advanceUntilIdle()
            assertEquals(false, viewModel.removeLocation.first())
            viewModel.confirm()
            advanceUntilIdle()
            assertEquals(listOf(listOf("A") to false), preparer.prepared)
            // C was already reported as unavailable and accepted by pressing Share.
            assertEquals(ShareUiState.Launch(listOf(shared("A"))), viewModel.state.value)
            viewModel.onLaunched()
            assertEquals(ShareUiState.Idle, viewModel.state.value)
        }

    @Test
    fun `progress is shown while preparing, and cancel closes`() =
        runTest(dispatcher) {
            preparer.inspections += ShareInspection(listOf(candidate("A"), candidate("B")), emptyList())
            preparer.gate = CompletableDeferred()
            viewModel.start(listOf(ShareRequest("A"), ShareRequest("B")))
            advanceUntilIdle()
            viewModel.confirm()
            advanceUntilIdle()
            assertEquals(ShareUiState.Preparing(ShareProgress(1, 2, 5, 20)), viewModel.state.value)
            viewModel.dismiss()
            assertEquals(ShareUiState.Idle, viewModel.state.value)
        }

    @Test
    fun `partial failure offers the rest, and retry merges`() =
        runTest(dispatcher) {
            preparer.inspections += ShareInspection(listOf(candidate("A"), candidate("B")), emptyList())
            preparer.results += { PrepareResult.Prepared(tempDir, listOf(shared("A")), listOf(ShareFailure("B", "HTTP 500"))) }
            viewModel.start(listOf(ShareRequest("A"), ShareRequest("B")))
            advanceUntilIdle()
            viewModel.confirm()
            advanceUntilIdle()
            assertEquals(ShareUiState.PartlyFailed(listOf(shared("A")), listOf(ShareFailure("B", "HTTP 500"))), viewModel.state.value)

            preparer.inspections += ShareInspection(listOf(candidate("B")), emptyList())
            preparer.results += { PrepareResult.Prepared(tempDir, listOf(shared("B")), emptyList()) }
            viewModel.retry()
            advanceUntilIdle()
            assertEquals(ShareUiState.Launch(listOf(shared("A"), shared("B"))), viewModel.state.value)
        }

    @Test
    fun `share the rest launches what is ready`() =
        runTest(dispatcher) {
            preparer.inspections += ShareInspection(listOf(candidate("A"), candidate("B")), emptyList())
            preparer.results += { PrepareResult.Prepared(tempDir, listOf(shared("A")), listOf(ShareFailure("B", "x"))) }
            viewModel.start(listOf(ShareRequest("A"), ShareRequest("B")))
            advanceUntilIdle()
            viewModel.confirm()
            advanceUntilIdle()
            viewModel.shareReady()
            assertEquals(ShareUiState.Launch(listOf(shared("A"))), viewModel.state.value)
        }

    @Test
    fun `nothing loadable, no space, and locked each end in their own state`() =
        runTest(dispatcher) {
            preparer.inspections += ShareInspection(emptyList(), listOf(ShareFailure("A", "HTTP 404")))
            viewModel.start(listOf(ShareRequest("A")))
            advanceUntilIdle()
            assertEquals(ShareUiState.Failed("Couldn't load this photo."), viewModel.state.value)

            preparer.inspections += ShareInspection(listOf(candidate("A")), emptyList())
            preparer.results += { PrepareResult.NotEnoughSpace(123) }
            viewModel.start(listOf(ShareRequest("A")))
            advanceUntilIdle()
            viewModel.confirm()
            advanceUntilIdle()
            assertEquals(ShareUiState.NotEnoughSpace(123), viewModel.state.value)

            preparer.inspections += ShareInspection(listOf(candidate("A")), emptyList())
            preparer.results += { throw ImageLockedException() }
            viewModel.start(listOf(ShareRequest("A")))
            advanceUntilIdle()
            viewModel.confirm()
            advanceUntilIdle()
            assertEquals(ShareUiState.Locked, viewModel.state.value)
        }
}

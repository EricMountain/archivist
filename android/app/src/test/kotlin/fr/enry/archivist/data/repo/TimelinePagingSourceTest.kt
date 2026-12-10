package fr.enry.archivist.data.repo

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import fr.enry.archivist.data.local.db.AppDatabase
import fr.enry.archivist.data.local.db.AssetStatus
import fr.enry.archivist.data.local.db.PhotoEntity
import fr.enry.archivist.data.local.db.TimelineKey
import fr.enry.archivist.data.local.db.buildTestDatabase
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class TimelinePagingSourceTest {
    private lateinit var db: AppDatabase
    private lateinit var jumpCoordinator: TimelineJumpCoordinator
    private lateinit var source: TimelinePagingSource

    private val config = PagingConfig(pageSize = 2, enablePlaceholders = false)

    @BeforeEach
    fun setUp() {
        db = buildTestDatabase()
        jumpCoordinator = TimelineJumpCoordinator()
        source = TimelinePagingSource(db, jumpCoordinator)
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun photo(
        photoId: String,
        takenAt: String,
    ) = PhotoEntity(photoId, takenAt, 0, "image/jpeg", 1, 1, AssetStatus.READY, emptyMap(), "dek", "mk-1")

    private suspend fun seed(vararg photos: PhotoEntity) = db.photoDao().upsertAll(photos.toList())

    /** Newest first, matching [fr.enry.archivist.data.local.db.PhotoDao.observeTimeline]'s
     * own tiebreak — `p5` is newest, `p1` oldest. */
    private val p5 = photo("p5", "2024-01-05T00:00:00.000Z")
    private val p4 = photo("p4", "2024-01-04T00:00:00.000Z")
    private val p3 = photo("p3", "2024-01-03T00:00:00.000Z")
    private val p2 = photo("p2", "2024-01-02T00:00:00.000Z")
    private val p1 = photo("p1", "2024-01-01T00:00:00.000Z")

    /**
     * The phone's stuck-at-the-oldest-date bug: once newer photos were loaded above a
     * landing, a refresh anchored on the landing photo still loaded from it, dropping them
     * again. The landing's first loads start at it; after settling they keep what's above.
     */
    @Test
    fun `a refresh at the landing keeps the photos above it once the landing has settled`() =
        runTest {
            seed(p2, p1)
            val landing = TimelineKey("2024-01-02T00:00:00.000Z", "p2")
            jumpCoordinator.stageLanding(landing)

            // Both of the jump's own refreshes (outgoing and rebuilt pager) start at the landing.
            repeat(2) {
                val first = source.load(PagingSource.LoadParams.Refresh(key = landing, loadSize = 6, placeholdersEnabled = false))
                assertEquals(listOf("p2", "p1"), (first as PagingSource.LoadResult.Page).data.map { it.photoId })
            }

            // PREPEND fetches newer photos: the landing settles, and the refresh that write
            // triggers keeps them.
            jumpCoordinator.settleLanding()
            seed(p5, p4, p3)
            val after = source.load(PagingSource.LoadParams.Refresh(key = landing, loadSize = 6, placeholdersEnabled = false))
            assertEquals(listOf("p4", "p3", "p2", "p1"), (after as PagingSource.LoadResult.Page).data.map { it.photoId })
        }

    /** Near the oldest end, loading from the landing is only a few photos: the rest of the
     * page comes from just above it, so the first list drawn fills the screen. */
    @Test
    fun `a landing load that runs out short is filled from just above the landing`() =
        runTest {
            seed(p5, p4, p3, p2, p1)
            val landing = TimelineKey("2024-01-02T00:00:00.000Z", "p2")
            jumpCoordinator.stageLanding(landing)

            val result = source.load(PagingSource.LoadParams.Refresh(key = landing, loadSize = 4, placeholdersEnabled = false))

            assertEquals(listOf("p4", "p3", "p2", "p1"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
        }

    @Test
    fun `a source prepend settles the landing`() =
        runTest {
            seed(p5, p4, p3)
            val landing = TimelineKey("2024-01-03T00:00:00.000Z", "p3")
            jumpCoordinator.stageLanding(landing)
            assertTrue(jumpCoordinator.isLanding(landing))

            source.load(PagingSource.LoadParams.Prepend(key = landing, loadSize = 2, placeholdersEnabled = false))

            assertTrue(!jumpCoordinator.isLanding(landing))
            assertEquals(landing, jumpCoordinator.landing)
        }

    @Test
    fun `refresh with no key loads from the newest item`() =
        runTest {
            seed(p5, p4, p3)

            val result = source.load(PagingSource.LoadParams.Refresh(key = null, loadSize = 2, placeholdersEnabled = false))

            assertEquals(listOf("p5", "p4"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
            assertEquals(TimelineKey("2024-01-04T00:00:00.000Z", "p4"), result.nextKey)
        }

    @Test
    fun `append loads strictly older items after the given key, with no overlap`() =
        runTest {
            seed(p5, p4, p3, p2, p1)

            val result =
                source.load(
                    PagingSource.LoadParams.Append(key = TimelineKey("2024-01-04T00:00:00.000Z", "p4"), loadSize = 2, placeholdersEnabled = false),
                )

            assertEquals(listOf("p3", "p2"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
        }

    @Test
    fun `append with fewer remaining items than the page size reports no next key`() =
        runTest {
            seed(p5, p4, p3)

            val result =
                source.load(
                    PagingSource.LoadParams.Append(key = TimelineKey("2024-01-04T00:00:00.000Z", "p4"), loadSize = 2, placeholdersEnabled = false),
                )

            assertEquals(listOf("p3"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
            assertNull(result.nextKey)
        }

    @Test
    fun `prepend loads strictly newer items before the given key, newest first`() =
        runTest {
            seed(p5, p4, p3, p2, p1)

            val result =
                source.load(
                    PagingSource.LoadParams.Prepend(key = TimelineKey("2024-01-02T00:00:00.000Z", "p2"), loadSize = 2, placeholdersEnabled = false),
                )

            assertEquals(listOf("p4", "p3"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
        }

    @Test
    fun `refresh from a key re-centers on that item inclusively`() =
        runTest {
            seed(p5, p4, p3, p2, p1)

            val result =
                source.load(
                    PagingSource.LoadParams.Refresh(key = TimelineKey("2024-01-03T00:00:00.000Z", "p3"), loadSize = 2, placeholdersEnabled = false),
                )

            assertEquals(listOf("p3", "p2"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
        }

    /**
     * The timeline's "stepping into the past on its own" bug, pinned down live (STATUS.md,
     * plan step 2.11). `anchorPosition` is the last *accessed* index and a
     * `LazyVerticalGrid` composes well past what it shows, so the refresh key names an
     * item below the viewport. A page beginning there excluded the photo actually on
     * screen, the grid's key-based restoration had nothing to match, and it fell back to
     * the raw index — landing on an older photo. Every write to `photos` restarts this
     * generation, so it repeated, walking the view days further back each time.
     *
     * Loading part of the page from newer than the key keeps the displayed photo inside
     * it, which is what stops the drift.
     */
    @Test
    fun `a keyed refresh includes items newer than the key, so the displayed one stays in the page`() =
        runTest {
            seed(p5, p4, p3, p2, p1)

            val result =
                source.load(
                    PagingSource.LoadParams.Refresh(key = TimelineKey("2024-01-02T00:00:00.000Z", "p2"), loadSize = 6, placeholdersEnabled = false),
                )

            // loadSize 6 -> a lead of 2 newer than p2, then p2 itself and what follows.
            assertEquals(listOf("p4", "p3", "p2", "p1"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
        }

    /** A fast-scroll landing must still sit at index 0: the reseed has just deleted
     * everything newer than the target, so the lead comes back empty of its own accord
     * rather than needing to be special-cased away. */
    @Test
    fun `the lead is empty at the top of the table, leaving a jump landing first`() =
        runTest {
            seed(p3, p2, p1)

            val result =
                source.load(
                    PagingSource.LoadParams.Refresh(key = TimelineKey("2024-01-03T00:00:00.000Z", "p3"), loadSize = 6, placeholdersEnabled = false),
                )

            assertEquals(listOf("p3", "p2", "p1"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
        }

    @Test
    fun `getRefreshKey resolves to the anchor item's own identity, not its position`() =
        runTest {
            val state =
                PagingState(
                    pages =
                        listOf(
                            PagingSource.LoadResult.Page(
                                data = listOf(p5, p4, p3),
                                prevKey = null,
                                nextKey = TimelineKey("2024-01-03T00:00:00.000Z", "p3"),
                            ),
                        ),
                    anchorPosition = 2,
                    config = config,
                    leadingPlaceholderCount = 0,
                )

            assertEquals(TimelineKey("2024-01-03T00:00:00.000Z", "p3"), source.getRefreshKey(state))
        }

    /** A jump stages the photo at the requested instant, and the next generation starts
     * there — the whole point being that the grid then lands on it at index 0, with no
     * index computed against a list that is still being replaced. */
    @Test
    fun `getRefreshKey starts the generation at a staged jump landing, ignoring the stale anchor`() =
        runTest {
            seed(p3, p2)
            jumpCoordinator.stageLanding(TimelineKey("2024-01-03T00:00:00.000Z", "p3"))
            // p1 is where the user was *before* the jump, and has nothing to do with
            // where they asked to go.
            val staleState =
                PagingState(
                    pages = listOf(PagingSource.LoadResult.Page<TimelineKey, PhotoEntity>(data = listOf(p1), prevKey = null, nextKey = null)),
                    anchorPosition = 0,
                    config = config,
                    leadingPlaceholderCount = 0,
                )

            val refreshKey = source.getRefreshKey(staleState)
            assertEquals(TimelineKey("2024-01-03T00:00:00.000Z", "p3"), refreshKey)

            // Loading from it puts the landing photo first, so "go to the top" is right.
            val result = source.load(PagingSource.LoadParams.Refresh(key = refreshKey, loadSize = 2, placeholdersEnabled = false))
            assertEquals(listOf("p3", "p2"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
        }

    /** [TimelineJumpCoordinator.stageExternalRefreshKey] is deliberately *not*
     * [TimelineJumpCoordinator.stageLanding] — see its own doc. Unlike the jump-landing
     * test above (which loads the target as page index 0, `pageFromKey`), this must
     * come back through `refreshAround` and keep lead context ahead of it, or the
     * caller (`RepairRepository`) visibly repositions whatever it just refreshed to
     * the top of the grid — the live bug this key exists to avoid. */
    @Test
    fun `getRefreshKey consumes a staged external refresh key, but load still uses refreshAround for it`() =
        runTest {
            seed(p5, p4, p3, p2, p1)
            jumpCoordinator.stageExternalRefreshKey(TimelineKey("2024-01-02T00:00:00.000Z", "p2"))
            // p1 is where the user was before the write that staged this key -- same
            // "stale anchor" setup as the jump-landing test, proving this key wins too.
            val staleState =
                PagingState(
                    pages = listOf(PagingSource.LoadResult.Page<TimelineKey, PhotoEntity>(data = listOf(p1), prevKey = null, nextKey = null)),
                    anchorPosition = 0,
                    config = config,
                    leadingPlaceholderCount = 0,
                )

            val refreshKey = source.getRefreshKey(staleState)
            assertEquals(TimelineKey("2024-01-02T00:00:00.000Z", "p2"), refreshKey)
            assertTrue(!jumpCoordinator.isLanding(refreshKey!!))

            val result = source.load(PagingSource.LoadParams.Refresh(key = refreshKey, loadSize = 6, placeholdersEnabled = false))
            // refreshAround, not pageFromKey: p2 is NOT first -- p4/p3 (newer, the lead)
            // come before it, exactly like the plain keyed-refresh test above.
            assertEquals(listOf("p4", "p3", "p2", "p1"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
        }

    @Test
    fun `a staged external refresh key is consumed once`() =
        runTest {
            jumpCoordinator.stageExternalRefreshKey(TimelineKey("2024-01-05T00:00:00.000Z", "p5"))

            assertEquals(TimelineKey("2024-01-05T00:00:00.000Z", "p5"), jumpCoordinator.consumeExternalRefreshKey())
            assertNull(jumpCoordinator.consumeExternalRefreshKey())
        }

    @Test
    fun `a staged landing is consumed once, then getRefreshKey falls back to the anchor`() =
        runTest {
            jumpCoordinator.stageLanding(TimelineKey("2024-01-05T00:00:00.000Z", "p5"))
            assertEquals(TimelineKey("2024-01-05T00:00:00.000Z", "p5"), source.getRefreshKey(emptyRefreshState()))

            val state =
                PagingState(
                    pages = listOf(PagingSource.LoadResult.Page<TimelineKey, PhotoEntity>(data = listOf(p3), prevKey = null, nextKey = null)),
                    anchorPosition = 0,
                    config = config,
                    leadingPlaceholderCount = 0,
                )

            assertEquals(TimelineKey("2024-01-03T00:00:00.000Z", "p3"), source.getRefreshKey(state))
        }

    /** The walk after "Show in timeline": Paging's anchor was a row above the screen that
     * the grid had read but not shown, and every restart centred on it. The grid's own
     * report of what it shows wins over it. */
    @Test
    fun `getRefreshKey re-centres on the photo the grid shows, not the last one it read`() =
        runTest {
            seed(p5, p4, p3, p2, p1)
            jumpCoordinator.reportViewport(TimelineKey("2024-01-02T00:00:00.000Z", "p2"))
            val readAbove =
                PagingState(
                    pages = listOf(PagingSource.LoadResult.Page<TimelineKey, PhotoEntity>(data = listOf(p5, p4, p3, p2, p1), prevKey = null, nextKey = null)),
                    anchorPosition = 0,
                    config = config,
                    leadingPlaceholderCount = 0,
                )

            val refreshKey = source.getRefreshKey(readAbove)
            assertEquals(TimelineKey("2024-01-02T00:00:00.000Z", "p2"), refreshKey)
            // And it stays the one to fall back on when there's no anchor at all.
            assertEquals(refreshKey, source.getRefreshKey(emptyRefreshState()))
        }

    /** A jump leaves the old viewport behind: after the landing is consumed, the next
     * restart follows Paging's anchor again until the grid reports the new place. */
    @Test
    fun `a jump drops the reported viewport`() =
        runTest {
            jumpCoordinator.reportViewport(TimelineKey("2024-01-01T00:00:00.000Z", "p1"))
            jumpCoordinator.stageLanding(TimelineKey("2024-01-05T00:00:00.000Z", "p5"))
            assertEquals(TimelineKey("2024-01-05T00:00:00.000Z", "p5"), source.getRefreshKey(emptyRefreshState()))

            val state =
                PagingState(
                    pages = listOf(PagingSource.LoadResult.Page<TimelineKey, PhotoEntity>(data = listOf(p4, p3), prevKey = null, nextKey = null)),
                    anchorPosition = 1,
                    config = config,
                    leadingPlaceholderCount = 0,
                )
            assertEquals(TimelineKey("2024-01-03T00:00:00.000Z", "p3"), source.getRefreshKey(state))
        }

    private fun emptyRefreshState() =
        PagingState<TimelineKey, PhotoEntity>(pages = emptyList(), anchorPosition = null, config = config, leadingPlaceholderCount = 0)

    /**
     * The "climbs forward on its own" bug (STATUS.md, plan step 2.11): after a jump
     * lands, `PREPEND`'s own writes restart this generation repeatedly with no
     * scrolling at all. A restart with no `anchorPosition` established yet used to fall
     * through to `null`, which `load` turns into `pageFromStart` — the newest page in
     * the table, with none of `refreshAround`'s protection — snapping the grid forward
     * to whatever had just been prefetched. Falling back to the last resolved key
     * instead keeps it where it actually was.
     */
    @Test
    fun `getRefreshKey falls back to the last resolved key when anchorPosition is unavailable`() =
        runTest {
            val resolvedState =
                PagingState(
                    pages = listOf(PagingSource.LoadResult.Page<TimelineKey, PhotoEntity>(data = listOf(p3), prevKey = null, nextKey = null)),
                    anchorPosition = 0,
                    config = config,
                    leadingPlaceholderCount = 0,
                )
            assertEquals(TimelineKey("2024-01-03T00:00:00.000Z", "p3"), source.getRefreshKey(resolvedState))

            // A later restart with no anchorPosition yet (a `PREPEND` write invalidated
            // this generation before the grid reported one) must not fall back to the
            // newest page -- it should re-center on the same item as before.
            assertEquals(TimelineKey("2024-01-03T00:00:00.000Z", "p3"), source.getRefreshKey(emptyRefreshState()))
        }

    /** A genuine cold start -- nothing ever resolved -- is unaffected by the fallback
     * above: it still falls through to `null`, which `load` turns into the newest page. */
    @Test
    fun `getRefreshKey falls through to null when nothing has ever been resolved`() =
        runTest {
            assertNull(source.getRefreshKey(emptyRefreshState()))
        }

    /** The actual regression this class exists to fix: a `RemoteMediator`-triggered
     * generation restart re-anchors on the item the user was actually viewing even
     * after new rows were inserted *ahead* of it (exactly what
     * `PhotoRepository.refreshLatest` does on every finished upload) — unlike a
     * positional/`Int`-offset key, which would resolve to a different row once
     * everything below the insertion point shifted. */
    @Test
    fun `refresh re-anchors on the same item even after newer rows were inserted ahead of it`() =
        runTest {
            seed(p3, p2, p1)
            val anchorKey = TimelineKey("2024-01-02T00:00:00.000Z", "p2")

            // Simulates PhotoRepository.refreshLatest() upserting newly-uploaded
            // photos, newer than everything already cached, while the user is
            // scrolled down at p2 -- the exact race that shifts a row *offset*.
            seed(p5, p4)

            val result = source.load(PagingSource.LoadParams.Refresh(key = anchorKey, loadSize = 2, placeholdersEnabled = false))

            assertEquals(listOf("p2", "p1"), (result as PagingSource.LoadResult.Page).data.map { it.photoId })
        }
}

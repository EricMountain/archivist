package fr.enry.archivist.data.repo

import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.room.InvalidationTracker
import fr.enry.archivist.data.local.db.AppDatabase
import fr.enry.archivist.data.local.db.DevicePhotoDao
import fr.enry.archivist.data.local.db.PhotoEntity
import fr.enry.archivist.data.local.db.TimelineKey
import fr.enry.archivist.data.local.db.toPhotoEntity

/**
 * The local half of plan step 2.11's `Pager` (see [TimelineRemoteMediator]'s own doc for
 * the network half and why every write to `photos` -- including its own `APPEND` and
 * [PhotoRepository.refreshLatest]'s top-ups -- restarts this source's generation).
 *
 * Keyed on the anchor item's own `takenAt#photoId` identity ([TimelineKey]), not a row
 * offset: Room's own `@Query`-generated `PagingSource` is always positional (`Int`), and
 * a positional key doesn't survive a generation restart once anything has been inserted
 * *anywhere else* in the table -- which, for a `takenAt DESC` ordering, `refreshLatest`'s
 * newest-first inserts do on every single finished upload, shifting the row offset of
 * everything the user has already scrolled past. A restart that re-resolves the old raw
 * offset against the now-shifted table lands on a different, more-recent row than the
 * one the user was actually looking at -- visible as the grid "bouncing" back toward the
 * present while scrolling into the past. Keying on the item's own identity instead means
 * a restart re-centers on that exact row regardless of what got inserted elsewhere.
 *
 * Not Room-generated, so it hand-rolls the same [InvalidationTracker] wiring Room's own
 * generated `PagingSource` relies on ([observer]/`addWeakObserver`) to still invalidate
 * whenever `photos` changes.
 *
 * The four keyset queries sit behind [KeysetPageQueries] (timeline place filter step 2),
 * so the filtered timeline pages its merged facet streams with this same source: same
 * item keys, same refresh-around-the-anchor behaviour, its own [TimelineJumpCoordinator].
 */
class TimelinePagingSource(
    db: AppDatabase,
    private val queries: KeysetPageQueries,
    private val jumpCoordinator: TimelineJumpCoordinator,
) : PagingSource<TimelineKey, PhotoEntity>() {
    /** The timeline's own source: the `photos` cache and the phone's not-yet-uploaded
     * photos. */
    constructor(
        db: AppDatabase,
        jumpCoordinator: TimelineJumpCoordinator,
    ) : this(db, TimelinePageQueries(db.devicePhotoDao()), jumpCoordinator)

    private val observer =
        object : InvalidationTracker.Observer(queries.tables) {
            override fun onInvalidated(tables: Set<String>) = invalidate()
        }

    init {
        db.invalidationTracker.addWeakObserver(observer)
        registerInvalidatedCallback { db.invalidationTracker.removeObserver(observer) }
    }

    /** [PagingState.closestItemToPosition] is the standard pattern for an item-keyed
     * source (mirrors Android's own "network + item key" `PagingSource` recipe, just
     * applied to a local table): the anchor's own identity, not its position, survives
     * the restart this triggers.
     *
     * The one exception is a fast-scroll jump, which stages its landing key on
     * [TimelineJumpCoordinator]: the previous generation's anchor refers to wherever the
     * user happened to be *before* the jump, which has nothing to do with where they
     * asked to go. Starting the generation at the staged key instead puts the requested
     * photo at index 0, so the grid lands on it without anyone having to compute an
     * index against a list that is still being replaced — see that class's doc for the
     * bug that approach shipped with. Photos newer than the landing point stay in the
     * cache and are reached by scrolling up, via this source's own `Prepend`. */
    override fun getRefreshKey(state: PagingState<TimelineKey, PhotoEntity>): TimelineKey? {
        jumpCoordinator.consumeLanding()?.let { return it }
        // Deliberately checked before anchorPosition, not after: this key exists
        // precisely for a write that happens while the grid isn't composed (see
        // TimelineJumpCoordinator.stageExternalRefreshKey's own doc), i.e. exactly when
        // anchorPosition is unavailable -- checking it first is what makes this
        // reliable rather than racing a still-possibly-stale anchor. recordResolvedKey
        // below still runs on it via the shared `also`, same as any other resolution.
        jumpCoordinator.consumeExternalRefreshKey()?.let { return it.also(jumpCoordinator::recordResolvedKey) }
        // What the grid shows, ahead of what it last read -- see
        // TimelineJumpCoordinator.viewportKey for the walk the last read caused.
        val anchorKey =
            jumpCoordinator.viewportKey() ?: state.anchorPosition?.let { anchor ->
                state.closestItemToPosition(anchor)?.let { TimelineKey(it.takenAt, it.photoId) }
            }
        // Falling back to the last resolved key rather than `null` when `anchorPosition`
        // isn't available yet is [TimelineJumpCoordinator.recordResolvedKey]'s own fix --
        // see its doc for the "climbs forward on its own" bug a bare `null` caused here:
        // it skips `refreshAround`'s protection entirely and reloads the newest page in
        // the table, discarding whatever the grid was actually showing. A genuine cold
        // start (nothing ever resolved) is unaffected -- lastResolvedKey() is null then
        // too, so this still falls through to the newest page, same as before.
        return (anchorKey ?: jumpCoordinator.lastResolvedKey())?.also(jumpCoordinator::recordResolvedKey)
    }

    override suspend fun load(params: LoadParams<TimelineKey>): LoadResult<TimelineKey, PhotoEntity> =
        try {
            val limit = params.loadSize
            val page =
                when (params) {
                    is LoadParams.Refresh ->
                        params.key?.let { key ->
                            // A jump's landing loads from exactly there, so it is index 0
                            // and "go to the top" lands on it. Every other keyed refresh
                            // is an anchor restoring the user's own position, and needs
                            // the lead above it — see refreshAround.
                            if (jumpCoordinator.isLanding(key)) {
                                // From the landing — except that near the oldest end of the
                                // library that's only a few photos, so the rest of the page
                                // is filled from just above it (the reseed fetches those
                                // too, for exactly this). Otherwise the first list drawn was
                                // those few photos and then empty space.
                                val fromLanding = queries.pageFromKey(key.takenAt, key.photoId, limit)
                                if (fromLanding.size < limit) {
                                    queries.pageBefore(key.takenAt, key.photoId, limit - fromLanding.size) + fromLanding
                                } else {
                                    fromLanding
                                }
                            } else {
                                refreshAround(key, limit)
                            }
                        } ?: queries.pageFromStart(limit)
                    is LoadParams.Append -> queries.pageAfter(params.key.takenAt, params.key.photoId, limit)
                    is LoadParams.Prepend -> {
                        // Paging is loading above the landing, so the jump has settled —
                        // see TimelineJumpCoordinator.settleLanding.
                        jumpCoordinator.settleLanding()
                        queries.pageBefore(params.key.takenAt, params.key.photoId, limit)
                    }
                }
            LoadResult.Page(
                data = page,
                // Deliberately not null-on-refresh-from-start: an unnecessary prevKey
                // just costs one harmless Prepend call that comes back empty and
                // self-terminates (sets its own prevKey null) -- simpler and no less
                // correct than special-casing it away.
                prevKey = page.firstOrNull()?.let { TimelineKey(it.takenAt, it.photoId) },
                // Whether page.size == limit is only a heuristic ("maybe more"), not
                // certainty -- same trade-off Room's own generated positional source
                // makes. A wrong guess costs one extra load that comes back empty and
                // corrects itself, same as prevKey above.
                nextKey = page.lastOrNull()?.takeIf { page.size == limit }?.let { TimelineKey(it.takenAt, it.photoId) },
            )
        } catch (e: Exception) {
            LoadResult.Error(e)
        }

    /**
     * A keyed refresh loads a window *around* [key], not one starting at it — the
     * difference between the timeline holding still and it walking into the past on its
     * own.
     *
     * [PagingState.anchorPosition] is the most recently *accessed* index, and a
     * `LazyVerticalGrid` composes well beyond what it displays, so the anchor routinely
     * sits a screenful of items further down the list than the photo actually on screen.
     * A page that began at the anchor therefore did not contain the visible photo at all;
     * `LazyVerticalGrid`'s key-based position restoration found nothing to restore to,
     * fell back to the raw index, and the grid silently started showing an item some days
     * older — then `Prepend` refilled the missing head, moving the index but not the
     * content. Since every write to `photos` (each `APPEND` the mediator makes, every
     * finished upload) restarts this generation, that ran as a ratchet: each round
     * re-anchored deeper and dragged the view a few days further back, which is what a
     * jump looked like "stepping" its way to a date years off target, and what the
     * runaway prepends behind an earlier ANR actually were.
     *
     * Loading [REFRESH_LEAD_FRACTION] of the page from *newer* than the key keeps
     * whatever the grid is displaying inside the new page, so restoration succeeds and
     * the view stays exactly where it was. It costs nothing on a fast-scroll landing: the
     * reseed has just cleared everything newer than the target, so the lead comes back
     * empty and the landing photo is still the page's first item.
     */
    private suspend fun refreshAround(
        key: TimelineKey,
        limit: Int,
    ): List<PhotoEntity> {
        val lead = queries.pageBefore(key.takenAt, key.photoId, limit / REFRESH_LEAD_FRACTION)
        return lead + queries.pageFromKey(key.takenAt, key.photoId, limit - lead.size)
    }
}

/** One third of a refresh page is spent on items newer than the anchor. The lead only
 * has to outrun how far `LazyVerticalGrid` composes ahead of the viewport — measured at
 * 16-28 items on a phone-sized grid — and a third of `initialLoadSize` clears that with
 * room to spare without meaningfully shrinking what a refresh loads below the anchor. */
private const val REFRESH_LEAD_FRACTION = 3

/**
 * The keyset queries [TimelinePagingSource] pages over, and the tables whose writes
 * invalidate it. Every implementation orders newest first by `takenAt DESC, photoId DESC`
 * and follows [PhotoDao]'s inclusive/exclusive rules: [pageFromKey] includes the key,
 * [pageAfter]/[pageBefore] exclude it.
 */
interface KeysetPageQueries {
    val tables: Array<String>

    suspend fun pageFromKey(
        takenAt: String,
        photoId: String,
        limit: Int,
    ): List<PhotoEntity>

    suspend fun pageFromStart(limit: Int): List<PhotoEntity>

    suspend fun pageAfter(
        takenAt: String,
        photoId: String,
        limit: Int,
    ): List<PhotoEntity>

    suspend fun pageBefore(
        takenAt: String,
        photoId: String,
        limit: Int,
    ): List<PhotoEntity>
}

private val NEWEST_FIRST = compareByDescending<PhotoEntity> { it.takenAt }.thenByDescending { it.photoId }

/**
 * The unfiltered timeline's queries: `photos` merged with `device_photos`. Two keyset pages
 * of [limit][pageFromStart] each always contain the merged page, whichever table it comes
 * from. Visibility depends on the window and cursor too, hence the extra [tables]; not on
 * `upload_queue`, whose stage changes would restart the pager several times per upload.
 * [PhotoRepository.syncFinishedUploads] touches `device_photos` when one finishes.
 */
class TimelinePageQueries(
    private val dao: DevicePhotoDao,
) : KeysetPageQueries {
    override val tables = arrayOf("photos", "device_photos", "timeline_window", "timeline_cursor")

    override suspend fun pageFromKey(
        takenAt: String,
        photoId: String,
        limit: Int,
    ) = (dao.photoPageFromKey(takenAt, photoId, limit) + dao.devicePageFromKey(takenAt, photoId, limit).map { it.toPhotoEntity() })
        .sortedWith(NEWEST_FIRST)
        .take(limit)

    override suspend fun pageFromStart(limit: Int) =
        (dao.photoPageFromStart(limit) + dao.devicePageFromStart(limit).map { it.toPhotoEntity() })
            .sortedWith(NEWEST_FIRST)
            .take(limit)

    override suspend fun pageAfter(
        takenAt: String,
        photoId: String,
        limit: Int,
    ) = (dao.photoPageAfter(takenAt, photoId, limit) + dao.devicePageAfter(takenAt, photoId, limit).map { it.toPhotoEntity() })
        .sortedWith(NEWEST_FIRST)
        .take(limit)

    /** The [limit] rows nearest the key, so the *last* ones of the sorted merge. */
    override suspend fun pageBefore(
        takenAt: String,
        photoId: String,
        limit: Int,
    ) = (dao.photoPageBefore(takenAt, photoId, limit) + dao.devicePageBefore(takenAt, photoId, limit).map { it.toPhotoEntity() })
        .sortedWith(NEWEST_FIRST)
        .takeLast(limit)
}

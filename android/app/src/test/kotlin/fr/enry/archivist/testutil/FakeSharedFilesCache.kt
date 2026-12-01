package fr.enry.archivist.testutil

import fr.enry.archivist.share.SharedFilesCache

/** Counts sweeps and wipes. */
class FakeSharedFilesCache : SharedFilesCache {
    var sweeps = 0
        private set
    var wipes = 0
        private set

    override suspend fun sweep(nowMs: Long) {
        sweeps++
    }

    override suspend fun wipe() {
        wipes++
    }
}

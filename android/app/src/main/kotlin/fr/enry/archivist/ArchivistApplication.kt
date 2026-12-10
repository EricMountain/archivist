package fr.enry.archivist

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.key.Keyer
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.components.SingletonComponent
import fr.enry.archivist.crypto.EncryptedImageFetcher
import fr.enry.archivist.crypto.EncryptedThumbRef
import fr.enry.archivist.data.metrics.ImageLoadMetrics
import fr.enry.archivist.data.metrics.ImageLoadMetricsListenerFactory
import fr.enry.archivist.data.repo.HashSecretHolder
import fr.enry.archivist.data.repo.MasterKeyHolder
import fr.enry.archivist.data.local.db.UploadQueueDao
import fr.enry.archivist.data.local.db.failedRowCutoff
import fr.enry.archivist.sync.ScanScheduler
import fr.enry.archivist.sync.UploadScheduler
import fr.enry.archivist.ui.timeline.DeviceThumbFetcher
import fr.enry.archivist.ui.timeline.DeviceThumbRef
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

@HiltAndroidApp
class ArchivistApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    /** Plain `@Inject` fields on a `@HiltAndroidApp` class work fine (Hilt injects them
     * during `attachBaseContext`, before [onCreate]/[workManagerConfiguration] can run)
     * — [workerFactory] below uses that directly. [EntryPointAccessors] is only needed
     * where a *plain, non-Hilt* caller (a `CoroutineWorker` isn't one, but the pattern
     * predates this file's WorkManager wiring) needs a `SingletonComponent` binding
     * without its own injection point — [newImageLoader] is another one: Coil calls it
     * before Hilt's field injection into this Application necessarily happens. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface MasterKeyHolderEntryPoint {
        fun masterKeyHolder(): MasterKeyHolder

        fun hashSecretHolder(): HashSecretHolder

        fun uploadQueueDao(): UploadQueueDao

        fun uploadScheduler(): UploadScheduler

        fun scanScheduler(): ScanScheduler

        fun baseOkHttpClient(): OkHttpClient

        fun imageLoadMetrics(): ImageLoadMetrics

        fun sharedFilesCache(): fr.enry.archivist.share.SharedFilesCache
    }

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        // Re-enqueue anything a process death dropped before WorkManager itself could
        // persist the enqueue — see UploadQueueDao.getActiveIds's doc. Cheap and
        // idempotent either way: enqueueUniqueWork/KEEP is a no-op for anything
        // WorkManager already knows about.
        CoroutineScope(Dispatchers.Default).launch {
            val holders = EntryPointAccessors.fromApplication(this@ArchivistApplication, MasterKeyHolderEntryPoint::class.java)
            holders.uploadScheduler().enqueueAll(holders.uploadQueueDao().getActiveIds())
            // New-photo discovery: arm the MediaStore trigger + periodic backstop (both
            // idempotent), and scan once now for anything missed while not running.
            holders.scanScheduler().arm()
            holders.scanScheduler().scanNow()
            // The scan above needs the hash secret, so on a cold start it loses the race
            // with the unlock and finds nothing. Replaces rather than keeps a pending one:
            // that could be the very run that is about to give up.
            launch {
                holders.masterKeyHolder().current.filterNotNull().collect { holders.scanScheduler().scanNow(replace = true) }
            }
            holders.uploadQueueDao().deleteFailedBefore(failedRowCutoff())
            // Decrypted originals prepared for a share more than a day ago (android.md
            // "Sharing originals").
            holders.sharedFilesCache().sweep()
        }
    }

    // **2026-09-07: deliberately no backgrounding-triggered key clear here — see
    // MasterKeyHolder's own doc for the full account.** This class used to clear
    // MasterKeyHolder/HashSecretHolder on every onTrimMemory call, then (same day,
    // briefly) on ProcessLifecycleOwner.onStop instead. Both were removed: per
    // design.md's "Encryption" section, this app's threat model is the server/operator
    // seeing plaintext, not a local attacker holding an already-unlocked device, and
    // there's no other stated reason to force a silent re-unlock (and the WorkManager
    // upload queue stall that goes with it, see UploadOutcome.NeedsUnlock) just for
    // being backgrounded. The key is still cleared explicitly on sign-out
    // (AuthRepository.signOut) and delete-account (AccountRepository.deleteAccount) —
    // deliberate acts that should end the session for real, not implicit ones.

    /** Plan step 2.11: registers [EncryptedImageFetcher] so `AsyncImage(model =
     * EncryptedThumbRef(...))` resolves through it, and roots the disk cache in
     * [getNoBackupFilesDir] — it holds **decrypted plaintext** thumbnails, which must
     * never land in a Google cloud backup (see "Decrypting for display" in android.md).
     * Called by Coil itself the first time the singleton `ImageLoader` is needed, which
     * can be before Hilt's own field injection into this Application completes — same
     * reasoning as [MasterKeyHolderEntryPoint] above, [EntryPointAccessors] rather than
     * an `@Inject` field. */
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val holders = EntryPointAccessors.fromApplication(this, MasterKeyHolderEntryPoint::class.java)
        return ImageLoader.Builder(context)
            .components {
                add(EncryptedImageFetcher.Factory(holders.baseOkHttpClient(), holders.masterKeyHolder()))
                // Without a Keyer, Coil has no memory-cache key for a custom data type and
                // silently skips the memory cache altogether: every thumbnail scrolled back
                // into view was re-read from disk and re-decoded (found via Settings > Stats:
                // 0 memory hits, memory cache 0 B). The URL is already the disk cache key;
                // Coil adds the requested size to it.
                add(Keyer<EncryptedThumbRef> { ref, _ -> ref.url })
                // Photos not uploaded yet: thumbnails from the phone's own MediaStore.
                add(DeviceThumbFetcher.Factory())
                add(Keyer<DeviceThumbRef> { ref, _ -> ref.uri })
            }
            // Settings > Stats: cache hit rate and time-to-image, on-device only.
            .eventListenerFactory(ImageLoadMetricsListenerFactory(holders.imageLoadMetrics()))
            .diskCache {
                DiskCache.Builder()
                    .directory(noBackupFilesDir.resolve("thumbnail_cache"))
                    .maxSizePercent(0.02)
                    .build()
            }
            .build()
    }
}

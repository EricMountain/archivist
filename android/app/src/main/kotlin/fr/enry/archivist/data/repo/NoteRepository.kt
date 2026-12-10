package fr.enry.archivist.data.repo

import android.util.Log
import fr.enry.archivist.crypto.ImageLockedException
import fr.enry.archivist.crypto.MasterKey
import fr.enry.archivist.crypto.NoteCodec
import fr.enry.archivist.data.local.InstanceStore
import fr.enry.archivist.data.local.db.AppDatabase
import fr.enry.archivist.data.local.db.NoteRowEntity
import fr.enry.archivist.data.remote.ArchivistApi
import fr.enry.archivist.data.remote.ArchivistApiFactory
import fr.enry.archivist.data.remote.NoteCipherDto
import fr.enry.archivist.data.remote.PhotosBatchRequest
import fr.enry.archivist.data.remote.PhotosBatchResponse
import fr.enry.archivist.data.remote.PutNoteRequest
import fr.enry.archivist.data.remote.TransactionConflictRetry
import fr.enry.archivist.domain.NoteIndexEntry
import fr.enry.archivist.domain.PlaceFold
import fr.enry.archivist.domain.matchNotes
import java.io.IOException
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import retrofit2.HttpException

private const val HTTP_NOT_MODIFIED = 304
private const val HTTP_CONFLICT = 409

/** A `GET /notes` walk restarts when the version moves between its pages; at most this
 * many walks per sync. */
private const val MAX_SYNC_WALKS = 3

/** The decrypted notes search runs on. [unlocked] false: the master key isn't held, so
 * nothing could be decrypted and [entries] is empty, which the overlay says rather than
 * reporting "no matches". */
data class NoteIndex(
    val entries: List<NoteIndexEntry>,
    val unlocked: Boolean,
) {
    companion object {
        val LOCKED = NoteIndex(emptyList(), unlocked = false)
    }
}

/** What [NoteRepository.save] did, for the detail screen. */
sealed interface NoteSaveOutcome {
    /** Stored. [text] is what's stored now, null when the note was cleared. */
    data class Saved(val noteRev: Int, val text: String?) : NoteSaveOutcome

    /** The note was changed on another device since this one read it; nothing written. */
    data object Conflict : NoteSaveOutcome

    data class Error(val message: String) : NoteSaveOutcome
}

/** The photo a note is written to: what the request and this device's own `N#` copy need.
 * Taken from the detail the user is editing. */
data class NoteTarget(
    val photoId: String,
    val encDek: String,
    val encKeyId: String,
    val takenAt: String,
    val tzOffsetMin: Int,
    val noteRev: Int,
)

/**
 * Notes plan step 4: the owner's note search copy (`GET /notes`, design.md "Notes"), and
 * writing a note (`PUT /photos/{photoId}/note`).
 *
 * **Rows** are cached in Room as ciphertext ([fr.enry.archivist.data.local.db.NoteRowEntity]),
 * revalidated with their `ETag`, so search works offline from the last copy.
 *
 * **The index** ([index]) is the decrypted, folded notes, in memory only (plan N2). It is
 * rebuilt whenever the rows change or the master key comes or goes: locked, it's empty.
 * Decryption is memoised per `(photoId, ciphertext)` for the current key, so one edit
 * doesn't decrypt every other note again.
 */
@Singleton
class NoteRepository internal constructor(
    private val db: AppDatabase,
    private val instanceStore: InstanceStore,
    private val archivistApiFactory: ArchivistApiFactory,
    private val masterKeyHolder: MasterKeyHolder,
    scope: CoroutineScope,
    indexDispatcher: CoroutineDispatcher,
) {
    @Inject
    constructor(
        db: AppDatabase,
        instanceStore: InstanceStore,
        archivistApiFactory: ArchivistApiFactory,
        masterKeyHolder: MasterKeyHolder,
    ) : this(db, instanceStore, archivistApiFactory, masterKeyHolder, CoroutineScope(SupervisorJob() + Dispatchers.Default), Dispatchers.Default)

    private val dao = db.noteDao()

    private var memoKey: MasterKey? = null
    private val memo = HashMap<String, NoteIndexEntry?>()

    /** The decrypted notes, newest state first; [NoteIndex.LOCKED] without the key. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val index: StateFlow<NoteIndex> =
        combine(dao.observeRows(), masterKeyHolder.current) { rows, key -> buildIndex(rows, key) }
            .flowOn(indexDispatcher)
            .stateIn(scope, SharingStarted.Eagerly, NoteIndex.LOCKED)

    @Synchronized
    private fun buildIndex(
        rows: List<NoteRowEntity>,
        key: MasterKey?,
    ): NoteIndex {
        if (key == null) {
            memo.clear()
            memoKey = null
            return NoteIndex.LOCKED
        }
        if (key !== memoKey) {
            memo.clear()
            memoKey = key
        }
        val live = HashSet<String>(rows.size)
        val entries =
            rows.mapNotNull { row ->
                val memoKeyFor = "${row.photoId}:${row.enc}"
                live += memoKeyFor
                memo.getOrPut(memoKeyFor) { decryptRow(key, row) }
            }
        memo.keys.retainAll(live)
        return NoteIndex(entries, unlocked = true)
    }

    private fun decryptRow(
        key: MasterKey,
        row: NoteRowEntity,
    ): NoteIndexEntry? =
        try {
            val text = NoteCodec.decrypt(key.unwrapDek(decode(row.encDek)), row.photoId, decode(row.iv), decode(row.enc))
            NoteIndexEntry(row.photoId, row.takenAt, PlaceFold.fold(text))
        } catch (e: Exception) {
            // A note this key can't open (a wrapping from before a rotation this device
            // hasn't seen, or a damaged row) can't be searched; the rest still can.
            Log.w("NoteRepository", "couldn't decrypt the note of ${row.photoId}", e)
            null
        }

    /** The matches for [query] in the current [index], newest first. */
    fun matches(query: String): List<NoteIndexEntry> = matchNotes(index.value.entries, query)

    /**
     * Revalidates the cached rows: the first page with the cached `ETag` (usually a 304),
     * otherwise every page, replacing the rows at once. A version that moves between pages
     * restarts the walk. Throws on a network or HTTP failure, like
     * [PlaceRepository.syncVocabulary].
     */
    suspend fun sync() {
        val instance = instanceStore.current.first() ?: return
        val api = archivistApiFactory.create(instance.host, instance.document.region, instance.document.cognito.clientId)
        val url = notesUrl(instance.document.apiBase)
        val cachedEtag = dao.etag()
        repeat(MAX_SYNC_WALKS) {
            val first = api.getNotes(url, cachedEtag)
            if (first.code() == HTTP_NOT_MODIFIED) return
            if (!first.isSuccessful) throw HttpException(first)
            val firstBody = first.body() ?: return
            val rows = firstBody.notes.toMutableList()
            var next = firstBody.next
            var consistent = true
            while (next != null) {
                val page = api.getNotes(url, null, next)
                if (!page.isSuccessful) throw HttpException(page)
                val body = page.body() ?: throw IOException("empty GET /notes page")
                if (body.version != firstBody.version) {
                    consistent = false
                    break
                }
                rows += body.notes
                next = body.next
            }
            if (consistent) {
                dao.replaceAll(
                    rows.map { NoteRowEntity(it.photoId, it.takenAt, it.tzOffsetMin, it.enc, it.iv, it.encDek, it.encKeyId) },
                    first.headers()["etag"],
                )
                return
            }
        }
        throw IOException("notes kept changing while syncing; try again")
    }

    /**
     * Writes [text] as [target]'s note, or clears it when [text] is blank. Encrypts with the
     * photo's DEK (crypto-format.md "Notes"), `PUT`s with `ifRev`, and on success updates
     * this device's own copy of the `N#` row and drops the `ETag`, so search sees the edit
     * at once and the next sync refetches.
     */
    suspend fun save(
        target: NoteTarget,
        text: String,
    ): NoteSaveOutcome =
        try {
            write(target, text.trim().ifEmpty { null })
        } catch (e: CancellationException) {
            throw e
        } catch (e: ImageLockedException) {
            NoteSaveOutcome.Error("Unlock the app to edit notes.")
        } catch (e: HttpException) {
            NoteSaveOutcome.Error("HTTP ${e.code()}")
        } catch (e: IOException) {
            NoteSaveOutcome.Error(e.message ?: "network error")
        }

    private suspend fun write(
        target: NoteTarget,
        text: String?,
    ): NoteSaveOutcome {
        val instance = instanceStore.current.first() ?: return NoteSaveOutcome.Error("no connected instance")
        val key = masterKeyHolder.current.value ?: throw ImageLockedException()
        if (text != null && text.codePointCount(0, text.length) > NoteCodec.MAX_CODE_POINTS) {
            return NoteSaveOutcome.Error("A note can be at most ${NoteCodec.MAX_CODE_POINTS} characters.")
        }
        val sealed = text?.let { NoteCodec.encrypt(key.unwrapDek(decode(target.encDek)), target.photoId, it) }
        val cipher = sealed?.let { NoteCipherDto(enc = encode(it.ciphertext), iv = encode(it.iv)) }

        val api = archivistApiFactory.create(instance.host, instance.document.region, instance.document.cognito.clientId)
        val url = "${instance.document.apiBase}/photos/${target.photoId}/note"
        val attempted = TransactionConflictRetry.run { api.putPhotoNote(url, PutNoteRequest(cipher, target.noteRev)) }
        if (attempted.transactionConflict) return NoteSaveOutcome.Error("The server was busy. Try again.")
        val response = attempted.response
        if (response.code() == HTTP_CONFLICT) return NoteSaveOutcome.Conflict
        if (!response.isSuccessful) return NoteSaveOutcome.Error("HTTP ${response.code()}")
        val noteRev = response.body()?.noteRev ?: (target.noteRev + 1)

        if (cipher == null) {
            dao.deleteRow(target.photoId)
        } else {
            dao.upsertRows(
                listOf(
                    NoteRowEntity(
                        photoId = target.photoId,
                        takenAt = target.takenAt,
                        tzOffsetMin = target.tzOffsetMin,
                        enc = cipher.enc,
                        iv = cipher.iv,
                        encDek = target.encDek,
                        encKeyId = target.encKeyId,
                    ),
                ),
            )
        }
        dao.setEtag(null)
        return NoteSaveOutcome.Saved(noteRev, text)
    }

    /** `POST /photos/batch` for up to 100 ids: the note stream's page fetch. */
    suspend fun batch(photoIds: List<String>): PhotosBatchResponse {
        if (photoIds.isEmpty()) return PhotosBatchResponse()
        val instance = instanceStore.current.first() ?: throw IOException("No instance connected")
        val api: ArchivistApi = archivistApiFactory.create(instance.host, instance.document.region, instance.document.cognito.clientId)
        return api.postPhotosBatch("${instance.document.apiBase}/photos/batch", PhotosBatchRequest(photoIds))
    }
}

internal fun notesUrl(apiBase: String) = "$apiBase/notes"

private fun decode(b64: String): ByteArray = Base64.getDecoder().decode(b64)

private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

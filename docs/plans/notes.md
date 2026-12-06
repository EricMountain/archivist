# Notes: a free-text note per photo, searchable

Implements design.md "Notes (query 17)" and crypto-format.md "Notes". Written 2026-12-06.

A photo gets one note, up to 2,000 characters, written and edited from the detail screen.
The note is encrypted with the asset's DEK. Search downloads the owner's notes, decrypts
them on the device and matches them the way place search matches place names: substrings,
ignoring case and accents, every query word required. The matches join the timeline's place
filter as one more entry.

## Decisions

| # | Question | Decision |
| --- | --- | --- |
| N1 | Plaintext or encrypted | **Encrypted** with the asset's DEK, object ref `n`, padded to 32 bytes (design.md open question 8(a); the owner asked for the design to be built as written, 2026-12-06). |
| N2 | Where the client keeps decrypted notes | **In memory only.** Room keeps the ciphertext rows as `GET /notes` returned them, with the ETag. The index of decrypted, folded text is rebuilt from them whenever the master key is unlocked and the rows change. No plaintext note is written to disk by the search path. Unwrapping a few thousand DEKs takes well under a second. |
| N3 | How note matches reach the grid | **As one more facet stream** in `PlaceFilterRepository`, type `NOTE`, value the folded query. Its pages come from the local match list, newest first, keyset-paged by `(takenAt, photoId)`, each page resolved by `POST /photos/batch`. The k-way merge, watermark, Room session cache, rail and detail pager then work unchanged. |
| N4 | How note matches appear in the overlay | **A separate "Search notes" field** under "Search places" (revised by the owner 2026-12-06; first built as one entry among the place matches, a union). With both filled, **both apply**: one `NOTE` stream scoped to the maximal selected places, its value `<scope keys>#<folded query>`; the fetcher keeps a batch item only if its place is in scope, reading on past candidate pages that keep none. Notes alone: the unscoped stream and an exact count. Narrowed: the chip names both with no count ("Kyoto · notes: harb"), since the count is only an upper bound. |
| N5 | Edit conflicts | `PUT` carries `ifRev`. A `409` reloads the photo and tells the user the note changed elsewhere, showing the new text; nothing is overwritten. |
| N6 | Backfill tool | **Not built.** No notes exist before this feature, so nothing to backfill. A drift check can follow if drift is ever seen. |
| N7 | Key rotation | Nothing to build: there is no rotation sweep yet (no re-wrap endpoint exists). Whoever builds it updates `N#` rows alongside facet items (design.md "Key rotation is cheap"). |

## Steps

### 1. Wire format and vectors

* `crypto-format.md` "Notes" (already written with the design).
* Conformance cases 26-28, appended to `testdata/vectors/manifest.json` (not regenerated;
  see "Conformance vectors"), produced by a new function in `tools/gen-vectors/generate.py`:
  26 a note with multi-byte characters (decrypt, then unpad to the expected text);
  27 case 26's ciphertext under AAD `x` (fail); 28 a note encrypted without padding (decrypt
  succeeds, unpadding must reject).
* Android `core/crypto`: `ObjectRef.Note` (`n`), `NoteCodec` (pad, unpad, encrypt,
  decrypt), and `ConformanceVectorTest` running mode `note`.

**Done when:** the Kotlin conformance test passes cases 26-28, and `NoteCodec` unit tests
cover the 32-byte boundary, the empty remainder, a missing `0x80`, and invalid UTF-8.

### 2. Backend data layer

* `keys.ts`: `notesPk`, `notesMetaSk`, `noteRowSk`.
* `items.ts`: `noteEnc`/`noteIv`/`noteRev` on `MetaItem`.
* `repo/notes.ts`: validation (`parseNoteBody`), `noteRowPut`/`noteRowDelete` transaction
  items (each with the `#NOTES` `#META` bump), `setNote`, `readNotes` (paginated),
  `notesVersion`, `batchGetLive`.
* Hooks: `trash.ts` (delete the row, guarded on `noteRev`), `restore` (put it back),
  `timestamps.ts` (update `takenAt`/`tzOffsetMin` on a live asset's row).

### 3. Backend routes

* `PUT /photos/{photoId}/note`, `GET /notes`, `POST /photos/batch` in `routes/notes.ts`,
  `router.ts`, `terraform/api.tf`'s `authorized_routes`.
* `api.md` rows, `TRANSACTION_CONFLICT` list.

**Done when (2 and 3):** `test/lambda/notes.test.ts` passes against DynamoDB Local:
create, edit, clear, stale `ifRev`, trash and restore, a note written while trashed,
`takenAt` correction, 304 revalidation, pagination, batch with trashed and unknown ids,
validation, account deletion. Full `make test-integration` green.

### 4. Android data layer

* DTOs and Retrofit calls for the three routes; `PhotoMetaDto` gains the note fields.
* Room v11: `note_rows` (photoId, takenAt, tzOffsetMin, enc, iv, encDek, encKeyId) and
  `note_sync` (etag). `MIGRATION_10_11`, schema exported.
* `NoteRepository`: `sync()` (ETag, all pages, replaces the rows), `index` (a `StateFlow`
  of decrypted, folded notes, rebuilt from the rows when the master key is present),
  `matches(query)`, `save(target, text)` (encrypts, sends the target's `noteRev` as `ifRev`, `PUT`s, then patches its own
  row and drops the ETag), `batch(photoIds)`.
* The index empties whenever the master key is cleared; the ciphertext rows stay, like
  the rest of the Room cache.

**Done when:** `NoteRepositoryTest` covers sync (200, 304, paging), the index rebuilt on
unlock and emptied on lock, matching (fold, AND of words, order), and save (create,
edit, clear, 409).

### 5. Detail screen

* A "Note" block under the location row: the text, or "Add a note" when there's none.
* `⋮` → "Edit note" and a tap on the block both open `EditNoteDialog` (multi-line field,
  character counter, Save disabled past 2,000 characters; Clear when a note exists).
* `DetailViewModel` decrypts the note from `GET /photos/{photoId}` with the DEK it already
  unwraps for EXIF.

**Done when:** `DetailViewModel` tests for display, save, clear and the 409 message;
seen on a device.

### 6. Search

* `SelectionState` gains `noteQuery`/`noteCount`; `PlaceFilter` gains a `NoteFilter` (query,
  count, place scope); with one, the filter's streams are the single scoped `NOTE` stream.
* `PlaceSearchViewModel` counts note matches for the notes field from `NoteRepository` and
  revalidates notes with the place vocabulary.
* `PlaceFilterRepository`'s fetcher dispatches `NOTE` streams to `NoteStreamFetcher`, which
  applies the scope.
* The menu card gets a "Search notes" field with a count line under it; chip and empty
  states name the note search.

**Done when:** `NoteSelectionTest`/`NoteStreamFetcherTest` cover notes alone, notes with
places, the scope check, keyset paging and missing ids; on a device a note search filters
the timeline, alone and within a place.

### 7. Docs and verification

`android.md`, `docs/play/privacy-policy.md`, `instance-privacy-policy.md`,
`data-safety.md`, `crypto-status.md`, `STATUS.md`; deploy to dev and try it on the 8a.

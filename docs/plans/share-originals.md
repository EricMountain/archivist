# Sharing originals: select photos, hand their original files to another app

Select one or more photos and send their **original files** through the system share sheet
(Signal, WhatsApp, Gmail…). The design is `docs/design/android.md`, "Sharing originals";
this plan is the order to build it in. Read that section, `CLAUDE.md`, and
`android/AGENTS.md` (in full, before debugging any `./gradlew` failure) before starting.

**No server change.** Everything runs on endpoints that already exist (`GET /photos/{id}`,
the `/media/*` CloudFront behaviour). `design.md`, `api.md` and `sample-data.md` don't
change. If an implementer finds they need a new endpoint or attribute, stop and ask.

## Owner's decisions (2026-12-01)

The design's choices stand as written:

* **S1** One file per photo, its primary rendition; other renditions only from the detail
  screen's per-rendition action.
* **S2** A pre-share sheet with **Remove location**, on by default, remembered per device.
* **S3** Plaintext copies in `cacheDir/share/<batch ULID>/`, served by a `FileProvider`,
  swept after 24 h and wiped on sign-out and account deletion. (Re-enrolment was in the
  first draft; it changes no account and wipes no other cache, so it was dropped.)
* **S4** No extra unlock: the master key is already in memory for the session. A share
  started without it fails into the existing locked state.
* **S5** HEIC is sent as HEIC; no conversion.
* **S6** Cap of 100 photos per share.

## Steps

### 1. Share planning model (pure)

**Goal:** everything about a share that can be decided without I/O, as plain functions.

**Files:** `android/app/src/main/kotlin/fr/enry/archivist/share/SharePlanning.kt`, its test.

**Details:**
* `sharedRendition(detail)`: the primary rendition, else the first listed.
* `shareMimeType(mimes)`: the exact MIME when all equal, else the common `type/*`, else
  `*/*`.
* `canStripLocation(mime)`: the set `LocationStripper` handles.
* `localFastPathApplies(row, rendition, localInfo)`: row `DONE`, same `renditionId`, MediaStore
  size = row `plainBytes` = rendition `plainBytes`, mtime = row `fileMtimeEpochSec`.
* `batchLayout(names)`: one numbered directory per file (`0/IMG_0001.JPG`,
  `1/IMG_0001.JPG`), names kept exactly; a name that would escape the directory (`/`,
  `..`, empty) is replaced by a safe one.
* `hasRoomFor(neededBytes, freeBytes)`: needs total + 10 %.
* `expiredBatches(batches, now)`: older than 24 h, from the ULID's timestamp.

**Done when:** JVM tests cover each function, including the mixed-MIME, name-collision,
traversal-name, stale-row and stripped-upload (size mismatch) cases.

### 2. Preparing a batch

**Goal:** turn a list of photo ids into files in a batch directory, reporting progress.

**Files:** `share/ShareRepository.kt`, `sync/LocationStripper.kt` (an in-place strip of an
existing file), `sync/MediaStoreSource.kt` + `AndroidMediaStoreSource.kt` (look up one
URI's size and mtime), tests with fakes.

**Details:**
* Per photo, at most 3 in flight: `GET /photos/{id}` → rendition → local fast path (copy
  from MediaStore) or `downloadOriginalToFile` → strip in place if asked and possible.
* Progress as a `Flow` of (photos done, bytes done, bytes total). Cancel deletes the batch.
* A failed photo doesn't fail the batch; the result lists prepared files and failures.
* Unstrippable files with Remove location on: reported up front, not silently sent or dropped.
* No master key: fails with the locked error before any download.
* `sweep(now)` deletes expired batches; `wipeAll()` deletes `share/` entirely. Called at
  app start and at each new share (sweep), and from sign-out, which account deletion
  also goes through (wipe).

**Done when:** JVM tests with a fake downloader and fake MediaStore prove: fast path taken
only when it applies, partial failure, cancel cleans up, locked fails early, sweep and wipe.

### 3. Handing over: `FileProvider` and the intent

**Goal:** the prepared files reach the app the user picks.

**Files:** `AndroidManifest.xml`, `res/xml/share_paths.xml`, `share/ShareIntents.kt`,
instrumented test.

**Details:** authority `${applicationId}.share`, not exported, grants on, only
`cache/share/`. `ACTION_SEND` for one, `ACTION_SEND_MULTIPLE` for several, every URI also
in `ClipData`, `FLAG_GRANT_READ_URI_PERMISSION`, `Intent.createChooser`. No text extras.

**Done when:** an instrumented test reads a shared URI back through `ContentResolver`:
bytes equal, `DISPLAY_NAME` and `SIZE` right.

### 4. Share sheet

**Goal:** the confirmation / progress / result sheet.

**Files:** `ui/share/ShareSheet.kt`, `ui/share/ShareViewModel.kt`, a DataStore preference
for Remove location.

**Details:** "Share 12 photos · 84 MB" (spinner until sizes are known), the switch, the
list of files that will keep their location, Share; then "Preparing 4 of 12 · 31 / 84 MB"
with Cancel; then the chooser. Partial failure: "2 photos couldn't be prepared" with Retry
and Share the rest. Not enough space: the message, nothing downloaded.

**Done when:** ViewModel JVM tests over each state; a Compose UI test for the switch and the
keep-location list.

### 5. Detail screen entry points

**Goal:** share the current photo, or one rendition.

**Files:** `ui/detail/DetailScreen.kt`, `DetailViewModel.kt`.

**Done when:** `⋮` → Share opens the sheet for the current photo; a rendition row's share
action shares exactly that rendition.

### 6. Timeline selection mode

**Goal:** select many photos and share them.

**Files:** `ui/timeline/TimelineScreen.kt`, `TimelineViewModel.kt`, a new
`ui/timeline/SelectionBar.kt`.

**Details:** (changed 2026-12-06: Share in the `⋮` menu enters selection mode, empty,
and long-press no longer does, because it fought the rail's long press; see android.md
"Selecting".) long-press enters selection mode with that photo; tap toggles; long-press
then drag selects the swept range; check badge, slight shrink; previews stop; the
selection bar (`✕`, "N selected", Share) replaces the chip and `⋮`; Back and `✕` clear;
works in filter mode; cap 100 with a message. (A photo deleted elsewhere while selected
stays selected and is reported by the share dialog: Room can't tell deleted from
not-loaded, especially in filter mode.)

**Done when:** JVM tests for the selection reducer (toggle, range, cap); a Compose UI
test for long-press, tap-to-toggle, sweep and clear (on `pixel2api30`: Compose UI tests
can't run on the local preview-image AVDs, see `android/AGENTS.md`); checked on a device.

### 7. Docs and device verification

**Files:** `docs/play/privacy-policy.md`, `docs/play/data-safety.md` (one sentence each:
the app can pass originals to other apps on request; location removed by default),
`docs/design/android.md` (drop "Not built"), `STATUS.md`.

**Done when:** on a device: one photo to Signal, ten to WhatsApp as documents, a video to
Gmail sent from a draft the next morning; a shared JPEG and MP4 with Remove location on
have no GPS.

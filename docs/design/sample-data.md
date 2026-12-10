# Sample data

Thirteen assets as they'd actually sit in `archivist-media`, chosen to exercise the awkward
parts of `design.md` rather than the happy path: multi-rendition grouping, all four
`takenAtSrc` rungs, five `tzSrc` rungs, chunked encryption, a sort-key tie, location
stripped on upload, and the location cases: a full place, a region-only place, a town
with no region, GPS with no place at all (open sea), a trashed located asset, and two
places from an OpenStreetMap region pack, one with a village and hamlet, one with a
national park and a lake. Three assets have notes: an edited one, one with accents that
also explains a wrong date, and one on a trashed asset that search must not find.

## Conventions

* Owner is `01J7XQP4M2N8VBKD3RTYFW9GHC` throughout, abbreviated to `O#01J7X…` in `pk`
  columns only. ULIDs are shown in full elsewhere — they're 26 characters, and the
  width is part of what you're checking.
* Encrypted material (`encDek`, `encIv`) is shown as `<b64>`; `contentHash` truncated.
* Buckets: `pa-originals` and `pa-derived`.
* `thumbs` is written on one line as `{size: bytes}` — each entry really holds
  `{bucket, key, iv, bytes}`, with keys of the form `th/<ownerId>/<photoId>/<size>`.
* `preview` (video assets only) is written on one line as its byte count — it really
  holds `{bucket, key, iv, bytes}` too, with the key `th/<ownerId>/<photoId>/preview`.
* Place identifiers follow GeoNames' formats (ISO country code, `<cc>.<admin1>` region
  key, numeric `geonameid`), or OpenStreetMap's for anything from a region pack (`n`,
  `w` or `r` plus the numeric id). Treat the specific values as illustrative, like the
  ULIDs.

### Key

| Prefix | Marks |
| --- | --- |
| `O#` | an owner — the library namespace everything else hangs off |
| `U#` | a user — the human principal, kept separate from `O#` so identity stays swappable |
| `M#` | a photo's media partition, `O#<ownerId>#M#<photoId>` — holds its `#META`, `R#` and `F#` items |
| `R#` | a rendition — one physical file (RAW, JPEG, motion clip…) within a photo's partition |
| `F#` | a facet, `F#<type>#<value>` — a label, camera, device etc. attached to a photo |
| `D#` | a device config item, under `O#<ownerId>#DEVICES` |
| `W#` | a key-wrapping item, under `O#<ownerId>#KEYS` |
| `IDP#` | `IDP#<issuer>#<subject>` — resolves a login to a `userId`; the one pointer not scoped to an owner |
| `STEM#` / `PATH#` / `HASH#` | pointer items, scoped under an owner, resolving a stem/path/content-hash to the ids it names |
| `#META` | the logical-photo item within an `M#` partition |
| `#PTR` | the resolved-id payload of any pointer item (`STEM#`, `PATH#`, `HASH#`, `IDP#`) |
| `#SETTINGS` / `#PROFILE` | the one settings item on an `O#` partition, or profile item on a `U#` partition |
| `#DEVICES` / `#KEYS` | fixed `pk` suffixes marking an owner's device-config or key-wrapping collection |
| `#PLACES` | fixed `pk` suffix marking an owner's place vocabulary (pattern 16); its `sk`s are `C#<cc>`, `R#<region>`, `L#<place id>` |
| `#NOTES` | fixed `pk` suffix marking an owner's note search copy (pattern 17); its `sk`s are `N#<photoId>` |
| `#TRASH` | `pk` suffix marking the trash partition of `timeline_gsi` (see "Trashing reuses `timeline_gsi`" in `design.md`) |
| `REGISTRY#OWNERS` | the one fixed `pk` listing every owner in the deployment, for the purge sweep |

`M#` is overloaded once: on an `O#` partition it means *media* (`O#<ownerId>#M#<photoId>`),
but as the `sk` on a `U#<userId>` item it means *membership* (`M#<ownerId>`, role
owner/editor/viewer). Same letter, different item type — context is always the
partition it's read from.

Facet `<type>` values (`CAMERA`, `DEVICE`, `LABEL`, `LENS`, `REND`, `YEAR`, …) are a
closed vocabulary, listed in full under "`F#` facet items" in `design.md`.

## The thirteen assets

| # | Asset | Renditions | Exercises |
| --- | --- | --- | --- |
| A1 | Temple, Kyoto | 1 (heic) | the ordinary case; a full `place`, whose town and region share a name; a note, edited once (`noteRev 2`) |
| A2 | Canon R5 frame | 2 (cr3 + jpg) | grouping, chunking, device tz default |
| A3 | Live Photo, Kyoto | 2 (heic + mov) | motion rendition, no stray video in timeline; a second photo in the same place (`n 2`) |
| A4 | Scanned 1998 wedding photo | 1 (jpg) | no EXIF at all → `file-mtime`, `assumed-utc`; a note with accents, recording the date the timeline can't |
| A5 | Alps, wrong camera clock | 1 (jpg) | `upload-forced` offset override |
| A6 | Burst frame 1, from the ferry | 1 (jpg) | identical `takenAt` …; GPS but no `place` (open sea) |
| A7 | Burst frame 2, from the ferry | 1 (jpg) | … resolved by `photoId` tiebreak |
| A8 | Video clip, mountain hike | 1 (mp4) | 480 MB, chunked, video as its own asset; location from the MP4's ISO-6709 tag; region-only `place` |
| A9 | Trashed duplicate | 1 (jpg) | soft delete — absent from the timeline, present in trash; its place facets lose their keys and it isn't counted in `#PLACES`; its note stays on `#META` but has no `#NOTES` row |
| A10 | Beach, GPS present on the phone | 1 (jpg) | `stripLocationOnUpload` — no GPS in `exifEnc`, no `place`, offset ladder skips rung 3 |
| A11 | Harbour, Stanley, Falkland Islands | 1 (heic) | a town with no region — GeoNames has no admin1 for it, so `place` is `{cc, locality}`, with no `F#REGION#` and no `regionName` |
| A12 | Hamlet path, Chamonix valley | 1 (jpg) | a region-pack place: an OSM commune as `locality`, a `sub` and a `spot`, a nature reserve in `areas`; five `F#PLACE#` facets, OSM ids beside GeoNames ones in the vocabulary |
| A13 | Lakeshore, Écrins | 1 (jpg) | a region-pack place with no `sub` or `spot` but a national park and a `feature` (a lake the photo is inside) |

---

## A1 — the ordinary case

One file, EXIF offset present, nothing surprising. Shown with its full facet set; later
assets have theirs summarised.

```text
pk                                sk          attributes
O#01J7X…#M#01K5A2Q8ZCV1D9KXM3BQNR7T2F
                                  #META       ownerId     01J7XQP4M2N8VBKD3RTYFW9GHC
                                              photoId     01K5A2Q8ZCV1D9KXM3BQNR7T2F
                                              stem        2026/07-japan/IMG_4021
                                              primaryRend 01K5A2Q8ZCW4MB7XKQNV2HTRF3
                                              renditions  1
                                              mime        image/heic
                                              width       4032
                                              height      3024
                                              enc         AES-256-GCM
                                              encDek      <b64>
                                              encKeyId    mk-3
                                              takenAt     2026-07-14T09:22:05.000Z
                                              tzOffsetMin 540
                                              tzSrc       exif-offset
                                              takenAtSrc  exif
                                              deviceKey   google|pixel 9|-
                                              uploadedAt  2026-08-04T11:31:00.000Z
                                              thumbs      {256: 14336, 1024: 152576,
                                                           2048: 358400}
                                              exifEnc     <b64>   ← includes GPS: gpsLat
                                                          35.01161, gpsLon 135.76804
                                              exifIv      <b64>
                                              place       {cc: JP,
                                                           region: {id: JP.22,
                                                                    name: Kyoto},
                                                           locality: {id: 1857910,
                                                                      name: Kyoto},
                                                           src: geonames-cities500@
                                                                2026-10-20}
                                              noteEnc     <b64>   ← "Fushimi Inari at dawn"
                                                          (48 B: 21 padded to 32,
                                                          plus the 16-byte tag)
                                              noteIv      <b64>
                                              noteRev     2       ← written, then edited
                                              groupSrc    stem
                                              status      ready
                                              timelinePk  O#01J7XQP4M2N8VBKD3RTYFW9GHC
                                              timelineSk  2026-07-14T09:22:05.000Z#
                                                          01K5A2Q8ZCV1D9KXM3BQNR7T2F

                                  R#01K5A2Q8ZCW4MB7XKQNV2HTRF3
                                              renditionId  01K5A2Q8ZCW4MB7XKQNV2HTRF3
                                              role         display
                                              path         2026/07-japan/IMG_4021.HEIC
                                              ext          heic
                                              mime         image/heic
                                              s3Bucket     pa-originals
                                              s3Key        raw/01J7XQP4…/01K5A2Q8ZCV1…/01K5A2Q8ZCW4…
                                              contentHash  hmac-sha256:9f2c41ab…
                                              bytes        4823935
                                              plainBytes   4823919
                                              width        4032
                                              height       3024
                                              encIv        <b64>
                                              encChunkSize 0
                                              addedAt      2026-08-04T11:31:00.000Z

                                  F#CAMERA#Google Pixel 9
                                  F#COUNTRY#JP
                                  F#DEVICE#google|pixel 9|-
                                  F#LABEL#architecture
                                  F#LABEL#building
                                  F#LABEL#shrine
                                  F#LABEL#temple
                                  F#LABEL#tree
                                  F#PLACE#1857910
                                  F#REGION#JP.22
                                  F#REND#display
                                  F#YEAR#2026
```

Town and region are both "Kyoto" (Kyoto city in Kyoto prefecture). They are still two
places with two ids and two facets, which is the point of keying on ids. The client
collapses the duplicate when it renders the label: "Kyoto, Japan", with "Japan" rendered
from `cc` in the viewer's locale and never stored. The coordinates are inside `exifEnc`
only. The server sees the town, not the street.

Every facet item carries the same shape. One expanded, to show that it holds enough to
paint a grid cell without touching `#META`:

```text
pk           O#01J7X…#M#01K5A2Q8ZCV1D9KXM3BQNR7T2F
sk           F#LABEL#temple
facetType    LABEL
facetValue   temple
confidence   0.93
labelSrc     rekognition
takenAt      2026-07-14T09:22:05.000Z
tzOffsetMin  540
thumbs       {256: 14336, 1024: 152576, 2048: 358400}
encDek       <b64>
encKeyId     mk-3
width        4032
height       3024
facetPk      O#01J7XQP4M2N8VBKD3RTYFW9GHC#F#LABEL#temple
facetSk      2026-07-14T09:22:05.000Z#01K5A2Q8ZCV1D9KXM3BQNR7T2F
```

---

## A2 — RAW + JPEG, one asset

The R5 writes no `OffsetTimeOriginal` and this frame has no GPS, so the offset comes
from the device config item (rung 5, `tzSrc: device`). The CR3 is 50 MB, over the 32 MB
threshold, so it's chunked; the JPEG isn't.

```text
O#01J7X…#M#01K5A2QB3HN7WYP2GKD4RVXM8C
                #META    stem        2026/07-japan/IMG_8123
                         primaryRend 01K5A2QB3HTF9WNX2MHQVRD6BY   ← the JPEG
                         renditions  2
                         mime        image/jpeg
                         width       8192
                         height      5464
                         takenAt     2026-07-13T16:48:20.000Z
                         tzOffsetMin 540
                         tzSrc       device
                         takenAtSrc  exif
                         deviceKey   canon|eos r5|042024001234
                         thumbs      {256: 15360, 1024: 168960, 2048: 401408}
                         groupSrc    stem
                         status      ready
                         timelineSk  2026-07-13T16:48:20.000Z#
                                     01K5A2QB3HN7WYP2GKD4RVXM8C

                R#01K5A2QB3HQ8VMT5XKND7WBFR2
                         role         raw
                         path         2026/07-japan/IMG_8123.CR3
                         ext          cr3
                         mime         image/x-canon-cr3
                         plainBytes   52428800          ← 50 MB, over threshold
                         bytes        52429656          ← 40 B header + 51 × 16 B tag
                         encChunkSize 1048576           ← chunked; no encIv, the salt
                                                          and nonce prefix are in the
                                                          ciphertext header

                R#01K5A2QB3HTF9WNX2MHQVRD6BY
                         role         display
                         path         2026/07-japan/IMG_8123.JPG
                         ext          jpg
                         mime         image/jpeg
                         plainBytes   8388608
                         bytes        8388624            ← + one 16-byte GCM tag
                         encChunkSize 0                 ← whole-object
                         encIv        <b64>

                F#CAMERA#Canon EOS R5
                F#DEVICE#canon|eos r5|042024001234
                F#LENS#RF24-70mm F2.8 L IS USM
                F#REND#display
                F#REND#raw                              ← makes access pattern 8 work
                F#YEAR#2026
                … 14 LABEL facets
```

**One `#META`, so one row in timeline_gsi.** The RAW never reaches the timeline.

---

## A3 — Live Photo

`IMG_4022.HEIC` and `IMG_4022.MOV` share a stem, so the MOV attaches as `motion`
instead of appearing as a separate video two rows away.

```text
O#01J7X…#M#01K5A2QDM4TZB6QNH9FKW3PXR2
                #META    stem        2026/07-japan/IMG_4022
                         primaryRend 01K5A2QDM4VXK2BQ7NTWHRD9FM
                         renditions  2
                         takenAt     2026-07-14T10:05:41.000Z
                         tzOffsetMin 540
                         tzSrc       exif-offset
                         takenAtSrc  exif
                         deviceKey   google|pixel 9|-
                         place       {cc: JP, region: JP.22 Kyoto,
                                      locality: 1857910 Kyoto, src: …}

                R#01K5A2QDM4VXK2BQ7NTWHRD9FM
                         role  display   path  2026/07-japan/IMG_4022.HEIC
                         plainBytes 3906560   encChunkSize 0

                R#01K5A2QDM4WBN8XQ3KTVYHRF2D
                         role  motion    path  2026/07-japan/IMG_4022.MOV
                         mime  video/quicktime
                         plainBytes 3355443   encChunkSize 0

                F#REND#display   F#REND#motion   F#CAMERA#Google Pixel 9
                F#COUNTRY#JP     F#REGION#JP.22  F#PLACE#1857910
                … 6 more facets
```

---

## A4 — scanned photo, no EXIF whatsoever

The honest failure case. The wedding was in 1998; the scan's file mtime is 2011, so
that's where it lands in the timeline. Deterministic and sortable, but wrong — which is
what `takenAtSrc: file-mtime` exists to tell the UI.

```text
O#01J7X…#M#01K5A2QF7NKD3VYB8MQXTG5HW9
                #META    stem        archive/scans/wedding-1998
                         primaryRend 01K5A2QF7NPXM2BQK9NTWVRD4H
                         renditions  1
                         mime        image/jpeg
                         width       2400
                         height      1600
                         takenAt     2011-03-02T19:44:10.000Z   ← scan date
                         tzOffsetMin 0
                         tzSrc       assumed-utc
                         takenAtSrc  file-mtime
                         deviceKey   (absent — no Make/Model in EXIF)
                         exifEnc     (absent — no EXIF to encrypt)
                         noteEnc     <b64>   ← "Cousins' wedding, église
                                     Saint-Étienne, June 1998" (80 B)
                         noteIv      <b64>
                         noteRev     1
                         status      ready

                R#01K5A2QF7NPXM2BQK9NTWVRD4H
                         role  display   path  archive/scans/wedding-1998.jpg
                         plainBytes 1258291   encChunkSize 0

                F#REND#display   F#YEAR#2011
                … 6 LABEL facets
```

No `CAMERA`, `DEVICE` or `LENS` facets — nothing to index. `YEAR` is
2011, following `takenAt` rather than the truth, which is the same limitation wearing a
different hat.

The note is where the truth survives: a note search for "1998" finds this photo even
though nothing else about it says 1998. The note's 49 characters are 51 UTF-8 bytes
(`é` and `É` take two each), padded to 64; the 80 bytes shown are the ciphertext, with
the 16-byte tag. A1's 21-byte note pads to 32 instead, so the server can tell the two
notes apart by size bucket and nothing finer.

---

## A5 — camera clock was wrong all trip

Nikon body set to the wrong zone. The uploader passed `tzOffsetMin: 120` with
`offsetMode: force`, so it beats the EXIF the camera wrote (rung 1).

```text
O#01J7X…#M#01K5A2QH2WPB9NXK4TDMR6YFV3
                #META    stem        2026/06-alps/DSC_0042
                         renditions  1
                         takenAt     2026-06-21T14:30:00.000Z
                         tzOffsetMin 120
                         tzSrc       upload-forced      ← beat exif-offset
                         takenAtSrc  exif
                         deviceKey   nikon|d750|3021447

                R#01K5A2QH2WQD7VMB3KNXWTRH9F
                         role  display   path  2026/06-alps/DSC_0042.JPG
                         plainBytes 6291456   encChunkSize 0

                F#CAMERA#Nikon D750   F#DEVICE#nikon|d750|3021447
                F#REND#display        F#YEAR#2026
                … 11 more facets
```

---

## A6 / A7 — burst frames, identical timestamp

Both exposed within the same second, so EXIF gives both `11:03:12`. The `photoId`
suffix in `timelineSk` is what keeps the ordering total, and therefore what keeps cursor
pagination from skipping or repeating a row.

Shot from the overnight ferry to Hokkaidō, mid-Sea of Japan. Both carry GPS, and the
coordinates are in their `exifEnc`, but the nearest populated place is over 100 km away.
So they have **no `place` and no location facets**. The detail screen shows the bare
coordinates and its map link still works. In the timeline, their date bubble shows the
date alone.

```text
O#01J7X…#M#01K5A2QKB8YM5RVT7NQXHD2WFG
                #META    stem     2026/07-japan/IMG_4030
                         takenAt  2026-07-15T11:03:12.000Z
                         timelineSk 2026-07-15T11:03:12.000Z#01K5A2QKB8YM5RVT7NQXHD2WFG
                R#01K5A2QKB82NRK8WXQ5BTMVDH7
                         role display   path 2026/07-japan/IMG_4030.JPG

O#01J7X…#M#01K5A2QMD3ZQ8WKN6BVYTX4HRP
                #META    stem     2026/07-japan/IMG_4031
                         takenAt  2026-07-15T11:03:12.000Z
                         timelineSk 2026-07-15T11:03:12.000Z#01K5A2QMD3ZQ8WKN6BVYTX4HRP
                R#01K5A2QMD33PWD6KQX9NMTVBRF
                         role display   path 2026/07-japan/IMG_4031.JPG
```

Identical prefix, different suffix. Because ULIDs sort by creation time, the frames also
happen to land in shutter order.

---

## A8 — video

Its own asset: no sibling shares the stem `VID_0009`, so nothing to group with.

```text
O#01J7X…#M#01K5A2QPF9XT2HMB5RKWNVQ3YD
                #META    stem        2026/07-japan/VID_0009
                         renditions  1
                         mime        video/mp4
                         width       3840
                         height      2160
                         takenAt     2026-07-16T04:15:33.000Z
                         tzOffsetMin 540
                         tzSrc       exif-offset
                         takenAtSrc  exif
                         thumbs      {256: 12288, 1024: 141312, 2048: 331776}
                         preview     1843216      ← 60 s cap, ≤200 px, no audio
                         exifEnc     <b64>        ← gpsLat/gpsLon from the MP4's
                                                    ISO-6709 location tag; no EXIF
                                                    segment in a video
                         place       {cc: JP,
                                      region: {id: JP.12, name: Hokkaido},
                                      src: …}     ← no locality: nearest town
                                                    is beyond the 25 km cap

                R#01K5A2QPF94QXM7BND2VTKWRHG
                         role  display   path  2026/07-japan/VID_0009.MP4
                         plainBytes   503316480      ← 480 MB
                         bytes        503324216      ← header + one tag per segment
                         encChunkSize 1048576        ← chunked, so seeking works

                F#REND#display   F#YEAR#2026   F#DEVICE#google|pixel 9|-
                F#COUNTRY#JP     F#REGION#JP.12
                … 6 more facets
```

The ciphertext is 7,736 bytes larger than the plaintext: a 40-byte stream header plus
481 × 16-byte GCM tag. 481 rather than 480, because the header is charged against the
first segment, which therefore carries 1,048,520 plaintext bytes rather than 1,048,560
— so the tail spills into one more segment. That's the overhead that makes the range
arithmetic in `crypto-format.md` necessary.

The `preview` is the video-only extra: the whole clip (capped at its first 60 s) shrunk
to at most 200 px on the longest edge, H.264, no audio — 1,843,216 bytes here, whole-object
mode so 16 bytes more than its 1,843,200-byte plaintext. This clip is 90 s long, so the
preview covers its first minute and the client fades it out and loops. It is a separate
attribute rather than a `thumbs` entry so that nothing iterating `thumbs` mistakes it for
a still rung. A1–A7 and A9–A11 are stills and carry no `preview` at all.

Its `place` is the region-only case. A hike in the Daisetsuzan interior is between 25 and
100 km from the nearest named town, so the region is named and no town is invented. There
is a `F#REGION#` and a `F#COUNTRY#` facet, and no `F#PLACE#`. In the timeline, A8's bubble
shows "Hokkaido".

---

## A9 — trashed

Deleted on 6 August, so it holds a trash `timelinePk` instead of the timeline one. Nothing
filters it out of the timeline: it simply isn't in that partition of the index.

```text
O#01J7X…#M#01K5A2QRG2WBK4XN7QTMVD3HRY
                #META    stem        2026/07-japan/IMG_4025
                         renditions  1
                         mime        image/jpeg
                         takenAt     2026-07-14T12:40:18.000Z   ← kept, for restore
                         tzOffsetMin 540
                         tzSrc       exif-offset
                         takenAtSrc  exif
                         deviceKey   google|pixel 9|-
                         place       {cc: JP, region: JP.22 Kyoto,
                                      locality: 1857910 Kyoto, src: …}   ← kept, for restore
                         noteEnc     <b64>   ← "Duplicate of the dawn shot";
                         noteIv      <b64>      kept, for restore
                         noteRev     1
                         deletedAt   2026-08-06T20:14:52.000Z
                         deletedBy   "Pixel 9"
                         status      ready                      ← orthogonal to deletion
                         timelinePk  O#01J7XQP4M2N8VBKD3RTYFW9GHC#TRASH
                         timelineSk  2026-08-06T20:14:52.000Z#
                                     01K5A2QRG2WBK4XN7QTMVD3HRY

                R#01K5A2QRG25XMQ7BN3KWTVDH9F
                         role  display   path  2026/07-japan/IMG_4025.JPG
                         plainBytes 3407872   encChunkSize 0

                F#LABEL#temple        ← still exists, but with NO facetPk/facetSk
                F#CAMERA#Google Pixel 9
                F#PLACE#1857910       ← likewise: "photos in Kyoto" won't find it
                F#REND#display
                … 8 more facets, all with their facet_gsi keys removed
```

Two things to notice. `timelineSk` sorts by `deletedAt`, not `takenAt` — the trash is
ordered by when you deleted things, and that's also what makes the purge sweep a range
query. And `takenAt` is untouched, which is what lets a restore recompute the timeline
sort key without consulting anything else.

Its pointers are **still present**:

```text
O#01J7X…#STEM#2026/07-japan/IMG_4025        #PTR   → photoId 01K5A2QRG2…
O#01J7X…#PATH#2026/07-japan/IMG_4025.JPG    #PTR   → photoId …, renditionId …
O#01J7X…#HASH#hmac-sha256:4d81f0c6…         #PTR   → photoId …, renditionId …
```

So re-uploading that exact path gets a clear "in the trash" error rather than a
collision on restore, and a hash-matching re-import is a conflict rather than a silent
resurrection.

## A10 — location stripped on upload

This owner has `stripLocationOnUpload: true` (see the `#SETTINGS` item below). The
source JPEG carries a full GPS IFD — latitude, longitude, `GPSDateStamp`/`GPSTimeStamp`
— but no `OffsetTimeOriginal`, so *without* the setting this would be exactly the kind
of frame that resolves `tzSrc: gps` (rung 3, "GPS delta"). No sample asset above
exercises that rung, and this one doesn't either — that's the point: the client strips
the GPS IFD from its working copy before extraction ever runs, so rung 3 is never
reachable and the ladder falls through to rung 6, this owner's `homeTz`
(`Europe/Paris`, which is UTC+2 in August).

```text
O#01J7X…#M#01K5A2QYN4WRB8VXK3TDMQ7HFC
                #META    stem        2026/08-beach/IMG_5590
                         renditions  1
                         mime        image/jpeg
                         takenAt     2026-08-02T16:05:33.000Z
                         tzOffsetMin 120
                         tzSrc       owner-default   ← rung 3 (gps) skipped, not reached
                         takenAtSrc  exif
                         deviceKey   apple|iphone 15|-
                         exifEnc     <b64>   ← camera make/model/dateTimeOriginal only,
                                              no gpsDateTimeUtc or coordinates: the GPS
                                              tags were gone from the working copy before
                                              this client-side blob was ever built
                         exifIv      <b64>
                         place       (absent — no coordinates reached the geocoder)
                         status      ready

                R#01K5A2QYN4XKD7QMB9TWVRH3F
                         role  display   path  2026/08-beach/IMG_5590.JPG
                         plainBytes 4198203   encChunkSize 0

                F#CAMERA#Apple iPhone 15   F#REND#display   F#YEAR#2026
                … 4 LABEL facets
```

The original file on the phone still has its GPS tags — only the uploaded copy's EXIF
was ever touched, and only in a temporary file the client deletes once this upload
finishes. Nothing above depends on knowing that; it's a fact about the device, not
about this row.

## A11 — a town with no region

Stanley, in the Falkland Islands, is one of 458 GeoNames `cities500` places with no admin1
region (most of Lesotho is another). The photo is within 25 km of it, so the lookup names
the town, but there is no region to name. The `place` is `{cc, locality}`, which the
server accepts as is.

```text
O#01J7X…#M#01K5A2QZT6HM3XKD8VBQNW4RFY
                #META    stem        2025/12-falklands/IMG_3307
                         renditions  1
                         mime        image/heic
                         takenAt     2025-12-03T14:12:40.000Z
                         tzOffsetMin -180
                         tzSrc       exif-offset
                         takenAtSrc  exif
                         deviceKey   apple|iphone 15|-
                         exifEnc     <b64>   ← gpsLat -51.6921, gpsLon -57.8589
                         place       {cc: FK,
                                      locality: {id: 3426691, name: Stanley},
                                      src: …}     ← no region: GeoNames has none
                         status      ready

                R#01K5A2QZT7BN4WQX9MRKDH2TVG
                         role  display   path  2025/12-falklands/IMG_3307.HEIC
                         plainBytes 3866624   encChunkSize 0

                F#CAMERA#Apple iPhone 15   F#REND#display   F#YEAR#2025
                F#COUNTRY#FK     F#PLACE#3426691          ← and no F#REGION#
                … 3 LABEL facets
```

It is the mirror image of A8: A8 has a region and no town, A11 a town and no region. Its
`L#3426691` vocabulary row (below) has no `regionName` attribute at all, not an empty
one, and there is no `R#` row for it to count towards. The timeline bubble shows
"Stanley, Falkland Islands", with the country rendered from `cc`.

## A12 — a region-pack place: commune, village, hamlet, reserve

This instance publishes a pack set (`osm@2026-11-19`), and one of its packs covers the
Alps. The gazetteer's nearest town is Vallorcine, but the photo is inside the commune of
Chamonix-Mont-Blanc, about 1 km from the village of Argentière and 60 m from the hamlet of
Le Planet, and inside a nature reserve. Country and region still come from the gazetteer.
(The geography is illustrative, like the ids.)

```text
O#01J7X…#M#01K5A2R3VN8QXK2MD7HTB4YWPC
                #META    stem        2026/09-alps/IMG_20260905_104117
                         renditions  1
                         mime        image/jpeg
                         takenAt     2026-09-05T08:41:17.000Z
                         tzOffsetMin 120
                         tzSrc       exif-offset
                         takenAtSrc  exif
                         deviceKey   google|pixel 9|-
                         exifEnc     <b64>   ← gpsLat 45.98900, gpsLon 6.93300
                         place       {cc: FR,
                                      region:   {id: FR.84, name: Auvergne-Rhône-Alpes},
                                      locality: {id: r100101, name: Chamonix-Mont-Blanc},
                                      sub:      {id: n200202, name: Argentière},
                                      spot:     {id: n300303, name: Le Planet},
                                      areas:    [{id: r400404,
                                                  name: Réserve naturelle des Aiguilles Rouges}],
                                      src: osm@2026-11-19;geonames-cities500@2026-11-13}
                         status      ready

                R#01K5A2R3VP4HNXW7QKT2MDB9RZ
                         role  display   path  2026/09-alps/IMG_20260905_104117.jpg
                         plainBytes 4182016   encChunkSize 0

                F#CAMERA#Google Pixel 9   F#REND#display   F#YEAR#2026
                F#COUNTRY#FR     F#REGION#FR.84
                F#PLACE#r100101   ← the commune
                F#PLACE#n200202   ← the village
                F#PLACE#n300303   ← the hamlet
                F#PLACE#r400404   ← the reserve
                … 3 LABEL facets
```

Every named level is a `PLACE` facet, so searching "Argentière" or "Aiguilles Rouges" finds this
photo the same way searching "Chamonix-Mont-Blanc" does. Its vocabulary rows (below) say which level
each is, and the village and hamlet rows say which commune they are in.

## A13 — a region-pack place: national park and lake

On the shore of a mountain lake in the core of a national park. No village or hamlet is
within its radius, so there is no `sub` or `spot`. The lake contains the point (it is
within the 100 m margin lakes get) and is much smaller than the commune, so it is the
`feature`.

```text
O#01J7X…#M#01K5A2R6KD9TWB3XQM5HNV7RFA
                #META    stem        2026/08-alps/IMG_20260820_121203
                         renditions  1
                         mime        image/jpeg
                         takenAt     2026-08-20T10:12:03.000Z
                         tzOffsetMin 120
                         tzSrc       exif-offset
                         takenAtSrc  exif
                         deviceKey   google|pixel 9|-
                         exifEnc     <b64>   ← gpsLat 44.9780, gpsLon 6.0870
                         place       {cc: FR,
                                      region:   {id: FR.84, name: Auvergne-Rhône-Alpes},
                                      locality: {id: r500505, name: Les Deux Alpes},
                                      areas:    [{id: r600606,
                                                  name: Parc national des Écrins (cœur)}],
                                      feature:  {id: r700707, name: Lac de la Muzelle},
                                      src: osm@2026-11-19;geonames-cities500@2026-11-13}
                         status      ready

                R#01K5A2R6KE2MQX8WTB4NHD6YVC
                         role  display   path  2026/08-alps/IMG_20260820_121203.jpg
                         plainBytes 3907584   encChunkSize 0

                F#CAMERA#Google Pixel 9   F#REND#display   F#YEAR#2026
                F#COUNTRY#FR     F#REGION#FR.84
                F#PLACE#r500505   F#PLACE#r600606   F#PLACE#r700707
                … 3 LABEL facets
```

The lake's id starts with `r`: OSM maps it as a multipolygon relation. A smaller lake
drawn as one closed way would have a `w` id. The type letter is part of the id, so
`r700707` and a hypothetical `w1277892` are different places.

## Pointer items

Flat, tiny, and the only place a path appears outside an `R#` item.

```text
pk                                              sk     resolves to
O#01J7X…#STEM#2026/07-japan/IMG_4021            #PTR   photoId 01K5A2Q8ZCV1D9…
O#01J7X…#STEM#2026/07-japan/IMG_8123            #PTR   photoId 01K5A2QB3HN7WY…
O#01J7X…#STEM#archive/scans/wedding-1998        #PTR   photoId 01K5A2QF7NKD3V…

O#01J7X…#PATH#2026/07-japan/IMG_4021.HEIC       #PTR   photoId …, renditionId …
O#01J7X…#PATH#2026/07-japan/IMG_8123.CR3        #PTR   photoId …, renditionId …
O#01J7X…#PATH#2026/07-japan/IMG_8123.JPG        #PTR   photoId …, renditionId …
                                                       ↑ same photoId, different rend

O#01J7X…#HASH#hmac-sha256:9f2c41ab…             #PTR   kind live, photoId …, rend …
O#01J7X…#HASH#hmac-sha256:c7e0b83d…             #PTR   kind live, photoId …, rend …

O#01J7X…#HASH#hmac-sha256:e5a90271…             #PTR   kind purged
                                                       purgedAt 2026-06-30T08:11:04Z
                                                       blockedAttempts 3
                                                       lastAttemptAt 2026-08-19T02:00:11Z
                                                       lastAttemptBy "home-server"
                                                       expiresAt 1818640811
```

The last one is a **tombstone** — an asset deleted and then purged in June. It resolves
to no photo; it exists so that the file still sitting on the phone isn't re-uploaded on
the next sync. Its `PATH` and `STEM` pointers were removed at purge, because a path is
a reusable name while a hash is content identity.

It has blocked three re-uploads, most recently on 19 August, all from the home server —
which still holds the file, so the trash UI is telling the user to delete it there too.
`expiresAt` is 365 days past that *last attempt*, not past `purgedAt`: each blocked
attempt pushes the TTL out, so the tombstone lives exactly as long as something keeps
offering the file back.

The two `IMG_8123` path pointers resolving to one `photoId` *is* the grouping, viewed
from the other end.

## User and owner items

The identity indirection, at the scale it actually runs at today: one user, one
library, two sign-in methods pointing at the same person.

```text
pk                                    sk            attributes
O#01J7XQP4M2N8VBKD3RTYFW9GHC          #SETTINGS     ownerId      01J7XQP4M2N8VBKD3RT…
                                                    displayName  "Home photos"
                                                    homeTz       Europe/Paris
                                                    stripLocationOnUpload true   ← A10
                                                    encHashSecret   <b64>
                                                    hashSecretKeyId mk-3
                                                    masterKeyVerSeq 3
                                                    rotatedAt    2026-03-14T08:02:11.000Z
                                                    createdAt    2026-08-08T09:12:00.000Z

U#01J7XRB6K3PQ8WNVD2MTYX4HFG          #PROFILE      userId       01J7XRB6K3PQ8WNVD2M…
                                                    email        …
                                                    displayName  "Sam"
                                                    createdAt    2026-08-08T09:12:00.000Z

U#01J7XRB6K3PQ8WNVD2MTYX4HFG          M#01J7XQP4M2N8VBKD3RTYFW9GHC
                                                    role         owner

IDP#cognito#a7f3e19c-4b82-4d6e-…      #PTR          userId       01J7XRB6K3PQ8WNVD2M…
IDP#google#116384927461028374651      #PTR          userId       01J7XRB6K3PQ8WNVD2M…

REGISTRY#OWNERS                       O#01J7XQP4M2N8VBKD3RTYFW9GHC
                                                    ownerId      01J7XQP4M2N8VBKD3RT…
                                                    createdAt    2026-08-08T09:12:00.000Z
```

Both `IDP` pointers resolve to one `userId`, which is the whole reason for the
indirection: adding Google alongside Cognito was one `PutItem`, not a migration. Note
`homeTz` is `Europe/Paris` rather than `+60` — offset rung 6 resolves it against each
photo's local date, so summer photos get `+120` and winter ones `+60`.

The `REGISTRY#OWNERS` row is written once, alongside `#SETTINGS`, at bootstrap. With
one owner it's a one-row partition; it exists so the purge sweep (pattern 13) can
`Query` every owner in the deployment without a table `Scan`.

## Owner-level items

```text
pk                        sk                              attributes
O#01J7X…#DEVICES          D#canon|eos r5|042024001234     label       "Canon R5"
                                                          tzOffsetMin 540
                                                          firstSeenAt 2026-03-02T…
                                                          photoCount  4821
O#01J7X…#DEVICES          D#google|pixel 9|-              label       "Pixel 9"
                                                          tzOffsetMin (unset)
                                                          photoCount  11204
O#01J7X…#DEVICES          D#nikon|d750|3021447            label       "Nikon D750"
                                                          tzOffsetMin 60
                                                          photoCount  392

O#01J7X…#KEYS             W#01K5A2P4XNVBQ7MK3NTXWD9HF2    kind        device
                                                          label       "Pixel 9"
                                                          wrapAlg     ECDH-ES+AES-KW
                                                          epk         <b64>
                                                          masterKeyVer mk-3
                                                          rotatedAt    2026-03-14T08:…
O#01J7X…#KEYS             W#01K5A2P4XNWD3KQB8NMXVTRH5Y    kind        passkey
                                                          label       "Firefox / desktop"
                                                          credentialId <b64>
                                                          prfSalt      <b64>
O#01J7X…#KEYS             W#01K5A2P4XNXM9BVQ2KTNWRDH4G    kind        recovery
                                                          kdfSalt      <b64>
                                                          kdfParams    argon2id m=64MiB
                                                                       t=3 p=1
```

Note the Pixel 9 has no `tzOffsetMin` — it writes `OffsetTimeOriginal`, so it never
needs rung 5. The D750 does need one.

All three `W#` items carry `masterKeyVer mk-3`, abbreviated away on the last two. That
is an invariant, not a coincidence: every surviving wrapping is rewritten to the new
version as part of a rotation, so a live wrapping on an older version means a rotation
that never finished. `masterKeyVerSeq 3` on `#SETTINGS` is the allocator that produced
it — three versions minted over this library's life, the third current.

## timeline_gsi

Every `#META` item, one row each, no renditions, no facets, no pointers. Queried
descending, this is the infinite scroll. Each row carries the projection
`[thumbs, preview, place, encDek, encKeyId, width, height, mime, tzOffsetMin, status]`. Of
the thirteen assets, only A8's row has a `preview` to project. A1, A3, A8, A11, A12 and
A13 have a `place`; A8's has no locality and A11's no region. `facet_gsi`, which projects the same list minus `preview` and
`place`, is covered below.

```text
timelinePk                    timelineSk                                          asset
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-09-05T08:41:17.000Z#01K5A2R3VN8QXK2MD7HTB4YWPC  A12
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-08-20T10:12:03.000Z#01K5A2R6KD9TWB3XQM5HNV7RFA  A13
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-08-02T16:05:33.000Z#01K5A2QYN4WRB8VXK3TDMQ7HFC  A10
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-07-16T04:15:33.000Z#01K5A2QPF9XT2HMB5RKWNVQ3YD  A8
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-07-15T11:03:12.000Z#01K5A2QMD3ZQ8WKN6BVYTX4HRP  A7
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-07-15T11:03:12.000Z#01K5A2QKB8YM5RVT7NQXHD2WFG  A6
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-07-14T10:05:41.000Z#01K5A2QDM4TZB6QNH9FKW3PXR2  A3
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-07-14T09:22:05.000Z#01K5A2Q8ZCV1D9KXM3BQNR7T2F  A1
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-07-13T16:48:20.000Z#01K5A2QB3HN7WYP2GKD4RVXM8C  A2
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2026-06-21T14:30:00.000Z#01K5A2QH2WPB9NXK4TDMR6YFV3  A5
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2025-12-03T14:12:40.000Z#01K5A2QZT6HM3XKD8VBQNW4RFY  A11
O#01J7XQP4M2N8VBKD3RTYFW9GHC  2011-03-02T19:44:10.000Z#01K5A2QF7NKD3VYB8MQXTG5HW9  A4
```

Twelve rows for **thirteen** assets, from fifteen files. A2 and A3 each contribute two files
and one row; A9 contributes none, because its `timelinePk` points at a different partition
of this same index:

```text
timelinePk                          timelineSk                                    asset
O#01J7XQP4M2N8VBKD3RTYFW9GHC#TRASH  2026-08-06T20:14:52.000Z#01K5A2QRG2WBK4XN…    A9
```

Query 3 ("July 2026") is the same timeline query with
`BETWEEN 2026-07-01… AND 2026-08-01…`, which takes the top six. A9 doesn't appear even
though it was taken on 14 July, because the range condition only ever runs against the
live partition.

## Histogram items (pattern 15)

The `O#<ownerId>#HIST` partition, maintained by the same transactions that write the
`timelinePk`/`timelineSk` above. Twelve live assets, nine days:

```text
pk                                 sk              attributes
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  #META           version 12  total 12
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  D#2011-03-02    n 1          A4
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  D#2025-12-03    n 1          A11
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  D#2026-06-21    n 1          A5
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  D#2026-07-14    n 3          A1, A2, A3
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  D#2026-07-15    n 2          A6, A7
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  D#2026-07-16    n 1          A8
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  D#2026-08-02    n 1          A10
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  D#2026-08-20    n 1          A13
O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST  D#2026-09-05    n 1          A12
```

**A2 is the row worth staring at.** Its `timelineSk` starts `2026-07-13`, but its
histogram day is `2026-07-14`: `takenAt` is `16:48:20Z` and `tzOffsetMin` is 540, so
locally it is `01:48` on the 14th. The index sorts by UTC and the histogram counts by
the photo's own offset, and for A2 those disagree — which is precisely why the
histogram cannot be derived by truncating `timelineSk`, and why the client's date
headers (which use the same offset rule) show A2 under 14 July alongside A1 and A3.

**A9 is absent.** It was counted when created and decremented when trashed, in the
same transaction that moved it to the `#TRASH` partition of `timeline_gsi`. `version`
is 12 rather than 14 only because this sample is written as its end state; a real
partition that had created and then trashed A9 would read `version 14, total 12`.

## Place vocabulary items (pattern 16)

The `O#<ownerId>#PLACES` partition, maintained by the same transactions as the histogram
above. Six live located assets: A1 and A3 in Kyoto, A8 in Hokkaido, A11 in Stanley,
A12 near Argentière, A13 by the Lac de la Muzelle. `rn` abbreviates
`regionName Auvergne-Rhône-Alpes`.

```text
pk                                   sk             attributes
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  #META          version 6   total 6
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  C#FK           n 1                              A11
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  C#FR           n 2                              A12, A13
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  C#JP           n 3                              A1, A3, A8
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  L#1857910      name Kyoto   regionName Kyoto
                                                    cc JP        n 2                 A1, A3
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  L#3426691      name Stanley
                                                    cc FK        n 1                 A11
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  L#n200202      name Argentière   kind sub   within Chamonix-Mont-Blanc
                                                    rn   cc FR   n 1                 A12
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  L#n300303      name Le Planet   kind spot   within Chamonix-Mont-Blanc
                                                    rn   cc FR   n 1                 A12
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  L#r100101      name Chamonix-Mont-Blanc   kind locality
                                                    rn   cc FR   n 1                 A12
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  L#r400404      name Réserve naturelle des Aiguilles Rouges
                                                    kind area   rn   cc FR   n 1     A12
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  L#r500505      name Les Deux Alpes   kind locality
                                                    rn   cc FR   n 1                 A13
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  L#r600606      name Parc national des Écrins (cœur)
                                                    kind area   rn   cc FR   n 1     A13
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  L#r700707      name Lac de la Muzelle   kind feature   within Les Deux Alpes
                                                    rn   cc FR   n 1                 A13
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  R#FR.84        name Auvergne-Rhône-Alpes
                                                    cc FR   n 2                      A12, A13
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  R#JP.12        name Hokkaido   cc JP   n 1      A8
O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES  R#JP.22        name Kyoto      cc JP   n 2      A1, A3
```

**A9 is absent, though it was taken in Kyoto.** It was counted when created and
decremented when trashed, in the same transaction that removed its facet keys. Kyoto's `n`
is 2, not 3. As with the histogram, `version` is shown as the end state.

**`L#3426691` has no `regionName`**, and there is no `R#FK…` row: Stanley has no region,
so A11 counts towards `C#FK` and its town only. The attribute is absent rather than an
empty string, and `GET /places` likewise leaves `regionName` out of that locality.

**GeoNames and OSM ids share the `L#` space.** `L#1857910` (Kyoto, from the gazetteer)
and `L#r100101` (Chamonix-Mont-Blanc, from a pack) are both localities; the type letter keeps the
two id spaces apart. The Kyoto and Stanley rows have no `kind`: they predate packs, and an
absent `kind` means `locality`. Once A1/A3/A11 are re-geocoded under the pack set their
rows gain `kind locality` (no pack covers Japan or the Falklands, so the ids stay
GeoNames ones).

**`within` is only on `sub`, `spot` and `feature` rows.** A park can span several
communes, so an `area` row names none. A12 counts towards five `L#` rows, and each of
those rows is one search suggestion.

**A6, A7 and A10 are absent for different reasons.** A6 and A7 have coordinates, but in
`exifEnc`, which this partition never sees, and no place to count. A10 has no location at
all. Nothing about A6/A7's position is readable here or anywhere else on the server.

## Note search items (pattern 17)

The `O#<ownerId>#NOTES` partition: one row per *live* photo with a note. A1 and A4 have
one; A9's note is still on its `#META`, but its row was deleted when it was trashed.

```text
pk                                  sk                            attributes
O#01J7XQP4M2N8VBKD3RTYFW9GHC#NOTES  #META                         version 5   total 2
O#01J7XQP4M2N8VBKD3RTYFW9GHC#NOTES  N#01K5A2Q8ZCV1D9KXM3BQNR7T2F  noteEnc <b64>   noteIv <b64>    A1
                                                                  encDek <b64>    encKeyId mk-3
                                                                  takenAt 2026-07-14T09:22:05.000Z
                                                                  tzOffsetMin 540
O#01J7XQP4M2N8VBKD3RTYFW9GHC#NOTES  N#01K5A2QF7NKD3VYB8MQXTG5HW9  noteEnc <b64>   noteIv <b64>    A4
                                                                  encDek <b64>    encKeyId mk-3
                                                                  takenAt 2011-03-02T19:44:10.000Z
                                                                  tzOffsetMin 0
```

**`version` is 5**: A1's note written and edited (2), A4's written (1), A9's written (1),
and A9 trashed, which deleted its row (1). `total` is 2, live noted photos.

**`noteEnc` here is the same ciphertext as on `#META`**, copied in the same transaction,
not re-encrypted. `noteIv` is the same too, so the copy decrypts with the same AAD,
`archivist:1:<photoId>:n`.

**Nothing in this partition is readable by the server** except which photos have a
note, their dates, and the notes' lengths to 32 bytes.

## facet_gsi

A slice, showing four different facet types sharing one index:

```text
facetPk                                         facetSk                       asset
O#01J7X…#F#LABEL#temple                         2026-07-14T09:22:05.000Z#01K5…  A1
O#01J7X…#F#LABEL#temple                         2026-07-13T16:48:20.000Z#01K5…  A2

O#01J7X…#F#REND#raw                             2026-07-13T16:48:20.000Z#01K5…  A2

O#01J7X…#F#DEVICE#canon|eos r5|042024001234     2026-07-13T16:48:20.000Z#01K5…  A2

O#01J7X…#F#CAMERA#Google Pixel 9                2026-07-16T04:15:33.000Z#01K5…  A8
O#01J7X…#F#CAMERA#Google Pixel 9                2026-07-14T10:05:41.000Z#01K5…  A3
O#01J7X…#F#CAMERA#Google Pixel 9                2026-07-14T09:22:05.000Z#01K5…  A1

O#01J7X…#F#PLACE#1857910                        2026-07-14T10:05:41.000Z#01K5…  A3
O#01J7X…#F#PLACE#1857910                        2026-07-14T09:22:05.000Z#01K5…  A1

O#01J7X…#F#COUNTRY#JP                           2026-07-16T04:15:33.000Z#01K5…  A8
O#01J7X…#F#COUNTRY#JP                           2026-07-14T10:05:41.000Z#01K5…  A3
O#01J7X…#F#COUNTRY#JP                           2026-07-14T09:22:05.000Z#01K5…  A1
```

Same sort key shape as timeline_gsi, which is why "temples, newest first" and "temples in July"
are one query with a different `BETWEEN`.

## What to check while reading

1. **Fifteen files, thirteen assets, twelve timeline rows.** A2 and A3 each contribute two
   files and one row; A9 is trashed and contributes none. Nothing filters either case
   out — renditions never get timeline_gsi keys, and A9's point at a different partition.
2. **A6 and A7 share a timestamp to the millisecond.** Only the ULID suffix separates
   them, which is the whole reason `timelineSk` isn't just `takenAt`.
3. **A4 sits in 2011.** The design can't do better without lying, and `takenAtSrc` is
   how the UI knows to say so.
4. **Five different `tzSrc` values across A1, A2, A4, A5 and A10**, each resolved from a
   different rung, with A2's coming from a device config item that A1's device doesn't
   need, and A10's landing on the owner-default rung specifically *because*
   `stripLocationOnUpload` made the GPS-delta rung above it unreachable.
5. **Facet items are self-sufficient.** Each carries `thumbs`, `encDek` and dimensions,
   so a facet query paints a grid with no second read.
6. **`path` appears in exactly two places**: `R#` items and pointer items. Not on
   `#META`, not in facets, not in either GSI — which is what makes renaming cheap.
7. **Location is split by precision.** A1, A3, A6, A7, A8, A11, A12 and A13 all carry
   coordinates, but only inside `exifEnc`. What's readable is the place: a town for
   A1/A3, a region for A8, a town with no region for A11, a commune down to a hamlet for
   A12, a commune, park and lake for A13, nothing for A6/A7 at sea. A10, stripped, has
   neither. Place keys are ids, so the town and the region both called "Kyoto" never
   collide, and nor do a GeoNames id and an OSM one.
8. **Notes are in two places, and only one is searched.** A1, A4 and A9 have `noteEnc`
   on `#META`; only A1 and A4 have an `N#` row. A9's trash removed the row and kept the
   note, so a restore puts the row back from `#META` without the client re-sending it.
9. **Nothing in the media partitions references a `userId`.** Media hangs off
   `ownerId`; users reach it through a membership item. That's what would let a second
   person be added without touching a single photo row.

## Queries

Every access pattern from `design.md` as a real call, against the rows above. Owner is
abbreviated `01J7X…` for width; substitute the full ULID.

### The timeline (patterns 2, 3)

The one that runs constantly. Note `ScanIndexForward: false` for newest-first, and that
timeline_gsi's `INCLUDE` projection is what makes this a single round-trip.

```js
{
  TableName: "archivist-media",
  IndexName: "timeline_gsi",
  KeyConditionExpression: "timelinePk = :o",
  ExpressionAttributeValues: { ":o": "O#01J7X…" },
  ScanIndexForward: false,
  Limit: 50
}
// → A12, A13, A10, A8, A7, A6, A3, A1, A2, A5, A11, A4 — twelve assets, never a rendition
```

Next page: pass back the previous response's `LastEvaluatedKey` verbatim.

```js
{
  …,
  ExclusiveStartKey: {
    timelinePk: "O#01J7X…",
    timelineSk: "2026-07-14T09:22:05.000Z#01K5A2Q8ZCV1D9KXM3BQNR7T2F",
    pk:     "O#01J7X…#M#01K5A2Q8ZCV1D9KXM3BQNR7T2F",
    sk:     "#META"
  }
}
```

A GSI cursor carries **four** attributes — both index keys *and* both table keys. Easy
to get wrong by storing only the index half. This is also why the cursor is base64'd
opaquely for clients: it exposes key structure that the sharding escape hatch would
change.

July 2026 only (pattern 3) is the same query with a range condition:

```js
{
  IndexName: "timeline_gsi",
  KeyConditionExpression: "timelinePk = :o AND timelineSk BETWEEN :from AND :to",
  ExpressionAttributeValues: {
    ":o":    "O#01J7X…",
    ":from": "2026-07-01T00:00:00.000Z",
    ":to":   "2026-08-01T00:00:00.000Z"
  },
  ScanIndexForward: false
}
// → A8, A7, A6, A3, A1, A2 — the top six; A5 (June), A11 (2025) and A4 (2011) fall outside
```

Because the sort key is `<takenAt>#<photoId>`, `:to` needs no `#` suffix — every real
key at that instant sorts after the bare timestamp.

### The page immediately newer than a cached one (pattern 3b)

A client whose cache starts at A5 (21 June) wants the photos just *newer* than it, nearest
first. The same range query with `ScanIndexForward: true` — the newest-first form would
return A10/A8/A7 (the top of the range) instead of A1/A2, which are the ones actually
adjacent to what's cached.

```js
{
  IndexName: "timeline_gsi",
  KeyConditionExpression: "timelinePk = :o AND timelineSk BETWEEN :from AND :to",
  ExpressionAttributeValues: {
    ":o":    "O#01J7X…",
    ":from": "2026-06-21T14:30:00.000Z",
    ":to":   "9999-12-31T23:59:59.999Z"
  },
  ScanIndexForward: true,
  Limit: 3
}
// → A5, A2, A1 — A5 first because :from is inclusive of the anchor itself
```

The anchor coming back as the first row is deliberate: it's what tells the client
"nothing newer exists" (a page containing only the anchor) apart from "here are three
newer ones", without a second query.

### Timeline bounds (pattern 14)

The fast-scroll range: two `Limit: 1` queries against the same rows, one ascending, one
descending — no `BETWEEN`, no cursor.

```js
{
  IndexName: "timeline_gsi",
  KeyConditionExpression: "timelinePk = :o",
  ExpressionAttributeValues: { ":o": "O#01J7X…" },
  ScanIndexForward: true,
  Limit: 1
}
// → A4, timelineSk "2011-03-02T19:44:10.000Z#01K5A2QF7NKD3VYB8MQXTG5HW9" → oldest 2011-03-02T19:44:10.000Z
```

```js
{
  IndexName: "timeline_gsi",
  KeyConditionExpression: "timelinePk = :o",
  ExpressionAttributeValues: { ":o": "O#01J7X…" },
  ScanIndexForward: false,
  Limit: 1
}
// → A12, timelineSk "2026-09-05T08:41:17.000Z#01K5A2R3VN8QXK2MD7HTB4YWPC" → newest 2026-09-05T08:41:17.000Z
```

The trash partition (A9) is a different `timelinePk` and never enters into this —
the fast-scroll range only ever covers what's actually visible in the timeline.

### Per-day histogram (pattern 15)

```
Query
  TableName            archivist-media
  KeyConditionExpression  pk = :pk
  :pk                  O#01J7XQP4M2N8VBKD3RTYFW9GHC#HIST
```

Returns the ten items above — `#META` first, because `#` sorts before `D`, so a
single forward query hands back the version before the days it describes. The handler
turns them into:

```json
{ "version": 12, "total": 12,
  "days": { "2011-03-02": 1, "2025-12-03": 1, "2026-06-21": 1, "2026-07-14": 3,
            "2026-07-15": 2, "2026-07-16": 1, "2026-08-02": 1, "2026-08-20": 1,
            "2026-09-05": 1 } }
```

served with `ETag: "tl-12"`. A client that already holds `"tl-12"` sends it back as
`If-None-Match` and gets a bodiless 304 — for which the handler reads only the `#META`
item, never the day rows. `GET /photos/bounds` shares the same ETag: both answers are
functions of which photos are live, which is what `version` counts changes to.

### Facets (patterns 4, 5, 7, 8)

All four are one query shape with a different partition key.

```js
{
  IndexName: "facet_gsi",
  KeyConditionExpression: "facetPk = :f",
  ExpressionAttributeValues: { ":f": "O#01J7X…#F#LABEL#temple" },
  ScanIndexForward: false
}
// → A1, A2
```

```js
":f": "O#01J7X…#F#REND#raw"                          // → A2         (pattern 8)
":f": "O#01J7X…#F#CAMERA#Google Pixel 9"             // → A8, A3, A1 (pattern 5)
":f": "O#01J7X…#F#DEVICE#canon|eos r5|042024001234"  // → A2         (pattern 7)
```

And a facet restricted to a date range needs nothing new, because facet_gsi sorts by the
same key as timeline_gsi:

```js
{
  IndexName: "facet_gsi",
  KeyConditionExpression: "facetPk = :f AND facetSk BETWEEN :from AND :to",
  ExpressionAttributeValues: {
    ":f":    "O#01J7X…#F#CAMERA#Google Pixel 9",
    ":from": "2026-07-15T00:00:00.000Z",
    ":to":   "2026-07-17T00:00:00.000Z"
  },
  ScanIndexForward: false
}
// → A8 only
```

### Place search (patterns 16, 4c)

Two steps. First, fetch the vocabulary: one query on the `#PLACES` partition, ETag'd by
`version` exactly like the histogram, so it's a 304 almost every time.

```js
{
  TableName: "archivist-media",
  KeyConditionExpression: "pk = :pk",
  ExpressionAttributeValues: { ":pk": "O#01J7XQP4M2N8VBKD3RTYFW9GHC#PLACES" }
}
// → #META, C#FK, C#FR, C#JP, L#1857910, L#3426691, L#n200202, L#n300303,
//   L#r100101, L#r400404, L#r500505, L#r600606, L#r700707,
//   R#FR.84, R#JP.12, R#JP.22 (zero-count rows filtered out)
```

The client folds the query and every name (NFKD, strip accents, lowercase): `kyo` →
`kyo`; `Kyoto` → `kyoto`. It then matches on substrings, including each `cc` rendered as
a country name in the viewer's locale. `kyo` returns two suggestions: "Kyoto · Japan · 2"
(the town) and "Kyoto (region) · Japan · 2". `hok` returns "Hokkaido (region) · Japan · 1".
`japon` under a French locale returns "Japon · 3". `stan` returns "Stanley · Falkland
Islands · 1": the `L#3426691` row has no `regionName`, so the suggestion names only the
town and the country. `argen` returns "Argentière, Chamonix-Mont-Blanc · France · 1", with `within`
naming the commune. `ecrins` returns the park row, "Parc national des Écrins
(cœur) · France · 1", with no `within`.

Second, the chosen suggestion is an ordinary facet query:

```js
{
  IndexName: "facet_gsi",
  KeyConditionExpression: "facetPk = :f",
  ExpressionAttributeValues: { ":f": "O#01J7X…#F#PLACE#1857910" },
  ScanIndexForward: false
}
// → A3, A1        (A9 was taken here too, but is trashed and has no facetPk)
```

```js
":f": "O#01J7X…#F#REGION#JP.12"   // → A8
":f": "O#01J7X…#F#COUNTRY#JP"     // → A8, A3, A1
":f": "O#01J7X…#F#PLACE#3426691"  // → A11, with no region to query it under
":f": "O#01J7X…#F#COUNTRY#FK"     // → A11
":f": "O#01J7X…#F#PLACE#n200202"  // → A12, found by its suburb
":f": "O#01J7X…#F#PLACE#r600606"     // → A13, found by its national park
":f": "O#01J7X…#F#REGION#FR.84"       // → A12, A13
```

### Note search (patterns 17, 1e)

Three steps, and only the last one depends on the query. First, fetch the notes: one
query on the `#NOTES` partition, ETag'd by `version` like the place vocabulary.

```js
{
  TableName: "archivist-media",
  KeyConditionExpression: "pk = :pk",
  ExpressionAttributeValues: { ":pk": "O#01J7XQP4M2N8VBKD3RTYFW9GHC#NOTES" }
}
// → #META, N#01K5A2Q8ZCV1…(A1), N#01K5A2QF7NKD…(A4)
```

Second, on the device: unwrap each row's `encDek`, decrypt `noteEnc` with AAD
`archivist:1:<photoId>:n`, strip the padding, and fold (NFKD, strip accents,
lowercase). A4's note becomes `cousins' wedding, eglise saint-etienne, june 1998`. Then
each whitespace-separated query token must be a substring:

* `inari` → A1. `INARI` → A1, the query is folded too.
* `etienne` → A4, though the note says `Étienne`.
* `1998` → A4, the photo the timeline files under 2011.
* `dawn` → A1 only. A9's note also says "dawn", but A9 has no row.
* `dawn inari` → A1: both tokens are in its note, in any order.
* `dawn 1998` → nothing: no one note has both.

Third, the matches, newest `takenAt` first, are fetched for the grid, up to 100 per call:

```js
{
  RequestItems: {
    "archivist-media": {
      Keys: [
        { pk: "O#01J7X…#M#01K5A2Q8ZCV1D9KXM3BQNR7T2F", sk: "#META" },   // A1
        { pk: "O#01J7X…#M#01K5A2QF7NKD3VYB8MQXTG5HW9", sk: "#META" }    // A4
      ],
      ProjectionExpression: "photoId, takenAt, thumbs, preview, place, encDek, encKeyId, width, height, mime, tzOffsetMin, status, deletedAt"
    }
  }
}
// → A1, A4. A photo trashed since the client's copy was fetched comes back with
//   deletedAt and is reported in `missing`, not shown.
```

### One photo (patterns 1, 1b, 1c)

Everything about an asset — metadata, renditions and facets — in one read:

```js
{
  TableName: "archivist-media",
  KeyConditionExpression: "pk = :p",
  ExpressionAttributeValues: { ":p": "O#01J7X…#M#01K5A2QB3HN7WYP2GKD4RVXM8C" }
}
// → #META, R#…(cr3), R#…(jpg), and A2's ~20 facet items
```

Just the renditions, for a detail view offering "download RAW":

```js
{
  KeyConditionExpression: "pk = :p AND begins_with(sk, :r)",
  ExpressionAttributeValues: { ":p": "O#01J7X…#M#01K5A2QB3H…", ":r": "R#" }
}
// → the two R# items, nothing else
```

Sort-key prefixes are why `#META` starts with `#`: it sorts before `F#` and `R#`, so a
forward query always returns metadata first.

By path (pattern 1b) is two reads, pointer then item:

```js
// 1
{ TableName: "archivist-media",
  Key: { pk: "O#01J7X…#PATH#2026/07-japan/IMG_8123.CR3", sk: "#PTR" },
  ConsistentRead: true }
// → { photoId: "01K5A2QB3H…", renditionId: "01K5A2QB3H…" }

// 2
{ TableName: "archivist-media",
  Key: { pk: "O#01J7X…#M#01K5A2QB3H…", sk: "#META" },
  ProjectionExpression: "photoId, stem, takenAt, thumbs, #st",
  ExpressionAttributeNames: { "#st": "status" } }
```

`status` is a DynamoDB reserved word, as are `path`, `role`, `bytes` and `size` — all of
which appear in this schema, so projections touching them need
`ExpressionAttributeNames`.

Pattern 1b' (`GET /photos/by-path`, api.md) is just the first of those two reads —
callers that want detail make their own separate call to `GET /photos/{photoId}`
(pattern 1c) rather than the server doing a second, lean-projection read on their
behalf. Same pointer item, same key, no `ConditionExpression`/write involved:

```js
{ TableName: "archivist-media",
  Key: { pk: "O#01J7X…#PATH#2026/07-japan/IMG_8123.CR3", sk: "#PTR" },
  ConsistentRead: true }
// → { photoId: "01K5A2QB3H…", renditionId: "01K5A2QB3H…" }
```

### Identity and settings (patterns 6, 9, 10)

```js
// login: JWT sub → user
{ Key: { pk: "IDP#cognito#a7f3e19c-4b82-4d6e-…", sk: "#PTR" }, ConsistentRead: true }
// → userId 01J7XRB6K3…

// which libraries can they see
{ KeyConditionExpression: "pk = :u AND begins_with(sk, :m)",
  ExpressionAttributeValues: { ":u": "U#01J7XRB6K3…", ":m": "M#" } }
// → one membership, role owner, ownerId 01J7XQP4M2…

// the settings screen's device list
{ KeyConditionExpression: "pk = :d",
  ExpressionAttributeValues: { ":d": "O#01J7X…#DEVICES" } }
// → Canon R5, Pixel 9, Nikon D750

// ingest resolving one device's default offset
{ Key: { pk: "O#01J7X…#DEVICES", sk: "D#canon|eos r5|042024001234" } }
// → tzOffsetMin 540

// the purge sweep's first step: every owner in the deployment (pattern 13)
{ KeyConditionExpression: "pk = :r",
  ExpressionAttributeValues: { ":r": "REGISTRY#OWNERS" } }
// → one row today: ownerId 01J7XQP4M2…
```

### Trash (patterns 11, 12)

Same index, same query shape, different partition:

```js
{
  IndexName: "timeline_gsi",
  KeyConditionExpression: "timelinePk = :t",
  ExpressionAttributeValues: { ":t": "O#01J7X…#TRASH" },
  ScanIndexForward: false
}
// → A9, most recently deleted first
```

The purge sweep is that query with an upper bound, so it returns exactly what's due:

```js
{
  IndexName: "timeline_gsi",
  KeyConditionExpression: "timelinePk = :t AND timelineSk < :cutoff",
  ExpressionAttributeValues: {
    ":t":      "O#01J7X…#TRASH",
    ":cutoff": "2026-07-07T00:00:00.000Z"   // now − trashRetentionDays
  }
}
// → nothing yet; A9 becomes due on 2026-09-05
```

Trashing an asset, which is what removes it from the timeline:

```js
// #META — move it between partitions of timeline_gsi
{
  UpdateExpression: `SET timelinePk = :trash, timelineSk = :dsk,
                         deletedAt = :now, deletedBy = :dev`,
  ConditionExpression: "attribute_not_exists(deletedAt)",
  ExpressionAttributeValues: {
    ":trash": "O#01J7X…#TRASH",
    ":dsk":   "2026-08-06T20:14:52.000Z#01K5A2QRG2WBK4XN7QTMVD3HRY",
    ":now":   "2026-08-06T20:14:52.000Z",
    ":dev":   "Pixel 9"
  }
}

// each F# item — drop out of facet_gsi entirely
{ UpdateExpression: "REMOVE facetPk, facetSk" }
```

The `ConditionExpression` makes a double-delete a no-op rather than something that
overwrites the original `deletedAt` and quietly extends the retention window.

Restore is the inverse, and needs no stored state beyond `takenAt`:

```js
{
  UpdateExpression: `SET timelinePk = :live, timelineSk = :tsk
                     REMOVE deletedAt, deletedBy`,
  ExpressionAttributeValues: {
    ":live": "O#01J7X…",
    ":tsk":  "2026-07-14T12:40:18.000Z#01K5A2QRG2WBK4XN7QTMVD3HRY"
  }
}
```

### Writes

Ingest is covered in `design.md` under "Writing them". The dedup check that precedes
it, though, has three outcomes rather than two:

```js
{ Key: { pk: "O#01J7X…#HASH#hmac-sha256:e5a90271…", sk: "#PTR" }, ConsistentRead: true }
```

| Result | Meaning | Action |
| --- | --- | --- |
| no item | new bytes | ingest normally |
| `kind: live` | already held | skip, idempotent re-import |
| `kind: purged` | deliberately deleted | skip, record the attempt, unless `reAddDeleted` |

The third row is what stops a phone re-uploading a photo the user deleted from the
archive but kept on the device. Without it the file returns on the first sync after the
trash purges.

Rows 2 and 3 both **record the attempt** on the pointer — `blockedAttempts`,
`lastAttemptAt`, `lastAttemptBy` — and row 3 additionally pushes the tombstone's TTL
out. Refusing the upload is silent on the wire; the attempt itself is not, because the
user is the only one who can delete the source file.

The others:

**Rename one file** — three items, atomic, no S3 traffic:

```js
TransactWriteItems: [
  { Delete: { Key: { pk: "O#01J7X…#PATH#2026/07-japan/IMG_8123.CR3", sk: "#PTR" } } },
  { Put:    { Item: { pk: "O#01J7X…#PATH#2026/07-japan/kyoto-01.CR3", sk: "#PTR", … },
              ConditionExpression: "attribute_not_exists(pk)" } },
  { Update: { Key: { pk: "O#01J7X…#M#01K5A2QB3H…", sk: "R#01K5A2QB3HQ8VM…" },
              UpdateExpression: "SET #p = :new",
              ExpressionAttributeNames: { "#p": "path" } } }
]
```

Twenty facet items, both GSIs and every thumbnail are untouched.

**Delete an asset** — query the partition, derive the pointers from what comes back,
batch-delete both:

```js
// 1. Query pk = O#01J7X…#M#01K5A2QB3H…   → #META + 2 R# + ~20 F#
// 2. BatchWriteItem deletes:
//      those ~23 items
//      O#01J7X…#STEM#<#META.stem>
//      O#01J7X…#PATH#<path>  ×2      from the R# items
// 3. and converts, rather than deletes:
//      O#01J7X…#HASH#<hash>  ×2      → kind: purged, drop photoId/renditionId
```

No secondary index is needed to find the pointers — every one is reconstructible from
the partition's own contents.

### What you cannot do

**Intersect two facets.** "Temples shot on the R5" is not a query. Run the more
selective side and filter:

```js
// F#REND#raw → 1 asset;  F#LABEL#temple → 2 assets.  Query the former,
// then Query pk = <each result> with begins_with(sk, "F#LABEL#temple")
```

Fine at two facets and a few hundred candidates. If this becomes a normal user action
rather than an occasional one, it's the signal to add OpenSearch — not a third GSI.

**Search text, except place names.** Facet values are exact: `F#LABEL#temp` matches
nothing. Places are the one exception, because the `#PLACES` vocabulary partition exists
so the client can do substring matching on names (above). Labels have no equivalent yet.
Autocomplete over them would need its own vocabulary item, built the same way.

**Search near a point.** "Within 5 km of here" isn't possible. The server never sees
coordinates, and a place facet is a name, not a geometry.

**Sort by anything but time.** Both GSIs sort by `takenAt`. "Largest files first" or
"by camera then date" means a scan, or another index.

## Maintenance

This file is part of the design, not an illustration of it. It must be updated whenever
the data model in `design.md` changes — key structure, item types, attribute names, GSI
keys or projections — in the same change, not afterwards.

Keep the bias towards awkward cases. The value here is that A4 has no EXIF, A6 and A7
collide on `takenAt`, A2 carries two renditions and A9 is trashed; a sample of nine
straightforward photos would confirm nothing. When the design grows a new edge case,
give it an asset.

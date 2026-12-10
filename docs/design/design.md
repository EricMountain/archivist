# Design

Currently covers the data model, storage layout and the identity model. Ingest API and
CDN to follow.

**Archivist is self-hosted.** Every user runs this stack in their own AWS account under
their own domain; there is no shared service. Read `deployment.md` for what that means
for responsibility, versioning and distribution — several decisions below only make
sense in that light, particularly the single-tenant scaling assumptions.

Single DynamoDB table (`archivist-media`), on-demand billing, two GSIs.

**Naming convention:** every AWS resource is prefixed `archivist-`. Tables are
`archivist-<purpose>`, so if the single-table design is ever abandoned the
successors are `archivist-media`, `archivist-audit` and so on. Buckets add
the account ID for global uniqueness. Non-production environments insert the
environment name: `archivist-dev-media`.

`sample-data.md` holds a worked example of eight assets as real rows. **It is part of
this design and must be updated alongside any change here** — key structure, item
types, attribute names, GSI keys or projections. A stale sample is worse than none,
because it contradicts this document silently.

`crypto-format.md` is the wire format: exactly which bytes an encrypted object is made
of, how keys are wrapped, and the conformance vectors every client must pass. This
document decides *what* is encrypted and *why*; that one decides *how*, and **it wins
wherever the two describe bytes.**

## Decisions

* **Owner, user and identity are separate concepts**, 1:1 today. `ownerId` is the
  namespace for all media; external IdP subjects resolve to a `userId` through a
  pointer item, so the identity provider stays swappable.
* **Identity is an immutable ULID (`photoId`), not the path.** Paths are mutable
  attributes reached through a pointer item. Renames cost 3 writes instead of a
  partition rewrite.
* **A photo is an asset with one or more file renditions.** Files sharing a path stem
  (`IMG_4021.CR3` + `IMG_4021.JPG`) group into one asset with one timeline entry.
* **Deletion is soft**, for 30 days by default. Trashing rewrites `timelinePk` to a trash
  partition of the same index, so an asset is in the timeline or the trash, never both.
* **All timestamps are stored in UTC**, ISO-8601, fixed width, always `Z`-suffixed:
  `2026-07-14T09:22:05.000Z`. The local UTC offset is preserved alongside as
  `tzOffsetMin` so the UI can still render wall-clock time.
* **The UTC offset comes from a documented priority ladder**, with an explicit
  per-upload override at the top and a configurable per-device default in the middle.
  Whichever rung won is recorded in `tzSrc`.
* **Privacy perimeter: AWS may see metadata, not pixels.** Metadata is stored in
  DynamoDB in plaintext and is searchable server-side, which is what makes this whole
  schema viable. Image bytes are encrypted *client-side* before upload; S3 holds
  ciphertext only. See "Encryption" below for what this costs.
* **The raw EXIF blob is encrypted too**, because it carries precise GPS. Only derived,
  query-shaped metadata stays in the clear.
* **Approximate location is plaintext; precise location is not.** The client
  reverse-geocodes GPS **on the device**, at upload, against a bundled GeoNames gazetteer,
  and submits only the result: country, region and town, as `#META.place` plus `COUNTRY`/
  `REGION`/`PLACE` facets. Precise coordinates go into the encrypted EXIF blob and nowhere
  else. No coordinate is ever sent to a geocoding service. See "Location".
* **Notes are encrypted, and searched on the device.** A photo's free-text note is
  encrypted with the asset's DEK, like the EXIF blob. Search downloads the owner's notes
  (`O#<ownerId>#NOTES`), decrypts and matches them on the device, the way place search
  already matches place names. The server never reads a note. See "Notes".
* **A random master key, wrapped separately per enrolled device, plus a mandatory
  recovery code.** Every route to the master key is a wrapping, and at least two must
  exist at all times. Enrolment is not complete until the recovery code is confirmed.
* **Chunked encryption above a client-configured threshold**, default 32 MB. The chunk
  size used is recorded per object, so the policy can change without breaking old
  files.
* **Separate buckets for originals and derivatives.** Originals in Intelligent-Tiering,
  thumbnails in Standard at 256/1024/2048 longest edge. Buckets are recorded per object
  so the layout can change by background rewrite.

## Access patterns

| # | Query | Served by |
| --- | --- | --- |
| 1 | Get a photo by `photoId` | Base table, `GetItem` |
| 1b | Get a photo by full path | `PATH` pointer → `GetItem` (2 reads) |
| 1b' | Resolve a full path to a `photoId` only, no detail (`GET /photos/by-path`, api.md) — a caller wanting detail chains to pattern 1c itself | `PATH` pointer, one `GetItem` |
| 1c | Get a photo *and* its renditions *and* its facets | Base table, `Query` on PK |
| 1d | Find the asset owning a path stem, during ingest | `STEM` pointer, `GetItem` |
| 2 | List photos, newest first, by owner (paginated) | `timeline_gsi`, `ScanIndexForward=false` |
| 3 | List photos in a time range, by owner | `timeline_gsi`, SK `BETWEEN` |
| 3b | List photos in a time range oldest-first (a client loading the page immediately *newer* than its cache) | `timeline_gsi`, SK `BETWEEN`, `ScanIndexForward=true` |
| 4 | List photos containing a certain object, by owner | `facet_gsi` |
| 5 | List photos by camera / other EXIF attribute, by owner | `facet_gsi` |
| 4b/5b | Any of the above, restricted to a time range | `facet_gsi`, SK `BETWEEN` |
| 6 | List an owner's configured devices | Base table, `Query` on PK |
| 6b | Get one device's default offset | Base table, `GetItem` |
| 7 | List every photo from a given device (for retro-correction) | `facet_gsi`, `F#DEVICE#…` |
| 8 | List photos I hold a RAW for | `facet_gsi`, `F#REND#raw` |
| 9 | Resolve a login to a user | `IDP` pointer, `GetItem` |
| 10 | List the libraries a user can access | Base table, `Query` on `U#<userId>` |
| 11 | List the trash, most recently deleted first | `timeline_gsi`, `O#<owner>#TRASH` |
| 12 | Find assets whose retention has expired | `timeline_gsi`, trash partition, SK `<` cutoff |
| 13 | List every owner in the deployment (for the purge sweep) | `REGISTRY#OWNERS`, `Query` on PK |
| 14 | Oldest and newest `takenAt`, by owner (fast-scroll range) | `timeline_gsi`, `Limit 1`, `ScanIndexForward` true/false |
| 15 | Live photos per local day, by owner (scrollbar density) | `O#<ownerId>#HIST`, `Query` on PK |
| 16 | The owner's distinct places with live counts (place search vocabulary) | `O#<ownerId>#PLACES`, `Query` on PK |
| 4c | List photos in a country / region / town, by owner | `facet_gsi`, `F#COUNTRY#…` / `F#REGION#…` / `F#PLACE#…` |
| 17 | The owner's notes, one per live noted photo (note search) | `O#<ownerId>#NOTES`, `Query` on PK |
| 1e | Several photos by `photoId`, timeline-shaped (note search results) | Base table, `BatchGetItem` on `#META` |

Queries 4 and 5 collapse into one index: "contains a dog" and "shot on a Canon R5"
are both *facets* — a `(type, value)` pair attached to a photo. One index, one code
path, and new facet types (album, favourite, person) cost nothing to add later.

## Key encoding

Separator is `#`. No "unused character" hunt is needed, because of one rule:

> **The variable-length, user-controlled field always goes last in a composite key.**

Paths and facet values may contain `#` freely — they're the final segment, so parsing
is split-on-known-prefix, never split-on-all. The only hard constraint is that owner
IDs must not contain `#`, which is free since we mint them (ULID).

With ULID identity, every sort key is now **fixed width and immutable**:
`<24-char timestamp>#<26-char ULID>`. Parseable by offset, and unaffected by renames.

## Users and owners

Three concepts, deliberately kept apart even though today they're 1:1:

* **Owner** — the namespace that owns media. Every `pk` in this design starts with one.
  A library.
* **User** — a human principal who can authenticate. Has a profile, devices, keys.
* **Identity** — an external credential proving a user is who they claim (a Cognito
  `sub`, a Google `sub`). A user may accumulate several over time.

Collapsing these into one id would be tempting at this scale and expensive later:
adding a second sign-in method, migrating off an IdP, or letting two people share one
library each become a rewrite of every partition key. Keeping them separate costs one
indirection on login, resolved once per session.

`ownerId` and `userId` are both ULIDs, minted by us — never an IdP's subject, so the
identity provider stays swappable.

### Items

```text
pk  O#<ownerId>            sk  #SETTINGS       the library
pk  U#<userId>             sk  #PROFILE        the person
pk  U#<userId>             sk  M#<ownerId>     membership: role = owner|editor|viewer
pk  IDP#<issuer>#<subject> sk  #PTR            → userId
pk  REGISTRY#OWNERS        sk  O#<ownerId>     one row per owner — see below
```

```text
# O#<ownerId> / #SETTINGS
ownerId       01J7XQ…
displayName        "Home photos"
homeTz             Europe/Paris   # IANA zone, not an offset — see below
stripLocationOnUpload false       # default false — see "Stripping location on upload"
trashRetentionDays 30
tombstoneRetentionDays 365    # TTL on purge tombstones; refreshed by a blocked
                              # re-upload — see "Purge tombstones"
encHashSecret      <b64>          # the owner's hash secret, wrapped by the master
hashSecretKeyId    mk-3           # key. Written by the first client at enrolment;
                                  # absent until then. See "`contentHash` is HMAC'd"
masterKeyVerSeq    3              # allocator for master key versions — see below
rotatedAt          2026-03-14T08:02:11.000Z # when masterKeyVerSeq was last bumped;
                                  # set atomically alongside it, read back by
                                  # POST /keys so it never needs the client to
                                  # echo a value the server itself minted
createdAt          2026-08-08T09:12:00.000Z

# U#<userId> / #PROFILE
userId        01J7XR…
email         …                 # for notification only, never an identity key
displayName   "Sam"
createdAt     2026-08-08T09:12:00.000Z
```

The `IDP` pointer is the same conditional-write pattern as `STEM` and `PATH`: issuer
plus subject resolves to a `userId`, and the subject goes last so it may contain
anything. Adding Google alongside Cognito later is a second pointer to the same user,
not a migration.

Memberships are stored on the user (`U#<userId>` + `M#<ownerId>`), so "which libraries
can I see" is one `Query` at session start. If shared libraries ever happen, the
reverse direction — "who can see this library" — needs a mirrored item under
`O#<ownerId>#MEMBERS`; not worth writing until there's a second member.

### Owner registry

Every other partition in this design is reachable only if you already know its
`ownerId` — that's deliberate, it's what keeps most access patterns to a single
partition. One job breaks that assumption: the purge sweep (see "Purging") has to
visit *every* owner in the deployment on a schedule, not one named at request time.

`REGISTRY#OWNERS` is a single sparse partition holding one small item per owner
(`ownerId`, `createdAt`), written in the same transaction as user bootstrap. Listing
owners is then one `Query` against a fixed pk, never a table `Scan`. At the
single-tenant scale this design targets it's normally one row, but the sweep
shouldn't assume that — a shared instance, or an operator running several
households' worth of owners, still has to be swept correctly.

### `homeTz` is a zone, not an offset

Rung 6 of the offset ladder says "owner's default timezone", and it must resolve an
IANA zone against the photo's local date rather than storing a fixed number. A stored
`+60` would be wrong for half of every year in Paris. The photo's `tzOffsetMin` stays a
resolved integer — correct, since by then it refers to one instant — but the *default*
it falls back to cannot be.

### Authentication

Recommend a **Cognito user pool, passkey-first, with optional Google federation**. It
gives API Gateway a JWT authorizer with no custom code, and its refresh tokens are
long-lived enough to avoid re-prompting for sign-in every day without building session
management.

Authorisation is then: JWT → `IDP` pointer → `userId` → membership → the `ownerId`
allowed in the request path. Cache the first three per session; only the membership
check is per-request, and it's a key lookup.

**Auth and key custody stay separate**, which is worth being explicit about because
both now involve passkeys. Cognito proves *who you are* to the API. The WebAuthn PRF
ceremony from "Key custody" produces *key material* the server must never see. They are
orthogonal, and combining them is likely impossible anyway: when Cognito performs the
WebAuthn assertion it isn't obliged to hand your app the PRF output. Assume a separate,
app-controlled credential for PRF, and a cold start on a new browser costs two
ceremonies. Every later visit is silent, courtesy of the non-extractable IndexedDB key.

### Sharing is not free

The schema would support a shared library — memberships already model it. Encryption is
the real obstacle: a second user needs the master key, and today `O#<ownerId>#KEYS`
holds wrappings for one person's devices.

Two shapes, if it ever comes up:

* **Shared master key** — the second user enrols devices against the same key. Simple,
  and honest for a couple sharing one family library, but there is no per-asset
  granularity and no revocation short of rotating everything.
* **Per-asset re-wrapping** — share individual assets by wrapping their DEKs to the
  recipient's public key. Genuinely granular, and possible only because DEKs are
  already per-asset. Costs one extra wrapping item per shared asset.

Neither needs building now. Both are reachable, which is the point of recording it.

Note that sharing is always *within* one deployment. There is no cross-instance
sharing, no federation and no central directory — two people on two instances have two
unrelated accounts, and the only way to give someone access to your photos is to give
them an account on your instance.

## Table: `archivist-media`

| | Attribute | Value |
| --- | --- | --- |
| PK | `pk` | `O#<ownerId>#M#<photoId>` |
| SK | `sk` | `#META`, `R#<renditionId>`, or `F#<type>#<value>` |

Every item belonging to one photo shares a partition, so query 1c is a single
`Query`, and deleting a photo is `Query` + `BatchWriteItem` over one partition.
There are no LSIs, so no 10 GB item-collection limit applies.

**A photo is an asset, not a file.** A RAW and its JPEG sibling are two `R#` renditions
of one `#META`, which is what makes them a single entry in the timeline. See "Rendition
grouping" for the mechanics.

### `#META` item

The logical photo — the thing the timeline shows. One per asset.

```text
pk           O#01J7X…#M#01K2M9F3QR8VTYA6H0WNXC4B7D
sk           #META
ownerId      01J7X…
photoId      01K2M9F3QR8VTYA6H0WNXC4B7D
stem         2026/summer/IMG_4021        # path without extension; the grouping key
primaryRend  01K2M9G7…                   # which rendition supplies display + metadata
renditions   2                           # count, for the UI badge; authoritative list
                                         # is the R# items in this partition
mime         image/heic                  # of the primary rendition
width        4032                        # of the primary rendition
height       3024
enc          AES-256-GCM
encDek       <b64>                       # one DEK per asset; every object in the group
encKeyId     mk-3                        # (renditions + thumbs) shares it, distinct IVs
takenAt      2026-07-14T09:22:05.000Z    # UTC
tzOffsetMin  540                         # +09:00; render local as takenAt + offset
tzSrc        upload-forced | exif-offset | gps | upload | device |
             owner-default | assumed-utc
deviceKey    canon|eos r5|042024001234   # normalised; null if EXIF has no make/model
takenAtSrc   exif | file-mtime | s3-mtime | upload
uploadedAt   2026-08-04T11:31:00.000Z    # UTC
thumbs       { 256: {bucket, key, iv, bytes}, 1024: …, 2048: … }  # also ciphertext
preview      {bucket, key, iv, bytes}    # video assets only; the preview clip, also
                                         # ciphertext. Absent for stills. See "Video preview clip"
exifEnc      <b64>                       # the EXIF blob, encrypted with this asset's
exifIv       <b64>                       # DEK. Contains GPS — see "Encrypted EXIF"
place        { cc, region: {id, name},   # approximate location, plaintext. Absent if no
               locality: {id, name},     # GPS, location stripped, or nowhere near a
               src }                     # named place. region and locality optional;
                                         # a locality can lack a region. See "Location"
noteEnc      <b64>                       # the owner's note, encrypted with this asset's
noteIv       <b64>                       # DEK. All three absent if there's no note.
noteRev      3                           # bumped by every note write. See "Notes"
groupSrc     stem | manual               # how the renditions came to be grouped
status       ready | processing | failed # orthogonal to deletion
deletedAt    (absent unless trashed)     # UTC; presence is the trash flag
deletedBy    "Pixel 9"                   # which device did it, for the trash UI
```

### `R#` rendition items

One per physical file. A lone JPEG has exactly one; a RAW+JPEG pair has two; a Live
Photo has the HEIC and its MOV.

```text
pk           O#01J7X…#M#01K2M9F3QR8VTYA6H0WNXC4B7D
sk           R#01K2M9G7…
renditionId  01K2M9G7…                   # ULID
role         display | raw | motion | sidecar
path         2026/summer/IMG_4021.HEIC   # this file's full path; mutable
ext          heic                        # normalised lowercase
mime         image/heic
s3Bucket     archivist-originals
s3Key        raw/01J7X…/01K2M9F3QR8V…/01K2M9G7…   # <ownerId>/<photoId>/<renditionId>
                                         # keyed by ids, not path, so renames never
                                         # touch S3. photoId is included, not just
                                         # renditionId, so the S3-event Lambda can
                                         # resolve which asset an object belongs to
                                         # from the key alone — see plan step 1.10
contentHash  hmac-sha256:…               # HMAC of plaintext, keyed by the owner's
                                         # hash secret — see "`contentHash` is HMAC'd"
bytes        4823935                     # ciphertext size as stored in S3;
                                         # whole-object is plainBytes + a 16-byte tag
plainBytes   4823919
width / height                           # this file's own dimensions
encIv        <b64>                       # 96-bit nonce, whole-object mode only —
                                         # absent when encChunkSize > 0, where the
                                         # salt and nonce prefix are in the ciphertext
                                         # header. See crypto-format.md
encChunkSize 0                           # 0 = whole-object, else 1048576 (1 MiB)
addedAt      2026-08-04T11:31:00.000Z    # UTC
```

`path` lives here rather than on `#META`, because a path identifies a file and the
asset has several. The DEK stays on `#META` — one key per asset, a distinct IV per
object, so a rendition carries only its own nonce.

Because `s3Key` is derived from the ULID rather than the path, a rename is purely a
metadata operation — no S3 copy, no CloudFront invalidation.

### Pointer items

Secondary lookups by a mutable or externally-supplied value, living in the owner's
namespace and holding nothing but the IDs they resolve to.

```text
pk  O#<ownerId>#STEM#<stem>       sk  #PTR   → photoId
pk  O#<ownerId>#PATH#<path>       sk  #PTR   → photoId, renditionId
pk  O#<ownerId>#HASH#<hmac>       sk  #PTR   → photoId, renditionId  (kind: live)
                                          or → nothing               (kind: purged)
```

A `HASH` pointer outlives the asset it described: on purge it becomes a tombstone
recording that these bytes were deliberately deleted. See "Purge tombstones".

The `STEM` pointer is the grouping mechanism: ingest resolves it to decide whether a
file joins an existing asset or starts a new one.

The `PATH` pointer enforces per-file path uniqueness via a conditional write
(`attribute_not_exists(pk)`), and resolves an exact filename to the rendition it names.
Rename of a single file is a 3-item `TransactWriteItems`: delete old pointer, put new
pointer (conditional), update `R#…​.path`. Renaming the whole asset also moves the
`STEM` pointer and every rendition's path — still bounded at a handful of items, and
still untouched by however many labels the photo has.

The `HASH` pointer makes re-imports idempotent — rescanning a folder recognises
already-ingested files instead of duplicating them. It's keyed per rendition, since
dedup is a property of file bytes.

### Why pointers and not GSIs

A GSI on `path` would serve the lookup, but it can't do the other half of the job.
GSIs are eventually consistent and cannot be the subject of a condition expression, so
they can enforce nothing. A conditional `PutItem` against a base-table item is
simultaneously the uniqueness constraint, the duplicate check and the concurrency
arbiter — and it's strongly consistent. Four GSIs would give none of that, and would
cost a write to each on every media write.

Pointers also stay out of both GSIs, since they carry no index keys. Same sparse-index
property that keeps renditions out of the timeline.

`IDP` is the one pointer not scoped to an owner, necessarily: at login there is no
owner yet, and resolving the pointer is what produces one.

### Writing them

A pointer and its target must not be able to disagree, so they're written together in
one `TransactWriteItems`. Creating an asset is five items, all-or-nothing:

```text
Put  O#<owner>#STEM#<stem>        cond: attribute_not_exists(pk)
Put  O#<owner>#PATH#<path>        cond: attribute_not_exists(pk)
Put  O#<owner>#HASH#<hmac>        cond: attribute_not_exists(pk)
Put  O#<owner>#M#<photoId> #META
Put  O#<owner>#M#<photoId> R#<renditionId>
```

Attaching a rendition to an existing asset is four, and needs a guard the first case
doesn't:

```text
ConditionCheck  O#<owner>#M#<photoId> #META   cond: attribute_exists(pk)
                                                    AND attribute_not_exists(deletedAt)
Put             O#<owner>#PATH#<path>         cond: attribute_not_exists(pk)
Put             O#<owner>#HASH#<hmac>         cond: attribute_not_exists(pk)
Put             O#<owner>#M#<photoId> R#<renditionId>
Update          O#<owner>#M#<photoId> #META   renditions +1, maybe primaryRend
```

The `ConditionCheck` closes the gap between reading the `STEM` pointer and writing: the
asset could have been purged in between, and without it the rendition would attach to a
partition that no longer exists. The `deletedAt` half covers the softer version of the
same race — an upload in flight attaching to something trashed a second ago.

Transactions matter most on the failure path. Writing the pointer first and the target
second, non-atomically, means a crash in between leaves an orphan pointer that blocks
that path or stem **forever**, with nothing to reconcile it against. The doubled WCU
cost of a transaction is worth avoiding a class of bug that needs a repair job.

Cleanup needs no index: every pointer an asset owns is derivable from its own partition
— `STEM` from `#META.stem`, `PATH` and `HASH` from each `R#`. So deleting an asset is
still one `Query` followed by one batch of deletes covering items and pointers alike.

### Device config items

Per-device settings, chiefly a default UTC offset for cameras that don't record one.

| | Attribute | Value |
| --- | --- | --- |
| PK | `pk` | `O#<ownerId>#DEVICES` |
| SK | `sk` | `D#<deviceKey>` |

```text
deviceKey     canon|eos r5|042024001234
label         "Canon R5 (Dad's)"        # user-facing, editable
tzOffsetMin   540                       # optional; absent means "no default set"
firstSeenAt   2026-03-02T08:14:00.000Z  # UTC
photoCount    4821                      # maintained by ingest, for the settings UI
```

All of an owner's devices share one partition, so the settings screen is a single
`Query` and a lookup during ingest is a `GetItem`. Ingest caches the whole device map
per warm lambda container — it's a handful of small items, and a batch import would
otherwise re-read it once per photo.

`deviceKey` is derived from EXIF as `<Make>|<Model>|<BodySerialNumber>`, lowercased
with whitespace collapsed, missing components replaced by `-`. The serial matters:
two bodies of the same model can live in different timezones, which is exactly the
case a per-device default exists to solve. Devices are auto-registered on first sight
with no offset set, so they appear in the settings UI ready to configure.

### `F#` facet items

One per label or indexed EXIF attribute. Written by the ingest lambda after
Rekognition / EXIF extraction.

```text
pk           O#01J7X…#M#01K2M9F3QR8VTYA6H0WNXC4B7D
sk           F#LABEL#dog
facetType    LABEL
facetValue   dog
confidence   0.94                        # LABEL only
labelSrc     rekognition | client | manual   # LABEL only; see "Labelling" below
takenAt      2026-07-14T09:22:05.000Z    # denormalised, feeds facet_gsi SK
tzOffsetMin  540                         # denormalised, for grid rendering
thumbs       { 256: {key, iv, bytes} }   # denormalised; ULID-derived, so immutable
encDek / encKeyId                        # needed to decrypt the thumb in the grid
width / height
```

Facet types (closed vocabulary): `LABEL`, `CAMERA` (`<Make> <Model>`), `DEVICE`
(`<deviceKey>`), `REND` (`display|raw|motion|sidecar`), `LENS`, `YEAR`, `ALBUM`,
`FAVOURITE`, `PERSON`, `COUNTRY` (ISO 3166-1 alpha-2), `REGION` (GeoNames admin1 key,
`JP.22`), `PLACE` (a GeoNames `geonameid`, or an OpenStreetMap id such as `r100101`
for any named level of a region-pack place: see "Location").

The three location facets hold **identifiers, not names** — see "Location" for why.

No `ISO`, `FSTOP` or shutter speed. Browsing by exposure setting is a photographer's
fantasy rather than a real access pattern, and every facet type is a write and an index
entry per photo. They stay inside the encrypted EXIF blob, where they're available for
display on the detail screen without costing anything to store.

`CAMERA` and `DEVICE` look redundant but serve different jobs: `CAMERA` is the
human-facing search facet ("shot on my R5"), `DEVICE` includes the body serial and
exists so that setting a device's default offset can retroactively find and correct
exactly the affected photos (access pattern 7). One extra item per photo buys that.

**`path` is deliberately not denormalised here** — that's what keeps renames O(1)
instead of O(labels).

Labels are written whenever `confidence ≥ 0.55` and filtered at query time, so the
display threshold can be raised or lowered later without re-running inference. The
long tail costs a few extra items per photo, which is the cheaper side of the trade.

Cost: ~13–23 items per photo (10–20 labels + 3 or so derived), ~250 B each. A 100k-photo
library is ~2M items / ~600 MB. Trivial at DynamoDB pricing.

## timeline_gsi (queries 2, 3)

| | Attribute | Value |
| --- | --- | --- |
| PK | `timelinePk` | `O#<ownerId>` |
| SK | `timelineSk` | `<takenAt>#<photoId>` |

Projection: `INCLUDE [thumbs, preview, place, encDek, encKeyId, width, height, mime,
tzOffsetMin, status]` — enough to render a grid page without a second round-trip,
decryption material included. (`preview` and `place` are timeline_gsi only; `facet_gsi`
keeps the projection without them, since facet items carry neither. `place` is there for
the timeline's date bubbles — see "Location".) Note `path` is not projected; the grid doesn't need it, and
excluding it keeps renames cheap.

Written **only on `#META` items**, so the index is sparse and holds exactly one entry
per photo. The `#<photoId>` suffix breaks ties between burst shots sharing a timestamp
and guarantees a total order, which is what makes cursor pagination correct.

Pagination: pass `LastEvaluatedKey` back to the client as an opaque base64 cursor.
Don't expose the key shape — see the sharding note below.

## Per-day histogram (query 15)

Partition `O#<ownerId>#HIST`, holding one counter per local day plus a `#META` item:

| sk | Attributes | Meaning |
| --- | --- | --- |
| `#META` | `version`, `total` | Changes so far, and live photos across all days |
| `D#<yyyy-mm-dd>` | `n` | Live photos on that local day |

**What it's for.** A scrollbar spanning a whole library has to decide how much track
to give each stretch of time. Elapsed time is the obvious answer and the wrong one: a
fortnight's holiday and the eight quiet months after it get the same room, so the part
of the library worth navigating is compressed into a few pixels. Weighting by photo
count instead gives each photo the same share of the track. The same data lets a
client name only dates that actually have photos, rather than offering a date and then
silently landing somewhere else.

**Why counters and not aggregation.** DynamoDB has none, so the alternative is walking
`timeline_gsi` and counting on every request — tens of thousands of items read to
produce a few kilobytes, each time a client opens its scrollbar.

**Why they can't drift.** The counters are updated *inside the transactions that
already move an asset between the live and trash partitions of `timeline_gsi`* — asset
creation and a `takenAt` improvement in `repo/ingest.ts`, trash and restore in
`repo/trash.ts`. A photo cannot be live but uncounted, because the same
`TransactWriteItems` did both. Purging is deliberately not a hook: it acts on an asset
already in the trash, which was decremented when it was trashed.

**Days are the photo's own, not the viewer's.** A day is `takenAt` shifted by the
photo's `tzOffsetMin` — the same rule the Android grid groups its date headers by. A
histogram keyed on UTC would file a photo taken at 22:40Z at +02:00 under the previous
day and disagree with the header drawn above it.

**`version` is the ETag.** It exists so revalidation is cheap: a conditional request
that matches costs one read of `#META` and returns 304, instead of reading the whole
partition. `total` rides along on the same item so a client can size a scrollbar
without summing the day map. A day emptied by trashing everything on it keeps a
zero-valued item — deleting it would need a read to know when, which is the thing
counters exist to avoid — and the read filters zeroes out.

**Pre-existing data needs a one-time backfill.** The counters only move on a
create/trash/restore transaction, so a photo already in `timeline_gsi` before this
feature shipped was never counted — confirmed live against the `dev` instance, whose
histogram read `total: 0` despite a fully populated timeline. `tools/backfill-histogram.mjs`
(`make backfill-histogram-dev OWNER_ID=... EXECUTE=1`, or `make backfill-histogram` for
prod, or `ALL=1` for every owner)
rebuilds an owner's histogram from `timeline_gsi` directly and overwrites rather than
adds, so it's safe to re-run.

## Place vocabulary (query 16)

Partition `O#<ownerId>#PLACES`, one item per distinct place the owner has live photos
in, plus a `#META` item:

| sk | Attributes | Meaning |
| --- | --- | --- |
| `#META` | `version`, `total` | Changes so far, and live located photos |
| `C#<cc>` | `n` | A country |
| `R#<admin1 key>` | `name`, `cc`, `n` | A region |
| `L#<place id>` | `name`, `regionName`, `cc`, `kind`, `within`, `n` | Any named level of a place: a town or commune, a village or hamlet, a protected area, a natural feature |

`kind` is the `place` field the row came from: `locality`, `sub`, `spot`, `area` or
`feature`. It is absent on rows written before region packs, which are all localities.
`within` is the locality's name, for `sub`, `spot` and `feature` rows whose place has a
locality, and absent otherwise.

`regionName` is absent (not an empty string) for a town with no GeoNames admin1 region,
such as Stanley in the Falklands — see "Location", "Validation". Such a town also has no
`R#` row; the photo counts towards `C#` and `L#` only. The display attributes on a
shared `R#`/`L#` row are the last counted-in writer's, so a town re-geocoded without a
region has its `regionName` removed, not left stale, and the same goes for `within`.

**Why it exists.** Place search has to match *part of a name*, case- and
accent-insensitively ("kyo", "quebec" for Québec). DynamoDB can't do that against an
index key, and a filtered scan of the timeline reads the whole library per search. An
owner's *distinct* places, though, are a few hundred to a few thousand rows. So the
client downloads this partition (one `Query`, ETag'd by `version` like the histogram),
matches on the device, and runs one `facet_gsi` query for the place the user picks.
Matching on the device also lets "allemagne" find `DE`, because country names are
rendered from `cc` in the viewer's own locale and never stored.

**Counted the same way as the histogram, for the same reasons.** `n` counts *live*
photos and is updated inside the transactions that already maintain `O#<ownerId>#HIST`
(create and attach in `repo/ingest.ts`, trash and restore in `repo/trash.ts`), plus
`PUT /photos/{photoId}/location`, which moves a photo from its old place's counters to
the new one. A place whose `n` reaches 0 keeps a zero-valued item and is filtered out on
read. Account deletion removes the partition. `tools/backfill-places.mjs` rebuilds it
from the live assets' own `#META.place` (enumerated via `timeline_gsi`; `facet_gsi`
carries only ids, not the names the rows need), overwriting rather than adding, as
`backfill-histogram` does. Its dry run prints the per-row difference against what is
stored, so "0 differences" is the no-drift check.

The transactions that move these counts also condition the `#META` update on `place`
being what was read (trash, restore, `PUT …/location`) or still absent (an attach
filling it), so a concurrent location change aborts with a 409 instead of moving the
wrong place's counters.

**Counter rows are contended items.** Every create (and attach with a place), trash,
restore, `takenAt` correction and location change writes the same `HIST` `#META` row and,
for a located photo, the same `PLACES` `#META`/`C#`/`R#`/`L#` rows. DynamoDB cancels a
transaction that touches an item another transaction is writing at that moment
(`TransactionConflict`), so a client uploading several files at once sees occasional
cancellations even though nothing is wrong. These are told apart from genuine
conflicts: the server returns `409` with `code: "TRANSACTION_CONFLICT"` when every
cancellation reason is `TransactionConflict` (`cancelledWriteError` in
`src/core/errors.ts`), and the client resends the same request with capped, jittered
exponential backoff (api.md "Errors"). A `POST /uploads` whose create transaction is
cancelled this way does not fall through to the "stem already claimed, attach instead"
path. Sharding the counters would remove the contention rather than retry through it;
it isn't needed at one owner's upload rate.

## Notes (query 17)

A note is free text the owner attaches to a photo: "Mum's 70th, the restaurant by the
harbour". One per asset, not per rendition, up to 2,000 characters, editable from any
client, and searchable the way places are: part of a word, case- and
accent-insensitive. "harb" finds it, and so does "70TH".

### Notes are encrypted

Location was weighed and made plaintext (see "Encrypted EXIF") because the server needs
something to query: `facet_gsi` holds the place ids, and the timeline shows the town.
Notes fail both tests:

* **They aren't derived, query-shaped metadata.** They are the one piece of free text
  the owner writes, and it can hold anything: names, health, an address, "the week
  before the diagnosis". The perimeter keeps in the clear only what a query needs.
* **No query needs them in the clear.** Substring matching can't use an index key
  either way. Place search already downloads its vocabulary and matches on the device,
  and note search does the same. Nothing about the search gets worse for the text being
  ciphertext on the server.

What encrypting costs: the server can validate a note's size and nothing else; a future
server-side full-text index (see "Known limitations") could not include notes; and a
client needs the master key to read or write one, which every uploading client already
has.

What the server still sees: which photos have a note, when each was last written, and
its length, rounded up to 32 bytes.

**The bytes.** AES-256-GCM, whole-object, under the asset's DEK, with object ref `n`
in the associated data and a fresh random IV on every write. The plaintext is the note
as UTF-8 in NFC, padded to a multiple of 32 bytes. `crypto-format.md` has the exact
format.

**Why the asset's DEK, and not an owner-wide notes key.** It reuses everything: one key
per asset, no new key type to wrap, rotate or recover. Rotation still re-wraps `encDek`
and nothing else, and the note's ciphertext never changes. The AAD binds the `photoId`,
so a note copied onto another photo fails to decrypt instead of showing up there. The
cost is one AES-KW unwrap per noted photo when the client rebuilds its search copy.
That's microseconds each, and it happens only when the notes have changed.

### Where notes live

Two copies, always written in the same transaction:

* **`#META.noteEnc` / `noteIv` / `noteRev`**, the source of truth. `GET /photos/{photoId}`
  returns it with the rest of `meta`, so the detail screen makes no extra read. Not
  projected into either GSI: the grid never shows notes, and every timeline page would
  carry them.
* **`O#<ownerId>#NOTES`**, the search copy:

| sk | Attributes | Meaning |
| --- | --- | --- |
| `#META` | `version`, `total` | Changes so far, and live noted photos |
| `N#<photoId>` | `noteEnc`, `noteIv`, `encDek`, `encKeyId`, `takenAt`, `tzOffsetMin` | One live photo's note |

Unlike `#PLACES`, this partition has one row per photo rather than per distinct value,
and no counters: an `N#` row exists exactly when the photo is live and has a note.
`encDek` comes with the row so the client can decrypt without reading `#META`.
`takenAt` lets it order the matches, and bound them to a date range, before it fetches
any photo.

**Why a separate partition.** Same reason as `#PLACES`: matching part of a word means
the client needs every note, and finding them by walking `timeline_gsi` reads every
photo in the library. A row is about 300 bytes. Five thousand notes come to 1.5 MB,
downloaded only when `version` has moved.

### Keeping it in step

The same model as the histogram and `#PLACES`: the transactions that already move an
asset between live and trashed also maintain its `N#` row, so the two can't disagree.

| Operation | `#META` | `#NOTES` |
| --- | --- | --- |
| `PUT /photos/{photoId}/note`, live asset | set or remove the note, `noteRev + 1` | put or delete `N#`; `version + 1`; `total` ± 1 on add or remove |
| `PUT /photos/{photoId}/note`, trashed asset | set or remove the note, `noteRev + 1` | nothing |
| Trash (asset with a note) | | delete `N#`; `version + 1`, `total - 1` |
| Restore (asset with a note) | | put `N#` from `#META`; `version + 1`, `total + 1` |
| `PATCH /photos/{photoId}` (`takenAt`), live asset | | update `N#.takenAt`/`tzOffsetMin`; `version + 1` |
| Master key rotation re-wraps `encDek` | | update `N#.encDek`/`encKeyId`, like the facet items' copies; `version + 1` |
| Purge | | nothing: the row went at trash |
| Account deletion | | delete the partition |

**Edits are checked, not last-writer-wins.** The note write is conditioned on
`noteRev` being what the client read (absent, for a first note) and on the trash state
it read. Two devices editing the same note: the second gets a `409` and re-reads,
instead of erasing a paragraph without anyone noticing. Notes are the only text the
owner writes here, which is why they get the check when `takenAt` corrections don't.

The `#NOTES` `#META` row is a contended counter row like `HIST`'s, with the same
`TRANSACTION_CONFLICT` retry (see "Counter rows are contended items").

No backfill is needed, since no notes exist before the feature. A
`tools/backfill-notes.mjs` that rebuilds the partition from the live assets'
`#META` would still give the same no-drift check that `backfill-places` gives.

### Searching

1. **Sync.** `GET /notes` returns the partition, paginated, with `ETag: "nt-<version>"`.
   A 304 on the first page means nothing changed. The client caches the rows as
   returned (ciphertext), and keeps the decrypted, folded text **in memory only**,
   rebuilt from the cached rows while the master key is unlocked and dropped when it is
   cleared. No decrypted note is written to disk.
2. **Match.** Fold the query and every note the way place search does (NFKD, strip
   accents, lowercase). Split the query on whitespace. A note matches if it contains
   every token as a substring. One word behaves exactly like place search, and "beach
   mum" finds "Mum at the beach".
3. **Show.** The matches are `photoId`s, ordered by the rows' `takenAt`. The grid fetches
   them as it scrolls, 100 at a time, with `POST /photos/batch` (one `BatchGetItem` on
   `#META`, returning the same item shape as `GET /photos`). Nothing is fetched ahead of
   the scroll, as in the place filter.

**Why `N#` rows don't carry thumbnails**, as facet items do. A facet query returns
results straight from the index, so its items must paint a grid on their own. Note
search has the full list of matches before any read, so a batch read per 100 photos is
enough, and it keeps the partition small. It also leaves thumbnail repair, rotation and
byte replacement one fewer copy to update.

**In the app**, notes have their own search field, "Search notes", under "Search
places" (the owner's choice, 2026-12-06, replacing a first build where both shared one
field and note matches were one more ticked entry among the places). With both filled,
**both apply**: the photos with a matching note that are also in a selected place. The
places narrow the note matches on the device, from the place each `POST /photos/batch`
item carries (a photo is in a place if any of its `COUNTRY`/`REGION`/`PLACE` facet
values is), so the server needs no new query. The overlay details are in `android.md`.

### Endpoints (see `api.md`)

| Method & path | Body / response |
| --- | --- |
| `PUT /photos/{photoId}/note` | `{note: {enc, iv} \| null, ifRev}`; `ifRev` is the `noteRev` read (0 if none). Responds `{noteRev}`. `409` on a stale `ifRev` or a trash-state change; `409 TRANSACTION_CONFLICT` to resend as is. `enc` must decode to 16 + 32k bytes, at most 8,048 (2,000 characters, worst case, padded, plus the tag); `iv` to 12. |
| `GET /notes` | `{notes: [{photoId, takenAt, tzOffsetMin, enc, iv, encDek, encKeyId}], total, version, next?}`. `ETag`/`If-None-Match`. |
| `POST /photos/batch` | `{photoIds}` (up to 100) → `{items, missing}`. Items are live photos in `GET /photos`' item shape. Unknown and trashed ids go in `missing`, so a stale local match drops out quietly. |

`POST /uploads` takes no note in v1. Note editing is a detail-screen action. An import
tool carrying descriptions (a Takeout export's `description`) writes them with a `PUT`
after the upload.

### What note search can't do

* **It isn't word-aware.** "cat" finds "category", the same as place search. Tokens are
  substrings, and they're ANDed.
* **No ranking.** Matches come in timeline order.
* **Another device's edit shows up at the next revalidation**, not live.
* **The server can't search notes**, for this client or for a third party using the API.
* **Any change re-downloads every note.** Fine at thousands of notes. A `?since=` delta
  would need tombstones; see "Open questions".

## facet_gsi (queries 4, 5)

| | Attribute | Value |
| --- | --- | --- |
| PK | `facetPk` | `O#<ownerId>#F#<type>#<value>` |
| SK | `facetSk` | `<takenAt>#<photoId>` |

Projection: same `INCLUDE` list.

Written **only on `F#` items**. Because the SK is the timestamp, every facet query is
free-ordered newest-first *and* range-filterable by date — "dogs, newest first" and
"photos from my R5 in July 2026" are the same query with a different `BETWEEN`.

## Rendition grouping

Files whose paths differ only by extension are one asset. `2026/summer/IMG_4021.CR3`
and `2026/summer/IMG_4021.JPG` share the stem `2026/summer/IMG_4021`, so they become
two `R#` items under one `#META` and one entry in the timeline.

Only `#META` items carry timeline_gsi keys, so this falls out of the existing sparse-index
design rather than needing a filter: the timeline literally cannot show a rendition.

### Who decides

The client is the authority on *bytes and metadata* — encryption leaves no choice. It
is deliberately **not** the authority on grouping. The client submits a path; the API
derives the stem and performs the conditional write.

Three reasons the split falls here:

* **Three clients must agree.** Android, web and the home-side sync would each need an
  identical stem rule, and they will drift. One server-side implementation cannot.
* **The client can't see what it doesn't have.** A phone uploading `IMG_4021.JPG` has
  no idea the home server already uploaded `IMG_4021.CR3`. Only the table knows.
* **Concurrency needs a single arbiter.** If clients chose grouping, two simultaneous
  uploads would mint two `photoId`s and produce two assets. The conditional put on the
  `STEM` pointer is what makes the outcome deterministic, and only one writer can hold
  it.

DynamoDB being passive is exactly why this works: the conditional write *is* the
arbiter, so no lock and no coordinator is needed — but something server-side has to
issue it. Clients may still apply the stem rule locally to preview "this will attach to
an existing RAW" in the UI; that's a hint, never the decision.

The client can override rather than predict: an explicit `groupWith: <photoId>` or
`noGroup: true` on upload covers the cases the heuristic gets wrong, and sets
`groupSrc: manual` so a later rescan won't undo it.

### Ingest

For each incoming file: compute the stem, then conditionally put the `STEM` pointer
with `attribute_not_exists(pk)`.

* **Succeeds** — this is a new asset. Mint a `photoId` — or, if the client proposed one
  (see below), use that — and write `#META` plus the first `R#`.
* **Fails** — an asset already owns this stem. Read the `photoId` from the pointer and
  write only an `R#` into its partition.

**Why the client gets to propose a `photoId`.** `crypto-format.md`'s AAD embeds
`photoId`, and thumbnails/EXIF are encrypted and included in the same `POST /uploads`
call that decides grouping — so by the time the outcome is known, it's too late to
choose the AAD they were already encrypted against. `POST /uploads` therefore accepts
an optional client-minted `photoId` (a ULID) and uses it exactly when this asset turns
out to be new; the response's `created` flag says whether that happened, and echoes back
whichever `encDek`/`encKeyId` is now authoritative (the client's own, if `created`; the
existing asset's, if not). On attach, the client's candidate is discarded along with
whatever it pre-encrypted against it, and an attaching rendition's original bytes must
be re-encrypted, after the fact, under the real `photoId`/DEK before they're streamed
to `originalUpload.url`. Thumbnails/EXIF are handled the same way *except* when the
attach also makes this rendition primary (JPEG attaching after its RAW sibling already
created the asset, say): `attachAndRespond` then persists `#META.thumbs` from this
call's fresh descriptors, same as a create or resume does, and echoes `becomesPrimary:
true` so the client knows it's safe (and necessary — the previous primary may have had
no thumbnails at all, e.g. a raw format the client can't decode) to re-encrypt and PUT
them too. When the attach does *not* become primary, `#META.thumbs` is left alone and
the client must not PUT to `thumbUploads` — those thumbs are encrypted under a
different, still-correctly-referenced rendition's descriptors, and overwriting the
object they point at would corrupt it.

**Resuming an interrupted upload.** The hash/stem pointers commit before any ciphertext
is sent, so a live hash-duplicate can point at an asset still `status: processing` —
its uploader died mid-PUT (a process kill, a lost connection). `POST /uploads` treats
that specifically, not a bare `duplicate: true` (which carries no presigned URL to
retry with — the asset would otherwise be stuck in `processing` forever): it re-presigns
the same deterministic S3 keys, re-records `#META.thumbs` from this call's fresh
descriptors, and responds `resumed: true` alongside the same `encDek`/`encKeyId`/
`created: false` shape an attach uses, so the client's handling is identical either way
except that a `resumed` response is always safe to also re-upload thumbnails against
(an attach only is when `becomesPrimary` says so — see above). Only `status: ready`
still gets the bare `duplicate: true` short-circuit, since there's nothing left to
finish; `status: failed` (a declared/actual size mismatch on a previous attempt — see
"S3 event handling") is treated exactly like `processing` here, not like `ready` —
nothing else ever moves an asset off `failed`, so a bare `duplicate: true` would strand
it permanently, the same stuck-forever problem this paragraph exists to avoid.

The conditional put also settles the race when a RAW and a JPEG upload concurrently:
one creates the asset, the loser re-reads the pointer and attaches. No locking, and the
outcome is identical either way.

Extensions are lowercased for role detection, but stems compare case-sensitively —
`IMG.JPG` and `img.JPG` are different assets, matching how the paths themselves behave.

### Primary rendition

`primaryRend` selects which file supplies display metadata and thumbnails, ranked
`display` (JPEG/HEIC) over `raw`, ties broken by earliest `addedAt`. A RAW that lands
first is primary until its JPEG arrives, then hands over.

The handover is cheap by construction: `photoId` and `takenAt` don't change, so
`timelineSk` is untouched and the asset doesn't move in the timeline. Only `primaryRend`,
`mime` and the dimensions on `#META` are rewritten. Existing thumbnails are kept —
regenerating them from a newly-arrived JPEG is optional polish, not correctness.

### Metadata precedence

`takenAt` is resolved when the asset is created and **later renditions may only improve
it, never replace it** — an arriving rendition re-resolves only if its `takenAtSrc`
outranks the stored one on the ladder above. So a JPEG with real EXIF upgrades an asset
created from an extension-less file that fell back to `file-mtime`, but a second file
with equally good EXIF changes nothing.

This matters because `takenAt` is baked into `timelineSk` and denormalised into every facet
item. Without the rule, a JPEG landing after its RAW would rewrite the whole partition
for no gain.

Facets attach to `#META`, not to renditions — a label describes the image, not the
file — so labelling runs once per asset and there are no duplicate `F#` items to
reconcile.

### What else this catches

Live Photos come along for free: `IMG_4021.HEIC` and `IMG_4021.MOV` share a stem, so
the MOV attaches as a `motion` rendition instead of appearing as a separate video in
the timeline. XMP sidecars likewise land as `sidecar` and stay out of the way.

The `REND` facet type indexes which roles an asset has, so "photos I have RAW for" is
an ordinary facet_gsi query (`F#REND#raw`) rather than a scan.

### Deleting

Deleting a single rendition is a real operation, which is useful: discarding a RAW you
don't want while keeping its JPEG. It needs three cases handled — re-elect
`primaryRend` if the deleted file held it, drop the corresponding `F#REND#…` facet, and
trash the whole asset if it was the last rendition.

Both this and whole-asset deletion are soft; see "Trash and deletion" for what actually
happens to the keys, and for why the pointer items deliberately stay behind.

### Where this can be wrong

Grouping by stem is a heuristic, and it will occasionally be wrong — two genuinely
unrelated images exported as `sunset.jpg` and `sunset.png` into one folder become one
asset. It's rare enough to accept as the default, but it argues for a manual **split**
operation eventually: mint a new `photoId`, move the rendition, re-point `STEM`.
Recording `groupSrc: stem | manual` on `#META` now means a future split has somewhere
to record that it happened, and keeps a later re-scan from silently re-merging.

## Encryption

**Client-side, not SSE.** SSE-S3, SSE-KMS and SSE-C all have AWS perform the
encryption, which means AWS handles plaintext in memory — they protect against a
stolen disk, not against AWS. "AWS never sees raw image data" only holds if the client
encrypts before the bytes leave the device. So: the client generates a random 256-bit
data key (DEK) per photo, encrypts with AES-256-GCM, wraps the DEK with the owner's
master key, and uploads ciphertext to a presigned URL. The wrapped DEK lives on the
`#META` item — safe, because AWS never holds the master key that unwraps it.

The original and each thumbnail share the photo's DEK but get **distinct random IVs**.
Reusing a nonce under one key in GCM is catastrophic, so IVs are generated per object
and stored per object, never derived from anything reusable.

### Key rotation is cheap

Rotation is cheap by construction: rotating the master key
re-wraps `encDek` and nothing else. Image bytes in S3 are never touched — no download,
no re-encrypt, no re-upload, no egress. It's one small DynamoDB write per photo, and
`encKeyId` tells you which photos still hold an old wrapping, so the sweep is resumable
and idempotent.

**The sweep runs on a client, not on a Lambda.** Re-wrapping `encDek` means unwrapping
it with the old master key and re-wrapping with the new one, and the server has never
held either. So it is a client reading each `#META`, re-wrapping, and writing back
through the API — one call per photo, not a background job on the server side. That
distinction matters more than it looks:

* It is interruptible by things the server doesn't control — an app backgrounded, a
  phone that runs out of battery halfway through a 40,000-photo library.
* `encKeyId` as a resume cursor stops being a nicety and becomes the mechanism. A
  restarted sweep queries for photos still on the old version and continues.
* Two clients could start one. That's what `masterKeyVerSeq` below is for.

The same write updates the copies of `encDek` outside `#META`: each facet item's, and the
photo's `N#` note search row (see "Notes"). They are ciphertext too, so this is still
re-wrapping, never re-encrypting.

Rotating a *data* key is the expensive one, but there's no routine reason to.

#### Master key versions

`encKeyId`, `masterKeyVer` and `hashSecretKeyId` all hold the same value: `mk-<n>`,
where `n` is an integer starting at 1.

**The server allocates it**, atomically, by an `ADD 1` on `masterKeyVerSeq` on the
`#SETTINGS` item, returning the new value. The client cannot: the master key is
generated client-side and the server never sees it, so two clients rotating at once
would both pick the same `n` for two *different* keys. `encKeyId` would then be
actively lying — some photos wrapped with one key, some with another, both carrying the
same label, and nothing in the table able to tell them apart. A counter that can
collide is worse than no counter, because it looks trustworthy.

Allocation costs no extra round trip, since rotation already has to POST the new `W#`
items. It also gives the natural place to refuse a rotation while one is in flight —
two concurrent sweeps chase a moving target.

Same reasoning extends to `rotatedAt`: it is stamped on `#SETTINGS` by the same
`UpdateItem` that bumps `masterKeyVerSeq`, and `POST /keys` reads both back rather
than accepting either from the client. The alternative — the client echoes back the
`rotatedAt` `POST /keys/version` handed it a moment earlier, on every subsequent
`POST /keys` call for that version — would work, but it's an unforced trust of
client-supplied version metadata in a design that otherwise never accepts one
(`ownerId`, `photoId`, `uploadedAt` are all server-derived at ingest for the same
reason). Reading it back costs one extra attribute on a `GetItem` the handler already
makes.

An earlier draft used `mk-<YYYY>-<MM>`. That encoded *data* in an *identifier*, the
same mistake this design already rejects for `photoId` versus `path`, and it collided
on a second rotation in one month — precisely the case an incident produces, when you
revoke one device and then discover a second. The date it was encoding belongs in
`rotatedAt` on the `W#` item, where it is exact rather than month-granular.

### Chunked encryption

Client policy, default threshold **32 MB**. Below it, whole-object GCM
(`encChunkSize: 0`); above it, 1 MiB chunks. Photos sit below and stay simple, RAW
files straddle it, video is always above. Because the value actually used is recorded
per object, the threshold is a pure client decision — it can be retuned any time and
old objects keep working, with nothing server-side aware it exists.

Three properties are non-negotiable here, and hand-rolled streaming AEAD gets the
third one wrong almost every time:

* **No nonce reuse within a DEK**, or GCM fails catastrophically.
* **Chunks can't be relocated** — between files, or within one.
* **Dropping trailing chunks must be detectable.** Otherwise truncation is a silent,
  undetectable attack: a video that simply ends early, an archive missing its tail.

Rather than invent a construction with those properties, adopt one — **Tink's
`AES256_GCM_HKDF_1MB`**, which is the same choice "The crypto format is a published
spec, not a shared library" arrives at from the interoperability side. It satisfies all
three: a per-stream key derived by HKDF from a random salt, a 12-byte nonce built from
a random per-stream prefix, a big-endian segment index and a final-segment flag byte.
The index binds position, the flag makes truncation a decryption failure, and neither
costs an attribute in DynamoDB because both live in the ciphertext.

The exact byte layout is `crypto-format.md`, not this document — segment sizes, the
40-byte header, where the associated data enters, and the plaintext↔ciphertext offset
arithmetic that makes video seeking work. **That spec is authoritative over this
paragraph**, and it is what the conformance vectors test.

One consequence worth carrying here, because it surprises people reading sizes in
`sample-data.md`: the stream header is charged against the first segment, so segment 0
carries slightly less plaintext than the rest, and a file can need one more segment
than dividing by 1 MiB suggests.

### What the server can no longer do

The pipeline inverts. A Lambda cannot read pixels, so everything derived from pixels
moves to the client, at upload time:

* **Thumbnails.** Generated on-device and uploaded encrypted alongside the original.
  Pick the size ladder now — the server can never re-derive a size you didn't upload,
  and adding one later means re-uploading from the originals.
* **EXIF extraction, dimensions, MIME sniffing.** Client-side, submitted as part of
  the metadata write. This is now client-supplied input crossing a trust boundary:
  validate types, clamp ranges, cap the `exif` blob size, and never let it set
  server-controlled fields (`ownerId`, `uploadedAt`, `photoId`).
* **Edge image transforms.** CloudFront serves opaque ciphertext, so no resizing or
  format negotiation at the edge. The client fetches bytes and decrypts, which for the
  web app means a Service Worker or WASM decrypt path in front of the grid.

Ingest therefore becomes: client extracts metadata and thumbs → API call writes the
pending `#META` → presigned PUTs of ciphertext → S3 event marks `status: ready`. The
S3-event Lambda's job shrinks to confirming arrival and sizes; it never opens a file.

### Encrypted EXIF

The perimeter is "AWS may see metadata, not pixels" — but raw EXIF contains precise GPS
for most phone photos, which is arguably more revealing than the pixels. A year of it
is a movement history. So the EXIF blob is encrypted client-side with the asset's DEK,
under its own IV, and stored as `exifEnc`.

What stays in the clear is everything a query actually needs: `takenAt`, the resolved
`tzOffsetMin`, dimensions, MIME, sizes, and the derived facets. The offset ladder runs
on the *client* at ingest and stores only its result, so the GPS-delta trick keeps
working without the coordinates ever reaching the server.

The blob's own shape isn't specified here or in `crypto-format.md` — it's a JSON summary
of whichever fields a client already extracted (camera make/model/serial, lens, the raw
`DateTimeOriginal`/`OffsetTimeOriginal` strings, the resolved GPS UTC instant, and the
precise coordinates as `gpsLat`/`gpsLon`/`gpsAltM`), not the raw EXIF binary segment.
The coordinates are what the detail screen's map link opens. Assets uploaded before they
were added have none, which "Location"'s manual update repairs. See `ExifBlob` in Android's `domain/ExifExtractor.kt` for the
concrete shape one client uses; nothing requires other clients to match it byte-for-byte,
only to encrypt *something* under `exifEnc`/`exifIv` that their own detail screen can
decode back.

Nothing is lost from search, because no query ever wanted raw coordinates. What is lost
is the ability to derive *new* facets from EXIF later — the same shape of problem as
the thumbnail ladder. If focal-length browsing becomes desirable in a year, the server
can't mine it from data it can't read; a client holding the originals has to
re-submit. **Extract at ingest anything you might plausibly want to index**, because
going back means a pass over the local backup.

**Decided 2026-10-25: approximate location is plaintext.** This paragraph used to warn
that reverse-geocoded place facets would be plaintext, and that town-level location is
most of what encrypting the coordinates protects. That is still true, and it was weighed
deliberately rather than slipped in as an obvious feature: searching "photos in Kyoto"
and showing a place in the timeline are worth the server knowing which town. It still
never knows where in the town. See "Location".

### Location

**What is stored where.**

| What | Where | Readable by the server |
| --- | --- | --- |
| Precise coordinates (lat/lon/alt) | `exifEnc` | No |
| Country, region, town; where a region pack covers the photo, also village or suburb, hamlet, protected areas and a natural feature | `#META.place`, `F#COUNTRY#`/`F#REGION#`/`F#PLACE#`, `O#<ownerId>#PLACES` | Yes |

Precise coordinates stay encrypted because none of the location features needs the
*server* to read them. Search runs on place facets. The timeline shows the place name. The
detail screen's map link is opened by the client after it decrypts `exifEnc`, which it
already does for the details dialog. Plaintext coordinates would buy only server-side
geometry (map views, radius search, server-side re-geocoding). If those are ever wanted,
that is a separate, additive decision.

**How precise the plaintext is.** With only the bundled gazetteer, the server learns the
town. Where a region pack covers the photo (see "Detailed places: OpenStreetMap region
packs" below), it can learn more: a village or suburb (within 1–4 km of the photo), a
hamlet or lieu-dit (within 400–800 m), a protected area the photo is inside, or a
natural feature within 600 m. That is roughly hamlet-level precision. Single dwellings and
farms (OSM `place=isolated_dwelling`/`farm`), which would be close to an address, are
excluded at pack build time. **Decided by the user on 2026-11-19**, revising the
2026-10-25 "never knows where in the town" position for photos in covered regions.

**Geocoding happens on the device, at upload.** The platform `android.location.Geocoder`
is ruled out: on most devices it is backed by a network service, which would send every
photo's coordinates to a third party. Instead, the app bundles a gazetteer built from
GeoNames (`cities500`: about 237k places — population over 500, or
administrative seats down to PPLA4; plus `admin1CodesASCII` and `countryInfo`; CC BY 4.0,
credited on the About screen). Every row is kept, including GeoNames' ~10.8k "section of
a populated place" rows (`PPLX`). In big cities this labels a photo with its district
("Paris 04 Hôtel-de-Ville") rather than the city, and a city's photos split across
several places. The user chose this on 2026-11-13 for the finer labels, over dropping
`PPLX` to get one place per city. Substring search still finds all of a city's districts
under its name. The lookup is nearest populated place by haversine
distance over a 1°×1° cell grid, with longitude wrapped at ±180°:

* **Nearest place ≤ 25 km:** the full `place` (country, region, town). The region is
  missing when GeoNames has no admin1 for that place (458 places in 66 countries and
  territories); the result is then `{cc, locality}`.
* **≤ 100 km:** `cc` and `region` only; naming a town that far off would mislead.
* **Further, e.g. open sea:** no `place`. The detail screen shows the coordinates.

The thresholds are constants in one place. Every client that uploads (the Android app,
`tools/import-from-local`) must produce the same `place` for the same coordinates, or one
town becomes two facet values. So the gazetteer is one committed binary
(`tools/gazetteer/build.py` → `gazetteer.bin`, from a recorded GeoNames snapshot), and
`tools/gazetteer/vectors.json` is a shared conformance set every implementation must pass,
on the same model as `crypto-format.md`'s vectors. GeoNames keeps no versioned archives,
which is why the binary is committed rather than rebuilt.

**Identifiers, not names, in keys.** `F#PLACE#1857910`, not `F#PLACE#Kyoto`. Names
collide (Paris, Texas), change between dataset snapshots, and differ by language. IDs
don't. The names live once on `#META.place` and once on the vocabulary item, for display
and search. A GeoNames town is its numeric `geonameid`; anything from a region pack is
its OpenStreetMap id with a type letter, `n` (node), `w` (way) or `r` (relation):
`r100101` for the commune of Chamonix-Mont-Blanc.

**`place.src`** names the datasets and snapshots that produced the place. With the
gazetteer alone it is `geonames-cities500@2026-10-20`. When the instance publishes a pack
set, it is `osm@<set>;geonames-cities500@<date>`, e.g.
`osm@2026-11-19;geonames-cities500@2026-11-13`, even for a photo no pack covers: the
result was computed against that pack set, and the same inputs give the same place. A
later re-geocode against a newer gazetteer or pack set can find exactly what an older one
produced. The manual update also skips assets whose `src` is already current.

### Detailed places: OpenStreetMap region packs

The gazetteer names the nearest *populated place*, which is often not where a photo was
taken. A photo in a hamlet on the edge of a large commune can be nearer a neighbouring
village's centre point than its own town's, and is labelled with the neighbour. A photo
on a ski slope above a resort can be nearest a village on the far side of the ridge.
GeoNames can't fix this by adding rows. Below `cities500`, its points can't tell a known
hamlet from an obscure one (both have population 0), mountains and parks are single
points, and some are misplaced (one regional park sits 300 km from the real park).
Adding all of them would also be ~110 MB. What these photos need is "what contains this
point?", which needs boundaries.

So an instance can publish **region packs**: per-region extracts of OpenStreetMap
(ODbL), built by the operator for the regions they choose and served by the instance
itself. Where a pack covers a photo, the client labels it in layers:

| Layer | Rule | Example |
| --- | --- | --- |
| `locality` | The administrative area containing the point: the deepest OSM `admin_level` 8, else 7, else 6. A commune in France, a council area in Scotland, a borough in New York, a county for unincorporated US land. If none contains it (a boat off the coast), the nearest one within 2 km. Replaces the gazetteer's town. | Chamonix-Mont-Blanc |
| `sub` | The nearest city, town, village or suburb within its type's radius (4 km, 2.5 km, 1.5 km, 1.2 km), scored by distance ÷ radius. When the locality contains the photo, the place must be inside it too: a town across a river or a border is a different place, however close (decided 2026-11-20, after Québec photos were labelled with Lévis). | Argentière |
| `spot` | The same for quarter, hamlet (800 m), neighbourhood (500 m) and lieu-dit (`locality`, 400 m). | Le Planet |
| `areas` | Every protected area containing the point, up to three: national parks and IUCN categories 1–6 first, then smallest area first. Not filtered. | Réserve naturelle des Aiguilles Rouges |
| `feature` | The nearest peak, saddle, ridge, valley, cliff or gorge within its reach (300–600 m); else the smallest lake, beach, bay, glacier, massif or island containing the point (lakes and beaches with a 100–150 m margin) that is less than half the locality's area. | Lac de la Muzelle |

Country and region still come from the gazetteer, so `F#COUNTRY#`/`F#REGION#` and the
vocabulary's country and region rows mean the same thing with or without packs. A
`sub`/`spot` with the locality's own name, or that is the labelling node of an admin area
containing the point (the city node "New York" under the borough of Manhattan), is
skipped; so is a `spot` with the `sub`'s name.

The precise rules (distances, tie-breaks, the binary format and the manifest) are
normative in `tools/geopack/README.md`, with conformance vectors in
`tools/geopack/vectors.json` that every client must pass, on the same model as the
gazetteer's.

**Why these choices.** Measured on a real library of about two thousand geotagged
photos across eight regions in four countries, and on a 2 km grid over one region:

* Today's town differs from the containing administrative area for 61–100% of photos,
  depending on the region. Most are improvements: a hamlet's photos go to its commune,
  Port-Cros goes to Hyères (which it belongs to), and a merged commune's old name comes
  back as the village under the new one.
* **Protected areas are not filtered.** Filtering by IUCN class dropped real places that
  OSM doesn't classify (a US state park, a protected stretch of coast) and a few
  well-known UNESCO zones. Unfiltered, no photo fell in more than one area on average,
  and ordering does the rest without any per-country rules.
* Big islands contain everything near them ("Manhattan Island", "Long Island"), hence
  the "less than half the locality" rule.
* Region packs come to 0.2–2.3 MB per French region at 15 m simplification, but 51 MB
  for all of France and 10–21 MB for Quebec, Norway or British Columbia, which have no
  smaller extracts. Decoded whole on a phone, the France pack needed about 300 MB of
  memory against a 192 MB limit. Hence tiles (decided 2026-11-21): the set is cut into
  tiles of at most about 1 MB on a fixed world grid, so a photo costs one tile, a few
  hundred KB to download and a few MB decoded, wherever it is. On the same library, the
  photos in the seven largest regions touch about 40 tiles, roughly 17 MB, against 137 MB
  for the whole region packs.

**Delivery.** Packs are not bundled with the app. The instance serves them from its
`web` bucket, through CloudFront's default behavior (no new behavior, no auth, like the
discovery document):

```text
https://<domain>/geo/manifest.json          Cache-Control: max-age=300
https://<domain>/geo/<set>/<key>.bin        Cache-Control: max-age=31536000, immutable
```

**Tiles named by grid square** (decided 2026-11-21). The builder merges the operator's
regions (an entity in two extracts is taken from the region listed first) and cuts the
result on a fixed quadtree over the world: a tile's key is its square's path down the
tree, one digit 0–3 per level, computed from the coordinates alone. Each tile holds
everything within 5 km of its square, clipped to that, which is more than any lookup rule
reaches, so the lookup in a point's tile gives the same result as over the whole set. A
square is split while its tile is over about 1 MB, so dense areas get small squares and
empty ones big squares. A client computes the photo's key and takes the one tile in the
manifest whose key is a prefix of it: one download, one small tile in memory, no choice
among overlapping packs, and a photo just across a border no longer pulls in the whole
neighbouring country. Naming by square, rather than listing bounding boxes, also scales:
a client can find the tile for a point with no search, and a planet-sized set could
later be served without listing every tile up front.

The set id changes whenever the set's contents do (the builder defaults it to the date
plus a digest of builder, tiler, regions and extracts): a photo placed while no tile
covered it carries `osm@<old set>`, so publishing a set that adds its region makes a
re-geocode redo it. The manifest lists the set id and each tile's key, size and sha256.
A client fetches it before geocoding (revalidated every five minutes), then downloads
and caches the photo's tile. A client that can't get it (offline, or a failed download)
falls back to the gazetteer-only `src`, so that a later re-geocode can find and redo the
photo. No manifest (403/404, the default) means no tiles: the gazetteer alone, as before.

Fetching a tile tells the instance roughly where a photo is: within a square of a few
to a few hundred kilometres. It already knows the region from `place.region` and the
commune from `place.locality`. Nothing goes to a third party: the operator builds packs from
Geofabrik extracts on their own machine and publishes them to their own bucket
(`docs/ops/geo-packs.md`). Which regions to build is the operator's choice, kept in
`private/`, since the list says where its users go.

**Licence.** The packs are a derivative database of OpenStreetMap, under ODbL 1.0. The
instance must offer them under ODbL with attribution, which serving them publicly from
`/geo/` with the manifest's attribution field does. The app's About screen credits
OpenStreetMap contributors alongside GeoNames.

**Known limits.**

* The admin level used as `locality` varies between countries, so granularity varies:
  a commune, a council area or a county. `sub` usually fills the gap ("City of
  Edinburgh › Balerno").
* A Geofabrik extract drops boundaries that cross its edge: the Scotland extract has no
  Dumfries and Galloway. Building from a bigger parent extract avoids it.
* 15 m simplification moves borders slightly: on a 2 km grid over Provence, 0.26% of
  points changed commune at 25 m.
* Country and region come from the gazetteer's nearest place, so a photo near a border
  can still get a neighbouring country's region (open question 6(a)).

**The `place` object.** Every field is shown here for its shape; no single photo has all
of them (`sample-data.md` A12 and A13 are real combinations).

```text
place  { cc:       "FR",
         region:   {id: "FR.84", name: "Auvergne-Rhône-Alpes"},   gazetteer
         locality: {id: "r100101", name: "Chamonix-Mont-Blanc"},    pack, else the gazetteer's town
         sub:      {id: "n200202", name: "Argentière"},              pack only
         spot:     {id: "n300303", name: "Le Planet"},            pack only
         areas:    [{id: "r400404", name: "Réserve naturelle des Aiguilles Rouges"}],
         feature:  {id: "r700707", name: "Lac de la Muzelle"},               pack only
         src:      "osm@2026-11-19;geonames-cities500@2026-11-13" }
```

Every field but `cc` and `src` is optional. `areas` holds 1–3 entries when present.

**One `PLACE` facet per named level.** `locality`, `sub`, `spot`, each of `areas` and
`feature` each write an `F#PLACE#<id>` facet and count towards an `L#<id>` vocabulary
row, so "Argentière" or "Écrins" is found by the same search as "Chamonix-Mont-Blanc". A photo has
at most seven. The vocabulary row records which level it is (`kind`) and, for `sub`,
`spot` and `feature`, the locality's name (`within`), so search can show "Argentière,
Chamonix-Mont-Blanc". Decided by the user on 2026-11-19, over separate facet types per level (which
would let the server filter by kind, at the cost of a new type in every client) and over
keeping the finer levels display-only (which would make "photos in the Écrins"
unsearchable).

**Validation.** `place` is client-asserted input crossing the trust boundary, like the
rest of the extracted metadata. `POST /uploads` and `PUT /photos/{photoId}/location` check
that:

* `cc` matches `^[A-Z]{2}$`;
* the region id, when there is a region, matches `^[A-Z]{2}\.[0-9A-Z]{1,20}$` and its
  prefix equals `cc`;
* the locality id matches `^[0-9]{1,12}$` (GeoNames) or `^[nwr][1-9][0-9]{0,14}$`
  (OpenStreetMap); the `sub`, `spot`, `areas` and `feature` ids match the OpenStreetMap
  form;
* `areas` is a list of 1–3 entries;
* no id appears twice within one place;
* names are 1–200 characters with no control characters;
* `src` is at most 64 characters.

The server can't check `place` against the coordinates, which it never sees.

A `locality` may come without a `region`. 458 `cities500` places in 66 countries and
territories (Stanley in the Falklands, most of Lesotho) have no GeoNames admin1, so the
conforming lookup returns `{cc, locality}` for them. Requiring a region would force
clients to drop the town, or the gazetteer to invent a region. Such a place writes
`F#COUNTRY#` and `F#PLACE#` facets and no `F#REGION#`, and its `L#` vocabulary row has no
`regionName`. Decided by the user on 2026-11-13 (open question 6(d)).

**Coordinates.** Stills: EXIF `GPSLatitude`/`GPSLongitude` with their refs (all four,
or none), and `GPSAltitude` only with `GPSAltitudeRef`. Video: the container's ISO 6709
string (`MediaMetadataRetriever.METADATA_KEY_LOCATION` on Android; the keys+ilst entry,
`©xyz` or `loci` in the importer), decimal-degree form only. A non-finite or out-of-range
value is no location, and so is exactly (0, 0): that is what a placeholder or a redacted
GPS block (a read without `ACCESS_MEDIA_LOCATION`) decodes to, never a real fix in
practice. With `stripLocationOnUpload` on, a client discards any coordinates outright,
which also covers a file type it has no stripper for.

**Ingest precedence.** `place` is set when an asset is created. A later-attaching rendition
fills it only if the asset has none ("improve, never replace", as with `takenAt`). For a
RAW+JPEG pair, both files usually carry the same GPS anyway.

**Manual update.** The same procedure runs for one photo (the Android detail screen's
"Update location") or for a whole library (`modify_media.py location --all`, on a
laptop):

1. Decrypt `exifEnc`.
2. Take its coordinates if present. Otherwise read them from the primary rendition's
   original: from a local copy if one is at hand, else by downloading and decrypting it.
3. Geocode.
4. `PUT /photos/{photoId}/location`. When step 2 had to read the original, the request
   carries a re-encrypted `exifEnc` with the coordinates added, so the original is never
   needed again.

No coordinates anywhere: the app's single-photo "Update location" sends `place: null`,
which clears a stale place; the user asked about that one photo and sees the result. The
laptop's whole-library run keeps the stored place instead (decided 2026-11-20), since it
can't be re-derived and may have been set by hand (`locate_missing.py`); without that, every
re-geocode after a new pack set changes `src` would erase hand-set places.
`--clear-without-gps` opts back in to clearing. An original the
tool can't read is an error, not "no coordinates", so it never clears anything: the
laptop script reads JPEG, HEIC/HEIF and MP4/MOV originals but not RAW, so a RAW-primary
asset with nothing in `exifEnc` is reported as an error. The whole-library
run is a laptop script rather than an in-app worker because it can reach every asset's
original, not only the ones still on the phone. It runs on mains power and a fast network,
and it reuses `tools/import-from-local`'s existing authenticated, key-holding client.

**Strip-on wins.** With `stripLocationOnUpload` on:

* no coordinates reach extraction (see below), so no `place` is ever produced;
* the app hides "Update location";
* the script refuses unless explicitly told to ignore the setting.

Turning the setting on later affects **future uploads only**, the same as it does for the
originals' own GPS tags. Places already stored stay until removed. A bulk "remove stored
locations" action is not built yet.

**What place search can't do.**

* It can't find places neither the gazetteer nor a pack names: streets, venues,
  buildings. Without a pack covering the photo, it only knows towns.
* Names are GeoNames' primary spelling, or OSM's `name` tag (the local-language name),
  plus the viewer's own localized country names. Not every language's spelling of every
  place is included, because that would multiply the data size.
* It can't do "within 5 km of here", which needs plaintext coordinates (above).

### Stripping location on upload

Encrypting `exifEnc` protects GPS from AWS, but it does nothing for the *owner's own*
copy: the original rendition is encrypted whole-object/streamed as-is, so whatever GPS
tags the source file carries in its own EXIF segment are still in there, recoverable by
anyone who ever gets the plaintext back — a future export, a shared device, a compelled
disclosure of the master key. Some owners will want their backup to simply never carry
that data, independent of who could theoretically decrypt it.

`stripLocationOnUpload` is a boolean on `#SETTINGS` (default `false` — preserving is the
less surprising default, and GPS is already outside AWS's reach either way). It is
**owner-level, not per-device** — deliberately, unlike the Sync section's network/
charging settings: those are genuinely per-device (a tablet's data plan isn't a phone's),
but "does this library retain location" is a property of the library, and a setting a
freshly-enrolled device could silently default the wrong way on is not one worth making
per-device. Every client reads it from `#SETTINGS` (`GET /settings`, see `api.md`) before
each upload, the same way it already reads `homeTz`.

**Mechanism, images.** When the setting is on, the client makes a copy of the file —
the original on device is never opened for writing, only for reading — and removes the
GPS IFD tags (latitude/longitude/altitude/timestamp/direction/etc., the full tag set
`androidx.exifinterface` exposes under `TAG_GPS_*`) from that copy before anything else
happens to it. That stripped copy, not the original, is then what gets EXIF-extracted,
what gets stream-encrypted, and what gets PUT as the original rendition. The temporary
copy is deleted once the upload attempt for that file finishes (success or failure) and
is never itself uploaded, backed up, or left on disk.

Doing the strip *before* extraction, rather than extracting first and then filtering the
result, is what makes "location information must not be set in DynamoDB for the image
either" true by construction rather than by a second checklist: `ExifBlob` is built from
whatever `ExifExtractor` reads off the stripped copy, and the stripped copy has no GPS
tags to read. `gpsDateTimeUtc` and the coordinates come back `null` and never get written
to `exifEnc`. The geocoder runs on those coordinates, so no `place` and no location facets
are produced either. And rung 3 of the offset ladder (below) is correctly unreachable for
that photo — not filtered out afterward, just never produced. Thumbnails are unaffected either way: they
are freshly re-encoded from decoded pixels (`Bitmap.compress`), never copy EXIF through,
so they carry no location with the setting on *or* off.

**Mechanism, video.** MP4/MOV have no EXIF segment — location lives in ISO-BMFF
("box") structures instead, and phones don't agree on which: Android's own camera
writes the 3GPP **`loci`** box (`moov/udta/loci`); an iPhone-shot `.mov` more commonly
carries it as QuickTime's **`©xyz`** box (`moov/udta/©xyz`) or, in newer files, as an
entry in the `moov/meta` **keys+ilst** metadata scheme, keyed by
`com.apple.quicktime.location.ISO6709`. All three end up in a mixed-device household,
which is exactly this app's target user, so all three are in scope.

The client walks the box tree (every ISO-BMFF box is `[size][type][payload]`,
recursing into container boxes: `moov` → `udta`/`meta`, `meta` → `keys`/`ilst`) purely
to find the *boundaries* of a matching box — it never needs to parse or reconstruct a
location box's internal fields, only to locate one. Once found, it overwrites the
box's entire payload with zeros and relabels its type as `free` (a type ISO-BMFF
reserves for exactly this — padding readers must ignore), leaving the box's declared
size, and therefore every other box's offset and the file's total length, completely
unchanged. Because nothing shifts, sample-offset tables (`stco`/`co64`, which point
into `mdat` by absolute file position) never need recomputing regardless of whether
`moov` sits before or after `mdat` in this particular file — the one property that
makes this simple enough to hand-roll rather than needing a full re-mux. The `keys`+
`ilst` case is the one place internal fields *are* read: `ilst`'s children are
anonymous, referenced only by matching their 1-based position to `keys`' own list, so
finding the right key name is what identifies which numbered `ilst` child to zero.

This covers the two schemes real-world phone encoders actually use, not every
conceivable one — a named, honest limit on a hand-rolled parser rather than a
re-muxing tool like ffmpeg's `-map_metadata -1` would have. An encoder that hides
location a fourth way passes through unstripped, silently, the same shape of risk any
format-specific parser carries for a format it wasn't built against. Worth reducing
with a real fixture set (an Android-recorded MP4, an iPhone-recorded `.mov`, at least
one third-party camera/app export) rather than assuming coverage.

**Scope.** Images (JPEG/PNG/WebP/HEIC, via `androidx.exifinterface`) and MP4/MOV video,
via the box editor above. Still out of scope: RAW (already out of scope for the phone
client entirely — see "The phone will not handle RAW") and any other container family
(WebM, AVI) — narrow enough that nothing on the phone's own upload path currently
produces them.

**Settings copy.** The toggle's own description must say plainly that the *original on
this device is never touched* — only the uploaded copy has its location removed —
since "strip location" read the other way sounds like it edits the photo in the
gallery app. It must also say that the switch affects future uploads only, so places
already stored for earlier photos stay (see "Location", "Strip-on wins"). Get this wrong and either an owner is needlessly afraid to turn it on, or
one who wanted their on-device copy scrubbed too is misled into thinking this setting
did that.

### `contentHash` is HMAC'd

Dedup needs a stable hash of the *plaintext*, but a raw SHA-256 handed to DynamoDB
would let anyone with table access confirm whether you hold a specific known image —
a real leak even under "metadata is visible". Keying it as
`HMAC-SHA256(hashSecret, plaintext)` keeps dedup working exactly as before while
making the value meaningless outside your own library.

The hash secret is a third key, and the constraint that shapes it is that **it must
survive master key rotation unchanged**. Deriving it from the master key is the obvious
move and is a bug: every `HASH#` pointer in the table would become unreachable the
moment the master key rotated, silently breaking dedup and orphaning the purge
tombstones. So it is its own random 256-bit key, generated once by the first client and
wrapped by the master key exactly as a DEK is — `encHashSecret` on `#SETTINGS`, with
`hashSecretKeyId` recording the wrapping version so the rotation sweep picks it up
alongside the photos. The value itself never changes.

The server stores it and never unwraps it, which is why the attribute is written at
enrolment by the client rather than by the bootstrap that creates the settings item.

### Labelling, if Rekognition ever happens

Rekognition needs plaintext and cannot read S3 ciphertext, so using it means a
transient decrypt path — handing bytes to a Lambda that calls Rekognition and persists
nothing. That's a genuine, if narrow, hole in the perimeter, and it's why the decision
can stay open: the schema doesn't care who produced a label. `labelSrc` on each `LABEL`
facet records the producer, so client-side or home-side labelling (the digiKam route,
which keeps the perimeter intact) writes identical items through the same path, and a
later change of engine can find and replace exactly its own output.

If you later decide Rekognition is worth it *and* the transient decrypt isn't, the
fallback is SSE-KMS with your own CMK — AWS-side encryption where Lambda and
Rekognition can read normally. That restores server-side thumbnails and EXIF too, but
it concedes plaintext access to AWS. It's the fork worth being explicit about; this
design takes the other branch.

## Key custody and enrolment

The master key is a random 256-bit key, generated once per owner, which exists only to
wrap per-photo DEKs. It never leaves a client in plaintext. Every route to it — a
phone, a browser, the recovery code — is just a *wrapping*, and they're all one item
type.

### Key wrapping items

| | Attribute | Value |
| --- | --- | --- |
| PK | `pk` | `O#<ownerId>#KEYS` |
| SK | `sk` | `W#<wrapId>` |

```text
wrapId        01K3…                    # ULID
kind          device | passkey | recovery
label         "Pixel 9" | "Firefox on desktop" | "Recovery code"
masterKeyVer  mk-3                     # which master key version this wraps
rotatedAt     2026-03-14T08:02:11.000Z # when that version was minted
wrapAlg       AES-KW | RSA-OAEP-256 | ECDH-ES+AES-KW
wrappedKey    <b64>
epk           <b64>                    # ECDH-ES+AES-KW only — the ephemeral public key
credentialId  <b64>                    # passkey only
prfSalt       <b64>                    # passkey only
kdfSalt       <b64>                    # recovery only
kdfParams     { alg: argon2id, m: 64MiB, t: 3, p: 1 }   # recovery only
createdAt / lastUsedAt                 # UTC
```

One partition per owner, so the settings screen lists every enrolled device in a single
`Query`. KDF params are stored per item rather than globally, so they can be raised for
new enrolments without invalidating an existing recovery code.

**Invariant: at least two wrappings exist at all times, and one is the recovery code.**
That's what makes a lost phone or a wiped browser profile an inconvenience rather than
a catastrophe.

### Android

Android Keystore holds an EC-P256 keypair that is non-exportable by construction,
optionally gated behind biometrics. The master key is wrapped to its public half via
ECDH-ES+AES-KW (`kind: device`) — an ephemeral keypair, ECDH against the enrolled
public key, HKDF into a KEK, then AES-KW, with the ephemeral public key stored as `epk`
alongside the wrapping. See "Master key wrapping" in `crypto-format.md` for the exact
bytes.

This was originally RSA-OAEP-256, wrapping directly with no `epk`. Real-device testing
(plan step 2.4a) found a Keystore-resident RSA key's decrypt operation refuses the
mandated MGF1-SHA256 parameter outright, on real hardware, independent of StrongBox
availability — not a schema question, a "this route does not work" one. See the
resolved open question 1 for the full account.

### Web

The browser has no single store that is both hardware-backed *and* survivable, so the
web client uses three mechanisms, each covering the others' gap.

**1. Steady state — silent unlock.** WebCrypto can generate a key with
`extractable: false`, producing a `CryptoKey` whose raw bytes JavaScript can never
read, and the object itself is structured-cloneable into IndexedDB. So the browser
holds an origin-bound, non-readable unwrapping key that survives reloads. On load it
fetches this browser's `W#` item and unwraps the master key into *another*
non-extractable `CryptoKey`. Since `unwrapKey` can also produce non-extractable DEKs,
raw key material is never a readable JS value at any point in the chain.

**2. Enrolment — passkey PRF.** WebAuthn's `prf` extension returns a stable
per-credential secret from the authenticator: hardware-backed, synced by the platform
passkey store, and — unlike IndexedDB — untouched by clearing site data. Used as a KEK
for a `kind: passkey` wrapping, it makes the web equal to Android: touch to unlock.
Support is broad by now (Chrome, Safari 18+, Firefox) but not universal, hence the
third mechanism. This is also the piece that should help with the SSO-persistence
problem — a passkey outlives an OIDC session by a wide margin.

**3. Fallback — recovery code.** Argon2id over the code yields a KEK that unwraps the
master key. Slow and manual, but it works in any browser, including one you've never
used before, and it's the path when PRF is unavailable or the passkey lives on another
device.

#### Browser floor

Target Firefox, Chrome and Safari, all current. PRF is a property of
browser × OS × authenticator, not of the browser alone, so the constraints are:

* **Firefox ≥ 139** for platform authenticators, **≥ 148** for full correctness
  (Windows Hello on both create and authenticate). This is the highest floor of the
  three and the one to verify per machine — Firefox's PRF path leans on the OS platform
  authenticator, which is thinnest on Linux.
* **Chrome** is the most complete implementation across platforms.
* **Safari** since macOS 15 for platform authenticators. Open WebKit bugs affect PRF
  with CTAP2 security keys on recent versions.

**Hardware security keys are effectively Chrome-only for PRF.** If a YubiKey was ever
part of the plan, it isn't a portable unlock path — design around platform and synced
passkeys (iCloud Keychain, Google Password Manager, Windows Hello).

#### If 1Password is the passkey provider

1Password can hold passkeys, which would normalise behaviour across all three browsers
in one step — attractive given it's already in use. Two things to check first:

1. There is a reported spec-compliance issue with PRF in the 1Password browser
   extension. Verify it produces stable, correct PRF output before depending on it,
   because a provider that silently returns different bytes locks you out of your own
   library.
2. More importantly: if 1Password holds *both* the PRF passkey **and** the recovery
   code, the two-wrapping invariant is satisfied on paper but not in practice — both
   routes sit behind one vault, and the library inherits exactly its blast radius.
   Keeping the recovery code somewhere genuinely independent restores the property the
   invariant is there to provide.

In practice: first visit in a browser goes through passkey or recovery code, then
generates a non-extractable device key and writes a new `W#` item. Every later visit is
silent.

**Storage eviction is expected, not exceptional.** Browsers evict IndexedDB under
storage pressure and wipe it with site data. Call `navigator.storage.persist()`, but
design for it to fail — eviction simply drops that browser back to the enrolment path.
It is never data loss, because of the rule that makes this safe: **the browser's device
key must never be the only wrapping of the master key.**

**Service worker.** Since the grid fetches ciphertext, a service worker intercepting
image requests and decrypting in flight is the natural design — it keeps `<img src>`
working unchanged. Service workers are killed and restarted freely, so the SW must be
able to re-unwrap silently on every start, which is exactly what the non-extractable
IndexedDB key provides. Never persist the unwrapped master key; always re-derive it.

### Recovery code

**26 Crockford base32 characters: 125 bits of entropy, plus a check symbol**, grouped
for transcription (`XXXXX-XXXXX-XXXXX-XXXXX-XXXXXX`). **Mandatory at enrolment** —
signup is not complete until the user has confirmed the code back, since there is no
support path afterwards.

125 bits rather than a round 128 is a consequence of generating the code one character
at a time instead of bit-packing a random integer, and it is not a security question.
The margin is absurd either way: strip Argon2id out entirely, assume an ASIC farm at
10^14 guesses a second, and 2^125 still takes 10^15 years. Chasing the round number
costs something real — 128 bits needs 26 characters, which hold 130, so you are packing
128 bits into a 130-bit space and three quarters of the possible final characters become
unreachable. Implementations then disagree about whether a code is malformed, which is
precisely the drift the conformance vectors exist to prevent.

**The 26th character is a check symbol instead**, which is worth far more than three
bits of entropy. It catches every single-character error and every length error locally
and instantly — before the client spends a second on Argon2id and comes back with
"that didn't work". In a system with no support path that distinction matters: "you
typed it wrong" is a different message from "this is the wrong code, or your library is
unrecoverable", and without a checksum the client cannot tell them apart. It also gives
the enrolment confirmation step something to check against short of a full unwrap.

It is not a security boundary — an uncaught error just falls through to the KDF and
fails there, as it would anyway. `crypto-format.md` fixes the check symbol's
computation and the normalisation rules, which matter more than the bit count:
uppercase, strip the hyphens, and map `I`/`L`→`1` and `O`→`0`, so that a code
transcribed by hand still unwraps.

Two copies: 1Password, and the OS keychain on the laptops — with the laptops backed up,
and the 1Password vault itself backed up to those laptops. The copies aren't fully
independent (a laptop typically has the vault on it too), but the redundancy is real
and the failure that matters — losing one device — is covered several times over.

Beyond that this is the user's responsibility, and deliberately so. There is no
support path, no reset link and no recovery on our side; that's what "AWS never sees
the key" costs, and pretending otherwise would be worse than saying it plainly.

**The independent photo copy is the real recovery story**, though, and it changes the
threat model more than the code does. An unencrypted copy of every photo outside this
system, itself backed up, means losing the master key stops being catastrophic: the
photos still exist, and what's lost is the cloud copy's usefulness, not the archive.
It's what keeps the archive from being hostage to one AWS account, and — see the
storage section — it's what makes changing the thumbnail ladder possible at all.

That copy is a design assumption, not a nice-to-have. Several decisions here lean on
it: key loss being survivable, derivative regeneration being feasible, and the archive
outliving the AWS account.

### Revocation

Deleting a `W#` item stops that device from unwrapping *future* master key versions,
but a device that already unwrapped the master key still knows it. Real revocation is
therefore a master key rotation: generate a new one, re-wrap every photo's `encDek`,
write fresh `W#` items for the remaining wrappings, delete the revoked one.

Cheap in the sense established above — no S3 traffic, no re-encryption of image bytes —
but it is one DynamoDB write per photo, driven by a client that holds both the old and
new master keys, with `encKeyId` as the resume cursor. See "Key rotation is cheap" for
why the server cannot run it.

## Establishing `takenAt`

`timelineSk` is built from `takenAt`, and a sort key can't be null, so every photo needs a
timestamp even when EXIF has none. First hit wins; the winner is recorded in
`takenAtSrc`:

| | Source | `takenAtSrc` |
| --- | --- | --- |
| 0 | Manual correction (`PATCH /photos/{photoId}`, api.md) | `manual` |
| 1 | EXIF `DateTimeOriginal` | `exif` |
| 2 | Client filesystem mtime, supplied at upload | `file-mtime` |
| 3 | S3 object `LastModified` | `s3-mtime` |
| 4 | `uploadedAt` | `upload` |

Rung 0 isn't part of the automatic ladder above it — nothing at ingest or attach time
ever produces `manual`, and a fresh upload can never land there. It exists only for a
human explicitly overriding whatever the ladder decided, after the fact, and it
outranks every other rung permanently (`paths.ts`'s `TAKEN_AT_SRC_RANK`): a later
rendition attach may still *improve* an automatic answer, but must never overwrite a
deliberate correction just because its own EXIF disagrees — that would defeat the
point of the correction. See "Manually correcting takenAt" below.

Rung 2 does the work that "fall back to S3 `LastModified`" implies. Since the client
encrypts before upload, the S3 object is created at upload time — its `LastModified` is
`uploadedAt` wearing a different hat, and a photo from 2009 would land in the timeline
as if taken today. The original file's mtime is knowable only on the device, so the
client reads it and sends it with the metadata write. Like the rest of the client's
metadata, it's untrusted: reject timestamps in the future or before ~1990.

Rung 3 only differs from rung 4 for objects that arrive in S3 without going through the
client API — a bulk backfill, or a home-side sync pushing directly. Worth
keeping distinct for exactly that path.

Rungs 2–4 are absolute instants (epoch-based), so `takenAt` is exact even when it's a
fallback; only the *display* offset is a guess. Note that a photo resolved this way has
no EXIF, so the offset ladder below skips straight to rung 4 or lower.

The UI should render anything other than `exif` as an approximate date. Ordering stays
total and pagination stays correct regardless, which is the point of never leaving it
null.

## Resolving the UTC offset at ingest

Since `takenAt` is stored in UTC but EXIF `DateTimeOriginal` is naive local time, the
ingest lambda resolves an offset. Priority order, first hit wins, and the winning rung
is recorded in `tzSrc`:

| | Source | `tzSrc` |
| --- | --- | --- |
| 0 | Manual correction (`PATCH /photos/{photoId}`, api.md) | `manual` |
| 1 | Upload-supplied offset, `offsetMode=force` | `upload-forced` |
| 2 | EXIF `OffsetTimeOriginal` (2.31+, most phones and recent cameras) | `exif-offset` |
| 3 | GPS delta | `gps` |
| 4 | Upload-supplied offset, `offsetMode=fallback` (the default) | `upload` |
| 5 | Device default, from the device config item | `device` |
| 6 | Owner's `homeTz`, resolved against the photo's local date | `owner-default` |
| 7 | Assume UTC | `assumed-utc` |

**GPS delta** (rung 3): `GPSDateStamp`/`GPSTimeStamp` are recorded in UTC, so
`DateTimeOriginal − GPS UTC`, rounded to the nearest 15 minutes, recovers the offset.
Covers most geotagged photos predating EXIF 2.31. Unreachable when the owner has
`stripLocationOnUpload` on — see "Stripping location on upload" — since the GPS tags
this rung needs are removed from the client's working copy before extraction even
runs; those photos fall straight through to rung 4 or lower, same as a photo with no
GPS at all.

### Upload-supplied offset

The call that mints the presigned upload URL accepts an optional `tzOffsetMin` plus an
`offsetMode` of `fallback` (default) or `force`. Both are stashed on the pending
`#META` item (`status: processing`) for the ingest lambda to pick up from the S3 event.

The two modes exist because the parameter has two quite different uses, and collapsing
them into one priority slot makes one of them a footgun:

* *"This batch is from my old camera that has no clock zone"* — a hint, and correct
  EXIF should still beat it. That's `fallback`, and it's the default precisely so a
  bulk upload can't silently clobber good per-file EXIF with one batch-wide guess.
* *"My camera's clock was set wrong for this whole trip"* — an override, and it must
  beat EXIF, because the EXIF is what's wrong. That's `force`.

### Device defaults

Rung 5 reads the device config item keyed by the photo's `deviceKey`. It sits *below*
EXIF and GPS because it's a standing guess about a body, not evidence about a frame,
but *above* the owner default because it's the more specific of the two guesses — which
is the point when a DSLR lives at home in one zone and a phone travels.

Devices are auto-registered on first sight with no offset, so configuring one is a
matter of filling in a device that's already listed rather than typing an identifier.

### Retroactive correction

Because `tzSrc` records which rung won, setting or changing a device default can
correct precisely the photos that were guessed: query `facet_gsi` for
`O#<owner>#F#DEVICE#<deviceKey>` (access pattern 7), keep the ones whose `tzSrc` is
`device`, `owner-default` or `assumed-utc`, and leave anything resolved from `exif-offset`,
`gps` or an explicit upload override alone. No library-wide reprocessing, and no risk
of trampling a better answer that was already found.

Note this rewrites `takenAt`, and therefore `timelineSk` and every affected photo's facet
items — see the last known limitation below. It's bounded to one partition per photo
and should run as a batched background job, not inline in the settings request.

### Manually correcting `takenAt`

Not every wrong date is a timezone guess a device default can retroactively fix —
a camera with no clock set at all, or an import tool's filename-parsed fallback
that got the wrong convention, produces a `takenAt` that's simply wrong, not just
offset. `PATCH /photos/{photoId}` (api.md) takes a new `takenAt`/`tzOffsetMin`
directly, for one photo at a time, and applies unconditionally — unlike the
device-default correction above, there's no ladder check gating it, because a
human specifying an exact new value *is* the authority here. Sets both
`takenAtSrc` and `tzSrc` to `manual`, the one rung both ladders rank above every
automatic source (`paths.ts`'s `TAKEN_AT_SRC_RANK`) — otherwise a later-attached
rendition's own EXIF could silently clobber the correction on the very next
upload, which would make the fix temporary in a way nothing would surface.

Same shape as the last known limitation below: one partition, one transaction,
rewrites `#META`, `timelineSk`, and every facet item's own `takenAt`/`facetSk`.
Also moves the photo's histogram bucket (pattern 15) from the old local day to
the new one — but only for a live asset; a trashed one was already removed from
the histogram by trash.ts; touching it again here would double-count.

## Interoperability

Scripts and tools in other languages — Python, Go, whatever a home server runs — must be able
to import and export. Two consequences.

### Third parties use the API, not the datastore

Tempting to hand a script AWS credentials and let it write DynamoDB directly. Don't.
Identity assignment, stem grouping, pointer transactions and the trash rules are server
logic, and a second implementation of them will drift from the first — the same
argument that put grouping on the server rather than the client. Direct datastore
access also means distributing credentials that can read every partition.

So there is one HTTP API, and a reference CLI over it. An importer is then a script
that authenticates, encrypts locally, and PUTs to presigned URLs — the same path the
Android app takes, with no privileged position.

### The crypto format is a published spec, not a shared library

**Kotlin Multiplatform is the wrong tool here.** It lets one Kotlin codebase target
JVM, native, JS and WASM, which would cover Android plus a Kotlin web client — but it
does nothing for Python or Go. Sharing code only helps the platforms your language
reaches, and the requirement is broader than that.

The portable answer is a written format specification that any language can implement,
which reinforces the choice already made in "Chunked encryption": **Tink's
`AES256_GCM_HKDF_1MB` framing**. Tink ships Java, Python, Go, C++ and Obj-C
implementations, so Android, a home-side Python importer and a Go CLI all get a
correct implementation without writing crypto. Only the browser hand-rolls it over
WebCrypto, because Tink's JavaScript implementation is unmaintained.

That specification is `crypto-format.md`. **It is authoritative over this document
wherever the two describe bytes** — this one argues for properties, that one fixes the
layout, and where prose here drifts from the spec it is this document that is wrong.

**Commit conformance test vectors generated from Tink.** Every implementation decrypts
the same fixtures in its own test suite. Without that, format drift surfaces years
later as a photo nobody can open — and no amount of shared Kotlin would have covered
the Python case anyway.

## Trash and deletion

Deleting is soft by default, with a retention window (`trashRetentionDays` on owner
settings, default 30) after which a sweep purges for real.

### Trashing reuses timeline_gsi

Soft-delete doesn't add an index or a filter. It **rewrites `timelinePk`**:

| State | `timelinePk` | `timelineSk` |
| --- | --- | --- |
| live | `O#<ownerId>` | `<takenAt>#<photoId>` |
| trashed | `O#<ownerId>#TRASH` | `<deletedAt>#<photoId>` |

An item has exactly one `timelinePk` value, so it is in the timeline or in the trash and
never both — the mutual exclusion is structural rather than enforced by a filter. The
timeline query is completely unchanged, and a trashed asset disappears from it the
instant the write lands.

The trash listing is then the same query against a different partition, newest-deleted
first. Sorting by `deletedAt` also makes the purge sweep a range query: everything with
`timelineSk < now − retention` is due.

Facet items get `facetPk` and `facetSk` **removed** rather than rewritten, since there's
no useful "search the trash by label" case. Removing the attributes drops them out of
facet_gsi entirely — the sparse-index property again.

```text
# on trash
UPDATE #META  SET timelinePk = O#<owner>#TRASH,
                  timelineSk = <deletedAt>#<photoId>,
                  deletedAt = <now>, deletedBy = <deviceLabel>
UPDATE F#…     REMOVE facetPk, facetSk        # one write per facet item
```

A note stays on `#META` and its `N#` search row is deleted, in the same transaction, so a
trashed photo never matches a note search (see "Notes").

Restore is the exact inverse, recomputing `timelineSk` from the still-present `takenAt`.
Both directions cost one write per facet item — the same order as the `takenAt`
correction already described, bounded to one partition, and rare.

### Pointers stay put

`STEM`, `PATH` and `HASH` pointers are **not** removed on trash. The path stays
reserved, which makes restore trivial and gives a re-upload to the same path a clear
"that path is in the trash" error rather than a silent collision on restore.

The `HASH` pointer needs more care. A re-imported file whose hash matches a *trashed*
asset must not silently resurrect it — a home-side sync pushing the whole local library
would otherwise undelete the entire trash in one pass, which is a spectacular way to
lose a deletion. So a hash hit on a trashed asset is a conflict, and re-adding requires
explicit intent: a `reAddDeleted` flag on the upload call, defaulting to **false**. A
person re-adding one photo passes it; a bulk sync never does.

### Purge tombstones

That guard has a hole with a 30-day fuse. The common case — delete from the archive,
keep the file on the phone — works fine while the asset is in the trash, because the
`HASH` pointer is still there to be recognised. Once the purge removes it, the next
sync sees an unknown file and dutifully re-uploads it. The photo comes back a month
after being deleted, which is precisely the behaviour deletion is supposed to prevent.

So **purge does not delete the `HASH` pointer, it converts it to a tombstone**:

```text
pk    O#<ownerId>#HASH#<hmac>
sk    #PTR
kind  purged            # was: live, with photoId + renditionId
purgedAt  <UTC>
expiresAt 1818640811    # epoch seconds, the TTL attribute; retention past the
                        # LAST attempt, not past purgedAt
blockedAttempts 3       # re-uploads refused, across trash and purge
lastAttemptAt   <UTC>   # each attempt bumps these and pushes expiresAt out
lastAttemptBy   "home-server"
```

Ingest treats a tombstone hit as "deliberately deleted, skip" unless `reAddDeleted` is
set — the same flag, covering both the trashed and purged cases. Silent *on the wire*,
since an automated sync has nowhere useful to put an error, but never silent in the
library: the attempt is recorded and surfaced. See below.

`PATH` and `STEM` pointers *are* deleted on purge. The asymmetry is deliberate: a path
is a name and should become reusable, while a hash is content identity and is exactly
what you don't want back.

#### Tombstones expire, and blocked attempts are surfaced

A tombstone kept forever is a permanent record that specific bytes passed through this
library. The hash is HMAC'd, so table access alone reveals only that deletions happened
and when — an attacker cannot test a candidate image against it. The exposure is
*deferred*: if the `hashSecret` is ever obtained, every tombstone becomes a confirmable
record of past possession. That is a real cost to carry indefinitely for a guard whose
job is finished once the source file is gone.

So tombstones expire, on a **DynamoDB TTL** — which fits cleanly here and nowhere else
in this design, because a tombstone has no S3 object behind it, so expiring one leaves
nothing orphaned. `tombstoneRetentionDays` on owner settings, default 365.

What makes the expiry safe is that **the user is warned before it can hurt them**:

* Every blocked re-upload bumps `blockedAttempts`, `lastAttemptAt` and
  `lastAttemptBy` on the pointer — during the trash window and after purge alike. It's
  a write to an item that already exists.
* The trash UI surfaces it: *"3 attempts to re-upload this from home-server — delete it
  there too, or it returns."* A silent skip is the correct wire behaviour and the wrong
  product behaviour; the user is the only one who can remove the source, and they can't
  act on something they're never told about.
* **A blocked attempt refreshes the TTL.** This is what makes a fixed window
  unnecessary: while a source keeps offering the file, the tombstone keeps living;
  once the source goes quiet, it expires after the retention window and the record is
  gone. The tombstone lasts exactly as long as it is doing something.

The honest gap: the warning only fires if something *tries* to re-upload. A copy on a
laptop that is offline for two years, or an SD card in a drawer, produces no attempt, no
warning, and no TTL refresh — so the photo can still return when that source eventually
reappears. That case is unavoidable, since nothing here can see a disk it is never
shown, and it is the same class of problem as the independent photo copy being outside
the system by design.

An explicit per-photo **"forget entirely"** remains the escape hatch for someone who
wants the record gone now and knows they have dealt with the source.

The device keeps its own local tombstone too, so a phone doesn't re-offer a file it
just deleted even before the server sees it. The server-side record is the durable
backstop that survives app reinstalls and covers other devices holding the same file.

### Purging

A scheduled sweep (EventBridge → Lambda) queries the trash partition for expired
assets and, per asset:

1. `DeleteObjects` the originals — every rendition's `s3Key`.
2. `DeleteObjects` the thumbnails — every size in `thumbs`.
3. `Query` the partition and `BatchWriteItem` delete `#META`, `R#` and `F#` items.
4. Delete the `STEM` and `PATH` pointers, and convert each `HASH` pointer to a
   tombstone — all reconstructible from step 3's results.

**Not DynamoDB TTL.** TTL would handle step 3 alone and leave the S3 objects orphaned
and billing forever. Routing TTL deletions through Streams to a cleanup Lambda would
work, but adds a moving part to gain nothing: TTL fires up to 48 hours late, and the
sweep needs to batch S3 deletes (1,000 keys per call) regardless. An explicit scheduled
job is easier to reason about, resumable, and auditable.

### Renditions

Deleting a single rendition is soft by the same rules, with `deletedAt` on the `R#`
item and its `PATH`/`HASH` pointers retained. It does not trash the asset;
`primaryRend` re-elects among the survivors and `F#REND#raw` is removed so the asset
stops matching "photos I have RAW for".

Soft is right here for the same reason as everywhere else: **deletion is about removing
unwanted images, not reclaiming space.** Retention costs 30 days of storage on files
you'd already decided you don't want, which is cheap next to discarding a RAW by
mistake. An explicit **purge now** exists for the case where space genuinely is the
motive, but it's the exception rather than the reason the feature exists.

### Replacing a rendition's bytes

Distinct from deleting one: sometimes the content itself needs correcting rather
than removing — an orientation baked into the original wrong, say, something no
amount of re-deriving thumbnails can fix, since a thumbnail is generated *from*
the original, never the other way round. `POST
/photos/{photoId}/renditions/{renditionId}/replace` (api.md) rewrites the `R#`
item's `contentHash`/`bytes`/`plainBytes`/`mime`/`width`/`height`/`encIv`/
`encChunkSize` in place — same `renditionId`, same S3 key, same `role`/`path`, so
nothing else that names this rendition (a PATH pointer, a client's own cached
`renditionId`) needs to change. `#META`'s own `mime`/`width`/`height` update too,
but only when this rendition is primary — same condition `deleteRendition`'s
primary re-election already checks.

The one thing that *does* move is the HASH pointer: the old one is deleted (left in
place, it would keep asserting this owner already holds content that, after this
call, is simply gone) and a new one is put for the new content, conditioned on not
already existing elsewhere — a genuine collision with different already-live
content is refused rather than silently reassigned. Same-key overwrite is safe here
in a way it wasn't for thumbnails (`postPhotoThumbs`'s `presignedRepairThumbs`
mints a fresh key every call specifically to dodge `/thumbs/*`'s year-long edge
cache): `/media/*` is `caching_disabled` (see "S3 layout and storage tiering"
below), so there's no stale CloudFront response to avoid serving.

Refused outright on a trashed asset (same `attribute_not_exists(deletedAt)`
condition ingest already relies on) — correcting content on something already
headed for purge isn't a case worth the extra complexity of supporting.

Deliberately doesn't touch thumbnails: a caller whose replacement bytes also
invalidate the derived thumbnail ladder (the orientation case, typically) makes
its own separate `POST .../thumbs` call afterward — the same two-call shape
`POST /uploads` itself already uses (original, then thumbnails), just for a
correction instead of a first upload.

### What trash costs

Trashed originals keep billing at full rate for the retention window, Intelligent-
Tiering monitoring included. On a 400 GB library with steady turnover that's small, but
it isn't free, and "empty trash" should be reachable rather than buried.

### Interaction with ingest

The `ConditionCheck` when attaching a rendition must also assert the asset isn't
trashed, otherwise an upload in flight can attach to something deleted a second ago:

```text
ConditionCheck  #META   cond: attribute_exists(pk) AND attribute_not_exists(deletedAt)
```

## S3 layout and storage tiering

Two buckets, not one:

| Bucket | Holds | Storage class |
| --- | --- | --- |
| `…-originals` | encrypted originals, `raw/<ownerId>/<photoId>/<renditionId>` | Intelligent-Tiering |
| `…-derived` | encrypted thumbnails, `th/<ownerId>/<photoId>/<size>` | Standard |

Your instinct to keep them separable is the right one, and buckets rather than prefixes
buy more than lifecycle scoping: independent CloudFront behaviours (thumbnails are
small, hot and cacheable for a year; originals are large and rarely re-fetched),
independent replication targets for a home-side sync, separate metrics, and the ability
to empty and rebuild the derived bucket wholesale without touching a single original.

The bucket is recorded per object in `s3Bucket` and in each `thumbs` entry rather than
resolved from config, so a future bucket move is a background item rewrite — the same
shape of job as key rotation, though this one can run server-side, since it touches no
keys — instead of a flag day.

### Tiering

Auto-tiering is fine for originals, and better than a fixed Glacier Instant Retrieval
lifecycle rule: Intelligent-Tiering's Archive Instant tier lands at the same
$0.004/GB/month as GIR, but it also promotes objects back to frequent access when you
start browsing an old year, which a one-way lifecycle rule won't. Monitoring runs about
$0.0025 per 1,000 objects per month — roughly $0.25/month at 100k photos, which is
noise against the storage saving.

**Do not put thumbnails in Intelligent-Tiering.** This is the size threshold from
the one that matters: objects under 128 KB are never transitioned to a lower tier, so a 256px
thumbnail in an Intelligent-Tiering bucket pays frequent-access rates forever and gains
nothing. Glacier classes have the same 128 KB minimum billable size, so a 15 KB
thumbnail there would be billed as 128 KB. Derivatives belong in Standard; they're
small, and they're what almost every request actually hits.

Keeping thumbnails hot is therefore not really a decision to defer — it's what the
pricing already forces. The decision you *can* revisit is the ladder itself, and the
separate bucket is what keeps that cheap.

### Thumbnail ladder: 256, 1024, 2048

Longest edge, aspect preserved — 4032×3024 becomes 256×192, portrait is the transpose.
Square grid crops come from CSS `object-fit`, so no separate square variant is needed.

I'd argue for a third rung rather than 256/1024, for two reasons:

**Device pixel ratio.** A dense phone grid at 3× DPR needs ~390 device pixels per
column, and a desktop justified grid at 2× needs ~400 for a 200px row — so 256 is a
low-bandwidth and instant-paint placeholder, not the grid image. 1024 is the grid.

**Cold originals.** This is where tiering feeds back into the ladder: if originals sleep
in Archive Instant, every full-resolution detail view pays a retrieval charge to wake
one. A desktop retina lightbox wants ~2048–3200 device pixels, which 1024 doesn't
cover, so without a 2048 rung the detail view either looks soft or hits Glacier
pricing on every photo you look at. 2048 makes the original a genuine on-demand
rarity — export, edit, download — rather than part of normal browsing.

Cost is roughly 15 KB + 150 KB + 350 KB ≈ 0.5 MB of derivatives per photo, so 100k
photos is ~50 GB in Standard alongside ~400 GB of tiered originals. Worth checking
against your Google One comparison, since derivatives in Standard are the one line item
that doesn't get cheaper with age.

### Changing the ladder later

Because thumbnails are client-generated, adding a rung is *not* a server-side reprocess
— no Lambda can read the pixels. It requires a client that holds the originals to
regenerate and re-upload. The laptop-local backup is what makes this tractable: a
one-off batch job against local plaintext files, rather than downloading 400 GB back
out of S3 and paying egress for the privilege.

Worth stating as a rule: **any future change to derivatives is a local-backup job.**
That's an argument for keeping that backup genuinely complete and current, and it's a
second reason — beyond lock-out avoidance — that it isn't optional.

### Video preview clip

**Status: accepted, implemented and verified end to end on the `dev` instance, 2026-09-25.**
The server side (`#META.preview`, `POST /uploads` and `POST /photos/{photoId}/thumbs`
accepting a `preview` descriptor, `timeline_gsi` projecting it, purge/account deletion
removing it), `crypto-format.md`'s `p` object type with conformance cases 24-25, `api.md`,
`sample-data.md`, and the Android client (generation, upload, repair, decrypting cache,
grid/detail playback, Room migration) are all in. Verified on a real emulator against the
deployed `dev` instance: transcode, upload, index rebuild, CloudFront download, decrypt,
concurrent grid playback, the fade-to-black loop, tap-through to the detail view, and the
Room migration. **Not** verified: scroll smoothness/battery with several concurrent
decoders and behaviour on real hardware decoders, large-table index-rebuild time, and
real-footage quality at 200 px. `docs/plans/STATUS.md` (rows 1.9 and 2.9) has the exact
list.

Two encoder facts learned on a device and worth keeping here: the MP4 muxer must have
"streamable output" **off** (its default reserves a `free` box before `mdat` that made a
4 s preview 4x larger than its video). The encoder is given a target bitrate only, **not** a
bitrate mode: constant bitrate was tried on a mistaken diagnosis (the padding above, not the
encoder, was inflating the file) and a real phone's H.264 encoder then refused the whole
format (`ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED`).

**Problem.** A video's thumbnail is a single still. It can be uninformative (a poster
frame that is black, or a static title card), and it says nothing about whether the
clip is a two-second reaction or a ten-minute walk-through. Playing the original just
to find out means downloading and decrypting all of it, from Archive Instant if it has
cooled.

**Proposal.** In addition to the still ladder — which stays, and is what every
placeholder, poster, and non-video-aware client uses — the client generates **one
muted, low-resolution preview of the video (at most its first minute)** per video asset and uploads it
encrypted alongside the thumbnails. Previews play by default, in the grid as well as the
detail view. (Revised 2026-09-25 from an earlier draft of a 3 s, 480 px, detail-only clip,
following the maintainer's answers to the open question.)

| Property | Choice | Why |
| --- | --- | --- |
| Length | the whole video, **capped at 60 s** (the first minute) | Decided 2026-09-25: whole length was the first choice, then capped at one minute so size is bounded (~2 MB at the bitrate below) regardless of the source. Anything shorter than a minute is previewed in full. |
| Resolution | **Longest edge at most 200 px** (width or height, whichever is larger), other edge proportional, never upscaled | Same "longest edge" convention as the still ladder. Measured once on a 720 px source: the preview came out about 8x smaller than the original, judged acceptable. |
| Codec | H.264 (baseline/main) in MP4, **no audio track** | Universally decodable by ExoPlayer and every browser client. Dropping audio saves bytes and avoids a second decode path. |
| Bitrate | **Capped**, target on the order of 200-300 kbps | Together with the 60 s cap this bounds a preview at roughly 1.5-2.2 MB. Exact bitrate to be measured on real footage. |
| Playback surface | **Default in both grid and detail view** (autoplay, muted, loop) | Decided 2026-09-25, no long-press. The still remains the poster shown until the preview is ready and the fallback when there is none. See "Grid playback" below for the constraints this creates. |
| Which frames | Every frame of the first 60 s, in order | Downscaled, not edited — no highlight selection needed. |
| Loop | **Fade to black at the end, then restart from the beginning** | Decided 2026-09-25. Marks the loop point, and for a video longer than a minute signals that the preview stops short instead of a hard cut suggesting the clip ended. See "Fade and loop" below. |
| Minimum length | none — always make one | Decided 2026-09-25. Simplifies the rule; a very short clip just makes a very small object. |

**Encoding.** `androidx.media3:media3-transformer` (new dependency; the module today
has only `media3-exoplayer`/`media3-ui`) with a clip-trim and a scale effect. It runs
in the upload worker after thumbnailing and before the PUTs, on the same
"plaintext only ever exists on the client" footing as thumbnails: the client generates
it from a file it holds, the server is never asked to transcode anything (no Lambda can
read the pixels). Transformer needs a looper-bearing thread and is comparatively slow
and battery-heavy, so it counts against the same concurrency limiter as thumbnailing
and must not run for videos below a minimum length worth previewing.

**Object type and wire format.** This is a *new object kind*, not a fourth thumbnail
size — reusing `t:<size>` would let a clip be substituted for a still, which is the
exact confusion the AAD binding exists to prevent (`crypto-format.md`'s "A 256px
thumbnail served as the 1024px one"). Proposed:

* AAD `objectRef` gains `"p"` (one preview per asset, so no qualifier).
* Always whole-object mode: the 60 s cap keeps a preview at a couple of MB, far under the
  streaming threshold in `crypto-format.md` (32 MiB), so the chunked mode is never used
  for it. Note whole-object mode cannot be range-read or played while downloading: the
  client must fetch the entire ciphertext before it can decrypt any of it.
* Distinct random IV, same per-asset DEK, like every other object.
* `#META.preview = { bucket, key, iv, bytes }` — the same shape as a `thumbs` entry, in
  the derived (Standard) bucket at `th/<ownerId>/<photoId>/preview`. Absent for stills and
  for videos that have none. No `width`/`height`/`durationMs`: the preview has the
  asset's own aspect ratio (already on `#META`), and the player learns the duration from
  the file.
* **Projected into `timeline_gsi`** (attribute name `preview`, alongside `thumbs`),
  because the grid now plays it and must know it exists without reading `#META` per cell.
  This *is* a GSI projection change — key structure is untouched, but DynamoDB cannot
  alter a projection in place, so applying it rebuilds the index, and every video's
  timeline item grows by roughly 100 bytes. `facet_gsi` is unaffected (it keeps
  `local.grid_projection`, without `preview`). The rebuild was accepted deliberately over
  nesting the descriptor inside `thumbs`, which would have avoided it but mixed two kinds
  of object in one map: the grid picks the smallest `thumbs` key as a fallback rung, the
  detail view the largest, and the S3-event Lambda waits for every declared `thumbs`
  entry before marking an asset ready — each would have needed a special case.
* Served through the existing thumbnail CloudFront behaviour — same key scheme, same
  treatment of immutability, same "mint a fresh key on repair to dodge the year-long
  edge cache" rule.
* Deleted with the asset like every other object (`DeleteObjects` list grows by one).

**API.** `POST /uploads` and `POST /photos/{photoId}/thumbs` accept an optional
`preview` descriptor (`bytes`, `iv`, `width`, `height`, `durationMs`) alongside
`thumbs`, and return a `previewUpload` presigned URL next to `thumbUploads`. Repair
therefore needs no new endpoint. Attach-without-becoming-primary follows the existing
rule: the client must not PUT a preview the server didn't ask for, since it would be
encrypted under a different asset's DEK.

**Existing videos.** Backfilled by the existing "Repair thumbnails" path (local file
first, server copy as fallback) — no new mechanism. A bulk backfill is a local-backup
job like any other derivative change (see "Changing the ladder later").

**Privacy.** No new metadata leaves the device beyond what the still ladder already
discloses: the clip is ciphertext, and its `width`/`height`/`durationMs` are of a piece
with the original's own. `docs/play/` still needs its usual re-check on acceptance.

**Grid playback.** Autoplay in a scrolling grid is the costly half of this decision, and
the constraints are stated here so they are designed for rather than discovered:

* **Decoder limit.** Devices expose a small number of concurrent hardware video decoders.
  Only cells that are visible *and* settled (scroll idle) may hold a player, capped at a
  small fixed number (starting point: 4); the rest show the still. Players are released
  as cells scroll off.
* **Bandwidth and battery.** Each playing cell has to fetch the whole preview before
  playing — up to ~2 MB per cell, bounded by the 60 s cap. Fetched previews are cached
  (decrypted only into `cacheDir`, deleted on eviction — the same "plaintext never
  outlives its use" rule `VideoPlayer` already follows). Consider gating autoplay on
  unmetered networks or a user setting.
* **Muted and looping**, no audio focus taken.

**Fade and loop.** The preview fades to black over its last ~0.5 s, then restarts from the
beginning. Two ways to do it:

* *Playback-side (recommended).* The player view draws a black overlay whose alpha ramps
  from 0 to 1 over the last ~0.5 s of playback position, then the player seeks to 0 and the
  overlay is removed. Nothing about the file changes: no custom encoder effect, the
  preview stays an honest downscale of the original, and the fade timing can be tuned
  or switched off without re-encoding or re-uploading every video. Cost: every client
  (Android, any future web client) has to implement the overlay.
* *Baked into the encode.* A fade-out applied by the Transformer pipeline, so any plain
  video element loops it correctly with no client code. Costs a custom video effect
  (media3 has no built-in fade), and changing it later means regenerating every preview.

The fade-in on restart is optional; a hard cut back from black to frame 0 reads fine and
keeps the overlay logic to one ramp.

**Failure model.** A preview is strictly best-effort. If transcoding fails or times
out, the asset is still uploaded with its stills and no `preview`; the detail view
falls back to today's behaviour. It must never leave a row stuck in a "generating"
state (see the 2026-09-09 stall in `STATUS.md` for what that looks like).

## Known limitations

**No multi-facet intersection.** "Dogs AND shot on a Canon" needs two facet_gsi queries
intersected. Pragmatic answer: query the more selective facet, then filter in the
lambda against the photo's other facets. If real AND/OR/NOT search becomes a
requirement, that's the point to put an OpenSearch Serverless collection or
S3+Athena alongside DynamoDB — not to add more GSIs.

**One partition per owner on timeline_gsi.** A single timeline_gsi PK value lives on one physical
partition, capped at ~1000 WCU / 3000 RCU. Reads are fine; a bulk import of 100k
photos for one owner serialises to roughly 40 minutes. Since each deployment serves one
household, this is close to theoretical — it bounds the initial import and nothing
else. If it ever mattered, time-bucket the key — `timelinePk = O#<ownerId>#<YYYY>` — and
walk buckets descending, since reads are already time-ordered. Keeping cursors opaque
now means that change won't break clients later.

**Sorting is by UTC instant, not local wall-clock.** Photos taken at 9am in Tokyo and
9am in London are three hours apart in the timeline. This is the correct behaviour for
a continuous trip narrative and the wrong one for "my mornings", and it's baked into
`timelineSk`. `tzOffsetMin` is projected into both GSIs so the UI can still *display*
local time and group by local day within a page.

**Correcting `takenAt` rewrites the photo's facet items**, since they denormalise it
for `facetSk`. Rare, bounded to one partition, and doable in a single transaction —
see "Manually correcting `takenAt`" above, which is exactly this.

## Open questions

1. **RESOLVED, 2026-08-27: Android device wrapping is `ECDH-ES+AES-KW`, not
   `RSA-OAEP-256`.** This item originally asked whether StrongBox would accept an
   RSA-3072 key on real hardware. Plan step 2.4a ran the actual measurement on a real
   device — a Motorola Edge 20 Lite, Android 13, no StrongBox chip at all — and found
   something more fundamental than a StrongBox-availability question:

   | Test | Result |
   | --- | --- |
   | RSA-3072/2048 keygen, TEE (no StrongBox requested) | Works — 1.3s / 140–300ms |
   | RSA-3072/2048 keygen, StrongBox requested | `StrongBoxUnavailableException` — no chip |
   | RSA-OAEP-256 **encrypt** via the Keystore-issued public key, explicit MGF1-SHA256 | Works |
   | RSA-OAEP-256 **decrypt** via the Keystore-resident private key, same parameters | **Fails**: `InvalidAlgorithmParameterException: Unsupported MGF1 digest: SHA-256. Only SHA-1 supported` |
   | EC-P256 keygen, general purpose, no StrongBox requested | Works, but lands in **software**, not even the TEE |
   | ECDH agreement: Keystore-resident EC-P256 private key ↔ a software ephemeral key | **Works** — both sides derive the identical shared secret |
   | ECDH agreement, StrongBox requested | `StrongBoxUnavailableException` — no chip |

   The decrypt failure is the load-bearing result: it's the one operation that can never
   be routed around (the private key never leaves hardware), and it fails regardless of
   StrongBox availability — a plain TEE Keymaster limitation, not the narrower
   StrongBox-algorithm-set concern this question originally asked about. A wrap-only
   test would have shipped this; the spike specifically isolated encrypt from decrypt
   because of it.

   ECDH-ES+AES-KW was tested the same way and confirmed to work correctly end to end.
   The schema and derivation are now specified in "Master key wrapping" in
   `crypto-format.md`, implemented in `EcdhEs.kt` (`:core:crypto`), and covered by
   conformance vector 23. `RSA-OAEP-256` stays a valid `wrapAlg` value (vector 17,
   nothing forces its removal) but no v1 route uses it. See the "2026-08-27" entry in
   `STATUS.md`'s audit log for exactly what was and wasn't run, and the full
   session transcript for the two live-device iterations that pinned this down
   (the first run's own stack trace was initially misread as an encrypt failure;
   splitting the check into three independent probes — encrypt via the Keystore
   key object, encrypt via a reconstructed plain key, decrypt via the Keystore
   private key — is what actually isolated it to decrypt).

   **What's still open, and different from what this item used to ask:** EC-P256
   general-purpose keygen landed in *software* on this device, not the TEE — meaning
   the replacement algorithm doesn't obviously get a stronger hardware guarantee than
   RSA would have, on this hardware. Two things are unconfirmed: whether that's this
   device's Keymaster/HAL specifically or broader, and whether requesting
   `PURPOSE_AGREE_KEY` with different builder parameters changes it. This wasn't
   re-tested with more devices this session — the phone available was deliberately the
   oldest in the target set, on the reasoning that a newer device passing wouldn't
   answer whether the oldest one does. Worth another pass with a broader device set
   before treating "software-backed EC on old/mid-range hardware" as an accepted
   baseline rather than a gap.

2. **PARTIALLY ADDRESSED, then found not to be the actual blocker, 2026-08-30.**
   `terraform/wellknown.tf` now serves `/.well-known/assetlinks.json` (declaring the
   app's package and signing certificate SHA-256 fingerprint, via a new
   `passkey_cert_fingerprints` variable — details below), on the reasoning that Android's
   Credential Manager requires this before letting an app create or use a passkey scoped
   to a domain, the same mechanism App Links verification uses. That reasoning came from
   Android's own documentation, not from having tested it, and **a live test the same
   day contradicted it**: on a Pixel 8a emulator, `PasskeyCeremony.register()` against
   the `dev` instance completed successfully — a real Credential Manager bottom sheet
   ("create a passkey on another device?") appeared and the ceremony finished — and this
   had *already worked on an earlier run, before `assetlinks.json` existed at all*, on
   the same emulator, same account. So whatever this file does, it wasn't what was
   letting passkey creation through here; either Credential Manager's real enforcement
   is narrower than the docs suggest (perhaps it applies to some passkey paths — same-
   device local creation, autofill/suggestion flows — and not the cross-device/hybrid
   path exercised here), or this emulator/Play-Services combination doesn't perform the
   check the documented way. **Genuinely unresolved** — not verified on real (non-
   emulator) hardware, and not root-caused via logcat or a controlled before/after
   comparison, just the plain fact that the ceremony succeeded both without and with the
   file present.

   The file is still deployed to `dev` and kept: it's correct per Google's spec
   regardless of whether it turned out to be load-bearing here, costs nothing to serve,
   and may matter on hardware, Android versions, or Credential Manager code paths this
   emulator doesn't exercise. But it should no longer be treated as "the fix" for
   passkey creation, and this open question stays open rather than resolved. A future
   session with access to a real device (and ideally `adb logcat` during the ceremony,
   filtered for Digital Asset Links / Credential Manager verification) should try to
   actually pin down what, if anything, gates this.

   Implementation details, still accurate regardless of the above: the relation used is
   `"delegate_permission/common.get_login_creds"` specifically (verified against
   Google's current spec, not assumed from memory per this note's own earlier caveat),
   deliberately *not* paired with `"delegate_permission/common.handle_all_urls"` (the one
   App Links verification uses) — this app has no deep-link handling to offer, and that
   relation would opt the domain into Android routing its own links through the app. The
   fingerprint content couldn't be a project-wide constant: the app's *release* signing
   certificate still doesn't exist (Play App Signing hasn't happened —
   `android.md`'s "Play Console" row is unchanged), and `applicationIdSuffix = ".debug"`
   (`app/build.gradle.kts`) makes a locally-built debug APK a genuinely different Android
   package (`fr.enry.archivist.debug`), needing its own entry rather than standing in for
   the release one. So `terraform/variables.tf`'s `passkey_cert_fingerprints` is a
   `map(list(string))` keyed by `"debug"`/`"release"` (see `locals.android_package_names`
   for the package-name mapping), empty by default. A developer's debug keystore
   fingerprint is specific to their machine, so it's supplied via
   `private/instance/*.tfvars`, never committed — see `android/AGENTS.md` for how to get
   one (`keytool -list -v -keystore ~/.android/debug.keystore`). Deployed to `dev` and
   confirmed serving correctly: `curl -i https://<dev-domain>/.well-known/assetlinks.json`
   → `200`, `content-type: application/json`, correct body, no redirect.

3. **`PURPOSE_AGREE_KEY` needs API 31; `minSdk` is 28 — no device on API 28–30 has a
   working hardware-backed device-wrap route at all.** Found while implementing plan
   step 2.5, from the Android platform's own `ApiSince=31` annotation on
   `KeyProperties.PURPOSE_AGREE_KEY` (confirmed via the platform docs, not a live device
   — no API 28–30 device was available this session). 2.4a's own test device (a
   Motorola Edge 20 Lite) happens to run Android 13, so it couldn't have surfaced this
   either way. Since RSA-OAEP-256 decrypt on a Keystore-resident key was already ruled
   out by 2.4a independent of StrongBox, this means: **on API 28–30 there is currently no
   algorithm this design has that lets a Keystore-resident key wrap the master key at
   all.**

   `DeviceKeystore.ensureKeyPair()` (`:core:crypto`) guards this explicitly — it throws
   `DeviceKeystoreUnsupportedException` below API 31 rather than letting the platform
   fail with a confusing `IllegalArgumentException` out of `KeyGenParameterSpec.Builder`
   — so the app fails clearly instead of crashing, but the underlying gap is a product
   decision, not something 2.5 can resolve by itself. Two ways out, neither taken yet:
   raise `minSdk` to 31 (losing Android 9–11 devices entirely), or design a
   software-backed fallback wrap for older devices (closer to the web client's
   non-extractable-`CryptoKey`-in-IndexedDB approach than to anything Android-specific
   today, and a real design change, not a two-line fix). Worth resolving before this
   ships to anyone running an older device, not necessarily before 2.6+ continues.

4. **RESOLVED (backend), 2026-08-30: `GET /keys/hash-secret` added.** Found while
   implementing plan step 2.5, and turned out to matter sooner than expected — while
   implementing plan step 2.7, not just 2.10: `encHashSecret`/`hashSecretKeyId` live on
   the `#SETTINGS` item (see "`contentHash` is HMAC'd" above) and were written once, by
   the first device, via `PUT /keys/hash-secret`, but nothing read them back — not just
   a second device recovering via code, but even the *same* device on its next app
   process, since `EnrolmentRepository.finishFirstEnrolment()` discards the raw secret
   from memory the moment enrolment finishes and never persists it locally either. So a
   scanner running in any session after the one that generated it had no way to compute
   a `contentHash` that would agree with the server's, at all — this wasn't a "second
   device" edge case, it was the ordinary case.

   `GET /keys/hash-secret` (`Owner`-gated like everything else under `/keys`, `404`
   until the first `PUT`) closes the backend half: `src/lambda/api/routes/keys.ts`,
   `terraform/api.tf`, `docs/design/api.md`. Verified against DynamoDB Local:
   `test/lambda/keys.test.ts` — 404 for an owner that's never PUT one, 200 with the
   exact stored value for one that has. **Still open**: the Android client side — a
   repository method to call it and a holder to cache the unwrapped secret in memory
   (mirroring `MasterKeyHolder`) — which is what plan step 2.7 is actually blocked on
   using this for.

5. **Video preview clip — direction decided 2026-09-25; details open.** Proposed in
   "Video preview clip" under the thumbnail ladder. The maintainer's answers to the
   original four sub-questions: (a) whole length, at most 200 px on the longest edge
   (measured once: ~8x smaller than a 720 px original) — accepted; (b) `media3-transformer`
   on `minSdk` 28 — yes, measure on real hardware only if it proves necessary; (c) play by
   default in the grid, no long-press; (d) no minimum length, always make one.

   Since revised, same day: (a) is capped at **60 s** (about 2 MB at the target bitrate) and
   the preview **fades to black at the end, then loops** (recommended playback-side; see
   "Fade and loop").

   Still open, all consequences of those answers rather than of the original proposal:
   (i) the exact bitrate for the 60 s cap, from real footage;
   (ii) the grid decoder cap and whether autoplay should depend on network type or a
   setting; (iii) whether the 200 px / bitrate choice is right, judged on real footage;
   (iv) playback-side or baked-in fade.
   Nothing here is implemented. On acceptance: update `sample-data.md` (a video asset with
   `preview`, and the changed `timeline_gsi` projection), `api.md`, `crypto-format.md`
   (objectRef `p` plus a conformance vector) and `docs/play/`.

6. **Location follow-ups (open, 2026-10-25).** Raised while designing "Location"
   (`docs/plans/geolocation.md`), and deliberately left out of it:
   * (a) **Borders.** Nearest-place lookup can put a photo taken just inside one country
     in the town across the border (Geneva/Annemasse). Deciding the country by
     point-in-polygon against Natural Earth admin-0 (public domain), then restricting the
     nearest-place search to it, would fix that. Whether it's needed is for the
     gazetteer's border fixtures to show.
   * (b) **A timezone rung.** Every GeoNames row carries an IANA zone. A "zone of the
     nearest place, resolved at `takenAt`" rung would beat the GPS-delta rule's
     15-minute rounding and would also work without `GPSDateStamp`. It would need a
     `tzSrc` value and a place in the ladder.
   * (c) **Removing stored locations** in bulk, for an owner who turns
     `stripLocationOnUpload` on after places were already stored.
   * (d) **A town with no region (found 2026-11-13, plan step 5). Resolved
     2026-11-13 by the user's decision: the server accepts a `locality` without a
     `region`**, the `L#` row carries no `regionName`, and both clients send the lookup
     result as-is. See "Location", "Validation". The original problem: `POST /uploads`
     rejected a `locality` without a `region`, but 458 `cities500` places (66 countries
     and territories, e.g. Stanley in the Falklands, most of Lesotho) have no GeoNames
     admin1, so the conforming lookup gives them `{cc, locality}`. Both clients
     sent such a place as `{cc}` only, so the upload succeeded but the town was
     lost. Options were: let the server accept a locality without a region (the `L#`
     vocabulary row would carry no `regionName`), or have the gazetteer give such
     places a synthetic per-country region. Either changes the vectors or the API.

7. **Region packs: follow-ups (open, 2026-11-19).** Raised while designing "Detailed
   places: OpenStreetMap region packs" and left open:
   * (a) **Uneven `locality` granularity.** "Deepest of admin levels 8, 7, 6" gives a
     commune in France but a council area in Scotland and a county for unincorporated
     US land. A per-country table of the level to use would even it out, at the cost of
     the country-specific rules the design otherwise avoids. Revisit with more
     countries' photos.
   * (b) **What the timeline's date bubble shows.** It shows `locality` today. "Sub,
     locality" ("Argentière, Chamonix-Mont-Blanc") is more specific but longer. A UI decision for the
     app.
   * (c) **Pack coverage gaps from extract edges.** Building from a parent extract fixes
     it but costs a bigger download and build. A builder that clips a parent extract to
     several smaller packs would avoid both.
   * (d) **Re-geocoding existing photos.** Every located photo's `src` changes once an
     instance publishes its first pack set, so `modify_media.py location --all` redoes
     the whole located library. That is intended, but it rewrites every located photo's
     facets in one run.

8. **Notes: follow-ups (open, 2026-12-05).** Built from `docs/plans/notes.md`:
   * (a) **Plaintext or encrypted. Resolved 2026-12-06: encrypted**, as designed (the
     owner asked for the design to be built as written). Plaintext would have let the
     server validate their contents and include them in any later server-side search,
     but it puts the owner's only free text outside the perimeter, and no query needs
     it.
   * (b) **Delta sync.** `GET /notes` re-sends everything when anything changes. If
     a library ever holds tens of thousands of notes, add `?since=<version>`, with
     `N#` rows deleted on trash kept as tombstones.
   * (c) **Notes at upload.** An import tool's descriptions could go in `POST /uploads`
     rather than a `PUT` afterwards. Worth it only if an import tool that carries them
     is written.

   Done with the implementation: the endpoints are in `api.md`; `docs/play/` (both
   privacy policies and the Data Safety form) and `crypto-status.md` cover notes.
